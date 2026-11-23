(ns dvergr.system.forks
  "What a `:ctx` fork owes beyond its layer settlement (port step 5c-2):

   - **Durable fork rows (F6a).** One system-db row per fork
     (`dvergr.system.db/write-fork-row!`), written through the layer's
     `:journal` at creation and at every change of status, plan, done set and
     branches: parent room, the durable room its stores belong to, the
     store locators (bases, branch names, child-only store configs), its
     wallet, plan and done set. Forks do not survive a restart and
     settlements are not resumed: `cleanup-fork-rows!` runs at boot, before
     the orphan GC, and settles every row that did not reach a terminal
     status.
   - **Wallets (B1/B2).** A fork granted resources (`:grant`) gets a wallet
     of its own, keyed by its fork id and its world (`v2/world-id`), funded
     from its parent's wallet in one ledger transfer `[fork-id :grant]` and
     refunding there. Merge, discard, daemon stop and boot cleanup ask for
     its close (`resource/request-close!`); the ledger seals it, returning
     what is left, once its world completed and its last writer (a dispatch
     its owner still settles, a nested fork) is done (design v4 §5). A fork
     without a grant owns no wallet: an inherited one is its parent's and
     cannot be spent there (`dvergr.resource`).
   - **Grants of stores a fork creates (F8).** A data DB or book created in a
     fork is a child-only system whose registration carries its grant: the
     merge into a durable room commits it (`settled!`), the fork's discard
     deletes the store (`child-only-cleanup`)."
  (:require [clojure.walk :as walk]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as store]
            [dvergr.resource :as resource]
            [dvergr.system.db :as sdb]
            [kontor.resource.identity :as kontor]
            [org.replikativ.spindel.v2.core :as v2]
            [taoensso.telemere :as tel]
            [yggdrasil.protocols :as yp])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

(defn- stable-id [& parts]
  (UUID/nameUUIDFromBytes (.getBytes (pr-str (vec parts)) StandardCharsets/UTF_8)))

(defn wallet-id "The wallet of fork `fork-id`." [fork-id] (stable-id :dvergr/fork-wallet fork-id))
(defn grant-transfer-id "The grant into fork `fork-id`'s wallet." [fork-id] (stable-id fork-id :grant))

;; ---------------------------------------------------------------------------
;; Rows

(defn- plain
  "`x` with every value EDN cannot read back (a checkpoint origin, a host
   object) as its string."
  [x]
  (walk/postwalk (fn [v]
                   (if (or (nil? v) (map? v) (vector? v) (set? v) (seq? v) (map-entry? v)
                           (keyword? v) (symbol? v) (string? v) (number? v) (boolean? v)
                           (uuid? v) (inst? v))
                     v
                     (str v)))
                 x))

(defn journal!
  "The layer's `:journal` hook of a fork room: the fork's row from its
   descriptor (`org.replikativ.spindel.v2.yggdrasil/describe` + `:event`). A
   throw fails the step the layer journals (durability first)."
  [descriptor]
  (let [{:keys [room-id parent-id origin-slug]} (:meta descriptor)]
    (sdb/write-fork-row! (:fork/id descriptor)
                         (cond-> {:room room-id :parent-room parent-id :origin-slug origin-slug
                                  :status (if (= :abandoned (:event descriptor)) :abandoned (:status descriptor))
                                  :locators (plain (:locators descriptor))
                                  :plan (plain (:plan descriptor)) :done (plain (:done descriptor))}
                           (:operation descriptor) (assoc :operation (:operation descriptor))))))

;; ---------------------------------------------------------------------------
;; Wallets

(defn- ledger-store [room]
  (let [s (:store room)]
    (when-not (satisfies? store/PResourceStore s)
      (throw (ex-info "The fork's ledger Room has no conserved-resource store"
                      {:type ::no-ledger :room-id (:id room)})))
    s))

