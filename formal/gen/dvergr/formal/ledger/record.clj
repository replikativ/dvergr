(ns dvergr.formal.ledger.record
  "Test-only recorder for the Stage 0a ledger oracle (formal/README.md, \"The oracle\").

  Runs on dvergr's test classpath, never in production. Two observation points:

  - Writer side: a Datahike listener on every connection the scenario opens (installed by
    wrapping `datahike.api/connect`). Listeners run on the writer before the caller's
    transaction promise is delivered, so their order is the commit order. Each report's
    resource facts (new commodities, new wallets, transfer receipts) and environment facts
    (new chats and Runs, a Run turning terminal) are read from that report's own `db-after`,
    with every resource account's balance and a `read-view` agreement flag.
  - Caller side: the store protocol `PResourceStore`. The two accessors through which dvergr
    reaches it (`dvergr.resource/resource-store!`, `dvergr.system.forks/ledger-store`) return a
    delegating wrapper, as
    test/dvergr/model/reservation_test.clj's `with-transfer-fault` does. Per call it logs the
    route (which accessor reached the store), the intent, the actor's entity and the instant at
    entry, and the outcome class at exit. That test's own wrapper is pointed at this
    recorder, so the recorder sits between the fault and the store: it sees the store's real
    outcome, and the fault (a lost acknowledgement) happens outside it.

  A call that commits nothing is classified by evidence, never by default
  (dvergr.formal.ledger.outcome): Kontor's status for a transfer or allocation, and for an :open
  or :unit call the store's resource facts before and after (equal: a duplicate; else
  unexplained). Every call that commits nothing records whether those facts stayed equal; the
  oracle requires it. A committed call records the receipt and wallet row the commit left. Each
  commit carries Datahike's transaction instant.

  `normalize` merges both into the fixture format (`write-fixtures!`): a call that committed sits
  at its commit's position; a direct write without a protocol call (Room installation, tests
  that call Kontor on a connection) is reconstructed from its transaction. Identities are
  trace-local Nats (source 0, sink 1), as are wallet names and unit definitions (name and
  precision); amounts stay exact decimals; dates are epoch milliseconds."
  (:require [clojure.java.basis :as basis]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [clojure.test :as t]
            [datahike.api :as d]
            [dvergr.formal.ledger.outcome :as outcome]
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
  (when (contains? (d/schema db) a) (get (d/pull db [a] eid) a)))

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
                           :owner (owner-ref db-after (:db/id (attr db-after :kontor.resource-account/owner e)))
                           ;; the fix's refund edge (absent before it)
                           :refund-to (some->> (attr db-after :dvergr.resource-account/refund-to e) :db/id
                                               (attr db-after :kontor.resource-account/id))}])
        xfers (for [dt added :when (= :kontor.resource-transfer/id (:a dt))]
                [:xfer (dissoc (kontor/receipt conn (:v dt)) :transaction)])
        ;; the fix's durable markers (a capped debit's zero outcome, a Run's one entry)
        markers (for [dt added :when (= :dvergr.ledger-marker/id (:a dt))] [:marker (:v dt)])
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
    {:items (vec (concat units accts xfers markers))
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

(defn- resource-attr? [a]
  (and (keyword? a)
       (let [n (namespace a)] (boolean (and n (or (str/starts-with? n "kontor.") (= n "dvergr.resource-account")))))))

(defn- snapshot
  "Every resource fact of the store (Kontor's and dvergr's purpose): a call that commits nothing
  must leave them equal (a duplicate or a refusal writes nothing)."
  [db]
  (into #{} (comp (filter #(resource-attr? (:a %))) (map (juxt :e :a :v))) (d/datoms db {:index :eavt})))

(defn- actor-eid
  "The entity a request's :actor names, as Kontor resolves it on replay (`requested-receipt`)."
  [db x]
  (when (some? (:actor x))
    (or (actor/resolve-actor db (:actor x)) [:unresolved-actor (pr-str (:actor x))])))

(def ^:dynamic *in-sys*
  "The dispatch-accounting event (`sys-call!`) a store call happens inside, or nil."
  nil)

(defn- call! [st route op intent f]
  (let [n (swap! call-seq inc)
        db @(:conn st)
        sk (store-key db)
        called (System/currentTimeMillis)
        pre (snapshot db)
        actor (some->> (:xfer intent) (actor-eid db))]
    (emit! (cond-> {:ev :call :n n :op op :route route :store sk :intent intent :called called}
             actor (assoc :actor-eid actor)
             *in-sys* (assoc :in *in-sys*)))
    (try
      (let [r (f)]
        (emit! {:ev :ret :n n :status (if (map? r) (:status r) :ok)
                :unchanged (= pre (snapshot @(:conn st)))})
        r)
      (catch Throwable e
        (emit! {:ev :ret :n n :error (classify e) :unchanged (= pre (snapshot @(:conn st)))})
        (throw e)))))

(def ^:private wrappers (java.util.WeakHashMap.))

(def ^:private delegated
  "Every store protocol DatahikeStore implements: the wrapper delegates them, so a caller that
  also needs the Room side of the store (`allocate-run!` loads the Run) is unaffected."
  '[store/PRoomStore store/PRunCheckpointStore store/PMessageBatchStore store/PResourceReadView
    store/PTopUps store/PFundingChain store/PWalletSeal store/PDispatchNotes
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
                    (-resource-receipt [_ id] (store/-resource-receipt st id))
                    (-mark! [_ id] (call! st route :mark {:mark id} #(store/-mark! st id)))
                    (-marked? [_ id] (store/-marked? st id)))]
            (swap! by-route assoc route w)
            w)))))

