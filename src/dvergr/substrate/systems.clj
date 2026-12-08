(ns dvergr.substrate.systems
  "The yggdrasil systems (stores) a world holds, over spindel's yggdrasil layer
   (`org.replikativ.spindel.yggdrasil`).

   Every function takes the world as its first argument and refuses nil:
   there is no ambient world to fall back to (port step 5b, simmis P6). A
   room's world is `(:ctx room)`; host work running in `offload` passes
   `spindel/current-world`.

   Registration records plain metadata with the layer: `:type`, dvergr's
   system type (`:msgs` `:kb` `:repo` `:data` `:book` `:mail`), and
   `:merge-rank`, the order in which a fork's settlement merges its systems
   (repo 0, book 1, datahike stores 2: the stores that can refuse at merge
   time go first).

   These are host operations: the layer refuses them in a body and on a
   thread that is processing a world (B7).

   Store lifetime stays dvergr's (L6): the layer drops its references when
   a world completes, so dvergr keeps its own record of the systems it
   registered in a world (handle and metadata, until `unregister!`). Once
   the world is complete (a closed room), every query here answers from that
   record, so the room's stores can still be released or retired; a closed
   fork that is not settled answers from the layer too (its holder lives
   until settlement, F11), and from the world state retained at its close
   (`retain-world-state!`), so it stays reviewable.

   Forks dvergr makes (`fork!`, a `:ctx` fork room) are layer forks; dvergr
   remembers each one's parent world (`parent-world`)."
  (:require [datahike.api :as dh]
            [geschichte.query :as gquery]
            [geschichte.workspace :as gworkspace]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as yp])
  (:import [java.util Collections Map WeakHashMap]))

;; world -> atom {sid {:handle h :meta m}}: what dvergr registered there and
;; has not unregistered (weakly held, by identity)
(defonce ^:private ^Map records (Collections/synchronizedMap (WeakHashMap.)))

;; world -> #{sid}: what dvergr unregistered from the world once it was
;; complete and the layer still lists, which the layer can no longer be told
;; (weakly held; guarded by itself, the layer read included; a sid leaves once
;; the layer no longer lists it, the world once none is left: `prune!`)
(defonce ^:private ^Map unregistered (WeakHashMap.))

;; world -> the portable part of its state as it was when its runtime closed
;; (`retained-paths` only; weakly held, and dropped at settlement:
;; `forget-world-state!`). Never the whole state: world state may hold host
;; objects (a shell session closing over its chat context, which reaches the
;; world), and a weak-key value that reaches its own key keeps it forever.
(defonce ^:private ^Map retained-states (Collections/synchronizedMap (WeakHashMap.)))

