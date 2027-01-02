(ns dvergr.room.ownership
  "Durable workflow generations on one authoritative Datahike writer.
   A generation fences writes. It neither cancels a task nor grants a Run."
  (:require [datahike.api :as dh]))

(def ^:private schema
  (mapv (fn [[attr type unique]]
          (cond-> {:db/ident attr :db/valueType type :db/cardinality :db.cardinality/one}
            unique (assoc :db/unique unique)))
        [[:delivery/workflow :db.type/uuid :db.unique/identity]
         [:delivery/basis :db.type/uuid]
         [:delivery/generation :db.type/uuid]
         [:delivery/active :db.type/boolean]
         [:delivery/section :db.type/uuid]
         [:delivery.attempt/id :db.type/uuid :db.unique/value]
         [:delivery.attempt/generation :db.type/uuid]
         [:delivery.attempt/digest :db.type/uuid]
         [:delivery.attempt/payer :db.type/uuid]
         [:delivery.attempt/phase :db.type/keyword]]))

(defn install! [conn]
  (let [db @conn
        missing (filterv #(not (dh/entity db [:db/ident (:db/ident %)])) schema)]
    (when (seq missing) (dh/transact conn missing))))

(defn- head [db workflow]
  (dh/entity db [:delivery/workflow workflow]))

(defn active [db workflow]
  (let [row (head db workflow)]
    (when (:delivery/active row) (:delivery/generation row))))

(defn- refuse! [kind workflow]
  (throw (ex-info (name kind) {:type kind :workflow workflow})))

(defn- activate [db workflow basis expected generation]
  (let [row (head db workflow)]
    (when (and row (not= basis (:delivery/basis row))) (refuse! ::changed-interpreter workflow))
    (when-not (= expected (active db workflow))
      (refuse! (if expected ::stale ::already-open) workflow))
    (when (:delivery/section row) (refuse! ::busy workflow))
    [{:delivery/workflow workflow :delivery/basis basis
      :delivery/generation generation :delivery/active true}]))

(defn acquire!
  "Nil expected opens an inactive workflow. Only a trusted supervisor should
   pass the exact active generation to replace a worker. Never retry by
   refreshing expected automatically. A host can pass Datahike transaction
   options, e.g. to enroll :track-dependencies on the acquisition write."
  ([conn workflow basis expected] (acquire! conn workflow basis expected {}))
  ([conn workflow basis expected tx-options]
   (when-not (and (uuid? workflow) (uuid? basis) (or (nil? expected) (uuid? expected)))
     (refuse! ::invalid workflow))
   (let [generation (random-uuid)]
     (dh/transact conn {:tx-data [[:db.fn/call activate workflow basis expected generation]]
                        :tx-options tx-options})
     {:workflow workflow :generation generation})))

(defn check! [db {:keys [workflow generation]}]
  (when-not (and generation (= generation (active db workflow))) (refuse! ::stale workflow))
  nil)

(defn- guarded [db ticket tx]
  (check! db ticket)
  tx)

(defn transact!
  "Check authority and apply the data in the same transaction."
  [conn ticket tx]
  (dh/transact conn [[:db.fn/call guarded ticket tx]]))

(defn- retire [db {:keys [workflow generation]}]
  (when (and generation (= generation (active db workflow)))
    (let [row (head db workflow)]
      (when (:delivery/section row) (refuse! ::busy workflow))
      [[:db/add (:db/id row) :delivery/active false]])))

(defn release! [conn ticket]
  (dh/transact conn [[:db.fn/call retire ticket]])
  nil)

(defn attempted? [db id]
  (boolean (dh/entity db [:delivery.attempt/id id])))

(defn reserve!
  "Admit one attempt before charging or dispatching. Its unique ID survives
   replacement. A claim alone proves neither dispatch nor payment."
  [conn ticket id digest payer]
  (transact! conn ticket [{:delivery.attempt/id id
                           :delivery.attempt/generation (:generation ticket)
                           :delivery.attempt/phase :reserved
                           :delivery.attempt/digest digest
                           :delivery.attempt/payer payer}]))

(defn- advance [db {:keys [workflow generation] :as ticket} id phase]
  (check! db ticket)
  (let [attempt (dh/entity db [:delivery.attempt/id id])
        expected (case phase :charge :reserved :dispatch :charge)]
    (when-not (and (= generation (:delivery.attempt/generation attempt))
                   (= expected (:delivery.attempt/phase attempt)))
      (refuse! ::wrong-attempt workflow))
    [[:db/add (:db/id attempt) :delivery.attempt/phase phase]]))

(defn admit!
  "Authorize the next irreversible step on the authoritative writer. This
   transition records permission, never proof of payment or provider success."
  [conn ticket id phase]
  (dh/transact conn [[:db.fn/call advance ticket id phase]]))

(defn- enter [db {:keys [workflow] :as ticket} section]
  (check! db ticket)
  (let [row (head db workflow)]
    (when (:delivery/section row) (refuse! ::busy workflow))
    [[:db/add (:db/id row) :delivery/section section]]))

(defn exclusive!
  "Exclude takeover during a synchronous decision in another store.
   Crash with an outstanding section requires manual reconciliation."
  [conn {:keys [workflow] :as ticket} f]
  (let [section (random-uuid)]
    (dh/transact conn [[:db.fn/call enter ticket section]])
    (try (f)
         (finally
           (transact! conn ticket [[:db/retract [:delivery/workflow workflow]
                                    :delivery/section section]])))))
