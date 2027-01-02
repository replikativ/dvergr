(ns dvergr.tutorial-test
  "Run only explicitly marked, provider-free REPL blocks from the checkout."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.sandbox :as sandbox]))

(defn- examples [file]
  (mapv second (re-seq #"(?s)<!-- test:repl -->\s*```clojure\n(.*?)\n```" (slurp file))))

(defn- run-page [file]
  (let [n (gensym "tutorial-")]
    (try
      (binding [*ns* (create-ns n)]
        (clojure.core/refer 'clojure.core)
        (mapv load-string (examples file)))
      (finally (remove-ns n)))))

(deftest review-at-the-repl
  (testing "A custom participant and an echo reply in the requested order"
    (is (= [["Ready" "echo: Draft A"] ["Ready"]] (run-page "README.md"))))
  (testing "Assignments survive preference changes"
    (let [[reviews _ assignments echo :as results] (run-page "doc/getting-started.md")]
      (is (= 4 (count results)))
      (is (= ["Ready" "Please finish the TODO"] reviews))
      (is (= [[:first "Draft A"] [:second "Draft B"] {:a :first :b :second}] assignments))
      (is (= "echo: Count TODOs in 'TODO intro. TODO conclusion.'" echo))))
  (testing "Thread projection, topic subscription, a fork and a hypothetical reply"
    (is (= [["Compare the pricing options" "Include self-hosting"] :coder "echo: Draft C"
            ["echo: What if?" 0]]
           (run-page "doc/programming-model.md")))))

(deftest two-evaluations-in-one-sandbox
  (let [interpreter (sandbox/create-interpreter)
        results (mapv #(sandbox/eval-code interpreter %) (examples "doc/agent-harness.md"))]
    (is (= 2 (count results)))
    (is (every? :success results))
    (is (= 2 (:value (last results))))))
