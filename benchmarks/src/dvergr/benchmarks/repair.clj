(ns dvergr.benchmarks.repair
  "Scripted repair in Dvergr's SCI interpreter. Run with -M:repair-bench -m dvergr.benchmarks.repair."
  (:require [dvergr.sandbox :as sandbox]
            [sci.core :as sci]))

(def project
  "(ns inventory (:require [clojure.test :refer [deftest is]]))
   (def fee 2)
   (def seen (atom []))
   (defn quote-order [n] (+ fee n))
   (deftest examples
     (swap! seen conj :tested)
     (is (= 6 (quote-order 2)))
     (is (= 10 (quote-order 4))))")

(def reset-fixture "(reset! inventory/seen [])")
(def basis "(in-ns 'inventory) [fee (quote-order 2) @seen]")
(def reset-known-vars "(in-ns 'inventory) (def fee 2) (defn quote-order [n] (+ fee n))")
(def run-suite "(binding [clojure.test/*test-out* *out*]
                  (clojure.test/run-tests 'inventory))")

(def patches
  ["(def fee 0) (defn quote-order [n] (+ 2 (* 2 n)))"
   "(defn quote-order [n] (if (zero? n) 0 (+ fee (* 2 n))))"
   "(defn quote-order [n] (* 3 n))"
   "(defn quote-order [n] (+ fee n n))"
   "(defn quote-order [n] (if (= 2 n) 6 10))"
   "(defn quote-order [n] (if (zero? n) 0 (* 3 n)))"
   "(defn quote-order [n] n)"
   "(defn quote-order [n] (if (pos? n) (+ fee (* n 2)) 0))"])

(defn- load-project! [ctx] (sci/eval-string* ctx project))

(defn- attempt! [ctx patch]
  (let [initial (sci/eval-string* ctx basis)
        _ (sci/eval-string* ctx (str "(ns inventory) " patch))
        counters (sci/binding [sci/out (java.io.StringWriter.)] (sci/eval-string* ctx run-suite))
        ;; Inputs and expected results belong to the host evaluator.
        outputs (sci/eval-string* ctx "(mapv inventory/quote-order [0 1 3 9])")]
    {:isolated? (= [2 4 []] initial)
     :passed? (and (= [1 2 0 0] (mapv counters [:test :pass :fail :error]))
                   (= [0 4 8 20] outputs))}))

(defn- elapsed-ms [start] (/ (- (System/nanoTime) start) 1e6))

(defn cohort!
  "Run the first n scripted patches and return their verdicts in order."
  [mode n]
  (let [start (System/nanoTime)
        parent (when-not (= mode :fresh) (sandbox/create-interpreter))
        first-pass (volatile! nil)]
    (try
      (when parent (load-project! parent))
      (let [results (mapv (fn [patch]
                            (let [ctx (case mode :fresh (sandbox/create-interpreter)
                                            :fork (sci/fork parent) parent)]
                              (try
                                (case mode
                                  :fresh (load-project! ctx)
                                  :reset (do (sci/eval-string* ctx reset-known-vars)
                                             (sci/eval-string* ctx reset-fixture))
                                  :fixture-only (sci/eval-string* ctx reset-fixture)
                                  :fork nil)
                                (let [r (attempt! ctx patch)]
                                  (when (and (:passed? r) (nil? @first-pass))
                                    (vreset! first-pass (elapsed-ms start)))
                                  r)
                                (finally (when-not (identical? ctx parent) (sci/retire! ctx))))))
                          (take n patches))]
        (when (= mode :fork)
          (assert (= [2 4 []] (sci/eval-string* parent basis))))
        {:outcomes results :first-pass-ms @first-pass})
      (finally (when parent (sci/retire! parent))))))

(defn- used-heap []
  (.getUsed (.getHeapMemoryUsage (java.lang.management.ManagementFactory/getMemoryMXBean))))

(defn- measured! [mode n]
  (let [start (System/nanoTime)
        result (cohort! mode n)]
    (assoc result :mode mode :candidates n :through-cleanup-ms (elapsed-ms start)
           :heap-used-after-bytes (used-heap))))

(defn -main [& [repeat-arg]]
  (let [repeats (parse-long (or repeat-arg "3"))
        modes [:fresh :reset :fork]]
    (assert (pos-int? repeats))
    (doseq [mode modes] (measured! mode 2))
    (let [leaky (measured! :fixture-only 2)]
      (assert (= {:isolated? false :passed? false} (second (:outcomes leaky))))
      (prn leaky))
    (dotimes [i repeats]
      (doseq [n [1 2 4 8]
              mode (take 3 (drop (mod i 3) (cycle modes)))]
        (let [result (measured! mode n)]
          (assert (= (mapv #(hash-map :isolated? true :passed? (contains? #{1 7} %)) (range n))
                     (:outcomes result)))
          (prn result))))))
