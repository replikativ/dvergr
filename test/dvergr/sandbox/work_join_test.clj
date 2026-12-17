(ns dvergr.sandbox.work-join-test
  "A controller frees an item's slot when the item has physically ended, not
   when it was cancelled: a cancelled item's host work may still run (T14),
   and the next item must not run beside it."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [dvergr.sandbox.work :as work]
            [org.replikativ.spindel.core :as spindel]))

(deftest a-latest-item-starts-after-the-superseded-one-has-exited
  (let [room (d/make-room {:id (keyword (str "work-join-" (random-uuid))) :ctx (rctx/world) :store (memory/make)})
        log (atom [])
        a-entered (promise)
        ;; A's host work ignores the interrupt its cancel sends
        work-fn (fn [v]
                  (swap! log conj [:start v])
                  (spindel/task
                   (host/uninterrupted
                    (when (= v :a)
                      (deliver a-entered true)
                      (Thread/sleep 500))
                    (swap! log conj [:exit v]))))]
    (try
      (let [c (work/create! (:id room) (:incarnation room) (:ctx room) {} :latest {} work-fn)]
        (spindel/with-world (:ctx room)
          (work/submit! c :a)
          (is (true? (deref a-entered 5000 false)))
          (work/submit! c :b)
          (work/close! c)
          (is (true? (spindel/await-joined (work/completion c) 10000 false))))
        (is (= [[:start :a] [:exit :a] [:start :b] [:exit :b]] @log))
        (is (= {:work/completed 1 :work/cancelled 1 :terminal? true}
               (select-keys (work/snapshot c) [:work/completed :work/cancelled :terminal?]))))
      (finally (d/close-room! room)))))

