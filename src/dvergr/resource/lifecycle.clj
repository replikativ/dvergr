(ns dvergr.resource.lifecycle
  "The one owner of the ledgers' closure custody in this process (design
   `ledger-lifecycle-owner.md` §1): one atom, ledger id → ledger, and every
   transition of a ledger and of its wallets is one swap on that ledger's
   value. No other code holds custody state; `dvergr.resource` is the
   facade over it.

   A ledger is
   - `:recovering` — its cold-start barrier runs (`admit!`,
     `dvergr.resource.recovery`); custody waits for it, to the admission
     deadline, and is refused when it fails;
   - `:open` — custody, close requests and the close worker are admitted;
   - `:stopping` — a shutdown drains it (`drain!`): no new custody; its
     releases, its close requests of existing entries and its worker go on;
   - absent — never admitted in this process, or stopped: its custody, its
     roots and its recovered state are gone, and its next admission
     recovers it again."
  (:require [dvergr.room.store :as store]
            [kontor.resource.identity :as kontor]
            [taoensso.telemere :as tel])
  (:import [java.util.concurrent ArrayBlockingQueue TimeUnit]))

;; ---------------------------------------------------------------------------
;; Wallet closure (design v4, `ledger-hold-return-fix-v4.md` §5)
;;
;; A closable wallet (a Run's, a granted fork's) is sealed by the ledger once
;; its owner ended and nothing can move value into or out of it any more
;; (`dvergr.resource.seal`). Within this process every piece of work that
;; still can holds a lease on it, in its ledger's entry for it:
;;
;; - `:owner`, from the wallet's opening until its owner ends (a Run's
;;   finish, a fork world's completion);
;; - `:host`, on a durable wallet (a pool, `dvergr.resource/open-pool!`)
;;   from its opening until its host closes it. It is no live writer: the
;;   wallet outlives the process, and each start's recovery restores it
;;   (`recovered!`) unless its close was requested durably;
;; - `:funding`, while the call that funds it may still commit (a pool's
;;   host funding and returns too, `dvergr.resource/fund-pool!`);
;; - `:draw`, on the source of one draw on demand while it is submitted
;;   (`dvergr.resource/top-up!`): a closing source is passed over;
;; - `:child`, on the wallet a child refunds to, until the child is sealed;
;; - `:dispatch`, on a dispatch record's payer, until the record settles;
;; - `:admission`, on the payer of an admission no dispatch record covers;
;; - `:scope`, on the effective payer of a host charge scope
;;   (`with-spend-scope`), while it runs;
;; - `:debit`, on the payer of one charge or consume for usage already
;;   incurred, while its command is submitted (a replay of a committed one
;;   takes none).
;;
;; New liability is leased only while the wallet is `:open`; a debit also
;; while it is `:closing` (it adds none, it only delays the seal). A close
;; request moves it to `:closing`; the release of its last lease (in the same
;; swap) to `:sealing`, where its ledger's close worker, the only one that
;; seals, finds it. Nothing waits on itself, and a Room root admitted on the
;; ledger is never leased or sealed: a lease on it is no lease. Each entry
;; has its own identity (`:gen`): a worker's attempt or an owner's
;; completion callback acts on the entry it was made for, never on a later
;; one under the same wallet id. A lease handle names its ledger and wallet.

(defonce ^:private ledgers
  ;; ledger id -> {:state :recovering|:open|:stopping
  ;;               :recovered promise, delivered when :recovering ends
  ;;               :roots {room-id root wallet}, the Rooms admitted on it
  ;;               :entries {wallet {:gen :state :leases {handle {:kind :subject}}
  ;;                                 :room :refund-to :parent-lease handle
  ;;                                 :waiters #{promise} :attempt {:running? :n :next-at}}}
  ;;               :worker {:thread :wake}, its one close worker
  ;;               :resolvers {wallet {:thread :commands [{:lease :attempt! :describe}]}}
  ;;               :halt? true once a drain stopped its threads: none starts again}
  (atom {}))

(def ^:dynamic *close-await-ms*
  "How long a Run's finish waits for its dispatches' settlement and for its
   wallet's seal before it publishes with `:run/wallet-closure :pending`
   (the seal still happens)."
  30000)

(def ^:dynamic *admission-wait-ms*
  "How long an admission or a custody request waits for its ledger's
   recovery barrier."
  30000)

(defn backoff-ms
  "The pause before retry `n` (from 1) of a ledger command: 25 ms, doubling
   to 2 s."
  [n]
  (min 2000 (* 25 (bit-shift-left 1 (min n 7)))))

(defn- sealing-store
  "`room`'s store when its ledger seals wallets, else nil (a Room without a
   conserved-resource ledger has no closable wallet)."
  [room]
  (let [s (:store room)] (when (satisfies? store/PWalletSeal s) s)))

(defn ledger-of
  "The id of `room`'s ledger, or nil when it has none that seals wallets."
  [room]
  (some-> (sealing-store room) store/-ledger-id))

(defn wallet-seal
  "The ledger's seal of `wallet` in ledger Room `room`, or nil (also when
   the Room has no sealing ledger)."
  [room wallet]
  (some-> (sealing-store room) (store/-wallet-seal wallet)))

