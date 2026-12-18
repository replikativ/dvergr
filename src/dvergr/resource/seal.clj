(ns dvergr.resource.seal
  "Wallet seals: the ledger's own record that a closable wallet ended
   (design v4, `ledger-hold-return-fix-v4.md` §4).

   A closable wallet `W` (a Run's, a granted fork's) names where it refunds
   (`:dvergr.resource-account/refund-to`, written with the account and never
   changed); so does every dispatch reservation, naming its payer. `W`'s
   members are `W` and the reservations that refund to it; its children are
   the closable wallets that refund to it. A seal of `W` is one transaction:
   it consumes what its reservations (and a historical pooled hold) have,
   returns what `W` has to its `refund-to`, and records the seal entity.

   A closable wallet that draws on demand from the wallets of its funding
   chain (`dvergr.resource/allocate-run!` `:draw-from`; each draw a `:grant`
   marked `:dvergr.resource-transfer/draw`) returns, at its seal, what it
   has to those sources first: in the reverse order of its draws, each up to
   what that draw supplied, and only the rest to its `refund-to`. A wallet
   that was drawn from seals after every wallet that drew from it, as after
   its children, so those returns always find it unsealed. A seal returns
   to a source that is not its refund-to at most what the wallet drew from
   it.

   A durable wallet (a pool, `dvergr.resource/open-pool!`) is closable but
   outlives its process: cold-start recovery seals only the `swept` ones
   and keeps a durable one open with its balance (`recovery-plan`
   `:durable`), after the wallets that drew from it returned their draws.

   One writer-side predicate (`validate-report!`) keeps that record true for
   every later transaction of the store: a seal commits only with every
   member at zero and every child sealed, with no leg but its own; nothing
   is posted to a sealed member afterwards, no refund edge points into a
   sealed wallet, and seal facts never change. A stale sample makes the
   post-state non-zero and the whole transaction aborts."
  (:refer-clojure :exclude [vector-of])
  (:require [datahike.api :as d]
            [kontor.gate :as gate]
            [kontor.resource :as kontor])
  (:import [java.nio.charset StandardCharsets]
           [java.util Date UUID]))

(defn- stable-id [value]
  (UUID/nameUUIDFromBytes (.getBytes (str value) StandardCharsets/UTF_8)))

(defn seal-id "The seal of wallet `wallet` (a uuid)." [wallet] (stable-id [:dvergr/wallet-seal wallet]))

(defn legacy-hold-id
  "The pooled hold an earlier `dvergr.resource` opened for `wallet`'s settled
   answers (no longer written): a seal still disposes of what it has."
  [wallet]
  (stable-id [:dvergr/hold wallet]))

(defn sweep-id "The consume of reservation `r`'s remainder." [r] (stable-id [:dvergr/reservation-sweep r]))
(defn hold-close-id "The consume of `wallet`'s legacy hold." [wallet] (stable-id [:dvergr/hold-close wallet]))
(defn return-id "The return of `wallet`'s remainder at its seal." [wallet] (stable-id [:dvergr/wallet-close-return wallet]))
(defn draw-return-id
  "The return, at `wallet`'s seal, of what it drew from `source`."
  [wallet source]
  (stable-id [:dvergr/wallet-close-draw-return wallet source]))

(def swept
  "Purposes of the closable wallets whose owner lives in one process (a
   Run, a fork world, an escrow): cold-start recovery seals what an earlier
   process left of them."
  #{:run :world :escrow})

