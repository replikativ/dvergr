(ns dvergr.agent.evaluation-acknowledgement-test
  "What an evaluation certifies (doc/evaluation-model.md, \"What is
   certified\"): only an execution the Run's finish acknowledged (the
   candidate entered, every cleanup succeeded, a completion by the
   deadline), with its effect log written and referenced with the Attempt;
   and the evaluation's join waits for what its custody of the Run still has
   to do (cancel, the Run's end, the uncertified world's discard)."
  (:require [dvergr.test-support :as ts]
            [clojure.core.async :as async]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [datahike.connections :as dh-connections]
            [datahike.gc :as gc]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.sci-program :as sci-program]
            [dvergr.agent.run :as run]
            [dvergr.agent.trajectory :as trajectory]
            [dvergr.agent.world :as world]
            [dvergr.artifact :as artifact]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.chat.outcome :as turn-outcome]
            [dvergr.discourse :as d]
            [dvergr.effects :as effects]
            [dvergr.model.api.openai :as openai]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.providers :as providers]
            [dvergr.resource :as resource]
            [dvergr.room.registry :as registry]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [jsonista.core :as json]
            [org.replikativ.spindel.core :as spindel]))

(use-fixtures :once
  (fn [f]
    (let [prev (paths/home)]
      (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-evaluation-ack-test-" (random-uuid)))
      (sdb/reset-conn!)
      (try (f)
           (finally (sdb/reset-conn!) (paths/set-home! prev))))))

;; the rooms a test made: closed after it, so none stays registered
(def ^:private ^:dynamic *rooms* nil)

(use-fixtures :each
  (fn [f]
    (binding [*rooms* (atom [])]
      (try (f)
           (finally (doseq [room @*rooms*] (d/close-room! room)))))))

(defn- test-room [prefix]
  ;; a store with a ledger: an LLM candidate runs on a grant
  (let [id (keyword (str prefix "-" (random-uuid)))
        room (d/make-room {:id id :ctx (rctx/world) :store (ts/ledger-store id)})]
    (swap! *rooms* conj room)
    room))

(defn- definition [id opts]
  (environment/make-environment
   (merge {:id id
           :task {:claim 42}
           :verifier {:id :test/exact :version 1 :basis "test:v1"}
           :limits {:timeout-ms 5000 :cancel-timeout-ms 1000}
           :world {:isolation :ctx :settlement :discard}}
          opts)))

(defn- evaluator [observed]
  (evaluation/make-evaluator
   {:id :test/exact :version 1 :basis "test:v1"
    :capture (fn [_] {:captured true})
    :observe (fn [{:keys [default]}] (swap! observed inc) default)
    :verify (fn [environment evidence]
              (let [exact? (= (:environment/task environment) (:result evidence))]
                {:checks {:exact? exact?} :reward (if exact? 1.0 0.0)}))}))

(defn- team [program]
  (roster/make-agent (roster/make-roster) {:id :candidate :program program}))

(defn- evaluate! [room team env ev opts]
  (spindel/with-world (:ctx room)
    (try {:value (spindel/value (evaluation/evaluate room team :candidate env ev
                                                     (ts/granted room team :candidate env opts))
                                30000 ::timeout)}
         (catch clojure.lang.ExceptionInfo e {:error e}))))

(defn- fault [{:keys [error]}]
  (some-> error ex-cause ex-data))

(defn- only-run [room]
  (first (run/runs room)))

(deftest a-failed-cleanup-certifies-nothing
  ;; A trusted setup's final flush throws after the candidate returned. The
  ;; capture, registered before it, still ran on what was flushed so far.
  (let [room (test-room "ack-cleanup")
        observed (atom 0)
        setup (evaluation/make-world-setup
               {:id :test/flushing :version 1
                :prepare (fn [{:keys [register-cleanup!]}]
                           (register-cleanup! (fn [] (throw (ex-info "final flush failed" {}))))
                           {})})
        env (definition :test/flush {:world {:isolation :ctx :settlement :discard
                                             :setup (evaluation/world-setup-ref setup)}})
        r (evaluate! room (team {:kind :echo}) env (evaluator observed) {:world-setup setup})]
    (is (= ::evaluation/certification-failed (:type (ex-data (:error r)))))
    (is (= :cleanup-failed (:fault (fault r))))
    (is (zero? @observed) "the observer and verifier never see it")
    (is (empty? (room-store/-list-attempts (:store room) (room-store/conversation-id room) {})))
    (testing "the terminal Run stays for diagnosis"
      (is (= [:failed :cleanup-error] ((juxt :run/status :run/reason) (only-run room)))))))

(deftest an-allocation-that-failed-after-setup-certifies-nothing
  ;; The memory store keeps no ledger: the Run's allocation fails after its
  ;; setup succeeded, so the candidate never entered.
  (let [room (test-room "ack-allocation")
        observed (atom 0)
        setup (evaluation/make-world-setup {:id :test/plain :version 1 :prepare (fn [_] {})})
        env (definition :test/alloc {:world {:isolation :ctx :settlement :discard
                                             :setup (evaluation/world-setup-ref setup)
                                             :resources {"microUSD" 1000}}})
        r (evaluate! room (team {:kind :echo}) env (evaluator observed) {:world-setup setup})]
    (is (= :candidate-not-entered (:fault (fault r))))
    (is (zero? @observed))
    (is (= [:failed :resource-allocation-failed] ((juxt :run/status :run/reason) (only-run room))))))

(deftest a-completion-after-the-deadline-certifies-nothing
  ;; The deadline's timer is delivered late (simulated: the Run's deadline
  ;; sleep is 600 ms longer than the time left), and the candidate returns
  ;; 200 ms after the deadline, before that timer: the Run completes, and the
  ;; return time at the deadline's boundary says it was overdue.
  (let [room (test-room "ack-overdue")
        observed (atom 0)
        env (definition :test/late {:limits {:timeout-ms 500 :on-limit :verdict}})
        real @#'program/remaining-ms
        r (with-redefs [program/remaining-ms (fn [d] (+ 600 (real d)))]
            (evaluate! room (team {:kind :echo :delay-ms 700}) env (evaluator observed) {}))]
    (is (= ::evaluation/overdue-completion (:type (fault r))))
    (is (pos? (get-in (fault r) [:run/execution :overdue-ms])))
    (is (zero? @observed) "no quality verdict outside the budget")
    (is (= :completed (:run/status (only-run room))) "the durable Run is not rewritten")))