;; ---------------------------------------------------------------------------
;; Dispatch accounting (Stage 0b): the caller layer beside the ledger
;;
;; Test-only redefinitions of dvergr.resource.dispatch's private dispatch functions (and of the
;; facade's charge) log what the caller layer does: a call registers, a record is published (its
;; reserve frozen), an admission or a settlement plan is frozen, a frozen command is submitted
;; (and how its call returned), a record settles, a call exits, an owner is sealed, a charge
;; debits. Store calls made inside one carry its number (`:in`), so the oracle replays the event,
;; not its store calls, and checks them against it.

(def ^:private sys-seq (atom 0))
(def ^:dynamic *charge-ctx* "What the charge on this thread saw (payer, debit id)." nil)
(def ^:private sys-seen (atom #{}))

(defn- sys-store [room] (try (store-key @(:conn (:store room))) (catch Throwable _ nil)))

(defn- sys-emit! [sk m]
  (let [n (swap! sys-seq inc)] (emit! (merge {:ev :sys :n n :store sk} m)) n))

(defn- sys-fill! [n m]
  (swap! log (fn [l] (mapv #(if (and (= :sys (:ev %)) (= n (:n %))) (merge % m) %) l))))

(defn- sys-call!
  "Run `f` as dispatch-accounting event `m`; its store calls carry its number."
  [sk m f]
  (let [n (sys-emit! sk m)]
    (try (let [r (binding [*in-sys* n] (f))] (sys-fill! n {:threw nil}) r)
         (catch Throwable e
           (sys-fill! n {:threw (classify (or (ex-cause e) e))
                         :reached (boolean (some #(and (= :call (:ev %)) (= n (:in %))) @log))})
           (throw e)))))

(defn- rs [sym] (ns-resolve 'dvergr.resource sym))
(defn- ds [sym] (ns-resolve 'dvergr.resource.dispatch sym))
(defn- lc [sym] (ns-resolve 'dvergr.resource.lifecycle sym))
(defn- dispatches [] (some-> (ds '*dispatches*) deref (as-> a (when a @a))))
(defn- disp-record [id] (some #(when (= id (:id %)) %) (dispatches)))
(defn- owner-key [] (or (:dispatch-owner @(rs '*model-scope*)) @(ds '*dispatches*)))
(defn- call-key [] (or @(ds '*dispatch-call*) @(ds '*dispatches*)))

(def ^:private slot-of {:reserve-command :reserve :admission-command :admission
                        :release-command :release :forfeit-command :forfeit :settle-command :settle})
(def ^:private plan-keys [:settle-command :release-command :forfeit-command])

(defn- once! [k] (when-not (@sys-seen k) (swap! sys-seen conj k) true))

(defn- ensure-call! [sk]
  (let [o (owner-key) c (call-key)]
    (when (once! [:call o c]) (sys-emit! sk {:op :call :owner o :call c}))
    (swap! sys-seen conj [:owner-store o sk])
    [o c]))

(defn- ensure-reserve! [sk id payer cmds]
  (when (once! [:reserve id])
    (let [[o c] (ensure-call! sk)]
      (sys-emit! sk {:op :reserve :disp id :owner o :call c :payer (:wallet payer)
                     :resv (:wallet (disp-record id)) :cmds cmds}))))

(defn- ensure-plan! [sk id]
  (when (once! [:plan id])
    (let [r (disp-record id)]
      (sys-emit! sk {:op :plan :disp id :hold nil
                     :pends (vec (for [k plan-keys :when (get r k)] [(slot-of k) (get r k)]))}))))

(defn- sys-redefs []
  (let [append @(ds 'append-dispatch!) submit @(ds 'submit-dispatch-command!) settle @(ds 'settle-record!)
        complete @(ds 'complete-dispatch-call!) hold-call @(ds 'hold-dispatch-call!)
        reconcile @(ds 'reconcile-dispatch-owner!) world-charge @(rs 'world-charge)
        charge @(rs 'charge-spend!)]
    {(ds 'append-dispatch!)
     (fn [record]
       (let [r (append record)]
         (when-let [payer (:payer record)]
           (ensure-reserve! (sys-store (:room payer)) (:id record) payer
                            (if-let [x (:reserve-command record)] [[:reserve x]] [])))
         r))
     (ds 'submit-dispatch-command!)
     (fn [id key payer]
       (let [r (disp-record id) command (get r key)
             st (get r (keyword (str (name key) "-state")))]
         (if (or (nil? command) (#{:acknowledged :refused} st))
           (submit id key payer)
           (let [sk (sys-store (:room payer))]
             (when (= key :admission-command)
               (ensure-reserve! sk id (or (:payer r) payer) [])
               (when (once! [:admit id]) (sys-emit! sk {:op :admit :disp id :xfer command})))
             (when ((set plan-keys) key) (ensure-plan! sk id))
             (sys-call! sk {:op :submit :disp id :slot (slot-of key)} #(submit id key payer))))))
     (ds 'settle-record!)
     (fn [id]
       (let [res (settle id) r (disp-record id)
             ;; a record without a money payer (admission only) is its admission payer's
             payer (or (:payer r) (:admission-payer r))]
         (when (and (:settled? r) payer (@sys-seen [:reserve id]))
           (let [sk (sys-store (:room payer))]
             (ensure-plan! sk id)
             (when (once! [:settle id]) (sys-emit! sk {:op :settle :disp id}))))
         res))
     (ds 'complete-dispatch-call!)
     (fn [owner id ds']
       (let [res (complete owner id ds')]
         (when (and owner (@sys-seen [:call owner id]))
           (when-let [p (some :payer @ds')] (sys-emit! (sys-store (:room p)) {:op :exit :owner owner :call id})))
         res))
     (ds 'hold-dispatch-call!)
     (fn [owner id ds' error]
       (let [res (hold-call owner id ds' error)]
         (when (and owner (@sys-seen [:call owner id]))
           (when-let [p (some :payer @ds')] (sys-emit! (sys-store (:room p)) {:op :exit :owner owner :call id})))
         res))
     (ds 'reconcile-dispatch-owner!)
     (fn [owner room wallet]
       (when owner
         (doseq [k @sys-seen :when (and (vector? k) (= :owner-store (first k)) (= owner (second k)))]
           (when (once! [:seal owner (nth k 2)]) (sys-emit! (nth k 2) {:op :seal :owner owner}))))
       (reconcile owner room wallet))
     (rs 'world-charge)
     (fn [] (let [r (world-charge)] (some-> *charge-ctx* (reset! r)) r))
     (rs 'charge-spend!)
     (fn [cost]
       (if-not (pos? cost)
         (charge cost)
         (let [n (sys-emit! nil {:op :charge :cost (bigdec cost)})
               charge-ctx (atom nil)
               fill (fn [gaveup e]
                      (let [{:keys [payer id]} @charge-ctx]
                        (sys-fill! n (if payer
                                       (cond-> {:store (sys-store (:room payer)) :w (:wallet payer)
                                                ;; the fix: no hold; the draw is never an account
                                                :hold [:no-hold (:wallet payer)] :id id :did [:no-draw id]
                                                :has 0M :gaveup gaveup}
                                         e (assoc :threw (classify e)))
                                       {:noop true}))))]
           (try
             (let [r (binding [*in-sys* n *charge-ctx* charge-ctx] (charge cost))]
               (fill false nil)
               r)
             (catch Throwable e (fill true e) (throw e))))))}))

;; ---------------------------------------------------------------------------
;; The fix's own layer (the target's events): custody, leases, closes, seals, the ledger's
;; lifecycle. Test-only redefinitions of dvergr.resource.lifecycle's (and the seal's)
;; functions log each transition with the process's lease table right after it, all under one
;; lock, so a snapshot is consistent with the log's order (the close worker's thread included).

(def ^:private tlock (Object.))
(def ^:dynamic *seal-out* "Where seal! reports to the attempt that runs it." nil)
(def ^:dynamic *in-seal* false)
(def ^:dynamic *in-recover* false)

(defn- ledger-sk [ledger] [(str ledger) :db])
(defn- table [] @@(lc 'ledgers))
(defn- entry [ledger wallet] (get-in (table) [ledger :entries wallet]))

(defn- snap [ledger]
  (vec (for [[w e] (:entries (get (table) ledger))]
         [w (:state e) (vec (for [[_ {:keys [kind subject]}] (:leases e)] [kind subject]))])))

(defn- tgt-emit! [ledger m]
  (emit! (merge {:ev :tgt :store (ledger-sk ledger)} m {:leases (snap ledger)})))

(defn- refusal-class
  "A lease or custody refusal as the target's outcome."
  [e had-entry?]
  (case (:type (ex-data e))
    :dvergr.resource.lifecycle/wallet-closing :refused-phase
    :dvergr.resource.lifecycle/wallet-sealed (if had-entry? :refused-phase :refused-sealed)
    :dvergr.resource/wallet-sealed :refused-sealed
    :dvergr.resource.lifecycle/no-custody :refused-custody
    :dvergr.resource.lifecycle/ledger-stopping :refused-stopping
    :dvergr.resource.lifecycle/wallet-open :refused-phase
    [:unexplained (:type (ex-data e)) (ex-message e)]))

(def ^:private own-kinds #{:scope :debit :admission})

(defn- seal-ledger [conn] (get-in @conn [:config :store :id]))

(defn- seal-event [conn spec outcome tx]
  (merge {:op :seal :w (:wallet spec) :exit (:exit spec)}
         (if (instance? Throwable outcome)
           {:result :retry :error (classify outcome)}
           {:result (:status outcome) :dest (some-> outcome :seal :refund-to)
            :dtx (when (= :committed (:status outcome)) tx)})))

(defn- tgt-redefs []
  (let [open-wallet @(lc 'open-wallet!) acquire @(lc 'acquire-lease!) release @(lc 'release-lease!)
        close-wallet @(lc 'close-wallet!) request-close @(lc 'request-close!) close-gen @(lc 'close-gen!)
        holding @(lc 'holding) ledger-of @(lc 'ledger-of)
        attempt-seal @(lc 'attempt-seal!) admit @(lc 'admit!) recovered @(lc 'recovered!) drain @(lc 'drain!)
        drop-gen @(lc 'drop-gen!) update-ledger @(lc 'update-ledger!)
        seal! @(requiring-resolve 'dvergr.resource.seal/seal!)
        recover! @(requiring-resolve 'dvergr.resource.seal/recover!)
        transact @(requiring-resolve 'kontor.gate/transact-with-validation)
        restart-var (try (requiring-resolve 'dvergr.resource.lifecycle-support/restart!) (catch Throwable _ nil))
        closing (fn [ledger wallet owner? f]
                  (locking tlock
                    (let [before (entry ledger wallet)
                          r (f)
                          after (entry ledger wallet)]
                      (when (and ledger (or before after))
                        (tgt-emit! ledger {:op :close :w wallet :owner owner?}))
                      r)))]
    (cond->
     {(lc 'open-wallet!)
      (fn [room wallet refund-to & [opts]]
        (locking tlock
          (let [ledger (ledger-of room)]
            (try (let [r (open-wallet room wallet refund-to opts)]
                   (tgt-emit! ledger {:op :fund :w wallet :to refund-to :result :committed})
                   r)
                 (catch clojure.lang.ExceptionInfo e
                   (when ledger (tgt-emit! ledger {:op :fund :w wallet :to refund-to :result (refusal-class e false)}))
                   (throw e))))))
      (lc 'acquire-lease!)
      (fn [room wallet kind subject]
        (let [ledger (ledger-of room)]
          (if-not (and ledger (own-kinds kind))
            (acquire room wallet kind subject)
            (locking tlock
              (let [had (some? (entry ledger wallet))]
                (try (let [h (acquire room wallet kind subject)]
                       (tgt-emit! ledger {:op :acquire :w wallet :kind kind :subj subject
                                          :result (if h :committed :nothing)})
                       h)
                     (catch clojure.lang.ExceptionInfo e
                       (tgt-emit! ledger {:op :acquire :w wallet :kind kind :subj subject :result (refusal-class e had)})
                       (throw e))))))))
      (lc 'release-lease!)
      (fn [handle]
        (let [{:keys [ledger wallet]} handle
              {:keys [kind subject]} (when handle (get-in (table) [ledger :entries wallet :leases handle]))]
          (if (and kind (not (#{:dispatch :child} kind)))
            (locking tlock
              (let [r (release handle)]
                (tgt-emit! ledger {:op :release :w wallet :kind kind :subj subject})
                r))
            (release handle))))
      (lc 'close-wallet!)
      (fn [room wallet]
        (closing (or (holding wallet) (some-> room ledger-of)) wallet true #(close-wallet room wallet)))
      (lc 'request-close!)
      (fn ([wallet] (closing (holding wallet) wallet false #(request-close wallet)))
          ([room wallet] (closing (or (holding wallet) (some-> room ledger-of)) wallet false #(request-close room wallet))))
      (lc 'close-gen!)
      (fn [ledger wallet gen]
        (locking tlock
          (let [acts? (identical? gen (:gen (entry ledger wallet)))
                r (close-gen ledger wallet gen)]
            (when acts? (tgt-emit! ledger {:op :close :w wallet :owner true}))
            r)))
      (lc 'attempt-seal!)
      (fn [ledger wallet]
        (locking tlock
          (let [out (atom nil)
                r (binding [*seal-out* out] (attempt-seal ledger wallet))]
            ;; an attempt that dropped no entry (it failed: a retry) logs here
            (when-let [ev @out] (when (map? ev) (tgt-emit! ledger ev)))
            r)))
      ;; a seal's end: logged before its waiters wake (`await-closed!` returns), so nothing the
      ;; waiting thread does next precedes it in the log
      (lc 'drop-gen!)
      (fn [ledger wallet gen result]
        (let [waiters (update-ledger ledger
                                     (fn [l]
                                       (if (identical? gen (get-in l [:entries wallet :gen]))
                                         [(update-in l [:entries wallet] dissoc :waiters) (get-in l [:entries wallet :waiters])]
                                         [l nil])))
              r (drop-gen ledger wallet gen result)]
          (when-let [ev (some-> *seal-out* deref)]
            (when (map? ev)
              (tgt-emit! ledger ev)
              (reset! *seal-out* ::emitted)))
          (doseq [p waiters] (deliver p result))
          r))
      (requiring-resolve 'dvergr.resource.seal/seal!)
      (fn [conn spec]
        (let [outcome (try (binding [*in-seal* true] (seal! conn spec)) (catch Throwable t t))
              ev (seal-event conn spec outcome (:max-tx @conn))]
          (if *seal-out*
            (reset! *seal-out* ev)
            (tgt-emit! (seal-ledger conn) ev))
          (if (instance? Throwable outcome) (throw outcome) outcome)))
      (requiring-resolve 'dvergr.resource.seal/recover!)
      (fn [conn opts]
        (locking tlock (binding [*in-recover* true] (recover! conn opts))))
      (requiring-resolve 'kontor.gate/transact-with-validation)
      (fn [conn tx-data & more]
        (let [r (apply transact conn tx-data more)]
          (when (and *in-recover* (not *in-seal*))
            (doseq [m tx-data :when (and (map? m) (:dvergr.wallet-seal/id m))]
              (tgt-emit! (seal-ledger conn)
                         {:op :seal :w (second (:dvergr.wallet-seal/wallet m)) :exit :recovery :result :committed
                          :dest (some-> (:dvergr.wallet-seal/refund-to m) second) :dtx (:max-tx @conn)})))
          r))
      (lc 'admit!)
      (fn [ledger room root]
        (locking tlock
          (let [r (admit ledger room root)]
            (tgt-emit! ledger {:op :ledger :to (if (= :recover r) :recovering :open) :root root})
            r)))
      (lc 'recovered!)
      (fn [ledger & [room durable]]
        (locking tlock
          (let [r (recovered ledger room durable)]
            (tgt-emit! ledger {:op :ledger :to :open})
            r)))
      (lc 'drain!)
      (fn [ids deadline-ms]
        (let [opened (filter #(= :open (get-in (table) [% :state])) ids)]
          (locking tlock (doseq [l opened] (tgt-emit! l {:op :ledger :to :stopping})))
          (let [r (drain ids deadline-ms)]
            (locking tlock
              (doseq [l ids :when (and (nil? (get (table) l)) (not (contains? r l)))]
                (tgt-emit! l {:op :ledger :to :stopped})))
            r)))}
      restart-var
      (assoc restart-var
             (let [restart @restart-var]
               (fn []
                 (let [ls (keys (table))
                       r (restart)]
                   (locking tlock (doseq [l ls] (tgt-emit! l {:op :crash})))
                   r)))))))

(defn- wrap-accessor [[v route]]
  (let [orig @v] [v (fn [& args] (recording (apply orig args) route))]))

(defn with-recorder
  "Run `f` with the recorder installed (plus `extra` redefinitions); returns the raw log."
  [extra f]
  (reset! log [])
  (reset! sys-seen #{})
  (require 'dvergr.resource.dispatch 'dvergr.resource.lifecycle 'dvergr.resource.recovery)
  (let [connect d/connect
        fault (some-> (resolve 'dvergr.model.reservation-test/with-transfer-fault))
        redefs (into {#'d/connect (fn [& args] (listen! (apply connect args)))}
                     (map wrap-accessor)
                     [[(requiring-resolve 'dvergr.resource/resource-store!) :resource]
                      [(requiring-resolve 'dvergr.system.forks/ledger-store) :fork]])
        redefs (cond-> redefs
                 ;; the test's own fault wrapper delegates to `(:store room)`: point it at the recorder
                 fault (assoc fault (let [orig @fault]
                                      (fn [room flt g] (orig (assoc room :store (recording (:store room) :resource)) flt g)))))]
    (with-redefs-fn (merge redefs (sys-redefs) (tgt-redefs) extra) f)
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
        wallet (fn [w] (cond-> {:id (ident (:id w)) :purpose (:purpose w) :owner (some-> (canon-owner (:owner w)) ident)
                                :name (nm (or (:name w) (str (:id w))))}
                         (:refund-to w) (assoc :refund-to (ident (:refund-to w)))))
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
                      :unit #{[:unit (:symbol (:unit intent))]}
                      :mark #{[:marker (:mark intent)]}))
        item-key (fn [[tag x]] (case tag :xfer [:xfer (:id x)] :account [:account (:id x)] :unit [:unit (:symbol x)]
                                 :marker [:marker x]))
        subj (fn [kind x] (case kind
                            (:owner :funding :admission) nil
                            (:child :debit) (ident x)
                            :dispatch (ident [:disp x])
                            :scope (ident [:scope x])
                            (ident [kind x])))
        tgt-event (fn [{:keys [op] :as e}]
                    (merge
                     {:op :tgt :cmd op
                      :leases (vec (for [[w st ls] (:leases e)]
                                     [(ident w) st (vec (sort-by pr-str (for [[k x] ls] [k (subj k x)])))]))}
                     (case op
                       :fund {:w (ident (:w e)) :to (ident (:to e)) :result (:result e)}
                       :acquire {:w (ident (:w e)) :kind (:kind e) :subj (subj (:kind e) (:subj e)) :result (:result e)}
                       :release {:w (ident (:w e)) :kind (:kind e) :subj (subj (:kind e) (:subj e))}
                       :close {:w (ident (:w e)) :owner (boolean (:owner e))}
                       :seal (cond-> {:w (ident (:w e)) :exit (:exit e) :result (:result e)}
                               (:dest e) (assoc :dest (ident (:dest e)))
                               (:dtx e) (assoc :dtx (:dtx e))
                               (:error e) (assoc :error (:error e)))
                       :ledger (cond-> {:to (:to e)} (:root e) (assoc :root (ident (:root e))))
                       :crash {})))
        pend (fn [[slot x]] [slot (intent-xfer x nil)])
        sys-event (fn [{:keys [op] :as e}]
                    (when-not (:noop e)
                      (merge
                       {:op :sys :n (:n e) :cmd op}
                       (case op
                         :call {:owner (ident [:owner (:owner e)]) :call (ident [:call (:call e)])}
                         :reserve {:disp (ident [:disp (:disp e)]) :owner (ident [:owner (:owner e)])
                                   :call (ident [:call (:call e)]) :payer (ident (:payer e)) :resv (ident (:resv e))
                                   :cmds (mapv pend (:cmds e))}
                         :admit {:disp (ident [:disp (:disp e)]) :xfer (intent-xfer (:xfer e) nil)}
                         :plan {:disp (ident [:disp (:disp e)]) :hold (ident (:hold e)) :pends (mapv pend (:pends e))}
                         :submit {:disp (ident [:disp (:disp e)]) :slot (:slot e)
                                  :ack (cond (nil? (:threw e)) :yes
                                               ;; Kontor's insufficient-balance refusal is a definite answer:
                                               ;; the code marks the slot refused (submit-dispatch-command!)
                                               (and (:reached e) (= :refused-insufficient (:threw e))) :yes
                                               (:reached e) :lost
                                               :else :none)}
                         :settle {:disp (ident [:disp (:disp e)])}
                         :exit {:owner (ident [:owner (:owner e)]) :call (ident [:call (:call e)])}
                         :seal {:owner (ident [:owner (:owner e)])}
                         :charge {:w (ident (:w e)) :hold (ident (:hold e)) :id (ident (:id e)) :did (ident (:did e))
                                  :u (sym @(rs 'microdollars))
                                  :cost (:cost e) :has (:has e) :gaveup (:gaveup e)}
                         :return-all {:w (ident (:w e)) :to (ident (:to e)) :rid (ident (:rid e)) :fork (boolean (:fork e))}))))
        tx-no (atom -1)
        open-calls (atom {})
        committed (atom #{})
        out (atom [])
        call-event (fn [c r commit]
                     (let [{:keys [op intent route called]} c
                           result (outcome/result op r (some? commit))
                           rcpt (some (fn [[tag x]] (when (= :xfer tag) x)) (:items commit))
                           acct (some (fn [[tag x]] (when (= :account tag) x)) (:items commit))
                           unit (some (fn [[tag x]] (when (= :unit tag) x)) (:items commit))]
                       (cond-> {:via :store :route route :op op :result result :called called}
                         (:in c) (assoc :in (:in c))
                         ;; a call that committed nothing must have left every resource fact as it was
                         (not commit) (assoc :unchanged (boolean (:unchanged r)))
                         (#{:xfer :alloc} op) (assoc :xfer (intent-xfer (:xfer intent) (:actor-eid c)))
                         (#{:open :alloc} op) (assoc :wallet (wallet (:wallet intent)))
                         (= :mark op) (assoc :mark (ident (:mark intent)))
                         (= :unit op) (merge (unit-def (:unit intent)))
                         unit (assoc :installed (dissoc (unit-def unit) :unit))
                         ;; what the commit left: the receipt and the wallet row, as Kontor reads them back
                         rcpt (assoc :rcpt (rcpt-xfer rcpt))
                         acct (assoc :acct (assoc (wallet acct) :kind (:kind acct)))
                         commit (assoc :tx (:tx-no commit) :at (:at commit)
                                       :bal (bal (:bal commit)) :view-ok (:view-ok commit))
                         ;; Kontor's status must agree with what the writer saw
                         (outcome/status-mismatch? op (:status r) (some? commit))
                         (assoc :status-mismatch true))))]
    (doseq [e raw]
      (case (:ev e)
        :sys (when-let [se (sys-event e)] (swap! out conj se))
        :tgt (swap! out conj (tgt-event e))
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
                                         {:via :conn :op :open :wallet (wallet x) :acct (assoc (wallet x) :kind (:kind x))})
                              :xfer (let [x' (rcpt-xfer x)]
                                      {:via :conn :op :xfer :xfer x' :rcpt x'})
                              :marker {:via :conn :op :mark :mark (ident x)})
                            {:result :committed :tx (:tx-no e) :dtx (:tx e) :at (:at e) :bal (bal (:bal e)) :view-ok (:view-ok e)}))))))))
    @out))

(defn stores
  "The physical stores of a raw log that hold resource writes, in first-write order."
  [raw]
  (distinct (keep (fn [e] (when (or (#{:call} (:ev e)) (and (= :tx (:ev e)) (seq (:items e)))) (:store e))) raw)))

(defn- git [& args]
  (let [{:keys [exit out]} (apply sh/sh "git" args)] (when (zero? exit) (str/trim out))))

(def recorded-on
  "Record the checkout and resolved dependencies used by this generator."
  (delay {:head (git "rev-parse" "--short" "HEAD")
          :dirty? (boolean (seq (git "status" "--porcelain" "--untracked-files=no")))}))

(defn- pin [lib]
  (let [dep (get-in (basis/current-basis) [:libs lib])]
    (or (:mvn/version dep) (:git/sha dep) (when (:local/root dep) :local))))

(defn fixture [scenario source raw sk]
  {:format 2
   :recorded-on @recorded-on
   :model "dvergr.formal.ledger (Stage 0a)"
   :pins {:dvergr (:head @recorded-on)
          :kontor (pin 'org.replikativ/kontor)
          :datahike (pin 'org.replikativ/datahike)}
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
