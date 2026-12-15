(ns dvergr.room.meter
  "Metered host operations on a Datahike control room. The installed
   endpoint supplies the payer and optional durable generation."
  (:require [clojure.edn :as edn]
            [datahike.api :as dh]
            [dvergr.resource :as resource]
            [dvergr.room.effect :as effect]
            [dvergr.room.ownership :as own]
            [dvergr.room.store :as store]
            [kontor.resource :as kontor]))

(defonce ^:private gates (vec (repeatedly 64 #(Object.))))

(defn- schema [attrs]
  (when-not (and (vector? attrs) (= 2 (count attrs)) (every? keyword? attrs)
                 (apply distinct? attrs))
    (throw (ex-info "Invalid meter attributes" {:attrs attrs})))
  [{:db/ident (first attrs) :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident (second attrs) :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}])

(defn- check-schema! [db attrs]
  (let [installed (dh/schema db)]
    (doseq [{:db/keys [ident] :as attr} (schema attrs)]
      (when-not (= attr (select-keys (get installed ident)
                                     [:db/ident :db/valueType :db/cardinality :db/unique]))
        (throw (ex-info "Invalid meter schema" {:attribute ident}))))))

(defn install! [conn attrs]
  (let [spec (schema attrs)]
    (own/install! conn)
    (when-not (some (dh/schema @conn) attrs)
      (dh/transact conn spec))
    (check-schema! @conn attrs)))

(defn evidence
  "Read the saved row on the caller's snapshot, including inside a writer
   transaction. This alone does not verify payment."
  [db [key-attr result-attr] id]
  (some-> (dh/entity db [key-attr id])
          (get result-attr) edn/read-string))

(defn- saved [control attrs id]
  (evidence @(get-in control [:store :conn]) attrs id))

(defn outcome [control attrs id]
  (cond
    (saved control attrs id) :saved
    (own/attempted? @(get-in control [:store :conn]) id) :uncertain
    (store/-resource-receipt (resource/resource-store! control) id) :uncertain
    :else :pending))

(defn confirmed
  "Verify a saved answer against the original debit. A successor can use
   this evidence without owning the old wallet or executing the operation."
  [control attrs {:keys [id digest resources]}]
  (when-let [{:keys [payer answer] :as prior} (saved control attrs id)]
    (when-not (= digest (:digest prior))
      (throw (ex-info "conflict" {:id id})))
    (let [receipt (store/-resource-receipt (resource/resource-store! control) id)]
      (when-not (and (map? receipt) (uuid? payer)
                     (= [id :consume (resource/run-wallet-id payer) kontor/sink-id resources]
                        (mapv receipt [:id :kind :source :destination :resources])))
        (throw (ex-info "unconfirmed debit" {:id id})))
      {:answer answer :receipt (assoc receipt :payer payer)})))

(defn once!
  "Charge and dispatch under the current grant, or return a confirmed
   answer. A claim or debit without evidence requires reconciliation.
   Without a workflow ticket, serialization is local to this JVM."
  [[key-attr result-attr :as attrs] {:keys [id digest resources] :as operation} perform!]
  (when-not (and (uuid? id) (uuid? digest) (map? resources) (seq resources)
                 (every? string? (keys resources))
                 (every? #(and (decimal? %) (pos? %)) (vals resources))
                 (fn? perform!))
    (throw (ex-info "Invalid metered operation" {:id id})))
  (locking (gates (mod (hash id) (count gates)))
    (let [{:keys [control run workflow-ticket]} (effect/payer!)
          conn (get-in control [:store :conn])]
      (check-schema! @conn attrs)
      (if-let [prior (confirmed control attrs operation)]
        (:answer prior)
        (do
          (when-not (= :pending (outcome control attrs id))
            (throw (ex-info "uncertain" {:id id})))
          (when workflow-ticket (own/reserve! conn workflow-ticket id digest run))
          (effect/check!)
          (when workflow-ticket (own/admit! conn workflow-ticket id :charge))
          (when-not (= :committed (:status (resource/consume! control run {:id id :resources resources})))
            (throw (ex-info "uncertain" {:id id})))
          (effect/check!)
          (when workflow-ticket (own/admit! conn workflow-ticket id :dispatch))
          ;; Keep an admitted late result. Publication has its own fence.
          (let [answer (perform!)
                row {:digest digest :answer answer :payer run}
                encoded (binding [*print-length* nil *print-level* nil] (pr-str row))]
            (when-not (= row (edn/read-string encoded))
              (throw (ex-info "nonportable" {:id id})))
            (dh/transact conn [{key-attr id result-attr encoded}])
            answer))))))
