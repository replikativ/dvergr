(require '[clojure.edn :as edn])

(defn load-result [stem]
  (edn/read-string (slurp (str ".internal/alloc/results/" stem ".edn"))))

(defn summary [stem]
  (let [{:keys [allocation-spread gates samples metadata profile]} (load-result stem)
        steps (reduce + (keep #(get-in % [:work :steps]) samples))]
    (println stem "steps" steps "JDK" (:jdk metadata) "product" (:product-commit metadata))
    (prn (select-keys allocation-spread [:caller-bytes :jvm-bytes]))
    (prn (select-keys gates [:pass? :heap :platform-threads :weak-survivors :pins-after-sweep :row-failures
                             :resource-growth :sustained-excess :terminal-worlds-sampled]))
    (when (:families profile)
      (println "JFR estimated bytes/step and samples")
      (doseq [[site {:keys [weighted-bytes samples]}]
              (cons [:total (:total profile)] (:families profile))]
        (printf "%-32s %12.0f %8d%n" (name site) (/ (double weighted-bytes) steps) samples)))
    (when (:decode-error profile)
      (prn (:decode-error profile)))))

(run! summary *command-line-args*)