;; ---------------------------------------------------------------------------
;; One swap per transition

(declare run-worker! run-resolver!)

(defn- thread [name f]
  (doto (Thread. ^Runnable f ^String name) (.setDaemon true)))

(defn- new-worker [ledger]
  (let [me (volatile! nil)]
    (vreset! me {:wake (ArrayBlockingQueue. 1)
                 :thread (thread (str "dvergr-close-worker-" ledger) #(run-worker! ledger @me))})))

(defn- with-worker
  "Ledger value `l` with a close worker when one of its entries is sealing
   and none runs; none starts once a drain halted it."
  [l ledger]
  (if (and (not (:worker l)) (not (:halt? l))
           (some #(= :sealing (:state %)) (vals (:entries l))))
    (assoc l :worker (new-worker ledger))
    l))

(defn- started!
  "After the swap `old` → `new`: start the threads it installed; wake a
   worker whose ledger changed (one pending wake, not a queue)."
  [old new]
  (doseq [[id l] new
          :when (not (identical? l (get old id)))
          :let [o (get old id)]]
    (when-let [{:keys [^Thread thread ^ArrayBlockingQueue wake]} (:worker l)]
      (if (identical? thread (get-in o [:worker :thread]))
        (.offer wake true)
        (.start thread)))
    (doseq [[w {:keys [^Thread thread]}] (:resolvers l)
            :when (not (identical? thread (get-in o [:resolvers w :thread])))]
      (.start thread))))

(defn- transact!
  "Apply `f` (ledgers → `[ledgers' outcome]`) as one swap and return its
   outcome, then start what it installed. `f` may run more than once."
  [f]
  (loop []
    (let [old @ledgers
          [new outcome] (f old)]
      (if (compare-and-set! ledgers old new)
        (do (started! old new) outcome)
        (recur)))))

(defn- update-ledger!
  "Apply `f` (ledger value → `[value' outcome]`) to `ledger` when it exists
   and return its outcome (nil when it does not: a stopped ledger keeps no
   custody, and later callbacks of earlier custody do not act)."
  [ledger f]
  (transact! (fn [m]
               (if-let [l (get m ledger)]
                 (let [[l' out] (f l)] [(assoc m ledger (with-worker l' ledger)) out])
                 [m nil]))))

(defn- custody!
  "Apply custody transition `f` (ledger value or nil → `[value' outcome]`)
   to `ledger` in one swap and return its outcome. While the ledger
   recovers, the request first waits for its barrier, to the admission
   deadline, and is refused (`::ledger-recovering`) if the deadline passes
   first; it is never refused merely for being early. `f` gets nil when the
   ledger is not admitted (never, or no longer: its recovery failed, or it
   stopped)."
  [ledger f]
  (let [until (+ (System/currentTimeMillis) *admission-wait-ms*)]
    (loop []
      (let [[waiting out] (transact! (fn [m]
                                       (let [l (get m ledger)]
                                         (if (= :recovering (:state l))
                                           [m [(:recovered l)]]
                                           (let [[l' out] (f l)]
                                             [(if l' (assoc m ledger (with-worker l' ledger)) m) [nil out]])))))]
        (if waiting
          (let [left (- until (System/currentTimeMillis))]
            (when (or (<= left 0) (= ::timeout (deref waiting left ::timeout)))
              (throw (ex-info "The ledger is still recovering: custody is refused"
                              {:type ::ledger-recovering :ledger ledger})))
            (recur))
          out)))))

(defn- refused [ledger state]
  (ex-info (if state
             "The ledger is stopping: it takes no new custody"
             "The ledger is not admitted in this process: it takes no custody")
           {:type (if state ::ledger-stopping ::ledger-not-admitted) :ledger ledger :state state}))

(defn- root? [l wallet]
  (some #(= wallet %) (vals (:roots l))))

(defn- settle-entry
  "`e` after a lease left it: a closing wallet without leases is sealing."
  [e]
  (if (and (= :closing (:state e)) (empty? (:leases e))) (assoc e :state :sealing) e))

(defn- release-in
  "Ledger value `l` without lease `handle`."
  [l {:keys [wallet] :as handle}]
  (if (get-in l [:entries wallet :leases handle])
    (update-in l [:entries wallet] #(settle-entry (update % :leases dissoc handle)))
    l))

(defn release-lease!
  "Release lease `handle` (idempotent; nil is no lease)."
  [handle]
  (when handle
    (update-ledger! (:ledger handle) (fn [l] [(release-in l handle) nil])))
  nil)

;; ---------------------------------------------------------------------------
;; Leases and custody

(defn- lease-granted?
  "May ledger value `l` grant a lease of `kind` on its entry `e`? Liability
   only while both are open; a debit also while the wallet is closing, and
   while the ledger is stopping and not halted (it adds no liability, and a
   drain waits for it)."
  [l e kind]
  (if (= :debit kind)
    (and (contains? #{:open :closing} (:state e))
         (or (= :open (:state l)) (and (= :stopping (:state l)) (not (:halt? l)))))
    (and (= :open (:state e)) (= :open (:state l)))))

(defn- no-custody
  "The refusal of custody work on `wallet`, which has no entry and is not a
   root of its ledger: a sealed wallet is closed; any other is a defect (an
   unsealed closable wallet whose custody this process never began)."
  [room ledger wallet what]
  (if (wallet-seal room wallet)
    (ex-info "The wallet is sealed: it takes no new liability"
             {:type ::wallet-sealed :wallet wallet :what what})
    (ex-info "A wallet without custody in this process takes no lease"
             {:type ::no-custody :ledger ledger :wallet wallet :what what})))

(defn acquire-lease!
  "A lease of `kind` on `subject` for `wallet` of ledger Room `room`: its
   handle, or nil when `wallet` is a root admitted on the ledger (or `room`
   has no sealing ledger). Liability is leased only while the wallet and its
   ledger are open, otherwise `::wallet-closing` (`::ledger-stopping`) is
   thrown; a `:debit` also while the wallet is closing, otherwise
   `::wallet-sealed`. A wallet without custody here is refused: sealed
   (`::wallet-sealed`), or a defect (`::no-custody`)."
  [room wallet kind subject]
  (when-let [ledger (ledger-of room)]
    (let [handle {:ledger ledger :wallet wallet :token (Object.)}
          [outcome l e] (custody! ledger
                                  (fn [l]
                                    (let [e (get-in l [:entries wallet])]
                                      (if (and e (lease-granted? l e kind))
                                        [(assoc-in l [:entries wallet :leases handle] {:kind kind :subject subject})
                                         [:granted]]
                                        [l [(if (and l (root? l wallet)) :root :refused) l e]]))))]
      (case outcome
        :granted handle
        :root nil
        (cond
          (nil? l) (throw (refused ledger nil))
          (nil? e) (throw (no-custody room ledger wallet kind))
          (not= :open (:state l)) (throw (refused ledger (:state l)))
          (= :debit kind) (throw (ex-info "The wallet is sealing: it takes no charge any more"
                                          {:type ::wallet-sealed :wallet wallet :lease kind :state (:state e)}))
          :else (throw (ex-info "The wallet is closing: it takes no new liability"
                                {:type ::wallet-closing :wallet wallet :lease kind :state (:state e)})))))))

(defn- close-entry [e release-owner?]
  (settle-entry
   (cond-> e
     release-owner? (update :leases #(into {} (remove (comp #{:owner :host} :kind val)) %))
     (= :open (:state e)) (assoc :state :closing))))

(defn- close-gen!
  "The owner of `wallet`'s entry `gen` ended: release its `:owner` lease and
   ask for its close, if that entry is still the wallet's."
  [ledger wallet gen]
  (update-ledger! ledger (fn [l]
                           [(if (identical? gen (get-in l [:entries wallet :gen]))
                              (update-in l [:entries wallet] close-entry true)
                              l)
                            nil]))
  nil)

(defn- open!
  "Install `wallet`'s custody on its ledger (see `open-wallet!`), its owner
   leased with `owner-kind`: `{:funding handle :gen identity :ledger id}`."
  [room wallet refund-to owner-kind]
  (let [ledger (or (ledger-of room)
                   (throw (ex-info "Room has no ledger that seals wallets"
                                   {:type ::resource-store-unavailable :room-id (:id room)})))
        gen (Object.)
        lease (fn [w] {:ledger ledger :wallet w :token (Object.)})
        owner (lease wallet) funding (lease wallet) child (lease refund-to)
        [outcome l p] (custody! ledger
                                (fn [l]
                                  (let [p (get-in l [:entries refund-to])]
                                    (cond
                                      (not= :open (:state l)) [l [:ledger l]]
                                      (get-in l [:entries wallet]) [l [:open]]
                                      (and p (not= :open (:state p))) [l [:parent l p]]
                                      (and (nil? p) (not (root? l refund-to))) [l [:parent l nil]]
                                      :else
                                      [(cond-> (assoc-in l [:entries wallet]
                                                         {:gen gen :state :open :room room :refund-to refund-to
                                                          :parent-lease (when p child)
                                                          :leases {owner {:kind owner-kind} funding {:kind :funding}}})
                                         p (assoc-in [:entries refund-to :leases child] {:kind :child :subject wallet}))
                                       [:opened]]))))]
    (case outcome
      :opened {:funding funding :gen gen :ledger ledger}
      :open (throw (ex-info "The wallet is open already" {:type ::wallet-open :wallet wallet}))
      :ledger (throw (refused ledger (:state l)))
      :parent (throw (if p
                       (ex-info "The wallet is closing: it takes no new liability"
                                {:type ::wallet-closing :wallet refund-to :lease :child :state (:state p)})
                       (no-custody room ledger refund-to :child))))))

(defn open-wallet!
  "Begin the closure custody of closable wallet `wallet` of ledger Room
   `room`, refunding to `refund-to` (its grant source), BEFORE the call that
   funds it can commit, in one swap: its `:owner` and `:funding` leases, and
   a `:child` lease on `refund-to` (refused while that wallet is closing; a
   root takes none). Returns `{:funding handle :owner-ended (fn [])}`:
   release the funding lease once the funding's outcome is known (`fund!`);
   `:owner-ended` is the owner's end for this custody only (a later one
   under the same id is not touched), safe to call before or after anything
   else, more than once. With `{:durable? true}` (a pool) the owner is its
   host and its lease `:host`: no live writer at shutdown, restored by each
   start's recovery (`recovered!`), released by its close
   (`close-wallet!`)."
  ([room wallet refund-to] (open-wallet! room wallet refund-to nil))
  ([room wallet refund-to {:keys [durable?]}]
   (let [{:keys [funding gen ledger]} (open! room wallet refund-to (if durable? :host :owner))]
     {:funding funding :owner-ended #(close-gen! ledger wallet gen)})))

(defn- drop-gen!
  "Drop `wallet`'s entry `gen` (and its lease on its parent), delivering
   `result` to its waiters, if that entry is still the wallet's."
  [ledger wallet gen result]
  (doseq [p (update-ledger! ledger
                            (fn [l]
                              (let [{:keys [parent-lease waiters] :as e} (get-in l [:entries wallet])]
                                (if (and e (identical? gen (:gen e)))
                                  [(cond-> (update l :entries dissoc wallet)
                                     parent-lease (release-in parent-lease))
                                   waiters]
                                  [l nil]))))]
    (deliver p result)))

(defn resume-wallet!
  "A replayed funding of closable wallet `wallet` of ledger Room `room` (its
   receipt exists), once the ledger is open (a replay waits for the recovery
   barrier as custody does): the wallet is in this process's custody (its
   funding's outcome was unknown, so the custody stayed) or it is sealed.
   Anything else is a defect (`::no-custody`): after the barrier, no
   unsealed closable wallet of an open ledger is without custody."
  [room wallet]
  (let [ledger (ledger-of room)
        state (custody! ledger (fn [l] [nil (cond (nil? l) ::not-admitted
                                                  (get-in l [:entries wallet]) ::held)]))]
    (case state
      ::held nil
      ::not-admitted (throw (refused ledger nil))
      (when-not (wallet-seal room wallet)
        (throw (no-custody room ledger wallet :funding))))))

(defn- holding
  "The id of the ledger whose entries hold `wallet`, or nil."
  [wallet]
  (some (fn [[id l]] (when (get-in l [:entries wallet]) id)) @ledgers))

(defn- request! [room wallet release-owner?]
  (when-let [ledger (or (holding wallet) (some-> room ledger-of))]
    (update-ledger! ledger
                    (fn [l]
                      [(cond
                         (get-in l [:entries wallet]) (update-in l [:entries wallet] close-entry release-owner?)
                         ;; no entry: a wallet whose owner ended before this
                         ;; process (a fork row of an earlier boot), or one
                         ;; sealed already: the worker seals it, or finds
                         ;; its seal; only an open ledger takes such new work
                         (and room (= :open (:state l)))
                         (assoc-in l [:entries wallet] {:gen (Object.) :state :sealing :room room :leases {}})
                         :else l)
                       nil])))
  nil)

(defn request-close!
  "Ask for the close of `wallet`: no new liability from now; it is sealed
   once its last lease is released (its owner's included). Never waits.
   `room` (its ledger Room) is needed only when this process holds no entry
   for it (an owner that ended before this boot). Idempotent."
  ([wallet] (request! nil wallet false))
  ([room wallet] (request! room wallet false)))

(defn close-wallet!
  "The owner of `wallet` ended: release its `:owner` (a durable wallet's
   `:host`) lease and ask for its close (`request-close!`). Never waits;
   `await-closed!` does."
  [room wallet]
  (request! room wallet true))

(defn closure-state
  "Where `wallet`'s closure is in this process: `:open`, `:closing`,
   `:sealing`, or nil (no entry: not closable here, or sealed)."
  [wallet]
  (some #(get-in % [:entries wallet :state]) (vals @ledgers)))

(defn leased-room
  "The ledger Room of `wallet`'s closure entry in this process, or nil."
  [wallet]
  (some #(get-in % [:entries wallet :room]) (vals @ledgers)))

(defn await-closed!
  "Wait up to `timeout-ms` for `wallet`'s seal: `{:state :sealed :seal s}`,
   `{:state :absent}` (its account never came to exist), or `{:state
   :pending}` (not in time, or, without an entry here, not closed). `room` is
   its ledger Room. A wait that ends, however it ends, leaves nothing behind."
  [room wallet timeout-ms]
  (let [p (promise)
        ledger (ledger-of room)
        waiting? (and ledger
                      (update-ledger! ledger
                                      (fn [l]
                                        (if (get-in l [:entries wallet])
                                          [(update-in l [:entries wallet :waiters] (fnil conj #{}) p) true]
                                          [l false]))))]
    (cond
      waiting?
      (try (or (deref p timeout-ms nil) (deref p 0 {:state :pending}))
           (finally
             (update-ledger! ledger (fn [l]
                                      [(cond-> l (get-in l [:entries wallet])
                                               (update-in [:entries wallet :waiters] disj p))
                                       nil]))))
      (nil? ledger) {:state :absent}
      :else
      (if-let [s (wallet-seal room wallet)]
        {:state :sealed :seal s}
        (if (try (store/-resource-balance (:store room) (kontor/account-ref wallet)) true
                 (catch clojure.lang.ExceptionInfo e
                   (if (= :kontor.resource/account-not-found (:type (ex-data e))) false (throw e))))
          {:state :pending}
          {:state :absent})))))

;; ---------------------------------------------------------------------------
;; Resolvers: replayers of an exact command whose outcome is unknown

(defn- new-resolver [ledger wallet command]
  {:commands [command]
   :thread (thread (str "dvergr-resolver-" wallet) #(run-resolver! ledger wallet))})

(defn start-resolver!
  "Hand `command` to `wallet`'s resolver on `ledger`, a host thread started
   when the wallet has none (at most one per wallet). It replays its
   commands in order, each until `(:attempt! command)` returns true (an
   exception is a retry), backing off between attempts (`backoff-ms`,
   logged every 20), and then releases its `:lease`. `:describe`, when
   given, returns what the command still owes, for the log. A drain stops
   and joins it; what it still holds is boot recovery's to close. Returns
   true when handed over, false when the ledger takes no new thread (not
   admitted, or halted): the obligation is boot recovery's."
  [ledger wallet command]
  (transact! (fn [m]
               (let [l (get m ledger)]
                 (if (or (nil? l) (:halt? l) (= :recovering (:state l)))
                   [m false]
                   [(assoc m ledger
                           (update-in l [:resolvers wallet]
                                      #(if % (update % :commands conj command) (new-resolver ledger wallet command))))
                    true])))))

(defn- run-resolver! [ledger wallet]
  (let [me (Thread/currentThread)
        mine (fn [l] (let [r (get-in l [:resolvers wallet])] (when (identical? me (:thread r)) r)))]
    (loop [n 1]
      (let [l (get @ledgers ledger)]
        (when-let [{[command] :commands} (when-not (:halt? l) (mine l))]
          (if-not command
            ;; nothing left: leave, in the swap that sees nothing left
            (when-not (update-ledger! ledger (fn [l]
                                               (if (empty? (:commands (mine l)))
                                                 [(update l :resolvers dissoc wallet) true]
                                                 [l false])))
              (recur 1))
            (if (try ((:attempt! command)) (catch Throwable _ false))
              (do (update-ledger! ledger (fn [l]
                                           [(cond-> (update-in l [:resolvers wallet :commands] #(vec (remove #{command} %)))
                                              (:lease command) (release-in (:lease command)))
                                            nil]))
                  (recur 1))
              (do (when (zero? (mod n 20))
                    (tel/log! {:level :warn :id ::command-unresolved
                               :data {:ledger ledger :wallet wallet :attempts n
                                      :owes (some-> (:describe command) (apply []))}}
                              "A ledger command's outcome is still unknown; it is replayed"))
                  (try (Thread/sleep (long (backoff-ms n))) (catch InterruptedException _ nil))
                  (recur (inc n))))))))))

(def ^:private refusals
  "The `ex-info` types of a definitive rejection by the ledger's writer or by
   Kontor: the command did not commit, and replaying it changes nothing.
   Kontor's are all of `kontor.resource`'s command and report validations
   (kontor 0.1.40). `:room-store/concurrent-resource-allocation` is none: the
   store resolves it against the receipt itself."
  #{:kontor.resource/insufficient :kontor.resource/invalid-transfer
    :kontor.resource/idempotency-conflict :kontor.resource/immutable-history
    :kontor.resource/unreceipted-posting :kontor.resource/invalid-vector
    :kontor.resource/invalid-unit :kontor.resource/invalid-account
    :kontor.resource/account-not-found :kontor.resource/owner-not-found
    :room-store/terminal-run-resource-allocation :room-store/invalid-run-resource-allocation
    :dvergr.resource.seal/violation
    :dvergr.resource.ledger/invalid-purpose :dvergr.resource.ledger/purpose-conflict :dvergr.resource.ledger/refund-to-conflict})

(defn- refusal?
  "Did the ledger reject the command that failed with `error` definitively
   (a `refusals` type in its cause chain)? Anything else (an interrupt, an
   I/O error, any other `ex-info`) leaves its outcome unknown."
  [error]
  (loop [t error]
    (cond
      (nil? t) false
      (contains? refusals (:type (ex-data t))) true
      :else (recur (.getCause ^Throwable t)))))

(defn fund!
  "Run `submit!`, one exact, replayable ledger command made under lease
   `handle` (a wallet's funding, a debit, an admission), and release the
   lease once its outcome is known: it returned, or the ledger refused it.
   Any other failure (an interrupt, an I/O error) keeps the lease and hands
   the command to the wallet's resolver (`start-resolver!`), which replays
   it until the ledger answers. Returns or throws as `submit!` did."
  [handle submit!]
  (let [outcome (try (submit!) (catch Throwable t t))]
    (if (and (instance? Throwable outcome) (not (refusal? outcome)))
      (when-not (start-resolver! (:ledger handle) (:wallet handle)
                                 {:lease handle
                                  :attempt! #(let [o (try (submit!) :done (catch Throwable t t))]
                                               (or (= :done o) (refusal? o)))})
        (release-lease! handle))
      (release-lease! handle))
    (if (instance? Throwable outcome) (throw outcome) outcome)))

;; ---------------------------------------------------------------------------
;; The close worker: one host thread per ledger while it has wallets to seal

(defn- attempt-seal!
  "One seal attempt of `wallet`, by `ledger`'s worker."
  [ledger wallet]
  (when-let [{:keys [gen room attempt]}
             (update-ledger! ledger
                             (fn [l]
                               (let [e (get-in l [:entries wallet])]
                                 (if (and (= :sealing (:state e)) (not (get-in e [:attempt :running?])))
                                   [(assoc-in l [:entries wallet :attempt :running?] true) e]
                                   [l nil]))))]
    (let [destination (get-in @ledgers [ledger :roots (:id room)])
          outcome (try (store/-seal-wallet! (:store room) {:wallet wallet :exit :close :destination destination})
                       (catch Throwable t t))]
      (if (instance? Throwable outcome)
        (let [n (inc (:n attempt 0))]
          (when (zero? (mod n 20))
            (tel/log! {:level :warn :id ::seal-retrying
                       :data {:wallet wallet :attempts n :error (ex-message outcome)}}
                      "A wallet's seal keeps failing; it is retried"))
          (update-ledger! ledger
                          (fn [l]
                            [(if (identical? gen (get-in l [:entries wallet :gen]))
                               (assoc-in l [:entries wallet :attempt]
                                         {:running? false :n n :last-error (ex-message outcome)
                                          :next-at (+ (System/currentTimeMillis) (backoff-ms n))})
                               l)
                             nil])))
        (drop-gen! ledger wallet gen (if (= :absent (:status outcome))
                                       {:state :absent}
                                       {:state :sealed :seal (:seal outcome)}))))))

(defn- exit-worker?
  "May `ledger`'s worker `me` exit (nothing of its ledger is sealing)? It
   leaves the ledger in the same swap, so work after this starts a new
   worker."
  [ledger me]
  (update-ledger! ledger (fn [l]
                           (if (and (identical? me (:worker l))
                                    (not-any? #(= :sealing (:state %)) (vals (:entries l))))
                             [(dissoc l :worker) true]
                             [l false]))))

(defn- run-worker! [ledger me]
  (loop []
    (let [l (get @ledgers ledger)]
      (when (and (identical? me (:worker l)) (not (:halt? l)))
        (let [now (System/currentTimeMillis)
              due (for [[w e] (:entries l)
                        :when (and (= :sealing (:state e)) (not (get-in e [:attempt :running?]))
                                   (<= (get-in e [:attempt :next-at] 0) now))]
                    w)]
          (if (seq due)
            (do (doseq [w due :while (not (get-in @ledgers [ledger :halt?]))]
                  (try (attempt-seal! ledger w)
                       (catch Throwable t
                         (tel/log! {:level :error :id ::close-worker-failed :data {:wallet w :error (ex-message t)}}))))
                (recur))
            (when-not (exit-worker? ledger me)
              (try (.poll ^ArrayBlockingQueue (:wake me) 25 TimeUnit/MILLISECONDS)
                   (catch InterruptedException _ nil))
              (recur))))))))

;; ---------------------------------------------------------------------------
;; Admission: the recovery barrier's fence (`dvergr.resource.recovery`)

(defn admit!
  "The admission of Room `room`, whose root wallet is `root`, on its ledger
   `ledger`. Returns `:recover` when it is the ledger's first in this
   process (or the first since it stopped, or since its recovery failed):
   the ledger is `:recovering` now, nothing else of it runs, and the caller
   recovers it and ends with `recovered!` or `recovery-failed!`. Otherwise
   nil once the ledger is open and `root` is one of its roots; while it
   recovers, an admission waits for the barrier (to the admission
   deadline). Refused while the ledger is stopping."
  [ledger room root]
  (let [until (+ (System/currentTimeMillis) *admission-wait-ms*)]
    (loop []
      (let [r (transact! (fn [m]
                           (let [l (get m ledger)]
                             (case (:state l)
                               nil [(assoc m ledger {:state :recovering :recovered (promise)
                                                     :roots {(:id room) root} :entries {}})
                                    :recover]
                               :recovering [m (:recovered l)]
                               :open [(assoc-in m [ledger :roots (:id room)] root) nil]
                               :stopping [m ::stopping]))))]
        (cond
          (= ::stopping r) (throw (refused ledger :stopping))
          (instance? clojure.lang.IPending r)
          (let [left (- until (System/currentTimeMillis))]
            (when (or (<= left 0) (= ::timeout (deref r left ::timeout)))
              (throw (ex-info "The ledger is still recovering: the Room is not admitted"
                              {:type ::ledger-recovering :ledger ledger :room-id (:id room)})))
            (recur))
          :else r)))))

(defn- end-recovery! [ledger f]
  (when-let [p (transact! (fn [m]
                            (let [l (get m ledger)]
                              (if (= :recovering (:state l))
                                [(f m) (:recovered l)]
                                [m nil]))))]
    (deliver p true)))

(defn- durable-entry
  "The entry restoring durable wallet `wallet`'s custody at a start: open
   under its host's lease, or, when its close was requested before
   (`close?`), sealing (no lease: the close worker seals it once every
   wallet that drew from it is sealed)."
  [ledger room wallet refund-to close?]
  (if close?
    {:gen (Object.) :room room :refund-to refund-to :state :sealing :leases {}}
    {:gen (Object.) :room room :refund-to refund-to :state :open
     :leases {{:ledger ledger :wallet wallet :token (Object.)} {:kind :host}}}))

(defn recovered!
  "`ledger`'s recovery committed: it is open. In the same swap the durable
   wallets recovery kept open (`durable`: `[{:wallet :refund-to :close?}]`;
   a pool refunds to a Room root, so it takes no `:child` lease) are back in
   custody, with `room` as their ledger Room: after the barrier no unsealed
   closable wallet of an open ledger is without custody."
  ([ledger] (recovered! ledger nil nil))
  ([ledger room durable]
   (end-recovery! ledger
                  #(update % ledger
                           (fn [l]
                             (-> (reduce (fn [l {:keys [wallet refund-to close?]}]
                                           (cond-> l
                                             (not (get-in l [:entries wallet]))
                                             (assoc-in [:entries wallet]
                                                       (durable-entry ledger room wallet refund-to close?))))
                                         l durable)
                                 (assoc :state :open)
                                 (dissoc :recovered)
                                 (with-worker ledger)))))))

(defn recovery-failed!
  "`ledger`'s recovery failed: it is not admitted, and its next admission
   recovers it again; custody waiting for it is refused."
  [ledger]
  (end-recovery! ledger #(dissoc % ledger)))

;; ---------------------------------------------------------------------------
;; Shutdown

(def ^:private live-kinds
  "Leases whose holder is code still running: its effect is recorded by
   nobody else yet. A funding, dispatch or child lease is not: the first two
   are replayers of an exact command, stoppable (their obligation is
   durable and boot recovery closes it), the last waits for its child."
  #{:owner :scope :debit :admission})

(defn- held-durably?
  "Is entry `e` a durable wallet only its host holds open (`:host`)? It
   outlives the process: a drain neither waits for it nor reports it."
  [e]
  (and (= :open (:state e)) (seq (:leases e))
       (every? #(= :host (:kind %)) (vals (:leases e)))))

(defn- live-writers
  "The wallets of ledger value `l` with a live writer: a lease of a live
   kind that no resolver holds."
  [l]
  (let [resolving (into #{} (comp (mapcat :commands) (keep :lease)) (vals (:resolvers l)))]
    (vec (distinct (for [[w e] (:entries l)
                         [h {:keys [kind]}] (:leases e)
                         :when (and (live-kinds kind) (not (resolving h)))]
                     w)))))

(defn stopping-ledgers
  "The ledgers a drain left stopping: what a later stop resumes."
  []
  (into #{} (keep (fn [[id l]] (when (= :stopping (:state l)) id))) @ledgers))

(defn- halt!
  "Stop `ledger` after its drain's deadline: nil once it stopped (its
   threads exited, its custody is forgotten and what it still owed is
   logged for boot recovery), else why it is still stopping."
  [ledger join-ms]
  (let [[l why] (transact! (fn [m]
                             (let [l (get m ledger)
                                   live (some-> l live-writers seq vec)]
                               (cond
                                 (nil? l) [m nil]
                                 (= :recovering (:state l)) [m [nil {:recovering true}]]
                                 live [m [nil {:live-writers live}]]
                                 :else (let [l (assoc l :halt? true)] [(assoc m ledger l) [l nil]])))))]
    (if-not l
      why
      (let [worker (:worker l)
            threads (cons (:thread worker) (map :thread (vals (:resolvers l))))
            until (+ (System/currentTimeMillis) join-ms)]
        (some-> ^ArrayBlockingQueue (:wake worker) (.offer true))
        (doseq [{:keys [^Thread thread]} (vals (:resolvers l))] (.interrupt thread))
        (doseq [^Thread t (remove nil? threads)]
          (.join t (max 1 (- until (System/currentTimeMillis)))))
        (if-let [alive (seq (filter #(and % (.isAlive ^Thread %)) threads))]
          {:threads (mapv #(.getName ^Thread %) alive)}
          (let [l (transact! (fn [m] [(dissoc m ledger) (get m ledger)]))]
            (doseq [[_ e] (:entries l) p (:waiters e)] (deliver p {:state :pending}))
            (when (or (seq (remove (comp held-durably? val) (:entries l))) (seq (:resolvers l)))
              (tel/log! {:level :warn :id ::obligations-left-to-boot
                         :data {:ledger ledger
                                :wallets (into {} (comp (remove (comp held-durably? val))
                                                        (map (fn [[w e]] [w {:state (:state e)
                                                                             :leases (frequencies (map :kind (vals (:leases e))))}])))
                                               (:entries l))
                                :unresolved (into {} (map (fn [[w r]] [w (mapv #(some-> (:describe %) (apply [])) (:commands r))]))
                                                  (:resolvers l))}}
                        "Obligations not closed at shutdown: the next start's recovery closes them"))
            nil))))))

(defn drain!
  "Shutdown of the ledgers `ids` (those of the stores about to be released),
   after every Room joined. Each moves to `:stopping` (one still recovering
   once its recovery ends): no new custody, and its closes go on to the
   deadline `deadline-ms` (a durable wallet its host holds open is no close
   to wait for: it stays open, and the next start restores it). Then each ledger without a live writer
   (`live-kinds`) stops: its close worker and resolvers are stopped and
   joined (for at most `deadline-ms` more) until they exited; what they
   still owed is logged, and boot recovery closes it. Returns nil when every
   ledger stopped, else `{ledger why}` for each one still `:stopping`
   (`:live-writers`, `:threads` alive, `:recovering`): its stores stay, and
   a later drain resumes it (`stopping-ledgers`)."
  [ids deadline-ms]
  (let [until (+ (System/currentTimeMillis) deadline-ms)
        stop! #(transact! (fn [m] [(reduce (fn [m id] (cond-> m (= :open (get-in m [id :state]))
                                                              (assoc-in [id :state] :stopping)))
                                           m ids)
                                   nil]))
        busy? #(some (fn [id] (let [l (get @ledgers id)]
                                (or (= :recovering (:state l))
                                    (some (comp not held-durably?) (vals (:entries l))))))
                     ids)]
    (loop []
      (stop!)
      (when (and (busy?) (< (System/currentTimeMillis) until))
        (Thread/sleep 25)
        (recur)))
    (stop!)
    (not-empty (into {} (keep (fn [id] (when-let [why (halt! id deadline-ms)] [id why]))) ids))))
