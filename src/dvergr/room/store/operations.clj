(ns dvergr.room.store.operations
  "The Datahike side of operation ids (`dvergr.room.operation`,
   `dvergr.room.store/POperationStore`): the schema of an operation record
   and the writer's two decisions on it, admission (absent → `:admitted`)
   and settlement (`:admitted` → terminal), each one transaction function
   decided against the transaction's own database value."
  (:require [clojure.edn :as edn]
            [datahike.api :as d]
            [dvergr.room.store :as store]))

(def schema
  "An operation record: evidence of the control store, never forked or merged
   (`dvergr.room.evidence.attributes`)."
  [{:db/ident :operation/id :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :operation/room :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "The room the operation was admitted in (pr-str of its id)"}
   {:db/ident :operation/kind :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :operation/args-hash :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}
   {:db/ident :operation/run :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one
    :db/doc "The Run (or job) the operation starts, drawn at admission"}
   {:db/ident :operation/run-room :db/valueType :db.type/string :db/cardinality :db.cardinality/one
    :db/doc "The control room that records that Run when it is not the operation's room (pr-str of its id)"}
   {:db/ident :operation/status :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :operation/result :db/valueType :db.type/string :db/cardinality :db.cardinality/one
    :db/doc "EDN of the outcome a Run-less operation recorded at its settlement"}
   {:db/ident :operation/error :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :operation/admitted-at :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}
   {:db/ident :operation/settled-at :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}])

(defn ensure-schema! [conn]
  (doseq [attr schema :when (not (d/entity @conn (:db/ident attr)))]
    (d/transact conn [attr]))
  conn)

(def ^:private pull-pattern (mapv :db/ident schema))

(defn- read-id [s] (when s (edn/read-string s)))

(defn- entity->record [e]
  (when (:operation/id e)
    (cond-> (dissoc e :db/id)
      (:operation/room e) (update :operation/room read-id)
      (:operation/run-room e) (update :operation/run-room read-id)
      (:operation/result e) (update :operation/result edn/read-string))))

(defn- record->entity [record]
  (cond-> record
    (contains? record :operation/room) (update :operation/room pr-str)
    (contains? record :operation/run-room) (update :operation/run-room pr-str)
    (contains? record :operation/result) (update :operation/result pr-str)))

(defn load-record [db op-id]
  (entity->record (d/pull db pull-pattern [:operation/id op-id])))

(defn admit-tx
  "First write wins: the record, unless one with its id exists."
  [db entity]
  (if (d/entity db [:operation/id (:operation/id entity)]) [] [entity]))

(defn settle-tx
  "The first settlement wins: `:admitted` → `status`, else nothing."
  [db op-id status result error at]
  (let [e (d/entity db [:operation/id op-id])]
    (if (and e (= :admitted (:operation/status e)))
      [(cond-> {:db/id (:db/id e) :operation/status status :operation/settled-at at}
         result (assoc :operation/result result)
         error (assoc :operation/error error))]
      [])))

(defn- wrote? [report op-id]
  (let [db (:db-after report)
        eid (:db/id (d/entity db [:operation/id op-id]))]
    (some #(and (= eid (:e %)) (:added %)) (:tx-data report))))

(defn admit!
  "`{:admitted r}` when this transaction wrote `record`, else `{:existing r}`.
   A failed transaction is read back: the record it may have written is this
   call's only when it is exactly `record`."
  [conn record]
  (let [op-id (:operation/id record)]
    (try
      (let [report (d/transact conn [[:db.fn/call admit-tx (record->entity record)]])
            stored (load-record (:db-after report) op-id)]
        (if (wrote? report op-id) {:admitted stored} {:existing stored}))
      (catch Throwable t
        (let [stored (load-record @conn op-id)]
          (cond (nil? stored) (throw t)
                (= stored record) {:admitted stored}
                :else {:existing stored}))))))

(defn settle!
  [conn op-id {:operation/keys [status result error]}]
  (when-not (contains? (disj store/operation-statuses :admitted) status)
    (throw (ex-info "An operation settles :completed, :failed or :cancelled"
                    {:type :room-store/invalid-operation-status :status status})))
  (d/transact conn [[:db.fn/call settle-tx op-id status (some-> result pr-str) error (java.util.Date.)]])
  (load-record @conn op-id))