(defn owned-wallet
  "The wallet world `w` owns (`[:dvergr/wallet]` naming `w`'s world-id and
   funded), or nil: an inherited one is its parent's."
  [w]
  (let [state (v2/get-in-world w [:dvergr/wallet])]
    (when (and state (= (v2/world-id w) (:world-id state)) (:account state)
               (not (contains? #{:pending :refused} (:funding state))))
      state)))

(defn world-wallet
  "The wallet account v2 world `w` spends from (B1): the one it owns (a
   granted `:ctx` fork's, a Run world's: `[:dvergr/wallet]` naming `w`'s
   world-id), else the ledger Room's root wallet when `w` has none. A world
   that inherited a wallet it does not own (any fork of a funded world, a
   fork someone else made) is refused: it cannot spend or return its
   ancestor's budget."
  [ledger-room w]
  (let [state (v2/get-in-world w [:dvergr/wallet])]
    (cond
      (nil? state) (kontor/account-ref (resource/room-wallet-id (:id ledger-room)))
      (owned-wallet w) (:account state)
      :else (throw (ex-info "World has no owned funding authority"
                            {:type ::unfunded-world :world-id (v2/world-id w)})))))

(defn grant!
  "Fund fork `fork-id` (world `child`, a fork of `parent-world`) with
   `resources` from the parent's wallet (the one it owns, else the ledger
   Room's root wallet), in one ledger transfer `[fork-id :grant]` without a
   date, so a replay is a duplicate. The wallet's closure custody begins
   first (`resource/open-wallet!`): its owner is the fork's world, whose
   completion ends it and asks for its close, whenever that happens, also
   before this custody began (a fork its parent's end discarded while it was
   constructed). The row names the wallet before the transfer can commit, so
   boot cleanup can close what a crash left. The funding lease goes only once
   the grant's outcome is known (`resource/fund!`). Throws when the ledger
   refuses it (the caller discards the fresh fork, whose settlement closes
   the wallet)."
  [ledger-room fork-id parent-world child resources]
  (let [source-id (or (:wallet (owned-wallet parent-world))
                      (resource/room-wallet-id (:id ledger-room)))
        source (kontor/account-ref source-id)
        wid (wallet-id fork-id)
        account (kontor/account-ref wid)
        wallet {:kind :world :fork-id fork-id :world-id (v2/world-id child) :room-id (:id ledger-room)
                :wallet wid :account account :from source}]
    (let [{:keys [funding owner-ended]} (resource/open-wallet! ledger-room wid source-id)]
      ;; the fork's world is the wallet's owner: nothing it runs can charge
      ;; the wallet once it completed, so its completion closes it (at once
      ;; when it completed already)
      (v2/on-complete child owner-ended)
      (try (sdb/write-fork-row! fork-id {:wallet (assoc wallet :funding :pending)})
           (catch Throwable t (resource/release-lease! wid funding) (throw t)))
      (resource/fund! wid funding
                      #(do (store/-open-resource-wallet! (ledger-store ledger-room)
                                                         {:id wid :purpose :world :name (str "fork " fork-id)
                                                          :refund-to source-id})
                           (store/-transfer-resources! (ledger-store ledger-room)
                                                       {:id (grant-transfer-id fork-id) :kind :grant :source source
                                                        :destination account :resources resources}))))
    (v2/swap-world! child assoc :dvergr/wallet (assoc wallet :funding :funded))
    (sdb/write-fork-row! fork-id {:wallet (assoc wallet :funding :funded)})
    wallet))

(defn- row-ledger-room
  "The ledger Room fork `fork-id`'s row names for its wallet, or nil when it
   has none."
  [fork-id]
  (when-let [{:keys [room-id]} (:wallet (sdb/fork-row fork-id))]
    (or (rreg/lookup room-id) (resource/ledger-room room-id)
        (throw (ex-info "The fork's ledger Room is not registered"
                        {:type ::no-ledger :room-id room-id :fork/id fork-id})))))

(defn return!
  "Ask for the close of fork `fork-id`'s wallet (`resource/request-close!`):
   the ledger seals it, returning what is left to where it came from, once
   its world completed and its last writer is done. By wallet id, so a
   settlement after the fork left the registry still closes it; a wallet of
   an earlier process is found through the fork's row. Idempotent and never
   waits; nil."
  [fork-id]
  (let [wid (wallet-id fork-id)]
    (if (resource/closure-state wid)
      (resource/request-close! wid)
      (when-let [room (row-ledger-room fork-id)]
        (resource/request-close! room wid))))
  nil)

(defn await-closed!
  "Wait up to `timeout-ms` for fork `fork-id`'s wallet's seal
   (`resource/await-closed!`); `{:state :absent}` when it has no wallet."
  [fork-id timeout-ms]
  (if-let [room (row-ledger-room fork-id)]
    (resource/await-closed! room (wallet-id fork-id) timeout-ms)
    {:state :absent}))

;; ---------------------------------------------------------------------------
;; Grants of child-only stores (F8)

