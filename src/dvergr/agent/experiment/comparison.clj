(ns dvergr.agent.experiment.comparison
  "Pair experiment observations independently of the domain scoring rule.")

(defn- check [ok message]
  (when-not ok (throw (ex-info message {}))))

(defn paired-cases
  "Align complete comparisons before applying a domain-specific score."
  [before left after right]
  (let [a (get-in before [:arms left]) b (get-in after [:arms right])]
    (check (and (:basis before) (= (:basis before) (:basis after))) "Evidence or verifier changed")
    (check (= (select-keys (:dataset before) [:id :split :version])
              (select-keys (:dataset after) [:id :split :version])) "Dataset split changed")
    (check (= (:conditions before) (:conditions after)) "Execution conditions changed")
    (check (and (seq a) (= (set (keys a)) (set (keys b)))) "Unpaired attempts")
    (mapv (fn [[key old]] {:key key :before old :after (get b key)}) a)))

(defn require-complete! [data cases repetitions]
  (let [expected (set (for [id cases r (range repetitions)] [id r]))]
    (check (and (seq (:arms data)) (seq expected)
                (every? #(= expected (set (keys %))) (vals (:arms data))))
           "Scorecard does not cover every selected case and repetition")))