;; the world-state paths a closed world is still read at (plain data):
;; registered by the namespaces that read them (`retain-path!`)
(defonce ^:private retained-paths (atom #{}))

;; fork world -> java.lang.ref.WeakReference of its parent world, for the
;; forks dvergr made
(defonce ^:private ^Map fork-parents (Collections/synchronizedMap (WeakHashMap.)))

(defn- record-of [w]
  (locking records
    (or (.get records w)
        (let [a (atom {})] (.put records w a) a))))

(defn- prune!
  "Under the `unregistered` lock: the sids dvergr unregistered from complete
   world `w` that `layer` (the layer's systems of `w`, read under the same
   lock) still lists, forgetting the others: the layer of a complete world
   only drops systems."
  [w layer]
  (when-let [sids (.get unregistered w)]
    (let [sids (into #{} (filter #(contains? layer %)) sids)]
      (if (empty? sids) (.remove unregistered w) (.put unregistered w sids))
      sids)))

(defn- unmasked
  "The layer's systems of complete world `w` less what dvergr unregistered
   there. The layer is read and the mask applied in one critical section: a
   mask is only forgotten once the layer no longer lists its sid, so no
   reader holds a layer view older than the mask's removal."
  [w]
  (locking unregistered
    (let [layer (ygg/systems w)]
      (apply dissoc layer (prune! w layer)))))

(defn- mask!
  "Remember that `sid` was unregistered from complete world `w`, when the
   layer still lists it and it was not unregistered before (one critical
   section with the layer read, as `unmasked`). True when it was remembered
   now."
  [w sid]
  (locking unregistered
    (let [layer (ygg/systems w)
          sids (or (prune! w layer) #{})]
      (when (and (contains? layer sid) (not (contains? sids sid)))
        (.put unregistered w (conj sids sid))
        true))))

(defn- complete? [w] (spindel/complete? w))

(defn require-world!
  "`w`, or a refusal naming `op` when it is nil."
  [w op]
  (when (nil? w)
    (throw (ex-info (str op ": needs the world as its first argument, got nil")
                    {:type ::no-world :op op})))
  w)

(def merge-ranks
  "`:merge-rank` per system type; every other type ranks 2."
  {:repo 0 :book 1})

(defn merge-rank [type] (get merge-ranks type 2))

(defn- locate-geschichte-workspace [{:keys [handle]}]
  (when-let [workspace-id (gy/workspace-id handle)]
    {:workspace-id workspace-id}))

(defn register!
  "Registers `sys` in world `w` as a system of dvergr `type` and returns its
   id. `opts`: `:id` (default the system's own id), `:policy` (the layer's
   settlement hooks) and `:meta` (more plain data, e.g. a grant). Refused for
   an id `w` already has."
  ([w sys type] (register! w sys type nil))
  ([w sys type {:keys [id policy meta]}]
   (require-world! w "register!")
   (let [meta (merge {:type type :merge-rank (merge-rank type)} meta)
         policy (if (= :geschichte (yp/system-type sys))
                  (merge {:locate locate-geschichte-workspace} policy)
                  policy)
         sid (ygg/register! w sys (cond-> {:meta meta}
                                    id (assoc :id id)
                                    policy (assoc :policy policy)))]
     (swap! (record-of w) assoc sid {:handle sys :meta meta})
     sid)))

(defn unregister!
  "Drops system `sid` from `w`, the world that registered it. The store's
   lifetime stays the caller's. True when it was registered.

   Of a complete world the layer takes no unregistration, and it drops its
   own entry for the world only later, off this thread (on the world's
   completion, or when an unsettled fork settles): dvergr remembers the
   unregistration, so the system is gone from every query here at once."
  [w sid]
  (require-world! w "unregister!")
  (let [layer? (if (complete? w)
                 (mask! w sid)
                 (ygg/unregister! w sid))
        [before _] (swap-vals! (record-of w) dissoc sid)]
    (boolean (or layer? (contains? before sid)))))

(defn retain-path!
  "Declare that world state at `path` (plain data) is read after the world's
   runtime closed (`get-in-world`), so a close keeps it. Returns nil."
  [path]
  (when-not (and (vector? path) (seq path))
    (throw (ex-info "A retained world-state path is a non-empty vector" {:type ::invalid-path :path path})))
  (swap! retained-paths conj path)
  nil)

(defn- project-state
  "The parts of `state` at the retained paths, nothing else."
  [state paths]
  (reduce (fn [acc path]
            (let [v (get-in state path ::absent)]
              (if (= ::absent v) acc (assoc-in acc path v))))
          {} paths))

(defn retain-world-state!
  "Keep the retained paths of `w`'s state (`retain-path!`) as they are now,
   so they can still be read once `w` is released (`get-in-world`): a room's
   close calls this before it releases its world. Only those plain-data
   parts are kept, never host objects world state may hold. Host only."
  [w]
  (require-world! w "retain-world-state!")
  (when-not (complete? w)
    (try (.put retained-states w (project-state (spindel/world-state w) @retained-paths))
         (catch clojure.lang.ExceptionInfo e
           (when-not (= ::spindel/released (:type (ex-data e))) (throw e)))))
  nil)

(defn forget-world-state!
  "Drop what was retained of `w`'s state at its close: its fork settled, and
   nothing reviews it any more. Returns nil."
  [w]
  (when w (.remove retained-states w))
  nil)

(defn- retained-at [state path]
  (when (some #(= % (subvec path 0 (min (count path) (count %)))) @retained-paths)
    (get-in state path)))

(defn get-in-world
  "`spindel/get-in-world` that also answers for a released world from what
   was retained at its close (nil when none was, and for a path below no
   retained path)."
  [w path]
  (require-world! w "get-in-world")
  (if-let [state (when (complete? w) (.get retained-states w))]
    (retained-at state path)
    (try (spindel/get-in-world w path)
         (catch clojure.lang.ExceptionInfo e
           (if (= ::spindel/released (:type (ex-data e)))
             (some-> (.get retained-states w) (retained-at path))
             (throw e))))))

(defn geschichte-origin
  "Capture a Geschichte workspace's exact physical basis, including the
   index and worktree. All fields come from the same immutable database."
  [handle]
  (let [db @(gy/connection handle)]
    (when (false? (get-in db [:config :commit-graph?]))
      (throw (ex-info "An exact Geschichte fork requires the repository commit graph"
                      {:type ::workspace-commit-graph-disabled
                       :system/id (yp/system-id handle)})))
    {:version 1 :kind :datahike :commit (dh/commit-id db)
     :source {:store (get-in db [:config :store :id])
              :repository (:geschichte.repo/id (gquery/repository db))}}))

(defn- layer-view [w sid]
  (try
    (ygg/view w sid)
    (catch clojure.lang.ExceptionInfo error
      (when-not (= ::ygg/no-view (:type (ex-data error)))
        (throw error)))))

(defn- workspace-bases [parent explicit]
  (let [inherited (some-> (ygg/fork-of parent) ygg/locators)]
    (reduce-kv
     (fn [bases sid {:keys [type]}]
       (if (or (not= :repo type) (contains? bases sid))
         bases
         (let [handle (layer-view parent sid)
               base (cond
                      (gy/connection handle) {:checkpoint (geschichte-origin handle)}
                      (not (satisfies? yp/SystemIdentity handle)) (get-in inherited [sid :base]))]
           (cond-> bases base (assoc sid base)))))
     (or explicit {})
     (ygg/systems parent))))

(defn fork!
  "A layer fork of `parent` (`org.replikativ.spindel.yggdrasil/fork!`)
   whose parent dvergr remembers (`parent-world`). Implicit Geschichte
   bases capture the current workspace or reuse the unopened parent's base.
   An explicit base always takes precedence. Returns the layer's `Fork`."
  [parent opts]
  (require-world! parent "fork!")
  (let [fork (ygg/fork! parent (update opts :bases #(workspace-bases parent %)))]
    (.put fork-parents (:world fork) (java.lang.ref.WeakReference. parent))
    fork))

(defn parent-world
  "The world `w` was forked from when dvergr made the fork (`fork!`), else
   nil."
  [w]
  (some-> (.get fork-parents w) (.get)))

(defn metas
  "{sid meta} of the systems `w` holds (of a complete world: those the
   layer still holds for it, an unsettled fork's, and those dvergr
   registered there, less what dvergr unregistered since)."
  [w]
  (require-world! w "metas")
  (if (complete? w)
    (merge (unmasked w) (update-vals @(record-of w) :meta))
    (ygg/systems w)))

(defn has?
  "Whether `w` holds system `sid`."
  [w sid]
  (contains? (metas w) sid))

(defn system
  "The handle `w` uses for system `sid`, or nil when `w` holds no such
   system. In a fork the first call branches the store (the layer's
   `system`)."
  [w sid]
  (when (has? w sid)
    (or (when (complete? w) (get-in @(record-of w) [sid :handle]))
        (ygg/system w sid))))

(defn view
  "A read-only view of system `sid` in `w` that never branches, or nil when
   `w` holds no such system. An unopened Geschichte checkpoint gives its
   frozen worktree, in the same shape as a logical commit's tree."
  [w sid]
  (when (has? w sid)
    (or (when (complete? w) (get-in @(record-of w) [sid :handle]))
        (try
          (ygg/view w sid)
          (catch clojure.lang.ExceptionInfo error
            (if-let [origin (when (= ::ygg/no-view (:type (ex-data error)))
                              (some-> (ygg/fork-of w) ygg/locators (get sid) :base :checkpoint))]
              (let [conn (some (fn [ancestor] (gy/connection (layer-view ancestor sid)))
                               (take-while some? (iterate parent-world (parent-world w))))]
                (when-not conn
                  (throw (ex-info "Checkpoint view requires its source workspace"
                                  {:type ::no-workspace-source :system/id sid})))
                (gquery/worktree (gworkspace/resolve-checkpoint conn origin)))
              (throw error)))))))

(defn held
  "{sid handle} of the systems `w` holds a handle of, without branching
   anything: in the world that registered them, every system; in a fork,
   those it registered or has branched already (an unbranched inherited
   system has only a read-only view, which is left out). For checks over
   a world's systems that must not make a fork branch all of them."
  [w]
  (into {}
        (keep (fn [[sid _]]
                (let [v (try (or (when (complete? w) (get-in @(record-of w) [sid :handle]))
                                 (layer-view w sid))
                             (catch Throwable _ nil))]
                  (when (satisfies? yp/SystemIdentity v) [sid v]))))
        (metas w)))

(defn registered
  "{sid handle} of the systems `w` holds, or of those whose `:type` is in
   `types` (a set). Resolves each one: in a fork that branches every system
   it returns, so callers that need one system name it (`system`) and
   checks over all of them use `held`."
  ([w] (registered w nil))
  ([w types]
   (into {}
         (keep (fn [[sid meta]]
                 (when (or (nil? types) (contains? types (:type meta)))
                   [sid (system w sid)])))
         (metas w))))

(defn merge-base
  "The merge base of Datahike system handle `h`'s branch `branch` and
   `parent-ref` (the parent's branch, or the commit it is at): their common
   ancestor through the commit graph, or nil."
  [h branch parent-ref]
  (yp/common-ancestor h branch parent-ref))

(defn assert-merge-bases!
  "Refuse the merge of fork world `fork-w` into its parent world `parent-w`
   (`::merge-base-lost`, nothing written) when a Datahike store the fork
   branched has no merge base with the parent's: the store's merge would add
   the fork's datoms without a base and lose its retractions without a
   signal (port step 7, D-7m M1; a history cut removes the common ancestor).
   Read-only, host work on the stopped fork. Every `:ctx` merge runs it first
   in its layer precheck (`dvergr.discourse/merge-room`), forced ones too:
   Run worlds, review merges, the reconciler, client and sandbox merges.
   Clamping a cut to the oldest ancestor an open fork or a held checkpoint
   needs (M2) belongs to the change that allows room-history cuts."
  [parent-w fork-w]
  (let [parent-held (held parent-w)
        parent-bases (delay (ygg/snapshot-ids parent-w))]
    (doseq [[sid h] (sort-by (comp str key) (held fork-w))
            :when (and (= :datahike (yp/system-type h)) (has? parent-w sid))]
      (let [parent-ref (if-let [ph (get parent-held sid)]
                         (yp/current-branch ph)
                         (get @parent-bases sid))]
        (when-not (merge-base h (yp/current-branch h) parent-ref)
          (throw (ex-info (str "A store the fork branched has no merge base with its parent's (" sid
                               "): its history was cut; the merge is refused")
                          {:type ::merge-base-lost :sid sid})))))))

(defn abandon!
  "Daemon stop (F11): the layer's `abandon!` of `fork`. Its settlement record
   leaves the process without cleanup or hooks, so the end of its parent's
   world does not discard it and its branches and stores stay for boot
   cleanup (F6a). Returns true, or false when a settlement took the record
   first (the layer refuses with `::ygg/settling` or `::ygg/settled`). Call
   it before the fork's world closes: that close is the end of its own
   forks' parent."
  [fork]
  (try (ygg/abandon! fork)
       true
       (catch clojure.lang.ExceptionInfo e
         (if (#{::ygg/settling ::ygg/settled} (:type (ex-data e)))
           false
           (throw e)))))
