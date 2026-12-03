(ns dvergr.jobs-test
  "A job is a durable Run of its room: its status is the Run's, cancelling it
   settles the Run, and the Runs its work starts are its children. Its work is
   a task in the room's world owned by the job (spec-v2 J1, J2)."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.jobs :as jobs]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.room-scope :as room-scope]
            [org.replikativ.spindel.core :as spindel]))

(defmacro ^:private with-room [[sym id] & body]
  `(let [~sym (d/make-room {:id ~id :ctx (rctx/world) :store (memory/make)})]
     (try
       (rreg/register! ~sym)
       ~@body
       (finally
         (is (nil? (d/close-room! ~sym)) "the room closed: nothing it ran is live")))))

(defn- blocking-work
  "Job work: a task of the job that yields `(f)`, host work run off the world
   (`host/blocking`), or throws what it threw."
  [f]
  (fn [_] (spindel/task (host/blocking (f)))))

(defn- gated-work
  "Job work: a task of the job that waits for `gate` (a deferred) and
   returns `value`."
  [gate value]
  (fn [_] (spindel/task (spindel/await gate) value)))

(deftest a-job-is-a-run-of-its-room
  (with-room [room :jobs-run]
    (let [job (jobs/start! room {:kind :workflow}
                           (blocking-work #(do (Thread/sleep 200) 42)))]
      (is (= :running (:status job)))
      (is (= :running (:status (jobs/status (:id job)))) "no wait: answers at once")
      (let [done (jobs/status (:id job) 5000)]
        (is (= :completed (:status done)))
        (is (inst? (:finished-at done))))
      (is (= :completed (:run/status (run/run room (:id job))))
          "the status is the durable Run's")
      (is (some #(= (:id job) (:id %)) (jobs/jobs room))))))

(deftest explicit-room-await-preserves-work-and-requires-settlement
  (with-room [room :jobs-explicit-await]
    (let [gate (spindel/deferred (:ctx room))
          job (jobs/start! room {:kind :experiment} (gated-work gate :done))
          id (:id job)
          deadline #(+ (System/nanoTime) (* 1000000 %))]
      (is (= :running (:status (jobs/status-in room id))))
      (is (= ::jobs/worker-required
             ((ns-resolve 'dvergr.agent.run 'call-with-run-lock)
              (:id room) id
              #(try (jobs/await-in! room id (deadline 100)) nil
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
      (is (not (contains? (jobs/status-in room id) :room-value)))
      (is (= ::jobs/foreign-owner
             (try (jobs/await-in! (assoc room :replacement true) id (deadline 100)) nil
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
          "matching Room id does not replace the original live owner")
      (is (= ::jobs/await-deadline
             (try (jobs/await-in! room id (deadline 5)) nil
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
      (is (false? (boolean (run/cancel-requested? id))) "observation expiry never cancels work")
      (is (= :running (:status (jobs/status-in room id))))
      (is (= ::jobs/worker-required
             (spindel/value (binding [spindel/*world* (:ctx room)]
                              (spindel/task (try (jobs/await-in! room id (deadline 100)) nil
                                                 (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
                            5000 ::timeout))
          "a body never waits on a job")
      (with-room [other :jobs-explicit-other]
        (is (= ::jobs/foreign-owner
               (try (jobs/await-in! other id (deadline 100)) nil
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
      (spindel/deliver! gate true)
      (is (= {:status :completed :settled? true}
             (select-keys (jobs/await-in! room id (deadline 5000)) [:status :settled?])))
      (is (:settled? (jobs/await-in! room id (deadline 5000))) "repeat observation uses durable witnesses")
      (is (= ::jobs/await-deadline
             (try (jobs/await-in! room id (dec (System/nanoTime))) nil
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
          "even a completed result cannot revive an expired owning execution")
      (is (nil? (jobs/status-in room (random-uuid)))))))

(deftest explicit-room-await-does-not-hide-held-adapter-cleanup
  (with-room [room :jobs-await-held]
    (let [fail? (atom true)
          job (jobs/start! room {:kind :experiment} (fn [_] (spindel/task :done))
                           :settled (fn [& _] (when @fail? (throw (ex-info "hold adapter" {})))))
          id (:id job)
          deadline #(+ (System/nanoTime) 5000000000)]
      (try
        (is (= ::jobs/cleanup-held
               (try (jobs/await-in! room id (deadline)) nil
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
        (is (false? (:settled? (jobs/status-in room id))))
        (is (some #(= id (:run/id %)) (run/active-runs (:id room))))
        (finally
          (reset! fail? false)
          (when-let [state (jobs/recovery-state id)] (jobs/recover! id state :retry))))
      (is (:settled? (jobs/await-in! room id (deadline)))))))

(deftest explicit-room-await-interruption-does-not-release-the-job
  (with-room [room :jobs-await-interruption]
    (let [gate (spindel/deferred (:ctx room))
          job (jobs/start! room {:kind :experiment} (gated-work gate :done))
          entered (promise) observed (promise)
          worker (Thread. ^Runnable
                  (fn []
                    (deliver entered true)
                    (try
                      (jobs/await-in! room (:id job) (+ (System/nanoTime) 5000000000))
                      (deliver observed :unexpected-completion)
                      (catch InterruptedException _ (deliver observed :interrupted))
                      (catch Throwable t (deliver observed t)))))]
      (try
        (.start worker)
        (is (= true (deref entered 1000 ::timeout)))
        (.interrupt worker)
        (.join worker 1000)
        (is (= :interrupted (deref observed 1000 ::timeout)))
        (is (not (.isAlive worker)))
        (is (= :running (:status (jobs/status-in room (:id job)))))
        (is (false? (boolean (run/cancel-requested? (:id job)))))
        (finally
          (spindel/deliver! gate true)
          (jobs/await-in! room (:id job) (+ (System/nanoTime) 5000000000)))))))

(deftest a-failing-job-fails-its-run
  (with-room [room :jobs-fail]
    (let [job (jobs/start! room {:kind :workflow}
                           (blocking-work #(throw (ex-info "no budget left" {}))))
          done (jobs/status (:id job) 5000)]
      (is (= :failed (:status done)))
      (is (re-find #"no budget left" (:error done))))))

(deftest cancelling-a-job-settles-its-run-cancelled-after-its-work-joined
  (with-room [room :jobs-cancel]
    (let [running (atom 0)
          started (promise)
          job (jobs/start! room {:kind :workflow}
                           (blocking-work #(do (swap! running inc)
                                               (deliver started true)
                                               (try (Thread/sleep 60000) :late
                                                    (finally (swap! running dec))))))]
      (is (true? (deref started 5000 false)))
      (let [cancelled (jobs/cancel! (:id job))]
        (is (= :cancelled (:status cancelled)))
        (is (zero? @running) "the work had joined before the Run read cancelled (R2)"))
      (is (= :cancelled (:status (jobs/status (:id job)))))
      (is (= :cancelled (:status (jobs/cancel! (:id job)))) "cancelling again changes nothing")
      (is (nil? (jobs/status (random-uuid))))
      (is (nil? (jobs/cancel! (random-uuid)))))))

(deftest the-work-is-a-task-of-the-job-in-the-rooms-world
  ;; J2: what the work starts is the job task's child, so cancelling the job
  ;; stops it, and the room's world owns the job
  (with-room [room :jobs-owned]
    (let [inner (promise) exited (promise)
          job (jobs/start! room {:kind :workflow}
                           (fn [_]
                             (spindel/task
                              ;; a grandchild: started by the work, not awaited by it
                              (spindel/task
                               (let [in-room? (identical? (:ctx room) (spindel/current-world))]
                                 (host/blocking
                                  (deliver inner in-room?)
                                  (try (Thread/sleep 60000)
                                       (finally (deliver exited true))))))
                              (spindel/await (spindel/deferred (:ctx room))))))]
      (is (true? (deref inner 5000 ::timeout)) "the work runs in the admitting room's world")
      (is (= :cancelled (:status (jobs/cancel! (:id job)))))
      (is (true? (deref exited 0 false)) "the work's own child had exited before the job ended"))))

(deftest the-jobs-owner-exists-before-its-work-runs
  ;; The work gets its job's id (a HOST :admit! hook does too) and may
  ;; observe the job: its owner is registered before the work can run, never
  ;; read as :missing (lost) while the work runs. Forced order: the host
  ;; returns from spawning the work only once the work has observed its job.
  (with-room [room :jobs-owner-first]
    (let [observed (promise)
          host-thread (Thread/currentThread)
          spawn! room-scope/spawn!
          job (with-redefs [room-scope/spawn!
                            (fn [& args]
                              (let [h (apply spawn! args)]
                                (when (identical? host-thread (Thread/currentThread))
                                  (deref observed 10000 nil))
                                h))]
                (jobs/start! room {:kind :workflow}
                             (fn [id]
                               (spindel/task
                                (host/blocking
                                 (deliver observed (:owner-state (jobs/observe-settlement room id))))
                                :done))))]
      (is (= :live (deref observed 10000 ::timeout)))
      (is (= :completed (:status (jobs/status (:id job) 5000)))))))

(defn- finished-failed? [room id]
  (let [o (jobs/observe-settlement room id)]
    (and (= :failed (:run/status (run/run room id)))
         (= :missing (:owner-state o))
         (= :absent (:execution-lease o)))))

(deftest a-failed-spawn-finishes-the-job-failed
  ;; the durable Run exists before the work is spawned: a spawn that throws
  ;; finishes the job `:failed` before the throw reaches the caller
  (with-room [room :jobs-spawn-fails]
    (let [id (random-uuid)]
      (with-redefs [room-scope/spawn! (fn [& _] (throw (ex-info "injected spawn failure" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"injected spawn failure"
                              (jobs/start! room {:kind :workflow :id id} (blocking-work (constantly 1))))))
      (is (finished-failed? room id) (pr-str (jobs/observe-settlement room id))))))

(deftest a-failed-ownership-stops-the-work-and-finishes-the-job-failed
  ;; the work runs, but nothing would finish the job from its join: the task
  ;; is cancelled and the job finishes `:failed`; its owner does not stay
  (doseq [[label redefs]
          [[:run-own (fn [_spawned] {#'run/own! (fn [& _] (throw (ex-info "injected wiring failure" {})))})]
           [:on-joined (fn [spawned]
                         (let [on-joined spindel/on-joined]
                           {#'spindel/on-joined (fn [h f] (if (identical? h @spawned)
                                                            (throw (ex-info "injected wiring failure" {}))
                                                            (on-joined h f)))}))]]]
    (testing label
      (with-room [room (keyword (str "jobs-wiring-fails-" (name label)))]
        (let [id (random-uuid)
              gate (spindel/deferred (:ctx room))
              spawned (atom nil)
              spawn! room-scope/spawn!]
          (with-redefs-fn (merge {#'room-scope/spawn! (fn [& args] (reset! spawned (apply spawn! args)))}
                                 (redefs spawned))
            #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"injected wiring failure"
                                   (jobs/start! room {:kind :workflow :id id} (gated-work gate :never)))))
          (is (finished-failed? room id) (pr-str (jobs/observe-settlement room id)))
          (is (= ::stopped (try (spindel/value @spawned 5000 ::timeout) (catch Throwable _ ::stopped)))
              "the work was cancelled"))))))

(deftest the-runs-a-job-starts-are-its-children
  (with-room [room :jobs-tree]
    (let [child (promise)
          job (jobs/start! room {:kind :experiment}
                           (fn [job-id]
                             (spindel/task
                              (let [c (host/blocking
                                       (run/start! room :worker (random-uuid) nil
                                                   {:kind :agent-task :parent job-id}))]
                                (deliver child c)
                                (host/blocking (run/finish! (:run/id c) :completed))
                                :done))))]
      (is (= :completed (:status (jobs/status (:id job) 5000))))
      (let [tree (run/runs room {:root-run-id (:id job)})]
        (is (= #{(:id job) (:run/id @child)} (set (map :run/id tree))))
        (is (= (:id job) (:run/parent (first (filter #(= (:run/id @child) (:run/id %)) tree)))))))))

(deftest physical-finish-boundary-precedes-durable-terminality
  (with-room [room :jobs-physical-boundary]
    (let [entered (promise) release (promise)
          job (jobs/start! room {:kind :experiment}
                           (fn [_] (spindel/task :done))
                           :before-finish (fn [id status value]
                                            (deliver entered [id status value]) @release))]
      (try
        (is (= [(:id job) :completed :done] (deref entered 5000 ::timeout)))
        (is (= :running (:status (jobs/status (:id job)))))
        (is (false? (:settled? (jobs/status (:id job)))))
        (finally (deliver release true)))
      (is (= :completed (:status (jobs/status (:id job) 5000)))))))

(deftest physical-finish-boundary-also-runs-on-construction-failure
  (with-room [room :jobs-construction-boundary]
    (let [called (atom [])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"construction"
                            (jobs/start! room {:kind :experiment}
                                         (fn [_] (throw (ex-info "construction" {})))
                                         :before-finish (fn [id status _] (swap! called conj [id status])))))
      (is (= 1 (count @called)))
      (is (= :failed (second (first @called))))
      (is (empty? (run/active-runs (:id room)))))))

(deftest waiting-is-capped
  (with-room [room :jobs-wait]
    (let [job (jobs/start! room {:kind :workflow}
                           (blocking-work #(do (Thread/sleep 60000) :never)))
          t0 (System/currentTimeMillis)]
      (with-redefs [jobs/max-wait-ms 300]
        (is (= :running (:status (jobs/status (:id job) 100000)))))
      (is (< (- (System/currentTimeMillis) t0) 5000))
      (jobs/cancel! (:id job)))))

(deftest a-waiter-is-released-once-the-job-has-settled
  ;; a host closes the job's stores once it is settled: `settled` (a
  ;; benchmark archiving its fixture room) must be done by then
  (with-room [room :jobs-settled]
    (let [release (promise)
          settled (atom nil)
          job (jobs/start! room {:kind :workflow}
                           (blocking-work (constantly 42))
                           :settled (fn [status _] @release (reset! settled status)))]
      (testing "a short wait may see the Run over, but not settled"
        (let [st (loop [n 0]
                   (let [st (jobs/status (:id job) 100)]
                     (if (and (= :running (:status st)) (< n 100)) (recur (inc n)) st)))]
          (is (= :completed (:status st)))
          (is (false? (:settled? st)))))
      (deliver release true)
      (testing "a waiter returns once it has settled"
        (let [st (jobs/status (:id job) 5000)]
          (is (true? (:settled? st)))
          (is (= :completed @settled)))))))

(deftest closing-the-room-cancels-a-running-job
  ;; the room's close cancels the job's Run and joins its task with the world
  (let [room (d/make-room {:id :jobs-room-close :ctx (rctx/world) :store (memory/make)})
        running (atom 0) started (promise)
        job (jobs/start! room {:kind :workflow}
                         (blocking-work #(do (swap! running inc) (deliver started true)
                                             (try (Thread/sleep 60000) (finally (swap! running dec))))))]
    (is (true? (deref started 5000 false)))
    (is (nil? (d/close-room! room {:deadline-ms 10000})))
    (is (zero? @running))
    (is (true? (spindel/complete? (:ctx room))))
    (is (= :cancelled (:run/status (run/run room (:id job)))))
    (is (nil? (jobs/status (:id job))) "a closed room's jobs are no longer found by id")))
