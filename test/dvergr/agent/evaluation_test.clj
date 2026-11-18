(ns dvergr.agent.evaluation-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.runtime.host :as host]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.room.registry :as registry]
            [dvergr.room.store :as store]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.forks :as forks]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.blocking :as blocking]
            [org.replikativ.spindel.engine.core :as ec]
            [org.replikativ.spindel.engine.protocols :as rtp]
            [org.replikativ.spindel.spin.combinators :as comb]
            [org.replikativ.spindel.spin.core :as spin-core]
            [org.replikativ.spindel.yggdrasil :as ygg]))

(defn- test-room [id]
  (d/make-room {:id id :store (memory/make)}))

(defrecord RejectingAttemptStore [delegate]
  store/PRoomStore
  (-store-room! [_ room-id metadata]
    (store/-store-room! delegate room-id metadata))
  (-load-room [_ id] (store/-load-room delegate id))
  (-delete-room! [_ room-id] (store/-delete-room! delegate room-id))
  (-list-rooms [_] (store/-list-rooms delegate))
  (-store-message! [_ room-id message]
    (store/-store-message! delegate room-id message))
  (-message-thread-root [_ room-id message-id]
    (store/-message-thread-root delegate room-id message-id))
  (-list-messages [_ room-id opts]
    (store/-list-messages delegate room-id opts))
  (-store-run! [_ room-id value]
    (store/-store-run! delegate room-id value))
  (-load-run [_ room-id run-id]
    (store/-load-run delegate room-id run-id))
  (-list-runs [_ room-id opts]
    (store/-list-runs delegate room-id opts))

  store/PAttemptStore
  (-store-attempt! [_ _room-id _value] nil)
  (-load-attempt [_ room-id attempt-id]
    (store/-load-attempt delegate room-id attempt-id))
  (-list-attempts [_ room-id opts]
    (store/-list-attempts delegate room-id opts)))

(defn- wait-until [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (pred) true
        (< (System/currentTimeMillis) deadline)
        (do (Thread/sleep 5) (recur))
        :else false))))

(deftest cleanup-groups-isolate-operation-failures
  (let [room (test-room :cleanup-groups)
        first-group (evaluation/cleanup-group)
        second-group (evaluation/cleanup-group)
        first-error (ex-info "first cleanup" {})
        second-error (ex-info "second cleanup" {})
        room-error (ex-info "room-owned cleanup" {})
        first-task (#'evaluation/start-task!
                    room first-group #(throw first-error))
        second-task (#'evaluation/start-task!
                     room second-group #(throw second-error))
        room-task (#'evaluation/start-task! room nil #(throw room-error))]
    (try
      @(:gate first-task)
      @(:gate second-task)
      @(:gate room-task)
      (let [failure (try
                      (evaluation/await-cleanups-for! room first-group 1000)
                      nil
                      (catch clojure.lang.ExceptionInfo error error))]
        (is (= :dvergr.agent.evaluation/cleanup-incomplete
               (:type (ex-data failure))))
        (is (= [first-error]
               (mapv :error (:failures (ex-data failure))))))
      (is (true? (evaluation/await-cleanups-for! room first-group 1000))
          "the first group was consumed without touching the second")
      (let [failure (try
                      (evaluation/await-cleanups-for! room second-group 1000)
                      nil
                      (catch clojure.lang.ExceptionInfo error error))]
        (is (= [second-error]
               (mapv :error (:failures (ex-data failure))))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (evaluation/await-cleanups-for! room :not-a-uuid 1000)))
      (let [failure (try
                      (evaluation/await-cleanups! room 1000)
                      nil
                      (catch clojure.lang.ExceptionInfo error error))]
        (is (= [room-error]
               (mapv :error (:failures (ex-data failure))))
            "room teardown retains cleanup for operations without a group"))
      (is (true? (evaluation/await-cleanups! room 1000)))
      (finally
        (d/close-room! room)))))

(defn- definition [id opts]
  (environment/make-environment
   (merge {:id id
           :task {:claim 42}
           :verifier {:id :test/exact :version 1 :basis "test:v1"}
           :limits {:timeout-ms 2000 :cancel-timeout-ms 1000}
           :world {:isolation :ctx :settlement :review}}
          opts)))

(def exact-evaluator
  (evaluation/make-evaluator
   {:id :test/exact
    :version 1
    :basis "test:v1"
    :observe (fn [{:keys [default]}] default)
    :verify (fn [environment evidence]
              (let [exact? (= (:environment/task environment)
                              (:result evidence))]
                {:checks {:exact? exact?}
                 :reward (if exact? 1.0 0.0)}))}))

(defn- discard-retained! [result]
  (when-let [fork (some-> result :run/result :run/world registry/lookup)]
    (d/discard fork)))

(deftest evaluation-is-a-lazy-composable-spin-over-ordinary-run-worlds
  (let [room (test-room :evaluation-parallel)
        team (roster/make-agent
              (roster/make-roster)
              {:id :candidate
               :program {:kind :echo}})
        env (definition :test/parallel {})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [a (evaluation/evaluate room team :candidate env exact-evaluator)
              b (evaluation/evaluate room team :candidate env exact-evaluator)]
          (is (empty? (run/active-runs (:id room)))
              "constructing evaluation Spins has no execution effect")
          (let [results @(apply comb/parallel [a b])]
            (try
              (is (= 2 (count results)))
              (is (= 2 (count (set (map :run/id results)))))
              (is (every? #(= 1.0 (get-in % [:attempt-receipt :attempt/reward]))
                          results))
              (is (every? #(= {:exact? true}
                              (get-in % [:attempt-receipt :attempt/checks]))
                          results))
              (is (every? #(= :review
                              (get-in % [:run/result :run/settlement-status]))
                          results))
              (is (every? #(= [:dvergr "echo" :echo false]
                              [(get-in % [:attempt-receipt :attempt/provider])
                               (get-in % [:attempt-receipt :attempt/model])
                               (get-in % [:attempt-receipt :attempt/metrics
                                          :program-kind])
                               (get-in % [:attempt-receipt :attempt/metrics
                                          :timed-out?])])
                          results))
              (is (every? #(= [:not-applicable 1 program/interpreter-version]
                              [(get-in % [:attempt-receipt :attempt/metrics
                                          :model-resolution])
                               (get-in % [:attempt-receipt :attempt/metrics
                                          :agent-version])
                               (get-in % [:attempt-receipt :attempt/metrics
                                          :interpreter-version])])
                          results))
              (is (every? uuid?
                          (map #(get-in % [:attempt-receipt :attempt/metrics
                                           :agent-def-hash])
                               results)))
              (is (every? #(= (:attempt %)
                              (store/-load-attempt (:store room) (:id room)
                                                   (:run/id %)))
                          results)
                  "certification is durable before a retained world is exposed")
              (is (every? #(= (:attempt %)
                              (:episode/attempt
                               (episode/export room (:run/id %))))
                          results))
              (finally
                (doseq [result results] (discard-retained! result)))))))
      (finally
        (d/close-room! room)))))