(deftest a-returned-computation-fails-without-demanding-its-host-work
  (let [room (d/make-room {:id (keyword (str "work-join-" (random-uuid))) :ctx (rctx/world) :store (memory/make)})
        called? (atom false)
        work-fn (fn [value]
                  (if (= value :computation)
                    (spindel/blocking #(reset! called? true))
                    value))]
    (try
      (let [c (work/create! (:id room) (:incarnation room) (:ctx room) {} :latest {} work-fn)]
        (spindel/with-world (:ctx room)
          (work/submit! c :computation)
          (work/close! c)
          (is (true? (spindel/await-joined (work/completion c) 10000 false))))
        (is (false? @called?))
        (is (= {:work/completed 0 :work/failed 1 :terminal? true}
               (select-keys (work/snapshot c) [:work/completed :work/failed :terminal?]))))
      (finally (d/close-room! room)))))

(deftest a-borrowed-task-fails-the-item-without-cancelling-the-task
  (let [room (d/make-room {:id (keyword (str "work-join-" (random-uuid))) :ctx (rctx/world) :store (memory/make)})]
    (try
      (spindel/with-world (:ctx room)
        (let [gate (spindel/deferred)
              borrowed (spindel/task (spindel/await gate))
              c (work/create! (:id room) (:incarnation room) (:ctx room) {} :serial {} (constantly borrowed))]
          (work/submit! c :job)
          (work/close! c)
          (is (true? (spindel/await-joined (work/completion c) 5000 false)))
          (is (= {:work/completed 0 :work/failed 1 :terminal? true}
                 (select-keys (work/snapshot c) [:work/completed :work/failed :terminal?])))
          (spindel/deliver! gate :borrowed-result)
          (is (= :borrowed-result (spindel/value borrowed 5000 ::timeout)))))
      (finally (d/close-room! room)))))

(deftest a-full-ingress-still-admits-completion-close-and-cancel
  (let [room (d/make-room {:id :full-ingress :ctx (rctx/world) :store (memory/make)})]
    (try
      (doseq [cancel? [false true]]
        (let [ran (atom [])
              c (work/create! (:id room) (:incarnation room) (:ctx room) {} :serial
                              {:ingress-capacity 2} #(swap! ran conj %))]
          (spindel/host-call!
           (:ctx room)
           (fn []
             (is (= :a (work/submit! c :a 1)))
             (is (= :b (work/submit! c :b 2)))
             (is (nil? (work/submit! c :overflow 3)))
             (work/close! c)
             (when cancel? (dotimes [_ 20] (work/cancel! c)))
             (is (nil? (work/submit! c :closed 4)))))
          (is (true? (spindel/await-joined (work/completion c) 5000 false)))
          (is (zero? (:work/queued (work/snapshot c))))
          (when-not cancel? (is (= [1 2] @ran)))))
      (finally (d/close-room! room)))))

(deftest cancellation-after-ingress-retirement-still-joins-the-controller
  (let [world (rctx/world)
        room (d/make-room {:id (keyword (str "retired-ingress-" (random-uuid)))
                           :ctx world :store (memory/make)})]
    (try
      (let [c (work/create! (:id room) (:incarnation room) world {} :serial {} identity)]
        (work/close! c)
        (spindel/release-world! world)
        (is (true? (spindel/await-complete world 10000 false)))
        (is (nil? (work/cancel! c)))
        (is (true? (spindel/await-joined (work/completion c) 5000 false))))
      (finally (d/close-room! room)))))

(deftest processor-joins-can-arrive-after-world-release
  (let [world (rctx/world)
        ingress (spindel/mailbox world {:capacity 1})]
    (spindel/release-world! world)
    (is (true? (spindel/await-complete world 5000 false)))
    (is (nil? (#'work/notify-joined! ingress)))
    (with-redefs [spindel/post! (fn [_ _] (throw (ex-info "unexpected failure" {:type ::unexpected})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unexpected failure"
                            (#'work/notify-joined! ingress))))))

(deftest correlation-ids-do-not-own-parallel-slots
  (let [room (d/make-room {:id :parallel-slots :ctx (rctx/world) :store (memory/make)})
        started (promise)
        seen (atom #{})]
    (try
      (spindel/with-world (:ctx room)
        (let [gate (spindel/deferred)
              c (work/create! (:id room) (:incarnation room) (:ctx room) {} :parallel
                              {:concurrency 2 :capacity 2}
                              (fn [v]
                                (when (= 2 (count (swap! seen conj v))) (deliver started true))
                                (spindel/task (spindel/await gate))))]
          (is (= :same (work/submit! c :same 1)))
          (is (= :same (work/submit! c :same 2)))
          (is (true? (deref started 5000 false)))
          (is (= 2 (:work/active (work/snapshot c))))
          (is (= :same (work/submit! c :same 3)))
          (is (= :same (work/submit! c :same 4)))
          (is (nil? (work/submit! c :same 5)))
          (work/close! c)
          (is (= #{1 2} @seen))
          (spindel/deliver! gate true)
          (is (true? (spindel/await-joined (work/completion c) 5000 false)))
          (is (= 4 (:work/completed (work/snapshot c))))))
      (finally (d/close-room! room)))))

(deftest room-limits-apply-before-processor-admission
  (let [room (d/make-room {:id :work-limits :ctx (rctx/world) :store (memory/make)})
        create #(work/create! (:id room) (:incarnation room) (:ctx room) {} % {:capacity 0} identity)]
    (try
      (is (= ::work/invalid-options
             (try (create :unknown)
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
      (doseq [strategy [:parallel :serial :busy :latest]]
        (let [c (create strategy)]
          (is (nil? (work/submit! c :refused)))
          (work/close! c)
          (is (true? (spindel/await-joined (work/completion c) 5000 false)))
          (is (zero? (:work/completed (work/snapshot c))))))
      (finally (d/close-room! room)))))

(deftest cancel-can-interrupt-a-drain
  (let [room (d/make-room {:id :cancel-drain :ctx (rctx/world) :store (memory/make)})
        started (promise)]
    (try
      (let [c (work/create! (:id room) (:incarnation room) (:ctx room) {} :serial {}
                            (fn [_] (spindel/task (deliver started true) (spindel/sleep 60000))))]
        (work/submit! c :active)
        (is (true? (deref started 5000 false)))
        (work/submit! c :waiting)
        (work/close! c)
        (is (= :closing (:phase (work/snapshot c))))
        (work/cancel! c)
        (is (true? (spindel/await-joined (work/completion c) 5000 false)))
        (is (= [:terminal 1 1 0 0]
               ((juxt :phase :work/cancelled :work/dropped :work/queued :work/active)
                (work/snapshot c)))))
      (finally (d/close-room! room)))))
