(ns dvergr.resource.lifecycle
  "The closure custody of closable wallets in this process (design v4 §5):
   leases, the close worker of each ledger, funding resolvers, the ledger
   recovery barrier's bookkeeping and the shutdown drain. `dvergr.resource`
   is the facade over it."
  (:require [dvergr.room.store :as store]
            [kontor.resource.identity :as kontor]
            [taoensso.telemere :as tel])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

(defn- room-root [room-id]
  (UUID/nameUUIDFromBytes (.getBytes (str "dvergr/resource/room|" room-id) StandardCharsets/UTF_8)))

;; ---------------------------------------------------------------------------
;; Wallet closure (design v4, `ledger-hold-return-fix-v4.md` §5)
;;
;; A closable wallet (a Run's, a granted fork's) is sealed by the ledger once
;; its owner ended and nothing can move value into or out of it any more
;; (`dvergr.resource.seal`). Within this process every piece of work that
;; still can holds a lease on it, in one table:
;;
;; - `:owner`, from the wallet's opening until its owner ends (a Run's
;;   finish, a fork world's completion);
;; - `:funding`, while the call that funds it may still commit;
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
;; while it is `:closing` (it adds none, it only delays the seal). A close request
;; moves it to `:closing`; the release of its last lease (in the same swap)
;; to `:sealing`, where its ledger's close worker, the only one that seals,
;; finds it. Nothing waits on itself, and the Room root is never leased or
;; sealed. A lease taken on a wallet without an entry (the root) is no lease.
;; Each entry has its own identity (`:gen`): a worker's attempt or an owner's
;; completion callback acts on the entry it was made for, never on a later
;; one under the same wallet id.

(defonce ^:private wallet-leases
  ;; wallet uuid -> {:gen identity :state :open|:closing|:sealing
  ;;                 :leases {handle {:kind :subject}}
  ;;                 :room ledger room, :ledger its id
  ;;                 :refund-to uuid, :parent-lease [wallet handle]
  ;;                 :destination where a wallet without refund-to refunds
  ;;                 :waiters #{promise} :attempt {:running? :n :next-at}}
  (atom {}))

(def ^:dynamic *close-await-ms*
  "How long a Run's finish waits for its wallet's seal before it publishes
   with `:run/wallet-closure :pending` (the seal still happens)."
  30000)

(defn- seal-store
  "The ledger store a seal is made on: the wallet's ledger Room's own."
  [room]
  (let [s (:store room)]
    (when-not (satisfies? store/PWalletSeal s)
      (throw (ex-info "Room has no ledger that seals wallets"
                      {:type ::resource-store-unavailable :room-id (:id room)})))
    s))

(defn- sealing-store
  "`room`'s store when its ledger seals wallets, else nil (a Room without a
   conserved-resource ledger has no closable wallet)."
  [room]
  (let [s (:store room)] (when (satisfies? store/PWalletSeal s) s)))

(declare signal-close!)

(defn- settle-entry
  "`e` after a lease left it: a closing wallet without leases is sealing."
  [e]
  (if (and (= :closing (:state e)) (empty? (:leases e))) (assoc e :state :sealing) e))

(defn- release-in [m wallet handle]
  (if (get-in m [wallet :leases handle])
    (update m wallet #(settle-entry (update % :leases dissoc handle)))
    m))

(defn- signal-sealing!
  "Signal the close worker of every wallet that `old` → `new` moved to
   `:sealing`."
  [old new]
  (doseq [[w e] new
          :when (and (= :sealing (:state e))
                     (not (and (= :sealing (get-in old [w :state]))
                               (identical? (:gen e) (get-in old [w :gen])))))]
    (signal-close! (:ledger e))))

(defn release-lease!
  "Release lease `handle` on `wallet` (idempotent; nil is no lease)."
  [wallet handle]
  (when handle
    (let [[old new] (swap-vals! wallet-leases release-in wallet handle)]
      (signal-sealing! old new)))
  nil)

(defn- lease-states
  "The states in which a lease of `kind` is granted."
  [kind]
  (if (= :debit kind) #{:open :closing} #{:open}))

(defn- acquire-in
  "`m` with lease `handle` on `wallet`, when its state grants `kind`."
  [m wallet handle kind subject]
  (if (contains? (lease-states kind) (get-in m [wallet :state]))
    (assoc-in m [wallet :leases handle] {:kind kind :subject subject})
    m))

(defn acquire-lease!
  "A lease of `kind` on `subject` for `wallet`: its handle, or nil when
   `wallet` has no entry in this process (the Room root). Liability is leased
   only while the wallet is `:open`, otherwise `::wallet-closing` is thrown;
   a `:debit` also while it is `:closing`, otherwise `::wallet-sealed`."
  [wallet kind subject]
  (let [handle (Object.)
        [old new] (swap-vals! wallet-leases acquire-in wallet handle kind subject)]
    (cond
      (get-in new [wallet :leases handle]) handle
      (nil? (get old wallet)) nil
      (= :debit kind) (throw (ex-info "The wallet is sealing: it takes no charge any more"
                                      {:type ::wallet-sealed :wallet wallet :lease kind
                                       :state (get-in old [wallet :state])}))
      :else (throw (ex-info "The wallet is closing: it takes no new liability"
                            {:type ::wallet-closing :wallet wallet :lease kind
                             :state (get-in old [wallet :state])})))))

(defn- close-entry [e release-owner?]
  (settle-entry
   (cond-> e
     release-owner? (update :leases #(into {} (remove (comp #{:owner} :kind val)) %))
     (= :open (:state e)) (assoc :state :closing))))

(defn- close-gen!
  "The owner of `wallet`'s entry `gen` ended: release its `:owner` lease and
   ask for its close, if that entry is still the wallet's."
  [wallet gen]
  (let [[old new] (swap-vals! wallet-leases
                              (fn [m]
                                (if (identical? gen (get-in m [wallet :gen]))
                                  (update m wallet close-entry true)
                                  m)))]
    (signal-sealing! old new))
  nil)

(defn open-wallet!
  "Begin the closure custody of closable wallet `wallet` of ledger Room
   `room`, refunding to `refund-to` (its grant source), BEFORE the call that
   funds it can commit: its `:owner` and `:funding` leases, and a `:child`
   lease on `refund-to` (refused while that wallet is closing). Returns
   `{:funding handle :owner-ended (fn [])}`: release the funding lease once
   the funding's outcome is known (`fund!`); `:owner-ended` is the owner's
   end for this custody only (a later one under the same id is not
   touched), safe to call before or after anything else, more than once."
  [room wallet refund-to]
  (let [child (acquire-lease! refund-to :child wallet)
        gen (Object.) owner (Object.) funding (Object.)
        ledger (store/-ledger-id (seal-store room))
        [old _] (swap-vals! wallet-leases
                            (fn [m]
                              (if (contains? m wallet)
                                m
                                (assoc m wallet {:gen gen :state :open :room room :ledger ledger
                                                 :refund-to refund-to
                                                 :destination (room-root (:id room))
                                                 :parent-lease (when child [refund-to child])
                                                 :leases {owner {:kind :owner} funding {:kind :funding}}}))))]
    (when (contains? old wallet)
      (release-lease! refund-to child)
      (throw (ex-info "The wallet is open already" {:type ::wallet-open :wallet wallet})))
    {:funding funding :owner-ended #(close-gen! wallet gen)}))

(defn- drop-gen!
  "Drop `wallet`'s entry `gen` (and its lease on its parent), delivering
   `result` to its waiters, if that entry is still the wallet's."
  [wallet gen result]
  (let [[old new] (swap-vals! wallet-leases
                              (fn [m]
                                (let [{:keys [parent-lease] :as e} (get m wallet)]
                                  (if (and e (identical? gen (:gen e)))
                                    (let [m (dissoc m wallet)]
                                      (if-let [[parent handle] parent-lease]
                                        (release-in m parent handle)
                                        m))
                                    m))))]
    (when (identical? gen (get-in old [wallet :gen]))
      (doseq [p (get-in old [wallet :waiters])] (deliver p result)))
    (signal-sealing! old new)))

(defn resume-wallet!
  "A replayed funding of closable wallet `wallet` (its receipt exists):
   unless it is sealed, or this process holds its custody already, its
   custody begins as `open-wallet!`'s does, without a funding call. So a
   wallet whose funding is answered from its receipt is fenced like any
   other: its dispatches and children take leases, and its owner's end
   closes it. The ledger is authoritative: a seal found after the custody
   was installed (a close of it that committed meanwhile) drops it again."
  [room wallet refund-to]
  (when-not (or (contains? @wallet-leases wallet)
                (store/-wallet-seal (seal-store room) wallet))
    (when-let [{:keys [funding]}
               (try (open-wallet! room wallet refund-to)
                    (catch clojure.lang.ExceptionInfo e
                      ;; another caller began it meanwhile
                      (when-not (= ::wallet-open (:type (ex-data e))) (throw e))))]
      (let [gen (get-in @wallet-leases [wallet :gen])]
        (release-lease! wallet funding)
        (when-let [s (store/-wallet-seal (seal-store room) wallet)]
          (drop-gen! wallet gen {:state :sealed :seal s}))))))

;; Funding: the `:funding` lease is released only once the funding's outcome
;; is known. A call that returned or that the ledger refused is known; one
;; interrupted, or failing otherwise, may still commit (Datahike's writer has
;; it queued): a resolver replays the exact command until the ledger answers.

(defonce ^:private funding-resolvers (atom #{}))   ; {:thread :stop?}

(defn- refusal?
  "Did the ledger answer `error` (an `ex-info` with a `:type` in its chain,
   on a caller that was not interrupted), so its command did not commit?"
  [error]
  (and (not (.isInterrupted (Thread/currentThread)))
       (loop [t error]
         (cond
           (nil? t) false
           (or (instance? InterruptedException t)
               (instance? java.util.concurrent.CancellationException t)
               (instance? java.io.IOException t)
               (instance? java.util.concurrent.TimeoutException t)) false
           (:type (ex-data t)) true
           :else (recur (.getCause ^Throwable t))))))

(defn- resolve-funding!
  "Keep `wallet`'s funding lease `funding` until replaying `submit!` (the
   exact command) gets the ledger's answer, on a host thread of its own."
  [wallet funding submit!]
  (let [stop? (atom false)
        entry (atom nil)
        thread (Thread.
                ^Runnable
                (fn []
                  (loop [n 1]
                    (when-not @stop?
                      (let [outcome (try (submit!) :funded (catch Throwable t t))]
                        (if (or (= :funded outcome) (refusal? outcome))
                          (release-lease! wallet funding)
                          (do (when (zero? (mod n 20))
                                (tel/log! {:level :warn :id ::funding-unresolved
                                           :data {:wallet wallet :attempts n :error (ex-message outcome)}}
                                          "A wallet's funding outcome is still unknown; it is replayed"))
                              (try (Thread/sleep (long (min 2000 (* 25 (bit-shift-left 1 (min n 7))))))
                                   (catch InterruptedException _ nil))
                              (recur (inc n)))))))
                  (swap! funding-resolvers disj @entry))
                (str "dvergr-funding-resolver-" wallet))]
    (reset! entry {:thread thread :stop? stop? :ledger (get-in @wallet-leases [wallet :ledger])})
    (swap! funding-resolvers conj @entry)
    (doto thread (.setDaemon true) (.start))
    nil))

(defn fund!
  "Run `submit!`, the call that funds `wallet` (`open-wallet!`'s `funding`
   lease held), and release the lease once its outcome is known: it returned,
   or the ledger refused it. Any other failure (an interrupt, an I/O error)
   keeps the lease and hands the command to a resolver that replays it until
   the ledger answers. Returns or throws as `submit!` did. The same holds for
   any lease held around one exact, replayable ledger command (a debit, an
   admission)."
  [wallet funding submit!]
  (let [outcome (try (submit!) (catch Throwable t t))]
    (if (and (instance? Throwable outcome) (not (refusal? outcome)))
      (resolve-funding! wallet funding submit!)
      (release-lease! wallet funding))
    (if (instance? Throwable outcome) (throw outcome) outcome)))

(defn- request! [room wallet release-owner?]
  (let [ledger (some-> room sealing-store store/-ledger-id)
        [old new] (swap-vals! wallet-leases
                              (fn [m]
                                (cond
                                  (contains? m wallet) (update m wallet close-entry release-owner?)
                                  ;; no entry: a wallet whose owner ended before
                                  ;; this process (a fork row of an earlier
                                  ;; boot), or one sealed already: the worker
                                  ;; seals it, or finds its seal
                                  ledger (assoc m wallet {:gen (Object.) :state :sealing :room room
                                                        :ledger ledger
                                                        :destination (room-root (:id room))
                                                        :leases {}})
                                  :else m)))]
    (signal-sealing! old new))
  nil)

(defn request-close!
  "Ask for the close of `wallet`: no new liability from now; it is sealed
   once its last lease is released (its owner's included). Never waits.
   `room` (its ledger Room) is needed only when this process holds no entry
   for it (an owner that ended before this boot). Idempotent."
  ([wallet] (request! nil wallet false))
  ([room wallet] (request! room wallet false)))

(defn close-wallet!
  "The owner of `wallet` ended: release its `:owner` lease and ask for its
   close (`request-close!`). Never waits; `await-closed!` does."
  [room wallet]
  (request! room wallet true))

(defn closure-state
  "Where `wallet`'s closure is in this process: `:open`, `:closing`,
   `:sealing`, or nil (no entry: not closable here, or sealed)."
  [wallet]
  (get-in @wallet-leases [wallet :state]))

(defn leased-room
  "The ledger Room of `wallet`'s closure entry in this process, or nil."
  [wallet] (get-in @wallet-leases [wallet :room]))

(defn wallet-seal
  "The ledger's seal of `wallet` in ledger Room `room`, or nil (also when
   the Room has no sealing ledger)."
  [room wallet]
  (some-> (sealing-store room) (store/-wallet-seal wallet)))

(defn await-closed!
  "Wait up to `timeout-ms` for `wallet`'s seal: `{:state :sealed :seal s}`,
   `{:state :absent}` (its account never came to exist), or `{:state
   :pending}` (not in time, or, without an entry here, not closed). `room` is
   its ledger Room. A wait that times out leaves nothing behind."
  [room wallet timeout-ms]
  (let [p (promise)
        [old _] (swap-vals! wallet-leases
                            (fn [m] (if (contains? m wallet)
                                      (update-in m [wallet :waiters] (fnil conj #{}) p)
                                      m)))]
    (cond
      (contains? old wallet)
      (let [r (deref p timeout-ms ::timeout)]
        (if (= ::timeout r)
          (do (swap! wallet-leases (fn [m] (if (contains? m wallet)
                                             (update-in m [wallet :waiters] disj p)
                                             m)))
              (deref p 0 {:state :pending}))
          r))
      (nil? (sealing-store room)) {:state :absent}
      :else
      (if-let [s (store/-wallet-seal (sealing-store room) wallet)]
        {:state :sealed :seal s}
        (if (try (store/-resource-balance (:store room) (kontor/account-ref wallet)) true
                 (catch clojure.lang.ExceptionInfo e
                   (if (= :kontor.resource/account-not-found (:type (ex-data e))) false (throw e))))
          {:state :pending}
          {:state :absent})))))

;; The close worker: one host thread per ledger while it has wallets to seal.

(defonce ^:private close-workers (atom {}))   ; ledger id -> {:thread :queue :stop?}
(def ^:private close-worker-lock (Object.))

(defn- attempt-seal!
  "One seal attempt of `wallet`, by its ledger's worker."
  [wallet]
  (let [[old new] (swap-vals! wallet-leases
                              (fn [m]
                                (if (and (= :sealing (get-in m [wallet :state]))
                                         (not (get-in m [wallet :attempt :running?])))
                                  (assoc-in m [wallet :attempt :running?] true)
                                  m)))]
    (when (and (get-in new [wallet :attempt :running?]) (not (get-in old [wallet :attempt :running?])))
      (let [{:keys [gen room destination attempt]} (get new wallet)
            outcome (try (store/-seal-wallet! (seal-store room)
                                              {:wallet wallet :exit :close :destination destination})
                         (catch Throwable t t))]
        (if (instance? Throwable outcome)
          (let [n (inc (:n attempt 0))]
            (when (zero? (mod n 20))
              (tel/log! {:level :warn :id ::seal-retrying
                         :data {:wallet wallet :attempts n :error (ex-message outcome)}}
                        "A wallet's seal keeps failing; it is retried"))
            (swap! wallet-leases
                   (fn [m] (if (identical? gen (get-in m [wallet :gen]))
                             (assoc-in m [wallet :attempt]
                                       {:running? false :n n :last-error (ex-message outcome)
                                        :next-at (+ (System/currentTimeMillis)
                                                    (min 2000 (* 25 (bit-shift-left 1 (min n 7)))))})
                             m))))
          (drop-gen! wallet gen (if (= :absent (:status outcome))
                                  {:state :absent}
                                  {:state :sealed :seal (:seal outcome)})))))))

(defn- due [ledger now]
  (for [[w e] @wallet-leases
        :when (and (= ledger (:ledger e)) (= :sealing (:state e))
                   (not (get-in e [:attempt :running?]))
                   (<= (get-in e [:attempt :next-at] 0) now))]
    w))

(defn- exit-worker?
  "Under the worker lock: may `ledger`'s worker `me` exit (nothing of its
   ledger is sealing)? It leaves the worker table in the same step, so a
   signal after this starts a new worker."
  [ledger me]
  (locking close-worker-lock
    (when-not (some (fn [[_ e]] (and (= ledger (:ledger e)) (= :sealing (:state e))))
                    @wallet-leases)
      (swap! close-workers (fn [ws] (if (identical? (:queue me) (get-in ws [ledger :queue]))
                                      (dissoc ws ledger)
                                      ws)))
      true)))

(defn- run-close-worker! [ledger {:keys [^java.util.concurrent.BlockingQueue queue stop?] :as me}]
  (loop []
    (when-not @stop?
      (let [ws (due ledger (System/currentTimeMillis))]
        (if (seq ws)
          (do (doseq [w ws :while (not @stop?)]
                (try (attempt-seal! w)
                     (catch Throwable t
                       (tel/log! {:level :error :id ::close-worker-failed :data {:wallet w :error (ex-message t)}}))))
              (recur))
          (when-not (exit-worker? ledger me)
            (.poll queue 25 java.util.concurrent.TimeUnit/MILLISECONDS)
            (recur)))))))

(defn- signal-close!
  "Wake (or start) the close worker of `ledger`."
  [ledger]
  (locking close-worker-lock
    (if-let [{:keys [^java.util.concurrent.BlockingQueue queue]} (get @close-workers ledger)]
      (.offer queue true)
      (let [me {:queue (java.util.concurrent.LinkedBlockingQueue.) :stop? (atom false)}
            thread (doto (Thread. ^Runnable #(run-close-worker! ledger me)
                                  (str "dvergr-close-worker-" ledger))
                     (.setDaemon true))]
        (swap! close-workers assoc ledger (assoc me :thread thread))
        (.start thread)))))

(defn- stop-threads!
  "Stop the close workers and funding resolvers of the ledgers `mine?`
   accepts (all, without one) and wait (at most `timeout-ms`) for each to
   exit: an attempt in flight ends first."
  ([timeout-ms] (stop-threads! timeout-ms (constantly true)))
  ([timeout-ms mine?]
  (let [workers (locking close-worker-lock
                  (let [ws (into {} (filter (comp mine? key)) @close-workers)]
                    (swap! close-workers #(apply dissoc % (keys ws)))
                    (vals ws)))
        resolvers (filter (comp mine? :ledger) @funding-resolvers)]
    (doseq [{:keys [stop? ^java.util.concurrent.BlockingQueue queue]} workers]
      (reset! stop? true) (.offer queue true))
    (doseq [{:keys [stop? ^Thread thread]} resolvers]
      (reset! stop? true) (.interrupt thread))
    (doseq [{:keys [^Thread thread]} (concat workers resolvers)]
      (.join thread (long timeout-ms))))))

(declare recovered-ledgers)

(defn ledgers-of
  "The ledger ids of `rooms`' sealing stores: what a shutdown drains
   (`drain-closes!`)."
  [rooms]
  (into #{} (keep #(some-> % sealing-store store/-ledger-id)) rooms))

(defn- live-writers
  "Wallets something can still write into or out of: a lease other than a
   child's edge (an owner, a funding, a dispatch, a scope, a debit, an
   admission) is a live writer, whose wallet the ledger cannot close yet."
  [m]
  (vec (for [[w e] m
             :when (some #(not= :child (:kind %)) (vals (:leases e)))]
         w)))

(defn drain-closes!
  "Shutdown, after every Room joined and before the ledger stores are
   released (design v4 §6.5), for the ledgers `ledgers` (the stores about to
   be released, `ledgers-of`; every ledger of the process without it): wait
   until `deadline-ms` for every wallet of them already closing to seal.
   Returns `{:live-writers [wallet …]}` when one of their wallets still has
   a live writer (`live-writers`): nothing is stopped, the caller keeps the
   stores and the home and stops again later. Otherwise their close workers
   and funding resolvers stop (an attempt in flight ends first, so none
   touches a released store), what is left of them is forgotten and
   returned as `{:unresolved [wallet …]}`: an unsealed wallet in the ledger
   is the durable obligation, which the next start's recovery closes."
  ([deadline-ms] (drain-closes! deadline-ms nil))
  ([deadline-ms ledgers]
   (let [mine? (if ledgers #(contains? ledgers %) (constantly true))
         ours (fn [] (into {} (filter (comp mine? :ledger val)) @wallet-leases))
         until (+ (System/currentTimeMillis) deadline-ms)]
     (loop []
       (when (and (some (fn [[_ e]] (#{:closing :sealing} (:state e))) (ours))
                  (< (System/currentTimeMillis) until))
         (Thread/sleep 25)
         (recur)))
     (if-let [live (seq (live-writers (ours)))]
       {:live-writers (vec live)}
       (do
         (stop-threads! 10000 mine?)
         ;; a start after this is a cold start again: its ledgers recover first
         (swap! recovered-ledgers #(into #{} (remove mine?) %))
         (let [[old _] (swap-vals! wallet-leases #(into {} (remove (comp mine? :ledger val)) %))
               left (vec (keys (into {} (filter (comp mine? :ledger val)) old)))]
           (when (seq left)
             (tel/log! {:level :warn :id ::closes-left-to-boot :data {:wallets left}}
                       "Wallets not sealed at shutdown: the next start's recovery closes them"))
           {:unresolved left}))))))

(defonce ^:private recovered-ledgers (atom #{}))
(defonce ^:private ledger-locks (atom {}))

(defn- ledger-lock [ledger]
  (or (get @ledger-locks ledger)
      (get (swap! ledger-locks #(if (contains? % ledger) % (assoc % ledger (Object.)))) ledger)))

(defn ensure-ledger-recovered!
  "The cold-start recovery barrier of durable Room `room`'s ledger
   (`dvergr.resource.seal/recover!`), once per ledger per process, before
   the Room admits work: what a crash or an earlier process left is
   forfeited, consumed or sealed (design v4 §7). Serialized per ledger:
   concurrent first admissions wait for the one recovery. Wallets in custody
   here are live and left alone. A failure is logged with the plan and the
   error and thrown; the ledger is not marked recovered, so the next
   admission tries again. Never call it for a fork room (its store is a
   branch of its durable room's); a Room without a sealing ledger has
   nothing to recover."
  [room]
  (when-let [s (sealing-store room)]
    (let [ledger (store/-ledger-id s)]
      (when-not (contains? @recovered-ledgers ledger)
        (locking (ledger-lock ledger)
          (when-not (contains? @recovered-ledgers ledger)
            (let [plan (atom nil)
                  summary (try
                            (store/-recover-ledger! s {:skip? #(contains? @wallet-leases %)
                                                       :default-root (room-root (:id room))
                                                       :log-plan! #(reset! plan %)})
                            (catch Throwable t
                              (tel/log! {:level :error :id ::ledger-recovery-failed
                                         :data {:room-id (:id room) :ledger ledger :plan @plan
                                                :error (ex-message t)}}
                                        "Ledger recovery failed: the Room is not admitted")
                              (throw (ex-info "Ledger recovery failed" {:type ::recovery-failed
                                                                         :room-id (:id room)} t))))]
              (tel/log! {:level :info :id ::ledger-recovered
                         :data (assoc summary :room-id (:id room) :ledger ledger)}
                        "Ledger recovered")
              (swap! recovered-ledgers conj ledger))))))))

(defn ^:no-doc reset-process-state!
  "Forget every wallet's closure custody in this process, as a restart does:
   the close workers and funding resolvers stop first (an attempt in flight
   ends), and the completion callbacks of earlier custody no longer act. For
   tests of the recovery after a crash."
  []
  (stop-threads! 10000)
  (reset! wallet-leases {})
  (reset! recovered-ledgers #{})
  nil)