(deftest a-deadline-during-protocol-initialization-is-a-host-fault
  (let [room (test-room "ack-protocol-initialization")
        observed (atom 0)
        entries (atom 0)
        initialized (promise)
        protocol (evaluation/make-protocol
                  {:id :test/slow-inputs
                   :inputs (fn [_]
                             (deliver initialized true)
                             (Thread/sleep 1500)
                             {})
                   :run (fn [_] (swap! entries inc) {:claim 42})})
        env (definition :test/protocol-initialization
              {:world {:settlement :discard :protocol (evaluation/protocol-ref protocol)}
               :limits {:timeout-ms 800 :on-limit :verdict}})
        r (evaluate! room (team {:kind :echo}) env (evaluator observed) {:protocol protocol})]
    (is (realized? initialized))
    (is (some? (:error r)) "the timeout is not a verdict about an unentered candidate")
    (is (zero? @entries))
    (is (zero? @observed))
    (is (empty? (room-store/-list-attempts (:store room) (room-store/conversation-id room) {})))))

(deftest a-model-failure-after-the-deadline-certifies-nothing
  (let [room (test-room "ack-overdue-model-failure")
        observed (atom 0)
        env (definition :test/overdue-failure {:limits {:timeout-ms 20000 :on-limit :verdict}})
        team (roster/make-agent
              (roster/make-roster)
              {:id :candidate :tools #{}
               :model-policy {:provider :test :model "codex-subscription-luna-6"}
               :program {:kind :llm :max-model-steps 1 :auto-compact? false}})
        clock (atom (System/nanoTime))
        r (with-redefs [program/candidate-clock #(long @clock)
                        providers/ensure-initialized! (constantly nil)
                        chat-agent/run-agent-turn! (fn [_ _]
                                                     (swap! clock + 30000000000)
                                                     turn-outcome/repeated-tool-call)]
            (evaluate! room team env (evaluator observed) {}))]
    (is (= :overdue-model-failure (:fault (fault r))))
    (is (pos? (get-in (fault r) [:run/execution :overdue-ms])))
    (is (zero? @observed))
    (is (= [:failed :repeated-tool-call] ((juxt :run/status :run/reason) (only-run room))))
    (is (empty? (room-store/-list-attempts (:store room) (room-store/conversation-id room) {})))))

