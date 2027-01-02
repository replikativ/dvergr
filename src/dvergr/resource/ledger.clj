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
    :db/cardinality :db.cardinality/one}
   ;; a top-up (`top-up!`): who paid money into the ledger and why, on the
   ;; mint itself
   {:db/ident :dvergr.top-up/who :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident :dvergr.top-up/why :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}])

(defn dispatch-notes
  "The notes of the dispatches wallet uuid `payer` paid, from `db`."
  [db payer]
  (mapv edn/read-string
        (d/q '[:find [?n ...] :in $ ?payer
               :where [?e :dvergr.dispatch/payer ?payer] [?e :dvergr.dispatch/note ?n]]
             db payer)))

(defn- dispatch-entity [{:keys [dispatch payer] :as note}]
  {:dvergr.dispatch/id dispatch :dvergr.dispatch/payer payer
   :dvergr.dispatch/note (pr-str note)})

(defn- insert-note [db entity]
  ;; The unique identity would otherwise upsert over an earlier dispatch.
  (when (d/entity db [:dvergr.dispatch/id (:dvergr.dispatch/id entity)])
    (throw (ex-info "Dispatch already recorded" {:type ::dispatch-exists})))
  [entity])

(defn note-dispatch!
  "Record a standalone note once. The first note of a dispatch stays."
  [conn {:keys [dispatch] :as note}]
  (try
    (d/transact conn [[:db.fn/call insert-note (dispatch-entity note)]])
    (catch Throwable error
      (when-not (d/entity @conn [:dvergr.dispatch/id dispatch]) (throw error))))
  :noted)

(defn- replay-settlement! [conn transfers {:keys [dispatch] :as note}]
  ;; Match the whole group before asking Kontor to check each command's
  ;; route, amount and audit fields. Never submit a missing leg on replay.
  (let [db @conn
        prior (d/entity db [:dvergr.dispatch/id dispatch])
        ids (d/q '[:find [?id ...] :in $ ?dispatch
                   :where [?n :dvergr.dispatch/id ?dispatch ?tx]
                   [?t :kontor.resource-transfer/id ?id ?tx]] db dispatch)]
    (when-not (and (= note (edn/read-string (:dvergr.dispatch/note prior)))
                   (= (count ids) (count transfers))
                   (= (set ids) (set (map :id transfers))))
      (throw (ex-info "Dispatch settlement conflicts with its receipt"
                      {:type ::kontor/idempotency-conflict :dispatch dispatch})))
    (doseq [transfer transfers] (kontor/transfer! conn transfer))
    :duplicate))

(def money
  "The commodity symbol of money on the ledger (`dvergr.resource/microdollars`)."
  "microUSD")