(deftest host-evaluator-workers-can-compose-and-deref-spins
  (let [room (test-room :evaluation-worker-spin)
        team (roster/make-agent
              (roster/make-roster)
              {:id :candidate
               :program {:kind :echo}})
        env (definition :test/worker-spin {})
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact
          :version 1
          :basis "test:v1"
          :observe (fn [{:keys [default]}]
                     @(sp/spin default))
          :verify (fn [environment evidence]
                    @(sp/spin
                      (let [exact? (= (:environment/task environment)
                                      (:result evidence))]
                        {:checks {:exact? exact?}
                         :reward (if exact? 1.0 0.0)})))})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [result @(evaluation/evaluate room team :candidate env evaluator)]
          (try
            (is (= {:exact? true}
                   (get-in result [:attempt-receipt :attempt/checks])))
            (is (= 1.0 (get-in result [:attempt-receipt :attempt/reward])))
            (finally
              (discard-retained! result)))))
      (finally
        (evaluation/await-cleanups! room 5000)
        (d/close-room! room)))))

(deftest evaluation-fails-closed-when-attempt-certification-is-not-durable
  (let [delegate (memory/make)
        room (d/make-room {:id :evaluation-attempt-durability
                           :store (->RejectingAttemptStore delegate)})
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/attempt-durability {})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [error (try
                      @(evaluation/evaluate room team :candidate env
                                            exact-evaluator)
                      nil
                      (catch Throwable error error))
              run-id (:run/id (ex-data error))]
          (is error)
          (is (= ::evaluation/certification-failed
                 (:type (ex-data error))))
          (is (uuid? run-id))
          (is (nil? (store/-load-attempt delegate (:id room) run-id)))
          (is (= :discarded
                 (:run/settlement-status
                  (store/-load-run delegate (:id room) run-id))))
          (is (nil? (registry/lookup
                     (:run/world (store/-load-run delegate (:id room) run-id)))))))
      (finally
        (d/close-room! room)))))

(deftest evaluation-rejects-a-mismatched-host-capability-before-admission
  (let [room (test-room :evaluation-mismatch)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/mismatch {})
        wrong (evaluation/make-evaluator
               {:id :test/other :observe (constantly {})
                :verify (fn [_ _] {:checks {} :reward 0.0})})]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not match"
                            (evaluation/evaluate room team :candidate env wrong)))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (d/close-room! room)))))

(deftest evaluation-refuses-to-merge-before-trusted-scoring
  (let [room (test-room :evaluation-unsafe-settlement)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/unsafe
              {:world {:isolation :ctx :settlement :automatic}})]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"retain successful worlds"
                            (evaluation/evaluate
                             room team :candidate env exact-evaluator)))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (d/close-room! room)))))

(deftest evaluation-requires-portable-evidence
  (let [room (test-room :evaluation-evidence)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/evidence {:world {:settlement :discard}})
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe (fn [_] {:live (atom 1)})
          :verify (fn [_ _] {:checks {} :reward 0.0})})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [error (try
                      @(evaluation/evaluate room team :candidate env evaluator)
                      nil
                      (catch clojure.lang.ExceptionInfo error error))]
          (is (= :dvergr.agent.evaluation/certification-failed
                 (:type (ex-data error))))
          (is (re-find #"portable map" (ex-message (ex-cause error))))
          (is (nil? (registry/lookup (:run/world (ex-data error)))))))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (d/close-room! room)))))

(deftest deferred-world-cannot-settle-before-scoring
  (let [room (test-room :evaluation-deferred-gate)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/deferred {})
        premature (atom nil)
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe (fn [{:keys [result default]}]
                     (let [fork (registry/lookup (:run/world result))]
                       (reset! premature {:merge (forks/merge! fork)
                                          :discard (forks/discard! fork)
                                          :direct-merge-blocked?
                                          (try
                                            (d/merge-room room fork)
                                            false
                                            (catch clojure.lang.ExceptionInfo _
                                              true))
                                          :direct-discard-blocked?
                                          (try
                                            (d/discard fork)
                                            false
                                            (catch clojure.lang.ExceptionInfo _
                                              true))
                                          :deferred? (forks/deferred? fork)}))
                     default)
          :verify (fn [_ _] {:checks {:verified? true} :reward 1.0})})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [result @(evaluation/evaluate room team :candidate env evaluator)
              fork (registry/lookup (get-in result [:run/result :run/world]))]
          (is (false? (get-in @premature [:merge :ok?])))
          (is (false? (get-in @premature [:discard :ok?])))
          (is (true? (:direct-merge-blocked? @premature)))
          (is (true? (:direct-discard-blocked? @premature)))
          (is (true? (:deferred? @premature)))
          (is (= :review (get-in result [:run/result :run/settlement-status])))
          (is (false? (forks/deferred? fork)))
          (is (= :review (:run/settlement-status
                          (program/observe room (:run/handle result)))))
          (d/discard fork)))
      (finally
        (d/close-room! room)))))

