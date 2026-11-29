(ns dvergr.storage-probe
  "File-store measurements for the opt-in soak and abrupt-restart fixture."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as dh]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.system.rooms :as rooms]))

(defn disk [root]
  (reduce (fn [totals ^java.io.File file]
            (if (.isFile file)
              (let [n (.length file)]
                (cond-> (-> totals (update :files inc) (update :bytes + n))
                  (str/ends-with? (.getName file) ".ksv")
                  (-> (update :konserve-files inc) (update :konserve-bytes + n))))
              totals))
          {:files 0 :bytes 0 :konserve-files 0 :konserve-bytes 0}
          (file-seq (io/file root))))

(defn store [conn]
  (let [db @conn
        branches (set (dh/branches conn))]
    (assoc (disk (get-in db [:config :store :path]))
           :branches branches
           :pins (set (filter checkpoint/pin-branch? branches))
           :current-datoms (count (dh/datoms db :eavt))
           :history-datoms (when (get-in db [:config :keep-history?])
                             (count (dh/datoms (dh/history db) :eavt))))))

(defn await-gc [result]
  (let [value (deref result 60000 ::timeout)]
    (when (or (nil? value) (= value ::timeout))
      (throw (ex-info "Native storage GC did not report completion" {:result value})))
    value))

(defn with-zero-age
  "Model aged garbage without waiting for the shared writer's 15-minute floor.
   Use only with a quiescent, exclusively held fixture home."
  [f]
  (let [gc-storage dh/gc-storage
        sweep (fn [conn cutoff opts]
                (let [result (gc-storage conn cutoff (assoc opts :min-age-ms 0))]
                  ;; Join the native sweep before a fixture reads the store.
                  (await-gc result)
                  result))]
    (with-redefs [dh/gc-storage (fn
                                  ([conn] (sweep conn (java.util.Date. 0) nil))
                                  ([conn cutoff] (sweep conn cutoff nil))
                                  ([conn cutoff opts] (sweep conn cutoff opts)))]
      (f))))

(defn sweep! [opts]
  (let [was-enabled? (rooms/storage-gc-enabled?)]
    (try
      (rooms/enable-storage-gc! true)
      (let [report (rooms/gc-stores! (assoc opts :timeout-ms 60000))]
        (when (some :error (concat [(:system-db report) (:checkpoint-pins report)]
                                   (mapcat #(if (:error %) [%] (vals %)) (vals (:systems report)))))
          (throw (ex-info "Managed storage sweep failed" report)))
        report)
      (finally (rooms/enable-storage-gc! was-enabled?)))))