(deftest llm-timeout-verdict-requires-transport-handoff
  (let [agent (roster/make-agent
               (roster/make-roster)
               {:id :candidate :tools #{}
                :model-policy {:provider :openai :model "gpt-5.6-luna"}
                :program {:kind :llm :max-model-steps 1 :auto-compact? false}})
        fake-provider (openai/create {:api-key "fixture"})
        format-messages chat-agent/messages->api-format]
    (doseq [stall-at [:formatting :transport]]
      (let [room (test-room (str "ack-llm-deadline-" (name stall-at)))
            env (definition :test/llm-timeout {:limits {:timeout-ms 20000 :on-limit :verdict}})
            observed (atom 0)
            formatting? (promise)
            dispatches (atom 0)
            r (with-redefs [program/remaining-ms (constantly 3500)
                            providers/ensure-initialized! (constantly nil)
                            providers/get-provider! (constantly fake-provider)
                            chat-agent/messages->api-format
                            (fn [& args]
                              (deliver formatting? true)
                              (when (= :formatting stall-at) (Thread/sleep 10000))
                              (apply format-messages args))
                            gateway/*request-fn* (fn [_]
                                                   (swap! dispatches inc)
                                                   (Thread/sleep 10000))]
                (evaluate! room agent env (evaluator observed) {}))]
        (is (realized? formatting?))
        (if (= :formatting stall-at)
          (do (is (= :provider-not-entered (:fault (fault r))))
              (is (zero? @dispatches))
              (is (zero? @observed))
              (is (empty? (room-store/-list-attempts (:store room) (room-store/conversation-id room) {}))))
          (do (is (= 1 @dispatches) (some-> (:error r) ex-message))
              (is (= :model (get-in r [:value :attempt-receipt :attempt/metrics :failure :kind])))
              (is (= 1 @observed))))))))

(deftest a-completion-by-the-deadline-is-scored
  (let [room (test-room "ack-in-time")
        observed (atom 0)
        r (evaluate! room (team {:kind :echo}) (definition :test/in-time {}) (evaluator observed) {})]
    (is (= 1.0 (get-in r [:value :attempt-receipt :attempt/reward])))
    (is (= 1 @observed))))

(deftest certification-reports-discard-recovery-until-its-hook-is-acknowledged
  (let [room (test-room "ack-certified-discard")
        r (with-redefs [d/fork-settled! (fn [_ _] (throw (ex-info "unregister unavailable" {})))]
            (evaluate! room (team {:kind :echo}) (definition :test/discard-recovery {})
                       (evaluator (atom 0)) {}))
        error (ex-data (:error r))
        run-id (:run/id error)
        fork (registry/lookup (:run/world error))]
    (is (= ::evaluation/settlement-recovery-required (:type error)))
    (is (some? (:attempt error)) "the certification itself committed")
    (is (= :discarded (:run/settlement-status error)))
    (is (false? (get-in error [:run/settlement-report :complete?])))
    (is (= :failed (get-in error [:run/settlement-report :hook])))
    (is (some? fork))
    (is (= :discard-recovery-required (:run/settlement-reason (run/run room run-id))))
    (is (= {} (d/resume-settlement-closes! (:id room) 5000)))
    (is (:complete? (d/settlement-report fork)))
    (is (= :evaluation-policy (:run/settlement-reason (run/run room run-id))))
    (is (nil? (registry/lookup (:id fork))))))

(deftest the-join-waits-for-a-late-admissions-run-and-its-discard
  (let [room (test-room "ack-late-admission")
        publish (promise)
        cleanup-entered (promise)
        release (promise)
        admitted (promise)
        hire! program/hire-prepared-in!
        setup (evaluation/make-world-setup
               {:id :test/blocking-cleanup :version 1
                :prepare (fn [{:keys [register-cleanup!]}]
                           (register-cleanup! (fn []
                                                (deliver cleanup-entered true)
                                                (deref release 15000 nil)
                                                nil))
                           {})})
        env (definition :test/late-admission {:world {:isolation :ctx :settlement :discard
                                                      :setup (evaluation/world-setup-ref setup)}})]
    (with-redefs [program/hire-prepared-in!
                  (fn [& args]
                    (let [handle (apply hire! args)]
                      (deliver admitted handle)
                      (deref publish 15000 nil)
                      handle))]
      (spindel/with-world (:ctx room)
        (let [task (evaluation/evaluate room (team {:kind :echo}) :candidate env (evaluator (atom 0))
                                        {:world-setup setup})]
          (try
            (let [handle (deref admitted 10000 nil)]
              (is (some? handle))
              (is (true? (deref cleanup-entered 10000 false)))
              (spindel/cancel-task! task)
              (deliver publish true)
              (is (= ::not-joined (spindel/await-joined task 1000 ::not-joined))
                  "the Run's cleanup still blocks after its late admission was delivered")
              (deliver release true)
              (is (true? (spindel/await-joined task 20000 ::not-joined)))
              (when handle
                (let [id (program/run-id handle)]
                  (is (not (run/live? id)) "joined after the Run ended")
                  (is (= :discarded (:run/settlement-status (run/run room id)))))))
            (finally
              (deliver publish true)
              (deliver release true))))))))

(deftest an-abandoned-world-is-discarded-after-its-hiring-world-was-released
  ;; The evaluation runs in a body of world `w2`, its hiring world. The Run
  ;; completes (its world held, uncertified, behind the deferred gate); while
  ;; its finish is in a cleanup the evaluation is cancelled and `w2`
  ;; released. The custody reads the Run's end from the host's witness, not
  ;; from `w2`, and discards the world.
  (let [room (test-room "ack-witness")
        in-cleanup (promise)
        release (promise)
        setup (evaluation/make-world-setup
               {:id :test/slow-finish :version 1
                :prepare (fn [{:keys [register-cleanup!]}]
                           (register-cleanup! (fn [] (deliver in-cleanup true) (deref release 10000 nil) nil))
                           {})})
        env (definition :test/witness {:world {:isolation :ctx :settlement :discard
                                               :setup (evaluation/world-setup-ref setup)}})
        ids (atom [])
        real run/start!
        w2 (rctx/world)]
    (with-redefs [run/start! (fn [& args] (let [r (apply real args)] (swap! ids conj (:run/id r)) r))]
      (let [outer (spindel/with-world w2
                    (spindel/task
                     (spindel/await (evaluation/evaluate room (team {:kind :echo}) :candidate env (evaluator (atom 0))
                                                         {:world-setup setup}))))]
        (is (deref in-cleanup 10000 false))
        (spindel/with-world w2 (spindel/cancel-task! outer))
        (spindel/release-world! w2)
        (deliver release true)
        (is (true? (spindel/await-complete w2 20000 ::not-complete))
            "the hiring world completes once the custody settled the Run")
        (let [durable (run/run room (first @ids))]
          (is (= :completed (:run/status durable)))
          (is (= :discarded (:run/settlement-status durable)))
          (is (nil? (some-> (:run/world durable) registry/lookup forks/deferred?))
              "no uncertified world stays held"))))))

;; ---------------------------------------------------------------------------
;; The effect log is written and referenced with the Attempt

(defn- datahike-room [prefix]
  (let [id (keyword (str prefix "-" (random-uuid)))
        cfg {:store {:backend :file :id (random-uuid)
                     :path (str (java.nio.file.Files/createTempDirectory
                                 "evaluation-ack-" (make-array java.nio.file.attribute.FileAttribute 0)) "/db")}
             :keep-history? true :schema-flexibility :write :commit-graph? false
             :writer {:backend :self :writer-ownership :exclusive}}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title (name id)})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      {:room (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)})
       :conn conn :cfg cfg})))

(deftest a-review-discard-keeps-its-recovery-marker-and-intended-reason
  (let [{:keys [room conn cfg]} (datahike-room "ack-review-discard")
        original run/update-durable-settlement!]
    (try
      (let [r (evaluate! room (team {:kind :echo})
                         (definition :test/review-discard {:world {:isolation :ctx :settlement :review}})
                         (evaluator (atom 0)) {})
            run-id (get-in r [:value :run/id])
            fork (registry/lookup (get-in r [:value :run/result :run/world]))
            failed (fn [f]
                     (with-redefs [run/update-durable-settlement!
                                   (fn [owner id status reason]
                                     (if (and (= id run-id) (= :first-reason reason))
                                       (throw (ex-info "settlement write unavailable" {}))
                                       (original owner id status reason)))]
                       (f)))]
        (is (some? fork) (pr-str (:error r)))
        (testing "lost preparation acknowledgment does not publish a discard decision"
          (with-redefs [run/update-durable-settlement!
                        (fn [owner id status reason]
                          (original owner id status reason)
                          (when (and (= id run-id) (= :recovery-required status))
                            (throw (ex-info "lost preparation acknowledgment" {}))))]
            (let [result (forks/discard! fork :not-claimed)]
              (is (false? (:ok? result)))
              (is (= :open (get-in result [:settlement :decision])))
              (is (= :recovery-required (:run/settlement-status (run/run room run-id)))))))
        (failed
         (fn []
           (is (false? (:ok? (forks/discard! fork :first-reason))))
           (is (d/room-closed? fork) "runtime and registration were closed before the durable write")
           (is (= :stuck (:status (d/close-room! fork {:deadline-ms 5000}))))
           (is (false? (:ok? (forks/discard! fork :second-reason))))
           (is (contains? (d/resume-settlement-closes! (:id room) 5000) (:id fork)))
           (binding [dh-connections/*connections* (atom {})]
             (let [reader (dh/connect (assoc-in cfg [:writer :writer-ownership] :shared))]
               (try
                 (is (not (identical? conn reader)))
                 (let [reopened (assoc room :store (datahike-store/make reader))]
                   (is (= [:discarded :discard-recovery-required]
                          ((juxt :run/settlement-status :run/settlement-reason) (run/run reopened run-id)))))
                 (finally (dh/release reader)))))))
        (let [replacement (d/make-room {:id (:id fork) :ctx (rctx/world)})]
          (try
            (is (= {} (d/resume-settlement-closes! (:id room) 5000)))
            (is (identical? replacement (registry/lookup (:id fork))))
            (finally (d/close-room! replacement))))
        (is (= :first-reason (:run/settlement-reason (run/run room run-id))))
        (is (:ok? (forks/discard! fork :third-reason)))
        (is (= :first-reason (:run/settlement-reason (run/run room run-id)))))
      (finally (d/close-room! room) (dh/release conn) (dh/delete-database cfg)))))

(deftest a-cascading-discard-retains-a-failed-run-projection
  (let [room (test-room "ack-cascade-discard")
        parent (d/fork-room room {:isolation :ctx :clone-participants? false})
        r (evaluate! room (team {:kind :echo})
                     (definition :test/cascade-discard {:world {:isolation :ctx :settlement :review}})
                     (evaluator (atom 0)) {:world-parent parent})
        run-id (get-in r [:value :run/id])
        fork (registry/lookup (get-in r [:value :run/result :run/world]))
        original run/update-durable-settlement!]
    (is (some? fork) (pr-str (:error r)))
    (with-redefs [run/update-durable-settlement!
                  (fn [owner id status reason]
                    (if (and (= id run-id) (= :parent-discarded reason))
                      (throw (ex-info "cascade write unavailable" {}))
                      (original owner id status reason)))]
      (d/discard parent)
      (is (= :failed (:hook (d/settlement-report fork))))
      (is (false? (:complete? (d/settlement-report fork))))
      (is (contains? (d/resume-settlement-closes! (:id parent) 5000) (:id fork))))
    (is (= {} (d/resume-settlement-closes! (:id parent) 5000)))
    (is (:complete? (d/settlement-report fork)))
    (is (= :parent-discarded (:run/settlement-reason (run/run room run-id))))))

(deftest a-root-close-retries-its-parent-ended-run-projection
  (let [record-room (test-room "ack-close-record")
        parent (test-room "ack-close-parent")
        r (evaluate! record-room (team {:kind :echo})
                     (definition :test/parent-ended {:world {:isolation :ctx :settlement :review}})
                     (evaluator (atom 0)) {:world-parent parent})
        run-id (get-in r [:value :run/id])
        fork (registry/lookup (get-in r [:value :run/result :run/world]))
        original run/update-durable-settlement!
        entered (promise)
        unblock (promise)]
    (is (some? fork) (pr-str (:error r)))
    (with-redefs [run/update-durable-settlement!
                  (fn [record id status reason]
                    (when (and (= id run-id) (= :parent-ended reason))
                      (when (deliver entered true) (deref unblock 10000 nil))
                      (throw (ex-info "parent-ended Run write unavailable" {})))
                    (original record id status reason))]
      (let [closing (future (d/close-room! parent {:deadline-ms 5000}))]
        (try
          (is (true? (deref entered 5000 false)))
          (is (false? (realized? closing)) "the journal writer still holds the root open")
          (is (identical? fork (registry/lookup (:id fork))))
          (finally (deliver unblock true)))
        (let [result (deref closing 10000 ::timeout)]
          (is (= :stuck (:status result)) (pr-str result))
          (is (contains? (get-in result [:open :settlement-closes]) (:id fork)))
          (is (identical? parent (registry/lookup (:id parent)))))))
    (is (nil? (d/close-room! parent {:deadline-ms 5000})))
    (is (nil? (registry/lookup (:id fork))))
    (is (= [:discarded :parent-ended]
           ((juxt :run/settlement-status :run/settlement-reason) (run/run record-room run-id))))))

(deftest an-implicit-settlement-retains-its-independent-record-room-through-the-write
  (let [record-room (test-room "implicit-record")
        parent (test-room "implicit-fixture")
        result (evaluate! record-room (team {:kind :echo})
                          (definition :test/implicit-record {:world {:isolation :ctx :settlement :review}})
                          (evaluator (atom 0)) {:world-parent parent})
        id (get-in result [:value :run/id])
        entered (promise)
        unblock (promise)
        write! run/update-durable-settlement!]
    (with-redefs [run/update-durable-settlement!
                  (fn [room run-id status reason]
                    (when (and (= id run-id) (= :parent-ended reason))
                      (deliver entered true)
                      (loop []
                        (when (= ::interrupted
                                 (try (deref unblock 10000 nil)
                                      (catch InterruptedException _ ::interrupted)))
                          (recur))))
                    (write! room run-id status reason))]
      (let [closing (future (d/close-room! parent {:deadline-ms 5000}))]
        (try
          (is (true? (deref entered 5000 false)))
          (is (= :stuck (:status (d/close-room! record-room {:deadline-ms 100}))))
          (is (identical? record-room (registry/lookup (:id record-room))))
          (is (not (spindel/released? (:ctx record-room))))
          (finally (deliver unblock true)))
        (is (nil? (deref closing 10000 ::timeout)))))
    (is (= :parent-ended (:run/settlement-reason (run/run record-room id))))
    (is (nil? (d/close-room! record-room)))))

(deftest an-implicit-settlement-requires-its-original-record-incarnation
  (let [record-room (test-room "implicit-original")
        parent (test-room "implicit-fixture")
        result (evaluate! record-room (team {:kind :echo})
                          (definition :test/implicit-replacement {:world {:isolation :ctx :settlement :review}})
                          (evaluator (atom 0)) {:world-parent parent})
        id (get-in result [:value :run/id])
        fork (registry/lookup (get-in result [:value :run/result :run/world]))
        stuck! #(do (is (= :stuck (:status (d/close-room! parent {:deadline-ms 5000}))))
                    (is (= ::d/settlement-record-unavailable
                           (get-in (d/settlement-report fork) [:hook-error :type]))))]
    ;; Remove the registry entry while keeping the original fixture store
    ;; alive, so the same incarnation can return after the two refusals.
    (registry/unregister! (:id record-room))
    (try
      (stuck!)
      (let [replacement (d/make-room {:id (:id record-room) :ctx (rctx/world) :store (memory/make)})]
        (try
          (stuck!)
          (is (nil? (run/run replacement id)))
          (is (= :review (:run/settlement-status (run/run record-room id))))
          (finally (d/close-room! replacement))))
      (finally (registry/register! record-room)))
    (is (nil? (d/close-room! parent {:deadline-ms 5000})))
    (is (= :parent-ended (:run/settlement-reason (run/run record-room id))))))

(deftest a-workspace-without-an-admitted-run-owes-no-record-projection
  (let [record-room (test-room "unused-record")
        parent (test-room "unused-fixture")
        fork (:work (world/open! parent (random-uuid) :review record-room))]
    (is (nil? (d/close-room! record-room)))
    (is (nil? (d/close-room! parent)))
    (is (:complete? (d/settlement-report fork)))))

(deftest a-record-rooms-close-waits-for-a-discard-acknowledgment
  (let [record-room (test-room "ack-discard-record")
        world-parent (test-room "ack-discard-parent")
        r (evaluate! record-room (team {:kind :echo})
                     (definition :test/discard-record-room {:world {:isolation :ctx :settlement :review}})
                     (evaluator (atom 0)) {:world-parent world-parent})
        run-id (get-in r [:value :run/id])
        fork (registry/lookup (get-in r [:value :run/result :run/world]))
        original run/update-durable-settlement!
        entered (promise)
        unblock (promise)]
    (with-redefs [run/update-durable-settlement!
                  (fn [owner id status reason]
                    (when (and (= id run-id) (= :review-rejected reason))
                      (deliver entered true)
                      (loop []
                        (when (= ::interrupted
                                 (try (deref unblock 10000 nil)
                                      (catch InterruptedException _ ::interrupted)))
                          (recur))))
                    (original owner id status reason))]
      (let [discarding (future (forks/discard! fork))]
        (try
          (is (true? (deref entered 5000 false)))
          (is (nil? (registry/lookup (:id fork))) "the claimed fork already left the registry")
          (let [close (d/close-room! record-room {:deadline-ms 300})]
            (is (= :stuck (:status close)))
            (is (contains? (get-in close [:open :settlement-closes]) (:id fork)))
            (is (not (spindel/released? (:ctx record-room)))))
          (finally (deliver unblock true)))
        (is (:ok? (deref discarding 5000 {})))))))

(deftest a-record-rooms-close-cannot-release-stores-during-discard-preparation
  (let [record-room (test-room "ack-discard-preparation-record")
        world-parent (test-room "ack-discard-preparation-parent")
        r (evaluate! record-room (team {:kind :echo})
                     (definition :test/discard-preparation-record {:world {:isolation :ctx :settlement :review}})
                     (evaluator (atom 0)) {:world-parent world-parent})
        run-id (get-in r [:value :run/id])
        fork (registry/lookup (get-in r [:value :run/result :run/world]))
        original run/update-durable-settlement!
        entered (promise)
        unblock (promise)]
    (with-redefs [run/update-durable-settlement!
                  (fn [owner id status reason]
                    (when (and (= id run-id) (= :recovery-required status)
                               (= :discard-recovery-required reason))
                      (deliver entered true)
                      (loop []
                        (when (= ::interrupted
                                 (try (deref unblock 10000 nil)
                                      (catch InterruptedException _ ::interrupted)))
                          (recur))))
                    (original owner id status reason))]
      (let [discarding (future (forks/discard! fork))]
        (try
          (is (true? (deref entered 5000 false)))
          (is (= :settling (d/fork-status fork)))
          (let [sibling (try (d/fork-room record-room {:isolation :ctx :clone-participants? false})
                             (catch clojure.lang.ExceptionInfo e e))]
            (is (= (:id record-room) (:parent-id sibling))
                "A sibling can fork while the discard writes its Run record")
            (when (:parent-id sibling) (d/discard sibling)))
          (let [close (d/close-room! record-room {:deadline-ms 300})]
            (is (= :stuck (:status close)))
            (is (= [(:incarnation fork)] (get-in close [:open :settlement-record-users])))
            (is (not (spindel/released? (:ctx record-room)))))
          (finally (deliver unblock true)))
        (is (:ok? (deref discarding 5000 {})))))))

(deftest a-merge-resolution-reads-back-a-lost-write-and-does-not-replay
  (let [{:keys [room conn cfg]} (datahike-room "ack-merge-resolution")
        entity (dh/q '[:find ?e . :in $ ?slug :where [?e :room/slug ?slug]]
                     @conn (room-store/room-id->slug (:id room)))
        real-system systems/system
        real-transact dh/transact
        title #(-> (dh/datoms @conn :eavt entity :chat/title) first :v)
        resolve! (#'forks/resolution-hook room [{:system ::title-store :entity entity
                                                 :attr :chat/title :theirs "theirs" :resolved "ours"}])
        writes (atom 0)]
    (try
      (dh/transact conn [[:db/add entity :chat/title "theirs"]])
      (with-redefs [systems/system (fn [context sid]
                                     (if (= sid ::title-store) {:conn conn} (real-system context sid)))
                    dh/transact (fn [connection tx]
                                  (let [result (real-transact connection tx)]
                                    (if (= :db.fn/cas (ffirst tx))
                                      (do (swap! writes inc) (throw (ex-info "lost write acknowledgment" {})))
                                      result)))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"lost write acknowledgment" (resolve!)))
        (is (= "ours" (title)))
        (resolve!)
        (dh/transact conn [[:db/add entity :chat/title "new parent edit"]])
        (resolve!)
        (is (= 1 @writes))
        (is (= "new parent edit" (title))))
      (finally (d/close-room! room) (dh/release conn) (dh/delete-database cfg)))))

(defn- evaluate-with-effects! [room perform-effects!]
  (let [original @#'program/execute-program]
    (with-redefs-fn
      {#'program/execute-program
       (fn [& args]
         (spindel/task
          (host/blocking
           (let [world (:ctx (second args))
                 boundary (effects/boundary-resolver nil nil {:world #(effects/world-handlers world)
                                                              :world-sink #(effects/world-sink world)})]
             (perform-effects! boundary)))
          (spindel/await (apply original args))))}
      #(evaluate! room (team {:kind :echo})
                  (definition :test/effect-log {:world {:isolation :ctx :settlement :discard :effects {:record true}}})
                  (evaluator (atom 0)) {}))))

(defn- evaluate-with-an-effect! [room]
  (evaluate-with-effects!
   room
   #(effects/perform! % {:effect :fs/read :resource {:path "a"}} (constantly "content"))))

(defn- export-rows [room attempts]
  (let [file (.toFile (java.nio.file.Files/createTempFile "attempt-evidence-" ".jsonl"
                                                          (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (trajectory/write-jsonl! file (mapv #(trajectory/trajectory room %) attempts))
      (mapv json/read-value (str/split-lines (slurp file)))
      (finally (.delete file)))))

(deftest jsonl-distinguishes-verdicts-and-faults-with-the-same-status
  (let [attempt (fn [kind]
                  {:attempt/id (random-uuid)
                   :attempt/receipt {:attempt/status :cancelled
                                     :attempt/reward 0
                                     :attempt/metrics {:timed-out? true :failure {:kind kind}}}})
        [verdict fault] (export-rows {} [(attempt :model) (attempt :infrastructure)])]
    (is (= ["cancelled" "cancelled"] (mapv #(get % "status") [verdict fault])))
    (is (= [true false] (mapv #(get % "verdict?") [verdict fault])))))

(deftest capped-effect-log-preserves-totals-and-reports-loss-in-jsonl
  (let [{:keys [room conn cfg]} (datahike-room "ack-capped-log")]
    (try
      (let [outcome (evaluate-with-effects!
                     room
                     (fn [boundary]
                       (try
                         (effects/perform! boundary {:effect :http/request :resource {:method :post}}
                                           #(effects/deny! {:effect :http/request} :blocked "fixture denial"))
                         (catch clojure.lang.ExceptionInfo e
                           (when-not (= :effect/denied (:type (ex-data e))) (throw e))))
                       (dotimes [_ 2000]
                         (effects/perform! boundary {:effect :fs/read :resource {:path "a"}} (constantly nil)))))
            attempt (get-in outcome [:value :attempt])
            [row] (export-rows room [attempt])
            totals (get row "effects-totals")
            receipts (get row "effects")]
        (is (= true (get row "verdict?")))
        (is (= "truncated" (get row "effects-status")))
        (is (= {"count" 2001 "retained" 2000 "once" 1 "denials" {"blocked" 1} "exact?" true} totals))
        (is (= 2000 (count receipts)))
        (is (every? #(= "fs/read" (get % "effect")) receipts)))
      (finally (d/close-room! room) (dh/release conn) (dh/delete-database cfg)))))

(deftest the-effect-log-is-kept-as-long-as-its-attempt
  (let [{:keys [room conn cfg]} (datahike-room "ack-log")]
    (try
      (let [attempt (get-in (evaluate-with-an-effect! room) [:value :attempt])
            fx (get-in attempt [:attempt/receipt :attempt/metrics :effects])]
        (is (= 1 (:count fx)))
        (is (string? (:log fx)))
        (is (= 1 (count (:receipts (grounds/attempt-effects room attempt)))))
        (testing "a storage collection keeps it: the Attempt references it"
          (let [collected (async/<!! (gc/gc-storage! @conn))]
            (is (not (instance? Throwable collected)) (str collected))
            (is (not (contains? (set collected) (parse-uuid (:log fx))))))
          (is (= 1 (count (:receipts (grounds/attempt-effects room attempt)))))))
      (finally (d/close-room! room) (dh/release conn) (dh/delete-database cfg)))))

(deftest a-log-that-cannot-be-written-certifies-nothing
  (let [{:keys [room conn cfg]} (datahike-room "ack-log-failure")
        real artifact/publish-values!]
    (try
      (with-redefs [artifact/publish-values! (fn [store values publish]
                                               (if (some #(contains? % :dvergr/effect-log) values)
                                                 (throw (ex-info "store unavailable" {}))
                                                 (real store values publish)))]
        (let [r (evaluate-with-an-effect! room)]
          (is (= ::evaluation/certification-failed (:type (ex-data (:error r)))))
          (is (empty? (room-store/-list-attempts (:store room) (room-store/conversation-id room) {})))))
      (finally (d/close-room! room) (dh/release conn) (dh/delete-database cfg)))))

(deftest an-unreadable-log-is-unavailable-not-empty
  (let [attempt {:attempt/receipt {:attempt/metrics {:effects {:count 2 :log (str (random-uuid))}}}}
        room {:store {:artifacts (artifact/memory-store)}}]
    (is (= :unavailable (:status (grounds/attempt-effects room attempt))))
    (is (nil? (:receipts (grounds/attempt-effects room attempt))))
    (is (= {:status :unknown :receipts nil :totals nil}
           (grounds/attempt-effects room {:attempt/receipt {:attempt/metrics {}}})))
    (is (= [] (:receipts (grounds/attempt-effects room {:attempt/receipt
                                                        {:attempt/metrics {:effects {:count 0 :retained 0}}}}))))))

(defn- sci [body]
  {:kind :sci :source (str "(ns example.program)\n" body)
   :entrypoint 'example.program/main :args [] :timeout-ms 4000})

(deftest candidate-program-exception-is-a-verdict
  (doseq [[label body data]
          [["its code throws" "(defn main [task] (throw (ex-info \"bug on hard case\" {:case 7})))" {:case 7}]
           ["it returns a malformed result" "(defn main [task] (atom 1))" nil]]]
    (testing (str "a candidate program whose " label " is scored at reward 0")
      (let [room (test-room "ack-program-failure")
            r (evaluate! room (team (sci body)) (definition :test/program-failure {}) (evaluator (atom 0)) {})
            receipt (get-in r [:value :attempt-receipt])
            failure (get-in receipt [:attempt/metrics :failure])]
        (is (= :failed (:attempt/status receipt)) (some-> (:error r) ex-message))
        (is (= 0.0 (:attempt/reward receipt)))
        (is (= :program (:kind failure)))
        (is (string? (:cause failure)))
        (is (string? (:class failure)))
        (when data (is (= data (:data failure))))
        (is (experiment/verdict? (get-in r [:value :attempt]))))))
  (testing "a host failure while the program runs stays a fault"
    (let [room (test-room "ack-program-host-failure")
          r (with-redefs [sci-program/execute! (fn [& _] (throw (java.io.IOException. "store unavailable")))]
              (evaluate! room (team (sci "(defn main [task] task)")) (definition :test/host-failure {})
                         (evaluator (atom 0)) {}))
          receipt (get-in r [:value :attempt-receipt])]
      (is (nil? (get-in receipt [:attempt/metrics :failure])))
      (is (not (experiment/verdict? (get-in r [:value :attempt])))))))

(deftest silent-participant-failure-is-a-fault-with-its-cause
  (doseq [[label attribute? verdict?] [["a participant's handler failure is a fault" false false]
                                       ["one the protocol attributes to its candidate is a verdict" true true]]]
    (testing label
      (let [room (test-room "ack-handler-failure")
            started (System/nanoTime)
            protocol (evaluation/make-protocol
                      {:id :test/asks-a-failing-handler
                       :run (fn [{work :room}]
                              (let [p (d/join work (d/participant
                                                    {:id :worker
                                                     :on-message (fn [_ _] (spindel/task (throw (ex-info "handler bug" {:step 3}))))}))]
                                (try
                                  (spindel/with-world (:ctx work)
                                    (spindel/value (d/ask work :worker {:content "work"}) 20000 ::no-answer))
                                  (catch Exception e
                                    (throw (if attribute?
                                             (ex-info "The candidate's handler failed"
                                                      {:failure (assoc (d/failure-data :worker {:id (random-uuid)} e) :kind :program)}
                                                      e)
                                             e)))
                                  (finally (d/leave work :worker (:participant/incarnation p))))))})
            env (definition :test/handler-failure
                  {:world {:settlement :discard :protocol (evaluation/protocol-ref protocol)}
                   :limits {:timeout-ms 30000 :cancel-timeout-ms 1000}})
            r (evaluate! room (team {:kind :echo}) env (evaluator (atom 0)) {:protocol protocol})
            receipt (get-in r [:value :attempt-receipt])]
        (is (< (/ (- (System/nanoTime) started) 1e9) 15) "promptly, not at a deadline")
        (is (= :failed (:attempt/status receipt)) (some-> (:error r) ex-message))
        (is (= verdict? (experiment/verdict? (get-in r [:value :attempt]))))
        (if attribute?
          (is (= :program (get-in receipt [:attempt/metrics :failure :kind])))
          (is (re-find #"handler bug" (str (:run/error (run/run room (get-in r [:value :run/id])))))
              "the Run names the handler's failure"))))))
