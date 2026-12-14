(ns dvergr.room.commit
  "Recoverable handoff between two Datahike writers. Only the supervisor
   receives connections and tickets. The destination decides whether a
   command took effect. A section token identifies one delivery attempt."
  (:require [clojure.edn :as edn]
            [datahike.api :as dh]
            [datahike.store :as store]
            [dvergr.room.ownership :as own]
            [hasch.core :as hasch]))

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:type reason}))))

(defn- encode [value]
  (let [s (binding [*print-length* nil *print-level* nil] (pr-str value))]
    (require! (= value (edn/read-string s)) ::nonportable)
    s))

(defn- install! [conn]
  (when-not (dh/entity @conn [:db/ident :handoff/id])
    (dh/transact conn [{:db/ident :handoff/id :db/valueType :db.type/uuid
                        :db/cardinality :db.cardinality/one :db/unique :db.unique/value}
                       {:db/ident :handoff/data :db/valueType :db.type/string
                        :db/cardinality :db.cardinality/one}])))

(defn- address [db]
  (hasch/uuid [(store/canonical-store-id (:store db) (get-in db [:config :store]))
               (get-in db [:config :branch])]))

(defn- row [id value]
  {:handoff/id id :handoff/data (encode value)})

(defn- read-row [db id]
  (some-> (dh/entity db [:handoff/id id]) :handoff/data edn/read-string))

(defn- section [db workflow]
  (:delivery/section (dh/entity db [:delivery/workflow workflow])))

(defn pending
  "Inspect a blocked command before reopening the workflow. Legacy opaque
   sections have no recoverable intent and must stay blocked."
  [db workflow]
  (when-let [token (section db workflow)]
    (require! (dh/entity db [:db/ident :handoff/id]) ::opaque)
    (let [entry (read-row db token)]
      (require! (= token (:token entry)) ::opaque)
      entry)))

(defn- begin [db {:keys [ticket token key intent destination] :as entry}]
  (let [workflow (:workflow ticket)
        binding {:intent intent :destination destination}
        prior (read-row db key)
        original (if prior (:prepared prior) (:prepared entry))]
    (own/check! db ticket)
    (require! (nil? (section db workflow)) ::busy)
    (require! (or (nil? prior) (= binding (dissoc prior :prepared))) ::conflict)
    (cond-> [[:db/add [:delivery/workflow workflow] :delivery/section token]
             (row token (assoc entry :expected-prepared original))]
      (nil? prior) (conj (row key (assoc binding :prepared original))))))

(defn- decide [db {:keys [token destination key intent prepared expected-prepared]} authorized? apply-command]
  (require! (= destination (address db)) ::wrong-destination)
  (let [command-key (hasch/uuid [::receipt key])
        receipt (read-row db command-key)
        prior (read-row db token)]
    (when apply-command
      (require! (authorized? db) ::denied)
      (require! (not= :cancelled (:status prior)) ::cancelled))
    (cond
      prior []
      (nil? apply-command) [(row token {:status :cancelled})]
      receipt (do (require! (= intent (:intent receipt)) ::conflict)
                  [(row token receipt)])
      :else
      (let [_ (require! (= prepared expected-prepared) ::changed-preparation)
            [tx result] (apply-command db)
            outcome {:status :committed :intent intent :result result}]
        (require! (and (vector? tx) (seq tx) (some? result)) ::invalid-result)
        (into [(row token outcome) (row command-key outcome)] tx)))))

(defn- finish [db {:keys [ticket token] :as entry} outcome]
  (let [workflow (:workflow ticket)
        id (hasch/uuid [::completion token])]
    (if-let [completed (read-row db id)]
      (do (require! (= completed outcome) ::conflict) [])
      (do
        (own/check! db ticket)
        (require! (= entry (pending db workflow)) ::stale)
        [(row id outcome)
         [:db/retract [:delivery/workflow workflow] :delivery/section token]]))))

(defn- settle! [control dest {:keys [token] :as entry} authorized? apply-command]
  (let [report (dh/transact dest [[:db.fn/call decide entry authorized? apply-command]])
        outcome (read-row (:db-after report) token)]
    (require! (#{:committed :cancelled} (:status outcome)) ::unknown)
    (dh/transact control [[:db.fn/call finish entry outcome]])
    outcome))

(defn reconcile!
  "Trusted recovery. Supply the exact entry returned by pending. If the
   destination has no outcome, seal the attempt against a delayed commit.
   No decision, authorization or provider call is repeated."
  [control dest {:keys [ticket token destination] :as entry}]
  (require! (and (uuid? token) (= (address @dest) destination)) ::wrong-destination)
  (require! (= entry (read-row @control token)) ::stale)
  (settle! control dest entry nil nil))

(defn execute!
  "Intent includes a stable command UUID, operation, actor and target.
   Preparation may stage artifacts under a guard. It must call write! with
   a pure destination transaction function returning [tx-data result].
   Authorization is checked on the writer, including on receipt replay."
  [control ticket dest {:keys [command op actor target] :as intent} authorized? prepare!]
  (require! (and (uuid? command) (keyword? op) actor target
                 (fn? authorized?) (fn? prepare!)) ::invalid)
  (own/check! @control ticket)
  (install! control)
  (install! dest)
  (let [token (random-uuid)
        request {:ticket ticket :token token :destination (address @dest)
                 :key (hasch/uuid [::command (address @control) (:workflow ticket) command])
                 :intent (dissoc intent :prepared) :prepared (:prepared intent)}
        report (dh/transact control [[:db.fn/call begin request]])
        entry (read-row (:db-after report) token)
        result (volatile! nil)]
    (try
      (prepare! (fn [apply-command]
                  (require! (fn? apply-command) ::invalid)
                  (vreset! result (:result (settle! control dest entry authorized? apply-command)))))
      (require! (some? @result) ::missing-commit)
      @result
      (catch Exception e
        ;; A failed acknowledgement is ambiguous. Only a destination
        ;; transaction may classify it. A failed recovery leaves the fence.
        (try (reconcile! control dest entry)
             (catch Exception recovery (.addSuppressed e recovery)))
        (throw e)))))
