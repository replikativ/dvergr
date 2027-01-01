(ns dvergr.agent.program-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.budget :as budget]
            [dvergr.agent.coordination :as coordination]
            [dvergr.agent.harness :as harness]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.turn :as turn]
            [dvergr.agent.world :as world]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.outcome :as turn-outcome]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.api.openai :as openai]
            [dvergr.model.api.claude-code :as claude-code]
            [dvergr.model.providers :as providers]
            [dvergr.agent.spend :as spend]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.registry :as registry]
            [dvergr.rooms.forks :as forks]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.memory :as memory]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.ns.agent :as agent-ns]
            [dvergr.test-support :as ts]
            [dvergr.tools :as tools]
            [kontor.gate :as kontor-gate]
            [kontor.governance :as kontor-governance]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util.concurrent ExecutorService Executors]))

(def ^:private wait-ms
  "The bound on a wait for something that must happen (doc/testing.md): a
   passing test never waits it out, and a loaded host or a cold JVM can be
   slow. A check that something does not happen keeps its own short window."
  30000)

(defn- test-roster []
  (-> (roster/make-roster {:id :test-team})
      (roster/make-agent {:id :analyst
                          :skills #{:research}
                          :program {:kind :scripted :reply "evidence"}})
      (roster/make-agent {:id :reviewer
                          :skills #{:review}
                          :program {:kind :echo}})))

(defn- test-room [id]
  (d/make-room {:id id :ctx (rctx/world) :store (memory/make)}))

(defn- datahike-test-room [id]
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? false
             :schema-flexibility :write}]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      [(d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)}) conn])))

(defn- resource-test-room [id]
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? true
             :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn
                   [(merge (chat-schema/create-chat-entity
                            {:id chat-id :title (name id)})
                           {:room/slug (room-store/room-id->slug id)
                            :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      [(d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)}) conn])))

(defn- close-resource-test-room! [room conn]
  (kontor-governance/ungovern! conn)
  (d/close-room! room))

