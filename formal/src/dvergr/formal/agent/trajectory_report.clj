(ns dvergr.formal.agent.trajectory-report
  "Check one coding-foerster enumeration report against the compiled trajectory model."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [dvergr.formal.agent.trajectory :as model])
  (:import [java.io PushbackReader]))

(defn- check! [valid? check data]
  (when-not valid?
    (throw (ex-info (str "Trajectory report failed " (name check))
                    (assoc data :check check)))))

(defn- trace-ids [values]
  (zipmap (distinct values) (range)))

(defn validate!
  "Return observed receipt multiplicities after checking a binary enumeration report.
   Throw ex-info with :check on missing or inconsistent evidence."
  [{:keys [method prefix branches candidate-attempts shared-checkpoint attempt-ids
           prefix-evaluations foerster-branches]}]
  (check! (and (= :enumerate method) (= 1 prefix-evaluations) (= 2 foerster-branches)
               (vector? branches) (= 2 (count branches))
               (vector? candidate-attempts) (= 2 (count candidate-attempts)))
          :enumeration-shape {:method method :prefix-evaluations prefix-evaluations
                              :foerster-branches foerster-branches})
  (let [[left right] branches
        parent-id (:run-id prefix)
        prefix-receipt (:receipt-id prefix)
        runs (mapv :run-id [prefix left right])
        receipts (mapv :receipt-id [prefix left right])
        candidates (into {} (map (juxt :run-id identity)) candidate-attempts)
        captured (get-in prefix [:evidence :base])
        before #(get-in % [:evidence :before])
        after #(get-in % [:evidence :after])]
    (check! (and (every? uuid? runs) (= 3 (count (set runs)))
                 (= (set runs) attempt-ids)
                 (= (set (rest runs)) (set (keys candidates))))
            :attempt-ids {:runs runs :attempt-ids attempt-ids :candidate-ids (keys candidates)})
    (check! (and (every? uuid? receipts)
                 (= prefix-receipt (:attempt/content-id prefix)))
            :receipt-evidence {:prefix-receipt prefix-receipt :receipts receipts})
    (check! (and (uuid? (get-in shared-checkpoint ["workspace" :commit]))
                 (string? captured))
            :captured-observation {:checkpoint shared-checkpoint :capture captured})
    (doseq [{:keys [run-id receipt-id evidence action]} branches
            :let [candidate (get candidates run-id)
                  provenance-keys [:strategy :stage :parent-run :parent-receipt :checkpoint :base]]]
      (check! (= receipt-id (:attempt/content-id candidate))
              :receipt-evidence {:run-id run-id :receipt-id receipt-id})
      (check! (and (= evidence (:evidence candidate))
                   (string? (:before evidence)) (string? (:after evidence)))
              :branch-observation {:run-id run-id :evidence evidence})
      (check! (and (= :exact (:stage action)) (= parent-id (:parent-run action))
                   (= prefix-receipt (:parent-receipt action))
                   (= shared-checkpoint (:checkpoint action))
                   (= captured (:base action))
                   (= #{parent-id} (:caused-by candidate))
                   (= (select-keys action provenance-keys)
                      (select-keys (:action candidate) provenance-keys)))
              :causal-link {:run-id run-id :action action :caused-by (:caused-by candidate)}))
    (let [observations (trace-ids (concat [captured] (map before branches) (map after branches)))
          event-ids (trace-ids receipts)
          initial (model/traj-fork [(event-ids prefix-receipt)] (constantly (observations captured)))]
      (doseq [[side branch] [[:left left] [:right right]]
              :let [expected (:value (model/traj-read (side initial) 0))]]
        (check! (= expected (observations (before branch)))
                :capture-mismatch {:run-id (:run-id branch) :capture captured :before (before branch)}))
      (let [extended (-> initial
                         (model/traj-extend-left (event-ids (:receipt-id left))
                                                 (constantly (observations (after left))))
                         (model/traj-extend-right (event-ids (:receipt-id right))
                                                  (constantly (observations (after right)))))
            counts (into {} (map (fn [[receipt id]]
                                   [receipt (model/traj-accounted-count extended id)]))
                         event-ids)]
        (check! (every? #(= 1 %) (vals counts)) :receipt-counts {:counts counts})
        {:parent-run parent-id :child-runs (subvec runs 1) :receipt-counts counts}))))

(defn -main [path]
  (with-open [reader (PushbackReader. (io/reader path))]
    (let [eof (Object.)
          report (edn/read reader)]
      (check! (identical? eof (edn/read {:eof eof} reader)) :trailing-data {:path path})
      (prn (validate! report)))))
