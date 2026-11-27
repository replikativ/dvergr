(ns dvergr.substrate.systems
  "The yggdrasil systems (stores) a world holds, over spindel's v2 layer
   (`org.replikativ.spindel.v2.yggdrasil`).

   Every function takes the world as its first argument and refuses nil:
   there is no ambient world to fall back to (port step 5b, simmis P6). A
   room's world is `(:ctx room)`; host work running in `offload` passes
   `v2/current-world`.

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
  (:require [org.replikativ.spindel.v2.core :as v2]
            [org.replikativ.spindel.v2.yggdrasil :as ygg]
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

;; world -> its state as it was when its runtime closed (weakly held)
(defonce ^:private ^Map retained-states (Collections/synchronizedMap (WeakHashMap.)))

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

(defn- complete? [w] (v2/complete? w))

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

(defn retain-world-state!
  "Keep `w`'s state as it is now, so it can still be read once `w` is
   released (`get-in-world`): a room's close calls this before it releases
   its world. Host only."
  [w]
  (require-world! w "retain-world-state!")
  (when-not (complete? w)
    (try (.put retained-states w (v2/world-state w))
         (catch clojure.lang.ExceptionInfo e
           (when-not (:spindel/released (ex-data e)) (throw e)))))
  nil)

(defn get-in-world
  "`v2/get-in-world` that also answers for a released world from the state
   retained at its close (nil when none was)."
  [w path]
  (require-world! w "get-in-world")
  (if-let [state (when (complete? w) (.get retained-states w))]
    (get-in state path)
    (try (v2/get-in-world w path)
         (catch clojure.lang.ExceptionInfo e
           (if (:spindel/released (ex-data e))
             (some-> (.get retained-states w) (get-in path))
             (throw e))))))

(defn fork!
  "A layer fork of `parent` (`org.replikativ.spindel.v2.yggdrasil/fork!`,
   same `opts`) whose parent dvergr remembers (`parent-world`). Returns the
   layer's `Fork`."
  [parent opts]
  (require-world! parent "fork!")
  (let [fork (ygg/fork! parent opts)]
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
   `w` holds no such system (the layer's `view`; of a complete world, the
   handle dvergr registered)."
  [w sid]
  (when (has? w sid)
    (or (when (complete? w) (get-in @(record-of w) [sid :handle]))
        (ygg/view w sid))))

(defn held
  "{sid handle} of the systems `w` holds a handle of, without branching
   anything: in the world that registered them, every system; in a fork,
   those it registered or has branched already (an unbranched inherited
   system has only a read-only view, which is left out). For checks over
   a world's systems that must not make a fork branch all of them."
  [w]
  (into {}
        (keep (fn [[sid _]]
                (let [v (try (view w sid) (catch Throwable _ nil))]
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
  "Seam (port step 5c-2, daemon stop F11) for the layer operation
   `org.replikativ.spindel.v2.yggdrasil/abandon!`: the fork's settlement
   record leaves the process without cleanup or hooks, so the end of its
   parent's world does not discard it and its branches and stores stay for
   boot cleanup (F6a). Returns true when the layer abandoned it, false when
   the pinned layer has no such operation (the parent-ended rule then
   discards the fork when its parent's world ends). Call it before the
   fork's world closes: that close is the end of its own forks' parent."
  [fork]
  (if-let [f (some-> (find-ns 'org.replikativ.spindel.v2.yggdrasil) (ns-resolve 'abandon!))]
    (do (f fork) true)
    false))
