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
   (`dvergr.room.evidence.attributes`). A record is keyed by its room and id
   (`:operation/key`): an id names one operation of its room."
  [{:db/ident :operation/key :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity
    :db/doc "pr-str of [room id], the record's identity"}
   {:db/ident :operation/id :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one
    :db/index true}
   {:db/ident :operation/room :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "The room the operation was admitted in (pr-str of its id)"}
   {:db/ident :operation/admission :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one
    :db/doc "Drawn by the caller that wrote the admission: who won an unacknowledged write"}
   {:db/ident :operation/kind :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :operation/args-hash :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}
   {:db/ident :operation/run :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one
    :db/doc "The Run (or job) the operation starts, drawn at admission"}
   {:db/ident :operation/run-room :db/valueType :db.type/string :db/cardinality :db.cardinality/one
    :db/doc "The control room that records that Run when it is not the operation's room (pr-str of its id)"}
   {:db/ident :operation/status :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :operation/authz :db/valueType :db.type/string :db/cardinality :db.cardinality/one
    :db/doc "EDN of who may read the record: the authorization request recorded at admission"}
   {:db/ident :operation/result :db/valueType :db.type/string :db/cardinality :db.cardinality/one
    :db/doc "EDN of the outcome a Run-less operation recorded at its settlement"}
   {:db/ident :operation/error :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :operation/admitted-at :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}
   {:db/ident :operation/settled-at :db/valueType :db.type/instant :db/cardinality :db.cardinality/one}])

(defn ensure-schema! [conn]
  (when-let [missing (seq (remove #(d/entity @conn (:db/ident %)) schema))]
    (d/transact conn (vec missing)))
  conn)

(def ^:private pull-pattern (vec (remove #{:operation/key} (map :db/ident schema))))

(defn record-key
  "The identity of operation `op-id` of room `room-id` in a store."
  [room-id op-id]
  (pr-str [room-id op-id]))

(defn- read-id [s] (when s (edn/read-string s)))

(defn- entity->record [e]
  (when (:operation/id e)
    (cond-> (dissoc e :db/id)
      (:operation/room e) (update :operation/room read-id)
      (:operation/run-room e) (update :operation/run-room read-id)
      (:operation/result e) (update :operation/result edn/read-string)
      (:operation/authz e) (update :operation/authz edn/read-string))))

(defn- record->entity [record]
  (cond-> (assoc record :operation/key (record-key (:operation/room record) (:operation/id record)))
    (contains? record :operation/room) (update :operation/room pr-str)
    (contains? record :operation/run-room) (update :operation/run-room pr-str)
    (contains? record :operation/result) (update :operation/result pr-str)
    (contains? record :operation/authz) (update :operation/authz pr-str)))

(defn load-record [db room-id op-id]
  (when-let [e (d/q '[:find ?e . :in $ ?k :where [?e :operation/key ?k]] db (record-key room-id op-id))]
    (entity->record (d/pull db pull-pattern e))))

(defn admit-tx
  "First write wins: the record, unless one with its key exists."
  [db entity]
  (if (d/entity db [:operation/key (:operation/key entity)]) [] [entity]))

(defn settle-tx
  "The first settlement wins: `:admitted` → `status`, else nothing."
  [db k status result error at]
  (let [e (d/entity db [:operation/key k])]
    (if (and e (= :admitted (:operation/status e)))
      [(cond-> {:db/id (:db/id e) :operation/status status :operation/settled-at at}
         result (assoc :operation/result result)
         error (assoc :operation/error error))]
      [])))

(defn- answer
  "`{:admitted r}` when the stored record carries this caller's admission
   token, else `{:existing r}`."
  [record stored]
  (if (= (:operation/admission record) (:operation/admission stored))
    {:admitted stored}
    {:existing stored}))

(defn admit!
  "`{:admitted r}` when this caller's write admitted `record` (it carries a
   unique `:operation/admission` token), else `{:existing r}`. A write whose
   outcome is unknown (it threw) is decided by reading the record back: it
   is this caller's only when it carries this caller's token."
  [conn record]
  (when-not (uuid? (:operation/admission record))
    (throw (ex-info "An operation admission carries its unique token"
                    {:type :room-store/invalid-operation-admission})))
  (let [room-id (:operation/room record)
        op-id (:operation/id record)]
    (try
      (let [report (d/transact conn [[:db.fn/call admit-tx (record->entity record)]])]
        (answer record (load-record (:db-after report) room-id op-id)))
      (catch Throwable t
        (if-let [stored (load-record @conn room-id op-id)]
          (answer record stored)
          (throw t))))))

(defn settle!
  [conn room-id op-id {:operation/keys [status result error]}]
  (when-not (contains? (disj store/operation-statuses :admitted) status)
    (throw (ex-info "An operation settles :completed, :failed or :cancelled"
                    {:type :room-store/invalid-operation-status :status status})))
  (d/transact conn [[:db.fn/call settle-tx (record-key room-id op-id) status (some-> result pr-str) error (java.util.Date.)]])
  (load-record @conn room-id op-id))