(deftest explicit-text-policy-is-closed-and-content-addressed
  (let [policy {:kind :llm :execution-mode :text :single-use? true :auto-compact? false}
        agent {:agent/model-policy {:provider :claude-code :model "claude-code-haiku"}}]
    (is (= policy (@#'program/validate-program! policy :test agent)))
    (doseq [bad [(assoc policy :execution-mode :agent)
                 (assoc policy :auto-compact? true)
                 (assoc policy :single-use? false)]]
      (is (thrown? clojure.lang.ExceptionInfo (@#'program/validate-program! bad :test agent))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (@#'program/validate-program! policy :test
                                               {:agent/model-policy {:provider :openai :model "gpt-test"}})))))

(deftest in-flight-or-cancelled-model-steps-never-certify-previous-usage
  (doseq [budget [{} {:used 0 :by-type {:input-tokens 0 :output-tokens 0}}
                  {:used 0 :by-type {:input-tokens 10 :output-tokens 2}}]]
    (let [usage (#'program/model-step-usage budget true)
          result (spend/of-budget "claude-code-haiku" usage)]
      (is (= #{:input-tokens :output-tokens} (:unreported-types usage)))
      (is (false? (:priced? result)))
      (is (nil? (:notional-microdollars result)))
      (is (empty? (:tokens result)))))
  (let [known {:used 0 :by-type {:input-tokens 0 :output-tokens 0}}
        usage (#'program/model-step-usage known false)]
    (is (= known usage))
    (is (true? (:priced? (spend/of-budget "claude-code-haiku" usage)))))
  (is (= #{:input-tokens}
         (:unreported-types (#'program/model-step-usage {:unreported-types #{:input-tokens}} false)))))

(deftest measured-model-failure-is-not-an-unmeasured-provider-call
  (let [known {:used 10 :by-type {:input-tokens 500 :output-tokens 0}}]
    (doseq [outcome [:continue :budget-exhausted :complete :error turn-outcome/repeated-tool-call]]
      (is (= known (#'program/completed-model-step-usage known (turn-outcome/disposition outcome) false {:kind :model}))))
    (doseq [outcome [:cancelled ::program/worker-cancelled {::program/worker-error (Exception.)}]]
      (is (= #{:input-tokens :output-tokens}
             (:unreported-types (#'program/completed-model-step-usage known (turn-outcome/disposition outcome) false nil)))))
    (doseq [failure [nil {:kind :infrastructure}]]
      (is (= #{:input-tokens :output-tokens}
             (:unreported-types (#'program/completed-model-step-usage known :error false failure)))))
    (is (= #{:input-tokens :output-tokens}
           (:unreported-types (#'program/completed-model-step-usage known :complete true nil))))
    (is (= #{:input-tokens :output-tokens}
           (:unreported-types
            (#'program/completed-model-step-usage
             (assoc known :unreported-types #{:input-tokens :output-tokens}) :error false {:kind :model}))))))

(deftest pending-hire-stop-prevents-spawn-and-returns-the-grant
  (let [[room conn] (resource-test-room :pending-stop)
        team (test-roster)
        id (random-uuid)
        op (random-uuid)
        hire (fn [stop?]
               (program/hire-prepared-in!
                room room team :analyst
                {:op-id op :task "work" :settlement :discard
                 :resources {resource/microdollars 100M}}
                nil nil {:id id :pending-stop? stop?}))]
    (try
      (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 100M}})
      (spindel/with-world (:ctx room)
        (let [stop? (atom false)
              spawned (atom false)
              start run/start!
              spawn d/spawn-run-in!]
          (with-redefs [run/start! (fn [& args]
                                     ;; The last instant at which the live lookup can miss.
                                     (reset! stop? true)
                                     (is (false? (program/cancel! room id)))
                                     (apply start args))
                        d/spawn-run-in! (fn [& args] (reset! spawned true) (apply spawn args))]
            (let [handle (hire stop?)
                  result (deref handle wait-ms ::timeout)]
              (is (= :cancelled (:run/status result)))
              (is (= :discarded (:run/settlement-status result)))
              (is (= :cancel-requested (:run/reason (program/observe room handle))))
              (is (= [id :cancelled] ((juxt :run/id :status) (hire (atom false)))))
              (is (false? @spawned))))
          (is (= {resource/microdollars 100M} (resource/balance room)))
          (is (empty? (run/active-runs (:id room))))))
      (finally (close-resource-test-room! room conn)))))

(deftest expired-allocation-cannot-enter-candidate-with-delayed-engine-timer
  (let [[room conn] (resource-test-room :deadline-allocation)
        entered (promise) release (promise)
        allocate resource/allocate-run!
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :scripted :reply "must not run"}})]
    (try
      (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 100M}})
      (spindel/with-world (:ctx room)
        (with-redefs [resource/allocate-run!
                      (fn [& args] (deliver entered true) @release (apply allocate args))]
          (let [handle (program/hire-prepared-in!
                        room room team :candidate
                        {:task "work" :settlement :discard :resources {resource/microdollars 100M}}
                        (constantly nil) nil {:deadline-nanos (+ (System/nanoTime) 500000000)})]
            (is (= true (deref entered wait-ms ::timeout)))
            ;; Deliberately no evaluation timer: the physical entry fence
            ;; must prevent execution even when graph cancellation is late.
            (Thread/sleep 600)
            (deliver release true)
            (let [result (deref handle wait-ms ::timeout)]
              (is (not= ::timeout result))
              (is (= :failed (:run/status result)))
              (is (= :world-setup-cancelled
                     (:run/reason (program/observe room handle)))
                  "expired allocation is not a model-quality verdict"))
            (is (= {resource/microdollars 100M} (resource/balance room)))
            (is (empty? (filter #(= :candidate (:from %)) (d/messages room)))))))
      (finally
        (deliver release true)
        (close-resource-test-room! room conn)))))

(deftest concurrent-cli-entries-cannot-share-one-conserved-admission
  (let [[room conn] (resource-test-room :cli-admission-race)
        id (random-uuid)]
    (try
      (resource/install-unit! room {:symbol resource/cli-run-admissions :name "CLI Run admissions" :precision 0})
      (ts/mint! room {:id (random-uuid) :resources {resource/cli-run-admissions 1M}})
      (run/start! room :test (d/post! room (d/message :test :_runs "CLI admission fixture" nil {:role :user})) nil {:id id})
      (resource/allocate-run! room id nil {resource/cli-run-admissions 1M})
      (let [enter #(try (resource/consume! room id {:id (random-uuid) :resources {resource/cli-run-admissions 1M}})
                        :admitted (catch clojure.lang.ExceptionInfo _ :refused))
            a (future (enter)) b (future (enter))]
        (is (= {:admitted 1 :refused 1} (frequencies [@a @b])))
        (is (= :refused (enter)) "Crash/re-entry cannot replay a consumed physical admission"))
      (finally
        (when (some #(= id (:run/id %)) (run/active-runs (:id room)))
          (run/finish! id :completed))
        (close-resource-test-room! room conn)))))

(defn- fail-terminal-store [delegate fail-terminal?]
  (reify room-store/PRoomStore
    (-store-room! [_ room-id metadata]
      (room-store/-store-room! delegate room-id metadata))
    (-load-room [_ id-or-slug]
      (room-store/-load-room delegate id-or-slug))
    (-delete-room! [_ room-id]
      (room-store/-delete-room! delegate room-id))
    (-list-rooms [_]
      (room-store/-list-rooms delegate))
    (-store-message! [_ room-id message]
      (room-store/-store-message! delegate room-id message))
    (-message-thread-root [_ room-id message-id]
      (room-store/-message-thread-root delegate room-id message-id))
    (-list-messages [_ room-id opts]
      (room-store/-list-messages delegate room-id opts))
    (-store-run! [_ room-id run]
      (when-not (and @fail-terminal?
                     (contains? room-store/terminal-run-statuses
                                (:run/status run)))
        (room-store/-store-run! delegate room-id run)))
    (-load-run [_ room-id run-id]
      (room-store/-load-run delegate room-id run-id))
    (-list-runs [_ room-id opts]
      (room-store/-list-runs delegate room-id opts))))

(defn- wait-until [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (pred) true
        (>= (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 5) (recur))))))

(defn- terminal-status
  "The Run's durable status once it is terminal, or nil if it is not within
   `wait-ms`. Waiting for a terminal status, not for the one expected, ends the
   wait as soon as the Run has ended either way."
  [room handle]
  (let [status #(:run/status (program/observe room handle))]
    (when (wait-until #(contains? room-store/terminal-run-statuses (status)) wait-ms)
      (status))))

(deftest hire-is-run-backed-and-output-correlated
  (let [room (test-room :program-hire)
        team (test-roster)]
    (try
      (let [handle (spindel/with-world (:ctx room)
                     (program/hire! room team :analyst {:task "investigate"}))
            result (spindel/with-world (:ctx room) @handle)
            durable (program/observe room handle)
            messages (d/messages room {:limit 10})
            trigger (first (filter #(= (:run/trigger durable) (:id %)) messages))
            output (first (filter #(= (:run/id durable)
                                      (get-in % [:metadata :run-id]))
                                  messages))]
        (is (= :completed (:run/status result)))
        (is (= "evidence" (:run/value result)))
        (is (= :agent-task (:run/kind durable)))
        (is (= :analyst (:run/actor durable)))
        (is (= :test-team (:run/roster durable)))
        (is (= 1 (:run/agent-version durable)))
        (is (= :scripted (:run/program-kind durable)))
        (is (= program/interpreter-version (:run/interpreter-version durable)))
        (is (uuid? (:run/agent-def-hash durable)))
        (is (= :ctx (:run/isolation durable)))
        (is (= :automatic (:run/settlement-policy durable)))
        (is (= :merged (:run/settlement-status durable)))
        (is (keyword? (:run/world durable)))
        (is (= "investigate" (:content trigger)))
        (is (= program/run-sink (:to trigger)))
        (is (= "evidence" (:content output)))
        (is (= program/run-sink (:to output)))
        (is (= (:id trigger) (:in-reply-to output)))
        (is (empty? (run/active-runs :program-hire))))
      (finally
        (d/close-room! room)))))

(deftest hire-splits-and-returns-a-conserved-resource-vector
  (let [[room conn] (resource-test-room :program-resources)
        team (roster/make-agent
              (roster/make-roster {:id :resource-team})
              {:id :worker
               :program {:kind :scripted :delay-ms 250 :reply :done}})]
    (try
      (ts/mint! room {:id (random-uuid)
                      :resources {resource/microdollars 10M}})
      (let [handle (spindel/with-world (:ctx room)
                     (program/hire! room team :worker
                                    {:task :work
                                     :resources {resource/microdollars 4M}}))]
        (is (wait-until #(= {resource/microdollars 4M}
                            (resource/run-balance room (program/run-id handle)))
                        wait-ms))
        (is (= {resource/microdollars 6M} (resource/balance room)))
        (is (= :completed
               (:run/status
                (spindel/with-world (:ctx room) @handle))))
        ;; Public completion is durability-first: unused authority has already
        ;; returned through the stable receipt before the handle resolves.
        (is (= {resource/microdollars 10M} (resource/balance room)))
        (is (= {} (resource/run-balance room (program/run-id handle)))))
      (finally
        (close-resource-test-room! room conn)))))

(deftest stable-resource-effects-retry-without-clock-drift
  (let [[room conn] (resource-test-room :program-resource-retry)
        mint-id (random-uuid)
        consume-id (random-uuid)
        run-id (random-uuid)
        trigger (d/message :test :_runs "retry resources" nil {:role :user})
        same-receipt? #(= (dissoc %1 :status) (dissoc %2 :status))]
    (try
      (let [mint-a (ts/mint! room {:id mint-id
                                   :resources {resource/microdollars 10M}})
            mint-b (ts/mint! room {:id mint-id
                                   :resources {resource/microdollars 10M}})]
        (is (same-receipt? mint-a mint-b)
            "mint retry returns the original durable receipt")
        (is (= :duplicate (:status mint-b))))
      (d/post! room trigger)
      (run/start! room :resource-test trigger nil {:id run-id})
      (let [grant-a (resource/allocate-run!
                     room run-id nil {resource/microdollars 6M})
            grant-b (resource/allocate-run!
                     room run-id nil {resource/microdollars 6M})]
        (is (same-receipt? (:receipt grant-a) (:receipt grant-b))
            "allocation uses the durable Run start instant")
        (is (= :duplicate (get-in grant-b [:receipt :status]))))
      (let [consume-a (resource/consume!
                       room run-id {:id consume-id
                                    :resources {resource/microdollars 2M}})
            consume-b (resource/consume!
                       room run-id {:id consume-id
                                    :resources {resource/microdollars 2M}})]
        (is (same-receipt? consume-a consume-b)
            "consume retry does not acquire a new timestamp")
        (is (= :duplicate (:status consume-b))))
      (let [close! #(do (lifecycle/close-wallet! room run-id)
                        (lifecycle/await-closed! room run-id wait-ms))
            close-a (close!)
            close-b (close!)]
        (is (= :sealed (:state close-a) (:state close-b))
            "a close request again finds the one seal")
        (is (= (:seal close-a) (:seal close-b))))
      (is (= {} (resource/run-balance room run-id)))
      (is (= {resource/microdollars 8M} (resource/balance room)))
      (run/finish! run-id :completed)
      (let [replay (resource/allocate-run!
                    room run-id nil {resource/microdollars 6M})]
        (is (= :duplicate (get-in replay [:receipt :status]))
            "the stable first grant remains replayable after termination")
        (is (thrown? clojure.lang.ExceptionInfo
                     (resource/allocate-run!
                      room run-id nil {resource/microdollars 5M}))
            "terminal replay still checks the complete command"))
      (finally
        (when (some #(= run-id (:run/id %)) (run/active-runs))
          (run/finish! run-id :cancelled {:reason :test-cleanup}))
        (close-resource-test-room! room conn)))))

(deftest terminal-run-cannot-receive-a-first-resource-grant
  (let [[room conn] (resource-test-room :program-terminal-first-grant)
        run-id (random-uuid)
        trigger (d/message :test :_runs "late allocation" nil {:role :user})]
    (try
      (ts/mint! room {:id (random-uuid)
                      :resources {resource/microdollars 10M}})
      (d/post! room trigger)
      (run/start! room :resource-test trigger nil {:id run-id})
      (run/finish! run-id :completed)
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"terminal Run cannot receive"
           (resource/allocate-run!
            room run-id nil {resource/microdollars 4M})))
      (is (nil? (room-store/-resource-receipt
                 (:store room) (resource/allocation-id run-id))))
      (is (= {resource/microdollars 10M} (resource/balance room)))
      (finally
        (close-resource-test-room! room conn)))))

(deftest terminalization-between-allocation-setup-and-commit-wins-atomically
  (let [[room conn] (resource-test-room :program-allocation-terminal-race)
        run-id (random-uuid)
        trigger (d/message :test :_runs "racing allocation" nil {:role :user})
        original-transact kontor-gate/transact-with-validation
        terminalized? (atom false)]
    (try
      (ts/mint! room {:id (random-uuid)
                      :resources {resource/microdollars 10M}})
      (d/post! room trigger)
      (run/start! room :resource-test trigger nil {:id run-id})
      ;; Force terminal persistence after allocate-run!'s optimistic Run read,
      ;; but before Datahike serializes the wallet/grant transaction.
      (with-redefs [kontor-gate/transact-with-validation
                    (fn [conn tx-data]
                      (when (compare-and-set! terminalized? false true)
                        (run/finish! run-id :completed))
                      (original-transact conn tx-data))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"terminal Run cannot receive"
             (resource/allocate-run!
              room run-id nil {resource/microdollars 4M}))))
      (is @terminalized?)
      (is (nil? (room-store/-resource-receipt
                 (:store room) (resource/allocation-id run-id))))
      (is (= {resource/microdollars 10M} (resource/balance room)))
      (finally
        (when (some #(= run-id (:run/id %)) (run/active-runs))
          (run/finish! run-id :cancelled {:reason :test-cleanup}))
        (close-resource-test-room! room conn)))))

(deftest ignored-owned-child-delays-parent-resource-settlement
  (let [[room conn] (resource-test-room :program-owned-child-resources)
        team (-> (roster/make-roster {:id :nested-resource-team})
                 (roster/make-agent
                  {:id :parent :program {:kind :scripted :reply :parent-done}})
                 (roster/make-agent
                  {:id :child :program {:kind :scripted :reply :child-done}}))
        parent-runtime (promise)
        status-key (keyword "dvergr.agent.program" "status")
        value-key (keyword "dvergr.agent.program" "value")
        execute-program
        (fn [_control-room work-room _run-id _chat-id agent _task _trigger rc]
          (if (= :parent (:agent/id agent))
            (spindel/task
             (deliver parent-runtime [rc work-room])
             (spindel/sleep 1500)
             {status-key :completed value-key :parent-done})
            (spindel/task
             (spindel/sleep 2500)
             {status-key :completed value-key :child-done})))]
    (try
      (ts/mint! room {:id (random-uuid)
                      :resources {resource/microdollars 10M}})
      (with-redefs-fn
        {#'program/execute-program execute-program}
        (fn []
          (spindel/with-world (:ctx room)
            (let [parent (program/hire!
                          room team :parent
                          {:task :coordinate
                           :resources {resource/microdollars 10M}})
                  [rc parent-work] (deref parent-runtime wait-ms
                                          [::timeout nil])
                  child (spindel/with-world (:ctx parent-work)
                          (#'program/own-child!
                           rc
                           #(do
                              (program/hire-in!
                               room parent-work team :child
                               {:task :delegated
                                :parent-run (program/run-id parent)
                                :resources {resource/microdollars 4M}}))))]
              (is (not= ::timeout rc))
              (is (= ::timeout (deref parent 1750 ::timeout))
                  "ignoring an owned handle cannot let the parent settle early")
              (is (= {} (resource/balance room)))
              (is (= {resource/microdollars 6M}
                     (resource/run-balance room (program/run-id parent))))
              (is (= {resource/microdollars 4M}
                     (resource/run-balance room (program/run-id child))))
              (is (= :child-done
                     (:run/value
                      (spindel/with-world (:ctx parent-work)
                        (deref child wait-ms ::timeout)))))
              (is (= :parent-done (:run/value (deref parent wait-ms ::timeout))))
              (is (= {resource/microdollars 10M} (resource/balance room)))
              (is (= {} (resource/run-balance room (program/run-id parent))))
              (is (= {} (resource/run-balance room (program/run-id child))))))))
      (finally
        (deliver parent-runtime [::closed nil])
        (close-resource-test-room! room conn)))))

(deftest cancellation-during-child-admission-retains-the-ownership-lease
  (let [[room conn] (resource-test-room :program-owned-child-cancel-race)
        team (-> (roster/make-roster {:id :cancel-race-team})
                 (roster/make-agent
                  {:id :parent :program {:kind :scripted :reply :parent-done}})
                 (roster/make-agent
                  {:id :child :program {:kind :scripted :reply :child-done}}))
        parent-runtime (promise)
        admission-entered (promise)
        release-admission (promise)
        status-key (keyword "dvergr.agent.program" "status")
        value-key (keyword "dvergr.agent.program" "value")
        execute-program
        (fn [_control-room work-room _run-id _chat-id agent _task _trigger rc]
          (if (= :parent (:agent/id agent))
            (spindel/task
             (deliver parent-runtime [rc work-room])
             (spindel/sleep 5000)
             {status-key :completed value-key :parent-done})
            (spindel/task
             (spindel/sleep 1000)
             {status-key :completed value-key :child-done})))]
    (try
      (ts/mint! room {:id (random-uuid)
                      :resources {resource/microdollars 10M}})
      (with-redefs-fn
        {#'program/execute-program execute-program}
        (fn []
          (spindel/with-world (:ctx room)
            (let [parent (program/hire!
                          room team :parent
                          {:task :coordinate
                           :resources {resource/microdollars 10M}})
                  [rc parent-work] (deref parent-runtime wait-ms
                                          [::timeout nil])
                  child-future
                  (future
                    (spindel/with-world (:ctx parent-work)
                      (#'program/own-child!
                       rc
                       #(do
                          (deliver admission-entered true)
                          @release-admission
                          (program/hire-in!
                           room parent-work team :child
                           {:task :delegated
                            :parent-run (program/run-id parent)
                            :resources {resource/microdollars 4M}})))))]
              (is (not= ::timeout rc))
              (is (= true (deref admission-entered wait-ms ::timeout)))
              (is (program/cancel! parent))
              (is (= ::timeout (deref parent 100 ::timeout))
                  "the admission reservation prevents early parent settlement")
              (deliver release-admission true)
              (let [child (deref child-future wait-ms ::timeout)]
                (is (not= ::timeout child))
                (is (run/cancel-requested? (program/run-id child)))
                (let [child-result
                      (spindel/with-world (:ctx parent-work)
                        (deref child wait-ms ::timeout))]
                  (is (= :cancelled (:run/status child-result))
                      (pr-str {:result child-result
                               :durable (program/observe room child)})))
                (is (= :cancelled (:run/status (deref parent wait-ms ::timeout))))
                (is (= {resource/microdollars 10M} (resource/balance room)))
                (is (= {} (resource/run-balance room (program/run-id parent))))
                (is (= {} (resource/run-balance room (program/run-id child)))))))))
      (finally
        (deliver parent-runtime [::closed nil])
        (deliver admission-entered false)
        (deliver release-admission true)
        (close-resource-test-room! room conn)))))

(deftest failed-resource-admission-starts-no-agent-effect
  (let [[room conn] (resource-test-room :program-resource-refusal)
        team (test-roster)]
    (try
      (ts/mint! room {:id (random-uuid)
                      :resources {resource/microdollars 3M}})
      (is (thrown? Throwable
                   (spindel/with-world (:ctx room)
                     (program/hire! room team :analyst
                                    {:task :too-expensive
                                     :resources {resource/microdollars 4M}}))))
      (is (= {resource/microdollars 3M} (resource/balance room)))
      (let [[trigger :as messages] (d/messages room {:limit 10})]
        (is (= 1 (count messages)))
        (is (= [:repl :_runs]
               ((juxt :from :to) trigger)))
        (is (empty? (filter #(= :analyst (:from %)) messages))
            "resource refusal starts no candidate effect"))
      (is (empty? (run/active-runs :program-resource-refusal)))
      (let [failed (first (room-store/-list-runs (:store room) (:id room)
                                                 {:limit 1}))]
        (is (= :failed (:run/status failed)))
        (is (= :resource-allocation-failed (:run/reason failed)))
        (is (= (:run/trigger failed)
               (:id (first (d/messages room {:limit 1}))))))
      (finally
        (close-resource-test-room! room conn)))))

(deftest committed-resource-admission-error-returns-the-stable-grant
  (let [[room conn] (resource-test-room :program-resource-uncertain-commit)
        team (test-roster)
        allocate! resource/allocate-run!]
    (try
      (ts/mint! room {:id (random-uuid)
                      :resources {resource/microdollars 3M}})
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"lost allocation acknowledgement"
           (with-redefs
            [resource/allocate-run!
             (fn [& args]
               (apply allocate! args)
               ;; Simulate transport/process acknowledgement loss after the
               ;; PResourceStore transaction and stable receipt committed.
               (throw (ex-info "lost allocation acknowledgement" {})))]
             (spindel/with-world (:ctx room)
               (program/hire! room team :analyst
                              {:task :uncertain-allocation
                               :resources {resource/microdollars 2M}})))))
      (let [[failed] (run/runs room)
            run-id (:run/id failed)]
        (is (= :failed (:run/status failed)))
        (is (= :resource-allocation-failed (:run/reason failed)))
        (is (some? (room-store/-resource-receipt
                    (:store room) (resource/allocation-id run-id)))
            "the simulated failure happened after a durable allocation")
        (is (= {} (resource/run-balance room run-id)))
        (is (= {resource/microdollars 3M} (resource/balance room)))
        (is (empty? (filter #(= :analyst (:from %))
                            (d/messages room {:limit 10})))
            "candidate execution never starts after admission failure")
        (is (empty? (run/active-runs (:id room)))))
      (finally
        (close-resource-test-room! room conn)))))

(deftest prepared-run-setup-failure-with-resources-terminalizes-without-a-wallet
  (let [[room conn] (resource-test-room :program-setup-resource-failure)
        team (test-roster)]
    (try
      (let [handle
            (spindel/with-world (:ctx room)
              (program/hire-prepared-in!
               room room team :analyst
               {:task :fixture-fails
                :resources {resource/microdollars 1M}}
               (fn [_]
                 (throw (ex-info "fixture failed" {})))))
            result (spindel/with-world (:ctx room)
                     (deref handle wait-ms ::timeout))
            durable (program/observe room handle)]
        (is (not= ::timeout result))
        (is (= :failed (:run/status result)))
        (is (= :world-setup-failed (:run/reason durable)))
        (is (= (:run/reason durable) (:run/reason result)))
        (is (= :discarded (:run/settlement-status durable)))
        (is (= {} (resource/balance room)))
        (is (empty? (run/active-runs (:id room)))))
      (finally
        (close-resource-test-room! room conn)))))

(deftest prepared-run-resource-refusal-terminalizes-without-candidate-effects
  (let [[room conn] (resource-test-room :program-prepared-resource-refusal)
        team (test-roster)]
    (try
      (let [handle
            (spindel/with-world (:ctx room)
              (program/hire-prepared-in!
               room room team :analyst
               {:task :too-expensive
                :resources {resource/microdollars 1M}}
               (constantly nil)))
            result (spindel/with-world (:ctx room)
                     (deref handle wait-ms ::timeout))
            durable (program/observe room handle)]
        (is (not= ::timeout result))
        (is (= :failed (:run/status result)))
        (is (= :resource-allocation-failed (:run/reason durable)))
        (is (= :discarded (:run/settlement-status durable)))
        (is (= {} (resource/balance room)))
        (is (empty? (filter #(= :analyst (:from %))
                            (d/messages room {:limit 10})))
            "resource refusal starts no candidate program")
        (is (empty? (run/active-runs (:id room)))))
      (finally
        (close-resource-test-room! room conn)))))

(deftest prepared-resource-allocation-does-not-block-the-spindel-drain
  (let [room (test-room :program-prepared-resource-drain)
        team (test-roster)
        allocation-entered (promise)
        release-allocation (promise)
        drain-progress (promise)]
    (try
      (with-redefs
       [resource/allocate-run!
        (fn [& _]
          (deliver allocation-entered true)
          @release-allocation
          {:receipt :committed})
        resource/run-balance (fn [& _] {})]
        (let [handle
              (spindel/with-world (:ctx room)
                (program/hire-prepared-in!
                 room room team :analyst
                 {:task :allocated-off-drain
                  :resources {resource/microdollars 1M}}
                 (constantly nil)))]
          (is (= true (deref allocation-entered wait-ms ::timeout)))
          (spindel/with-world (:ctx room)
            (spindel/task (deliver drain-progress true)))
          (is (= true (deref drain-progress wait-ms ::timeout))
              "the Room execution context remains reactive during allocation")
          (deliver release-allocation true)
          (is (= :completed
                 (:run/status
                  (spindel/with-world (:ctx room)
                    (deref handle wait-ms ::timeout)))))))
      (finally
        (deliver release-allocation true)
        (d/close-room! room)))))

(deftest settlement-policy-controls-the-isolated-run-world
  (let [room (test-room :program-settlement)
        team (test-roster)]
    (try
      (testing "review retains an inspectable fork after execution"
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire! room team :analyst
                                      {:task "proposal" :settlement :review}))
              result (spindel/with-world (:ctx room) @handle)
              durable (program/observe room handle)
              fork (spindel/with-world (:ctx room)
                     (registry/lookup (:run/world durable)))]
          (is (thrown? clojure.lang.ExceptionInfo
                       (harness/abandon-automatic! room (:run/id durable))))
          (is (= :completed (:run/status result)))
          (is (= :review (:run/settlement-status result)))
          (is (= :review (:run/settlement-status durable)))
          (is (= (:run/id durable) (some-> fork :meta deref :run-id)))
          (is (= :open (:fork/status (d/fork-descriptor fork))))
          (is (d/room-closed? fork) "a reviewed Run world's runtime ended with its Run")
          (let [action (spindel/with-world (:ctx room)
                         (forks/merge! fork))]
            (is (:ok? action) (pr-str action)))
          (is (= :merged (:fork/status (d/fork-descriptor fork))))
          (is (= :merged (:run/settlement-status
                          (program/observe room handle))))))
      (testing "review authority can be promoted to durable governance"
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire! room team :analyst
                                      {:task "governed proposal" :settlement :review}))
              _result (spindel/with-world (:ctx room) @handle)
              durable (program/observe room handle)
              fork (spindel/with-world (:ctx room)
                     (registry/lookup (:run/world durable)))
              proposal-id (random-uuid)
              prepared (atom nil)
              transfer (forks/adopt! fork proposal-id {:prepare! #(reset! prepared %)})]
          (is (:ok? transfer) (pr-str transfer))
          (is (= proposal-id (:fork/owner @prepared)))
          (is (= :adopted (:run/settlement-status
                           (program/observe room handle))))
          (is (identical? fork (registry/lookup (:run/world durable)))
              "an adopted Run world stays addressable and reviewable (D3)")
          ;; The governance owner, not the detached Run world, now settles it.
          (is (thrown? clojure.lang.ExceptionInfo (d/discard fork)))
          (is (= :committed (get-in (forks/settle-adoption! transfer :discard)
                                    [:fork/settlement :status])))
          (is (true? (forks/release-adoption! transfer)))))
      (testing "discard removes a successful work plane"
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire! room team :analyst
                                      {:task "ephemeral" :settlement :discard}))
              result (spindel/with-world (:ctx room) @handle)
              durable (program/observe room handle)]
          (is (= :discarded (:run/settlement-status result)))
          (is (= :policy (:run/settlement-reason durable)))
          (is (spindel/with-world (:ctx room)
                (nil? (registry/lookup (:run/world durable)))))))
      (finally
        (d/close-room! room)))))

(deftest run-handles-compose-through-spindel-await
  (let [room (test-room :program-compose)
        team (test-roster)]
    (try
      (spindel/with-world (:ctx room)
        (let [a (program/hire! room team :analyst {:task "research"})
              b (program/hire! room team :reviewer {:task {:review "claim"}})
              joined (spindel/task
                      [(-> (spindel/await (program/result a)) :run/value)
                       (-> (spindel/await (program/result b)) :run/value)])]
          (is (= ["evidence" {:review "claim"}] (spindel/value joined)))))
      (finally
        (d/close-room! room)))))

(deftest recursive-hire-separates-control-room-from-immediate-world-parent
  (let [control-room (test-room :program-recursive-control)
        parent-run (:run/id (run/start! control-room :orchestrator (random-uuid) nil))
        parent-world (spindel/with-world (:ctx control-room)
                       (world/open! control-room parent-run :review))
        work-parent (:work parent-world)
        team (test-roster)]
    (try
      (let [handle (spindel/with-world (:ctx work-parent)
                     (program/hire-in! control-room work-parent team :analyst
                                       {:task "nested"
                                        :parent-run parent-run
                                        :settlement :review}))
            result (spindel/with-world (:ctx work-parent) @handle)
            durable (program/observe control-room handle)
            child-world (spindel/with-world (:ctx work-parent)
                          (registry/lookup (:run/world durable)))]
        (is (= :completed (:run/status result)))
        (is (= parent-run (:run/parent durable)))
        (is (= (:id control-room) (:run/room handle)))
        (is (= (:id work-parent) (:parent-id child-world))
            "the nested world settles only into its immediate parent")
        (is (= (:run/id durable) (:run-id @(:meta child-world))))
        (spindel/with-world (:ctx work-parent)
          (d/discard child-world)))
      (finally
        (run/await-family! control-room parent-run)
        (run/finish! parent-run :completed)
        (spindel/with-world (:ctx control-room)
          (d/discard work-parent))
        (d/close-room! control-room)))))

(deftest a-protocol-run-spends-its-own-dispatch-admissions
  ;; A protocol (an environment's conversation, a benchmark's model step) is
  ;; the Run's program, so its model calls are governed like an LLM program's:
  ;; under the worker's binding, and on any other thread through the explicit
  ;; `:model-scope` the protocol is given.
  (let [[room conn] (resource-test-room (keyword (str "dispatch-protocol-" (random-uuid))))
        called (atom 0)
        seen (atom nil)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :model-policy {:provider :test :model "stub"}
                                 :program {:kind :llm :max-model-steps 1}})
        request! (fn []
                   (binding [gateway/*request-fn* (fn [_] (swap! called inc) {:status 200})]
                     (gateway/request! {:url "https://model.test/responses"
                                        :credentials (gateway/static-credentials
                                                      :test {} #{"https://model.test"})})))
        protocol {:run (fn [{:keys [model-scope]}]
                         (reset! seen {:bound resource/*model-scope* :given model-scope})
                         (request!)
                         ;; a Room participant or a future: no conveyed binding
                         (let [failure (promise)
                               t (Thread. (fn []
                                            (try (binding [resource/*model-scope* model-scope]
                                                   (request!))
                                                 (deliver failure nil)
                                                 (catch Throwable e (deliver failure e)))))]
                           (.start t)
                           (when-let [e @failure] (throw e)))
                         {:done true})}
        run! (fn [opts]
               (let [handle (spindel/with-world (:ctx room)
                              (program/hire-prepared-in! room room team :candidate
                                                         (merge {:task "protocol" :settlement :discard} opts)
                                                         nil protocol))
                     owned (spindel/with-world (:ctx room) (program/owned-result handle))]
                 (try (spindel/value owned 30000 ::timeout) (catch Throwable t t))))]
    (try
      (resource/install-unit! room {:symbol resource/model-dispatches
                                    :name "Dispatch admission" :precision 0})
      (ts/mint! room {:id (random-uuid) :resources {resource/model-dispatches 5M}})
      (testing "with a wallet, both calls are admitted against it"
        (let [result (run! {:resources {resource/model-dispatches 3M}})]
          (is (= :completed (:run/status result)) (pr-str result))
          (is (= {:done true} (:run/value result)))
          (is (some? (:bound @seen)))
          (is (= (:run-id (:bound @seen)) (:run-id (:given @seen))))
          (is (= 2 @called))
          (is (= {resource/model-dispatches 3M} (resource/balance room))
              "two of three allocated admissions were spent, one came back")))
      (testing "a third call is refused before it reaches the provider"
        (reset! called 0)
        (let [result (run! {:resources {resource/model-dispatches 1M}})]
          (is (= 1 @called) "the second request was not admitted")
          (is (= :failed (:run/status result)))))
      (testing "without a wallet the protocol is unscoped, as an LLM program is"
        (reset! called 0)
        (let [result (run! {})]
          (is (= :completed (:run/status result)))
          (is (nil? (:bound @seen)))
          (is (nil? (:given @seen)))
          (is (= 2 @called))))
      (finally (close-resource-test-room! room conn)))))

(deftest trusted-preparation-registers-an-affine-cleanup-stack
  (let [room (test-room :program-preparation-cleanup-stack)
        team (test-roster)
        cleaned (atom [])]
    (try
      (spindel/with-world (:ctx room)
        (let [handle
              (program/hire-prepared-in!
               room room team :analyst
               {:task :work :settlement :discard}
               (fn [{register! :register-cleanup!}]
                 (register! #(swap! cleaned conj :first))
                 (register! #(swap! cleaned conj :second))))
              result @handle]
          (is (= :completed (:run/status result)))
          (is (= [:second :first] @cleaned)
              "live resources unwind in reverse acquisition order")
          (is (= :discarded (:run/settlement-status result)))))
      (finally
        (d/close-room! room)))))

(deftest one-cleanup-failure-does-not-leak-the-rest-of-the-stack
  (let [room (test-room :program-preparation-cleanup-failure)
        team (test-roster)
        cleaned (atom [])]
    (try
      (spindel/with-world (:ctx room)
        (let [handle
              (program/hire-prepared-in!
               room room team :analyst
               {:task :work :settlement :discard}
               (fn [{register! :register-cleanup!}]
                 (register! #(swap! cleaned conj :first))
                 (register!
                  #(do (swap! cleaned conj :second)
                       (throw (ex-info "second cleanup failed" {}))))))
              result @handle]
          (is (= :failed (:run/status result)))
          (is (= "second cleanup failed" (:run/error result)))
          (is (= [:second :first] @cleaned)
              "cleanup errors are collected only after every lease unwinds")
          (is (= :discarded (:run/settlement-status result)))))
      (finally
        (d/close-room! room)))))

(deftest cleanup-admission-does-not-reopen-between-stack-entries
  (let [rc (#'program/run-context nil (random-uuid) {})
        ran (atom [])]
    (#'program/register-cleanup! rc #(swap! ran conj :older))
    (#'program/register-cleanup! rc #(do (swap! ran conj :newer)
                                         ;; a cleanup that tries to add another
                                         (#'program/register-cleanup! rc (constantly :late))))
    (let [error (#'program/run-cleanups! rc)]
      (is (= [:newer :older] @ran) "every registered cleanup runs, last first")
      (is (re-find #"Cleanup registered after the Run's cleanups began" (ex-message error))
          "registration closed when the cleanups began; the refusal is the Run's cleanup error"))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cleanup registered after"
                          (#'program/register-cleanup! rc (constantly :later))))
    (is (nil? (#'program/run-cleanups! rc)) "nothing runs twice")))

(deftest cancelled-live-setup-worker-can-register-before-first-cleanup-claim
  ;; K3: a cancelled setup's host work that does not stop on interrupt is
  ;; joined before the Run's cleanups run, so what it registers on its way
  ;; out is cleaned up too.
  (let [room (test-room :program-cleanup-live-handback)
        team (test-roster)
        entered (promise)
        cleaned (promise)
        release-worker (java.util.concurrent.CountDownLatch. 1)]
    (try
      (spindel/with-world (:ctx room)
        (let [handle (program/hire-prepared-in!
                      room room team :analyst {:task :work :settlement :discard}
                      (fn [{register! :register-cleanup!}]
                        (deliver entered true)
                        (loop []
                          (when (pos? (.getCount release-worker))
                            (when-not (try (.await release-worker) true
                                           (catch InterruptedException _ false))
                              (recur))))
                        (register! #(deliver cleaned true))))]
          (is (= true (deref entered wait-ms ::timeout)))
          (is (true? (program/cancel! handle)))
          (is (= ::pending (deref cleaned 100 ::pending)))
          (is (= ::timeout (deref handle 100 ::timeout)) "the Run ends only once its setup joined")
          (.countDown release-worker)
          (let [result (deref handle wait-ms ::timeout)]
            (is (= :cancelled (:run/status result)))
            (is (= true (deref cleaned wait-ms ::timeout))))))
      (finally
        (.countDown release-worker)
        (d/close-room! room)))))

(deftest native-run-supervision-does-not-depend-on-clojure-send-off
  (let [room (test-room :program-native-executor-isolation)
        team (test-roster)
        cleaned (promise)
        original-executor clojure.lang.Agent/soloExecutor
        ^ExecutorService rejecting-executor (Executors/newSingleThreadExecutor)]
    ;; An already-shut-down executor rejects every future/send-off submission.
    ;; Before Dvergr owned its native supervision executor, either prepared work
    ;; or the blocking finalizer passed through Agent/soloExecutor and this Run
    ;; could not reach a durable terminal result.
    (.shutdownNow rejecting-executor)
    (try
      (set-agent-send-off-executor! rejecting-executor)
      (spindel/with-world (:ctx room)
        (let [handle (program/hire-prepared-in!
                      room room team :analyst
                      {:task :work :settlement :discard}
                      (fn [{register! :register-cleanup!}]
                        (register! #(deliver cleaned true))))
              ;; Keep a finite envelope while testing executor independence
              ;; rather than scheduler latency under the full suite.
              result (deref handle wait-ms ::timeout)]
          (is (= :completed (:run/status result)))
          (is (= :discarded (:run/settlement-status result)))
          (is (= true (deref cleaned wait-ms ::timeout)))
          (is (empty? (run/active-runs (:id room))))))
      (finally
        (set-agent-send-off-executor! original-executor)
        (.shutdownNow rejecting-executor)
        (d/close-room! room)))))

(deftest cancellation-unwinds-every-resource-acquired-during-preparation
  (let [room (test-room :program-preparation-cleanup-cancel)
        team (test-roster)
        entered (promise)
        cleaned (atom [])]
    (try
      (spindel/with-world (:ctx room)
        (let [handle
              (program/hire-prepared-in!
               room room team :analyst
               {:task :work :settlement :discard}
               (fn [{register! :register-cleanup!}]
                 (register! #(swap! cleaned conj :first))
                 (register! #(swap! cleaned conj :second))
                 (deliver entered true)
                 (Thread/sleep (* 4 wait-ms))))]
          (is (= true (deref entered wait-ms ::timeout)))
          (is (true? (program/cancel! handle)))
          (let [result (deref handle wait-ms ::timeout)]
            (is (= :cancelled (:run/status result)))
            (is (= [:second :first] @cleaned))
            (is (= :discarded (:run/settlement-status result))))))
      (finally
        (d/close-room! room)))))

(deftest cancellation-awaits-physical-allocation-exit-before-cleanup
  (let [room (test-room :program-preparation-cleanup-body-fence)
        team (test-roster)
        allocation-entered (promise)
        release-allocation (java.util.concurrent.CountDownLatch. 1)
        allocation-returned (promise)
        cleanup-entered (promise)]
    (try
      (with-redefs [resource/allocate-run!
                    (fn [& _]
                      ;; Allocation is now a supervised worker. Model an I/O
                      ;; operation that cannot physically stop on interruption:
                      ;; graph cancellation must not release its resources yet.
                      (deliver allocation-entered true)
                      (loop []
                        (let [released?
                              (try
                                (.await release-allocation)
                                true
                                (catch InterruptedException _ false))]
                          (when-not released? (recur))))
                      (deliver allocation-returned true))
                    resource/run-balance (fn [& _] {})]
        (spindel/with-world (:ctx room)
          (let [handle
                (program/hire-prepared-in!
                 room room team :analyst
                 {:task :work :settlement :discard
                  :resources {resource/microdollars 1M}}
                 (fn [{register! :register-cleanup!}]
                   (register! #(deliver cleanup-entered true))))]
            ;; These positive waits tolerate a loaded randomized suite. The
            ;; bounded negative wait below is the actual ordering assertion.
            (is (= true (deref allocation-entered wait-ms ::timeout)))
            (is (true? (program/cancel! handle)))
            (is (= ::timeout (deref cleanup-entered 500 ::timeout))
                "sealing cancellation is not permission to release a resource")
            (is (not (realized? allocation-returned)))
            (.countDown release-allocation)
            (is (= true (deref allocation-returned wait-ms ::timeout)))
            (let [result (deref handle wait-ms ::timeout)]
              (is (= :cancelled (:run/status result)))
              (is (= true (deref cleanup-entered wait-ms ::timeout)))
              (is (= :discarded (:run/settlement-status result)))))))
      (finally
        ;; Never strand the Room executor if an earlier assertion fails.
        (.countDown release-allocation)
        (d/close-room! room)))))

(deftest cancellation-is-targeted-and-acknowledged
  (let [room (test-room :program-cancel)
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 500 :reply "too late"}})]
    (try
      (spindel/with-world (:ctx room)
        (let [handle (program/hire! room team :slow {:task "stop"})]
          (is (some? (program/observe room handle))
              "hire! returns only after durable admission")
          (is (program/cancel! handle))
          (is (= :cancelled (:run/status @handle)))
          (is (= :cancelled (:run/status (program/observe room handle))))
          (is (empty? (filter #(= (program/run-id handle)
                                  (get-in % [:metadata :run-id]))
                              (d/messages room {:limit 10}))))))
      (finally
        (d/close-room! room)))))

(deftest structural-parent-is-explicit
  (let [room (test-room :program-parent)
        team (test-roster)
        parent-id (:run/id (run/start! room :orchestrator (random-uuid) nil))]
    (try
      (spindel/with-world (:ctx room)
        (let [handle (program/hire! room team :analyst
                                    {:task "child" :parent-run parent-id})]
          @handle
          (is (= parent-id (:run/parent (program/observe room handle))))))
      (finally
        (run/await-family! room parent-id)
        (run/finish! parent-id :completed)
        (d/close-room! room)))))

(deftest hire-validates-the-effect-envelope-before-starting
  (let [room (test-room :program-validation)
        team (test-roster)]
    (try
      (spindel/with-world (:ctx room)
        (is (thrown? clojure.lang.ExceptionInfo
                     (program/hire! room team :missing {:task "work"})))
        (is (thrown? clojure.lang.ExceptionInfo
                     (program/hire! room team :analyst {})))
        (is (thrown? clojure.lang.ExceptionInfo
                     (program/hire! room team :analyst
                                    {:task "work" :metadata {:callback identity}})))
        (is (thrown? clojure.lang.ExceptionInfo
                     (program/hire!
                      room
                      (roster/make-agent
                       (roster/make-roster)
                       {:id :typo :program {:kind :scripted :repy "missed"}})
                      :typo {:task "work"})))
        (is (empty? (run/active-runs (:id room))))
        (is (empty? (d/messages room {:limit 10}))))
      (finally
        (d/close-room! room)))))

(deftest closed-admission-rejects-hire-before-posting
  (let [room (test-room :program-admission-closed)
        team (test-roster)
        posts (atom 0)]
    (try
      (run/close-room-admission! room)
      (with-redefs [d/post! (fn [& _] (swap! posts inc))]
        (spindel/with-world (:ctx room)
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"admission is closed"
               (program/hire! room team :analyst {:task "too late"})))))
      (is (zero? @posts))
      (is (empty? (run/active-runs (:id room))))
      (is (empty? (d/messages room {:limit 10})))
      (finally
        (d/close-room! room)))))

(deftest teardown-cannot-miss-a-hire-between-admission-and-trigger-post
  (let [room (test-room :program-admission-race)
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 500 :reply "too late"}})
        entered-post (promise)
        release-post (promise)
        original-post d/post!]
    (try
      (with-redefs [d/post! (fn [target message]
                              (deliver entered-post true)
                              @release-post
                              (original-post target message))]
        (let [hire-future
              (future
                (spindel/with-world (:ctx room)
                  (program/hire! room team :slow {:task "racing close"})))
              _ (is (= true (deref entered-post wait-ms ::timeout)))
              admitted-id (:run/id (first (run/active-runs (:id room))))
              close-future (future (d/close-room! room))]
          (is (wait-until #(run/cancel-requested? admitted-id) wait-ms)
              "close fenced admission and found the reserved Run")
          (is (false? (realized? close-future))
              "teardown waits for the admitted Run")
          (deliver release-post true)
          ;; The close released the room's world (L2) while the hire posted
          ;; its trigger: the post fails and the hire ends its admitted Run
          ;; itself, so the close finds it terminal and no Run is orphaned.
          (let [outcome (try (deref hire-future wait-ms ::timeout)
                             (catch java.util.concurrent.ExecutionException e (.getCause e)))]
            (is (not= ::timeout outcome))
            (is (nil? (deref close-future wait-ms ::timeout)))
            (is (contains? #{:cancelled :failed}
                           (:run/status (run/run room admitted-id))))
            (is (empty? (run/active-runs (:id room)))))))
      (finally
        (deliver release-post true)
        (d/close-room! room)))))

(deftest a-trigger-posted-just-before-the-close-releases-the-world-still-ends-the-run
  ;; The other order of the race above: the trigger post lands, then the
  ;; close releases the room's world before the hire made the rest of its
  ;; handle. The admitted Run must still end (here by the hire itself), or the
  ;; close waits for it forever.
  (let [room (test-room :program-admission-race-late)
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 500 :reply "too late"}})
        entered-post (promise)
        release-post (promise)
        posted (promise)
        released (promise)
        original-post d/post!
        original-cancel @#'d/cancel-room!]
    (try
      (with-redefs-fn {#'d/post! (fn [target message]
                                   (deliver entered-post true)
                                   @release-post
                                   (let [r (original-post target message)]
                                     (deliver posted true)
                                     ;; the close releases the world now
                                     (deref released wait-ms nil)
                                     r))
                       ;; the close releases the world once the trigger landed
                       #'d/cancel-room! (fn [& args]
                                          (deref posted wait-ms nil)
                                          (try (apply original-cancel args)
                                               (finally (deliver released true))))}
        (fn []
          (let [hire-future
                (future
                  (spindel/with-world (:ctx room)
                    (program/hire! room team :slow {:task "racing close"})))
                _ (is (= true (deref entered-post wait-ms ::timeout)))
                admitted-id (:run/id (first (run/active-runs (:id room))))
                close-future (future (d/close-room! room))]
            (is (wait-until #(run/cancel-requested? admitted-id) wait-ms))
            (deliver release-post true)
            (is (= true (deref released wait-ms ::timeout)))
            (let [outcome (try (deref hire-future wait-ms ::timeout)
                               (catch java.util.concurrent.ExecutionException e (.getCause e)))]
              (is (not= ::timeout outcome))
              (is (nil? (deref close-future wait-ms ::timeout)) "the close is not left waiting")
              (is (contains? #{:cancelled :failed}
                             (:run/status (run/run room admitted-id))))
              (is (empty? (run/active-runs (:id room))))))))
      (finally
        (deliver release-post true)
        (deliver posted true)
        (deliver released true)
        (when (registry/lookup (:id room)) (d/close-room! room))))))

(deftest structured-race-cancels-the-losing-run-spin
  (let [room (test-room :program-race)
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 500 :reply "too late"}})]
    (try
      (spindel/with-world (:ctx room)
        (dotimes [_ 10]
          (let [handle (program/hire! room team :slow {:task "race"})]
            (is (= :winner (spindel/value (spindel/task (spindel/await-any [(spindel/task :winner)
                                                                            (program/owned-result handle)])))))
            (is (= :cancelled (terminal-status room handle)))))
        ;; a cancelled Run's durable status is written before its live
        ;; lease is released: no Run stays active, eventually
        (is (wait-until #(empty? (run/active-runs (:id room))) wait-ms)))
      (finally
        (d/close-room! room)))))

(deftest an-owning-consumer-cancelled-before-it-starts-cancels-its-run
  ;; The window a decided race leaves: the consumer form of `owned-result` is
  ;; cancelled before its body awaits anything. Lost, the Run would finish and
  ;; settle as if it had won.
  (let [room (test-room :program-owned-consumer-window)
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 2000 :reply "too late"}})]
    (try
      (spindel/with-world (:ctx room)
        (dotimes [_ 5]
          (let [handle (program/hire! room team :slow {:task "race"})
                consumer (program/owned-result (random-uuid) handle)]
            (spindel/cancel-task! consumer)
            (is (= :cancelled (terminal-status room handle)))))
        ;; the durable :cancelled is written before the live lease is
        ;; released: no Run stays active, eventually
        (is (wait-until #(empty? (run/active-runs (:id room))) wait-ms)))
      (finally
        (d/close-room! room)))))

(deftest nested-structured-race-settles-the-losing-run
  (let [room (test-room :program-nested-race)
        team (-> (roster/make-roster)
                 (roster/make-agent
                  {:id :fast
                   :program {:kind :scripted :delay-ms 10 :reply :fast}})
                 (roster/make-agent
                  {:id :slow
                   :program {:kind :scripted :delay-ms 5000 :reply :slow}}))]
    (try
      (spindel/with-world (:ctx room)
        (let [fast (program/hire! room team :fast {:task :solve})
              slow (program/hire! room team :slow {:task :solve})]
          (is (= :fast
                 (:run/value
                  (spindel/value
                   (spindel/task
                    (spindel/await-any [(program/owned-result fast)
                                        (program/owned-result slow)]))))))
          (is (= :cancelled (terminal-status room slow)))
          (is (= :completed (:run/status (program/observe room fast))))
          (is (wait-until #(empty? (run/active-runs (:id room))) wait-ms))))
      (finally
        (d/close-room! room)))))

(deftest passive-result-observers-do-not-own-the-shared-run
  (let [room (test-room :program-passive-observers)
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 75 :reply "shared"}})]
    (try
      (spindel/with-world (:ctx room)
        (let [handle (program/hire! room team :slow {:task "observe"})
              observer (fn [] (spindel/task (spindel/await (program/result handle))))]
          (is (= :winner (spindel/value (spindel/task (spindel/await-any [(spindel/task :winner) (observer)])))))
          (is (= "shared" (:run/value (spindel/value (observer)))))
          (is (= :completed (:run/status (program/observe room handle))))))
      (finally
        (d/close-room! room)))))

(deftest terminal-persistence-retries-without-losing-the-result
  (let [delegate (memory/make)
        unavailable? (atom true)
        room (d/make-room {:id :program-terminal-retry :ctx (rctx/world)
                           :store (fail-terminal-store delegate unavailable?)})
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker :program {:kind :scripted :reply "durable"}})]
    (try
      (spindel/with-world (:ctx room)
        (let [handle (program/hire! room team :worker {:task "persist"})]
          (is (= ::timeout (deref handle 100 ::timeout))
              "completion remains unresolved while its terminal receipt fails")
          (is (= :running (:run/status (program/observe room handle))))
          (is (= 1 (count (run/active-runs (:id room))))
              "the live lease makes the recovery boundary observable")
          (reset! unavailable? false)
          (is (= "durable" (:run/value (deref handle wait-ms ::timeout))))
          (is (= :completed (:run/status (program/observe room handle))))
          (is (empty? (run/active-runs (:id room))))))
      (finally
        (reset! unavailable? false)
        (d/close-room! room)))))

(deftest direct-program-input-does-not-wake-a-same-id-participant
  (let [room (test-room :program-routing)
        team (test-roster)
        deliveries (atom 0)]
    (try
      (spindel/with-world (:ctx room)
        (d/join room
                (d/participant
                 {:id :analyst
                  :on-message (fn [_ _] (swap! deliveries inc) nil)}))
        @(program/hire! room team :analyst {:task "direct"})
        (Thread/sleep 25)
        (is (zero? @deliveries)))
      (finally
        (d/close-room! room)))))

(deftest room-scoped-cancellation-rejects-another-rooms-run-id
  (let [a (test-room :program-room-a)
        b (test-room :program-room-b)
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 500 :reply "done"}})]
    (try
      (let [handle (spindel/with-world (:ctx b)
                     (program/hire! b team :slow {:task "private"}))]
        (is (false? (program/cancel! a (program/run-id handle))))
        (is (true? (program/cancel! b (program/run-id handle))))
        (spindel/with-world (:ctx b) @handle)
        (is (= :cancelled (:run/status (program/observe b handle)))))
      (finally
        (d/close-room! a)
        (d/close-room! b)))))

(deftest live-handles-reject-cross-fork-observation
  (let [room (test-room :program-context-owner)
        team (test-roster)
        ;; a host fork of the room's world: not the world that hired the Run
        fork-ctx (spindel/fork! (:ctx room))]
    (try
      (let [handle (spindel/with-world (:ctx room)
                     (program/hire! room team :analyst {:task "owned"}))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"another world"
             (spindel/with-world fork-ctx
               (program/result handle))))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"another world"
             (spindel/with-world fork-ctx
               (program/cancel! handle))))
        (spindel/with-world (:ctx room)
          (is (= :completed (:run/status @handle)))))
      (finally
        (spindel/release-world! fork-ctx)
        (d/close-room! room)))))

(deftest discarding-an-isolated-fork-settles-hired-runs-first
  (let [parent (test-room :program-fork-parent)
        fork (d/fork-room parent {:isolation :ctx})
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 10000 :reply "too late"}})
        events (atom [])
        watch-key (Object.)]
    (run/watch-runs! watch-key #(swap! events conj %))
    (try
      (let [handle (spindel/with-world (:ctx fork)
                     (program/hire! fork team :slow {:task "discard"}))
            id (program/run-id handle)]
        (let [dispose settlement/dispose-children!
              active-at-disposal (atom ::not-disposed)]
          (with-redefs [settlement/dispose-children!
                        (fn [world reason timeout]
                          (when (identical? world (:ctx fork))
                            (reset! active-at-disposal (mapv :run/id (run/active-runs (:id fork)))))
                          (dispose world reason timeout))]
            (d/discard fork))
          (is (= [] @active-at-disposal) "The Run settles its own work fork before traversal"))
        (is (empty? (run/active-runs (:id fork))))
        (is (= :cancelled
               (some (fn [{:keys [type run]}]
                       (when (and (= :run/finished type)
                                  (= id (:run/id run)))
                         (:run/status run)))
                     @events)))
        (is (spindel/with-world (:ctx parent)
              (nil? (registry/lookup (:id fork))))))
      (finally
        (run/unwatch-runs! watch-key)
        (d/close-room! parent)))))

(deftest closing-a-room-settles-its-program-runs-before-closing-spindel
  (let [room (test-room :program-close)
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 500 :reply "too late"}})
        handle (spindel/with-world (:ctx room)
                 (program/hire! room team :slow {:task "close"}))]
    (d/close-room! room)
    (is (empty? (run/active-runs (:id room))))
    (is (= :cancelled (:run/status (program/observe room handle))))
    (is (nil? (d/close-room! room)) "close remains idempotent")))

(deftest the-delegate-tool-funds-the-child-it-hires-in-a-paid-run
  (let [room (test-room :delegate-funding)
        hired (atom nil)
        host-options (atom nil)
        ceiling (assoc (#'program/child-program-authority (random-uuid) nil)
                       :experiment-capabilities {})]
    (try
      (with-redefs-fn
        {#'program/hire-in! (fn [_ _ _ _ opts host] (reset! hired opts)
                              (reset! host-options host)
                              (delay {:run/status :completed :run/value "ok"}))}
        #(#'tools/delegate-agent!
          {:task "summarize" :budget 0.25}
          {:room room :control-room room :execution-ctx (:ctx room)
           :run-id (:parent-run ceiling) :agent-program-ceiling (dissoc ceiling :own-child!)
           :model-policy {:provider :openai :model "gpt-5.6-luna"}}
          :automatic))
      (is (= {resource/microdollars 250000M resource/model-dispatches 64M}
             (:resources @hired))
          "its budget in microdollars, two admissions per model step")
      (is (resource/funded-grant? (:resources @hired)))
      (is (= {:experiment-capabilities {}} @host-options)
          "the convenience tool cannot discard an explicitly empty verifier scope")
      (finally (d/close-room! room)))))

(deftest split-divides-a-grant-among-roles
  (is (= {:candidate {"microUSD" 500M "model-dispatch" 5M}
          :judge {"microUSD" 333M "model-dispatch" 3M}}
         (budget/split {"microUSD" 1000M "model-dispatch" 10M} {:candidate 1/2 :judge 1/3}))
      "amounts round down; what is left stays with the parent")
  (is (= {:candidate {"microUSD" 100M}}
         (budget/split {"microUSD" 1000M "model-dispatch" 1M} {:candidate 0.1}))
      "a coordinate that rounds to nothing is left out")
  (is (= {} (budget/split {"microUSD" 1M} {:tiny 1/10})))
  (is (= {:candidate {"microUSD" 333M} :judge {"microUSD" 500M}}
         (budget/split {"microUSD" 1000M} {:candidate 1/3 :judge 0.5M}))
      "ratios and decimals mix")
  (is (thrown? clojure.lang.ExceptionInfo (budget/split {"microUSD" 1M} {:a 3/4 :b 1/2})))
  (is (thrown? clojure.lang.ExceptionInfo (budget/split {"microUSD" 1M} {"a" 1/2})))
  (is (thrown? clojure.lang.ExceptionInfo (budget/split {"microUSD" 1M} {:a 0}))))

(deftest spend-sums-by-role-over-a-subtree
  (let [[room conn] (resource-test-room :program-roles)
        team (-> (roster/make-roster {:id :role-team})
                 (roster/make-agent {:id :parent :program {:kind :scripted :reply :unused}})
                 (roster/make-agent {:id :worker :program {:kind :scripted :reply :done}}))
        parent-runtime (promise)
        release-parent (promise)
        release-workers (promise)
        status-key (keyword "dvergr.agent.program" "status")
        value-key (keyword "dvergr.agent.program" "value")
        execute @#'program/execute-program
        execute-program
        (fn [control-room work-room run-id chat-id agent task trigger rc]
          (if (= :parent (:agent/id agent))
            (spindel/task
             (deliver parent-runtime [rc work-room])
             (host/blocking (when-not (deref release-parent 60000 false)
                              (throw (ex-info "Parent release timed out" {}))))
             {status-key :completed value-key :parent-done})
            (spindel/task
             (host/blocking (when-not (deref release-workers 60000 false)
                              (throw (ex-info "Worker release timed out" {}))))
             (spindel/await (execute control-room work-room run-id chat-id agent task trigger rc)))))
        consume! (fn [run-id amount]
                   (resource/consume! room run-id {:id (random-uuid)
                                                   :resources {resource/microdollars amount}}))]
    (try
      (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 1000M}})
      (with-redefs-fn
        {#'program/execute-program execute-program}
        (fn []
          (spindel/with-world (:ctx room)
            (let [parent (program/hire! room team :parent
                                        {:task :coordinate :resources {resource/microdollars 1000M}})
                  parent-id (program/run-id parent)
                  [rc parent-work] (deref parent-runtime wait-ms [::timeout nil])
                  grants (budget/split {resource/microdollars 1000M} {:candidate 1/2 :judge 1/4})
                  child (fn [role]
                          (spindel/with-world (:ctx parent-work)
                            (#'program/own-child!
                             rc
                             #(program/hire-in! room parent-work team :worker
                                                {:task role :parent-run parent-id :role role
                                                 :resources (get grants role)}))))
                  candidate (child :candidate)
                  judge (child :judge)]
              (is (not= ::timeout rc))
              (consume! (program/run-id candidate) 120M)
              (consume! (program/run-id judge) 30M)
              (consume! parent-id 7M)
              (is (= :candidate (:run/role (run/run room (program/run-id candidate))))
                  "the role is part of the durable Run")
              (testing "while the children still hold their grants"
                (is (= {:candidate {resource/microdollars 120M}
                        :judge {resource/microdollars 30M}
                        :unassigned {resource/microdollars 7M}}
                       (budget/spend-by-role room parent-id))))
              (deliver release-workers true)
              (spindel/with-world (:ctx parent-work)
                (deref candidate wait-ms ::timeout)
                (deref judge wait-ms ::timeout))
              (deliver release-parent true)
              (is (= :parent-done (:run/value (deref parent wait-ms ::timeout))))
              (testing "after every wallet returned what it left"
                (is (= {:candidate {resource/microdollars 120M}
                        :judge {resource/microdollars 30M}
                        :unassigned {resource/microdollars 7M}}
                       (budget/spend-by-role room parent-id)))
                (is (= {resource/microdollars 843M} (resource/balance room))))))))
      (finally
        (deliver release-workers true)
        (deliver release-parent true)
        (deliver parent-runtime [::closed nil])
        (close-resource-test-room! room conn)))))

(defn- ledger-runs!
  "Durable Runs `ids` under `parent` with `role`, in `room`."
  [room specs]
  (let [trigger (d/message :test :_runs "ledger" nil {:role :user})]
    (d/post! room trigger)
    (doseq [{:keys [id parent role]} specs]
      (run/start! room :test trigger nil
                  (cond-> {:id id :kind :agent-task}
                    parent (assoc :parent parent)
                    role (assoc :provenance {:run/role role}))))))

(deftest spend-is-read-from-one-snapshot-of-the-ledger
  (let [[room conn] (resource-test-room :budget-snapshot)
        [r c] (repeatedly 2 random-uuid)
        md #(hash-map resource/microdollars %)
        runs run/runs
        returned? (atom false)]
    (try
      (ts/mint! room {:id (random-uuid) :resources (md 100M)})
      (ledger-runs! room [{:id r} {:id c :parent r :role :judge}])
      (resource/allocate-run! room r nil (md 100M))
      (resource/allocate-run! room c r (md 80M))
      (testing "a child returning while the subtree is read changes nothing"
        (with-redefs [run/runs (fn [& args]
                                 (when (compare-and-set! returned? false true)
                                   (lifecycle/close-wallet! room c)
                                   (lifecycle/await-closed! room c wait-ms))
                                 (apply runs args))]
          (is (= {} (budget/spend-by-role room r))))
        (is @returned?))
      (testing "a ledger read that fails is not an empty wallet"
        (let [broken (reify room-store/PResourceReadView
                       (-resource-read-view [_] (throw (ex-info "ledger unavailable" {}))))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ledger unavailable"
                                (budget/spend-by-role (assoc room :store broken) r)))))
      (finally
        (doseq [id [c r]] (run/finish! id :completed))
        (close-resource-test-room! room conn)))))

(deftest a-return-is-not-spend
  (let [[room conn] (resource-test-room :budget-partial)
        [r c] (repeatedly 2 random-uuid)
        md #(hash-map resource/microdollars %)]
    (try
      (ts/mint! room {:id (random-uuid) :resources (md 100M)})
      (ledger-runs! room [{:id r} {:id c :parent r :role :judge}])
      (resource/allocate-run! room r nil (md 100M))
      (resource/allocate-run! room c r (md 80M))
      (resource/consume! room c {:id (random-uuid) :resources (md 5M)})
      (lifecycle/close-wallet! room c)
      (is (= :sealed (:state (lifecycle/await-closed! room c wait-ms))))
      (is (= (md 5M) (budget/spend-of room c)) "it returned 75 and consumed 5")
      (is (= {} (budget/spend-of room r)))
      (is (= {:judge (md 5M)} (budget/spend-by-role room r)))
      (finally
        (doseq [id [c r]] (run/finish! id :completed))
        (close-resource-test-room! room conn)))))

(deftest spend-follows-the-ledger-through-a-resume
  ;; a resumed Run's predecessor sealed at its end, returning what was left
  ;; to its grant source (the parent's wallet); the successor is granted
  ;; that return again from the same source (port step 7, §3.4)
  (let [[room conn] (resource-test-room :budget-resume)
        [r p s] (repeatedly 3 random-uuid)
        md #(hash-map resource/microdollars %)]
    (try
      (ts/mint! room {:id (random-uuid) :resources (md 100M)})
      (ledger-runs! room [{:id r} {:id p :parent r :role :candidate}])
      (resource/allocate-run! room r nil (md 100M))
      (resource/allocate-run! room p r (md 100M))
      (resource/consume! room p {:id (random-uuid) :resources (md 20M)})
      (run/finish! p :failed)
      (lifecycle/close-wallet! room p)
      (is (= :sealed (:state (lifecycle/await-closed! room p wait-ms))))
      (is (= (md 80M) (resource/run-balance room r)) "the predecessor's remainder returned to the parent")
      (ledger-runs! room [{:id s :parent r :role :candidate}])
      (let [request (#'program/resume-request room (run/run room p))]
        (is (= (md 80M) request) "the successor's default request is that return")
        (resource/allocate-run! room s r request))
      (resource/consume! room s {:id (random-uuid) :resources (md 10M)})
      (lifecycle/close-wallet! room s)
      (is (= :sealed (:state (lifecycle/await-closed! room s wait-ms))))
      (is (= (md 20M) (budget/spend-of room p)) "the predecessor spent what it consumed")
      (is (= (md 10M) (budget/spend-of room s)))
      (is (= {} (budget/spend-of room r)) "the parent consumed nothing")
      (is (= {:candidate (md 30M)} (budget/spend-by-role room r)))
      (is (= (md 70M) (resource/run-balance room r)) "and the successor's, at its seal")
      (finally
        (doseq [id [s r]] (run/finish! id :completed))
        (close-resource-test-room! room conn)))))

;; ---------------------------------------------------------------------------
;; Cases with SCI working contexts, restored by port step 6b (parked in 5d)

(deftest single-use-cli-run-consumes-admission-and-corrective-replies-consume-steps
  (let [[room conn] (resource-test-room :cli-single-use)
        calls (atom [])
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker :tools #{} :model-policy {:provider :claude-code :model "claude-code-haiku"}
               :program {:kind :llm :execution-mode :text :single-use? true
                         :max-model-steps 2 :auto-compact? false}})]
    (try
      (resource/install-unit! room {:symbol resource/cli-run-admissions :name "CLI Run admissions" :precision 0})
      (ts/mint! room {:id (random-uuid) :resources {resource/cli-run-admissions 1M}})
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    providers/get-provider! (constantly (claude-code/create {}))
                    claude-code/execution-policy (constantly {:version 1 :mode :text :cli-version "test"})
                    model-chat/chat (fn [_ opts]
                                      (swap! calls conj opts)
                                      {:content "" :usage {:input-tokens 0 :output-tokens 0}
                                       :stop-reason :end-turn})]
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire! room team :worker
                                      {:task "No hidden calls" :settlement :discard
                                       :resources {resource/cli-run-admissions 1M}}))
              result (spindel/with-world (:ctx room) @handle)]
          (is (= :failed (:run/status result)))
          (is (= 2 (count @calls)) (pr-str result))
          (is (every? #(= :text (:execution-mode %)) @calls))
          (is (= 2 (get-in result [:run/metrics :model-steps])))
          (is (= 0M (get (resource/run-balance room (program/run-id handle)) resource/cli-run-admissions 0M)))
          (is (= {resource/cli-run-admissions 1M}
                 (:resources (room-store/-resource-receipt (:store room)
                                                           (resource/cli-admission-id (program/run-id handle)))))
              "the admission debit has the Run's one stable id")
          (is (= ::program/resume-denied
                 (try (program/resume! room room (program/run-id handle)) nil
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
              "a single-use Run is not resumed")))
      (finally (close-resource-test-room! room conn)))))

(deftest controlled-stop-persists-failure-and-accounted-usage-without-output-nudging
  (let [room (test-room :controlled-tool-stop)
        calls (atom 0)
        model "codex-subscription-luna-6"
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker :tools #{} :model-policy {:provider :test :model model}
               :program {:kind :llm :max-model-steps 4 :auto-compact? false}})]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [ctx _]
                      (swap! calls inc)
                      (chat-context/account-tokens! ctx :input-tokens 3 {:model model})
                      (chat-context/account-tokens! ctx :output-tokens 1 {:model model})
                      (chat-context/add-message! ctx {:role :assistant :content "Tool calls: [fixture]"})
                      turn-outcome/repeated-tool-call)]
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire! room team :worker
                                      {:task "produce a file" :settlement :discard
                                       :limits {:required-outputs ["/out/missing"]}}))
              result (spindel/with-world (:ctx room) @handle)
              durable (run/run room (program/run-id handle))]
          (is (= :failed (:run/status result) (:run/status durable)))
          (is (= :repeated-tool-call (:run/reason result) (:run/reason durable)))
          (is (= turn-outcome/stop-diagnostic (:run/error result) (:run/error durable)))
          (is (not (contains? result :run/value)))
          (is (not (contains? result :run/output)))
          (is (= 1 @calls) "Required-output correction cannot override a controlled stop")
          (is (= 1 (get-in result [:run/metrics :model-steps])))
          (is (= {:input-tokens 3 :output-tokens 1} (get-in result [:run/metrics :usage :by-type])))
          (is (empty? (get-in result [:run/metrics :usage :unreported-types])))
          (is (= :model (get-in result [:run/metrics :failure :kind])))
          (is (= :discarded (:run/settlement-status durable)))
          (is (empty? (run/active-runs (:id room))))))
      (finally (d/close-room! room)))))

(deftest missing-output-reminder-uses-one-ordinary-readmission
  (let [room (test-room :bounded-reminder)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker :tools #{} :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 4 :auto-compact? false}})]
    (try
      (doseq [limit [1 4]]
        (let [seen (atom [])]
          (with-redefs [providers/ensure-initialized! (constantly nil)
                        chat-agent/run-agent-turn!
                        (fn [ctx {:keys [turn-number]}]
                          (let [notes (filter #(and (= :system (:message/role %))
                                                    (:message/important? %)
                                                    (re-find #"/out/missing" (:message/content %)))
                                              (chat-context/get-messages ctx))]
                            (swap! seen conj [turn-number (count notes)]))
                          (chat-context/add-message! ctx {:role :assistant :content (str "answer " turn-number)})
                          :complete)]
            (let [h (spindel/with-world (:ctx room)
                      (program/hire! room team :worker
                                     {:task "write a file" :settlement :discard
                                      :limits {:max-model-steps limit :required-outputs ["/out/missing"]}}))
                  result (spindel/with-world (:ctx room) @h)]
              (is (= (count @seen) (get-in result [:run/metrics :model-steps])))
              (if (= 1 limit)
                (do (is (= [[0 0]] @seen))
                    (is (= :failed (:run/status result)))
                    (is (= :max-model-steps (get-in result [:run/metrics :failure :limit]))))
                (do (is (= [[0 0] [1 1]] @seen))
                    (is (= :completed (:run/status result)))
                    (is (= "answer 1" (:run/value result)))))))))
      (finally (d/close-room! room)))))

(deftest guidance-added-during-the-last-reply-readmits-the-run
  (let [room (test-room :late-guidance)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker :tools #{} :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 4 :auto-compact? false}})
        long-text (apply str (repeat 5000 "x"))]
    (try
      (doseq [[limit text steps] [[4 "and 3+3?" 2] [4 long-text 2] [1 "and 3+3?" 1] [4 nil 1]]]
        (let [pending (atom nil) asked (atom []) seen (atom [])]
          (with-redefs [providers/ensure-initialized! (constantly nil)
                        chat-agent/run-agent-turn!
                        (fn [ctx {:keys [turn-number]}]
                          (swap! seen conj (mapv (juxt :message/role :message/content)
                                                 (take-last 3 (chat-context/get-messages ctx))))
                          ;; The person writes while the model answers.
                          (when (zero? turn-number) (reset! pending text))
                          (chat-context/add-message! ctx {:role :assistant :content (str "answer " turn-number)})
                          :complete)]
            (let [h (spindel/with-world (:ctx room)
                      (program/hire-prepared-in!
                       room room team :worker
                       {:task "what is 2+2?" :settlement :discard :limits {:max-model-steps limit}}
                       nil nil {:take-guidance! (fn [step]
                                                  (swap! asked conj step)
                                                  (first (reset-vals! pending nil)))}))
                  result (spindel/with-world (:ctx room) @h)]
              (is (= :completed (:run/status result)))
              (is (= (str "answer " (dec steps)) (:run/value result)))
              (is (= steps (count @seen) (get-in result [:run/metrics :model-steps])))
              (if (= 2 steps)
                (let [[[r0 c0] [r1 c1]] (take-last 2 (second @seen))]
                  (is (= [:assistant :user] [r0 r1]))
                  (is (= "answer 0" c0))
                  (is (str/starts-with? c1 text))
                  (is (str/includes? c1 "I have not seen it")))
                (is (= text @pending) "The host still holds what no step could read"))
              (when (= 1 limit) (is (empty? @asked)))))))
      (finally (d/close-room! room)))))

(deftest llm-program-lifts-the-native-turn-loop
  (let [room (test-room :program-llm)
        team (roster/make-agent
              (roster/make-roster {:id :native-team})
              {:id :researcher
               :prompt "Investigate carefully."
               :tools #{:clojure_eval}
               :model-policy {:provider :codex-subscription
                              :model "codex-subscription-sol"}
               :program {:kind :llm :max-model-steps 4 :auto-compact? false}})
        calls (atom [])]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [chat-ctx opts]
                      (swap! calls conj {:chat-id (:chat-id chat-ctx)
                                         :opts opts
                                         :system (->> (chat-context/get-messages chat-ctx)
                                                      (filter #(= :system
                                                                  (:message/role %)))
                                                      first
                                                      :message/content)
                                         :thread (.getName (Thread/currentThread))})
                      (if (= 1 (count @calls))
                        (do
                          (chat-context/add-message!
                           chat-ctx
                           {:role :assistant
                            :content ""
                            :tool-uses [{:tool-use/id "call-1"
                                         :tool-use/name "clojure_eval"
                                         :tool-use/input {:code "(+ 1 1)"}}]})
                          (chat-context/add-message!
                           chat-ctx
                           {:role :tool-result
                            :tool-use-id "call-1"
                            :content "=> 2"})
                          :continue)
                        (do
                          (chat-context/add-message!
                           chat-ctx {:role :assistant :content "The result is 2."})
                          :complete)))]
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire! room team :researcher
                                      {:task "calculate"}))
              result (spindel/with-world (:ctx room) @handle)
              durable (program/observe room handle)
              messages (d/messages room {:limit 20})
              activity (first (filter #(= :_activity (:to %)) messages))]
          (is (= :completed (:run/status result)))
          (is (= "The result is 2." (:run/value result)))
          (is (uuid? (get-in result [:run/metrics :prompt-id])))
          (is (uuid? (get-in result [:run/metrics :inputs-id])))
          ;; beside the inputs id: the rates its calls are charged and valued
          ;; at (`program/run-charging-id`), recorded since review 3
          (is (uuid? (get-in result [:run/metrics :charging-id])))
          (is (= {:provider :codex-subscription
                  :model "codex-subscription-sol"
                  :model-steps 2
                  :usage {:used 0 :by-type {}}}
                 (dissoc (:run/metrics result) :prompt-id :inputs-id :charging-id)))
          (is (= :completed (:run/status durable)))
          (is (uuid? (:run/chat-id durable)))
          (is (= 2 (count @calls)))
          (is (= [0 1] (mapv #(get-in % [:opts :turn-number]) @calls)))
          (is (re-find #"Your sandbox" (:system (first @calls))))
          (is (not (re-find #"shared room" (:system (first @calls))))
              "private Run programs use the workflow prompt profile")
          (is (every? #(= :codex-subscription
                          (get-in % [:opts :provider])) @calls))
          (is (every? #(= (program/run-id handle)
                          (get-in % [:opts :run-id])) @calls))
          (is (= (get-in activity [:metadata :run-id])
                 (program/run-id handle)))
          (is (= ["clojure_eval"]
                 (mapv :tool-use/name
                       (get-in activity [:metadata :tool-uses]))))
          (is (= [:completed]
                 (mapv :activity/status
                       (get-in activity [:metadata :activities]))))
          (is (= [{:activity/kind :tool
                   :activity/verb :invoke
                   :activity/run-id (program/run-id handle)
                   :activity/tool-name "clojure_eval"
                   :activity/tool-use-id "call-1"}]
                 (mapv #(select-keys % [:activity/kind :activity/verb
                                        :activity/run-id :activity/tool-name
                                        :activity/tool-use-id])
                       (get-in activity [:metadata :activities]))))))
      (finally
        (d/close-room! room)))))

(deftest a-run-that-ends-silently-answers-nothing
  ;; acted, wrote a code fragment as prose, then ended silently: the answer is
  ;; empty, neither the fragment nor the tool-call message
  (let [room (test-room :program-silent)
        team (roster/make-agent
              (roster/make-roster {:id :silent-team})
              {:id :booker
               :tools #{:clojure_eval}
               :model-policy {:provider :codex-subscription :model "codex-subscription-sol"}
               :program {:kind :llm :max-model-steps 4 :auto-compact? false}})
        steps (atom 0)
        bound (atom [])]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [chat-ctx _]
                      (swap! bound conj (some? chat-agent/*run-activity*))
                      (case (swap! steps inc)
                        1 (do (chat-context/add-message!
                               chat-ctx {:role :assistant :content ""
                                         :tool-uses [{:tool-use/id "call-1"
                                                      :tool-use/name "clojure_eval"
                                                      :tool-use/input {:code "(spit \"/out/a\" 1)"}}]})
                              (vswap! chat-agent/*run-activity* assoc :acted? true)
                              :continue)
                        2 (do (chat-context/add-message!
                               chat-ctx {:role :assistant :content "(spit \"/out/a\" 2)"})
                              :continue)
                        (do (vswap! chat-agent/*run-activity* assoc :silent? true)
                            :complete)))]
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire! room team :booker {:task "book"}))
              result (spindel/with-world (:ctx room) @handle)]
          (is (= :completed (:run/status result)))
          (is (= "" (:run/value result)))
          (is (= [true true true] @bound) "every step of the Run sees its activity")))
      (finally
        (d/close-room! room)))))

(deftest llm-clojure-eval-can-recursively-hire-from-its-active-sci-world
  (let [room (test-room :program-llm-recursive-sci-hire)
        team (roster/make-agent
              (roster/make-roster {:id :recursive-team})
              {:id :orchestrator
               :tools #{:clojure_eval}
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 2 :auto-compact? false}})
        calls (atom 0)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat
                    (fn [_ _]
                      (if (= 1 (swap! calls inc))
                        {:content ""
                         :tool-calls
                         [{:id "recursive-hire"
                           :name "clojure_eval"
                           :input
                           {:code
                            (str
                             "(require '[dvergr.agent :as agent] "
                             "         '[org.replikativ.spindel.core :refer [task await]]) "
                             "(let [team (-> (agent/roster) "
                             "               (agent/make-agent {:id :child "
                             "                                  :program {:kind :scripted :reply :ok}})) "
                             "      child (agent/hire! team :child {:task :work})] "
                             "  @(task (-> (await (agent/result-spin child)) :run/value)))")}}]
                         :usage {:input-tokens 0 :output-tokens 0}
                         :stop-reason :tool-use}
                        {:content "done"
                         :tool-calls nil
                         :usage {:input-tokens 0 :output-tokens 0}
                         :stop-reason :end-turn}))]
        (let [root (spindel/with-world (:ctx room)
                     (program/hire! room team :orchestrator {:task "delegate"}))
              result (spindel/with-world (:ctx room) @root)
              children (remove #(= (program/run-id root) (:run/id %))
                               (run/runs room))]
          (is (= :completed (:run/status result)))
          (is (= 1 (count children)))
          (is (= :child (:run/actor (first children))))
          (is (= (program/run-id root) (:run/parent (first children))))
          (is (= :completed (:run/status (first children))))
          (is (= :merged (:run/settlement-status (first children))))))
      (finally
        (d/close-room! room)))))

(deftest parallel-llm-hires-have-independent-chat-contexts
  (let [room (test-room :program-llm-isolation)
        team (roster/make-agent
              (roster/make-roster)
              {:id :particle
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 1}})
        seen (atom [])]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [chat-ctx _]
                      (let [task (->> (chat-context/get-messages chat-ctx)
                                      (filter #(= :user (:message/role %)))
                                      last :message/content)]
                        (swap! seen conj [(:chat-id chat-ctx) task])
                        (chat-context/add-message!
                         chat-ctx {:role :assistant :content task})
                        :complete))]
        (spindel/with-world (:ctx room)
          (let [a (program/hire! room team :particle {:task :a})
                b (program/hire! room team :particle {:task :b})]
            (is (= #{":a" ":b"}
                   (set (map :run/value [@a @b]))))
            (is (= 2 (count (set (map first @seen))))
                "each particle gets a fresh ChatContext"))))
      (finally
        (d/close-room! room)))))

(deftest hire-limits-can-only-restrict-an-llm-agent-policy
  (let [room (test-room :program-restrictive-limits)
        team (roster/make-agent
              (roster/make-roster)
              {:id :particle
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 4
                         :budget-dollars 2.0}})
        calls (atom 0)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [_ _]
                      (swap! calls inc)
                      :continue)]
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire!
                        room team :particle
                        {:task :bounded
                         :limits {:max-model-steps 1
                                  :budget-dollars 0.01}}))
              result (spindel/with-world (:ctx room) @handle)]
          (is (= :failed (:run/status result)))
          (is (= 1 @calls))
          (is (= {:max-model-steps 1 :budget-dollars 0.01}
                 (get-in result [:run/metrics :limits])))))
      (finally
        (d/close-room! room)))))

(deftest delegation-tools-are-thin-run-interpreter-adapters
  (let [room (test-room :program-tool-delegation)
        parent-run (:run/id (run/start! room :orchestrator (random-uuid) nil))]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [chat-ctx _]
                      (chat-context/add-message!
                       chat-ctx {:role :assistant :content "delegated evidence"})
                      :complete)]
        (doseq [[tool-name expected-settlement]
                [["spawn_agent" :merged]
                 ["propose_change" :review]]]
          (let [result (spindel/with-world (:ctx room)
                         (tools/execute
                          tool-name {:task "inspect" :profile "worker"}
                          {:principal dvergr.principal/local-principal :room room
                           :execution-ctx (:ctx room)
                           :run-id parent-run
                           :model-policy {:provider :test :model "stub"}}))
                run-id (get-in result [:metadata :run-id])
                durable (run/run room run-id)]
            (is (= :success (:type result)) (pr-str result))
            (is (uuid? run-id))
            (is (= :agent-task (:run/kind durable)))
            (is (= parent-run (:run/parent durable)))
            (is (= "delegate" (namespace (:run/actor durable))))
            (is (= :llm (:run/program-kind durable)))
            (is (= expected-settlement (:run/settlement-status durable)))
            ;; Assert the user-facing adapter as well as the durable projection.
            (is (re-find #"delegated evidence" (:content result)))
            (when (= :review expected-settlement)
              (spindel/with-world (:ctx room)
                (d/discard (registry/lookup (:run/world durable))))))))
      (finally
        (run/await-family! room parent-run)
        (run/finish! parent-run :completed)
        (d/close-room! room)))))

(deftest discarded-world-retains-the-parent-owned-model-trace
  (let [[room conn] (datahike-test-room :program-trace-control-plane)
        team (roster/make-agent
              (roster/make-roster)
              {:id :audited
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 1}})]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [chat-ctx _]
                      (chat-context/add-message!
                       chat-ctx {:role :assistant :content "audited result"})
                      :complete)]
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire! room team :audited
                                      {:task "inspect" :settlement :discard}))
              result (spindel/with-world (:ctx room) @handle)
              durable (program/observe room handle)
              roles (dh/q '[:find [?role ...]
                            :in $ ?chat-id
                            :where
                            [?chat :chat/id ?chat-id]
                            [?message :message/chat ?chat]
                            [?message :message/role ?role]]
                          @conn (:run/chat-id durable))]
          (is (= :discarded (:run/settlement-status result)))
          (is (= #{:system :user :assistant} (set roles))
              "discard drops work effects, not the model/tool audit trace")))
      (finally
        (d/close-room! room)
        (dh/release conn)))))

(deftest llm-program-settles-at-budget-boundary
  (let [room (test-room :program-llm-budget)
        team (roster/make-agent
              (roster/make-roster)
              {:id :bounded
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :budget-dollars 0.01}})]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn! (fn [_ _] :continue)
                    chat-context/budget-exceeded? (constantly true)]
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire! room team :bounded {:task "bounded"}))
              result (spindel/with-world (:ctx room) @handle)]
          (is (= {:run/id (program/run-id handle)
                  :run/status :waiting
                  :run/reason :budget-exhausted
                  :run/settlement-status :review
                  :run/settlement-reason :execution-waiting}
                 (dissoc result :run/world :run/metrics)))
          (is (= 1 (get-in result [:run/metrics :model-steps])))
          (is (uuid? (get-in result [:run/metrics :prompt-id])))
          (is (= :waiting (:run/status (program/observe room handle))))
          (is (empty? (filter #(= (program/run-id handle)
                                  (get-in % [:metadata :run-id]))
                              (d/messages room {:limit 10}))))
          (is (= :discarded (harness/abandon-automatic! room (:run/id result))))
          (is (= :discarded (:run/settlement-status (program/observe room handle))))
          (is (= :discarded (harness/abandon-automatic! room (:run/id result))))))
      (finally
        (d/close-room! room)))))

(deftest llm-worker-enforces-dispatch-authority-and-returns-only-unused-units
  (doseq [complete? [true false]]
    (let [[room conn] (resource-test-room (keyword (str "dispatch-worker-" (random-uuid))))
          called (atom 0)
          team (roster/make-agent (roster/make-roster)
                                  {:id :worker :model-policy {:provider :test :model "stub"}
                                   :program {:kind :llm :max-model-steps 4}})]
      (try
        (resource/install-unit! room {:symbol resource/model-dispatches
                                      :name "Dispatch admission" :precision 0})
        (ts/mint! room {:id (random-uuid) :resources {resource/model-dispatches 3M}})
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/run-agent-turn!
                      (fn [chat-ctx _]
                        (binding [gateway/*request-fn* (fn [_] (swap! called inc) {:status 200})]
                          (gateway/request! {:url "https://model.test/responses"
                                             :credentials (gateway/static-credentials
                                                           :test {} #{"https://model.test"})}))
                        (if complete?
                          (do (chat-context/add-message! chat-ctx {:role :assistant :content "done"})
                              :complete)
                          :continue))]
          (let [handle (spindel/with-world (:ctx room)
                         (program/hire! room team :worker
                                        {:task "bounded" :settlement :discard
                                         :resources {resource/model-dispatches 2M}}))
                finished (promise)]
            (spindel/with-world (:ctx room)
              (let [owned (program/owned-result handle)]
                (future (deliver finished (try (spindel/value owned) (catch Throwable t t))))))
            (let [result (deref finished 30000 ::timeout)]
              (is (= (if complete? :completed :failed) (:run/status result)))
              (is (= (if complete? 1 2) @called))
              (is (= {resource/model-dispatches (if complete? 2M 1M)} (resource/balance room)))
              (is (= {} (resource/run-balance room (program/run-id handle))))
              (is (= :discarded (:run/settlement-status result))))))
        (finally (close-resource-test-room! room conn))))))

(deftest unresolved-dispatch-ack-keeps-the-original-run-before-return-and-world-settlement
  (let [[room conn] (resource-test-room (keyword (str "held-dispatch-" (random-uuid))))
        st (:store room) fail? (atom true) owner (promise) finished (promise) entered (atom 0)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :model-policy {:provider :test :model "stub"}
                                 :program {:kind :llm :max-model-steps 1}})
        wrapped (reify room-store/PRoomStore
                  (-load-run [_ room-id run-id] (room-store/-load-run st room-id run-id))
                  room-store/PResourceStore
                  (-open-resource-wallet! [_ spec] (room-store/-open-resource-wallet! st spec))
                  (-install-resource-unit! [_ spec] (room-store/-install-resource-unit! st spec))
                  (-allocate-resource-wallet! [_ wallet transfer] (room-store/-allocate-resource-wallet! st wallet transfer))
                  (-resource-balance [_ account] (room-store/-resource-balance st account))
                  (-resource-receipt [_ id] (room-store/-resource-receipt st id))
                  (-mark! [_ id] (room-store/-mark! st id))
                  (-marked? [_ id] (room-store/-marked? st id))
                  (-transfer-resources! [_ command]
                    (let [value (room-store/-transfer-resources! st command)]
                      (when (and @fail? (= :consume (:kind command))
                                 (contains? (:resources command) resource/model-dispatches))
                        (throw (java.io.IOException. "Admission committed; acknowledgement unavailable")))
                      value)))
        protocol {:run (fn [{:keys [model-scope]}]
                         (deliver owner (:dispatch-owner model-scope))
                         (binding [gateway/*request-fn* (fn [_] (swap! entered inc) {:status 200})]
                           (gateway/request! {:url "https://model.test/responses"
                                              :credentials (gateway/static-credentials :test {} #{"https://model.test"})})))}]
    (try
      (resource/install-unit! room {:symbol resource/model-dispatches :name "Admission" :precision 0})
      (ts/mint! room {:id (random-uuid) :resources {resource/model-dispatches 2M}})
      (with-redefs-fn {(ns-resolve 'dvergr.resource 'resource-store!) (constantly wrapped)}
        (fn []
          (let [handle (spindel/with-world (:ctx room)
                         (program/hire-prepared-in! room room team :candidate
                                                    {:task "pending accounting" :settlement :discard
                                                     :resources {resource/model-dispatches 2M}} nil protocol))
                id (program/run-id handle)
                dispatch-owner (deref owner wait-ms nil)]
            (spindel/with-world (:ctx room)
              (let [owned (program/owned-result handle)]
                (future (deliver finished (try (spindel/value owned) (catch Throwable t t))))))
            (is (some? dispatch-owner))
            (is (wait-until #(and dispatch-owner (:sealed? @dispatch-owner)) wait-ms))
            (is (= ::pending (deref finished 20 ::pending)))
            (is (= :pending (:reservation-reconciliation (run/observe-settlement room id))))
            ;; the Run's work has joined (5d: its task; the supervisor's
            ;; `:workers-quiesced?` is gone) while the return waits
            (is (true? (some-> (run/task id) (spindel/await-joined wait-ms false))))
            (is (nil? (room-store/-wallet-seal st id)) "the wallet is not sealed while its admission is pending")
            (is (seq (filter #(= id (:run/id %)) (run/active-runs (:id room)))))
            (is (= :open (:run/settlement-status (run/run room id))))
            (is (zero? @entered))
            (reset! fail? false)
            (let [result (deref finished wait-ms ::timeout)]
              (is (= :failed (:run/status result)))
              (is (= :discarded (:run/settlement-status result))))
            (is (= {resource/model-dispatches 1M} (resource/balance room)))
            (is (= {} (resource/run-balance room id)))
            (is (= :unknown (:reservation-reconciliation (run/observe-settlement room id))))
            (is (empty? (run/active-runs (:id room)))))))
      (finally
        (reset! fail? false)
        (when (realized? owner) (deref finished wait-ms nil))
        (close-resource-test-room! room conn)))))

(deftest llm-program-cancellation-aborts-the-live-turn
  (let [room (test-room :program-llm-cancel)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm}})
        started (promise)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [_ {:keys [cancel?]}]
                      (deliver started true)
                      (loop []
                        (if (cancel?)
                          :cancelled
                          (do (Thread/sleep 5) (recur)))))]
        (spindel/with-world (:ctx room)
          (let [handle (program/hire! room team :worker {:task "stop"})]
            (is (= true (deref started wait-ms ::timeout)))
            (is (true? (program/cancel! handle)))
            (is (= :cancelled (:run/status (deref handle wait-ms ::timeout))))
            (is (= :cancelled (:run/status (program/observe room handle)))))))
      (finally
        (d/close-room! room)))))

(deftest structured-llm-cancellation-retains-collected-metrics
  (let [room (test-room :program-llm-structured-cancel)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm}})
        calls (atom 0)
        entered-second (promise)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [_ {:keys [cancel?]}]
                      (if (= 1 (swap! calls inc))
                        :continue
                        (do
                          (deliver entered-second true)
                          (loop []
                            (if (cancel?)
                              :cancelled
                              (do (Thread/sleep 5) (recur)))))))]
        (spindel/with-world (:ctx room)
          (let [handle (program/hire! room team :worker {:task "stop structurally"})]
            (is (= true (deref entered-second wait-ms ::timeout)))
            (is (= :winner
                   @(spindel/task (spindel/await-any [(spindel/task :winner)
                                                      (program/owned-result handle)]))))
            (let [result (deref handle wait-ms ::timeout)]
              (is (= :cancelled (:run/status result)))
              (is (= {:provider :test
                      :model "stub"
                      :usage {:used 0 :by-type {}
                              :unreported-types #{:input-tokens :output-tokens}}}
                     (dissoc (:run/metrics result)
                             :prompt-id :inputs-id :model-steps)))
              (is (<= 1 (get-in result [:run/metrics :model-steps]) 2)
                  "cancellation may win before or after the worker acknowledges step two")
              (is (uuid? (get-in result [:run/metrics :prompt-id])))))))
      (finally
        (d/close-room! room)))))

(deftest llm-cleanup-failure-retains-collected-metrics
  (let [room (test-room :program-llm-cleanup-failure)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 1}})]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [chat-ctx _]
                      (chat-context/add-message!
                       chat-ctx {:role :assistant :content "done"})
                      :complete)
                    chat-context/release-sci-in!
                    (fn [_ _] (throw (ex-info "cleanup exploded" {})))]
        (spindel/with-world (:ctx room)
          (let [result @(program/hire! room team :worker {:task "clean up"})]
            (is (= :failed (:run/status result)))
            (is (= "cleanup exploded" (:run/error result)))
            (is (= 1 (get-in result [:run/metrics :model-steps])))
            (is (uuid? (get-in result [:run/metrics :prompt-id]))))))
      (finally
        (d/close-room! room)))))

(deftest llm-program-uses-one-normalized-tool-contract
  (let [room (test-room :program-llm-tools)
        team (-> (roster/make-roster)
                 (roster/make-agent
                  {:id :with-tool
                   :tools #{:clojure_eval}
                   :model-policy {:provider :test :model "stub"}
                   :program {:kind :llm :max-model-steps 1 :auto-compact? false}})
                 (roster/make-agent
                  {:id :without-tools
                   :model-policy {:provider :test :model "stub"}
                   :program {:kind :llm :max-model-steps 1 :auto-compact? false}}))
        advertised (atom [])]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat
                    (fn [_ {:keys [tools]}]
                      (swap! advertised conj tools)
                      {:content "done"
                       :tool-calls nil
                       :usage {:input-tokens 0 :output-tokens 0}
                       :stop-reason :end-turn})]
        (spindel/with-world (:ctx room)
          (is (= "done" (:run/value
                         @(program/hire! room team :with-tool {:task "one"}))))
          (is (= "done" (:run/value
                         @(program/hire! room team :without-tools {:task "two"})))))
        (is (= ["clojure_eval"] (mapv :name (first @advertised))))
        (is (empty? (second @advertised))
            "omitting AgentDef tools advertises none rather than the global registry"))
      (finally
        (d/close-room! room)))))

(deftest llm-initialization-failure-reaches-the-hirer-without-the-private-cause
  (let [room (test-room :program-llm-init-failure)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 1}})
        entered (atom false)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    turn/new-working-ctx (fn [_] (throw (ex-info "private setup detail" {})))
                    chat-agent/run-agent-turn! (fn [& _] (reset! entered true))]
        (spindel/with-world (:ctx room)
          (let [handle (program/hire! room team :worker {:task "initialize"})
                result (deref handle wait-ms ::timeout)
                durable (program/observe room handle)]
            (is (= :failed (:run/status result) (:run/status durable)))
            (is (= :runtime-initialization-failed (:run/reason result) (:run/reason durable)))
            (is (not (str/includes? (pr-str [result durable]) "private setup detail")))
            (is (false? @entered)))))
      (finally
        (d/close-room! room)))))

(deftest llm-runtime-initialization-does-not-block-the-room-executor
  (let [room (test-room :program-llm-init-worker)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 1}})
        entered (promise)
        release (promise)
        original-new-working-ctx turn/new-working-ctx]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    turn/new-working-ctx
                    (fn [opts]
                      (deliver entered true)
                      @release
                      (original-new-working-ctx opts))
                    chat-agent/run-agent-turn!
                    (fn [chat-ctx _]
                      (chat-context/add-message!
                       chat-ctx {:role :assistant :content "ready"})
                      :complete)]
        (spindel/with-world (:ctx room)
          (let [handle (program/hire! room team :worker {:task "initialize"})]
            (is (= true (deref entered wait-ms ::timeout)))
            (let [unrelated (future
                              (spindel/with-world (:ctx room)
                                @(spindel/task :responsive)))]
              (is (= :responsive (deref unrelated wait-ms ::timeout))
                  "an unrelated Spin drains while context/schema/SCI setup blocks"))
            (deliver release true)
            (is (= "ready" (:run/value (deref handle wait-ms ::timeout)))))))
      (finally
        (deliver release true)
        (d/close-room! room)))))

(deftest cancellation-before-worker-registration-is-sticky
  (let [room (test-room :program-llm-cancel-before-init)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 1}})
        entered-post (promise)
        release-post (promise)
        init-calls (atom 0)
        original-post d/post!]
    (try
      (with-redefs [d/post! (fn [target message]
                              (deliver entered-post true)
                              @release-post
                              (original-post target message))
                    turn/new-working-ctx
                    (fn [_]
                      (swap! init-calls inc)
                      (throw (ex-info "cancelled init must not run" {})))]
        (let [hiring (future
                       (spindel/with-world (:ctx room)
                         (program/hire! room team :worker {:task "stop"})))
              _ (is (= true (deref entered-post wait-ms ::timeout)))
              run-id (:run/id (first (run/active-runs (:id room))))
              closing (future (d/close-room! room))]
          (is (wait-until #(run/cancel-requested? run-id) wait-ms))
          (deliver release-post true)
          ;; 5d (as teardown-cannot-miss-a-hire…): the close releases the
          ;; room's world before it waits for admitted Runs, so the hire
          ;; blocked in its trigger post may fail and end its own Run
          ;; (:failed), or return a handle of a cancelled Run, by timing
          (is (not= ::timeout (try (deref hiring wait-ms ::timeout)
                                   (catch java.util.concurrent.ExecutionException _ :failed))))
          (is (nil? (deref closing wait-ms ::timeout)))
          (is (zero? @init-calls) "the cancelled Run never initialized its working context")
          (is (#{:failed :cancelled} (:run/status (run/run room run-id))))))
      (finally
        (deliver release-post true)
        (d/close-room! room)))))

(deftest cancellation-between-model-steps-does-not-start-another-step
  (let [room (test-room :program-llm-cancel-between-steps)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm :max-model-steps 4}})
        between (promise)
        release (promise)
        calls (atom 0)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn! (fn [_ _]
                                                 (swap! calls inc)
                                                 :continue)
                    turn/post-turn-activity! (fn [& _]
                                               (deliver between true)
                                               @release)]
        (spindel/with-world (:ctx room)
          (let [handle (program/hire! room team :worker {:task "observe"})]
            (is (= true (deref between wait-ms ::timeout)))
            (is (true? (program/cancel! handle)))
            (deliver release true)
            (is (= :cancelled (:run/status (deref handle wait-ms ::timeout))))
            (is (= 1 @calls)))))
      (finally
        (deliver release true)
        (d/close-room! room)))))

(deftest room-close-waits-for-native-worker-termination
  (let [room (test-room :program-llm-drain)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker
               :model-policy {:provider :test :model "stub"}
               :program {:kind :llm}})
        started (promise)
        release (promise)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [_ _]
                      (deliver started true)
                      ;; Deliberately ignore Future.cancel's interrupt. The Run
                      ;; must remain live until native work really terminates.
                      (loop []
                        (if (realized? release)
                          :cancelled
                          (do
                            (try
                              (Thread/sleep 10)
                              (catch InterruptedException _ nil))
                            (recur)))))]
        (spindel/with-world (:ctx room)
          (let [handle (program/hire! room team :worker {:task "drain"})]
            (is (= true (deref started wait-ms ::timeout)))
            (let [closing (future (d/close-room! room))]
              (is (wait-until #(run/cancel-requested? (program/run-id handle)) wait-ms))
              (Thread/sleep 50)
              (is (false? (realized? closing))
                  "Room substrate stays open while the interrupted worker is live")
              (is (some #(= (program/run-id handle) (:run/id %))
                        (run/active-runs (:id room))))
              (deliver release true)
              (is (nil? (deref closing wait-ms ::timeout)))
              (is (= :cancelled
                     (:run/status (program/observe room handle))))))))
      (finally
        (deliver release true)
        (d/close-room! room)))))

(deftest a-paid-run-hires-a-model-child-only-when-its-grant-funds-it
  ;; doc/design/runs-as-worlds.md, Budgets as a tree: funded children
  (let [[room conn] (resource-test-room :program-funded-child)
        team (-> (roster/make-roster {:id :funded-team})
                 (roster/make-agent {:id :parent :program {:kind :scripted :reply :unused}})
                 (roster/make-agent {:id :child
                                     :model-policy {:provider :codex-subscription
                                                    :model "codex-subscription-sol"}
                                     :program {:kind :llm :max-model-steps 2 :auto-compact? false}}))
        parent-runtime (promise)
        release-parent (promise)
        seen (atom nil)
        status-key (keyword "dvergr.agent.program" "status")
        value-key (keyword "dvergr.agent.program" "value")
        execute @#'program/execute-program
        execute-program
        (fn [control-room work-room run-id chat-id agent task trigger supervisor]
          (if (= :parent (:agent/id agent))
            (spindel/task
             (deliver parent-runtime [supervisor work-room])
             (spindel/sleep 100)
             (host/blocking (deref release-parent 60000 nil))
             {status-key :completed value-key :parent-done})
            (execute control-room work-room run-id chat-id agent task trigger supervisor)))
        funded {resource/microdollars 400000M resource/model-dispatches 4M}]
    (try
      (resource/install-unit! room {:symbol resource/model-dispatches
                                    :name "Native model dispatch admission" :precision 0})
      (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 1000000M
                                                    resource/model-dispatches 10M}})
      (with-redefs-fn
        {#'program/execute-program execute-program
         #'providers/ensure-initialized! (constantly nil)
         #'chat-agent/run-agent-turn!
         (fn [chat-ctx _opts]
           (reset! seen {:model-scope? (some? resource/*model-scope*)
                         :spend-wallet? (some? resource/*spend-wallet*)})
           (chat-context/add-message! chat-ctx {:role :assistant :content "child answer"})
           :complete)}
        (fn []
          (spindel/with-world (:ctx room)
            (let [parent (program/hire! room team :parent
                                        {:task :coordinate
                                         :resources {resource/microdollars 1000000M
                                                     resource/model-dispatches 10M}})
                  parent-id (program/run-id parent)
                  [supervisor parent-work] (deref parent-runtime wait-ms [::timeout nil])
                  ceiling (#'program/child-program-authority parent-id supervisor)
                  sci-ctx (sandbox/fork-for-session (:ctx parent-work))
                  hire (fn [resources]
                         (spindel/with-world (:ctx parent-work)
                           (sandbox/eval-code
                            sci-ctx
                            (str "(require '[dvergr.agent :as agent]) "
                                 "(let [team (-> (agent/roster) "
                                 "               (agent/make-agent " (pr-str {:id :child :tools #{}
                                                                              :model-policy {:provider :codex-subscription
                                                                                             :model "codex-subscription-sol"}
                                                                              :program {:kind :llm :max-model-steps 2
                                                                                        :auto-compact? false}})
                                 "))"
                                 "      h (agent/hire! team :child (cond-> {:task \"answer\"} "
                                 (pr-str (some? resources)) " (assoc :resources " (pr-str resources) ")))] "
                                 "  (agent/run-id h))")
                            :timeout-ms wait-ms)))]
              (is (not= ::timeout supervisor))
              (agent-ns/add-programming-ns! sci-ctx (:id parent-work) (:ctx parent-work) ceiling)
              (testing "an unfunded model child is refused"
                (let [r (hire nil)]
                  (is (not (:success r)))
                  (is (re-find #"delegation ceiling" (pr-str (:error r))))))
              (testing "money without admissions does not fund provider calls"
                (is (not (:success (hire {resource/microdollars 400000M}))))
                (is (= {resource/microdollars 1000000M resource/model-dispatches 10M}
                       (resource/run-balance room parent-id))))
              (testing "a funded model child runs on its own wallet, split from the parent's"
                (let [r (hire funded)
                      child-id (:value r)]
                  (is (:success r) (pr-str (:error r)))
                  (is (uuid? child-id))
                  (is (wait-until #(= :completed (:run/status (run/run room child-id))) wait-ms))
                  (is (= {:model-scope? true :spend-wallet? true} @seen)
                      "its model calls are admitted and paid from its own grant")
                  (is (wait-until #(= {resource/microdollars 1000000M resource/model-dispatches 10M}
                                      (resource/run-balance room parent-id))
                                  wait-ms)
                      "what the child did not spend returns to the parent")))
              (deliver release-parent true)
              (is (= :parent-done (:run/value (deref parent wait-ms ::timeout))))))))
      (finally
        (deliver release-parent true)
        (deliver parent-runtime [::closed nil])
        (close-resource-test-room! room conn)))))

(deftest the-delegate-tool-admits-a-model-child-only-when-funded
  (let [enforce! #'tools/enforce-delegation-authority!
        ceiling (#'program/child-program-authority (random-uuid) nil)
        funded {resource/microdollars 500000M resource/model-dispatches 64M}]
    (is (nil? (enforce! ceiling :llm funded)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"delegation authority"
                          (enforce! ceiling :llm nil)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"delegation authority"
                          (enforce! ceiling :llm {resource/model-dispatches 64M})))
    (testing "a ceiling without funded kinds still refuses model children"
      (is (thrown? clojure.lang.ExceptionInfo
                   (enforce! {:program-kinds #{:echo :scripted} :provider-effects? false}
                             :llm funded))))
    (is (nil? (enforce! ceiling :scripted nil)))))

(deftest a-funded-model-child-pays-its-provider-calls-from-its-grant
  ;; through the real model path: the gateway's egress is the only fake
  (let [[room conn] (resource-test-room :program-funded-egress)
        model "gpt-5.6-luna"
        child {:id :child :tools #{}
               :model-policy {:provider :openai :model model}
               :program {:kind :llm :max-model-steps 2 :auto-compact? false}}
        team (-> (roster/make-roster {:id :egress-team})
                 (roster/make-agent {:id :parent :program {:kind :scripted :reply :unused}})
                 (roster/make-agent child))
        parent-runtime (promise)
        release-parent (promise)
        egress (atom 0)
        sse (str "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"child answer\"}}]}\n\n"
                 "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                 "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10}}\n\n"
                 "data: [DONE]\n\n")
        cost (:microdollars (spend/of-usage model {:input-tokens 100 :output-tokens 10}))
        status-key (keyword "dvergr.agent.program" "status")
        value-key (keyword "dvergr.agent.program" "value")
        execute @#'program/execute-program
        execute-program
        (fn [control-room work-room run-id chat-id agent task trigger supervisor]
          (if (= :parent (:agent/id agent))
            (spindel/task
             (deliver parent-runtime [supervisor work-room])
             (spindel/sleep 100)
             (host/blocking (deref release-parent 60000 nil))
             {status-key :completed value-key :parent-done})
            (execute control-room work-room run-id chat-id agent task trigger supervisor)))]
    (try
      (resource/install-unit! room {:symbol resource/model-dispatches
                                    :name "Native model dispatch admission" :precision 0})
      (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 1000000M
                                                    resource/model-dispatches 10M}})
      (with-redefs-fn
        {#'program/execute-program execute-program
         #'providers/ensure-initialized! (constantly nil)
         #'providers/get-provider! (constantly (openai/create {:api-key "test"
                                                               :base-url "https://model.test"}))
         #'gateway/*request-fn* (fn [_]
                                  (swap! egress inc)
                                  {:status 200 :body (java.io.ByteArrayInputStream.
                                                      (.getBytes sse "UTF-8"))})}
        (fn []
          (spindel/with-world (:ctx room)
            (let [parent (program/hire! room team :parent
                                        {:task :coordinate
                                         :resources {resource/microdollars 1000000M
                                                     resource/model-dispatches 10M}})
                  parent-id (program/run-id parent)
                  [supervisor parent-work] (deref parent-runtime wait-ms [::timeout nil])
                  sci-ctx (sandbox/fork-for-session (:ctx parent-work))
                  hire (fn [resources]
                         (spindel/with-world (:ctx parent-work)
                           (:value
                            (sandbox/eval-code
                             sci-ctx
                             (str "(require '[dvergr.agent :as agent]) "
                                  "(agent/run-id (agent/hire! (agent/make-agent (agent/roster) "
                                  (pr-str child) ") :child {:task \"answer\" :resources "
                                  (pr-str resources) "}))")
                             :timeout-ms wait-ms))))
                  ended? (fn [id] (contains? #{:completed :failed :cancelled}
                                             (:run/status (run/run room id))))]
              (is (not= ::timeout supervisor))
              (agent-ns/add-programming-ns! sci-ctx (:id parent-work) (:ctx parent-work)
                                            (#'program/child-program-authority parent-id supervisor))
              (testing "a grant that cannot cover a call's bound sends nothing"
                (let [id (hire {resource/microdollars 1000M resource/model-dispatches 2M})]
                  (is (uuid? id))
                  (is (wait-until #(ended? id) wait-ms))
                  (is (zero? @egress) "refused before egress")
                  (is (wait-until #(= {resource/microdollars 1000000M resource/model-dispatches 10M}
                                      (resource/run-balance room parent-id))
                                  wait-ms)
                      "the whole grant, admissions included, returns")))
              (testing "a funded child pays its call from its grant and returns the rest"
                (let [id (hire {resource/microdollars 400000M resource/model-dispatches 2M})]
                  (is (wait-until #(ended? id) wait-ms))
                  (is (= :completed (:run/status (run/run room id))))
                  (is (= 1 @egress))
                  (is (wait-until #(= {resource/microdollars (- 1000000M (bigdec cost))
                                       resource/model-dispatches 9M}
                                      (resource/run-balance room parent-id))
                                  wait-ms)
                      "the parent is left with its grant less the call's cost and admission")))
              (deliver release-parent true)
              (is (= :parent-done (:run/value (deref parent wait-ms ::timeout))))))))
      (finally
        (deliver release-parent true)
        (deliver parent-runtime [::closed nil])
        (close-resource-test-room! room conn)))))

(deftest a-sandbox-reads-spend-of-its-own-subtree-only
  (let [[room conn] (resource-test-room :budget-sandbox)
        [r a b] (repeatedly 3 random-uuid)
        md #(hash-map resource/microdollars %)
        sum-in (fn [ceiling code]
                 (let [sci-ctx (sandbox/fork-for-session (:ctx room))]
                   (agent-ns/add-programming-ns! sci-ctx (:id room) (:ctx room) ceiling)
                   (spindel/with-world (:ctx room)
                     (sandbox/eval-code sci-ctx (str "(require '[dvergr.agent :as agent]) " code)))))]
    (try
      (ts/mint! room {:id (random-uuid) :resources (md 100M)})
      (ledger-runs! room [{:id r} {:id a :parent r :role :candidate} {:id b :parent r :role :judge}])
      (resource/allocate-run! room r nil (md 100M))
      (resource/allocate-run! room a r (md 40M))
      (resource/allocate-run! room b r (md 40M))
      (resource/consume! room r {:id (random-uuid) :resources (md 5M)})
      (resource/consume! room a {:id (random-uuid) :resources (md 7M)})
      (resource/consume! room b {:id (random-uuid) :resources (md 9M)})
      (is (= {:unassigned (md 5M) :candidate (md 7M) :judge (md 9M)}
             (:value (sum-in {:parent-run r} "(agent/spend-by-role)")))
          "the current Run and its descendants")
      (is (= {:candidate (md 7M)} (:value (sum-in {:parent-run a} "(agent/spend-by-role)")))
          "a child sees neither its parent nor its sibling")
      (is (not (:success (sum-in {:parent-run a} (str "(agent/spend-by-role #uuid \"" r "\")"))))
          "no other subtree can be named")
      (is (not (:success (sum-in nil "(agent/spend-by-role)")))
          "without a current Run there is no subtree")
      (finally
        (doseq [id [a b r]] (run/finish! id :completed))
        (close-resource-test-room! room conn)))))

(deftest a-run-its-program-ended-waits-for-its-children-a-stopped-one-cancels-them
  ;; R6 as the supervisor had it: a program that ended (here: its own
  ;; :failed, or :waiting) leaves its children to finish; a program that
  ;; threw cancels them before the Run waits for its family
  (doseq [[ending expected] [[:failed :completed] [:waiting :completed] [:throws :cancelled]]]
    (testing (str "program " ending)
      (let [room (test-room (keyword (str "family-" (name ending) "-" (random-uuid))))
            team (-> (roster/make-roster {:id :family-team})
                     (roster/make-agent {:id :parent :program {:kind :scripted :reply :unused}})
                     (roster/make-agent {:id :child :program {:kind :scripted :delay-ms 300 :reply :done}}))
            status-key (keyword "dvergr.agent.program" "status")
            value-key (keyword "dvergr.agent.program" "value")
            reason-key (keyword "dvergr.agent.program" "reason")
            child-id (promise)
            execute @#'program/execute-program
            execute-program
            (fn [control-room work-room run-id chat-id agent task trigger rc]
              (if (= :parent (:agent/id agent))
                (spindel/task
                 (host/blocking
                  (deliver child-id
                           (program/run-id
                            (spindel/with-world (:ctx work-room)
                              (#'program/own-child!
                               rc #(program/hire-in! control-room work-room team :child
                                                     {:task :work :parent-run run-id}))))))
                 (case ending
                   :throws (throw (ex-info "the program failed" {}))
                   {status-key ending value-key nil reason-key :ended}))
                (execute control-room work-room run-id chat-id agent task trigger rc)))]
        (try
          (with-redefs-fn {#'program/execute-program execute-program}
            (fn []
              (spindel/with-world (:ctx room)
                (let [parent (program/hire! room team :parent {:task :coordinate})]
                  (deref parent wait-ms ::timeout)
                  (is (= expected (:run/status (run/run room (deref child-id wait-ms nil))))
                      "the child's end")))))
          (finally (d/close-room! room)))))))

(deftest a-single-use-run-enters-once-whatever-its-debit-replays
  ;; the admission debit keeps its stable id; the entry is claimed apart:
  ;; a debit replayed as a duplicate (its acknowledgement lost, or a failure
  ;; before the entry) enters, and only a second entry is refused
  (doseq [[case debit entered?]
          [["a replayed debit with no entry yet enters" {:status :duplicate} true]
           ["a second entry is refused" nil false]]]
    (testing case
      (let [[room conn] (resource-test-room (keyword (str "cli-entry-" (random-uuid))))
            calls (atom [])
            team (roster/make-agent
                  (roster/make-roster)
                  {:id :worker :tools #{} :model-policy {:provider :claude-code :model "claude-code-haiku"}
                   :program {:kind :llm :execution-mode :text :single-use? true
                             :max-model-steps 1 :auto-compact? false}})
            consume! resource/consume!
            claim! resource/claim-cli-entry!]
        (try
          (resource/install-unit! room {:symbol resource/cli-run-admissions :name "CLI Run admissions" :precision 0})
          (ts/mint! room {:id (random-uuid) :resources {resource/cli-run-admissions 1M}})
          (with-redefs [providers/ensure-initialized! (constantly nil)
                        providers/get-provider! (constantly (claude-code/create {}))
                        claude-code/execution-policy (constantly {:version 1 :mode :text :cli-version "test"})
                        model-chat/chat (fn [_ opts]
                                          (swap! calls conj opts)
                                          {:content "" :usage {:input-tokens 0 :output-tokens 0}
                                           :stop-reason :end-turn})
                        ;; the debit as its replay answers it
                        resource/consume! (fn [room run-id spec]
                                            (let [r (consume! room run-id spec)] (or debit r)))
                        ;; an earlier entry claimed it already
                        resource/claim-cli-entry! (fn [room run-id]
                                                    (when-not entered? (claim! room run-id))
                                                    (claim! room run-id))]
            (let [handle (spindel/with-world (:ctx room)
                           (program/hire! room team :worker
                                          {:task "Enter once" :settlement :discard
                                           :resources {resource/cli-run-admissions 1M}}))
                  result (spindel/with-world (:ctx room) @handle)]
              (is (= (if entered? 1 0) (count @calls)) (pr-str result))
              (is (false? (claim! room (program/run-id handle))) "its one entry is claimed")))
          (finally (close-resource-test-room! room conn)))))))

(deftest oversized-hire-reports-context-limit-without-a-provider-call
  (let [room (test-room :context-limit-hire)
        team (roster/make-agent
              (roster/make-roster)
              {:id :worker :tools #{} :model-policy {:provider :test :model "codex-subscription-luna-6"}
               :program {:kind :llm :auto-compact? true}})
        calls (atom 0)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/turn-window (constantly 1)
                    model-chat/chat (fn [& _] (swap! calls inc) (throw (ex-info "unexpected call" {})))]
        (let [handle (spindel/with-world (:ctx room)
                       (program/hire! room team :worker {:task "a task larger than one token"}))
              result (spindel/with-world (:ctx room) @handle)
              durable (run/run room (program/run-id handle))]
          (is (= :failed (:run/status result) (:run/status durable)))
          (is (= :context-limit (:run/reason result) (:run/reason durable)))
          (is (= (turn-outcome/diagnostic turn-outcome/context-limit) (:run/error durable)))
          (is (zero? @calls))))
      (finally (d/close-room! room)))))

(deftest a-helper-can-wake-and-hear-its-coordinator-before-it-finishes
  (let [[room conn] (resource-test-room :live-coordination)
        lead (random-uuid)
        seen (atom {})
        parent-waiting (promise)
        arm coordination/arm!
        eval! (fn [ctx code]
                (let [sci (chat-context/sci-context-in ctx (:spindel-ctx ctx))
                      {:keys [value error]} (sandbox/eval-code sci code)]
                  (when error (throw (ex-info (pr-str error) {})))
                  value))
        team (roster/make-agent (roster/make-roster)
                                {:id :lead :tools #{} :model-policy {:provider :test :model "stub"}
                                 :program {:kind :llm :max-model-steps 5 :auto-compact? false}})
        hire "(require '[dvergr.agent :as agent])
              (def h (agent/hire! (agent/make-agent (agent/roster)
                       {:id :helper :tools #{} :model-policy {:provider :test :model \"stub\"}
                        :program {:kind :llm :max-model-steps 3 :auto-compact? false}})
                       :helper {:task \"Count choices\" :settlement :discard
                                :resources {\"microUSD\" 1000000M \"model-dispatch\" 3M}}))"
        turn (fn [ctx {:keys [run-id turn-number]}]
               (let [parent? (= lead run-id)
                     key [(if parent? :lead :helper) turn-number]]
                 (swap! seen assoc key (mapv :message/content (chat-context/get-messages ctx)))
                 (case key
                   [:lead 0] (eval! ctx hire)
                   [:helper 0] (do
                                 (assert (deref parent-waiting 20000 false))
                                 (is (uuid? (eval! ctx "(dvergr.agent/ask-parent! \"Need baseline\")"))))
                   [:lead 1] (let [question (second (re-find #":question-id #uuid \"([^\"]+)\""
                                                             (str (last (@seen key)))))]
                               (is (some? question))
                               (is (uuid? (eval! ctx (str "(agent/reply! h \"Baseline is 63\" #uuid \"" question "\")")))))
                   nil)
                 (chat-context/add-message! ctx {:role :assistant :content (if parent? "summary" "counted")})
                 :complete))]
    (try
      (resource/install-unit! room {:symbol resource/model-dispatches :precision 0})
      (let [grant {resource/microdollars 4000000M resource/model-dispatches 10M}]
        (ts/mint! room {:id (random-uuid) :resources grant})
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      coordination/arm! (fn [box world]
                                          (let [h (arm box world)]
                                            (deliver parent-waiting true)
                                            h))
                      chat-agent/run-agent-turn! turn]
          (spindel/with-world (:ctx room)
            (let [h (program/hire-prepared-in! room room team :lead {:task "coordinate" :resources grant}
                                               nil nil {:id lead})
                  result (deref h 60000 nil)]
              (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/status :run/error])))
              (is (= 1 (count (filter #(re-find #"Need baseline" (str %)) (@seen [:lead 1])))))
              (is (= 1 (count (filter #(re-find #"Baseline is 63" (str %)) (@seen [:helper 1])))))
              (is (some #(re-find #"counted" (str %)) (@seen [:lead 2])))
              (is (= 1 (count (:run/caused-by (run/run room lead)))))
              (is (= 2 (count (filter #(and (= :_runs (:from %)) (= :_runs (:to %))) (d/log room)))))))))
      (finally
        (close-resource-test-room! room conn)
        (dh/release conn)))))

(deftest steering-wakes-a-coordinator-with-an-sci-helper
  (let [[room conn] (resource-test-room :waiting-for-owner)
        parked (promise)
        signal (atom false)
        guidance (atom nil)
        seen (atom [])
        team (roster/make-agent (roster/make-roster)
                                {:id :lead :tools #{} :model-policy {:provider :test :model "stub"}
                                 :program {:kind :llm :max-model-steps 4 :auto-compact? false}})
        hire "(require '[dvergr.agent :as agent])
              (def h (agent/hire! (agent/make-agent (agent/roster)
                       {:id :worker :tools #{} :sandbox #{}
                        :program {:kind :sci :entrypoint 'worker/main :timeout-ms 60000
                                  :source \"(ns worker) (defn main [_] (:text @(dvergr.agent/message-at 0)))\"}})
                       :worker {:task :count :settlement :discard}))"
        turn (fn [ctx {:keys [turn-number]}]
               (let [sci (chat-context/sci-context-in ctx (:spindel-ctx ctx))
                     code (case turn-number
                            0 hire
                            1 "(agent/send! h \"received baseline\")"
                            nil)]
                 (swap! seen conj (mapv :message/content (chat-context/get-messages ctx)))
                 (when code
                   (when-let [err (:error (sandbox/eval-code sci code))]
                     (throw (ex-info (pr-str err) {}))))
                 (chat-context/add-message! ctx {:role :assistant :content "summary"})
                 :complete))]
    (try
      (resource/install-unit! room {:symbol resource/model-dispatches :precision 0})
      (let [grant {resource/microdollars 4000000M resource/model-dispatches 10M}]
        (ts/mint! room {:id (random-uuid) :resources grant})
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/run-agent-turn! turn]
          (spindel/with-world (:ctx room)
            (let [h (program/hire-prepared-in!
                     room room team :lead {:task "coordinate" :resources grant} nil nil
                     {:guidance-ready? signal
                      :on-wait #(when % (deliver parked true))
                      :take-guidance! (fn [_] (first (reset-vals! guidance nil)))})]
              (is (= true (deref parked wait-ms false)))
              (reset! guidance "Reviewed evidence ready")
              (reset! signal true)
              (let [result (deref h 60000 nil)]
                (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/status :run/error])))
                (is (= 3 (count @seen)))
                (is (= 1 (count (filter #(re-find #"Reviewed evidence ready" (str %)) (get @seen 1)))))
                (is (some #(re-find #"received baseline" (str %)) (get @seen 2)))
                (is (empty? (.getWatches signal))))))))
      (finally
        (close-resource-test-room! room conn)
        (dh/release conn)))))
