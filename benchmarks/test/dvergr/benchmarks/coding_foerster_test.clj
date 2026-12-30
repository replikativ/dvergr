(ns dvergr.benchmarks.coding-foerster-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.benchmarks.coding-foerster :as benchmark]))

(deftest finite-search-reuses-one-observed-dirty-worktree
  (let [requests (atom [])
        report (benchmark/run! (fn [request]
                                 (swap! requests conj request)
                                 (benchmark/scripted-proposer request)))
        {:keys [prefix branches shared-checkpoint candidate-attempts]} report]
    (is (= 1 (:prefix-evaluations report)))
    (is (= 2 (:foerster-branches report) (count @requests)))
    (is (= 3 (count (:attempt-ids report))))
    (is (= [0.0 1.0] (mapv :reward branches)))
    (is (= [(/ 1.0 3) (/ 2.0 3)] (mapv :posterior-weight branches)))
    (is (every? #(= {:base "(+ fee n)" :example 4} (:observation %)) @requests))
    (doseq [branch branches]
      (let [persisted (first (filter #(= (:run-id branch) (:run-id %)) candidate-attempts))]
        (is (= #{(:run-id prefix)} (:caused-by persisted)))
        (is (= (:receipt-id branch) (:attempt/content-id persisted)))
        (is (= (:receipt-id prefix) (get-in branch [:action :parent-receipt])))
        (is (= shared-checkpoint (get-in branch [:action :checkpoint])))
        (is (= (get-in prefix [:evidence :base]) (get-in branch [:evidence :before])))))
    (is (= 0 (get-in report [:proposal-usage :model-calls])))
    (is (every? true? (vals (:cleanup report))))))

(deftest smc-resamples-visible-evidence-and-extends-selected-checkpoints
  (let [requests (atom [])
        report (benchmark/run!
                (fn [request]
                  (swap! requests conj request)
                  (assoc (benchmark/scripted-proposer request)
                         :usage {:model-calls 1 :input-tokens 5 :output-tokens 2 :cost-microusd 1}))
                :smc)
        {:keys [candidate-attempts branches]} report
        by-run (into {} (map (juxt :run-id identity)) candidate-attempts)
        [{:keys [resampled? ancestors]}] (:resampling report)]
    (is (= 1 (:prefix-evaluations report)))
    (is (= 4 (:foerster-branches report) (count branches)))
    (is (= 9 (count (:attempt-ids report))))
    (is (true? resampled?))
    (is (< (count (set ancestors)) 4))
    (is (= 8 (count @requests) (get-in report [:proposal-usage :model-calls])))
    (is (= 8 (get-in report [:proposal-usage :cost-microusd])))
    (is (= #{3 4} (into #{} (keep #(get-in % [:observation :visible-example :actual])) @requests)))
    (is (some #(< 1 %) (vals (frequencies (map #(get-in % [:action :parent-run]) branches)))))
    (doseq [{:keys [action run-id evidence reward]} branches]
      (let [parent (get by-run (:parent-run action))]
        (is (= #{(:run-id parent)} (:caused-by (get by-run run-id))))
        (is (= (:parent-receipt action) (:attempt/content-id parent)))
        (is (= (get-in parent [:evidence :after]) (:before evidence)))
        (is (= 1.0 reward))))
    (is (every? true? (vals (:cleanup report))))))

(deftest crossed-feedback-leaves-each-partial-repair-in-place
  (let [report (benchmark/run!
                (fn [request]
                  (benchmark/scripted-proposer
                   (if (= :final (:stage request))
                     (update-in request [:observation :visible-example :actual] {3 4, 4 3})
                     request)))
                :smc)]
    (is (= 4 (count (:branches report))))
    (doseq [{:keys [status reward evidence]} (:branches report)]
      (is (= :completed status))
      (is (string? (:before evidence)))
      (is (= (:before evidence) (:after evidence)))
      (is (= 0.0 reward)))
    (is (every? true? (vals (:cleanup report))))))

(deftest independent-baseline-keeps-all-four-lineages
  (let [report (benchmark/run! benchmark/scripted-proposer :independent)]
    (is (= 1 (:prefix-evaluations report)))
    (is (= 9 (count (:attempt-ids report))))
    (is (= [false] (mapv :resampled? (:resampling report))))
    (is (= 4 (count (set (map #(get-in % [:action :parent-run]) (:branches report))))))
    (is (every? true? (vals (:cleanup report))))))

(deftest invalid-edits-are-unscorable
  (doseq [source [nil "" "false" "nil" "0 42" "0 :dvergr.benchmarks.coding-foerster/eof 42" "(eval '(+ 1 2))" "(* 999999999999 n)"]]
    (testing (pr-str source)
      (is (nil? (#'benchmark/outcomes source [[0 2]]))))))

(deftest cleanup-continues-after-failures
  (doseq [work-fails? [true false]]
    (let [visited (atom [])
          primary (ex-info "experiment" {})
          first-cleanup (ex-info "first cleanup" {})
          last-cleanup (ex-info "last cleanup" {})
          error (try
                  (#'benchmark/with-cleanups
                   (fn [on-close!]
                     (on-close! #(do (swap! visited conj 1) (throw last-cleanup)))
                     (on-close! #(swap! visited conj 2))
                     (on-close! #(do (swap! visited conj 3) (throw first-cleanup)))
                     (when work-fails? (throw primary))))
                  nil
                  (catch Exception e e))]
      (is (= [3 2 1] @visited))
      (is (identical? (if work-fails? primary first-cleanup) error))
      (is (= (if work-fails? [first-cleanup last-cleanup] [last-cleanup])
             (vec (.getSuppressed error)))))))

(deftest interrupt-joins-the-proposer-before-returning
  (let [entered (promise)
        interrupted (promise)
        exited (promise)
        returned (promise)
        gate (java.util.concurrent.Semaphore. 0)
        worker (Thread.
                (fn []
                  (try
                    (benchmark/run!
                     (fn [request]
                       (deliver entered true)
                       (try (.acquire gate)
                            (catch InterruptedException _
                              (deliver interrupted true)
                              (.acquireUninterruptibly gate))
                            (finally (deliver exited true)))
                       (benchmark/scripted-proposer request)))
                    (deliver returned :completed)
                    (catch Throwable e (deliver returned e)))))]
    (.setDaemon worker true)
    (.start worker)
    (try
      (is (= true (deref entered 60000 :timeout)))
      (.interrupt worker)
      (is (= true (deref interrupted 10000 :timeout)))
      (is (false? (realized? returned)))
      (finally (.release gate 2)))
    (is (instance? InterruptedException (deref returned 60000 :timeout)))
    (is (realized? exited))))
