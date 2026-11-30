(require '[clojure.edn :as edn])

(defn- spread [xs]
  (let [sorted (vec (sort xs))]
    [(first sorted) (nth sorted (quot (count sorted) 2)) (peek sorted)]))

(defn- arms [pairs]
  (into {}
        (for [arm [:a :b]]
          [arm (into {} (for [metric [:thread-bytes/op :jvm-bytes/op :ns/op]]
                          [metric (spread (map #(get-in % [arm metric]) pairs))]))])))

(let [log (slurp (first *command-line-args*))
      {:keys [schema-sizes hasch-encoding datom-serialization-input]}
      (edn/read-string (subs log (.indexOf log "{:schema-sizes")))]
  (doseq [s schema-sizes]
    (prn :attrs (:attributes s) :identities (:stable-metadata-identities s))
    (prn :reverse-calls (select-keys (:reverse-schema s) [:data-only :reassert :fresh]))
    (doseq [[work pairs] (concat (:content-key s)
                                 (select-keys (:reverse-schema s)
                                              [:paired-data-vs-reassert :paired-data-vs-fresh]))]
      (prn work (arms pairs)))
    (prn :data-only-commits (spread (map :jvm-bytes/op (:data-only-commits s)))))
  (doseq [[work pairs] hasch-encoding] (prn work (arms pairs)))
  (prn :datom-serialization-input (arms datom-serialization-input)))
