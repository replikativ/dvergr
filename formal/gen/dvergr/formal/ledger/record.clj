(ns dvergr.formal.ledger.record
  "Test-only recorder for the Stage 0a ledger oracle (formal/README.md, \"The oracle\").

  Runs on dvergr's test classpath, never in production. Two observation points:

  - Writer side: a Datahike listener on every connection the scenario opens (installed by
    wrapping `datahike.api/connect`). Listeners run on the writer before the caller's
    transaction promise is delivered, so their order is the commit order. Each report's
    resource facts (new commodities, new wallets, transfer receipts) and environment facts
    (new chats and Runs, a Run turning terminal) are read from that report's own `db-after`,
    with every resource account's balance and a `read-view` agreement flag.
  - Caller side: the store protocol `PResourceStore`. The three accessors through which dvergr
    reaches it (`dvergr.resource/resource-store!`, `dvergr.system.forks/ledger-store`,
    `dvergr.resource.authority/store!`) return a delegating wrapper, as
    test/dvergr/model/reservation_test.clj's `with-transfer-fault` does. Per call it logs the
    route (which accessor reached the store), the intent, the actor's entity and the instant at
    entry, and the outcome class at exit. That test's own wrapper is pointed at this
    recorder, so the recorder sits between the fault and the store: it sees the store's real
    outcome, and the fault (a lost acknowledgement) happens outside it.

  A call that commits nothing is classified by evidence, never by default: Kontor's status for a
  transfer or allocation, and for an :open or :unit call the wallet's or commodity's facts before
  and after (equal: a duplicate; else unexplained). Each commit carries Datahike's transaction
  instant, the oracle's clock.

  `normalize` merges both into the fixture format (`write-fixtures!`): a call that committed sits
  at its commit's position; a direct write without a protocol call (Room installation, tests
  that call Kontor on a connection) is reconstructed from its transaction. Identities are
  trace-local Nats (source 0, sink 1), as are wallet names and unit definitions (name and
  precision); amounts stay exact decimals; dates are epoch milliseconds."
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [clojure.test :as t]
            [datahike.api :as d]
            [dvergr.resource.ledger :as ledger]
            [dvergr.room.store :as store]
            [kontor.actor :as actor]
            [kontor.money :as money]
            [kontor.resource :as kontor]))

;; ---------------------------------------------------------------------------
;; Raw log

(def ^:private log (atom []))
(def ^:private call-seq (atom 0))

(defn- emit! [e] (swap! log conj e) nil)

(defn- store-key [db]
  (let [cfg (:config db)]
    [(str (get-in cfg [:store :id])) (or (:branch cfg) :db)]))

(def ^:private resource-nss #{"kontor.resource-account" "kontor.resource-transfer" "kontor.commodity"
                              "dvergr.resource-account"})