(defn- check-settlement! [transfers {:keys [dispatch reservation payer outcome reserved]}]
  ;; This operation may only distribute one reservation between the sink
  ;; and the payer. Kontor still validates and posts the conserved amount.
  (let [routes {:consume kontor/sink-account :return (kontor/account-ref payer)}
        kinds (mapv :kind transfers)]
    (when-not (and (case outcome
                     :forfeit (= [:consume] kinds)
                     :release (= [:return] kinds)
                     :settle (#{[:consume] [:return] [:consume :return]} kinds)
                     false)
                   (every? (fn [{:keys [source destination kind resources]}]
                             (and (= source (kontor/account-ref reservation))
                                  (= destination (routes kind))
                                  (= #{money} (set (keys resources))))) transfers)
                   (== reserved (reduce + (map #(get-in % [:resources money]) transfers))))
      (throw (ex-info "Invalid reservation settlement" {:type ::invalid-settlement :dispatch dispatch})))))

(defn- settlement-note [db {:keys [reservation payer reserved dispatch] :as note}]
  ;; Check the original grant on the writer's snapshot. A caller cannot
  ;; redirect a return by changing both the note and the transfer.
  (let [tx (insert-note db (dispatch-entity note))
        account (kontor/account-ref reservation)
        wallet (d/entity db account)]
    (when-not (and (= :reservation (:dvergr.resource-account/purpose wallet))
                   (= payer (get-in wallet [:dvergr.resource-account/refund-to :kontor.resource-account/id]))
                   (== reserved (get (kontor/balance (delay db) account) money 0M)))
      (throw (ex-info "Settlement does not match the funded reservation"
                      {:type ::invalid-settlement :dispatch dispatch})))
    tx))

(defn settle-dispatch!
  "Post the frozen reservation transfers and their evidence in one report."
  [conn transfers {:keys [dispatch] :as note}]
  (check-settlement! transfers note)
  (let [now (java.util.Date.)
        legs (mapcat (fn [i transfer]
                       (kontor/transfer-tx-data
                        (assoc transfer :tx-tempid (str "dispatch-leg-" i)
                               :posted-at (or (:posted-at transfer) now))))
                     (range) transfers)]
    (try
      (gate/transact-with-validation
       conn (into [[:db.fn/call settlement-note note]] legs))
      :committed
      (catch Throwable error
        (if (d/entity @conn [:dvergr.dispatch/id dispatch])
          (replay-settlement! conn transfers note)
          (throw error))))))

(defn ensure-schema! [conn]
  (when-let [missing (seq (remove #(d/entity @conn (:db/ident %)) schema))]
    (d/transact conn (vec missing)))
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

(defn validate-money-mint!
  "No money is created unseen: a `:mint` that posts `money` is a top-up, the
   transfer itself naming who paid it in and why (`top-up!`), in the same
   transaction (`::unlogged-money` otherwise). Other units (a dispatch
   allowance, a review unit) are minted as before."
  [{:keys [db-after tx-data] :as report}]
  (let [kind-eid (:db/id (d/entity db-after :kontor.resource-transfer/kind))
        mints (->> tx-data
                   (filter #(and (:added %) (= :mint (:v %))
                                 (or (= :kontor.resource-transfer/kind (:a %)) (= kind-eid (:a %)))))
                   (map :e)
                   distinct)]
    (doseq [t mints
            :when (d/q '[:find ?p . :in $ ?t ?money
                         :where [?p :kontor.posting/transaction ?t]
                         [?p :kontor.posting/commodity ?c]
                         [?c :kontor.commodity/symbol ?money]]
                       db-after t money)
            :let [{:dvergr.top-up/keys [who why]} (d/pull db-after [:dvergr.top-up/who :dvergr.top-up/why] t)]]
      (when-not (and (string? who) (seq who) (string? why) (seq why))
        (throw (ex-info "Money enters the ledger only as a top-up that names who paid it in and why"
                        {:type ::unlogged-money
                         :transfer (:kontor.resource-transfer/id (d/pull db-after [:kontor.resource-transfer/id] t))}))))
    report))

(defn govern! [conn]
  (governance/compose! conn ::purpose validate-report!)
  (governance/compose! conn ::money validate-money-mint!)
  (governance/compose! conn ::seal seal/validate-report!))

(defn- encode-chain [chain] (pr-str (vec chain)))

(defn account-tx-data
  "tx-data of a new wallet with its immutable `:purpose` and, for a
   closable wallet or a reservation, the wallet it refunds to (`:refund-to`,
   a uuid; `dvergr.resource.seal`), and for a closable wallet that draws on
   demand, its funding chain (`:draw-from`, wallet uuids in order)."
  [{:keys [id purpose refund-to draw-from] :as spec}]
  (when-not (contains? purposes purpose)
    (throw (ex-info "Dvergr resource wallet requires an explicit purpose"
                    {:type ::invalid-purpose :id id :purpose purpose})))
  (mapv #(cond-> (assoc % :dvergr.resource-account/purpose purpose)
           refund-to (assoc :dvergr.resource-account/refund-to (kontor/account-ref refund-to))
           (seq draw-from) (assoc :dvergr.resource-account/draw-from (encode-chain draw-from)))
        (kontor/open-account-tx-data spec)))

(defn funding-chain
  "The funding chain recorded with wallet uuid `wallet` in `db` (a vector of
   wallet uuids), or nil."
  [db wallet]
  (some-> (d/q '[:find ?c . :in $ ?id
                 :where [?a :kontor.resource-account/id ?id] [?a :dvergr.resource-account/draw-from ?c]]
               db wallet)
          edn/read-string
          vec))

(defn- assert-purpose! [db {:keys [id purpose draw-from] :as spec}]
  (let [{actual :dvergr.resource-account/purpose refund :dvergr.resource-account/refund-to}
        (d/pull db [:dvergr.resource-account/purpose
                    {:dvergr.resource-account/refund-to [:kontor.resource-account/id]}]
                (kontor/account-ref id))]
    ;; a replay naming a funding chain names the one recorded
    (when (and (seq draw-from) (not= (vec draw-from) (funding-chain db id)))
      (throw (ex-info "Resource wallet funding chain conflicts with its immutable one"
                      {:type ::draw-from-conflict :id id :requested (vec draw-from)
                       :actual (funding-chain db id)})))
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

;; ---------------------------------------------------------------------------
;; Top-ups: the mints that say who paid in and why

(defn- top-up-of
  "The who and why recorded with transfer `id` in `db`, or nil when it is not
   a top-up."
  [db id]
  (when-let [[who why] (d/q '[:find [?who ?why] :in $ ?id
                              :where [?t :kontor.resource-transfer/id ?id]
                              [?t :dvergr.top-up/who ?who] [?t :dvergr.top-up/why ?why]]
                            db id)]
    {:who who :why why}))

(defn top-up!
  "Commit `spec` (`:id :destination :resources :who :why`) as a `:mint` that
   names who paid it in and why, in one transaction through the Kontor gate:
   no top-up is on the ledger without them. A replay of the same top-up (id,
   amount, who and why) returns `:status :duplicate`; an id committed as
   anything else is an idempotency conflict."
  [conn {:keys [id who why] :as spec}]
  (let [transfer (-> (dissoc spec :who :why) (assoc :kind :mint :source kontor/source-account))
        replay (fn []
                 (when-not (= {:who who :why why} (top-up-of @conn id))
                   (throw (ex-info "A top-up's id names a transfer that is not this top-up"
                                   {:type ::kontor/idempotency-conflict :id id})))
                 (kontor/transfer! conn transfer))]
    (if (kontor/receipt conn id)
      (replay)
      (let [now (java.util.Date.)]
        (try
          (gate/transact-with-validation
           conn (conj (kontor/transfer-tx-data (assoc transfer :tx-tempid "top-up" :effective-date now :posted-at now))
                      {:db/id "top-up" :dvergr.top-up/who who :dvergr.top-up/why why}))
          (assoc (kontor/receipt conn id) :status :committed)
          (catch Throwable error
            (if (kontor/receipt conn id) (replay) (throw error))))))))

(defn top-ups
  "The top-ups on ledger `db`, oldest first: `{:id :who :why :at :account
   (the wallet paid into) :resources {unit amount}}`."
  [db]
  (->> (d/q '[:find ?id ?who ?why ?at ?account ?symbol ?amount
              :where
              [?t :dvergr.top-up/who ?who]
              [?t :dvergr.top-up/why ?why]
              [?t :kontor.resource-transfer/id ?id]
              [?t :kontor.transaction/state :posted]
              [?t :kontor.transaction/effective-date ?at]
              [?t :kontor.resource-transfer/destination ?d]
              [?d :kontor.resource-account/id ?account]
              [?p :kontor.posting/transaction ?t]
              [?p :kontor.posting/account ?d]
              [?p :kontor.posting/commodity ?c]
              [?c :kontor.commodity/symbol ?symbol]
              [?p :kontor.posting/amount ?amount]]
            db)
       (reduce (fn [out [id who why at account symbol amount]]
                 (-> out
                     (update id #(or % {:id id :who who :why why :at at :account account :resources {}}))
                     (update-in [id :resources symbol] (fnil + 0M) amount)))
               {})
       vals
       (sort-by (juxt :at :id))
       vec))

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
