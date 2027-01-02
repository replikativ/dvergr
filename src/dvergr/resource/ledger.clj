(ns dvergr.resource.ledger
  "Datahike boundary for immutable resource-account classification and views.
   Kontor remains the only authority for balances and governed transfers."
  (:require [clojure.edn :as edn]
            [datahike.api :as d]
            [dvergr.resource.allocation :as allocation]
            [dvergr.resource.seal :as seal]
            [dvergr.room.store :as store]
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

(defn note-dispatch!
  "Record `note` of dispatch `(:dispatch note)` paid by wallet `(:payer
   note)` in ledger `conn`, once: the first note of a dispatch stays."
  [conn {:keys [dispatch payer] :as note}]
  (when-not (d/q '[:find ?e . :in $ ?id :where [?e :dvergr.dispatch/id ?id]] @conn dispatch)
    (d/transact conn [{:dvergr.dispatch/id dispatch :dvergr.dispatch/payer payer
                       :dvergr.dispatch/note (pr-str note)}]))
  :noted)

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

(def money
  "The commodity symbol of money on the ledger (`dvergr.resource/microdollars`)."
  "microUSD")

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

(defn- assert-policy! [db id dispatch-policy]
  (when dispatch-policy
    (let [recorded (allocation/read-policy id #(marked? db %))]
      (when-not (true? (get recorded dispatch-policy))
        (throw (ex-info "The Run was allocated without this dispatch policy"
                        {:type :dvergr.resource/dispatch-policy-conflict :run/id id
                         :requested dispatch-policy :recorded recorded}))))))

(defn initial-run-tx-data
  "Writer check and policy tx-data for a first Run wallet, with or without
   a grant. Kontor account ids upsert, so freshness matters even when the
   account fields would be unchanged. A prior standalone marker survives."
  [db {:keys [id owner dispatch-policy draw-from]} transfer-id]
  (let [run (d/entity db [:run/id id])]
    (when-not (and run (= owner [:run/id id])
                   (contains? #{nil :money-governed? :list-price?} dispatch-policy))
      (throw (ex-info "Invalid initial Run wallet"
                      {:type :room-store/invalid-run-resource-allocation
                       :wallet/id id :transfer/id transfer-id})))
    (when (contains? store/terminal-run-statuses (:run/status run))
      (throw (ex-info "A terminal Run cannot open its wallet"
                      {:type :room-store/terminal-run-resource-allocation
                       :run/id id :run/status (:run/status run) :transfer/id transfer-id})))
    (cond
      ;; The ledger model permits granting to an identical pre-opened
      ;; account. A chain wallet, however, already has its allocation.
      (d/entity db (kontor/account-ref id))
      (do
        (when (or (nil? transfer-id) (seq draw-from) (funding-chain db id))
          (throw (ex-info "The Run wallet already has an allocation"
                          {:type :room-store/invalid-run-resource-allocation
                           :wallet/id id :transfer/id transfer-id})))
        (assert-policy! db id dispatch-policy)
        [])

      dispatch-policy
      (let [marker (allocation/policy-mark id dispatch-policy)]
        (if (marked? db marker) [] [{:dvergr.ledger-marker/id marker}]))

      :else [])))

(defn- assert-purpose! [db {:keys [id purpose draw-from dispatch-policy] :as spec}]
  (let [{actual :dvergr.resource-account/purpose refund :dvergr.resource-account/refund-to}
        (d/pull db [:dvergr.resource-account/purpose
                    {:dvergr.resource-account/refund-to [:kontor.resource-account/id]}]
                (kontor/account-ref id))]
    (when (= :run purpose) (assert-policy! db id dispatch-policy))
    (when (seq draw-from)
      (let [chain (funding-chain db id)]
        (when-not (= (vec draw-from) chain)
          (throw (ex-info "Resource wallet funding chain conflicts with its immutable one"
                          {:type (if (= :run purpose) :dvergr.resource/dispatch-policy-conflict ::draw-from-conflict)
                           :id id :requested (vec draw-from) :actual chain})))))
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
    (let [db @conn]
      (assert-purpose! db spec)
      (when (and (= :run (:purpose spec)) (seq (:draw-from spec))
                 (d/entity db [:kontor.resource-transfer/id (allocation/grant-id id)]))
        (throw (ex-info "A funded Run cannot replay as an empty allocation"
                        {:type :room-store/invalid-run-resource-allocation :wallet/id id})))
      ;; Kontor verifies the requested owner on replay.
      (kontor/open-account! conn spec))
    (try
      (let [guard (if (= :run (:purpose spec)) [[:db.fn/call initial-run-tx-data spec nil]] [])]
        (gate/transact-with-validation conn (into guard (account-tx-data spec))))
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