(defn- cancel-in-settlement-handoff
  ([stage] (cancel-in-settlement-handoff stage nil))
  ([stage failed-discard]
   (let [room (test-room (keyword (str "evaluation-handoff-" (name stage))))
         team (roster/make-agent (roster/make-roster)
                                 {:id :candidate :program {:kind :echo}})
         env (definition :test/handoff {})
         group (evaluation/cleanup-group)
         entered (promise) release (promise)
         hire program/hire-prepared-in! observe program/observe
         discard forks/discard-deferred!
         verified (atom 0)
         evaluator (assoc exact-evaluator :verify
                          (fn [& args]
                            (swap! verified inc)
                            (apply (:verify exact-evaluator) args)))
         pause! (fn [handle]
                  (deliver entered handle)
                  @release
                  handle)]
     (try
       (with-redefs [program/hire-prepared-in!
                     (fn [& args]
                       (let [handle (apply hire args)]
                         (when (= stage :admission)
                          ;; Native work has returned, but the evaluation has
                          ;; not received its handle. No timing assumption.
                           @(program/result-spin handle)
                           (pause! handle))
                         handle))
                     program/observe
                     (fn [parent handle]
                       (let [durable (observe parent handle)]
                         (when (= stage :observation) (pause! handle))
                         durable))
                     forks/discard-deferred!
                     (fn [& args]
                       (if (and failed-discard (= :evaluation-cancelled (second args)))
                         failed-discard
                         (apply discard args)))]
         (binding [ec/*execution-context* (:ctx room)]
           (let [evaluation (evaluation/evaluate room team :candidate env evaluator {:cleanup-group group})]
             (sp/spawn! evaluation)
             (let [handle (deref entered 30000 ::timeout)]
               (is (not= ::timeout handle) "The exact native handoff seam was reached")
               (when-not (= ::timeout handle)
                 (let [before (observe room handle)]
                   (is (= :completed (:run/status before)))
                   (is (= :deferred (:run/settlement-status before)))
                   (spin-core/cancel-spin! evaluation)
                   (deliver release true)
                   (is (not= ::timeout
                             (try (deref evaluation 5000 ::timeout)
                                  (catch Throwable _ ::cancelled))))
                   (if failed-discard
                     (is (thrown? clojure.lang.ExceptionInfo
                                  (evaluation/await-cleanups-for! room group 5000)))
                     (is (true? (evaluation/await-cleanups-for! room group 5000))))
                   (let [after (observe room handle)]
                     (is (= (if failed-discard :deferred :discarded)
                            (:run/settlement-status after)))
                     (is (= (boolean failed-discard)
                            (some? (registry/lookup (:run/world after)))))
                     (is (zero? @verified))
                     (is (empty? (store/-list-attempts (:store room) (:id room) {})))
                     (is (empty? (run/active-runs (:id room)))))))))))
       (finally
         (deliver release true)
        ;; The regression must leave even the OLD implementation's failed
        ;; fixture recoverable; only these exact locally owned worlds qualify.
         (binding [ec/*execution-context* (:ctx room)]
           (evaluation/await-cleanups-for! room group 5000)
           (doseq [row (run/runs room {:limit 10})
                   :let [fork (registry/lookup (:run/world row))]
                   :when (and fork (forks/deferred? fork))]
             (forks/discard-deferred! fork :test-handoff-recovery)))
         (d/close-room! room))))))

(deftest cancellation-after-run-completion-before-scoring-retains-no-world
  (cancel-in-settlement-handoff :observation))

(deftest cancellation-before-a-completed-admission-handoff-retains-no-world
  (cancel-in-settlement-handoff :admission))

(deftest cancelled-admission-reports-failed-discard-with-world-still-recoverable
  (cancel-in-settlement-handoff :admission {:ok? false :error "test discard failure"}))

(deftest cancellation-during-host-scoring-cannot-certify-or-release
  (let [room (test-room :evaluation-cancel-scoring)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/cancel-scoring {})
        entered (promise)
        release (promise)
        observed (atom nil)
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe (fn [{:keys [default run-id result]}]
                     (reset! observed {:run/id run-id
                                       :run/world (:run/world result)})
                     (deliver entered true)
                     @release
                     default)
          :verify (fn [_ _] {:checks {:verified? true} :reward 1.0})})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [attempt (evaluation/evaluate room team :candidate env evaluator)]
          (sp/spawn! attempt)
          (is (= true (deref entered 5000 ::timeout)))
          (spin-core/cancel-spin! attempt)
          (deliver release true)
          (is (wait-until
               #(let [{:run/keys [id world]} @observed
                      durable (when id (run/run room id))]
                  (and (= :discarded (:run/settlement-status durable))
                       (= :evaluation-cancelled
                          (:run/settlement-reason durable))
                       (nil? (registry/lookup world))))
               5000))
          (is (not= :review
                    (:run/settlement-status
                     (run/run room (:run/id @observed)))))
          (is (nil? (store/-load-attempt (:store room) (:id room)
                                         (:run/id @observed)))
              "cancellation before certification leaves no durable Attempt")))
      (finally
        (d/close-room! room)))))

(deftest cancellation-at-the-settlement-gate-wins-before-release
  (let [room (test-room :evaluation-cancel-release)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/cancel-release {})
        entered (promise)
        release (promise)
        observed (atom nil)
        original-release forks/release-deferred!
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe (fn [{:keys [default run-id result]}]
                     (reset! observed {:run/id run-id
                                       :run/world (:run/world result)})
                     default)
          :verify (fn [_ _] {:checks {:verified? true} :reward 1.0})})]
    (try
      (with-redefs [forks/release-deferred!
                    (fn [fork reason claim!]
                      (deliver entered true)
                      @release
                      (original-release fork reason claim!))]
        (binding [ec/*execution-context* (:ctx room)]
          (let [attempt (evaluation/evaluate room team :candidate env evaluator)]
            (sp/spawn! attempt)
            (is (= true (deref entered 5000 ::timeout)))
            (spin-core/cancel-spin! attempt)
            (deliver release true)
            (is (wait-until
                 #(let [{:run/keys [id world]} @observed
                        durable (when id (run/run room id))]
                    (and (= :discarded (:run/settlement-status durable))
                         (= :evaluation-cancelled
                            (:run/settlement-reason durable))
                         (nil? (registry/lookup world))))
                 5000))
            (is (nil? (store/-load-attempt (:store room) (:id room)
                                           (:run/id @observed)))
                "cancellation at the affine claim gate wins before persistence"))))
      (finally
        (d/close-room! room)))))

(deftest exact-world-setup-prepares-only-the-candidate-fork
  (let [room (test-room :evaluation-world-setup)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        setup-ref {:setup/id :test/fixture :setup/version 1
                   :setup/basis "fixture:v1"}
        env (definition :test/setup
              {:world {:isolation :ctx :settlement :discard
                       :setup setup-ref}})
        setup
        (evaluation/make-world-setup
         {:id :test/fixture :version 1 :basis "fixture:v1"
          :prepare
          (fn [{work-room :room run-id :run/id}]
            ;; Exercise the ordinary ambient Spindel state API, not only an
            ;; explicit Room operation. This state must land in the candidate
            ;; fork and disappear with its discard, never touch the parent.
            (ec/swap-state! [:test :world-setup] (constantly run-id))
            (d/post! work-room
                     (d/message :fixture :_fixture {:run/id run-id}))
            {:fixture/run-id run-id
             :ambient-is-work-context?
             (identical? (ec/current-execution-context) (:ctx work-room))
             :ambient-spin-detached? (nil? ec/*spin-id*)
             :work-state (ec/get-state [:test :world-setup])
             :parent-state (rtp/get-state (:ctx room)
                                          [:test :world-setup])})})
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe
          (fn [{control-room :room work-room :world/room
                setup-evidence :setup/evidence default :default}]
            (let [fixture? #(= :fixture (:from %))]
              (assoc default
                     :setup-evidence setup-evidence
                     :work-fixtures (count (filter fixture?
                                                   (d/messages work-room)))
                     :control-fixtures (count (filter fixture?
                                                      (d/messages control-room))))))
          :verify
          (fn [_ evidence]
            (let [exact? (= {:claim 42} (:result evidence))
                  isolated? (= [1 0] [(:work-fixtures evidence)
                                      (:control-fixtures evidence)])
                  same-run? (= (get-in evidence [:trace :runs 0 :run/id])
                               (get-in evidence [:setup-evidence
                                                 :fixture/run-id]))
                  ambient-isolated?
                  (let [{:keys [fixture/run-id ambient-is-work-context?
                                ambient-spin-detached? work-state parent-state]}
                        (:setup-evidence evidence)]
                    (and ambient-is-work-context?
                         ambient-spin-detached?
                         (= run-id work-state)
                         (nil? parent-state)))]
              {:checks {:exact? exact? :isolated? isolated?
                        :same-run? same-run?
                        :ambient-isolated? ambient-isolated?}
               :reward (if (and exact? isolated? same-run? ambient-isolated?)
                         1.0
                         0.0)}))})]
    (try
      (is (= setup-ref (evaluation/world-setup-ref setup)))
      (binding [ec/*execution-context* (:ctx room)]
        (let [result @(evaluation/evaluate room team :candidate env evaluator
                                           {:world-setup setup})]
          (is (= {:exact? true :isolated? true :same-run? true
                  :ambient-isolated? true}
                 (get-in result [:attempt-receipt :attempt/checks])))
          (is (= :discarded
                 (get-in result [:run/result :run/settlement-status])))
          (is (nil? (registry/lookup
                     (get-in result [:run/result :run/world]))))))
      (is (empty? (filter #(= :fixture (:from %)) (d/messages room))))
      (is (nil? (rtp/get-state (:ctx room) [:test :world-setup])))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (d/close-room! room)))))

(deftest world-setup-mismatch-and-failure-are-closed-before-candidate-work
  (let [room (test-room :evaluation-world-setup-failure)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        setup-ref {:setup/id :test/fixture :setup/version 1}
        env (definition :test/setup-failure
              {:world {:isolation :ctx :settlement :discard
                       :setup setup-ref}})
        wrong (evaluation/make-world-setup
               {:id :test/wrong :prepare (constantly nil)})
        failing (evaluation/make-world-setup
                 {:id :test/fixture
                  :prepare
                  (fn [{work-room :room}]
                    (d/post! work-room (d/message :fixture :_fixture :partial))
                    (throw (ex-info "deliberate setup failure" {})))})]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires an exact"
                            (evaluation/evaluate room team :candidate env
                                                 exact-evaluator)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not match"
                            (evaluation/evaluate room team :candidate env
                                                 exact-evaluator
                                                 {:world-setup wrong})))
      (is (empty? (run/runs room)))
      (binding [ec/*execution-context* (:ctx room)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"deliberate setup failure"
                              @(evaluation/evaluate room team :candidate env
                                                    exact-evaluator
                                                    {:world-setup failing}))))
      (let [[failed] (run/runs room)]
        (is (= :failed (:run/status failed)))
        (is (= :world-setup-failed (:run/reason failed)))
        (is (= :discarded (:run/settlement-status failed)))
        (is (some #(= (:run/trigger failed) (:id %)) (d/messages room))
            "the failed Run retains a real causal trigger")
        (binding [ec/*execution-context* (:ctx room)]
          (is (nil? (registry/lookup (:run/world failed))))))
      (is (empty? (filter #(= :fixture (:from %)) (d/messages room))))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (d/close-room! room)))))

(deftest world-setup-timeout-is-supervised-and-never-scored
  (let [room (test-room :evaluation-world-setup-timeout)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/setup-timeout
              {:limits {:timeout-ms 60000 :cancel-timeout-ms 2000}
               :world {:isolation :ctx :settlement :discard
                       :setup {:setup/id :test/slow :setup/version 1}}})
        group (evaluation/cleanup-group)
        entered (promise)
        interrupted (promise)
        expired-at (promise)
        deadlines (atom [])
        hold (java.util.concurrent.CountDownLatch. 1)
        hire program/hire-prepared-in!
        setup (evaluation/make-world-setup
               {:id :test/slow
                :prepare
                (fn [_]
                  (deliver entered true)
                  (try
                    (.await hold)
                    (catch InterruptedException error
                      (deliver interrupted true)
                      (throw error))))})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (with-redefs-fn
          {#'evaluation/remaining-ms
           (fn [deadline]
             (swap! deadlines conj deadline)
             (if (realized? entered)
               (do (deliver expired-at (System/nanoTime)) 0)
               60000))
           #'program/hire-prepared-in!
           (fn [& args]
             (let [handle (apply hire args)]
               ;; Expire this SAME execution deadline only once setup has
               ;; actually entered. Cold admission is not the latency under
               ;; test. The wait is on the native admission worker.
               (when-not (true? (deref entered 30000 ::timeout))
                 (throw (ex-info "World setup did not enter" {})))
               handle))}
          (fn []
            (let [error (try
                          @(evaluation/evaluate room team :candidate env
                                                exact-evaluator
                                                {:world-setup setup :cleanup-group group})
                          nil
                          (catch clojure.lang.ExceptionInfo error error))]
              (is (= true (deref entered 1000 ::timeout)))
              (is (= true (deref interrupted 1000 ::timeout)))
              (is (= ::evaluation/world-setup-failed
                     (:type (ex-data error))))
              (is (realized? expired-at))
              (when (realized? expired-at)
                (is (< (- (System/nanoTime) @expired-at) 5000000000)))
              (is (<= 2 (count @deadlines)))
              (is (apply = @deadlines) "setup expiry does not reset the admission deadline")
              (is (true? (evaluation/await-cleanups-for! room group 5000)))))))
      (let [[cancelled] (run/runs room)]
        (is (= :cancelled (:run/status cancelled)))
        (is (= :world-setup-cancelled (:run/reason cancelled)))
        (is (= :discarded (:run/settlement-status cancelled)))
        (is (some #(= (:run/trigger cancelled) (:id %)) (d/messages room))))
      (is (empty? (filter #(= :candidate (:from %)) (d/messages room))))
      (is (empty? (episode/attempts room)))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (.countDown hold)
        (evaluation/await-cleanups-for! room group 5000)
        (d/close-room! room)))))

(deftest world-setup-failure-retains-recovery-when-discard-fails
  (let [room (test-room :evaluation-world-setup-discard-failure)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/setup-discard-failure
              {:world {:isolation :ctx :settlement :discard
                       :setup {:setup/id :test/failing :setup/version 1}}})
        setup (evaluation/make-world-setup
               {:id :test/failing
                :prepare #(throw (ex-info "broken fixture" %))})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (with-redefs [d/discard-deferred
                      (fn [& _] (throw (ex-info "discard unavailable" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"broken fixture"
                                @(evaluation/evaluate room team :candidate env
                                                      exact-evaluator
                                                      {:world-setup setup})))))
      (let [[failed] (run/runs room)
            retained (binding [ec/*execution-context* (:ctx room)]
                       (registry/lookup (:run/world failed)))]
        (is (= :failed (:run/status failed)))
        (is (= :world-setup-failed (:run/reason failed)))
        (is (= :review (:run/settlement-status failed)))
        (is (= :settlement-failed (:run/settlement-reason failed)))
        (is (some? retained) "the failed world remains available for recovery")
        (is (empty? (episode/attempts room)))
        (is (empty? (run/active-runs (:id room))))
        (when retained
          (binding [ec/*execution-context* (:ctx room)]
            (d/discard-deferred retained))))
      (finally
        (d/close-room! room)))))

(deftest malformed-verifier-result-discards-uncertified-world
  (let [room (test-room :evaluation-malformed-score)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/malformed-score {})
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe (fn [{:keys [default]}] default)
          :verify (fn [_ _] {:checks {:not :boolean} :reward ##NaN})})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [error (try
                      @(evaluation/evaluate room team :candidate env evaluator)
                      nil
                      (catch clojure.lang.ExceptionInfo error error))]
          (is (= :dvergr.agent.evaluation/certification-failed
                 (:type (ex-data error))))
          (is (uuid? (:run/id (ex-data error))))
          (is (nil? (registry/lookup (:run/world (ex-data error)))))
          (is (= :evaluation-certification-failed
                 (:run/settlement-reason
                  (run/run room (:run/id (ex-data error))))))
          (is (nil? (store/-load-attempt (:store room) (:id room)
                                         (:run/id (ex-data error)))))))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (d/close-room! room)))))

(deftest discard-projection-failure-preserves-the-deferred-world
  (let [room (test-room :evaluation-discard-durability)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/discard-durability
              {:world {:isolation :ctx :settlement :discard}})
        world-id (atom nil)]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [error
              (with-redefs [run/update-durable-settlement!
                            (fn [& _]
                              (throw (ex-info "store unavailable"
                                              {:type ::store-unavailable})))]
                (try
                  @(evaluation/evaluate room team :candidate env exact-evaluator)
                  nil
                  (catch clojure.lang.ExceptionInfo error
                    (reset! world-id (:run/world (ex-data error)))
                    error)))
              durable (run/run room (:run/id (ex-data error)))
              fork (registry/lookup @world-id)]
          (is (= :dvergr.agent.evaluation/settlement-recovery-required
                 (:type (ex-data error))))
          (is (= :deferred (:run/settlement-status durable)))
          (is (some? fork))
          (is (forks/deferred? fork))
          (is (some? (store/-load-attempt (:store room) (:id room)
                                          (:run/id (ex-data error))))
              "certification remains truthful if later settlement projection fails")
          ;; Restore the real durability boundary before consuming the world.
          (is (:ok? (forks/discard-deferred!
                     fork :test-cleanup
                     (constantly true))))))
      (finally
        (d/close-room! room)))))

(deftest review-projection-failure-retains-certified-world-for-recovery
  (let [room (test-room :evaluation-review-durability)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/review-durability {})
        original-update run/update-durable-settlement!
        original-observe program/observe
        calls (atom [])
        observations (atom 0)
        world-id (atom nil)]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [error
              (with-redefs [run/update-durable-settlement!
                            (fn [parent id status & [reason]]
                              (swap! calls conj status)
                              (if (= :review status)
                                (throw (ex-info "store unavailable"
                                                {:type ::store-unavailable}))
                                (original-update parent id status reason)))
                            program/observe
                            (fn [parent handle]
                              (if (= 1 (swap! observations inc))
                                (original-observe parent handle)
                                (throw (ex-info "store remains unavailable"
                                                {:type ::store-unavailable}))))]
                (try
                  @(evaluation/evaluate room team :candidate env exact-evaluator)
                  nil
                  (catch clojure.lang.ExceptionInfo error
                    (reset! world-id (:run/world (ex-data error)))
                    error)))
              run-id (:run/id (ex-data error))
              durable (run/run room run-id)
              fork (registry/lookup @world-id)]
          (is (= :dvergr.agent.evaluation/settlement-recovery-required
                 (:type (ex-data error))))
          (is (= [:review] @calls)
              "failed settlement is not followed by destructive cleanup")
          (is (= 1 @observations)
              "recovery delivery does not depend on another store read")
          (is (= :deferred (:run/settlement-status durable)))
          (is (some? fork))
          (is (forks/deferred? fork))
          (is (some? (store/-load-attempt (:store room) (:id room) run-id)))
          ;; Restore the real durability boundary before consuming the world.
          (is (:ok? (forks/discard-deferred!
                     fork :test-cleanup
                     (constantly true))))))
      (finally
        (d/close-room! room)))))

(deftest physical-discard-failure-compensates-or-retains-a-recovery-claim
  (let [room (test-room :evaluation-discard-abort)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        original-update run/update-durable-settlement!]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [handle (program/hire! room team :candidate
                                    {:task :work :settlement :deferred})
              result @handle
              run-id (program/run-id handle)
              fork (registry/lookup (:run/world result))]
          (with-redefs [ygg/discard-fork!
                        (fn [& _] (throw (ex-info "substrate failed" {})))]
            (is (false? (:ok? (forks/discard-deferred!
                               fork :test-discard))))
            (is (= [:deferred :discard-failed true]
                   ((juxt :run/settlement-status :run/settlement-reason
                          (constantly (forks/deferred? fork)))
                    (run/run room run-id)))))
          (with-redefs [ygg/discard-fork!
                        (fn [& _] (throw (ex-info "substrate failed" {})))
                        run/update-durable-settlement!
                        (fn [parent id status & [reason]]
                          (if (= :deferred status)
                            (throw (ex-info "abort store unavailable" {}))
                            (original-update parent id status reason)))]
            (is (false? (:ok? (forks/discard-deferred!
                               fork :test-discard))))
            (is (= :discarded
                   (:run/settlement-status (run/run room run-id))))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"not awaiting deferred settlement"
                                  (forks/release-deferred!
                                   fork :must-remain-fenced))))
          (is (:ok? (forks/retry-deferred-discard-abort! fork)))
          (is (= :deferred
                 (:run/settlement-status (run/run room run-id))))
          (is (:ok? (forks/discard-deferred! fork :test-cleanup)))))
      (finally
        (d/close-room! room)))))

(deftest evaluation-timeout-cancels-and-quiesces-before-certification
  (let [room (test-room :evaluation-timeout)
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 10000 :reply :late}})
        env (definition :test/timeout
              {:task :late
               :limits {:timeout-ms 1000 :cancel-timeout-ms 2000}})
        timeout-evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe (fn [{:keys [default durable timed-out?]}]
                     (assoc default :durable-status (:run/status durable) :timed-out? timed-out?))
          :verify (fn [_ evidence]
                    (let [cancelled? (= :cancelled (:durable-status evidence))]
                      {:checks {:cancelled? cancelled? :observed-timeout? (true? (:timed-out? evidence))}
                       :reward (if cancelled? 1.0 0.0)}))})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [result @(evaluation/evaluate room team :slow env timeout-evaluator)
              receipt (:attempt-receipt result)]
          (is (= :cancelled (:attempt/status receipt)))
          (is (true? (get-in receipt [:attempt/metrics :timed-out?])))
          (is (= {:cancelled? true :observed-timeout? true} (:attempt/checks receipt))
              "the observer is told the Run timed out")
          (is (= :discarded (get-in result [:run/result :run/settlement-status])))
          (is (empty? (run/active-runs (:id room))))))
      (finally
        (d/close-room! room)))))

(deftest a-run-cancelled-before-its-deadline-is-not-timed-out
  ;; Cancelled by someone else before the deadline, with cleanup (capture)
  ;; running past it: an ordinary cancellation, not a timeout verdict.
  (let [room (test-room :external-cancel)
        team (roster/make-agent
              (roster/make-roster)
              {:id :slow
               :program {:kind :scripted :delay-ms 10000 :reply :late}})
        env (definition :test/external-cancel
              {:task :late
               :limits {:timeout-ms 8000 :cancel-timeout-ms 15000 :on-timeout :verdict}})
        observed (atom ::unobserved)
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :capture (fn [_] (Thread/sleep 9000) {})
          :observe (fn [{:keys [default timed-out?]}]
                     (reset! observed timed-out?)
                     default)
          :verify (fn [_ _] {:checks {:ok? true} :reward 1.0})})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [spin (evaluation/evaluate room team :slow env evaluator)
              ;; awaited at the host boundary, on its own thread
              pending (future (try @spin (catch clojure.lang.ExceptionInfo e e)))
              _ (wait-until #(seq (run/runs room)) 5000)
              ;; past world setup: the candidate itself is running
              _ (Thread/sleep 1000)
              {:keys [run/id]} (first (run/runs room))
              _ (is (some? id) "the Run started")
              _ (run/cancel-run! id)
              result (deref pending 40000 ::hung)
              receipt (when (map? result) (:attempt-receipt result))]
          (is (false? @observed) (str "the observer is not told it timed out: "
                                      (if (instance? Throwable result)
                                        (str (ex-message result) " " (pr-str (ex-data result)))
                                        (pr-str (some-> result :attempt-receipt :attempt/status)))))
          (is (some? receipt) "the cancelled Run is certified")
          (is (false? (get-in receipt [:attempt/metrics :timed-out?])))
          (is (nil? (get-in receipt [:attempt/metrics :failure]))
              "not a model-timeout verdict")))
      (finally
        (d/close-room! room)))))

(deftest a-failed-admission-leaves-no-cancellation-watch
  (let [room (test-room :admission-registration)
        team (roster/make-agent (roster/make-roster) {:id :candidate :program {:kind :echo}})
        env (definition :test/admission-registration {:limits {:timeout-ms 5000 :cancel-timeout-ms 2000}})
        evaluator (evaluation/make-evaluator
                   {:id :test/exact :version 1 :basis "test:v1"
                    :observe (fn [_] {}) :verify (fn [_ _] {:checks {:ok? true} :reward 1.0})})
        watched #(set (keys @@#'run/watched-cancel-times))
        before (watched)]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (with-redefs-fn {#'evaluation/tracked-admission
                         (fn [& _] (throw (ex-info "executor rejected" {:type ::rejected})))}
          #(is (thrown? Exception @(evaluation/evaluate room team :candidate env evaluator))))
        (is (= before (watched)) "the watch is taken when admission cannot be registered"))
      (finally
        (d/close-room! room)))))

(deftest overdue-completion-is-a-host-fault-and-discards-its-world
  (doseq [policy [:fault :verdict] mode [:timer-wins :observer-delayed]]
    (let [room (test-room (keyword (str "overdue-" (name policy) "-" (name mode))))
          team (roster/make-agent (roster/make-roster) {:id :candidate :program {:kind :echo}})
          env (definition :test/overdue
                {:limits {:timeout-ms 1000 :cancel-timeout-ms 2000 :on-timeout policy}})
          calls (atom 0) timeout-calls (atom 0) timeout comb/timeout
          evaluator (evaluation/make-evaluator
                     {:id :test/exact :version 1 :basis "test:v1"
                      :observe (fn [_] (swap! calls inc) {})
                      :verify (fn [_ _] (swap! calls inc) {:checks {:ok? true} :reward 1.0})})]
      (try
        (binding [ec/*execution-context* (:ctx room)]
          ;; The second timeout is the owned-result observer, after admission.
          ;; Force both legal races without changing the candidate's outcome.
          (with-redefs [comb/timeout
                        (fn [source ms fallback]
                          (if (= 2 (swap! timeout-calls inc))
                            (sp/spin
                             (let [result (sp/await source)]
                               (if (= :timer-wins mode)
                                 fallback
                                 (do (sp/await (blocking/blocking #(Thread/sleep 1100))) result))))
                            (timeout source ms fallback)))]
            (let [error (try @(evaluation/evaluate room team :candidate env evaluator)
                             nil (catch clojure.lang.ExceptionInfo e e))
                  [durable] (run/runs room)]
              (is (= ::evaluation/certification-failed (:type (ex-data error))))
              (is (= ::evaluation/overdue-completion (:type (ex-data (ex-cause error)))))
              (is (zero? @calls) "late observation is not evidence for an authored quality verifier")
              (is (empty? (episode/attempts room)))
              (is (= :completed (:run/status durable)) "do not rewrite the completed durable Run")
              (is (nil? (registry/lookup (:run/world durable))))
              (is (true? (evaluation/await-cleanups! room 2000)))
              (is (empty? (run/active-runs (:id room)))))))
        (finally (d/close-room! room))))))

(defrecord BlockingStartStore [delegate entered release]
  store/PRoomStore
  (-store-room! [_ room-id metadata] (store/-store-room! delegate room-id metadata))
  (-load-room [_ id] (store/-load-room delegate id))
  (-delete-room! [_ room-id] (store/-delete-room! delegate room-id))
  (-list-rooms [_] (store/-list-rooms delegate))
  (-store-message! [_ room-id message] (store/-store-message! delegate room-id message))
  (-message-thread-root [_ room-id message-id] (store/-message-thread-root delegate room-id message-id))
  (-list-messages [_ room-id opts] (store/-list-messages delegate room-id opts))
  (-store-run! [_ room-id value]
    ;; the Run's durable start waits until the test has cancelled the cell
    (when (and (= :running (:run/status value)) (not (realized? release)))
      (deliver entered (:run/id value))
      @release)
    (store/-store-run! delegate room-id value))
  (-load-run [_ room-id run-id] (store/-load-run delegate room-id run-id))
  (-list-runs [_ room-id opts] (store/-list-runs delegate room-id opts))
  store/PAttemptStore
  (-store-attempt! [_ room-id value] (store/-store-attempt! delegate room-id value))
  (-load-attempt [_ room-id attempt-id] (store/-load-attempt delegate room-id attempt-id))
  (-list-attempts [_ room-id opts] (store/-list-attempts delegate room-id opts)))

(deftest deadline-covers-blocked-admission-and-keeps-late-run-owned
  (let [entered (promise) release (promise)
        group (evaluation/cleanup-group)
        room (d/make-room {:id :evaluation-admission-deadline
                           :store (->BlockingStartStore (memory/make) entered release)})
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/admission-deadline
              {:limits {:timeout-ms 250 :cancel-timeout-ms 2000}})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [attempt (evaluation/evaluate room team :candidate env exact-evaluator
                                           {:cleanup-group group})
              result (future (try @attempt (catch Throwable t t)))
              id (deref entered 2000 ::timeout)
              error (deref result 3000 ::timeout)]
          (is (uuid? id))
          (is (= ::evaluation/admission-timeout (:type (ex-data error))))
          (is (= :admission (:phase (ex-data error))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (evaluation/await-cleanups-for! room group 1))
              "timing out the observer does not release blocked admission")
          (deliver release true)
          (is (true? (evaluation/await-cleanups-for! room group 5000)))
          (is (not= :running (:run/status (run/run room id))))
          (is (empty? (run/active-runs (:id room))))
          (is (empty? (episode/attempts room)))
          (is (empty? (filter #(= :candidate (:from %)) (d/messages room)))
              "a late admitted Run never performs candidate work")))
      (finally
        (deliver release true)
        (d/close-room! room)))))

(deftest admission-and-execution-share-one-budget
  (let [entered (promise) release (promise)
        executing (promise)
        hire program/hire-prepared-in!
        execute @#'program/execute-deterministic-program
        deadlines (atom [])
        room (d/make-room {:id :evaluation-shared-deadline
                           :store (->BlockingStartStore (memory/make) entered release)})
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :scripted :delay-ms 60000 :reply "late"}})
        env (definition :test/shared-deadline
              {:limits {:timeout-ms 60000 :cancel-timeout-ms 5000}})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (with-redefs-fn
          {#'evaluation/remaining-ms
           (fn [deadline]
             ;; Admission has time; once it completes the same deadline is
             ;; exhausted. No race between wall-clock sleep and CI scheduling.
             (if (= 1 (count (swap! deadlines conj deadline))) 60000 0))
           #'program/execute-deterministic-program
           (fn [& args]
             (let [execution (apply execute args)]
               (sp/spin
                (deliver executing true)
                (sp/await execution))))
           #'program/hire-prepared-in!
           (fn [& args]
             (let [handle (apply hire args)]
               ;; This test exercises expiry DURING execution, not the
               ;; separately tested world-setup cancellation path. Admission
               ;; is native work: wait here, never on the engine drain.
               (when-not (true? (deref executing 10000 ::timeout))
                 (throw (ex-info "Candidate did not enter execution" {})))
               handle))}
          (fn []
            (let [result (future @(evaluation/evaluate room team :candidate env exact-evaluator))]
              (is (uuid? (deref entered 10000 ::timeout)))
              (deliver release true)
              (let [attempt (deref result 10000 ::timeout)]
                (is (not= ::timeout attempt))
                (is (true? (get-in attempt [:attempt-receipt :attempt/metrics :timed-out?])))
                (is (not= :completed (get-in attempt [:run/result :run/status]))))
              (is (<= 2 (count @deadlines)))
              (is (apply = @deadlines) "execution must not start a fresh deadline")
              (is (empty? (run/active-runs (:id room))))))))
      (finally
        (deliver release true)
        (d/close-room! room)))))

(deftest cancellation-during-admission-leaves-no-live-run
  ;; admission runs off the drain and is not interrupted half way: a cell
  ;; cancelled while its Run is being admitted cancels the admitted Run
  (let [entered (promise)
        release (promise)
        group (evaluation/cleanup-group)
        room (d/make-room {:id :evaluation-cancel-admission
                           :store (->BlockingStartStore (memory/make) entered release)})
        team (roster/make-agent (roster/make-roster)
                                ;; runs until cancelled: only the abandon step ends it
                                {:id :candidate :program {:kind :scripted :delay-ms 20000 :reply "late"}})
        env (definition :test/cancel-admission {})
        evaluator (evaluation/make-evaluator
                   {:id :test/exact :version 1 :basis "test:v1"
                    :observe (fn [{:keys [default]}] default)
                    :verify (fn [_ _] {:checks {:verified? true} :reward 1.0})})]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [attempt (evaluation/evaluate room team :candidate env evaluator {:cleanup-group group})
              settled (future (try @attempt (catch Throwable _ ::cancelled)))]
          (let [run-id (deref entered 5000 ::timeout)]
            (is (uuid? run-id) "admission reached the Run's durable start")
            (spin-core/cancel-spin! attempt)
            (is (= ::cancelled (deref settled 5000 ::timeout)) "the cell is cancelled while admission is blocked")
            (is (thrown? clojure.lang.ExceptionInfo
                         (evaluation/await-cleanups-for! room group 1))
                "a cancelled cell still owns its blocked admission")
            (deliver release true)
            (is (true? (evaluation/await-cleanups-for! room group 5000)))
            (is (let [r (run/run room run-id)]
                  (and r (not= :running (:run/status r))
                       (not (contains? (set (map :run/id (run/active-runs))) run-id))))
                "the Run admitted for the cancelled cell does not stay live")
            (is (nil? (store/-load-attempt (:store room) (:id room) run-id))
                "a cancelled cell certifies no Attempt"))))
      (finally
        (d/close-room! room)))))

(deftest queued-admission-is-owned-before-executor-start
  (let [room (test-room :tracked-queued-admission)
        group (evaluation/cleanup-group)
        queued (promise)
        admitted (atom 0)]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (let [admission (with-redefs [host/submit!
                                      (fn [f] (deliver queued f) (promise))]
                          (#'evaluation/tracked-admission
                           room group #(swap! admitted inc) (fn [_]) (fn [_ _] {:ok? true})))]
          ((:cancel! admission))
          (is (thrown? clojure.lang.ExceptionInfo
                       (evaluation/await-cleanups-for! room group 1))
              "the real cleanup gate exists while executor work is queued")
          (@queued)
          (is (zero? @admitted))
          (is (true? (evaluation/await-cleanups-for! room group 5000)))
          (is (thrown? java.util.concurrent.CancellationException
                       ((:await admission))))))
      (finally (d/close-room! room)))))

(deftest cancelled-admission-remains-owned-until-physical-completion
  (let [room (test-room :tracked-admission-completion)
        group (evaluation/cleanup-group)
        returned (promise)
        observed (promise)
        cancelled (promise)
        discarded (atom [])]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (with-redefs [program/result-spin (fn [h] (deliver observed h) returned)]
          (let [admission (#'evaluation/tracked-admission
                           room group (constantly :handle) #(deliver cancelled %)
                           (fn [handle result]
                             (swap! discarded conj [handle result])
                             {:ok? true}))]
            (is (= :handle ((:await admission))))
            (is (= :handle (deref observed 5000 ::timeout)))
            ((:cancel! admission))
            (is (false? ((:handoff! admission))) "cancellation wins the ownership transfer")
            (is (false? ((:await-handoff admission))))
            (is (= :handle (deref cancelled 5000 ::timeout)))
            (is (thrown? clojure.lang.ExceptionInfo
                         (evaluation/await-cleanups-for! room group 1)))
            (deliver returned {:run/status :cancelled})
            (is (true? (evaluation/await-cleanups-for! room group 5000)))
            (is (= [[:handle {:run/status :cancelled}]] @discarded)))))
      (finally
        (deliver returned {:run/status :cancelled})
        (d/close-room! room)))))

(deftest scorer-transfer-cannot-be-reclaimed-by-admission-cancellation
  (let [room (test-room :tracked-scorer-transfer)
        group (evaluation/cleanup-group)
        completed (promise)
        observed (promise)
        abandoned (atom [])]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (with-redefs [program/result-spin (fn [_] (deliver observed true) completed)]
          (let [admission (#'evaluation/tracked-admission
                           room group (constantly :handle)
                           #(swap! abandoned conj [:cancel %])
                           (fn [handle result]
                             (swap! abandoned conj [:discard handle result])
                             {:ok? true}))]
            (is (= :handle ((:await admission))))
            (is (true? (deref observed 5000 ::timeout)))
            (is (true? ((:handoff! admission))))
            ((:cancel! admission))
            (is (true? ((:await-handoff admission))))
            (is (thrown? clojure.lang.ExceptionInfo
                         (evaluation/await-cleanups-for! room group 1))
                "a handoff alone is not physical Run completion")
            (deliver completed {:run/status :completed})
            (is (true? (evaluation/await-cleanups-for! room group 5000)))
            (is (empty? @abandoned)
                "only the scorer may settle or compensate after transfer"))))
      (finally
        (deliver completed {:run/status :completed})
        (d/close-room! room)))))

(deftest uncertified-discard-must-acknowledge-before-cleanup-join
  (doseq [ack [{:ok? true} {:ok? false :reason :test-discard-failed} nil]]
    (let [room (test-room (keyword (str "tracked-discard-ack-" (random-uuid))))
          group (evaluation/cleanup-group)
          completed (promise)
          discarding (promise)
          release (promise)]
      (try
        (binding [ec/*execution-context* (:ctx room)]
          (with-redefs [program/result-spin (fn [_] completed)]
            (let [admission (#'evaluation/tracked-admission
                             room group (constantly :handle) (fn [_])
                             (fn [handle result]
                               (deliver discarding [handle result])
                               @release
                               ack))]
              (is (= :handle ((:await admission))))
              (deliver completed {:run/status :completed :run/settlement-status :deferred})
              (is (thrown? clojure.lang.ExceptionInfo
                           (evaluation/await-cleanups-for! room group 1))
                  "completed native work is still owned before a decision")
              ((:cancel! admission))
              (is (= [:handle {:run/status :completed :run/settlement-status :deferred}]
                     (deref discarding 5000 ::timeout)))
              (is (thrown? clojure.lang.ExceptionInfo
                           (evaluation/await-cleanups-for! room group 1))
                  "physical discard is still in progress")
              (deliver release true)
              (if (true? (:ok? ack))
                (is (true? (evaluation/await-cleanups-for! room group 5000)))
                (let [failure (try
                                (evaluation/await-cleanups-for! room group 5000)
                                nil
                                (catch clojure.lang.ExceptionInfo error error))]
                  (is (= ::evaluation/cleanup-incomplete (:type (ex-data failure))))
                  (is (= ack (-> failure ex-data :failures first :error ex-data :result)))))
              (is (true? (evaluation/await-cleanups-for! room group 5000)))
              (is (false? ((:handoff! admission)))))))
        (finally
          (deliver completed {:run/status :completed})
          (deliver release true)
          (d/close-room! room))))))

(deftest failed-abandon-cannot-release-a-live-child-cleanup-gate
  (let [room (test-room :tracked-admission-abandon-error)
        group (evaluation/cleanup-group)
        entered (promise)
        admit (promise)
        observed (promise)
        completed (promise)]
    (try
      (binding [ec/*execution-context* (:ctx room)]
        (with-redefs [program/result-spin (fn [_] (deliver observed true) completed)]
          (let [admission (#'evaluation/tracked-admission
                           room group #(do (deliver entered true) @admit)
                           (fn [_] (throw (ex-info "cancel transport failed" {})))
                           (fn [_ _] {:ok? true}))]
            (is (= true (deref entered 5000 ::timeout)))
            ((:cancel! admission))
            (deliver admit :handle)
            (is (= :handle ((:await admission))))
            (is (= true (deref observed 5000 ::timeout)))
            (is (thrown? clojure.lang.ExceptionInfo
                         (evaluation/await-cleanups-for! room group 1))
                "failure to cancel does not imply physical completion")
            (is (thrown? clojure.lang.ExceptionInfo
                         (evaluation/await-cleanups-for! room group 1))
                "repeated joins cannot forget a still-live child")
            (deliver completed {:run/status :completed})
            (is (thrown? clojure.lang.ExceptionInfo
                         (evaluation/await-cleanups-for! room group 5000))
                "the cancellation failure is reported, after physical completion")
            (is (true? (evaluation/await-cleanups-for! room group 5000))))))
      (finally
        (deliver admit :handle)
        (deliver completed {:run/status :completed})
        (d/close-room! room)))))
