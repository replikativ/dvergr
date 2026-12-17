(ns dvergr.test-report-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.test-report :as report]))

(deftest pending-is-distinct-from-success-and-cannot-hide-failures
  (let [cases (for [[name outcome] [["pass" nil] ["pending" nil] ["failed" :failure] ["error" :error]]]
                {:tag :testcase :attrs {:name name :time "0.1"}
                 :content (when outcome [{:tag outcome}])})
        reasons {"pending" "missing dataset" "failed" "partial" "error" "partial"}
        suite (#'report/mark-skipped reasons {:tag :testsuite :content cases})]
    (is (= 1 (get-in suite [:attrs :skipped])))
    (is (= [nil :skipped :failure :error] (map #(-> % :content first :tag) (:content suite))))
    (is (= "missing dataset" (-> suite :content second :content first :attrs :message)))
    (is (= (map :attrs cases) (map :attrs (:content suite))))))
