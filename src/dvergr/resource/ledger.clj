(ns dvergr.resource.ledger
  "Datahike boundary for immutable resource-account classification and views.
   Kontor remains the only authority for balances and governed transfers."
  (:require [clojure.edn :as edn]
            [datahike.api :as d]
            [dvergr.resource.seal :as seal]
            [dvergr.room.store.governance :as governance]
            [kontor.gate :as gate]
            [kontor.resource :as kontor]))

(def purposes #{:room :run :world :escrow :pool :reservation :hold})

(def schema
  "A wallet's purpose and the ledger's markers (`mark!`)."
  [{:db/ident :dvergr.resource-account/purpose
    :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   {:db/ident :dvergr.ledger-marker/id :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one :db/unique :db.unique/value}
   ;; a settled model dispatch's note (`note-dispatch!`)
   {:db/ident :dvergr.dispatch/id :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :dvergr.dispatch/payer :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one :db/index true}
   {:db/ident :dvergr.dispatch/note :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}])

(defn dispatch-notes
  "The notes of the dispatches wallet uuid `payer` paid, from `db`."
  [db payer]
  (mapv edn/read-string
        (d/q '[:find [?n ...] :in $ ?payer
               :where [?e :dvergr.dispatch/payer ?payer] [?e :dvergr.dispatch/note ?n]]
             db payer)))

(defn note-dispatch!
  "Record `note` of dispatch `(:dispatch note)` paid by wallet `(:payer
   note)` in ledger `conn`, once: the first note of a dispatch stays."
  [conn {:keys [dispatch payer] :as note}]
  (when-not (d/q '[:find ?e . :in $ ?id :where [?e :dvergr.dispatch/id ?id]] @conn dispatch)
    (d/transact conn [{:dvergr.dispatch/id dispatch :dvergr.dispatch/payer payer
                       :dvergr.dispatch/note (pr-str note)}]))
  :noted)

(defn ensure-schema! [conn]
  (doseq [attr schema :when (not (d/entity @conn (:db/ident attr)))]
    (d/transact conn [attr]))
  ;; where a wallet refunds, and the wallet seal (`dvergr.resource.seal`)
  (seal/ensure-schema! conn)
  conn)

(defn marked?
  "Is durable marker `id` recorded in ledger `db`?"
  [db id]
  (some? (d/q '[:find ?m . :in $ ?id :where [?m :dvergr.ledger-marker/id ?id]] db id)))

(defn mark!
  "Record durable marker `id` (a uuid) in ledger `conn` once: `:marked`, or
   `:exists` when it was recorded before. A marker is an outcome without a
   transfer that a replay must find: a capped debit's zero, a single-use
   Run's one entry."
  [conn id]
  (if (marked? @conn id)
    :exists
    (try (d/transact conn [{:dvergr.ledger-marker/id id}])
         :marked
         (catch Throwable t
           (if (marked? @conn id) :exists (throw t))))))

(defn validate-report! [{:keys [db-before db-after tx-data] :as report}]
  (let [purpose-eid (:db/id (d/entity db-after :dvergr.resource-account/purpose))
        touched (filter #(or (= :dvergr.resource-account/purpose (:a %))
                             (= purpose-eid (:a %))) tx-data)]
    (doseq [datom touched
            :let [eid (:e datom)
                  before (d/pull db-before [:kontor.resource-account/id] eid)
                  after (d/pull db-after [:kontor.resource-account/id
                                          :kontor.resource-account/kind
                                          :dvergr.resource-account/purpose
                                          {:kontor.resource-account/owner [:run/id]}] eid)]]
      (when-not (and (:added datom)
                     (nil? (:kontor.resource-account/id before))
                     (uuid? (:kontor.resource-account/id after))
                     (= :wallet (:kontor.resource-account/kind after))
                     (contains? purposes (:dvergr.resource-account/purpose after))
                     (or (not= :run (:dvergr.resource-account/purpose after))
                         (= (:kontor.resource-account/id after)
                            (get-in after [:kontor.resource-account/owner :run/id]))))
        (throw (ex-info "Resource purpose must classify a new wallet atomically"
                        {:type ::invalid-purpose :account eid}))))
    report))

(defn govern! [conn]
  (governance/compose! conn ::purpose validate-report!)
  (governance/compose! conn ::seal seal/validate-report!))

(defn- encode-chain
  "A wallet's funding terms as text: its chain, or with a `limit` on what it
   may draw `{:chain […] :limit n}`."
  [chain limit]
  (pr-str (if limit {:chain (vec chain) :limit (bigdec limit)} (vec chain))))

(defn account-tx-data
  "tx-data of a new wallet with its immutable `:purpose` and, for a
   closable wallet or a reservation, the wallet it refunds to (`:refund-to`,
   a uuid; `dvergr.resource.seal`), and for a closable wallet that draws on
   demand, its funding chain (`:draw-from`, wallet uuids in order) and the
   most it may draw in all (`:draw-limit`, optional)."
  [{:keys [id purpose refund-to draw-from draw-limit] :as spec}]
  (when-not (contains? purposes purpose)
    (throw (ex-info "Dvergr resource wallet requires an explicit purpose"
                    {:type ::invalid-purpose :id id :purpose purpose})))
  (mapv #(cond-> (assoc % :dvergr.resource-account/purpose purpose)
           refund-to (assoc :dvergr.resource-account/refund-to (kontor/account-ref refund-to))
           (seq draw-from) (assoc :dvergr.resource-account/draw-from (encode-chain draw-from draw-limit)))
        (kontor/open-account-tx-data spec)))

(defn- funding-terms
  "The funding terms recorded with wallet uuid `wallet` in `db`: `{:chain
   [wallet …] :limit n-or-nil}`, or nil."
  [db wallet]
  (when-let [terms (some-> (d/q '[:find ?c . :in $ ?id
                                  :where [?a :kontor.resource-account/id ?id] [?a :dvergr.resource-account/draw-from ?c]]
                                db wallet)
                           edn/read-string)]
    (if (map? terms)
      {:chain (vec (:chain terms)) :limit (:limit terms)}
      {:chain (vec terms) :limit nil})))

(defn funding-chain
  "The funding chain recorded with wallet uuid `wallet` in `db` (a vector of
   wallet uuids), or nil."
  [db wallet]
  (:chain (funding-terms db wallet)))

(defn funding-limit
  "The limit on what wallet uuid `wallet` may draw from its funding chain in
   all, and what it drew so far, in unit `symbol`: `{:limit n :drawn n}`; nil
   when it has no chain or its chain no limit. Draws returned at its seal
   still count: a limit bounds what was ever drawn."
  [db wallet symbol]
  (when-let [limit (:limit (funding-terms db wallet))]
    {:limit limit
     :drawn (reduce + 0M
                    (map second
                         (d/q '[:find ?t ?amount
                                :in $ ?id ?symbol
                                :where
                                [?w :kontor.resource-account/id ?id]
                                [?t :kontor.resource-transfer/destination ?w]
                                [?t :dvergr.resource-transfer/draw true]
                                [?t :kontor.transaction/state :posted]
                                [?p :kontor.posting/transaction ?t]
                                [?p :kontor.posting/account ?w]
                                [?p :kontor.posting/commodity ?c]
                                [?c :kontor.commodity/symbol ?symbol]
                                [?p :kontor.posting/amount ?amount]]
                              db wallet symbol)))}))

(defn- assert-purpose! [db {:keys [id purpose draw-from draw-limit] :as spec}]
  (let [{actual :dvergr.resource-account/purpose refund :dvergr.resource-account/refund-to}
        (d/pull db [:dvergr.resource-account/purpose
                    {:dvergr.resource-account/refund-to [:kontor.resource-account/id]}]
                (kontor/account-ref id))]
    ;; a replay naming a funding chain names the one recorded
    (when (and (seq draw-from) (not= (vec draw-from) (funding-chain db id)))
      (throw (ex-info "Resource wallet funding chain conflicts with its immutable one"
                      {:type ::draw-from-conflict :id id :requested (vec draw-from)
                       :actual (funding-chain db id)})))
    (when (and (seq draw-from)
               (not (= (some-> draw-limit bigdec) (:limit (funding-terms db id))))
               (not (and draw-limit (:limit (funding-terms db id))
                         (zero? (compare (bigdec draw-limit) (:limit (funding-terms db id)))))))
      (throw (ex-info "Resource wallet draw limit conflicts with its immutable one"
                      {:type ::draw-from-conflict :id id :requested draw-limit
                       :actual (:limit (funding-terms db id))})))
    (when-not (= purpose actual)
      (throw (ex-info "Resource wallet purpose conflicts with its immutable classification"
                      {:type ::purpose-conflict :id id :requested purpose :actual actual})))
    ;; an account opened before refund edges existed has none: it refunds to
    ;; its Room root when it closes, and a replay naming one is not refused
    (when (and (contains? spec :refund-to) refund
               (not= (:refund-to spec) (:kontor.resource-account/id refund)))
      (throw (ex-info "Resource wallet refund-to conflicts with its immutable one"
                      {:type ::refund-to-conflict :id id :requested (:refund-to spec)
                       :actual (:kontor.resource-account/id refund)})))))

(defn open-account! [conn {:keys [id] :as spec}]
  (when-not (contains? purposes (:purpose spec))
    (throw (ex-info "Dvergr resource wallet requires an explicit purpose"
                    {:type ::invalid-purpose :id id :purpose (:purpose spec)})))
  (if (d/entity @conn (kontor/account-ref id))
    (do
      (assert-purpose! @conn spec)
      ;; Kontor verifies the requested owner on replay.
      (kontor/open-account! conn spec))
    (try
      (gate/transact-with-validation conn (account-tx-data spec))
      (kontor/account-ref id)
      (catch Throwable error
        (if (d/entity @conn (kontor/account-ref id))
          (open-account! conn spec)
          (throw error))))))

(defn assert-wallet! [conn spec]
  (when-not (contains? purposes (:purpose spec))
    (throw (ex-info "Dvergr resource wallet requires an explicit purpose"
                    {:type ::invalid-purpose :id (:id spec) :purpose (:purpose spec)})))
  (when-not (d/entity @conn (kontor/account-ref (:id spec)))
    (throw (ex-info "Resource wallet does not exist"
                    {:type ::kontor/account-not-found :id (:id spec)})))
  (assert-purpose! @conn spec)
  (kontor/open-account! conn spec))

(defn draw?
  "Is transfer `id` in `db` a draw (`draw!`)?"
  [db id]
  (true? (d/q '[:find ?d . :in $ ?id
                :where [?t :kontor.resource-transfer/id ?id] [?t :dvergr.resource-transfer/draw ?d]]
              db id)))

(defn draw!
  "Commit `spec` (`:id :source :destination :resources`) as a `:grant`
   marked as a draw (`dvergr.resource.seal`: the destination's seal returns
   it to its source), in one transaction through the Kontor gate. A replay of
   the same draw returns `:status :duplicate`; an id committed as anything
   else is an idempotency conflict."
  [conn {:keys [id] :as spec}]
  (let [spec (assoc spec :kind :grant)
        replay (fn []
                 (when-not (draw? @conn id)
                   (throw (ex-info "A draw's id names a transfer that is not a draw"
                                   {:type ::kontor/idempotency-conflict :id id})))
                 (kontor/transfer! conn spec))]
    (if (kontor/receipt conn id)
      (replay)
      (let [now (java.util.Date.)]
        (try
          (gate/transact-with-validation
           conn (conj (kontor/transfer-tx-data (assoc spec :tx-tempid "draw" :effective-date now :posted-at now))
                      {:db/id "draw" :dvergr.resource-transfer/draw true}))
          (assoc (kontor/receipt conn id) :status :committed)
          (catch Throwable error
            (if (kontor/receipt conn id) (replay) (throw error))))))))

(defn- add-vector [a b]
  (into {} (remove (comp zero? val)) (merge-with + a b)))

(defn read-view
  "An eager immutable view of one DB value. Balances are folded from the same
   sealed posted transfers that provide funding provenance, never live reads."
  [conn]
  (let [db @conn
        accounts (into {}
                       (map (fn [a]
                              [(:kontor.resource-account/id a)
                               {:kind (:kontor.resource-account/kind a)
                                :purpose (:dvergr.resource-account/purpose a)
                                :run-id (get-in a [:kontor.resource-account/owner :run/id])
                                :balance {}}]))
                       (d/q '[:find [(pull ?a [:kontor.resource-account/id
                                               :kontor.resource-account/kind
                                               :dvergr.resource-account/purpose
                                               {:kontor.resource-account/owner [:run/id]}]) ...]
                              :where [?a :kontor.resource-account/id]] db))
        rows (d/q '[:find ?id ?kind ?source-id ?destination-id ?p ?symbol ?amount
                    :where
                    [?tx :kontor.resource-transfer/id ?id]
                    [?tx :kontor.transaction/state :posted]
                    [?tx :kontor.resource-transfer/kind ?kind]
                    [?tx :kontor.resource-transfer/source ?source]
                    [?source :kontor.resource-account/id ?source-id]
                    [?tx :kontor.resource-transfer/destination ?destination]
                    [?destination :kontor.resource-account/id ?destination-id]
                    [?p :kontor.posting/transaction ?tx]
                    [?p :kontor.posting/account ?destination]
                    [?p :kontor.posting/ledger ?ledger]
                    [?ledger :kontor.ledger/code "resource"]
                    [?p :kontor.posting/commodity ?commodity]
                    [?commodity :kontor.commodity/symbol ?symbol]
                    [?p :kontor.posting/amount ?amount]] db)
        ;; a draw on a funding chain (`draw!`)
        draws (set (d/q '[:find [?id ...]
                          :where [?t :dvergr.resource-transfer/draw true] [?t :kontor.resource-transfer/id ?id]] db))
        transfers (vals (reduce (fn [out [id kind source destination _ symbol amount]]
                                  (-> out
                                      (update id #(merge (cond-> {:id id :kind kind :source source
                                                                  :destination destination :resources {}}
                                                           (draws id) (assoc :draw? true))
                                                         %))
                                      (update-in [id :resources symbol] (fnil + 0M) amount)))
                                {} rows))
        accounts (reduce (fn [out {:keys [source destination resources]}]
                           (-> out
                               (update-in [source :balance] add-vector (update-vals resources -))
                               (update-in [destination :balance] add-vector resources)))
                         accounts transfers)]
    {:accounts accounts :transfers (vec transfers)}))
