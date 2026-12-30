(ns dvergr.agent.evaluation-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [datahike.api :as dh]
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
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
            [dvergr.test-world :as tw]
            [dvergr.rooms.world :as host-world]
            [yggdrasil.adapters.datahike :as adapter]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.rooms.settlement :as settlement]))

;; Run worlds are `:ctx` forks whose durable rows (F6a) go to the system DB:
;; an isolated one per namespace, never a connection an earlier namespace of
;; the same JVM released or broke.
(use-fixtures :once
  (fn [f]
    (let [prev (paths/home)]
      (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-evaluation-test-" (random-uuid)))
      (sdb/reset-conn!)
      (try (f)
           (finally (sdb/reset-conn!) (paths/set-home! prev))))))

(defn- test-room [id]
  (d/make-room {:id id :ctx (rctx/world) :store (memory/make)}))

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

(defn- definition [id opts]
  (environment/make-environment
   (merge {:id id
           :task {:claim 42}
           :verifier {:id :test/exact :version 1 :basis "test:v1"}
           :limits {:timeout-ms 30000 :cancel-timeout-ms 1000}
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
      (spindel/with-world (:ctx room)
        (let [a (evaluation/evaluate room team :candidate env exact-evaluator)
              b (evaluation/evaluate room team :candidate env exact-evaluator)]
          (let [results (spindel/value (spindel/task (spindel/await-all [a b])))]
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
          ;; host functions: they may block and run tasks to completion
          :observe (fn [{:keys [default]}]
                     (spindel/value (spindel/with-world (rctx/world) (spindel/task default))))
          :verify (fn [environment evidence]
                    (let [exact? (= (:environment/task environment)
                                    (:result evidence))]
                      {:checks {:exact? exact?}
                       :reward (if exact? 1.0 0.0)}))})]
    (try
      (spindel/with-world (:ctx room)
        (let [result (spindel/value (evaluation/evaluate room team :candidate env evaluator))]
          (try
            (is (= {:exact? true}
                   (get-in result [:attempt-receipt :attempt/checks])))
            (is (= 1.0 (get-in result [:attempt-receipt :attempt/reward])))
            (finally
              (discard-retained! result)))))
      (finally
        (d/close-room! room)))))

(deftest evaluation-fails-closed-when-attempt-certification-is-not-durable
  (let [delegate (memory/make)
        room (d/make-room {:id :evaluation-attempt-durability :ctx (rctx/world)
                           :store (->RejectingAttemptStore delegate)})
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/attempt-durability {})]
    (try
      (spindel/with-world (:ctx room)
        (let [error (try
                      (spindel/value (evaluation/evaluate room team :candidate env
                                                          exact-evaluator))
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
        ;; This is about the evidence, not the deadline: a slow machine must
        ;; not reach the default limit of two seconds first.
        env (definition :test/evidence
              {:world {:settlement :discard}
               :limits {:timeout-ms 60000 :cancel-timeout-ms 1000}})
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe (fn [_] {:live (atom 1)})
          :verify (fn [_ _] {:checks {} :reward 0.0})})]
    (try
      (spindel/with-world (:ctx room)
        (let [error (try
                      (spindel/value (evaluation/evaluate room team :candidate env evaluator))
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
      (spindel/with-world (:ctx room)
        (let [result (spindel/value (evaluation/evaluate room team :candidate env evaluator))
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
   (let [room (test-room (keyword (str "evaluation-handoff-" (name stage) "-" (random-uuid))))
         team (roster/make-agent (roster/make-roster)
                                 {:id :candidate :program {:kind :echo}})
         env (definition :test/handoff {})
         entered (promise) release (java.util.concurrent.CountDownLatch. 1)
         hire program/hire-prepared-in! observe program/observe
         discard forks/discard-deferred!
         verified (atom 0)
         evaluator (assoc exact-evaluator :verify
                          (fn [& args]
                            (swap! verified inc)
                            (apply (:verify exact-evaluator) args)))
         ;; host work that does not stop on interrupt, as native admission or
         ;; a store read may not
         pause! (fn [handle]
                  (deliver entered handle)
                  (loop []
                    (when-not (try (.await release) true (catch InterruptedException _ false))
                      (recur)))
                  handle)]
     (try
       (with-redefs [program/hire-prepared-in!
                     (fn [& args]
                       (let [handle (apply hire args)]
                         (when (= stage :admission)
                           ;; The Run has ended, but the evaluation has not
                           ;; received its handle. No timing assumption.
                           @handle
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
         (spindel/with-world (:ctx room)
           (let [evaluation (evaluation/evaluate room team :candidate env evaluator)
                 handle (deref entered 30000 ::timeout)]
             (is (not= ::timeout handle) "The exact native handoff seam was reached")
             (when-not (= ::timeout handle)
               (let [before (observe room handle)]
                 (is (= :completed (:run/status before)))
                 (is (= :deferred (:run/settlement-status before)))
                 (spindel/cancel-task! evaluation)
                 (.countDown release)
                 (is (true? (spindel/await-joined evaluation 5000 false)) "the cancelled evaluation joined")
                 (let [ack (evaluation/await-settlement evaluation 5000 ::timeout)]
                   (is (= (if failed-discard :recovery-required :discarded) (:status ack)))
                   (is (= (:run/world before) (:fork/id ack))))
                 ;; its owner discards the uncertified world once it joined
                 (is (wait-until #(let [after (observe room handle)]
                                    (and (= (if failed-discard :deferred :discarded)
                                            (:run/settlement-status after))
                                         (= (boolean failed-discard)
                                            (some? (registry/lookup (:run/world after))))))
                                 5000))
                 (let [after (observe room handle)]
                   (is (zero? @verified))
                   (is (empty? (store/-list-attempts (:store room) (:id room) {})))
                   (is (empty? (run/active-runs (:id room))))))))))
       (finally
         (.countDown release)
         (spindel/with-world (:ctx room)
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

(deftest parent-close-keeps-its-world-until-the-cancelled-run-discards
  (let [room (test-room :evaluation-close-discard)
        started (promise)
        release-work (promise)
        discard-entered (promise)
        release-discard (promise)
        discard d/discard-deferred
        team (roster/make-agent (roster/make-roster) {:id :candidate :program {:kind :echo}})
        protocol (evaluation/make-protocol
                  {:id :test/hold-for-close
                   :run (fn [{id :run/id}]
                          (deliver started id)
                          (deref release-work 30000 ::timeout))})
        env (definition :test/close-discard
              {:limits {:timeout-ms 60000}
               :world {:isolation :ctx :settlement :discard
                       :protocol (evaluation/protocol-ref protocol)}})]
    (try
      (with-redefs [d/discard-deferred
                    (fn [& args]
                      (when (= 1 (count args))
                        (deliver discard-entered true)
                        (when (= ::timeout (deref release-discard 25000 ::timeout))
                          (throw (ex-info "Discard gate timed out" {}))))
                      (apply discard args))]
        (let [attempt (spindel/with-world (:ctx room)
                        (evaluation/evaluate room team :candidate env exact-evaluator {:protocol protocol}))
              run-id (deref started 30000 ::timeout)
              closing (future (d/close-room! room {:deadline-ms 3000}))]
          (is (uuid? run-id))
          (is (true? (deref discard-entered 10000 false)))
          (is (= :stuck (:status (deref closing 12000 ::timeout))))
          (is (false? (spindel/complete? (:ctx room))))
          (deliver release-discard true)
          (is (nil? (d/close-room! room {:deadline-ms 10000})))
          (is (true? (spindel/await-joined attempt 10000 false)))
          (let [row (run/run room run-id)]
            (is (= [:cancelled :discarded] ((juxt :run/status :run/settlement-status) row)))
            (is (nil? (registry/lookup (:run/world row)))))))
      (finally
        (deliver release-work true)
        (deliver release-discard true)
        (d/close-room! room {:deadline-ms 10000})))))

(deftest cancellation-during-host-scoring-cannot-certify-or-release
  (let [room (test-room :evaluation-cancel-scoring)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/cancel-scoring {})
        entered (promise)
        release (promise)
        interrupted (promise)
        observed (atom nil)
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe (fn [{:keys [default run-id result]}]
                     (reset! observed {:run/id run-id
                                       :run/world (:run/world result)})
                     (deliver entered true)
                     ;; the cancelled scoring is interrupted here (K1)
                     (try @release
                          (catch InterruptedException e (deliver interrupted true) (throw e)))
                     default)
          :verify (fn [_ _] {:checks {:verified? true} :reward 1.0})})]
    (try
      (spindel/with-world (:ctx room)
        (let [attempt (evaluation/evaluate room team :candidate env evaluator)]
          (is (= true (deref entered 5000 ::timeout)))
          (spindel/cancel-task! attempt)
          ;; a cancel reaches host work through its hooks, which run on the
          ;; executor after the cancel: wait for it to arrive, not a race
          (is (= true (deref interrupted 5000 ::timeout)))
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

(defn- with-scorer-store! [id discarded! f]
  ;; The test owns one private provider. The review must release it before
  ;; the host may retire it. Discarding a leaf cannot delete the provider.
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? true :commit-graph? true :schema-flexibility :read}
        sid "scorer"
        system-id (random-uuid)
        _ (dh/create-database cfg)
        db (dh/connect cfg)
        mount (systems/mount (adapter/create db) :data
                             {:system-id system-id :owned? true
                              :release! (fn [_] (dh/release db true))
                              :delete! (fn [_] (dh/delete-database cfg))})]
    (tw/with-room!
      {:id id :registrations {sid mount}
       :world-spec {:authorize (fn [_ _ name uuid _]
                                 (when (and (= name sid) (= uuid system-id)) {:revision uuid}))
                    :discard-staged! (fn [locators] (when (get locators sid) (discarded!)))}}
      (fn [room]
        (let [host (host-world/host (:ctx room))]
          (try (f room sid cfg)
               (finally
                 (is (nil? (d/close-room! room {:deadline-ms 5000})))
                 (host-world/retire! host)
                 (is (= :retired (:status (host-world/drain! host)))))))))
    (is (not (dh/database-exists? cfg)))))

(deftest cancelled-scoring-keeps-the-forks-store-until-the-scorer-exits
  (let [scorer-exited (promise)
        cleanup-after-exit (promise)]
    (with-scorer-store! :evaluation-held-scorer
      #(deliver cleanup-after-exit (realized? scorer-exited))
      (fn [room system-name cfg]
        (let [team (roster/make-agent (roster/make-roster)
                                      {:id :candidate :program {:kind :echo}})
              setup-ref {:setup/id :test/store :setup/version 1 :setup/basis "test:v1"}
              env (definition :test/held-scorer
                    {:world {:isolation :ctx :settlement :discard :setup setup-ref}
                     :limits {:timeout-ms 10000}})
              entered (promise)
              release (promise)
              interrupted (promise)
              abandonment-claimed (promise)
              abandon! @#'evaluation/abandon!
              setup (evaluation/make-world-setup
                     {:id :test/store :version 1 :basis "test:v1"
                      :prepare (fn [{world-room :room}]
                                 (systems/attach! (:ctx world-room) system-name)
                                 {:ready true})})
              evaluator (evaluation/make-evaluator
                         {:id :test/exact :version 1 :basis "test:v1"
                          :observe (fn [{:keys [default run-id]}]
                                     (deliver entered run-id)
                                     (try
                                 ;; A host scorer may catch cancellation and keep using the store.
                                       (loop []
                                         (when (try (deref release 30000 ::timeout)
                                                    false
                                                    (catch InterruptedException _
                                                      (deliver interrupted true)
                                                      true))
                                           (recur)))
                                       default
                                       (finally (deliver scorer-exited true))))
                          :verify (fn [_ _] {:checks {:verified? true} :reward 1.0})})]
          (try
            (with-redefs [evaluation/abandon!
                          (fn [state]
                            (let [claimed (abandon! state)]
                              (deliver abandonment-claimed (boolean claimed))
                              claimed))]
              (spindel/with-world (:ctx room)
                (let [attempt (evaluation/evaluate room team :candidate env evaluator {:world-setup setup})]
                  (try
                    (let [id (deref entered 10000 nil)]
                      (when (is (some? id) "the scorer reached the hold")
                        (is (dh/database-exists? cfg))
                        (spindel/cancel-task! attempt)
                        (is (true? (deref interrupted 5000 false)))
                        (is (true? (deref abandonment-claimed 5000 false))
                            "custody claimed abandonment while the scorer was held")
                        (is (false? (spindel/await-joined attempt 100 false)))
                        (is (dh/database-exists? cfg) "the held scorer still owns the database")
                        (is (nil? (store/-load-attempt (:store room) (:id room) id)))
                        (deliver release true)
                        (is (true? (spindel/await-joined attempt 10000 false)))
                        (is (true? (deref cleanup-after-exit 0 ::missing))
                            "database cleanup began after the scorer exited")
                        (is (dh/database-exists? cfg) "the owning room retains its provider until retirement")
                        (is (= :discarded (:run/settlement-status (run/run room id))))
                        (is (nil? (store/-load-attempt (:store room) (:id room) id)))))
                    (finally
                      (deliver release true)
                      (spindel/cancel-task! attempt)
                      (spindel/await-joined attempt 5000 false))))))
            (finally (deliver release true))))))))

(deftest ancestor-discard-waits-for-the-deferred-store-reader
  (with-scorer-store! :evaluation-ancestor-discard (constantly nil)
    (fn [room system-name cfg]
      (let [parent (d/fork-room room {:isolation :ctx})
            team (roster/make-agent (roster/make-roster)
                                    {:id :candidate :program {:kind :echo}})
            release (promise)
            entered (promise)
            read-available (promise)
            nested-discard (promise)
            setup (evaluation/make-world-setup
                   {:id :test/store :version 1 :basis "test:v1"
                    :prepare (fn [{world-room :room}]
                               (systems/attach! (:ctx world-room) system-name)
                               nil)})
            env (definition :test/ancestor-discard
                  {:world {:isolation :ctx :settlement :discard
                           :setup (evaluation/world-setup-ref setup)}
                   :limits {:timeout-ms 10000}})
            evaluator (evaluation/make-evaluator
                       {:id :test/exact :version 1 :basis "test:v1"
                        :observe (fn [{:keys [default result]}]
                                   (deliver nested-discard
                                            (try (d/discard-outcome parent)
                                                 (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
                                   (deliver entered (:run/world result))
                                   @release
                                   (deliver read-available (dh/database-exists? cfg))
                                   default)
                        :verify (fn [_ _] {:checks {:verified? true} :reward 1.0})})]
        (try
          (spindel/with-world (:ctx room)
            (let [attempt (evaluation/evaluate room team :candidate env evaluator
                                               {:world-setup setup :world-parent parent})]
              (try
                (let [fork (some-> (deref entered 10000 nil) registry/lookup)]
                  (is (= ::d/run-world-self-drain (deref nested-discard 0 nil)))
                  (is (and fork (d/room-closed? fork)) "an ended Run's stores still belong to the scorer")
                  (let [error (with-redefs [d/default-close-deadline-ms 0]
                                (try (d/discard-outcome parent)
                                     (catch clojure.lang.ExceptionInfo e e)))]
                    (is (= ::d/scorer-drain-timeout (:type (ex-data error))))
                    (is (= :open (d/fork-status parent)))
                    (is (dh/database-exists? cfg) "the blocked scorer's database still exists")))
                (finally
                  (deliver release true)
                  (is (spindel/await-joined attempt 5000 false)))))
            (is (true? (deref read-available 0 false)))
            (is (= :discarded (:outcome (d/discard-outcome parent))))
            (is (dh/database-exists? cfg)))
          (finally (deliver release true)))))))

(deftest a-cancel-at-the-end-of-scoring-persists-nothing
  ;; The interleaving forced: the cancel is requested while the scoring is
  ;; still running and that scoring then returns normally. The claim is in
  ;; the task body, after the scoring, so the engine decides: the body never
  ;; reaches it, nothing is persisted, and the world is discarded.
  (let [room (test-room :evaluation-cancel-end-of-scoring)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/cancel-end-of-scoring {})
        task (promise)
        observed (atom nil)
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe (fn [{:keys [default run-id result]}]
                     (reset! observed {:run/id run-id :run/world (:run/world result)})
                     default)
          :verify (fn [_ _]
                    (spindel/cancel-task! @task)
                    {:checks {:verified? true} :reward 1.0})})]
    (try
      (spindel/with-world (:ctx room)
        (let [attempt (evaluation/evaluate room team :candidate env evaluator)]
          (deliver task attempt)
          (is (true? (spindel/await-joined attempt 10000 false)))
          (is (wait-until
               #(let [{:run/keys [id world]} @observed
                      durable (when id (run/run room id))]
                  (and (= :discarded (:run/settlement-status durable))
                       (= :evaluation-cancelled (:run/settlement-reason durable))
                       (nil? (registry/lookup world))))
               10000)
              (pr-str (select-keys (run/run room (:run/id @observed))
                                   [:run/settlement-status :run/settlement-reason])))
          (is (nil? (store/-load-attempt (:store room) (:id room) (:run/id @observed)))
              "a cancel before the claim leaves no durable Attempt")))
      (finally
        (d/close-room! room)))))

(defn- holding-executor
  "An executor that, once `:hold!` is called, keeps what it is handed until
   `:release!`: the engine's work after a gate (an operation's start) waits."
  []
  (let [inner (java.util.concurrent.Executors/newVirtualThreadPerTaskExecutor)
        held (java.util.concurrent.LinkedBlockingQueue.)
        holding? (atom false)]
    {:executor (reify java.util.concurrent.Executor
                 (execute [_ r] (if @holding? (.add held r) (.execute inner r))))
     :held held
     :hold! #(reset! holding? true)
     :release! #(do (reset! holding? false)
                    (loop [] (when-let [r (.poll held)] (.execute inner r) (recur))))}))

(deftest a-cancel-before-the-commit-starts-discards-the-world
  ;; The window between the scoring's end and the commit's start, forced: the
  ;; world's executor holds the commit's start while the cancel is processed.
  ;; The claim is the start's first act, so the cancel wins: no claim, no
  ;; Attempt, and the held world is discarded (not left held, uncertified).
  (let [{:keys [executor held hold! release!]} (holding-executor)
        room (d/make-room {:id :evaluation-cancel-before-commit
                           :ctx (rctx/world {:executor executor}) :store (memory/make)})
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/cancel-before-commit {})
        observed (atom nil)
        evaluator
        (evaluation/make-evaluator
         {:id :test/exact :version 1 :basis "test:v1"
          :observe (fn [{:keys [default run-id result]}]
                     (reset! observed {:run/id run-id :run/world (:run/world result)})
                     default)
          ;; the scoring's last step: from here the engine's starts are held
          :verify (fn [_ _] (hold!) {:checks {:verified? true} :reward 1.0})})]
    (try
      (spindel/with-world (:ctx room)
        (let [attempt (evaluation/evaluate room team :candidate env evaluator)]
          ;; the window, not merely something held: the engine's start of an
          ;; operation (the commit's, whose first act is the claim) waits in
          ;; the executor, so the claim has not been made when the cancel comes
          ;; spindel submits an operation's start bare or through
          ;; execute-or!'s once-only claim (its `run`), by timing
          (is (wait-until #(some (fn [r] (re-find #"spindel\.impl\.engine\$await_op_effect_BANG_.*\$start__|spindel\.impl\.host\$execute_or_BANG_\$run__"
                                                  (.getName (class r))))
                                 (seq held))
                          10000)
              (str "the commit's start is held: " (mapv #(.getName (class %)) held)))
          (spindel/cancel-task! attempt)
          (release!)
          (is (true? (spindel/await-joined attempt 10000 false)))
          (is (wait-until
               #(let [{:run/keys [id world]} @observed
                      durable (when id (run/run room id))]
                  (and (= :discarded (:run/settlement-status durable))
                       (= :evaluation-cancelled (:run/settlement-reason durable))
                       (nil? (registry/lookup world))))
               10000)
              (pr-str (select-keys (run/run room (:run/id @observed))
                                   [:run/settlement-status :run/settlement-reason])))
          (is (nil? (store/-load-attempt (:store room) (:id room) (:run/id @observed)))
              "a cancel before the commit's start leaves no durable Attempt")))
      (finally
        (release!)
        (d/close-room! room)))))

(deftest a-cancel-after-the-claim-waits-for-the-certification
  ;; Once the task body has claimed the certification, persisting the
  ;; Attempt and settling the world is not interrupted: a cancel waits for
  ;; it, and the certification stands.
  (let [room (test-room :evaluation-cancel-release)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/cancel-release {})
        entered (promise)
        release (promise)
        interrupted (promise)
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
                      (try @release
                           (catch InterruptedException e (deliver interrupted true) (throw e)))
                      (original-release fork reason claim!))]
        (spindel/with-world (:ctx room)
          (let [attempt (evaluation/evaluate room team :candidate env evaluator)]
            (is (= true (deref entered 5000 ::timeout)))
            (spindel/cancel-task! attempt)
            (is (= ::not-interrupted (deref interrupted 500 ::not-interrupted))
                "the commit is not interrupted")
            (is (false? (spindel/await-joined attempt 200 false)) "the cancel waits for the commit")
            (deliver release true)
            (is (true? (spindel/await-joined attempt 10000 false)))
            (let [{:run/keys [id]} @observed]
              (is (some? (store/-load-attempt (:store room) (:id room) id))
                  "the claimed certification is durable")
              (is (= :review (:run/settlement-status (run/run room id))))))))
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
            (spindel/assoc-in-world! (spindel/current-world) [:test :world-setup] run-id)
            (d/post! work-room
                     (d/message :fixture :_fixture {:run/id run-id}))
            {:fixture/run-id run-id
             :ambient-is-work-context?
             (identical? (spindel/current-world) (:ctx work-room))
             :ambient-spin-detached? (not (spindel/in-run?))
             :work-state (spindel/get-in-world (spindel/current-world) [:test :world-setup])
             :parent-state (spindel/get-in-world (:ctx room) [:test :world-setup])})})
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
      (spindel/with-world (:ctx room)
        (let [result (spindel/value (evaluation/evaluate room team :candidate env evaluator
                                                         {:world-setup setup}))]
          (is (= {:exact? true :isolated? true :same-run? true
                  :ambient-isolated? true}
                 (get-in result [:attempt-receipt :attempt/checks])))
          (is (= :discarded
                 (get-in result [:run/result :run/settlement-status])))
          (is (nil? (registry/lookup
                     (get-in result [:run/result :run/world]))))))
      (is (empty? (filter #(= :fixture (:from %)) (d/messages room))))
      (is (nil? (spindel/get-in-world (:ctx room) [:test :world-setup])))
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
      (spindel/with-world (:ctx room)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"deliberate setup failure"
                              (spindel/value (evaluation/evaluate room team :candidate env
                                                                  exact-evaluator
                                                                  {:world-setup failing})))))
      (let [[failed] (run/runs room)]
        (is (= :failed (:run/status failed)))
        (is (= :world-setup-failed (:run/reason failed)))
        (is (= :discarded (:run/settlement-status failed)))
        (is (some #(= (:run/trigger failed) (:id %)) (d/messages room))
            "the failed Run retains a real causal trigger")
        (spindel/with-world (:ctx room)
          (is (nil? (registry/lookup (:run/world failed))))))
      (is (empty? (filter #(= :fixture (:from %)) (d/messages room))))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (d/close-room! room)))))

(deftest world-setup-timeout-is-supervised-and-never-scored
  ;; The Run's one deadline (K5) expires while its trusted setup runs: the
  ;; setup's host work is interrupted and joined, the Run fails as a host
  ;; fault of setup, and nothing is scored.
  (let [room (test-room :evaluation-world-setup-timeout)
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        ;; the deadline covers admission too: it leaves room for a cold
        ;; JVM's first admission, and still expires in the blocked setup
        env (definition :test/setup-timeout
              {:limits {:timeout-ms 6000}
               :world {:isolation :ctx :settlement :discard
                       :setup {:setup/id :test/slow :setup/version 1}}})
        entered (promise)
        interrupted (promise)
        hold (java.util.concurrent.CountDownLatch. 1)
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
      (spindel/with-world (:ctx room)
        (let [started (System/nanoTime)
              error (try
                      (spindel/value (evaluation/evaluate room team :candidate env
                                                          exact-evaluator
                                                          {:world-setup setup}))
                      nil
                      (catch clojure.lang.ExceptionInfo error error))]
          (is (= true (deref entered 1000 ::timeout)))
          (is (= true (deref interrupted 1000 ::timeout)))
          (is (= ::evaluation/world-setup-failed (:type (ex-data error))))
          (is (< (- (System/nanoTime) started) 30000000000)
              "setup expiry ends the evaluation by the same deadline")))
      (let [[expired] (run/runs room)]
        (is (= :failed (:run/status expired)))
        (is (= :world-setup-cancelled (:run/reason expired)))
        (is (= :discarded (:run/settlement-status expired)))
        (is (some #(= (:run/trigger expired) (:id %)) (d/messages room))))
      (is (empty? (filter #(= :candidate (:from %)) (d/messages room))))
      (is (empty? (episode/attempts room)))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (.countDown hold)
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
      (spindel/with-world (:ctx room)
        (with-redefs [d/discard-deferred
                      (fn [& _] (throw (ex-info "discard unavailable" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"broken fixture"
                                (spindel/value (evaluation/evaluate room team :candidate env
                                                                    exact-evaluator
                                                                    {:world-setup setup}))))))
      (let [[failed] (run/runs room)
            retained (spindel/with-world (:ctx room)
                       (registry/lookup (:run/world failed)))]
        (is (= :failed (:run/status failed)))
        (is (= :world-setup-failed (:run/reason failed)))
        (is (= :review (:run/settlement-status failed)))
        (is (= :settlement-failed (:run/settlement-reason failed)))
        (is (some? retained) "the failed world remains available for recovery")
        (is (empty? (episode/attempts room)))
        (is (empty? (run/active-runs (:id room))))
        (when retained
          (spindel/with-world (:ctx room)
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
      (spindel/with-world (:ctx room)
        (let [error (try
                      (spindel/value (evaluation/evaluate room team :candidate env evaluator))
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
      (spindel/with-world (:ctx room)
        (let [error
              (with-redefs [run/update-durable-settlement!
                            (fn [& _]
                              (throw (ex-info "store unavailable"
                                              {:type ::store-unavailable})))]
                (try
                  (spindel/value (evaluation/evaluate room team :candidate env exact-evaluator))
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
      (spindel/with-world (:ctx room)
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
                  (spindel/value (evaluation/evaluate room team :candidate env exact-evaluator))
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
      (spindel/with-world (:ctx room)
        (let [handle (program/hire! room team :candidate
                                    {:task :work :settlement :deferred})
              result @handle
              run-id (program/run-id handle)
              fork (registry/lookup (:run/world result))]
          (with-redefs [run/update-durable-settlement!
                        (fn [owner id status reason]
                          (original-update owner id status reason)
                          (when (= :recovery-required status)
                            (throw (ex-info "lost preparation acknowledgment" {}))))]
            (is (false? (:ok? (forks/discard-deferred! fork :test-discard))))
            (is (= :open (d/fork-status fork)))
            (is (= :deferred (:run/settlement-status (run/run room run-id)))))
          (with-redefs [settlement/settle!
                        (fn [& _] (throw (ex-info "substrate failed" {})))]
            (is (false? (:ok? (forks/discard-deferred!
                               fork :test-discard))))
            (is (= [:deferred :discard-failed true]
                   ((juxt :run/settlement-status :run/settlement-reason
                          (constantly (forks/deferred? fork)))
                    (run/run room run-id)))))
          (with-redefs [settlement/settle!
                        (fn [& _] (throw (ex-info "substrate failed" {})))
                        run/update-durable-settlement!
                        (fn [parent id status & [reason]]
                          (if (= :deferred status)
                            (throw (ex-info "abort store unavailable" {}))
                            (original-update parent id status reason)))]
            (is (false? (:ok? (forks/discard-deferred!
                               fork :test-discard))))
            (is (= :recovery-required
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
               :limits {:timeout-ms 3000 :cancel-timeout-ms 2000}})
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
      (spindel/with-world (:ctx room)
        (let [result (spindel/value (evaluation/evaluate room team :slow env timeout-evaluator))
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
               :limits {:timeout-ms 8000 :cancel-timeout-ms 15000 :on-limit :verdict}})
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
      (spindel/with-world (:ctx room)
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
        room (d/make-room {:id :evaluation-admission-deadline :ctx (rctx/world)
                           :store (->BlockingStartStore (memory/make) entered release)})
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :echo}})
        env (definition :test/admission-deadline
              {:limits {:timeout-ms 250}})]
    (try
      ;; The late Run's deadline has expired when it starts; its timer is
      ;; made to fire 200 ms late, so a pipeline started anyway (the echo
      ;; program replies at once) would do its candidate work first.
      (with-redefs [program/remaining-ms (let [remaining-ms @#'program/remaining-ms]
                                           (fn [deadline] (+ 200 (remaining-ms deadline))))]
        (spindel/with-world (:ctx room)
          (let [attempt (evaluation/evaluate room team :candidate env exact-evaluator)
                result (future (try (spindel/value attempt) (catch Throwable t t)))
                id (deref entered 2000 ::timeout)
                error (deref result 3000 ::timeout)]
            (is (uuid? id))
            (is (= ::evaluation/admission-timeout (:type (ex-data error))))
            (is (= :admission (:phase (ex-data error))))
            (is (false? (spindel/await-joined attempt 100 false))
                "timing out the admission does not abandon its blocked host work: the evaluation joins with it")
            (deliver release true)
            (is (true? (spindel/await-joined attempt 5000 false)))
            (is (wait-until #(and (not= :running (:run/status (run/run room id)))
                                  (empty? (run/active-runs (:id room))))
                            5000)
                "the late Run ends by the same deadline")
            (is (empty? (episode/attempts room)))
            (is (empty? (filter #(= :candidate (:from %)) (d/messages room)))
                "a late admitted Run never performs candidate work"))))
      (finally
        (deliver release true)
        (d/close-room! room)))))

(deftest admission-and-execution-share-one-budget
  ;; Admission takes most of the deadline; the Run's execution gets what is
  ;; left of the same deadline, not a fresh one.
  (let [entered (promise) release (promise)
        room (d/make-room {:id :evaluation-shared-deadline :ctx (rctx/world)
                           :store (->BlockingStartStore (memory/make) entered release)})
        team (roster/make-agent (roster/make-roster)
                                {:id :candidate :program {:kind :scripted :delay-ms 60000 :reply "late"}})
        env (definition :test/shared-deadline {:limits {:timeout-ms 3000}})]
    (try
      (spindel/with-world (:ctx room)
        (let [started (System/nanoTime)
              result (future (spindel/value (evaluation/evaluate room team :candidate env exact-evaluator)))]
          (is (uuid? (deref entered 10000 ::timeout)))
          (Thread/sleep 2000)
          (deliver release true)
          (let [attempt (deref result 10000 ::timeout)
                elapsed-ms (/ (- (System/nanoTime) started) 1e6)]
            (is (not= ::timeout attempt))
            (is (true? (get-in attempt [:attempt-receipt :attempt/metrics :timed-out?])))
            (is (not= :completed (get-in attempt [:run/result :run/status])))
            (is (< elapsed-ms 4500) "execution must not start a fresh deadline"))
          (is (empty? (run/active-runs (:id room))))))
      (finally
        (deliver release true)
        (d/close-room! room)))))

(deftest cancellation-during-admission-leaves-no-live-run
  ;; admission is host work that is not interrupted half way: a cell
  ;; cancelled while its Run is being admitted cancels the admitted Run
  (let [entered (promise)
        release (promise)
        room (d/make-room {:id :evaluation-cancel-admission :ctx (rctx/world)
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
      (spindel/with-world (:ctx room)
        (let [attempt (evaluation/evaluate room team :candidate env evaluator)
              settled (future (try (spindel/value attempt) (catch Throwable _ ::cancelled)))]
          (let [run-id (deref entered 5000 ::timeout)]
            (is (uuid? run-id) "admission reached the Run's durable start")
            (spindel/cancel-task! attempt)
            (is (false? (spindel/await-joined attempt 100 false))
                "a cancelled cell still owns its blocked admission")
            (deliver release true)
            (is (= ::cancelled (deref settled 5000 ::timeout)))
            (is (true? (spindel/await-joined attempt 5000 false)))
            (is (wait-until #(let [r (run/run room run-id)]
                               (and r (not= :running (:run/status r))
                                    (not (contains? (set (map :run/id (run/active-runs))) run-id))))
                            5000)
                "the Run admitted for the cancelled cell does not stay live")
            (is (nil? (store/-load-attempt (:store room) (:id room) run-id))
                "a cancelled cell certifies no Attempt"))))
      (finally
        (d/close-room! room)))))

