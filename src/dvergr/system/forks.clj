(ns dvergr.system.forks
  "What a `:ctx` fork owes beyond its layer settlement (port step 5c-2):

   - **Durable fork rows (F6a).** One system-db row per fork that holds
     something durable: a store branch, a child-only store, a plan or done set
     (`dvergr.system.db/write-fork-row!`), written through the layer's
     `:journal` at creation and at every change of status, done set and
     branches: parent room, the durable room its stores belong to, the
     store locators (bases, branch names, Geschichte workspace branches,
     child-only store configs), its
     wallet, plan and done set. Forks do not survive a restart and
     settlements are not resumed: `cleanup-fork-rows!` runs at boot, before
     the orphan GC, and settles every row that did not reach a terminal
     status.
   - **Wallets (B1/B2).** A fork granted resources (`:grant`) gets a wallet
     of its own, keyed by its fork id and its world (`spindel/world-id`), funded
     from its parent's wallet in one ledger transfer `[fork-id :grant]` and
     refunding there. Merge, discard, daemon stop and boot cleanup ask for
     its close (`lifecycle/request-close!`); the ledger seals it, returning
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
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.system.db :as sdb]
            [kontor.resource.identity :as kontor]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log]
            [yggdrasil.protocols :as yp]
            [dvergr.substrate.load :as load]
            [dvergr.substrate.systems :as systems])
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

(defonce ^:private journaled
  ;; fork id -> the locators of its last written row, while it is not terminal
  (atom {}))

