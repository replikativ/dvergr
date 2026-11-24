(ns dvergr.resource
  "Conserved, affine authority for Rooms and Runs.

   Resource facts live in the durable control Room store. Work-world forks may
   create or discard speculative application state, but they never copy or
   settle this authority: a child receives resources only through one governed
   Kontor transfer from its parent wallet."
  (:require [dvergr.model.registry :as registry]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as store]
            [kontor.resource.identity :as kontor]
            [org.replikativ.spindel.v2.core :as v2]
            [taoensso.telemere :as tel])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

(def microdollars
  "The initial numeraire coordinate. Other coordinates remain ordinary data and
   may be installed by the trusted host API."
  "microUSD")

(def model-dispatches
  "Optional conserved allowance for native provider HTTP dispatch admissions.
   This is neither a token budget nor a price. Each retry needs another unit."
  "model-dispatch")

(def cli-run-admissions
  "One bounded, non-resumable Claude text Run, not one internal HTTP request."
  "cli-run-admission")

(def ^:dynamic *model-scope*
  "Trusted process-local scope for a resource-governed model worker. Balances
   remain in Kontor's control store, never in this binding or a forked counter."
  nil)

(defn- stable-id [value]
  (UUID/nameUUIDFromBytes
   (.getBytes (str value) StandardCharsets/UTF_8)))

(defn room-wallet-id
  "Stable wallet UUID for a durable Room keyword."
  [room-id]
  (stable-id (str "dvergr/resource/room|" room-id)))

(defn run-wallet-id
  "A Run's durable UUID is also its wallet identity."
  [run-id]
  run-id)

(defn allocation-id [run-id]
  (stable-id (str "dvergr/resource/allocation|" run-id)))

(defn- resource-store! [room]
  (let [resource-store (:store room)]
    (when-not (satisfies? store/PResourceStore resource-store)
      (throw (ex-info "Room has no durable conserved-resource store"
                      {:type ::resource-store-unavailable
                       :room-id (:id room)})))
    resource-store))

