(ns fake-memo.checker
  "A memo and a tracker against the case's issues: the tracker gives every
   issue its status, and the judge says the memo addresses each one. The
   reward is the share of right statuses and addressed issues."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]))

(defn- tracker [files]
  (try (let [v (edn/read-string (get files "/out/tracker.edn" ""))]
         (when (map? v) v))
       (catch Exception _ nil)))

(defn- criterion [issue] (str "addresses-" (:id issue)))

(defn judge-requests [{:keys [files gold]}]
  (let [memo (get files "/out/memo.md" "")]
    (vec (for [issue (:issues gold)]
           {:id (criterion issue)
            :prompt (str "Memo:\n" memo "\n\nDoes the memo " (:question issue) "? Answer yes or no.")}))))

(defn check [{:keys [files gold judgements]}]
  (let [t (tracker files)
        issues (:issues gold)
        right (filter #(= (:status %) (get t (:id %))) issues)
        addressed (filter #(str/starts-with? (str/lower-case (get judgements (criterion %) "")) "yes") issues)]
    {:checks {:wrote-memo? (not (str/blank? (get files "/out/memo.md")))
              :tracker-right? (= (count right) (count issues))
              :memo-addresses-all? (= (count addressed) (count issues))}
     :reward (/ (+ (count right) (count addressed)) (* 2.0 (max 1 (count issues))))}))
