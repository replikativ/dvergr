(ns dvergr.agent.run-world-test
  "Runs in their worlds (port step 5d): a Run's work is one task in its Run
   world's runtime; its deadline is one race in that task (K5); cancelling the
   Run cancels the task and the Run ends once it joined (K1, R2, R9); its
   world is settled after the join; a `:review` world is closed and stays
   unsettled and reviewable (F11)."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.world :as world]
            [dvergr.discourse :as d]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- room [] (d/make-room {:id (keyword (str "run-world-" (random-uuid))) :ctx (rctx/world) :store (memory/make)}))

(def ^:private team
  (-> (roster/make-roster {:id :run-world/team})
      (roster/make-agent {:id :slow :program {:kind :scripted :delay-ms 10000 :reply "late"}})
      (roster/make-agent {:id :quick :program {:kind :scripted :reply "done"}})))

(def ^:private interrupted (atom 0))

(defn- blocking-protocol
  "A protocol whose host work ignores interrupts (counting them in
   `interrupted`) until `release` counts down; `exited` counts down once it
   returned."
  [entered release exited]
  (evaluation/make-protocol
   {:id :run-world/blocking
    :run (fn [_]
           (.countDown ^CountDownLatch entered)
           (try (loop []
                  (when-not (try (.await ^CountDownLatch release) true
                                 (catch InterruptedException _ (swap! interrupted inc) false))
                    (recur)))
                {:released true}
                (finally (.countDown ^CountDownLatch exited))))}))

(deftest a-runs-deadline-is-one-race-in-its-task
  (let [r (room)]
    (try
      (binding [spindel/*world* (:ctx r)]
        (let [started (System/nanoTime)
              h (program/hire-prepared-in! r r team :slow {:task :t :settlement :discard} nil nil
                                           {:deadline-nanos (+ started 300000000)})
              result (deref h 5000 ::timeout)]
          (is (= :cancelled (:run/status result)))
          (is (= :deadline (:run/reason (program/observe r h))))
          (is (< (/ (- (System/nanoTime) started) 1e6) 3000) "the deadline, not the program's 10 s delay, ended it")
          (is (empty? (run/active-runs (:id r))))))
      (finally (d/close-room! r)))))

(deftest cancelling-a-run-cancels-its-task-and-ends-it-after-the-join
  (let [r (room) entered (CountDownLatch. 1) release (CountDownLatch. 1) exited (CountDownLatch. 1)
        protocol (blocking-protocol entered release exited)]
    (try
      (binding [spindel/*world* (:ctx r)]
        (let [h (program/hire-prepared-in! r r team :quick {:task :t :settlement :discard} nil protocol)]
          (is (.await entered 5000 TimeUnit/MILLISECONDS))
          (reset! interrupted 0)
          (is (true? (program/cancel! h)))
          (is (loop [n 0] (or (pos? @interrupted) (when (< n 200) (Thread/sleep 10) (recur (inc n)))))
              "the cancel stops the Run's task: its host work is interrupted (K1)")
          (testing "the request is recorded; the Run is not terminal while its work runs (R2)"
            (is (= ::pending (deref h 300 ::pending)))
            (is (= :cancelling (:run/status (first (filter #(= (program/run-id h) (:run/id %))
                                                           (run/active-runs (:id r))))))))
          (.countDown release)
          (let [result (deref h 5000 ::timeout)]
            (is (= 0 (.getCount exited)) "the work exited before the Run ended (K3)")
            (is (= :cancelled (:run/status result)))
            (is (= :cancel-requested (:run/reason (program/observe r h)))))))
      (finally (.countDown release) (d/close-room! r)))))

(deftest a-run-world-is-settled-after-its-task-joined
  (let [r (room) entered (CountDownLatch. 1) release (CountDownLatch. 1) exited (CountDownLatch. 1)
        protocol (blocking-protocol entered release exited)
        at-settle (atom [])
        settle world/settle!]
    (try
      (with-redefs [world/settle! (fn [w status] (swap! at-settle conj (.getCount exited)) (settle w status))]
        (binding [spindel/*world* (:ctx r)]
          (let [h (program/hire-prepared-in! r r team :quick {:task :t :settlement :automatic} nil protocol)]
            (is (.await entered 5000 TimeUnit/MILLISECONDS))
            (is (= [] @at-settle) "no settlement while the work runs")
            (.countDown release)
            (is (= :merged (:run/settlement-status (deref h 5000 ::timeout))))
            (is (= [0] @at-settle) "settled once, after the work exited"))))
      (finally (.countDown release) (d/close-room! r)))))

(deftest a-review-run-world-is-closed-and-stays-open
  (let [r (room)]
    (try
      (binding [spindel/*world* (:ctx r)]
        (let [h (program/hire! r team :quick {:task :t :settlement :review})
              result (deref h 5000 ::timeout)
              fork (registry/lookup (:run/world result))]
          (is (= :review (:run/settlement-status result)))
          (is (some? fork) "it stays registered and reviewable")
          (is (= :open (d/fork-status fork)) "unsettled")
          (is (d/room-closed? fork) "its runtime ended with the Run")
          (is (spindel/complete? (:ctx fork)))
          (is (:ok? (forks/merge! fork)) "and it settles later")
          (is (= :merged (:run/settlement-status (program/observe r h))))))
      (finally (d/close-room! r)))))
