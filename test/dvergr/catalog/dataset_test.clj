(ns dvergr.catalog.dataset-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.experiment.comparison :as comparison]
            [dvergr.catalog.dataset :as dataset]))

(def bundle
  {:cases (sorted-map "a" {} "b" {} "c" {})
   :files {"benchmark.edn" (pr-str {:version 1 :splits {:development ["a" "b"] :held-out ["c"]}})
           "cases/c/gold.edn" "42"}})

(deftest partition-before-sampling
  (let [select #(dataset/selection bundle %)
        dev (select {:split "development"})
        held (select {:split :held-out :cases 100})]
    (is (= ["a" "b"] (:cases dev)))
    (is (= ["c"] (:cases held)))
    (is (= (get-in dev [:metadata :id]) (get-in held [:metadata :id])))
    (is (not= (:metadata dev)
              (:metadata (dataset/selection (assoc-in bundle [:files "cases/c/gold.edn"] "41")
                                            {:split "development"}))))
    (doseq [opts [{} {:split :validation} {:split :development :cases ["c"]}
                  {:split :held-out :cases ["c" "c"]} {:split :development :cases 0}]]
      (is (thrown? Exception (select opts))))
    (doseq [change [#(update % :cases dissoc "c") #(assoc-in % [:cases "extra"] {})
                    #(update-in % [:files "benchmark.edn"] str " {}")]]
      (is (thrown? Exception (dataset/selection (change bundle) {:split :development}))))))

(deftest plain-bundles
  (is (= {:cases [] :metadata nil} (dataset/selection {} {})))
  (is (= ["a"] (:cases (dataset/selection (dissoc bundle :files) {:cases ["a"]})))))

(deftest paired-evidence
  (let [data {:basis "fixed" :conditions {:steps 5} :dataset {:id "examples" :split "held-out"}
              :arms {:a {["one" 0] :x ["one" 1] :y}}}
        pair #(comparison/paired-cases data :a % :a)]
    (is (= 2 (count (pair data))))
    (is (nil? (comparison/require-complete! data ["one"] 2)))
    (is (thrown? Exception (comparison/require-complete! data ["one" "two"] 2)))
    (doseq [other [(assoc data :basis "changed") (dissoc data :conditions)
                   (assoc-in data [:dataset :split] "development")
                   (update-in data [:arms :a] dissoc ["one" 1])]]
      (is (thrown? Exception (pair other))))))
