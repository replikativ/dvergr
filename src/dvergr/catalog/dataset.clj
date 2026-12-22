(ns dvergr.catalog.dataset
  "Versioned evaluation splits in workflow files, not another dataset store.
   Selection is enforced before provider preparation on every benchmark path."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [hasch.core :as hasch]
            [malli.core :as m])
  (:import [java.io PushbackReader StringReader]))

(def split-schema [:enum "development" "validation" "held-out"])
(def manifest-schema
  [:map {:closed true}
   [:version [:= 1]]
   [:splits [:map {:closed true}
             [:development [:vector {:min 1 :max 1000} [:string {:min 1 :max 100}]]]
             [:validation {:optional true} [:vector {:min 1 :max 1000} [:string {:min 1 :max 100}]]]
             [:held-out {:optional true} [:vector {:min 1 :max 1000} [:string {:min 1 :max 100}]]]]]])

(defn- invalid! [message]
  (throw (ex-info message {:type ::invalid})))

(defn manifest
  "Read optional benchmark.edn. Splits must partition all named cases exactly.
   This is shape/identity validation only; no checker or provider executes."
  [files cases]
  (when-let [[_ text] (find files "benchmark.edn")]
    (when-not (and (string? text) (<= (count text) 262144))
      (invalid! "benchmark.edn must be bounded EDN text"))
    (let [value (try (with-open [reader (PushbackReader. (StringReader. text))]
                       (let [options {:eof ::eof :readers {} :default (fn [& _] (invalid! "Unsupported dataset tag"))}
                             value (edn/read options reader)]
                         (when-not (= ::eof (edn/read options reader))
                           (invalid! "Dataset manifest must contain one EDN value"))
                         value))
                     (catch Exception _ (invalid! "Invalid benchmark.edn")))
          _ (when-not (m/validate manifest-schema value)
              (invalid! "Invalid benchmark split manifest"))
          members (vec (mapcat val (:splits value)))]
      (when-not (and (<= (count members) 3000)
                     (= (count members) (count (set members)))
                     (= (set cases) (set members)))
        (invalid! "Benchmark splits must partition all named cases without duplicates"))
      (let [inputs (into (sorted-map)
                         (filter (fn [[path _]] (or (= path "gold.edn")
                                                    (= path "fixture-pack.edn")
                                                    (str/starts-with? path "fixtures/")
                                                    (str/starts-with? path "cases/")
                                                    (#{"fake.edn" "web.edn"} path)))) files)]
        (assoc value :id (str (hasch/uuid [:dvergr/benchmark-dataset-v1 value inputs])))))))

(defn- sample [allowed n]
  (when-not (pos-int? n) (invalid! "Case count must be positive"))
  (let [items (java.util.ArrayList. ^java.util.Collection (vec (sort allowed)))]
    (java.util.Collections/shuffle items (java.util.Random. 20261001))
    (vec (sort (take n items)))))

(defn selection
  "Require an explicit split for partitioned room workflows. Sample only
   within that split. Unpartitioned bundles keep their fixed shuffle."
  [{:keys [files] available :cases} {:keys [split cases]}]
  (let [dataset (manifest files (keys available))
        split (if (simple-keyword? split) (name split) split)]
    (when (and (some? split) (not (and dataset (m/validate split-schema split))))
      (invalid! "Select a declared benchmark split"))
    (when (and dataset (nil? split))
      (invalid! "Select an explicit benchmark split; held-out cases never run implicitly"))
    (let [allowed (if dataset (get-in dataset [:splits (keyword split)]) (vec (keys available)))
          selected (cond (nil? cases) allowed
                         (number? cases) (sample allowed cases)
                         (sequential? cases) (vec cases)
                         :else (invalid! "Expected case IDs or a positive count"))]
      (when-not (and (= (count selected) (count (set selected)))
                     (every? (set allowed) selected)
                     (or (seq selected) (and (nil? dataset) (empty? available) (nil? cases))))
        (invalid! "Benchmark cases must be a nonempty subset of the selected split"))
      {:cases selected
       :metadata (when dataset {:id (:id dataset) :version (:version dataset)
                                :split split :cases selected})})))

(defn plan-metadata
  "Record the selected case IDs once, alongside their manifest identity."
  [bundle {:keys [cases metadata]}]
  (cond-> {:bundle (str (:id bundle))}
    metadata (assoc :partition (dissoc metadata :cases))
    (seq cases) (assoc :cases cases)))