(def ^:private terminal #{:completed :failed :cancelled})

(defn- attr
  "One attribute of an entity, nil when the schema lacks it (a store before its installation)."
  [db a eid]
  (try (get (d/pull db [a] eid) a) (catch Throwable _ nil)))

(defn- owner-ref [db eid]
  (when eid
    (if-let [r (attr db :run/id eid)] [:run r]
      (if-let [c (attr db :chat/id eid)] [:chat c] [:entity eid]))))

(defn- balances [db]
  (let [conn (atom db)
        ids (d/q '[:find [?id ...] :where [_ :kontor.resource-account/id ?id]] db)
        bal (into {} (map (fn [id] [id (kontor/balance conn (kontor/account-ref id))])) ids)
        ;; nil before dvergr's purpose schema is installed (Kontor's own installation)
        view (try (:accounts (ledger/read-view conn)) (catch Throwable _ nil))]
    {:bal bal
     :view-ok (when view (every? (fn [id] (= (get bal id) (get-in view [id :balance] {}))) ids))}))

(defn- tx-items [{:keys [db-before db-after tx-data]}]
  (let [added (filter :added tx-data)
        attrs (set (map :a added))
        conn (atom db-after)
        ;; a commodity installed or redefined (Kontor's install-unit! upserts its name and precision)
        units (for [e (distinct (for [dt added :when (#{:kontor.commodity/symbol :kontor.commodity/name
                                                        :kontor.commodity/precision} (:a dt))]
                                  (:e dt)))]
                [:unit {:symbol (attr db-after :kontor.commodity/symbol e)
                        :name (attr db-after :kontor.commodity/name e)
                        :precision (attr db-after :kontor.commodity/precision e)}])
        accts (for [dt added :when (= :kontor.resource-account/id (:a dt))
                    :let [e (:e dt)]]
                [:account {:id (:v dt) :kind (attr db-after :kontor.resource-account/kind e)
                           :purpose (attr db-after :dvergr.resource-account/purpose e)
                           :name (attr db-after :kontor.account/name e)
                           :owner (owner-ref db-after (:db/id (attr db-after :kontor.resource-account/owner e)))}])
        xfers (for [dt added :when (= :kontor.resource-transfer/id (:a dt))]
                [:xfer (dissoc (kontor/receipt conn (:v dt)) :transaction)])
        env (concat
             (for [dt added :when (= :chat/id (:a dt))] [:born (:v dt) false false])
             (for [dt added :when (= :run/id (:a dt))
                   :let [st (attr db-after :run/status (:e dt))]]
               [:born (:v dt) true (boolean (terminal st))])
             (for [dt added :when (= :run/status (:a dt))
                   :let [rid (attr db-after :run/id (:e dt))
                         before (attr db-before :run/status (:e dt))]
                   :when (and before (not= (boolean (terminal before)) (boolean (terminal (:v dt)))))]
               [(if (terminal (:v dt)) :ends :unends) rid]))]
    {:items (vec (concat units accts xfers))
     :env (vec env)
     ;; the writer's clock: the instant Datahike stamped on this transaction
     :at (some (fn [dt] (when (= :db/txInstant (:a dt)) (.getTime ^java.util.Date (:v dt)))) tx-data)
     :resource? (boolean (some #(resource-nss (namespace %)) (keep #(when (keyword? %) %) attrs)))}))

(defn- on-tx [report]
  (try
    (let [{:keys [items env resource? at] :as r} (tx-items report)]
      (when (or (seq items) (seq env))
        (emit! (merge {:ev :tx :store (store-key (:db-after report))
                       :tx (:max-tx (:db-after report)) :at at
                       :items items :env env}
                      (when resource? (balances (:db-after report)))))))
    (catch Throwable e (emit! {:ev :tx-error :error (ex-message e)}))))

(defn- listen! [conn] (d/listen conn ::recorder on-tx) conn)

;; ---------------------------------------------------------------------------
;; Outcome classes (the model's result codes, dvergr.formal.ledger.state)

(defn classify
  "The outcome class of an exception thrown by a resource store call."
  [e]
  (let [{t :type :as data} (ex-data e) m (str (ex-message e))]
    (cond
      (#{:kontor.resource/idempotency-conflict :dvergr.resource.ledger/purpose-conflict} t) :conflict
      (#{:kontor.resource/invalid-vector :dvergr.resource.ledger/invalid-purpose} t) :refused-shape
      ;; the same keyword from the gate (with the transfer it checked) and from the builder
      (= t :kontor.resource/invalid-transfer) (if (or (:transfer data) (:violations data))
                                                :refused-route :refused-shape)
      (= t :kontor.resource/account-not-found) :refused-route
      (= t :kontor.resource/insufficient) :refused-insufficient
      (= t :kontor.resource/immutable-history) :refused-exists
      (= t :room-store/invalid-run-resource-allocation) :refused-run
      (= t :room-store/terminal-run-resource-allocation) :refused-terminal
      (= t :kontor.resource/owner-not-found) :refused-unknown
      (and (nil? t) (str/starts-with? m "Nothing found for entity id")) :refused-unknown
      :else [:unexplained t m])))

;; ---------------------------------------------------------------------------
;; The protocol wrapper

(defn- snapshot
  "What an :open or :unit call could change: the wallet's or the commodity's facts (nil if absent).
  A call that commits nothing must leave it equal; only then is it a duplicate."
  [db op intent]
  (try (case op
         :open (d/pull db '[*] [:kontor.resource-account/id (:id (:wallet intent))])
         :unit (d/pull db '[*] [:kontor.commodity/symbol (:symbol (:unit intent))])
         nil)
       (catch Throwable _ nil)))

(defn- actor-eid
  "The entity a request's :actor names, as Kontor resolves it on replay (`requested-receipt`)."
  [db x]
  (when (some? (:actor x))
    (or (actor/resolve-actor db (:actor x)) [:unresolved-actor (pr-str (:actor x))])))

(defn- call! [st route op intent f]
  (let [n (swap! call-seq inc)
        db @(:conn st)
        sk (store-key db)
        called (System/currentTimeMillis)
        pre (snapshot db op intent)
        actor (some->> (:xfer intent) (actor-eid db))]
    (emit! (cond-> {:ev :call :n n :op op :route route :store sk :intent intent :called called}
             actor (assoc :actor-eid actor)))
    (try
      (let [r (f)]
        (emit! {:ev :ret :n n :status (if (map? r) (:status r) :ok)
                :unchanged (= pre (snapshot @(:conn st) op intent))})
        r)
      (catch Throwable e
        (emit! {:ev :ret :n n :error (classify e)})
        (throw e)))))

(def ^:private wrappers (java.util.WeakHashMap.))

(def ^:private delegated
  "Every store protocol DatahikeStore implements: the wrapper delegates them, so a caller that
  also needs the Room side of the store (`allocate-run!` loads the Run) is unaffected."
  '[store/PRoomStore store/PRunSavepointStore store/PMessageBatchStore store/PResourceReadView
    store/PAttentionStore store/PAttemptStore store/PBoundedAttemptStore store/PReviewStore
    store/PFactFeed store/PScorecardStore store/PBoundedScorecardStore])

(defmacro ^:private delegating-reify
  "reify `delegated` (each method calls the same method on `target`) plus the given bodies."
  [target & own]
  `(reify
     ~@(mapcat
        (fn [p]
          (let [proto @(resolve p)]
            (cons p
                  (for [[m {:keys [arglists]}] (:sigs proto)
                        args arglists
                        :let [syms (vec (cons '_ (map #(symbol (str "a" %)) (range (dec (count args))))))]]
                    `(~(symbol (name m)) ~syms (~(symbol "dvergr.room.store" (name m)) ~target ~@(rest syms)))))))
        delegated)
     ~@own))

(defn recording
  "A store that logs every PResourceStore call to `st` (tagged with the `route` that reached it)
  and delegates everything."
  [st route]
  (locking wrappers
    (let [by-route (or (.get wrappers st) (let [m (atom {})] (.put wrappers st m) m))]
      (or (get @by-route route)
          (let [w (delegating-reify st
                    store/PResourceStore
                    (-open-resource-wallet! [_ spec] (call! st route :open {:wallet spec} #(store/-open-resource-wallet! st spec)))
                    (-install-resource-unit! [_ spec] (call! st route :unit {:unit spec} #(store/-install-resource-unit! st spec)))
                    (-allocate-resource-wallet! [_ wallet xfer]
                      (call! st route :alloc {:wallet wallet :xfer xfer} #(store/-allocate-resource-wallet! st wallet xfer)))
                    (-resource-balance [_ account] (store/-resource-balance st account))
                    (-transfer-resources! [_ spec] (call! st route :xfer {:xfer spec} #(store/-transfer-resources! st spec)))
                    (-resource-receipt [_ id] (store/-resource-receipt st id)))]
            (swap! by-route assoc route w)
            w)))))

(defn- wrap-accessor [[v route]]
  (let [orig @v] [v (fn [& args] (recording (apply orig args) route))]))

(defn with-recorder
  "Run `f` with the recorder installed (plus `extra` redefinitions); returns the raw log."
  [extra f]
  (reset! log [])
  (let [connect d/connect
        fault (some-> (resolve 'dvergr.model.reservation-test/with-transfer-fault))
        redefs (into {#'d/connect (fn [& args] (listen! (apply connect args)))}
                     (map wrap-accessor)
                     [[#'dvergr.resource/resource-store! :resource]
                      [(requiring-resolve 'dvergr.system.forks/ledger-store) :fork]
                      [(requiring-resolve 'dvergr.resource.authority/store!) :authority]])
        redefs (cond-> redefs
                 ;; the test's own fault wrapper delegates to `(:store room)`: point it at the recorder
                 fault (assoc fault (let [orig @fault]
                                      (fn [room flt g] (orig (assoc room :store (recording (:store room) :resource)) flt g)))))]
    (with-redefs-fn (merge redefs extra) f)
    @log))

(defn run-test-var
  "Run one test var (with its namespace's fixtures) under the recorder; returns
  {:log raw-log :counters clojure.test counters}."
  ([v] (run-test-var v {}))
  ([v extra]
  (let [counters (ref t/*initial-report-counters*)
        lg (with-recorder extra #(binding [t/*report-counters* counters] (t/test-vars [v])))]
    {:log lg :counters @counters})))

;; ---------------------------------------------------------------------------
;; Normalization

(defn- interner [init]
  (let [m (atom init)]
    (fn [x] (when (some? x)
              (or (get @m x) (let [n (count @m)] (swap! m assoc x n) n))))))

(defn- canon-ref
  "An account reference as dvergr passes it: a lookup ref, the source/sink keyword idents, or an eid."
  [ref]
  (cond (and (vector? ref) (= :kontor.resource-account/id (first ref))) (second ref)
        (uuid? ref) ref
        :else [:ref ref]))

(defn- canon-owner [o]
  (cond (nil? o) nil
        (and (vector? o) (#{:run/id :chat/id} (first o))) (second o)
        (and (vector? o) (#{:run :chat} (first o))) (second o)
        :else [:unsupported-owner o]))

(defn- amount [x]
  (try (money/->amount x) (catch Throwable _ [:uncoercible (pr-str x)])))

(defn- canon-vec [resources sym]
  (when (map? resources)
    (vec (for [[k v] resources]
           [(sym (if (keyword? k) (name k) k)) (amount v)]))))

(defn normalize
  "Merge the raw log of one physical store into fixture events (see the namespace doc)."
  [raw sk]
  (let [ident (interner {kontor/source-id 0 kontor/sink-id 1})
        sym (interner {})
        ;; wallet names and unit definitions: trace-local Nats (a name 0 is none)
        nm (interner {::none 0})
        udef (interner {})
        ;; dates are epoch milliseconds
        date #(when % (.getTime ^java.util.Date %))
        actor-id (fn [eid] (cond (nil? eid) nil (vector? eid) eid :else (ident [:entity eid])))
        intent-xfer (fn [x eid]
                      (cond-> {:id (ident (:id x)) :kind (:kind x)
                               :src (ident (canon-ref (:source x))) :dst (ident (canon-ref (:destination x)))
                               :vec (canon-vec (:resources x) sym)
                               :actor (actor-id eid)}
                        (contains? x :effective-date) (assoc :eff (date (:effective-date x)))
                        (contains? x :posted-at) (assoc :posted (date (:posted-at x)))))
        rcpt-xfer (fn [r] {:id (ident (:id r)) :kind (:kind r) :src (ident (:source r)) :dst (ident (:destination r))
                           :vec (canon-vec (:resources r) sym) :actor (actor-id (:actor r))
                           :eff (date (:effective-date r)) :posted (date (:posted-at r))})
        ;; Kontor names a wallet `(or name (str id))`
        wallet (fn [w] {:id (ident (:id w)) :purpose (:purpose w) :owner (some-> (canon-owner (:owner w)) ident)
                        :name (nm (or (:name w) (str (:id w))))})
        unit-def (fn [u] (let [n (or (:name u) (:symbol u)) p (long (:precision u 0))]
                           {:unit (sym (:symbol u)) :name n :precision p :def (udef [n p])}))
        bal (fn [b] (into (sorted-map) (for [[a v] b] [(ident a) (into (sorted-map) (for [[c x] v] [(sym c) x]))])))
        env (fn [[tag id & more]] (into [tag (ident id)] more))
        mine? (fn [e] (= sk (:store e)))
        raw (filter #(or (#{:ret :tx-error} (:ev %)) (mine? %)) raw)
        calls (into {} (keep (fn [e] (when (= :call (:ev e)) [(:n e) e]))) raw)
        rets (into {} (keep (fn [e] (when (and (= :ret (:ev e)) (calls (:n e))) [(:n e) e]))) raw)
        ;; the key a call's commit carries
        call-keys (fn [{:keys [op intent]}]
                    (case op
                      :xfer #{[:xfer (:id (:xfer intent))]}
                      :alloc #{[:xfer (:id (:xfer intent))] [:account (:id (:wallet intent))]}
                      :open #{[:account (:id (:wallet intent))]}
                      :unit #{[:unit (:symbol (:unit intent))]}))
        item-key (fn [[tag x]] (case tag :xfer [:xfer (:id x)] :account [:account (:id x)] :unit [:unit (:symbol x)]))
        tx-no (atom -1)
        open-calls (atom {})
        committed (atom #{})
        out (atom [])
        call-event (fn [c r commit]
                     (let [{:keys [op intent route called]} c
                           result (cond commit :committed
                                        (:error r) (:error r)
                                        ;; Kontor's own word for a replay
                                        (#{:xfer :alloc} op) (if (= :duplicate (:status r))
                                                               :duplicate
                                                               [:unexplained-status (:status r)])
                                        ;; an :open or :unit without a commit: a duplicate only if it
                                        ;; left the wallet's or commodity's facts as they were
                                        (:unchanged r) :duplicate
                                        :else [:unexplained-status (:status r) :changed])
                           rcpt (some (fn [[tag x]] (when (= :xfer tag) x)) (:items commit))
                           unit (some (fn [[tag x]] (when (= :unit tag) x)) (:items commit))]
                       (cond-> {:via :store :route route :op op :result result :called called}
                         (#{:xfer :alloc} op) (assoc :xfer (intent-xfer (:xfer intent) (:actor-eid c)))
                         (#{:open :alloc} op) (assoc :wallet (wallet (:wallet intent)))
                         (= :unit op) (merge (unit-def (:unit intent)))
                         unit (assoc :installed (dissoc (unit-def unit) :unit))
                         rcpt (assoc :rcpt {:eff (date (:effective-date rcpt)) :posted (date (:posted-at rcpt))})
                         commit (assoc :tx (:tx-no commit) :at (:at commit)
                                       :bal (bal (:bal commit)) :view-ok (:view-ok commit))
                         ;; Kontor's status must agree with what the writer saw
                         (and (#{:xfer :alloc} op) (if commit (not= :committed (:status r)) (= :committed (:status r))))
                         (assoc :status-mismatch true))))]
    (doseq [e raw]
      (case (:ev e)
        :call (swap! open-calls assoc (:n e) e)
        :tx-error (swap! out conj {:op :recorder-error :error (:error e)})
        :ret (when-let [c (get @open-calls (:n e))]
               (swap! open-calls dissoc (:n e))
               (when-not (@committed (:n e))
                 (swap! out conj (call-event c e nil))))
        :tx (let [e (assoc e :tx-no (swap! tx-no inc))
                  _ (doseq [x (:env e)] (swap! out conj {:op :env :env (env x)}))
                  owner (fn [k] (some (fn [[n c]] (when ((call-keys c) k) n)) @open-calls))
                  items (:items e)
                  by-call (group-by #(owner (item-key %)) items)]
              (doseq [[n its] by-call]
                (if n
                  (do (swap! committed conj n)
                      (swap! out conj (call-event (get @open-calls n) (rets n) (assoc e :items its))))
                  (doseq [[tag x :as it] its]
                    (swap! out conj
                           (merge
                            (case tag
                              :unit (let [u (unit-def x)] (assoc u :via :conn :op :unit :installed (dissoc u :unit)))
                              :account (if (#{:source :sink} (:kind x))
                                         {:via :conn :op :install :account (ident (:id x)) :kind (:kind x)}
                                         {:via :conn :op :open :wallet (wallet x)})
                              :xfer (let [x' (rcpt-xfer x)]
                                      {:via :conn :op :xfer :xfer x' :rcpt (select-keys x' [:eff :posted])}))
                            {:result :committed :tx (:tx-no e) :at (:at e) :bal (bal (:bal e)) :view-ok (:view-ok e)}))))))))
    @out))

(defn stores
  "The physical stores of a raw log that hold resource writes, in first-write order."
  [raw]
  (distinct (keep (fn [e] (when (or (#{:call} (:ev e)) (and (= :tx (:ev e)) (seq (:items e)))) (:store e))) raw)))

(def pins {:dvergr "637a052a" :kontor "0.1.40" :datahike "0.8.1910"})

(defn fixture [scenario source raw sk]
  {:format 2
   :model "dvergr.formal.ledger (Stage 0a)"
   :pins pins
   :scenario scenario
   :source source
   ;; the physical ledgers the scenario wrote (one per Room store), and which one this is
   :ledger {:index (.indexOf ^java.util.List (vec (stores raw)) sk) :of (count (stores raw)) :branch (second sk)}
   :events (normalize raw sk)})

(defn write-fixture! [dir name fx]
  (io/make-parents (io/file dir "x"))
  (let [f (io/file dir (str name ".edn"))]
    (spit f (with-out-str
              (println ";; Recorded by dvergr.formal.ledger.record (formal/gen); do not edit by hand.")
              (binding [*print-namespace-maps* false] (pp/pprint fx))))
    (.getPath f)))
