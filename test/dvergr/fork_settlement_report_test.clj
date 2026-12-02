(ns dvergr.fork-settlement-report-test
  "A fork's settlement says what it acknowledged (`d/settlement-report`):
   its decision, its runtime's close, its stores' cleanup and its hook. A
   close that left work open neither releases the world nor lets the layer
   clean the stores under that work; it has a recovery owner
   (`d/resume-settlement-closes!`, the parent's close) and is never reported
   as a finished settlement."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.world :as world]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.preparation :as preparation]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.yggdrasil :as ygg])
  (:import [java.util.concurrent CountDownLatch]))

(defn- uninterruptible-host-operation!
  "A host operation on `room` that ignores interruption until `gate` opens;
   returns its future once it runs."
  [room ^CountDownLatch gate]
  (let [entered (promise)
        op (future (preparation/with-host-operation!
                     room (fn [_]
                            (deliver entered true)
                            (loop [] (when-not (try (.await gate) true (catch InterruptedException _ false)) (recur)))
                            :exited)))]
    (is (true? (deref entered 5000 false)))
    op))

(deftest a-discard-under-live-host-work-reports-it-and-is-resumed
  (let [parent (d/make-room {:id (keyword (str "settle-report-" (random-uuid))) :ctx (rctx/world)})
        fork (d/fork-room parent {:isolation :ctx :clone-participants? false})
        gate (CountDownLatch. 1)]
    (try
      (let [op (uninterruptible-host-operation! fork gate)
            {:keys [outcome settlement]} (with-redefs [d/default-close-deadline-ms 300]
                                           (d/discard-outcome fork))]
        (testing "the decision stands; the teardown is reported outstanding"
          (is (= :discarded outcome))
          (is (= :discarded (:decision settlement)))
          (is (false? (:complete? settlement)))
          (is (map? (:runtime settlement)))
          (is (= :pending (:cleanup settlement)) "no store is cleaned under the live work")
          (is (not (spindel/complete? (:ctx fork))) "its world is not released under it"))
        (testing "the parent's close does not end the parent's world under it"
          (let [r (d/close-room! parent {:deadline-ms 300})]
            (is (= :stuck (:status r)))
            (is (contains? (:open r) :settlement-closes))))
        (.countDown gate)
        (is (= :exited (deref op 5000 ::timeout)))
        (testing "resumed: the world ends, the layer cleans, the hook runs again"
          (is (= {} (d/resume-settlement-closes! (:id parent) 5000)))
          (is (true? (spindel/await-complete (:ctx fork) 5000 false)))
          (let [report (d/settlement-report fork)]
            (is (true? (:complete? report)) (pr-str report))
            (is (= :done (:cleanup (ygg/status (d/fork-handle fork))))))))
      (finally
        (.countDown gate)
        (d/close-room! parent)))))

(deftest a-review-worlds-stuck-close-is-reported
  (let [parent (d/make-room {:id (keyword (str "settle-review-" (random-uuid))) :ctx (rctx/world)})
        rw (world/open! parent (random-uuid) :review)
        gate (CountDownLatch. 1)]
    (try
      (let [op (uninterruptible-host-operation! (:work rw) gate)
            r (with-redefs [d/default-close-deadline-ms 300] (world/settle! rw :completed))]
        (is (= :review (:status r)))
        (is (= :stuck (get-in r [:report :runtime :status])) (pr-str r))
        (.countDown gate)
        (is (= :exited (deref op 5000 ::timeout)))
        (is (nil? (d/close-room! (:work rw) {:deadline-ms 5000})) "a later close resumes it"))
      (finally
        (.countDown gate)
        (d/discard (:work rw))
        (d/close-room! parent)))))
