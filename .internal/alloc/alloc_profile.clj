(ns alloc-profile
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
            [dvergr.memory-soak :as soak]
            [memory.measure :as measure])
  (:import [java.time Instant]
           [jdk.jfr AnnotationElement Event EventFactory ValueDescriptor]
           [jdk.jfr.consumer RecordedEvent RecordedFrame RecordingFile]))

(def tx-event-name "dvergr.alloc.Transaction")
(def tx-event
  (EventFactory/create [(AnnotationElement. jdk.jfr.Name tx-event-name)]
                       [(ValueDescriptor. String "caller")
                        (ValueDescriptor. String "storeId")
                        (ValueDescriptor. String "branch")]))
(.register tx-event)

(defn- app-frame? [class]
  (str/starts-with? class "dvergr."))

(defn- transact-with-span [transact conn tx]
  (let [^Event event (.newEvent tx-event)
        db @conn
        caller (->> (.getStackTrace (Thread/currentThread))
                    (filter #(app-frame? (.getClassName ^StackTraceElement %)))
                    (remove #(str/starts-with? (.getClassName ^StackTraceElement %) "dvergr.runtime.threads"))
                    (partition-by #(.getClassName ^StackTraceElement %))
                    (map first)
                    (take 8)
                    (map #(str (.getClassName ^StackTraceElement %) "@" (.getFileName ^StackTraceElement %)
                               ":" (.getLineNumber ^StackTraceElement %)))
                    (str/join " <- "))]
    (.set event 0 caller)
    (.set event 1 (str (get-in db [:config :store :id])))
    (.set event 2 (str (get-in db [:config :branch])))
    (.begin event)
    (try (transact conn tx)
         (finally (.end event) (.commit event)))))

(defn- in-window? [^Instant instant [^Instant start ^Instant end]]
  (and (not (.isBefore instant start)) (not (.isAfter instant end))))

(defn- frame-data [^RecordedFrame frame]
  (let [method (.getMethod frame)]
    [(.getName (.getType method)) (.getName method) (.getLineNumber frame)]))

(defn- matching-frame [frames prefix]
  (some #(when (str/starts-with? (first %) prefix) %) frames))

(defn- family [frames]
  (cond
    (matching-frame frames "datahike.db.utils$rschema") :reverse-schema
    (matching-frame frames "hasch.")
    (cond
      (matching-frame frames "datahike.writing$db__GT_stored_STAR_") :schema-meta-hash
      (matching-frame frames "datahike.index.persistent_set$leaf_content_uuid") :leaf-hash
      (matching-frame frames "datahike.index.persistent_set$branch_content_uuid") :branch-hash
      (matching-frame frames "datahike.writing$create_commit_id") :commit-id-hash
      (matching-frame frames "datahike.") :other-datahike-hash
      (matching-frame frames "dvergr.") :dvergr-hash
      :else :other-hash)
    (matching-frame frames "datahike.index.persistent_set$reify") :datahike-index-serialization
    (matching-frame frames "konserve.serializers") :konserve-serialization
    (matching-frame frames "datahike.db.transaction") :datahike-transaction
    (matching-frame frames "datahike.query") :datahike-query
    (matching-frame frames "datahike.") :other-datahike
    (matching-frame frames "dvergr.") :other-dvergr
    :else :other))

(defn- allocation-data [^RecordedEvent event]
  (let [stack (.getStackTrace event)
        frames (some->> stack .getFrames (mapv frame-data))]
    {:time (.getStartTime event)
     :thread (some-> (.getThread event) .getJavaName)
     :weight (.getLong event "weight")
     :class (.getName (.getClass event "objectClass"))
     :truncated? (some-> stack .isTruncated)
     :family (family frames)
     :frames frames}))

(defn- read-profile [file ranges]
  (with-open [recording (RecordingFile. (.toPath (io/file file)))]
    (loop [samples [] spans []]
      (if (.hasMoreEvents recording)
        (let [e (.readEvent recording)
              instant (.getStartTime e)
              type-name (.getName (.getEventType e))]
          (if (some #(in-window? instant %) ranges)
            (cond
              (= "jdk.ObjectAllocationSample" type-name)
              (recur (conj samples (allocation-data e)) spans)
              (= tx-event-name type-name)
              (recur samples (conj spans {:range [instant (.getEndTime e)]
                                          :caller (.getString e "caller")
                                          :store (.getString e "storeId")
                                          :branch (.getString e "branch")}))
              :else (recur samples spans))
            (recur samples spans)))
        [samples (vec (sort-by (comp first :range) spans))]))))

(defn- add-weights [entries]
  {:samples (count entries) :weighted-bytes (transduce (map :weight) + 0 entries)})

(defn- summarize [entries key-fn]
  (->> (group-by key-fn entries)
       (map (fn [[k group]] [k (add-weights group)]))
       (sort-by (comp - :weighted-bytes second))
       vec))

(defn- attribute [spans {:keys [time frames] :as sample}]
  (let [direct (some #(when (app-frame? (first %)) %) frames)
        candidates (filter #(in-window? time (:range %)) spans)]
    (assoc sample :attribution (cond direct {:stack direct}
                                     (= 1 (count candidates)) {:transaction-span (:caller (first candidates))}
                                     :else :unattributed))))

(defn profile-summary [file windows]
  (let [ranges (mapv (fn [[_ window]] (mapv #(Instant/parse %) window)) windows)
        [samples spans] (read-profile file ranges)
        entries (mapv #(attribute spans %) samples)]
    {:total (add-weights entries)
     :truncated (add-weights (filter :truncated? entries))
     :families (summarize entries :family)
     :sites (take 25 (summarize entries #(vector (:family %) (:class %) (first (:frames %)))))
     :spans (->> (group-by (juxt :caller :branch) spans)
                 (mapv (fn [[k xs]] [k (count xs)])))
     :families-by-caller
     (into {}
           (map (fn [[group allocs]]
                  [group (take 20 (summarize allocs :attribution))]))
           (group-by :family entries))
     :representative-stacks
     (into {}
           (map (fn [[k xs]]
                  [k (->> xs (sort-by (comp - :weight)) (take 3)
                          (mapv #(select-keys % [:weight :class :frames :thread :attribution])))]))
           (group-by :family entries))}))

(defn -main [stem options]
  (let [transact d/transact]
    (with-redefs [d/transact (partial transact-with-span transact)
                  measure/profile-summary profile-summary]
      (soak/-main stem options))))