(defn install-connection!
  "Install the minimal Kontor kernel and the Room's root wallet on `conn`.

   This is a trusted boot boundary, not an SCI capability. The chat entity must
   already exist so its lookup ref can own the wallet. Database initialization
   loads only at this host boot boundary, not in model/gateway clients."
  [conn room-id chat-id]
  ((requiring-resolve 'dvergr.resource.datahike/install-connection!) conn room-id chat-id))

(defn install-unit!
  "Trusted host operation: install a resource coordinate in a Room's book."
  [room spec]
  (store/-install-resource-unit! (resource-store! room) spec))

(defn balance
  "Read a Room root wallet, or an explicitly named wallet UUID/ref."
  ([room]
   (balance room (kontor/account-ref (room-wallet-id (:id room)))))
  ([room account]
   (store/-resource-balance (resource-store! room) account)))

(defn run-balance [room run-id]
  (balance room (kontor/account-ref (run-wallet-id run-id))))

(defn run-wallet-balance
  "The balance of Run `run-id`'s wallet, or nil when the Run has none: its
   Room has no conserved-resource store, or the Run was never granted a
   wallet. A failed read throws."
  [room run-id]
  (try
    (run-balance room run-id)
    (catch clojure.lang.ExceptionInfo e
      (if (contains? #{::resource-store-unavailable :kontor.resource/account-not-found}
                     (:type (ex-data e)))
        nil
        (throw e)))))

(defn mint!
  "Trusted host provisioning operation. `spec` requires a stable UUID `:id`
   plus a positive `:resources` vector; minting is never exposed inside SCI."
  [room {:keys [id resources effective-date posted-at actor]}]
  (store/-transfer-resources!
   (resource-store! room)
   (cond-> {:id id
            :kind :mint
            :source kontor/source-account
            :destination (kontor/account-ref (room-wallet-id (:id room)))
            :resources resources}
     effective-date (assoc :effective-date effective-date)
     posted-at (assoc :posted-at posted-at)
     actor (assoc :actor actor))))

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
                                                 :destination (room-wallet-id (:id room))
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

(defn- resume-wallet!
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
                                                        :destination (room-wallet-id (:id room))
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

(defn- leased-room [wallet] (get-in @wallet-leases [wallet :room]))

(defn wallet-seal
  "The ledger's seal of `wallet` in ledger Room `room`, or nil (also when
   the Room has no sealing ledger)."
  [room wallet]
  (some-> (sealing-store room) (store/-wallet-seal wallet)))

(defn- root? [room wallet] (= wallet (room-wallet-id (:id room))))

(defn- sealed-refusal
  "The refusal of `what` (a charge, an admission) against sealed `wallet`,
   logged: the provider usage it stood for stays in the usage records."
  [what wallet subject]
  (tel/log! {:level :warn :id ::charge-after-seal :data {:wallet wallet :what what :subject subject}}
            "A charge or admission against a sealed wallet is refused")
  (ex-info "The wallet is sealed: nothing is charged to it any more"
           {:type ::wallet-sealed :wallet wallet :what what}))

(defn- lease-command!
  "Lease `kind` on `payer`'s wallet around `submit!`, one exact ledger
   command `id` (`fund!` releases it once its outcome is known). A command
   with a receipt replays without a lease (it moves nothing new). A wallet
   without custody here takes no lease: the Room root, or one already
   sealed, which refuses it (`::wallet-sealed`, logged)."
  [kind {:keys [room wallet]} id submit!]
  (if (and id (store/-resource-receipt (resource-store! room) id))
    (submit!)
    (let [handle (try (acquire-lease! wallet kind id)
                      (catch clojure.lang.ExceptionInfo e
                        (if (= ::wallet-sealed (:type (ex-data e)))
                          (throw (sealed-refusal kind wallet id))
                          (throw e))))]
      (when (and (nil? handle) (not (root? room wallet)) (wallet-seal room wallet))
        (throw (sealed-refusal kind wallet id)))
      (if handle
        (fund! wallet handle submit!)
        (submit!)))))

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
        (if (try (balance room (kontor/account-ref wallet)) true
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
                                                       :default-root (room-wallet-id (:id room))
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

(defn allocate-run!
  "Atomically create `run-id`'s wallet and split `resources` from its immediate
   parent Run wallet, or from the Room root wallet for a top-level Run. The
   wallet refunds there when it closes (`close-wallet!` at the Run's finish).
   A replay of a committed allocation is answered from its receipt."
  [room run-id parent-run resources]
  (when (seq resources)
    (let [resource-store (resource-store! room)
          parent-wallet (if parent-run
                          (run-wallet-id parent-run)
                          (room-wallet-id (:id room)))
          started-at (:run/started-at
                      (store/-load-run resource-store (store/conversation-id room) run-id))
          _ (when-not started-at
              (throw (ex-info "Run resource allocation requires a durable Run"
                              {:type ::run-not-durable :run/id run-id})))
          transfer {:id (allocation-id run-id)
                    :kind :grant
                    :source (kontor/account-ref parent-wallet)
                    :destination (kontor/account-ref (run-wallet-id run-id))
                    :resources resources
                    :effective-date started-at}]
      {:wallet (kontor/account-ref (run-wallet-id run-id))
       :receipt (let [wallet-spec {:id (run-wallet-id run-id)
                                   :purpose :run
                                   :owner [:run/id run-id]
                                   :name (str "Run " run-id)
                                   ;; it refunds where its grant came from
                                   :refund-to parent-wallet}
                      allocate! #(store/-allocate-resource-wallet! resource-store wallet-spec transfer)]
                  (if (store/-resource-receipt resource-store (:id transfer))
                    ;; replay first: a committed command takes no funding
                    ;; lease, but its wallet is fenced as any other
                    (let [receipt (allocate!)]
                      (resume-wallet! room (run-wallet-id run-id) parent-wallet)
                      receipt)
                    (let [{:keys [funding]} (open-wallet! room (run-wallet-id run-id) parent-wallet)]
                      (fund! (run-wallet-id run-id) funding allocate!))))})))

(defn consume!
  "Consume resources from one Run into the global sink. A stable UUID `:id` is
   required so a retried effect cannot charge twice."
  [room run-id {:keys [id resources effective-date posted-at actor]}]
  (lease-command!
   :debit {:room room :wallet (run-wallet-id run-id)} id
   #(store/-transfer-resources!
     (resource-store! room)
     (cond-> {:id id
              :kind :consume
              :source (kontor/account-ref (run-wallet-id run-id))
              :destination kontor/sink-account
              :resources resources}
       effective-date (assoc :effective-date effective-date)
       posted-at (assoc :posted-at posted-at)
       actor (assoc :actor actor)))))

(defn cli-admission-id
  "The one admission debit of single-use Run `run-id`."
  [run-id]
  (stable-id [:dvergr/cli-admission run-id]))

(defn model-scope
  "Resolve opt-in dispatch authority from the original durable Run allocation,
   not its remaining balance (zero must never disable enforcement)."
  [room run-id]
  (when (satisfies? store/PResourceStore (:store room))
    (let [allocation (store/-resource-receipt (:store room) (allocation-id run-id))]
      (when (contains? (:resources allocation) model-dispatches)
        {:room room :run-id run-id}))))

(def ^:dynamic *spend-wallet*
  "Where model spend made here goes: a `spending` value, bound around the
   model calls of one charge scope (an LLM Run's model step, a protocol Run,
   an Attempt's observation). Its `:payer` is the conserved microUSD wallet
   that pays (`{:room :wallet}`, nil to only record); unlike `*model-scope*`
   it restricts no provider: it only moves spend onto the ledger
   (doc/worlds-and-forks.md, Worlds, savepoints and budgets)."
  nil)

(defn spend-wallet
  "The spend wallet of `run-id` in control Room `room`: when its allocation
   carries microdollars."
  [room run-id]
  (when (satisfies? store/PResourceStore (:store room))
    (let [allocation (store/-resource-receipt (:store room) (allocation-id run-id))]
      (when (contains? (:resources allocation) microdollars)
        {:room room :run-id run-id :wallet (run-wallet-id run-id)}))))

(defn room-spend-wallet
  "The Room root wallet of `room` as a spend wallet: when it holds
   microdollars."
  [room]
  (when (satisfies? store/PResourceStore (:store room))
    (let [wallet (room-wallet-id (:id room))]
      (when (contains? (try (balance room (kontor/account-ref wallet))
                            (catch clojure.lang.ExceptionInfo _ {}))
                       microdollars)
        {:room room :wallet wallet}))))

(defn spending
  "A `*spend-wallet*` value: model spend in charge scope `scope` (portable
   data naming what is charged, e.g. `[:llm-step run-id 3]`) paid by `payer`
   (a `spend-wallet`, or nil to only record). Each debit's id is derived from
   `scope` and the debit's ordinal within it, so the same scope charged again
   (a retried step) debits once, and each further charge in it is a new
   debit. `:calls` records the provider usage `charge-usage!` was given."
  [payer scope]
  {:payer payer :scope scope :debits (atom 0) :calls (atom [])})

(defn spend-debit-id
  "The debit id of the `n`th charge (from 1) in charge scope `scope`."
  [scope n]
  (stable-id (pr-str [:dvergr/resource-spend scope n])))

(defn- wallet-left [{:keys [room wallet]}]
  (get (balance room (kontor/account-ref wallet)) microdollars 0M))

(defn wallet-microdollars
  "What is left in `run-id`'s wallet, in microdollars."
  [room run-id]
  (get (run-balance room run-id) microdollars 0M))

(def ^:private wallet-locks
  ;; a capped debit reads what is left and then transfers, so charges to one
  ;; wallet (parallel observations sharing the Room's or a parent's) are
  ;; serialized within the process: by a lock striped by wallet, a fixed
  ;; set with nothing to reclaim (no charge takes a second wallet's lock)
  (vec (repeatedly 256 #(Object.))))

(defn- wallet-lock [wallet]
  (nth wallet-locks (mod (hash wallet) (count wallet-locks))))

(defonce ^:private ledger-rooms
  ;; room id -> the control Room whose ledger holds the wallets of the Run
  ;; worlds it records (a world records only its Room's id, since a Room
  ;; (store, connection) cannot live in forked state), while it is
  ;; registered: Runs spend from it only while admitted, and a room's close
  ;; joins them before it unregisters. A granted fork's world finds its
  ;; ledger through its wallet's closure entry instead (`open-wallet!`),
  ;; which lives until the wallet is sealed. Holding an entry longer kept
  ;; every closed Room — its world, bus log and stores, and so every
  ;; weak-keyed table of that world — reachable for the life of the process.
  (atom {}))

(defn ledger-room
  "The control Room registered for ledger room id `room-id`
   (`register-ledger-room!`), or nil once that Room left the registry."
  [room-id]
  (get @ledger-rooms room-id))

(defn register-ledger-room!
  "Make `room`'s ledger reachable from the wallets of the Run worlds it
   records (`dvergr.agent.world/open!` calls it), while `room` is
   registered."
  [room]
  (swap! ledger-rooms assoc (:id room) room)
  room)

(defn- drop-ledger-room!
  "The registry dropped room `room-id`: its ledger entry goes too, unless it
   is the incarnation registered under the id since."
  [room-id]
  (swap! ledger-rooms (fn [m]
                        (let [r (get m room-id)]
                          (cond-> m (and r (not (identical? r (rreg/lookup room-id)))) (dissoc room-id))))))

(rreg/add-unregister-hook! ::ledger-rooms drop-ledger-room!)

(defn- charging-world
  "The world a charge made now is made in: the running body's, else the
   host's bound one (`v2/*world*`), or nil."
  []
  (or (v2/current-world) v2/*world*))

(defn- wallet-state [w]
  (when w
    (try (v2/get-in-world w [:dvergr/wallet])
         (catch clojure.lang.ExceptionInfo _ nil))))

(defn- owns? [w state]
  ;; B1: a wallet names the world that owns it (`v2/world-id`); a fork
  ;; inherits its parent's by value and does not own it
  (= (v2/world-id w) (:world-id state)))

(defn- current-payer
  "Select one owned payer. Copied authority is never a fallback to ambient
   bindings; explicitly unfunded worlds cannot make governed charges."
  []
  (let [w (charging-world)
        state (wallet-state w)
        bound (:payer *spend-wallet*)]
    (if state
      (do
        (when (or (not (owns? w state))
                  (= :unfunded (:kind state))
                  (contains? #{:pending :refused} (:funding state)))
          (throw (ex-info "World has no owned spending authority"
                          {:type ::unfunded-world :world-id (some-> w v2/world-id)})))
        (let [room (or (ledger-room (:room-id state))
                       (leased-room (:wallet state))
                       (when (= (:room-id state) (get-in bound [:room :id])) (:room bound)))]
          (when-not room
            (throw (ex-info "World's resource ledger is unavailable"
                            {:type ::resource-store-unavailable :room-id (:room-id state)})))
          (case (:kind state)
            :run {:room room :run-id (:run-id state) :wallet (:wallet state)}
            :world {:room room :wallet (:wallet state)}
            (throw (ex-info "Unknown world funding state" {:type ::invalid-world-wallet})))))
      bound)))

(declare monetary-payer)

(defn call-with-spend-scope
  "Run `(f)` with `*spend-wallet*` bound to `spending`, under a `:scope`
   lease on the payer its charges go to (the effective one: a funded world's
   own wallet before the binding's): taken before `f` runs, so a payer that is
   closing refuses the scope before any provider call (`::wallet-closing`),
   and held until `f` returns, so the payer is not sealed under it."
  [spending f]
  (binding [*spend-wallet* spending]
    (let [;; a payer that cannot pay at all refuses the charges themselves
          {:keys [wallet]} (try (monetary-payer) (catch clojure.lang.ExceptionInfo _ nil))
          handle (when wallet (acquire-lease! wallet :scope (:scope spending)))]
      (try (f) (finally (release-lease! wallet handle))))))

(defmacro with-spend-scope
  "`call-with-spend-scope` over `body`: a host charge scope (an Attempt's
   observation and its judge) made outside its payer's own world."
  [spending & body]
  `(call-with-spend-scope ~spending (fn [] ~@body)))

(defn- monetary-payer []
  (when-let [{:keys [room run-id] :as payer} (current-payer)]
    ;; Identity does not depend on the money coordinate: admission-only Runs
    ;; still own a payer, but monetary accounting remains opt-in.
    (if run-id (spend-wallet room run-id) payer)))

(defn require-model-scope!
  "A dispatch-governed context cannot lose governance on another thread.
   Money-only legacy Runs keep their accounting without admission enforcement;
   an explicitly unfunded speculative child is not a legacy Run."
  []
  (when-let [state (wallet-state (charging-world))]
    (let [{:keys [room run-id]} (current-payer)
          funded? (or (= :world (:kind state))
                      (and run-id (model-scope room run-id)))]
      (when (and funded? (nil? *model-scope*))
        (throw (ex-info "Funded world dispatch requires a host model-call scope"
                        {:type ::missing-model-scope :world-id (some-> (charging-world) v2/world-id)}))))))

(defn- world-charge
  "Where a charge made now goes, and the ordinal of its debit.

   Spend follows the world (doc/design/speculation.md, Law 4): a world the
   fork granted resources carries its own wallet and its own charge scope
   in its state, so its spend is charged to its share on whatever thread runs
   it. Inside a bound charge scope (`*spend-wallet*`, e.g. a Run's model
   step) the binding's ordinal names the debit, scoped further by the world;
   without one, a counter in the world's state does, so a replayed world
   debits the same ids. Otherwise the binding's payer pays, as before."
  []
  (let [bound *spend-wallet*
        w (charging-world)
        state (wallet-state w)
        world-key [(:room-id state) (some-> w v2/world-id)]
        payer (monetary-payer)]
    (cond
      (and payer (= :world (:kind state)))
      {:payer payer
       :id (if bound
             (spend-debit-id [(:scope bound) world-key] (swap! (:debits bound) inc))
             (let [n (volatile! nil)]
               (v2/swap-world! w update-in [:dvergr/wallet :debits] #(vreset! n (inc (or % 0))))
               (spend-debit-id [:dvergr/world world-key] @n)))}

      payer
      {:payer payer
       :id (if bound
             (spend-debit-id (:scope bound) (swap! (:debits bound) inc))
             (let [n (volatile! nil)]
               (v2/swap-world! w update-in [:dvergr/wallet :debits] #(vreset! n (inc (or % 0))))
               (spend-debit-id [:dvergr/run world-key] @n)))})))

;; ---------------------------------------------------------------------------
;; Dispatch reservations (doc/design/runs-as-worlds.md, Budgets as a tree)
;;
;; Admissions cap the number of provider calls, not their cost: a call in
;; flight when the process dies, or a streamed retry, can incur usage that is
;; never charged. A governed call that has a paying wallet therefore reserves
;; a conservative bound of its cost before every HTTP dispatch, under the
;; dispatch's own id, and each reservation is settled once:
;;
;; - a definitive refusal (an HTTP error status, or refused before it left)
;;   is returned whole at once, so the next attempt can reserve;
;; - the answer, when the provider reported its final usage, consumes that
;;   usage's cost from the reservation and returns the rest to the wallet; a
;;   cost beyond the bound is debited from the wallet (what is left of it);
;; - every other outcome (a broken or truncated stream, an exception, a
;;   crash) is consumed whole.
;;
;; The settlement pays the call: the response says so (`:usage-settled`,
;; `dvergr.model.chat/chat`), and its consumers record its usage without
;; charging it again. A dispatch costs its wallet its usage, or its bound
;; when the outcome is unknown, and a settled reservation keeps nothing.
;; ---------------------------------------------------------------------------

(def ^:dynamic *dispatch-bound*
  "The microdollars a dispatch made now may cost at most, computed from the
   request (`dispatch-bound`), or nil."
  nil)

(def ^:dynamic *dispatches*
  "An atom of the dispatches of one model call (`[{:id :wallet :amount
   :payer :status :settled?}]`), bound by the caller that settles them."
  nil)

(def dispatch-overhead-tokens
  "Input tokens a provider may add to a request on its own (a tool-use system
   prompt), beyond what the request body says."
  4096)

(def image-tokens
  "Input tokens one image part may cost at most, whatever its encoded size:
   providers scale an image to a bounded number of tiles."
  10000)

(defn- content-parts
  "The maps of a request body's content, without what is data to the model
   rather than content the provider reads: a tool call's arguments (`:input`
   of a `tool_use` part, `:arguments`), tool definitions (`:tools`)."
  [body]
  (letfn [(kind [m] (or (:type m) (get m "type")))
          (children [x]
            (cond
              (map? x) (vals (cond-> (apply dissoc x [:tools "tools" :arguments "arguments"])
                               (#{"tool_use" "function_call"} (kind x))
                               (dissoc :input "input")))
              (coll? x) (seq x)))]
    (filter map? (tree-seq coll? children body))))

(def ^:private unbounded-part-types
  "Content parts whose cost their encoded size does not bound: a document's
   extracted text and page images, audio and video by duration."
  #{"document" "file" "input_file" "input_audio" "audio" "video"})

(defn- unbounded-content?
  "Does the request carry content whose cost its body does not show: content
   the provider fetches or keeps itself (a URL that is not a data URL, an
   uploaded file), or a document, audio or video part?"
  [body]
  (some (fn [m]
          (or (some (fn [k] (let [v (get m k)]
                              (and (string? v) (not (.startsWith ^String v "data:")))))
                    [:url "url"])
              (some #(contains? m %) [:file_id "file_id"])
              (contains? unbounded-part-types (or (:type m) (get m "type")))))
        (content-parts body)))

(defn- image-count [body]
  (count (filter (fn [m] (contains? #{"image" "image_url" "input_image"}
                                    (or (:type m) (get m "type"))))
                 (content-parts body))))

(defn dispatch-bound
  "A conservative bound, in microdollars, of what a request costs: its
   `body-bytes` (an upper bound on its text input tokens), what a provider
   adds on its own (`dispatch-overhead-tokens`) and `image-tokens` for each
   image part, at the model's highest input-side price (input, cache
   writes) in any of its bands (`registry/highest-pricing`, long context
   included); plus its enforced output limit `max-output` (reasoning
   included) at the highest output price; all doubled for what the registry
   does not model (service tiers). Prices are USD per million
   tokens, so microdollars per token. Explicitly zero effective rates across
   all price bands have a zero monetary bound even without an output cap
   (native subscriptions). Dispatch admission still applies. nil when no
   reliable bound exists: missing/invalid prices, or a priced request without
   an output limit or with content whose cost its size does not bound."
  [model-def body body-bytes max-output]
  (let [bands (remove nil? [(:pricing model-def) (get-in model-def [:long-context :pricing])])
        valid-rate? #(and (number? %) (Double/isFinite (double %)) (not (neg? %)))]
    (when (and (map? (:pricing model-def))
               (valid-rate? (get-in model-def [:pricing :input]))
               (valid-rate? (get-in model-def [:pricing :output]))
               (every? map? bands) (every? valid-rate? (mapcat vals bands)))
      (let [{:keys [input output cache-read cache-write cache-write-1h] :as rates}
            (registry/highest-pricing model-def)]
        (when (and (number? input) (number? output))
          (if (every? zero? (vals rates))
            0M
            (when (and (pos-int? max-output) (pos-int? body-bytes) (not (unbounded-content? body)))
              (let [in-price (apply max (filter number? [input cache-read cache-write cache-write-1h]))
                    in-tokens (+ body-bytes dispatch-overhead-tokens (* image-tokens (image-count body)))]
                (.setScale (bigdec (* 2 (+ (* in-tokens in-price) (* max-output output))))
                           0 java.math.RoundingMode/CEILING)))))))))

(defn funded-grant?
  "Does a child's grant `resources` fund provider calls: money to pay them
   and admissions to make them (doc/design/runs-as-worlds.md, Budgets as a
   tree)? A child so funded reserves each dispatch's cost from its own wallet
   (`reserve-dispatch!`), so its parent's grant bounds what it can spend."
  [resources]
  (boolean (and (pos? (get resources microdollars 0))
                (pos? (get resources model-dispatches 0)))))

(def ^:dynamic *dispatch-id* nil)

(defn- current-dispatch []
  (when *dispatches*
    (if *dispatch-id*
      (some #(when (= *dispatch-id* (:id %)) %) @*dispatches*)
      (peek @*dispatches*))))

(defn- update-dispatch! [id f & args]
  (apply swap! *dispatches*
         (fn [records & xs]
           (mapv #(if (= id (:id %)) (apply f % xs) %) records)) args))

(defn- dispatch-record [id]
  (some #(when (= id (:id %)) %) @*dispatches*))

(defn- submit-dispatch-command!
  "Retain the exact intent until the ledger acknowledges it. Only Kontor's
   synchronous insufficient-balance rejection proves a definite refusal."
  [id key payer]
  (let [record (dispatch-record id) command (get record key)
        state-key (keyword (str (name key) "-state"))]
    (when (and command (not (#{:acknowledged :refused} (get record state-key))))
      (update-dispatch! id assoc state-key :submitted)
      (try
        (store/-transfer-resources! (resource-store! (:room payer)) command)
        (update-dispatch! id assoc state-key :acknowledged)
        (catch Throwable error
          (when (and (#{:reserve-command :admission-command} key)
                     (= :kontor.resource/insufficient (:type (ex-data error))))
            (update-dispatch! id assoc state-key :refused))
          (throw (ex-info "Model dispatch accounting requires reconciliation"
                          {:type ::dispatch-accounting-failed :dispatch id :phase key} error)))))))

(declare append-dispatch!)

(defn- publish-dispatch!
  "Publish dispatch `record`, after a `:dispatch` lease on each wallet that
   pays it (`payers`): a wallet that is closing refuses it before any effect.
   The record keeps its leases until it settles (`settle-record!`)."
  [record payers]
  (let [leases (reduce (fn [acquired w]
                         (let [h (try (acquire-lease! w :dispatch (:id record))
                                      (catch Throwable t
                                        (doseq [[w h] acquired] (release-lease! w h))
                                        (throw t)))]
                           (cond-> acquired h (conj [w h]))))
                       [] (distinct (keep :wallet payers)))
        record (assoc record :leases leases)]
    (try
      (append-dispatch! record)
      record
      (catch Throwable t
        (doseq [[w h] leases] (release-lease! w h))
        (throw t)))))

(defn- refuse-root-payer!
  "A governed dispatch or admission whose actual payer is its ledger's Room
   root is refused before any effect: the root never closes, so nothing would
   fence what it pays for."
  [{:keys [room wallet] :as payer}]
  (when (and payer room (root? room wallet))
    (throw (ex-info "A governed model dispatch is not paid by the Room's root wallet"
                    {:type ::room-root-payer :room-id (:id room)}))))

(defn- admission-payer
  "Who pays a dispatch's admission (`admit-model-dispatch!`)."
  []
  (or (current-payer)
      (when-let [{:keys [room run-id]} *model-scope*]
        (when run-id {:room room :wallet (run-wallet-id run-id)}))))

(defn- open-dispatch-wallet! [room spec]
  (try (store/-open-resource-wallet! (resource-store! room) spec)
       (catch Throwable error
         (throw (ex-info "Model dispatch wallet requires reconciliation"
                         {:type ::dispatch-accounting-failed :phase :open-wallet :wallet (:id spec)} error)))))

(defn- reserve!
  "Publish reservation identity BEFORE either wallet creation or transfer."
  [{:keys [room wallet] :as payer} amount payers]
  (let [id (UUID/randomUUID)
        reservation (stable-id [:dvergr/reservation id])
        record {:id id :wallet reservation :amount amount :payer payer
                :reserve-command {:id (stable-id [:dvergr/reserve id]) :kind :grant
                                  :source (kontor/account-ref wallet)
                                  :destination (kontor/account-ref reservation)
                                  :effective-date (java.util.Date.) :resources {microdollars amount}}}]
    (publish-dispatch! record payers)
    (open-dispatch-wallet! room
                           {:id reservation :purpose :reservation :name (str "dispatch " id)
                            :refund-to wallet})
    (submit-dispatch-command! id :reserve-command payer)
    (dispatch-record id)))

(defn reserve-dispatch!
  "Begin one governed dispatch before any ledger submission or HTTP entry.
   Zero-price and admission-only calls retain their admission identity too."
  []
  (require-model-scope!)
  (when *model-scope*
    (let [payer (monetary-payer) amount *dispatch-bound*]
      (when payer
        (when-not (and (number? amount) (Double/isFinite (double amount)) (not (neg? amount)))
          (throw (ex-info "A funded model dispatch needs a bound on its cost: a priced model, an output limit, no remote content"
                          {:type ::unbounded-dispatch})))
        (when-not *dispatches*
          (throw (ex-info "A funded model dispatch must be made by a model call that settles it"
                          {:type ::unsettled-dispatch}))))
      (let [payers [(admission-payer) payer]]
        (doseq [p payers] (refuse-root-payer! p))
        (if (and payer (pos? amount))
          (reserve! payer amount payers)
          (when *dispatches*
            (publish-dispatch! {:id (UUID/randomUUID) :amount 0M :payer payer} payers)))))))

(defn dispatch-entered!
  "The next native call may reach the provider. Recovery never enters HTTP."
  []
  (when-let [record (current-dispatch)]
    (update-dispatch! (:id record) assoc :egress-entered? true)))

(defn- refused? [status]
  (or (= :refused status) (and (number? status) (>= status 400))))

(defn- settlement-plan
  "The settlement of one dispatch record: `:settle` the answer at `cost`
   (consume what it cost from the reservation, return the rest; a cost
   beyond the bound is `:excess`, debited from the wallet), `:release` a
   refused one whole, `:forfeit` anything else whole."
  [{:keys [id wallet amount payer status egress-entered?]} cost final?]
  (let [kind (cond (or (not egress-entered?) (refused? status)) :release
                   (and final? (some? cost)) :settle
                   :else :forfeit)
        priced (when (= kind :settle) (max 0M (bigdec cost)))
        consumed (if priced (min amount priced) 0M)
        command (fn [suffix kind destination n]
                  (when (pos? n)
                    {:id (stable-id [suffix id]) :kind kind
                     :source (kontor/account-ref wallet) :destination destination
                     :effective-date (java.util.Date.) :resources {microdollars n}}))]
    {:kind kind :consumed consumed :reported-cost (when final? cost)
     :excess (if priced (- priced consumed) 0M)
     :settle-command (when (pos? consumed)
                       (command :dvergr/settle :consume kontor/sink-account consumed))
     :release-command (when (#{:settle :release} kind)
                        (command :dvergr/release :return (kontor/account-ref (:wallet payer)) (- amount consumed)))
     :forfeit-command (when (= :forfeit kind)
                        (command :dvergr/forfeit :consume kontor/sink-account amount))}))

(declare debit-capped!)

(defn- settle-record! [id]
  (let [{:keys [payer admission-payer reserve-command reserve-command-state] :as r} (dispatch-record id)]
    (when-not (:settled? r)
      (when (and reserve-command (not= :refused reserve-command-state))
        ;; Wallet creation may itself have lost its acknowledgement.
        (open-dispatch-wallet! (:room payer)
                               {:id (:wallet r) :purpose :reservation :name (str "dispatch " id)
                                :refund-to (:wallet payer)})
        (submit-dispatch-command! id :reserve-command payer))
      (when (:admission-command r)
        (submit-dispatch-command! id :admission-command admission-payer))
      (when-not (= :refused (:reserve-command-state (dispatch-record id)))
        (doseq [key [:settle-command :release-command :forfeit-command]]
          (submit-dispatch-command! id key payer))
        ;; the bound was too low (zero, for a record that reserved nothing):
        ;; the provider was paid, so the rest of the cost comes from the
        ;; paying wallet, what is left of it
        (let [excess (get-in r [:settlement :excess] 0M)]
          (when (and (:wallet payer) (pos? excess)
                     (not= :acknowledged (:excess-state (dispatch-record id))))
            (try
              (locking (wallet-lock (:wallet payer))
                (debit-capped! payer (stable-id [:dvergr/settle-excess id]) excess))
              (update-dispatch! id assoc :excess-state :acknowledged)
              (catch Throwable error
                (throw (ex-info "Model dispatch accounting requires reconciliation"
                                {:type ::dispatch-accounting-failed :dispatch id :phase :excess} error)))))))
      (update-dispatch! id assoc :settled? true)
      ;; settled: its wallets may close
      (doseq [[w h] (:leases r)] (release-lease! w h)))))

(defn dispatch-status!
  "Record refusal evidence before its fallible refund. A lost refund ACK must
   never turn a known refusal into ambiguous provider spend."
  [status]
  (when-let [r (current-dispatch)]
    (when (and (not (:settled? r)) (nil? (:status r)))
      (let [id (:id r)]
        ;; A native HTTP status also acknowledges provider entry. The
        ;; pre-invocation marker remains necessary for response-less failures.
        (update-dispatch! id #(cond-> (assoc % :status status)
                                (number? status) (assoc :egress-entered? true)))
        (when (refused? status)
          (let [plan (settlement-plan (dispatch-record id) nil false)]
            (update-dispatch! id #(if (:settlement %) % (merge % plan {:settlement plan}))))
          (settle-record! id))))))

(defn settle-dispatches!
  "Freeze every unresolved plan before its first ledger submission. Retry
   resumes the original commands, including a partially acknowledged consume
   and return; no record is drained before acknowledgement."
  [cost]
  (when-let [ds *dispatches*]
    (let [records @ds
          final (when (some? cost)
                  (:id (last (filter #(and (number? (:status %)) (< (:status %) 300)) records))))]
      (doseq [r records
              :when (and (some? cost) (= :settle (get-in r [:settlement :kind]))
                         (not= (bigdec cost) (bigdec (get-in r [:settlement :reported-cost]))))]
        (throw (ex-info "Dispatch settlement cost changed" {:type ::settlement-conflict :dispatch (:id r)})))
      (swap! ds (fn [rs]
                  (mapv (fn [r]
                          (if (or (:settled? r) (:settlement r)) r
                              (let [plan (settlement-plan r cost (= final (:id r)))]
                                (merge r plan {:settlement plan})))) rs)))
      (doseq [r @ds :when (not (:settled? r))] (settle-record! (:id r))))))

(defn make-dispatch-owner
  "Private host custody for one executor's model calls. No balances live here;
   Kontor remains authoritative. Never put this owner in forkable Room state."
  []
  (atom {:sealed? false :calls {}}))

(def ^:dynamic *dispatch-call* nil)
(def ^:dynamic *dispatch-thread* nil)

(defn reusable-dispatch-call?
  "A conveyed binding is not ownership of its originating call. Raw requests
   on another thread or after that call exits must register a fresh call."
  []
  (boolean
   (and *dispatch-call* (identical? *dispatch-thread* (Thread/currentThread))
        (if-let [owner (:dispatch-owner *model-scope*)]
          (let [call (get-in @owner [:calls *dispatch-call*])]
            (and (= :active (:phase call)) (identical? *dispatches* (:dispatches call))))
          true))))

(defn- append-dispatch! [record]
  (let [owner (:dispatch-owner *model-scope*)]
    (locking (or owner *dispatches*)
      (when (and owner (:sealed? @owner))
        (throw (ex-info "Model dispatch owner is sealed" {:type ::dispatch-owner-sealed})))
      (when (and owner (not (reusable-dispatch-call?)))
        (throw (ex-info "Model dispatch has no live call owner" {:type ::dispatch-call-unowned})))
      (swap! *dispatches* conj record))))

(defn- complete-dispatch-call! [owner id ds]
  (when owner
    (locking owner
      (when (identical? ds (get-in @owner [:calls id :dispatches]))
        (swap! owner update :calls dissoc id)))))

(defn- hold-dispatch-call! [owner id ds error]
  (when owner
    (locking owner
      (when (identical? ds (get-in @owner [:calls id :dispatches]))
        (swap! owner update-in [:calls id] assoc :phase :exited :error error)))))

(defn call-with-dispatch-accounting!
  "Retain a model call before effects and through its physical exit. On error,
   the original owner keeps every unresolved ledger command. This function
   never repeats inference or authorizes another dispatch."
  [f]
  (let [owner (:dispatch-owner *model-scope*)
        id (UUID/randomUUID) ds (atom [])]
    (when owner
      (locking owner
        (when (:sealed? @owner)
          (throw (ex-info "Model dispatch owner is sealed" {:type ::dispatch-owner-sealed})))
        (swap! owner assoc-in [:calls id] {:dispatches ds :phase :active})))
    (binding [*dispatches* ds *dispatch-call* id *dispatch-id* nil
              *dispatch-thread* (Thread/currentThread)]
      (try
        (let [result (f)]
          (settle-dispatches! nil)
          (complete-dispatch-call! owner id ds)
          result)
        (catch Throwable original
          (try
            (settle-dispatches! nil)
            (complete-dispatch-call! owner id ds)
            (catch Throwable reconciliation
                ;; Only now has this thread stopped touching the call. A HOST
                ;; reconciler may claim it after this monotonic handoff.
              (hold-dispatch-call! owner id ds reconciliation)
              (when-not (identical? original reconciliation)
                (.addSuppressed original reconciliation))))
          (throw original))))))

(defmacro with-dispatch-accounting [& body]
  `(call-with-dispatch-accounting! (fn [] ~@body)))

(defn dispatch-accounting-state
  "Read-only process-local acknowledgement facts. A settled answer's usage
   is consumed by its settlement (`:usage-consumption :settled` once no call
   is pending). Missing owner is unknown."
  [owner]
  (if-not owner
    {:reservation-reconciliation :unknown :usage-consumption :not-established}
    (let [{:keys [sealed? calls]} @owner]
      {:admission-sealed? sealed?
       :reservation-reconciliation (if (empty? calls) :complete :pending)
       :usage-consumption (if (empty? calls) :settled :pending)
       :calls (mapv (fn [[id {:keys [phase dispatches error]}]]
                      {:id id :phase phase :error-class (some-> error class .getName)
                       :dispatches (mapv #(select-keys % [:id :wallet :amount :status :egress-entered?
                                                          :reserve-command-state :admission-command-state
                                                          :settle-command-state :release-command-state
                                                          :forfeit-command-state :excess-state :settled?]) @dispatches)}) calls)})))

(defn reconcile-dispatch-owner!
  "After the executor's physical join, close admission and retain the original
   owner until all submitted reservation/admission commands acknowledge.
   Active conveyed calls are not classified as exited. This native finalizer
   retries exact ledger commands only, never HTTP or consumer usage charging."
  [owner]
  (when owner
    (locking owner (swap! owner assoc :sealed? true))
    (loop []
      (doseq [id (keys (:calls @owner))]
        (when-let [call (locking owner
                          (let [current (get-in @owner [:calls id])]
                            (when (= :exited (:phase current))
                              (swap! owner assoc-in [:calls id :phase] :reconciling)
                              current)))]
          (let [ds (:dispatches call)]
            (binding [*dispatches* ds]
              (try
                (settle-dispatches! nil)
                (complete-dispatch-call! owner id ds)
                (catch Throwable error (hold-dispatch-call! owner id ds error)))))))
      (when (seq (:calls @owner))
        ;; Cleanup is externally supervised, like a wallet's close. A store
        ;; failure or interrupt cannot silently abandon its owned obligations.
        (try (Thread/sleep 25) (catch InterruptedException _))
        (recur)))))

(defn- debit-capped!
  "Consume `cost` microdollars from `payer`'s wallet under debit `id`, or
   what is left when it has less: the provider was already paid, so the
   ledger cannot refuse it. A debit refused because another writer took from
   the wallet meanwhile (a grant to a new Run) takes the new rest. A debit
   that was made already (its id has a receipt) is not made twice. Its
   caller holds the wallet's lock. Returns `{:charged n :exhausted? bool}`."
  [{:keys [room wallet] :as payer} id cost]
  (if-let [done (store/-resource-receipt (resource-store! room) id)]
    {:charged (get-in done [:resources microdollars] 0M)
     :exhausted? (<= (wallet-left payer) 0M)}
    (let [cost (bigdec cost)]
      (loop [tries 0]
        (let [left (wallet-left payer)
              amount (min cost left)
              outcome (try
                        (when (pos? amount)
                          (store/-transfer-resources!
                           (resource-store! room)
                           {:id id
                            :kind :consume
                            :source (kontor/account-ref wallet)
                            :destination kontor/sink-account
                            :resources {microdollars amount}}))
                        {:charged amount :exhausted? (<= left cost)}
                        (catch clojure.lang.ExceptionInfo e e))]
          (cond
            (map? outcome) outcome
            (store/-resource-receipt (resource-store! room) id)
            {:charged amount :exhausted? (<= left cost)}
            (and (< tries 8) (< (wallet-left payer) amount)) (recur (inc tries))
            :else (throw outcome)))))))

(defn charge-spend!
  "Consume `cost` microdollars of model spend from the bound spend wallet.
   The provider was already paid, so the ledger cannot refuse it: a cost
   beyond what is left takes the rest; charges to one wallet are serialized,
   and a debit refused because another writer took from the wallet meanwhile
   takes the new rest (`debit-capped!`). The debit's id is the next one of
   the binding's charge scope (`spending`): when that debit was already made
   (the scope charged again, a retried step), it is not made twice. Returns
   `{:charged n :exhausted? bool}`, or nil when no wallet is bound or there is
   nothing to charge.

   A governed call's answer was paid by its settlement (`:usage-settled`):
   its consumers do not charge it here (`spend-exhausted?` tells them whether
   the wallet is spent).

   Spend follows the world (doc/design/speculation.md, Law 4): when the
   current world was granted a wallet of its own (a `:ctx` fork's,
   `dvergr.system.forks`), that wallet pays.  See `world-charge`."
  [cost]
  (when (pos? cost)
    (when-let [{:keys [payer id]} (world-charge)]
      (lease-command! :debit payer id
                      #(locking (wallet-lock (:wallet payer))
                         (debit-capped! payer id cost))))))

(defn spend-exhausted?
  "Is the wallet that would pay a charge made now spent? nil when no wallet
   pays. For the consumers of a settled answer (`:usage-settled`), which
   charge nothing but end a budget that is spent."
  []
  (when-let [payer (monetary-payer)]
    (<= (wallet-left payer) 0M)))

(defn charge-usage!
  "Record one model call's provider `usage` under `model` in the bound
   `spending` and charge what it cost at the registry's price
   (`dvergr.agent.spend/of-usage`) to its payer: for model calls made outside
   a chat context (a protocol's driver or reference candidate, a judge).
   A chat context's turns are charged by `chat.context/account-usage!`. An
   answer its settlement paid (`settled?`, the response's `:usage-settled`)
   is recorded, not charged again."
  ([model usage] (charge-usage! model usage nil))
  ([model usage {:keys [settled?]}]
   (when (map? usage)
     (when-let [{:keys [calls]} *spend-wallet*]
       (swap! calls conj {:model model :usage usage}))
     ;; charged where no scope is bound too: in a world with its own wallet
     (when-not settled?
       (charge-spend! (:microdollars ((requiring-resolve 'dvergr.agent.spend/of-usage) model usage) 0))))))

(defn admit-model-dispatch!
  "Spend one admission immediately before native model egress. No read/check/
   write race: Kontor validates the debit atomically. Rejected admission never
   reaches the provider. An admitted failed/ambiguous dispatch is not refunded.
   Each gateway retry has a new identity, not a replay of the previous effect:
   an admission pays for an egress, not for a result, so unlike a spend debit
   (`charge-spend!`) its id is fresh on purpose."
  []
  (require-model-scope!)
  (when-let [{:keys [room run-id cancel?]} *model-scope*]
    (when (or (.isInterrupted (Thread/currentThread)) (and cancel? (cancel?)))
      (throw (java.util.concurrent.CancellationException. "Model admission cancelled")))
    (let [payer (or (current-payer) {:room room :wallet (run-wallet-id run-id)})
          command {:id (UUID/randomUUID) :kind :consume
                   :source (kontor/account-ref (:wallet payer)) :destination kontor/sink-account
                   :resources {model-dispatches 1M}}
          record (current-dispatch)]
      (refuse-root-payer! payer)
      (if (and record (some #(= (:wallet payer) (first %)) (:leases record)))
        ;; the record's lease on this payer covers the admission
        (do (update-dispatch! (:id record) assoc :admission-command command :admission-payer payer)
            (submit-dispatch-command! (:id record) :admission-command payer))
        ;; an egress no record leases: an admission lease of its own, only
        ;; while the payer is open; a sealed payer refuses it
        (lease-command! :admission payer nil
                        (if record
                          #(do (update-dispatch! (:id record) assoc :admission-command command :admission-payer payer)
                               (submit-dispatch-command! (:id record) :admission-command payer))
                          #(store/-transfer-resources! (resource-store! (:room payer)) command)))))))
