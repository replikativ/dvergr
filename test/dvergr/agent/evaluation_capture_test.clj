(ns dvergr.agent.evaluation-capture-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.program :as program]
            [dvergr.agent.room-context :as room-context]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.system.rooms :as srooms]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.room.registry :as registry]
            [dvergr.room.store :as store]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.ctx :as rctx]))

(def team
  (roster/make-agent (roster/make-roster)
                     {:id :candidate :program {:kind :echo}}))

(defn- evaluator [capture]
  (evaluation/make-evaluator
   {:id :test/capture :capture capture
    :observe (fn [{:keys [default execution/evidence result]}]
               (assoc default :captured evidence
                      :completed? (= :completed (:run/status result))))
    :verify (fn [_ evidence]
              {:checks {:completed? (:completed? evidence)}
               :reward (if (:completed? evidence) 1.0 0.0)})}))

(defn- definition [opts]
  (environment/make-environment
   (merge {:id :test/capture :task :work
           :verifier {:id :test/capture :version 1}
           :world {:isolation :ctx :settlement :discard}
           :limits {:timeout-ms 5000 :cancel-timeout-ms 5000}} opts)))

(defn- launch!
  "Await the task `computation` on a host thread; a promise of {:ok v} or
   {:error e}."
  [_room computation]
  (let [done (promise)]
    (future (deliver done (try {:ok (spindel/value computation)} (catch Throwable e {:error e}))))
    done))

(defn- result! [done]
  (let [result (deref done 15000 ::timeout)]
    (when (= ::timeout result) (throw (ex-info "Test timed out" {})))
    (if-let [error (:error result)] (throw error) (:ok result))))

