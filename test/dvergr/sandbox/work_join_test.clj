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
            [org.replikativ.spindel.combinators :as comb]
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
        (binding [spindel/*world* (:ctx room)]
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
                    (comb/blocking #(reset! called? true))
                    value))]
    (try
      (let [c (work/create! (:id room) (:incarnation room) (:ctx room) {} :latest {} work-fn)]
        (binding [spindel/*world* (:ctx room)]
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
      (binding [spindel/*world* (:ctx room)]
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
