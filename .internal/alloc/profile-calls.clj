(require '[clojure.edn :as edn]
         '[clojure.string :as str])

(doseq [stem *command-line-args*]
  (let [result (edn/read-string (slurp (str ".internal/alloc/results/" stem ".edn")))
        profile (:profile result)
        steps (reduce + (keep #(get-in % [:work :steps]) (:samples result)))]
    (prn stem :truncated (:truncated profile))
    (doseq [needle ["run_traces" "ensure_full_schema" "write_fork_row" "add_message" "transact_checkpoint"]]
      (println needle)
      (doseq [family [:reverse-schema :schema-meta-hash :datahike-index-serialization :konserve-serialization]]
        (let [matches (filter (fn [[caller _]] (str/includes? (pr-str caller) needle))
                              (get-in profile [:families-by-caller family]))
              bytes (reduce + (map (comp :weighted-bytes second) matches))]
          (prn family (long (/ bytes steps)) (reduce + (map (comp :samples second) matches))))))
    (let [spans (filter (fn [[[site _] _]]
                          (re-find #"install_schema_BANG_|install_compatible_schema_BANG_" site))
                        (:spans profile))]
      (doseq [[[site _] count] spans]
        (when (pos? count)
          (prn count (str/replace site #"__\d+" "")))))))
