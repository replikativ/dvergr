(ns dvergr.formal.agent.trajectory-report-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.formal.agent.trajectory-report :as report]))

(defn- recording []
  (let [[parent left right prefix-receipt left-receipt right-receipt checkpoint-id]
        (repeatedly 7 random-uuid)
        checkpoint {"workspace" {:commit checkpoint-id}}
        action {:stage :exact :parent-run parent :parent-receipt prefix-receipt
                :checkpoint checkpoint :base "original"}
        branch (fn [run-id receipt-id source strategy]
                 {:run-id run-id :receipt-id receipt-id
                  :action (assoc action :strategy strategy :source source)
                  :evidence {:before "original" :after source}})
        branches [(branch left left-receipt "first edit" :first)
                  (branch right right-receipt "second edit" :second)]]
    {:method :enumerate :prefix-evaluations 1 :foerster-branches 2
     :attempt-ids #{parent left right} :shared-checkpoint checkpoint
     :prefix {:run-id parent :receipt-id prefix-receipt :attempt/content-id prefix-receipt
              :evidence {:base "original"}}
     :branches branches
     :candidate-attempts (mapv (fn [{:keys [run-id receipt-id evidence action]}]
                                 {:run-id run-id :attempt/content-id receipt-id
                                  :evidence evidence :action (dissoc action :source)
                                  :caused-by #{parent}})
                               branches)}))

(defn- failed-check [recording]
  (try
    (report/validate! recording)
    (catch clojure.lang.ExceptionInfo e (:check (ex-data e)))))

(deftest compare-enumeration-with-model
  (let [recording (recording)
        prefix-receipt (get-in recording [:prefix :receipt-id])
        child-receipts (map :receipt-id (:branches recording))]
    (testing "a captured read in both children and one occurrence of each certified receipt"
      (is (= (zipmap (cons prefix-receipt child-receipts) (repeat 1))
             (:receipt-counts (report/validate! recording)))))
    (testing "the persisted Run link must corroborate reported parentage"
      (is (= :causal-link
             (failed-check (assoc-in recording [:candidate-attempts 0 :caused-by] #{(random-uuid)}))))
      (is (= :causal-link
             (failed-check (update-in recording [:candidate-attempts 0] dissoc :caused-by)))))
    (testing "a child observing a different before-value fails even when both records agree"
      (is (= :capture-mismatch
             (failed-check (-> recording
                               (assoc-in [:branches 0 :evidence :before] "other base")
                               (assoc-in [:candidate-attempts 0 :evidence :before] "other base"))))))
    (testing "both records identify the certified receipt"
      (is (= :receipt-evidence
             (failed-check (update-in recording [:candidate-attempts 0] dissoc :attempt/content-id)))))
    (testing "reusing the prefix receipt in a child accounts for it twice"
      (is (= :receipt-counts
             (failed-check (-> recording
                               (assoc-in [:branches 0 :receipt-id] prefix-receipt)
                               (assoc-in [:candidate-attempts 0 :attempt/content-id] prefix-receipt))))))))
