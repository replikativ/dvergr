(ns dvergr.scheduler.occurrence
  "A due code row is its own pending work. Only a child ready to evaluate
   may consume it. A claimed slot may have performed effects, so it never
   expires. Only publication of a saved result is safe to retry."
  (:require [datahike.api :as d]
            [dvergr.scheduler.cron :as cron]
            [dvergr.scheduler.schema :as schema]
            [dvergr.resource :as resource]
            [kontor.gate :as gate]
            [kontor.resource :as kontor]
            [hasch.core :as hasch]))

(defn advance [s now]
  (let [next-fire (cron/compute-next-fire (assoc s :schedule/last-run now) now)]
    (cond-> {:schedule/id (:schedule/id s) :schedule/last-run now}
      next-fire (assoc :schedule/next-fire next-fire)
      (nil? next-fire) (assoc :schedule/active? false))))

(defn- installed? [db]
  (contains? (d/schema db) :schedule.fire/id))

(defn outstanding [db state]
  (when (installed? db)
    (d/q '[:find [(pull ?e [*]) ...] :in $ ?state
           :where [?e :schedule.fire/state ?state]] db state)))

(defn- metered? [db]
  (and (contains? (d/schema db) :kontor.commodity/symbol)
       (some? (d/entity db [:kontor.commodity/symbol resource/schedule-admissions]))))

(defn- debit [room-id s]
  {:id (hasch/uuid [::admission room-id (:schedule/id s) (:schedule/next-fire s)])
   :kind :consume :source (kontor/account-ref (resource/room-wallet-id room-id))
   :destination kontor/sink-account :resources {resource/schedule-admissions 1M}})

(defn admit-prompt! [conn room-id s]
  ;; Posting is a separate bus operation. Its retry reuses both identities.
  (when (metered? @conn)
    (kontor/transfer! conn (debit room-id s))))

(defn- eligible? [db s now receipt]
  (let [id (:schedule/id s)]
    (and (= s (d/pull db '[*] [:schedule/id id]))
         (:schedule/active? s) (:schedule/code s)
         (not (.after ^java.util.Date (:schedule/next-fire s) now))
         (nil? (d/entity db [:schedule.fire/id (:schedule.fire/id receipt)]))
         (not (d/q '[:find ?e . :in $ ?id [?state ...]
                     :where [?e :schedule.fire/state ?state]
                            [?e :schedule.fire/schedule ?id]]
                   db id [:claimed :ready])))))

(defn- guard [db s now receipt metered]
  (when-not (and (= metered (metered? db)) (eligible? db s now receipt))
    (throw (ex-info "Schedule changed before admission" {:type ::stale})))
  [])

(defn claim! [conn room-id s now]
  (when-not (installed? @conn)
    (d/transact conn schema/occurrence-schema))
  (let [id (:schedule/id s)
        at (:schedule/next-fire s)
        key (hasch/uuid [::code id at])
        token (random-uuid)
        receipt {:schedule.fire/id key :schedule.fire/schedule id
                 :schedule.fire/definition (hasch/uuid (dissoc s :db/id :schedule/next-fire :schedule/last-run))
                 :schedule.fire/agent (:schedule/agent-id s)
                 :schedule.fire/intended at :schedule.fire/claim token
                 :schedule.fire/state :claimed}
        db @conn
        metered (metered? db)]
    (when (eligible? db s now receipt)
      (let [tx [[:db.fn/call guard s now receipt metered] (advance s now) receipt]]
        (try
          (if metered
            (gate/transact-with-validation
             conn (into tx (kontor/transfer-tx-data
                            (assoc (debit room-id s) :effective-date now :posted-at now))))
            (d/transact conn tx))
          receipt
          (catch clojure.lang.ExceptionInfo e
            (when-not (= ::stale (:type (ex-data e))) (throw e))))))))

(defn- transition-tx [db receipt change]
  (let [id (:schedule.fire/id receipt)
        row (d/pull db '[*] [:schedule.fire/id id])]
    (when (and (= receipt (dissoc row :db/id))
               (= (:schedule.fire/state change)
                  ({:claimed :ready :ready :published} (:schedule.fire/state row))))
      [(assoc change :schedule.fire/id id)])))

(defn save-result! [conn receipt line]
  (when (= :claimed (:schedule.fire/state receipt))
    (let [change {:schedule.fire/state :ready :schedule.fire/result line}
          expected (merge (dissoc receipt :db/id) change)
          report (d/transact conn [[:db.fn/call transition-tx (dissoc receipt :db/id) change]])
          row (d/pull (:db-after report) '[*] [:schedule.fire/id (:schedule.fire/id receipt)])]
      (when (= expected (dissoc row :db/id)) expected))))

(defn published! [conn receipt]
  (d/transact conn [[:db.fn/call transition-tx (dissoc receipt :db/id)
                     {:schedule.fire/state :published}]]))
