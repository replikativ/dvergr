(ns dvergr.benchmarks.repair-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.benchmarks.repair :as repair]))

(deftest a-mutating-repair-cannot-contaminate-the-next-candidate
  (let [rejected {:isolated? true :passed? false}
        accepted {:isolated? true :passed? true}]
    (doseq [mode [:fresh :reset :fork]]
      (is (= [rejected accepted] (:outcomes (repair/cohort! mode 2))) (name mode)))
    (is (= [rejected {:isolated? false :passed? false}]
           (:outcomes (repair/cohort! :fixture-only 2))))))