(def ^:private discard-steps
  "Events of a discard that change nothing boot cleanup reads: it deletes
   every branch a non-terminal row lists, at whatever step it stopped."
  #{:claimed :plan :cleaned :cleanup})

(defn- merge-step?
  "Whether the event of a merge tells boot cleanup nothing: a plan follows its
   claim before anything landed, and a store cleaned after it landed only
   loses its branch, whose absence cleanup accepts. The next step's row has
   both."
  [event same-locators?]
  (case event
    (:cleaned :cleanup) true
    :plan same-locators?
    false))

(defn- durable-locators
  "The locators of something durable: a store branch, a Geschichte
   workspace, a child-only store. A
   locator with only a base names a store the fork has not branched."
  [locators]
  (into {} (filter (fn [[_ l]] (or (:branch l) (:child-only l) (:workspace-id l)))) locators))

(defn holds-durable?
  "Whether a fork with these `:fork/locators` (`dvergr.discourse/fork-descriptor`)
   holds something durable a crash during its settlement would leave behind:
   a store branch, a Geschichte workspace, a child-only store."
  [locators]
  (boolean (seq (durable-locators locators))))

(defn- row-needed? [{:keys [locators plan done operation event] :as descriptor}]
  (let [id (:fork/id descriptor)
        prior (get @journaled id ::none)
        same-locators? (= prior (plain locators))]
    (cond
      (= ::none prior) (boolean (or (seq (durable-locators locators)) (seq plan) (seq done)
                                    (sdb/fork-row id)))
      (and (= :discard operation) (discard-steps event) same-locators?) false
      (and (= :merge operation) (merge-step? event same-locators?)) false
      :else true)))

(defn journal!
  "The layer's `:journal` hook of a fork room: the fork's row from its
   descriptor (`org.replikativ.spindel.yggdrasil/describe` + `:event`). A
   throw fails the step the layer journals (durability first). A fork that
   holds nothing a crash would leave behind (no store branch, no child-only
   store, no plan, no done set) has no row: boot cleanup would find nothing
   to settle. Most forks are such: a memory room's, and a durable room's
   whose Run never wrote a store (its stores branch on first use). A discard writes
   its claim, plan and cleanup steps only when they change the locators:
   boot cleanup of a discard deletes what the row lists at any step. A merge
   writes its claim, each store that landed and its end (`merge-step?`)."
  [descriptor]
  (when (row-needed? descriptor)
    (let [{:keys [room-id parent-id origin-slug]} (:meta descriptor)
          id (:fork/id descriptor)
          status (if (= :abandoned (:event descriptor)) :abandoned (:status descriptor))
          locators (plain (:locators descriptor))]
      (sdb/write-fork-row! id
                           (cond-> {:room room-id :parent-room parent-id :origin-slug origin-slug
                                    :status status
                                    :locators locators
                                    :plan (plain (:plan descriptor)) :done (plain (:done descriptor))}
                             (:operation descriptor) (assoc :operation (:operation descriptor))))
      (if (contains? (conj sdb/fork-row-terminal :abandoned) status)
        (swap! journaled dissoc id)
        (swap! journaled assoc id locators)))))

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
  (let [state (spindel/get-in-world w [:dvergr/wallet])]
    (when (and state (= (spindel/world-id w) (:world-id state)) (:account state)
               (not (contains? #{:pending :refused} (:funding state))))
      state)))

(defn world-wallet
  "The wallet account world `w` spends from (B1): the one it owns (a
   granted `:ctx` fork's, a Run world's: `[:dvergr/wallet]` naming `w`'s
   world-id), else the ledger Room's root wallet when `w` has none. A world
   that inherited a wallet it does not own (any fork of a funded world, a
   fork someone else made) is refused: it cannot spend or return its
   ancestor's budget."
  [ledger-room w]
  (let [state (spindel/get-in-world w [:dvergr/wallet])]
    (cond
      (nil? state) (kontor/account-ref (resource/room-wallet-id (:id ledger-room)))
      (owned-wallet w) (:account state)
      :else (throw (ex-info "World has no owned funding authority"
                            {:type ::unfunded-world :world-id (spindel/world-id w)})))))

(defn grant!
  "Fund fork `fork-id` (world `child`, a fork of `parent-world`) with
   `resources` from the parent's wallet (the one it owns, else the ledger
   Room's root wallet), in one ledger transfer `[fork-id :grant]` without a
   date, so a replay is a duplicate. The wallet's closure custody begins
   first (`lifecycle/open-wallet!`): its owner is the fork's world, whose
   completion ends it and asks for its close, whenever that happens, also
   before this custody began (a fork its parent's end discarded while it was
   constructed). The row names the wallet before the transfer can commit, so
   boot cleanup can close what a crash left. The funding lease goes only once
   the grant's outcome is known (`lifecycle/fund!`). Throws when the ledger
   refuses it (the caller discards the fresh fork, whose settlement closes
   the wallet)."
  [ledger-room fork-id parent-world child resources]
  (let [source-id (or (:wallet (owned-wallet parent-world))
                      (resource/room-wallet-id (:id ledger-room)))
        source (kontor/account-ref source-id)
        wid (wallet-id fork-id)
        account (kontor/account-ref wid)
        wallet {:kind :world :fork-id fork-id :world-id (spindel/world-id child) :room-id (:id ledger-room)
                :wallet wid :account account :from source}]
    (let [{:keys [funding owner-ended]} (lifecycle/open-wallet! ledger-room wid source-id)]
      ;; the fork's world is the wallet's owner: nothing it runs can charge
      ;; the wallet once it completed, so its completion closes it (at once
      ;; when it completed already)
      (spindel/on-complete child owner-ended)
      (try (sdb/write-fork-row! fork-id {:wallet (assoc wallet :funding :pending)})
           (catch Throwable t (lifecycle/release-lease! funding) (throw t)))
      (lifecycle/fund! funding
                       #(do (store/-open-resource-wallet! (ledger-store ledger-room)
                                                          {:id wid :purpose :world :name (str "fork " fork-id)
                                                           :refund-to source-id})
                            (store/-transfer-resources! (ledger-store ledger-room)
                                                        {:id (grant-transfer-id fork-id) :kind :grant :source source
                                                         :destination account :resources resources}))))
    (spindel/swap-world! child assoc :dvergr/wallet (assoc wallet :funding :funded))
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
  "Ask for the close of fork `fork-id`'s wallet (`lifecycle/request-close!`):
   the ledger seals it, returning what is left to where it came from, once
   its world completed and its last writer is done. By wallet id, so a
   settlement after the fork left the registry still closes it; a wallet of
   an earlier process is found through the fork's row. Idempotent and never
   waits; nil."
  [fork-id]
  (let [wid (wallet-id fork-id)]
    (if (lifecycle/closure-state wid)
      (lifecycle/request-close! wid)
      (when-let [room (row-ledger-room fork-id)]
        (lifecycle/request-close! room wid))))
  nil)

;; ---------------------------------------------------------------------------
;; Grants of child-only stores (F8)

(def child-only-cleanup
  "The `:cleanup` policy of a store created in a fork (a data DB, a book):
   when the fork is discarded, or boot cleans up after it, the store is
   deleted, unless its grant was committed. A merge's settlement hook
   (`settled!`) registers the adopted store before the fork's row ends, so
   a crash in between leaves a row whose store a durable room owns now: it
   stays."
  (fn [{:keys [meta]}]
    (when-let [grant (:grant meta)]
      (when-not (sdb/scope-registered? (:scope grant))
        ((load/resolve! 'dvergr.system.rooms/drop-fork-grant!) grant)))))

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
      ((load/resolve! 'dvergr.system.rooms/commit-fork-grants!) grants)))
  nil)

;; ---------------------------------------------------------------------------
;; Boot cleanup (F6a)

(def datahike-types
  "dvergr system types whose fork branches are Datahike branches in the
   durable room's store: boot cleanup deletes exactly those. Geschichte
   locators use `:workspace-id`; legacy rows used the logical ref as
   `:branch`. The physical workspaces are collected by
   `gc-orphan-fork-branches!`."
  #{:kb :msgs :data :book :mail})

(defn- delete-branch! [sys branch]
  (when-not (satisfies? yp/Branchable sys)
    (throw (ex-info "Cannot inspect the journaled Datahike branch" {:branch branch})))
  (when (contains? (set (yp/branches sys)) branch)
    (when (= branch (yp/current-branch sys))
      (throw (ex-info "Cannot clean a journaled fork branch while it is current" {:branch branch})))
    (yp/delete-branch! sys branch)))

(defn room-system
  "`[handle meta]` of system `sid` in the world of the durable room `slug`,
   or nil."
  [slug sid]
  (when-let [w (some-> slug sdb/room-by-slug :room/id
                       ((load/resolve! 'dvergr.system.rooms/room-ctx-for)))]
    (let [systems systems/system
          metas systems/metas]
      (when-let [h (systems w sid)]
        [h (get (metas w) sid)]))))

(defn cleanup-fork-rows!
  "Boot, before `gc-orphan-fork-branches!`: settle every fork row a crash or
   a daemon stop left non-terminal. Forks do not survive a restart and no
   settlement is resumed. Per row: `report!` is called with the parent room
   id and `{:fork/id :status :operation :landed [sid …]}` when a settlement
   was interrupted (which stores landed); the listed Datahike branches are
   deleted in the durable room's stores (`resolve-system`, `(fn [origin-slug
   sid])` → `[handle meta]` in the room's world, default `room-system`), the
   listed child-only stores deleted; the row becomes `:cleaned`. Its wallet
   is the ledger's: its cold-start recovery sealed it before the Room was
   admitted (`dvergr.resource.recovery/ensure-ledger-recovered!`). A row whose cleanup
   fails stays for the next boot. An unresolved branch owner is retried; a
   branch already absent from its resolved store is clean. Returns the cleaned fork ids."
  [{:keys [report! resolve-system] :or {resolve-system room-system}}]
  (reduce
   (fn [cleaned {:keys [status operation done locators parent-room origin-slug] :as row}]
     (let [fork-id (:fork/id row)]
       (try
         (when (and report! (contains? #{:settling :incomplete} status))
           (report! parent-room {:fork/id fork-id :status status :operation operation
                                 :landed (vec (sort-by str done))}))
         (doseq [[sid {:keys [branch child-only meta]}] locators]
           (cond
             child-only (child-only-cleanup {:sid sid :meta meta})
             branch
             (let [[sys meta] (resolve-system origin-slug sid)]
               (when-not (and sys (:type meta))
                 (throw (ex-info "Cannot resolve the owner of a journaled fork branch"
                                 {:room origin-slug :system sid :branch branch})))
               (when (contains? datahike-types (:type meta))
                 (delete-branch! sys branch)))))
         (sdb/write-fork-row! fork-id {:status :cleaned})
         (conj cleaned fork-id)
         (catch Throwable t
           (log/warn ::fork-row-cleanup-failed "A fork row's boot cleanup failed: it stays for the next boot" {:fork/id fork-id :error (ex-message t)})
           cleaned))))
   []
   (sdb/open-fork-rows)))