(def child-only-cleanup
  "The `:cleanup` policy of a store created in a fork (a data DB, a book):
   when the fork is discarded, the store is deleted; no grant was ever
   written for it."
  (fn [{:keys [meta]}]
    (when-let [grant (:grant meta)]
      ((requiring-resolve 'dvergr.system.rooms/drop-fork-grant!) grant))))

(defn settled!
  "The settlement hooks of fork `fork-id` (the layer's `:on-merge` /
   `:on-discard` payload): on a merge into a durable room (`into-fork?`
   false) the grants of the adopted child-only stores are committed (into a
   fork they stay pending, carried by the adopting registration); the
   wallet closes either way, first, so a failed grant publication cannot
   leave it open."
  [operation fork-id payload into-fork?]
  (return! fork-id)
  (when (and (= :merge operation) (not into-fork?))
    (when-let [grants (seq (keep :grant (vals (:adopted payload))))]
      ((requiring-resolve 'dvergr.system.rooms/commit-fork-grants!) grants)))
  nil)

;; ---------------------------------------------------------------------------
;; Boot cleanup (F6a)

(def datahike-types
  "dvergr system types whose fork branches are Datahike branches in the
   durable room's store: boot cleanup deletes exactly those. A Geschichte
   workspace branch is collected by `gc-orphan-fork-branches!`."
  #{:kb :msgs :data :book :mail})

(defn- delete-branch! [sys branch]
  (when (and (satisfies? yp/Branchable sys)
             (not= branch (yp/current-branch sys))
             (contains? (set (yp/branches sys)) branch))
    (yp/delete-branch! sys branch)
    true))

(defn room-system
  "`[handle meta]` of system `sid` in the world of the durable room `slug`,
   or nil."
  [slug sid]
  (when-let [w (some-> slug sdb/room-by-slug :room/id
                       ((requiring-resolve 'dvergr.system.rooms/room-ctx-for)))]
    (let [systems (requiring-resolve 'dvergr.substrate.systems/system)
          metas (requiring-resolve 'dvergr.substrate.systems/metas)]
      (when-let [h (systems w sid)]
        [h (get (metas w) sid)]))))

(defn- wallet-unsealed?
  "Does terminal fork row `row` name a wallet its ledger has not sealed (a
   crash between the fork's settlement and the seal)?"
  [row]
  (let [fork-id (:fork/id row)]
    (when-let [room (row-ledger-room fork-id)]
      (nil? (resource/wallet-seal room (wallet-id fork-id))))))

(defn cleanup-fork-rows!
  "Boot, before `gc-orphan-fork-branches!`: settle every fork row a crash or
   a daemon stop left non-terminal. Forks do not survive a restart and no
   settlement is resumed. Per row: `report!` is called with the parent room
   id and `{:fork/id :status :operation :landed [sid …]}` when a settlement
   was interrupted (which stores landed); the listed Datahike branches are
   deleted in the durable room's stores (`resolve-system`, `(fn [origin-slug
   sid])` → `[handle meta]` in the room's world, default `room-system`), the
   listed child-only stores deleted, and the wallet's close asked for. Every
   close is asked for first, then all are awaited against one deadline, so a
   parent never waits for a child not asked yet. A row becomes `:cleaned`
   once its wallet sealed; one whose cleanup fails, or whose wallet does not
   seal in time, stays for the next boot. A terminal row whose wallet the
   ledger has not sealed is closed too (until the ledger recovery barrier
   takes this over). Returns the cleaned fork ids."
  [{:keys [report! resolve-system] :or {resolve-system room-system}}]
  (let [fail! (fn [fork-id t]
                (tel/log! {:level :warn :id ::fork-row-cleanup-failed
                           :data {:fork/id fork-id :error (ex-message t)}}
                          "A fork row's boot cleanup failed: it stays for the next boot"))
        asked (reduce
               (fn [asked {:keys [status operation done locators parent-room origin-slug] :as row}]
                 (let [fork-id (:fork/id row)]
                   (try
                     (when (and report! (contains? #{:settling :incomplete} status))
                       (report! parent-room {:fork/id fork-id :status status :operation operation
                                             :landed (vec (sort-by str done))}))
                     (doseq [[sid {:keys [branch child-only meta]}] locators]
                       (cond
                         child-only (child-only-cleanup {:sid sid :meta meta})
                         branch
                         (when-let [[sys meta] (resolve-system origin-slug sid)]
                           (when (contains? datahike-types (:type meta))
                             (delete-branch! sys branch)))))
                     (return! fork-id)
                     (conj asked fork-id)
                     (catch Throwable t (fail! fork-id t) asked))))
               []
               (sdb/open-fork-rows))
        terminal (reduce (fn [asked row]
                           (try (if (wallet-unsealed? row)
                                  (do (return! (:fork/id row)) (conj asked (:fork/id row)))
                                  asked)
                                (catch Throwable t (fail! (:fork/id row) t) asked)))
                         [] (sdb/wallet-fork-rows))
        until (+ (System/currentTimeMillis) 30000)
        sealed? (fn [fork-id]
                  (try
                    (let [{:keys [state]} (await-closed! fork-id (max 0 (- until (System/currentTimeMillis))))]
                      (or (not= :pending state)
                          (do (fail! fork-id (ex-info "The fork's wallet did not seal"
                                                      {:type ::wallet-unsealed :fork/id fork-id}))
                              false)))
                    (catch Throwable t (fail! fork-id t) false)))]
    (doseq [fork-id terminal] (sealed? fork-id))
    (reduce (fn [cleaned fork-id]
              (if (sealed? fork-id)
                (try (sdb/write-fork-row! fork-id {:status :cleaned})
                     (conj cleaned fork-id)
                     (catch Throwable t (fail! fork-id t) cleaned))
                cleaned))
            [] asked)))