(def durable
  "Purposes of the closable wallets that outlive their process (a pool):
   sealed only when their host closes them, never swept by cold-start
   recovery."
  #{:pool})

(def closable
  "Purposes of the wallets that end, and are sealed, when their owner ends
   (a durable wallet's owner is its host)."
  (into swept durable))

(def refund-required
  "Purposes whose new accounts must name where they refund."
  #{:run :world :pool :reservation})

(def exits #{:close :recovery})

(def schema
  [{:db/ident :dvergr.resource-account/refund-to
    :db/valueType :db.type/ref :db/cardinality :db.cardinality/one :db/index true}
   {:db/ident :dvergr.wallet-seal/id
    :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one :db/unique :db.unique/value}
   {:db/ident :dvergr.wallet-seal/wallet
    :db/valueType :db.type/ref :db/cardinality :db.cardinality/one :db/index true}
   {:db/ident :dvergr.wallet-seal/refund-to
    :db/valueType :db.type/ref :db/cardinality :db.cardinality/one}
   {:db/ident :dvergr.wallet-seal/exit
    :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one}
   ;; a wallet's funding chain, written with it (`dvergr.resource.ledger`)
   {:db/ident :dvergr.resource-account/draw-from
    :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   ;; a grant that is a draw: its destination's seal returns it first
   {:db/ident :dvergr.resource-transfer/draw
    :db/valueType :db.type/boolean :db/cardinality :db.cardinality/one :db/index true}])

(defn ensure-schema! [conn]
  (let [missing (remove #(d/entity @conn (:db/ident %)) schema)]
    (when (seq missing) (d/transact conn (vec missing))))
  conn)

;; ---------------------------------------------------------------------------
;; Reads over one db value

(defn- account-eid [db id]
  (:db/id (d/entity db (kontor/account-ref id))))

(defn- uuid-of [db eid]
  (when eid (:kontor.resource-account/id (d/entity db eid))))

(defn- purpose [db eid] (:dvergr.resource-account/purpose (d/entity db eid)))

(defn- refund-eid [db eid] (:db/id (:dvergr.resource-account/refund-to (d/entity db eid))))

(defn- balance
  "Posted resource-ledger balance of account `eid`, `{commodity-eid amount}`
   without zero coordinates (Kontor's own fold, on a db value)."
  [db eid]
  (into {}
        (remove (comp zero? val))
        (reduce (fn [out [_ commodity amount]] (update out commodity (fnil + 0M) amount))
                {}
                (d/q '[:find ?p ?commodity ?amount
                       :in $ ?account
                       :where
                       [?p :kontor.posting/account ?account]
                       [?p :kontor.posting/commodity ?commodity]
                       [?p :kontor.posting/amount ?amount]
                       [?p :kontor.posting/ledger ?ledger]
                       [?ledger :kontor.ledger/code "resource"]
                       [?p :kontor.posting/transaction ?tx]
                       [?tx :kontor.transaction/state :posted]]
                     db eid))))

(defn- refunders
  "Accounts whose `refund-to` is `eid`."
  [db eid]
  (d/q '[:find [?a ...] :in $ ?w :where [?a :dvergr.resource-account/refund-to ?w]] db eid))

(defn- seal-eid
  "The seal entity of wallet uuid `wallet`: found by its id, the one source
   of truth (`wallet-seal` reads the same)."
  [db wallet]
  (d/q '[:find ?s . :in $ ?id :where [?s :dvergr.wallet-seal/id ?id]] db (seal-id wallet)))

(defn- sealed? [db wallet-eid]
  (some? (some->> (uuid-of db wallet-eid) (seal-eid db))))

(defn- seal-value [db s]
  (let [e (d/entity db s)]
    {:id (:dvergr.wallet-seal/id e)
     :wallet (:kontor.resource-account/id (:dvergr.wallet-seal/wallet e))
     :refund-to (:kontor.resource-account/id (:dvergr.wallet-seal/refund-to e))
     :exit (:dvergr.wallet-seal/exit e)}))

(defn wallet-seal
  "The seal of wallet uuid `wallet` in `db`, or nil."
  [db wallet]
  (when-let [s (seal-eid db wallet)]
    (seal-value db s)))

(defn- draws-into
  "The draws into wallet `w` (an eid) in the order they were posted:
   `[[source-eid {symbol amount}] …]`."
  [db w]
  (->> (d/q '[:find ?t ?s ?symbol ?amount
              :in $ ?w
              :where
              [?t :dvergr.resource-transfer/draw true]
              [?t :kontor.resource-transfer/destination ?w]
              [?t :kontor.transaction/state :posted]
              [?t :kontor.resource-transfer/source ?s]
              [?p :kontor.posting/transaction ?t]
              [?p :kontor.posting/account ?w]
              [?p :kontor.posting/commodity ?c]
              [?c :kontor.commodity/symbol ?symbol]
              [?p :kontor.posting/amount ?amount]]
            db w)
       (reduce (fn [m [t s symbol amount]] (assoc-in m [[t s] symbol] amount)) {})
       (sort-by (comp first key))
       (mapv (fn [[[_ s] v]] [s v]))))

(defn- returned-to
  "What the posted returns from wallet `w` to wallet `s` (eids) moved:
   `{symbol amount}`."
  [db w s]
  (->> (d/q '[:find ?p ?symbol ?amount
              :in $ ?w ?s
              :where
              [?t :kontor.resource-transfer/kind :return]
              [?t :kontor.resource-transfer/source ?w]
              [?t :kontor.resource-transfer/destination ?s]
              [?t :kontor.transaction/state :posted]
              [?p :kontor.posting/transaction ?t]
              [?p :kontor.posting/account ?s]
              [?p :kontor.posting/commodity ?c]
              [?c :kontor.commodity/symbol ?symbol]
              [?p :kontor.posting/amount ?amount]]
            db w s)
       (reduce (fn [m [_ symbol amount]] (update m symbol (fnil + 0M) amount)) {})))

(defn- drawers
  "The wallets that drew from wallet `w` (an eid)."
  [db w]
  (d/q '[:find [?d ...]
         :in $ ?w
         :where
         [?t :dvergr.resource-transfer/draw true]
         [?t :kontor.resource-transfer/source ?w]
         [?t :kontor.resource-transfer/destination ?d]]
       db w))

(defn return-plan
  "Where a seal returns `balance` (`{symbol amount}`): to the sources of
   `draws` (`[[source vector] …]`, in the order they were drawn) in reverse
   order, each up to what that draw supplied, the rest to `destination`.
   `{destination vector}`, without empty vectors."
  [balance draws destination]
  (let [add (fn [a b] (merge-with + (or a {}) b))
        [left out] (reduce (fn [[left out] [source v]]
                             (let [give (into {} (keep (fn [[c n]]
                                                         (let [g (min n (get left c 0M))]
                                                           (when (pos? g) [c g]))))
                                              v)]
                               [(merge-with - left give) (update out source add give)]))
                           [balance {}] (reverse draws))
        left (into {} (filter (comp pos? val)) left)]
    (into {} (remove (comp empty? val))
          (cond-> out (seq left) (update destination add left)))))

(defn- members
  "`{:reservations [eid …] :children [eid …] :hold eid-or-nil}` of wallet `w`."
  [db w]
  (let [by (group-by #(if (= :reservation (purpose db %)) :reservations
                          (if (contains? closable (purpose db %)) :children :other))
                     (refunders db w))]
    {:reservations (vec (:reservations by))
     :children (vec (:children by))
     :hold (account-eid db (legacy-hold-id (uuid-of db w)))}))

(defn sample
  "What a seal of wallet uuid `wallet` would dispose of, read from one db
   value: nil when its account does not exist."
  [db wallet]
  (when-let [w (account-eid db wallet)]
    (let [{:keys [reservations children hold]} (members db w)
          symbol (fn [c] (:kontor.commodity/symbol (d/entity db c)))
          vector (fn [eid] (into {} (comp (filter (comp pos? val)) (map (fn [[c n]] [(symbol c) n])))
                                 (balance db eid)))]
      {:wallet wallet
       :purpose (purpose db w)
       :refund-to (uuid-of db (refund-eid db w))
       :balance (vector w)
       :reservations (into {} (map (fn [r] [(uuid-of db r) (vector r)])) reservations)
       :hold (when hold (vector hold))
       ;; a source sealed already takes nothing back (it cannot be: it
       ;; seals after its drawers); its share goes to the refund-to
       :draws (into [] (comp (remove (comp #(sealed? db %) first))
                             (map (fn [[s v]] [(uuid-of db s) v])))
                    (draws-into db w))
       :children-open (into #{} (comp (remove #(sealed? db %)) (map #(uuid-of db %)))
                            (concat children (drawers db w)))
       :seal (wallet-seal db wallet)})))

;; ---------------------------------------------------------------------------
;; The seal transaction

(defn seal-tx-data
  "tx-data of the seal of `sample` with `exit`, refunding to `destination`
   (a uuid, or nil when nothing is returned): one transfer per positive leg,
   then the seal entity."
  [{:keys [wallet reservations hold balance draws]} exit destination now]
  (let [legs (concat
              (for [[r v] (sort-by (comp str key) reservations) :when (seq v)]
                {:id (sweep-id r) :kind :consume :source (kontor/account-ref r)
                 :destination kontor/sink-account :resources v})
              (when (seq hold)
                [{:id (hold-close-id wallet) :kind :consume
                  :source (kontor/account-ref (legacy-hold-id wallet))
                  :destination kontor/sink-account :resources hold}])
              (when (seq balance)
                (for [[dest v] (sort-by (comp str key) (return-plan balance draws destination))]
                  {:id (if (= dest destination) (return-id wallet) (draw-return-id wallet dest))
                   :kind :return :source (kontor/account-ref wallet)
                   :destination (kontor/account-ref dest) :resources v})))]
    (into (vec (mapcat (fn [i leg]
                         (kontor/transfer-tx-data (assoc leg :tx-tempid (str "seal-leg-" i)
                                                         :effective-date now)))
                       (range) legs))
          [(cond-> {:dvergr.wallet-seal/id (seal-id wallet)
                    :dvergr.wallet-seal/wallet (kontor/account-ref wallet)
                    :dvergr.wallet-seal/exit exit}
             destination (assoc :dvergr.wallet-seal/refund-to (kontor/account-ref destination)))])))

(defn seal!
  "Seal wallet uuid `wallet` on `conn` with `exit` (`:close` or `:recovery`).
   It refunds to its `refund-to`; a historical wallet without one refunds to
   `destination` (a Room root). Returns `{:status :committed|:duplicate
   :seal s}`, or `{:status :absent}` when the account never came to exist.
   Throws `::seal-children-open` while a child is unsealed, `::seal-conflict`
   when a sealed wallet is asked for another destination, and whatever the
   writer refused (a stale sample): the caller samples again."
  [conn {:keys [wallet exit destination]}]
  (when-not (contains? exits exit)
    (throw (ex-info "Unknown seal exit" {:type ::invalid-exit :exit exit})))
  (let [{:keys [seal refund-to children-open balance] :as s} (sample @conn wallet)
        dest (or refund-to destination)
        duplicate (fn [seal]
                    (when (and destination (nil? refund-to) (not= destination (:refund-to seal)))
                      (throw (ex-info "The wallet was sealed to another destination"
                                      {:type ::seal-conflict :wallet wallet :seal seal
                                       :requested destination})))
                    {:status :duplicate :seal seal})]
    (cond
      (nil? s) {:status :absent}
      seal (duplicate seal)
      (seq children-open)
      (throw (ex-info "A wallet seals after the wallets that refund to it"
                      {:type ::seal-children-open :wallet wallet :children children-open}))
      (and (seq balance) (nil? dest))
      (throw (ex-info "A wallet with a balance needs a refund destination"
                      {:type ::no-refund-destination :wallet wallet}))
      :else
      (try
        (gate/transact-with-validation conn (seal-tx-data s exit dest (Date.)))
        {:status :committed :seal (wallet-seal @conn wallet)}
        (catch Throwable error
          (if-let [seal (wallet-seal @conn wallet)]
            (duplicate seal)
            (throw error)))))))

;; ---------------------------------------------------------------------------
;; Cold-start recovery (design v4 §7): what a crash or an earlier process left

(defn- vector-of
  "`account`'s positive balance by commodity symbol, or {} (also absent)."
  [db id]
  (if-let [eid (account-eid db id)]
    (into {} (comp (filter (comp pos? val))
                   (map (fn [[c n]] [(:kontor.commodity/symbol (d/entity db c)) n])))
          (balance db eid))
    {}))

(defn recovery-plan
  "What `recover!` would do to ledger `db`: `:forfeit` [[reservation
   vector]], `:root-holds` [[root vector]] and `:seal` [[wallet destination
   returned-vector]], leaves first, and `:durable` [[wallet refund-to]], the
   unsealed `durable` wallets it keeps open. Pure: one db value."
  [db default-root]
  (let [accts (d/q '[:find ?id ?p :where
                     [?a :kontor.resource-account/id ?id]
                     [?a :dvergr.resource-account/purpose ?p]] db)
        by-p (reduce (fn [m [id p]] (update m p (fnil conj []) id)) {} accts)
        refund (fn [w] (uuid-of db (refund-eid db (account-eid db w))))
        forfeit (vec (for [r (:reservation by-p)
                           :let [v (vector-of db r)]
                           :when (seq v)]
                       [r v]))
        root-holds (vec (for [root (:room by-p)
                              :let [v (vector-of db (legacy-hold-id root))]
                              :when (seq v)]
                          [root v]))
        unsealed (fn [purposes]
                   (into #{} (comp (mapcat #(get by-p %))
                                   (remove #(sealed? db (account-eid db %))))
                         purposes))
        open (unsealed swept)
        children (reduce (fn [m w] (if-let [p (refund w)] (update m p (fnil conj #{}) w) m)) {} open)
        ;; a wallet drawn from seals after the wallets that drew from it
        children (reduce (fn [m [s w]] (if (contains? open w) (update m s (fnil conj #{}) w) m))
                         children
                         (d/q '[:find ?sid ?did :where
                                [?t :dvergr.resource-transfer/draw true]
                                [?t :kontor.resource-transfer/source ?s]
                                [?s :kontor.resource-account/id ?sid]
                                [?t :kontor.resource-transfer/destination ?d]
                                [?d :kontor.resource-account/id ?did]] db))
        order (loop [done [] left open]
                (if (empty? left)
                  done
                  (let [sealed (set done)
                        ready (filter #(every? sealed (get children %)) left)]
                    (if (empty? ready)
                      (into done left)   ; a cycle cannot be: refund edges follow funding
                      (recur (into done (sort-by str ready)) (remove (set ready) left))))))]
    {:forfeit forfeit
     :root-holds root-holds
     ;; a historical wallet (no refund-to) refunds to the admitting Room's
     ;; root: its provenance is not derived (design v4 §7)
     :seal (mapv (fn [w] [w (or (refund w) default-root) (vector-of db w)]) order)
     ;; kept open with its balance; what dead drawers return reaches it
     :durable (mapv (fn [w] [w (refund w)]) (sort-by str (unsealed durable)))}))

(defn plan-summary
  "Counts and totals of a recovery `plan`, for the log."
  [{:keys [forfeit root-holds seal durable]}]
  (let [total #(apply merge-with + {} (map second %))]
    {:reservations-forfeited (count forfeit) :forfeited (total forfeit)
     :root-holds-consumed (count root-holds) :consumed (total root-holds)
     :wallets-sealed (count seal) :returned (apply merge-with + {} (map #(nth % 2) seal))
     :durable-kept (count durable)}))

(defn recover!
  "The cold-start recovery of ledger `conn` (never a fork's branch): consume
   each dead reservation's remaining balance (a crash forfeits it) and each
   Room root's leftover pooled hold, under stable ids, then seal every
   unsealed `swept` wallet, leaves first, zero ones in batched transactions,
   a historical one (no refund-to) refunding to `default-root`, the
   admitting Room's root. A `durable` wallet stays open with its balance.
   It runs under the ledger's
   recovery fence (`dvergr.resource.recovery`): nothing else of the ledger
   runs, so the plan holds until its last commit. `log-plan!` gets the
   plan's summary before anything is written. Returns that summary, with
   `:durable` [[wallet refund-to]], the wallets kept open, whose custody
   the barrier restores (`dvergr.resource.recovery`)."
  [conn {:keys [default-root log-plan!]}]
  (when-not (= :db (get-in @conn [:config :branch] :db))
    (throw (ex-info "Ledger recovery never runs on a fork's branch"
                    {:type ::fork-branch :branch (get-in @conn [:config :branch])})))
  (let [plan (recovery-plan @conn default-root)]
    (log-plan! (plan-summary plan))
    (doseq [[r v] (:forfeit plan)]
      (kontor/transfer! conn {:id (sweep-id r) :kind :consume :source (kontor/account-ref r)
                              :destination kontor/sink-account :resources v}))
    (doseq [[root v] (:root-holds plan)]
      (kontor/transfer! conn {:id (stable-id [:dvergr/root-hold-sweep root]) :kind :consume
                              :source (kontor/account-ref (legacy-hold-id root))
                              :destination kontor/sink-account :resources v}))
    ;; leaves first: a wallet is sealed after every wallet refunding to it;
    ;; the zero ones (nothing to move) go in batches
    (loop [[w & more :as ws] (:seal plan) batch []]
      (let [flush! (fn [] (when (seq batch)
                            (gate/transact-with-validation
                             conn (vec (mapcat (fn [[s dest]] (seal-tx-data s :recovery dest (Date.))) batch)))))]
        (if (empty? ws)
          (flush!)
          (let [[w dest] w
                db @conn
                s (sample db w)
                zero? (and (empty? (:balance s)) (every? empty? (vals (:reservations s)))
                           (empty? (:hold s)))
                children-in-batch? (some (set (map (comp :wallet first) batch)) (:children-open s))]
            (cond
              (:seal s) (recur more batch)
              ;; a child sealing in this batch: commit the batch first
              (and zero? (not children-in-batch?) (< (count batch) 100)) (recur more (conj batch [s dest]))
              :else (do (flush!)
                        (seal! conn {:wallet w :exit :recovery :destination dest})
                        (recur more [])))))))
    (assoc (plan-summary plan) :durable (:durable plan))))

;; ---------------------------------------------------------------------------
;; The writer-side predicate

(def ^:private purge-ops
  #{:db/purge :db.purge/entity :db.purge/attribute :db.history.purge/before})

(defn- attr [db a] (if (keyword? a) a (:db/ident (d/entity db a))))

(defn- watched? [a]
  (or (contains? #{:kontor.posting/account :kontor.resource-account/id
                   :dvergr.resource-account/refund-to :dvergr.resource-account/purpose} a)
      (contains? #{:dvergr.resource-account/draw-from :dvergr.resource-transfer/draw} a)
      (= "dvergr.wallet-seal" (namespace a))))

(defn- refuse! [message data]
  (throw (ex-info message (assoc data :type ::violation))))

(defn- check-seal!
  "A seal added for wallet `w` in this transaction: its post-state."
  [db-after s]
  (let [{:keys [id]} (seal-value db-after s)
        e (d/entity db-after s)
        w (:db/id (:dvergr.wallet-seal/wallet e))
        wallet (uuid-of db-after w)
        own-refund (refund-eid db-after w)
        seal-refund (:db/id (:dvergr.wallet-seal/refund-to e))
        {:keys [reservations children hold]} (when w (members db-after w))
        sink (account-eid db-after kontor/sink-id)]
    (when-not (and w wallet (= id (seal-id wallet)) (contains? closable (purpose db-after w))
                   (contains? exits (:dvergr.wallet-seal/exit e)))
      (refuse! "A seal names a closable wallet, by its own id" {:seal id :wallet wallet}))
    (doseq [m (cond-> (conj reservations w) hold (conj hold))
            :when (seq (balance db-after m))]
      (refuse! "A sealed wallet's members are empty" {:wallet wallet :member (uuid-of db-after m)}))
    (doseq [c (concat children (drawers db-after w)) :when (not (sealed? db-after c))]
      (refuse! "A wallet seals after the wallets that refund to it or drew from it"
               {:wallet wallet :child (uuid-of db-after c)}))
    (if own-refund
      (when-not (= own-refund seal-refund)
        (refuse! "A seal refunds to the wallet's own refund-to" {:wallet wallet}))
      (when (and seal-refund (not= :room (purpose db-after seal-refund)))
        (refuse! "A historical wallet refunds to a Room root" {:wallet wallet})))
    ;; a source that is not its refund-to gets back at most what the wallet
    ;; drew from it (every return to it so far, this seal's included)
    (let [drawn (reduce (fn [m [s v]] (update m s #(merge-with + (or % {}) v))) {} (draws-into db-after w))]
      (doseq [[s v] drawn
              :when (not= s seal-refund)
              [symbol n] (returned-to db-after w s)
              :when (> n (get v symbol 0M))]
        (refuse! "A seal returns to a source at most what the wallet drew from it"
                 {:wallet wallet :source (uuid-of db-after s) :symbol symbol
                  :drawn (get v symbol 0M) :returned n}))
      ;; the legs this seal may post
      ;; it returns to its refund-to, and to the wallets it drew from
      {:consume (into #{} (cond-> reservations hold (conj hold)))
       :return {w (into #{seal-refund} (keys drawn))}
       :sink sink})))

(defn validate-report!
  "The seal predicate over one resolved transaction report (see the ns doc).
   It returns at once unless the transaction touches postings, accounts,
   refund edges or seals, or purges history."
  [{:keys [db-before db-after tx-data] :as report}]
  (let [tx-ops (:datahike/tx-ops report)
        purge? (some purge-ops tx-ops)
        datoms (when (or purge? (some #(watched? (attr db-after (:a %))) tx-data))
                 (mapv (fn [dt] {:e (:e dt) :v (:v dt) :added (:added dt) :attr (attr db-after (:a dt))})
                       tx-data))]
    (when (or purge? (seq datoms))
      (let [by-attr (group-by :attr datoms)
            added (fn [a] (filter :added (by-attr a)))
            new-account? (fn [e] (nil? (:kontor.resource-account/id (d/entity db-before e))))]
        ;; seal facts never change
        (doseq [dt datoms
                :when (= "dvergr.wallet-seal" (namespace (:attr dt)))]
          (when (or (not (:added dt))
                    (:dvergr.wallet-seal/id (d/entity db-before (:e dt))))
            (refuse! "Seal facts are immutable" {:entity (:e dt)})))
        ;; a purge may leave no retraction datom: every established seal
        ;; fact and refund edge (entity, attribute, value, transaction) must
        ;; survive it
        (when purge?
          (let [facts (fn [db] (into #{}
                                     (mapcat (fn [a] (map (juxt :e :a :v :tx) (d/datoms db :aevt a))))
                                     (cons :dvergr.resource-account/refund-to (map :db/ident schema))))]
            (when-not (every? (facts db-after) (facts db-before))
              (refuse! "Seal facts are immutable" {:purge true}))))
        ;; refund edges: from a closable wallet or a reservation, written
        ;; with it and never changed, to a wallet that existed before this
        ;; transaction (so no edges of one transaction form a cycle) and is
        ;; not sealed
        (doseq [dt (by-attr :dvergr.resource-account/refund-to)
                :let [target (d/entity db-before (:v dt))]]
          (when (or (not (:added dt)) (not (new-account? (:e dt))))
            (refuse! "A wallet's refund-to is written with it and never changed" {:account (:e dt)}))
          (when-not (contains? (conj closable :reservation) (purpose db-after (:e dt)))
            (refuse! "A refund edge starts at a closable wallet or a reservation" {:account (:e dt)}))
          (when-not (and (:kontor.resource-account/id target)
                         (= :wallet (:kontor.resource-account/kind target))
                         (contains? (conj closable :room) (:dvergr.resource-account/purpose target)))
            (refuse! "A refund edge points to a Room root or a closable wallet that exists already"
                     {:account (:e dt)}))
          (when (or (sealed? db-before (:v dt)) (sealed? db-after (:v dt)))
            (refuse! "A refund edge points to an existing unsealed wallet" {:account (:e dt)})))
        ;; a funding chain is written with its wallet and never changed
        (doseq [dt (by-attr :dvergr.resource-account/draw-from)]
          (when (or (not (:added dt)) (not (new-account? (:e dt)))
                    (not (contains? closable (purpose db-after (:e dt)))))
            (refuse! "A wallet's funding chain is written with it and never changed" {:account (:e dt)})))
        ;; a draw mark is written with its own new grant into a closable
        ;; wallet, and never changed
        (doseq [dt (by-attr :dvergr.resource-transfer/draw)
                :let [t (d/entity db-after (:e dt))]]
          (when (or (not (:added dt)) (not (true? (:v dt)))
                    (:kontor.resource-transfer/id (d/entity db-before (:e dt)))
                    (not= :grant (:kontor.resource-transfer/kind t))
                    (not (contains? closable (purpose db-after (:db/id (:kontor.resource-transfer/destination t))))))
            (refuse! "A draw is marked with its own grant into a closable wallet, never changed" {:transfer (:e dt)})))
        (doseq [dt (added :kontor.resource-account/id)
                :let [e (:e dt) p (purpose db-after e)]
                :when (new-account? e)]
          (when (= :hold p)
            (refuse! "No pooled hold is opened any more" {:account (:v dt)}))
          (when (and (contains? refund-required p) (nil? (refund-eid db-after e)))
            (refuse! "A closable wallet or reservation names where it refunds" {:account (:v dt) :purpose p})))
        ;; nothing is posted to a sealed member; nothing is held
        (doseq [dt (added :kontor.posting/account)
                :let [a (:v dt) p (purpose db-after a)]]
          (when (or (sealed? db-before a)
                    (and (= :reservation p) (some->> (refund-eid db-after a) (sealed? db-before))))
            (refuse! "Nothing is posted to a sealed wallet" {:account (uuid-of db-after a)}))
          (when (and (= :hold p) (pos? (:kontor.posting/amount (d/entity db-after (:e dt)))))
            (refuse! "Nothing is held any more" {:account (uuid-of db-after a)})))
        ;; a seal's post-state, and no leg but its own
        (let [seals (distinct (map :e (added :dvergr.wallet-seal/id)))]
          (when (seq seals)
            (let [allowed (mapv #(check-seal! db-after %) seals)
                  consume (into #{} (mapcat :consume) allowed)
                  returns (into {} (map :return) allowed)
                  sink (:sink (first allowed))
                  transfers (distinct (map :e (added :kontor.resource-transfer/id)))]
              (doseq [t transfers
                      :let [te (d/entity db-after t)
                            kind (:kontor.resource-transfer/kind te)
                            source (:db/id (:kontor.resource-transfer/source te))
                            dest (:db/id (:kontor.resource-transfer/destination te))]]
                (when-not (or (and (= :consume kind) (contains? consume source) (= sink dest))
                              (and (= :return kind) (contains? (get returns source) dest)))
                  (refuse! "A seal posts only its own legs" {:transfer (:kontor.resource-transfer/id te)}))))))))
    report))