(deftest capture-preserves-failed-and-cancelled-work-without-retaining-worlds
  (doseq [status [:completed :failed :cancelled]]
    (testing (name status)
      (let [room (d/make-room {:id (keyword (str "capture-" (name status)))
                               :ctx (rctx/world) :store (memory/make)})
            wrote (promise)
            captured (atom [])
            check (evaluator
                   (fn [{:keys [world/room run-id]}]
                     (let [value (spindel/get-in-world (:ctx room) [:test :source])]
                       (swap! captured conj run-id)
                       {:source value :run-id run-id})))
            original @#'program/execute-program]
        (try
          (with-redefs-fn
            {#'program/execute-program
             (fn [& args]
               (spindel/task
                ;; the candidate's edit lands in its work world
                (host/blocking
                 (spindel/assoc-in-world! (:ctx (second args)) [:test :source] "(def answer 42)"))
                (deliver wrote true)
                (case status
                  :failed (throw (ex-info "Candidate failed after edit" {}))
                  :cancelled (spindel/sleep 60000)
                  :completed (spindel/await (apply original args)))))}
            (fn []
              (let [done (binding [spindel/*world* (:ctx room)]
                           (launch! room (evaluation/evaluate room team :candidate
                                                              (definition {}) check)))]
                (is (= true (deref wrote 5000 ::timeout)))
                (when (= :cancelled status)
                  (is (run/cancel-room-run! (:id room)
                                            (:run/id (first (run/active-runs (:id room)))))))
                (let [result (result! done)
                      id (:run/id result)
                      evidence {:source "(def answer 42)" :run-id id}]
                  (is (= status (get-in result [:attempt-receipt :attempt/status])))
                  (is (= evidence (get-in result [:evidence :captured])))
                  (is (= evidence (get-in result [:attempt :attempt/evidence :captured])))
                  (is (= evidence
                         (-> (store/-list-attempts (:store room) (:id room) {})
                             first :attempt/evidence :captured)))
                  (is (= [id] @captured))
                  (is (= :discarded (get-in result [:run/result :run/settlement-status])))
                  (binding [spindel/*world* (:ctx room)]
                    (is (nil? (registry/lookup (get-in result [:run/result :run/world])))))
                  (is (nil? (spindel/get-in-world (:ctx room) [:test :source])))
                  (is (empty? (run/active-runs (:id room))))))))
          (finally
            (d/close-room! room)))))))

(deftest capture-reads-the-work-world-before-its-release
  ;; The capture is a Run cleanup: it runs in the Run's host finish after the
  ;; Run's task joined and before the world's settlement releases the Run
  ;; world (`program/finish-run!`: cleanups, then `world/settle!`). So it
  ;; reads a live world, whatever a release does to the runs left in it.
  (doseq [status [:completed :cancelled]]
    (testing (name status)
      (let [room (d/make-room {:id (keyword (str "capture-release-" (name status)))
                               :ctx (rctx/world) :store (memory/make)})
            work-world (atom nil)
            started (promise)
            check (evaluator
                   (fn [{:keys [world/room]}]
                     (reset! work-world (:ctx room))
                     {:released? (spindel/released? (:ctx room))}))
            original @#'program/execute-program]
        (try
          (with-redefs-fn
            {#'program/execute-program
             (fn [& args]
               (spindel/task
                (deliver started true)
                (case status
                  :cancelled (spindel/sleep 60000)
                  :completed (spindel/await (apply original args)))))}
            (fn []
              (let [done (binding [spindel/*world* (:ctx room)]
                           (launch! room (evaluation/evaluate room team :candidate
                                                              (definition {}) check)))]
                (is (= true (deref started 5000 ::timeout)))
                (when (= :cancelled status)
                  (is (run/cancel-room-run! (:id room)
                                            (:run/id (first (run/active-runs (:id room)))))))
                (let [result (result! done)]
                  (is (= {:released? false} (get-in result [:evidence :captured])))
                  (is (spindel/released? @work-world)
                      "the Run world is released once the evaluation settled it")))))
          (finally
            (d/close-room! room)))))))

(deftest closing-the-control-room-never-captures-a-released-world
  ;; A close (and a shutdown) stops the evaluation's Run and joins it before
  ;; it ends the Run's world: the Run settles that world itself, after its
  ;; cleanups, so the capture reads it unreleased; or the evaluation ends
  ;; without an Attempt. Never an Attempt certified on a released world.
  (doseq [how [:close :shutdown :daemon-stop]]
    (testing (name how)
      (let [room (d/make-room {:id (keyword (str "capture-close-" (name how)))
                               :ctx (rctx/world) :store (memory/make)})
            started (promise)
            seen (atom [])
            ;; a cleanup that takes a while runs before the capture (LIFO):
            ;; time for a close that does not wait for the Run to end its world
            setup (evaluation/make-world-setup
                   {:id :test/slow-cleanup
                    :prepare (fn [{:keys [register-cleanup!]}]
                               (register-cleanup! #(Thread/sleep 1000))
                               nil)})
            check (evaluator
                   (fn [{:keys [world/room]}]
                     (let [released? (spindel/released? (:ctx room))]
                       (swap! seen conj released?)
                       {:released? released?})))]
        (try
          (with-redefs-fn
            {#'program/execute-program
             (fn [& _] (spindel/task (deliver started true) (spindel/sleep 60000)))}
            (fn []
              (let [done (binding [spindel/*world* (:ctx room)]
                           (launch! room (evaluation/evaluate
                                          room team :candidate
                                          (definition {:world {:isolation :ctx :settlement :discard
                                                               :setup (evaluation/world-setup-ref setup)}})
                                          check {:world-setup setup})))]
                (is (= true (deref started 5000 ::timeout)))
                (case how
                  :close (is (nil? (d/close-room! room)))
                  :shutdown (is (not (contains? (:stuck (d/close-registered-rooms!)) (:id room))))
                  ;; a daemon's stop: the forks first (stop-forks!), then the
                  ;; rooms; what it releases of the process's stores is not
                  ;; this test's
                  :daemon-stop (with-redefs [room-context/clear-all! (constantly nil)
                                             lifecycle/drain! (constantly nil)
                                             srooms/release-room-stores! (constantly nil)]
                                 (is (nil? (daemon/release-rooms! {})))))
                (is (not= ::timeout (deref done 15000 ::timeout)) "the evaluation ended")
                (is (seq @seen) "the Run's cleanups ran")
                (is (every? false? @seen) "the capture read the world before its release")
                (is (every? #(false? (get-in % [:attempt/evidence :captured :released?]))
                            (store/-list-attempts (:store room) (:id room) {}))))))
          (finally
            (d/close-room! room)))))))

(deftest a-daemon-stop-leaves-a-run-that-did-not-stop-to-the-next-stop
  ;; A Run that outlives the stop's deadline keeps its fork tree as it is: the
  ;; stop reports it and closes no Room (ending the parent would discard
  ;; forks never abandoned to boot cleanup). The next stop finishes, and the
  ;; capture read the world before its release.
  (let [room (d/make-room {:id :capture-held-at-stop :ctx (rctx/world) :store (memory/make)})
        started (promise)
        unblock (promise)
        seen (atom [])
        check (evaluator
               (fn [{:keys [world/room]}]
                 (let [released? (spindel/released? (:ctx room))]
                   (swap! seen conj released?)
                   {:released? released?})))
        stubs {#'room-context/clear-all! (constantly nil)
               #'lifecycle/drain! (constantly nil)
               #'srooms/release-room-stores! (constantly nil)}]
    (try
      (with-redefs-fn
        (assoc stubs #'program/execute-program
               ;; work a cancel does not stop until it returns
               (fn [& _] (spindel/task (deliver started true)
                                       (host/uninterrupted (deref unblock 30000 nil)))))
        (fn []
          (let [done (binding [spindel/*world* (:ctx room)]
                       (launch! room (evaluation/evaluate room team :candidate (definition {}) check)))]
            (is (= true (deref started 5000 ::timeout)))
            (let [held (daemon/release-rooms! {:deadline-ms 300})]
              (is (= 1 (count (:run-worlds held))) (pr-str held))
              (is (not (d/room-closed? room)) "no Room is closed while a Run lives in a fork")
              (is (every? #(not (d/room-closed? (registry/lookup %))) (keys (:run-worlds held)))
                  "nor is its world"))
            (deliver unblock true)
            (is (nil? (daemon/release-rooms! {})))
            (is (not= ::timeout (deref done 15000 ::timeout)))
            (is (= [false] @seen) "the capture read the world before its release"))))
      (finally
        (deliver unblock true)
        (d/close-room! room)))))

(deftest capture-runs-after-resource-cleanup-in-the-work-context
  (let [room (d/make-room {:id :capture-cleanup :ctx (rctx/world) :store (memory/make)})
        setup (evaluation/make-world-setup
               {:id :test/setup
                :prepare (fn [{:keys [register-cleanup!] work-room :room}]
                           (register-cleanup!
                            #(spindel/assoc-in-world! (:ctx work-room) [:test :cleaned] true))
                           nil)})
        check (evaluator
               (fn [{:keys [world/room]}]
                 ;; the capture is the last cleanup: it reads the work world
                 ;; after the setup's own cleanup ran
                 {:cleaned? (spindel/get-in-world (:ctx room) [:test :cleaned])}))]
    (try
      (binding [spindel/*world* (:ctx room)]
        (let [result (result!
                      (launch! room
                               (evaluation/evaluate
                                room team :candidate
                                (definition {:world {:isolation :ctx :settlement :discard
                                                     :setup (evaluation/world-setup-ref setup)}})
                                check {:world-setup setup})))]
          (is (= {:cleaned? true} (get-in result [:evidence :captured])))))
      (finally
        (d/close-room! room)))))

(deftest capture-errors-prevent-certification-but-do-not-rewrite-the-run
  (doseq [capture [(fn [_] (throw (ex-info "Cannot read artifact" {})))
                   (fn [_] (atom :not-portable))]]
    (let [room (d/make-room {:id :capture-error :ctx (rctx/world) :store (memory/make)})]
      (try
        (binding [spindel/*world* (:ctx room)]
          (let [done (launch! room (evaluation/evaluate room team :candidate
                                                        (definition {}) (evaluator capture)))
                error (:error (deref done 15000 nil))]
            (is (= ::evaluation/certification-failed (:type (ex-data error))))
            (is (= ::evaluation/capture-failed (:type (ex-data (ex-cause error)))))
            (let [[value] (run/runs room)]
              (is (= :completed (:run/status value)))
              (is (= :discarded (:run/settlement-status value)))
              (is (nil? (registry/lookup (:run/world value)))))
            (is (empty? (store/-list-attempts (:store room) (:id room) {})))))
        (finally
          (d/close-room! room))))))

(deftest one-evaluator-captures-parallel-attempts-independently
  (let [room (d/make-room {:id :capture-parallel :ctx (rctx/world) :store (memory/make)})
        check (evaluator (fn [{:keys [run-id]}] {:run-id run-id}))]
    (try
      (binding [spindel/*world* (:ctx room)]
        (let [results (result!
                       (launch! room
                                ;; owned by the room's runtime, never a root task a
                                ;; Run world's fork would inherit (F9)
                                (d/owned-task
                                 room
                                 #(spindel/task
                                   (spindel/await-all
                                    [(evaluation/evaluate room team :candidate (definition {}) check)
                                     (evaluation/evaluate room team :candidate (definition {}) check)])))))]
          (is (= 2 (count (set (map :run/id results)))))
          (doseq [result results]
            (is (= (:run/id result) (get-in result [:evidence :captured :run-id]))))))
      (finally
        (d/close-room! room)))))
