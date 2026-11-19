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
   record, so the room's stores can still be released or retired."
  (:require [org.replikativ.spindel.v2.core :as v2]
            [org.replikativ.spindel.v2.yggdrasil :as ygg])
  (:import [java.util Collections Map WeakHashMap]))

;; world -> atom {sid {:handle h :meta m}}: what dvergr registered there and
;; has not unregistered (weakly held, by identity)
(defonce ^:private ^Map records (Collections/synchronizedMap (WeakHashMap.)))

(defn- record-of [w]
  (locking records
    (or (.get records w)
        (let [a (atom {})] (.put records w a) a))))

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

(defn register!
  "Registers `sys` in world `w` as a system of dvergr `type` and returns its
   id. `opts`: `:id` (default the system's own id), `:policy` (the layer's
   settlement hooks) and `:meta` (more plain data, e.g. a grant). Refused for
   an id `w` already has."
  ([w sys type] (register! w sys type nil))
  ([w sys type {:keys [id policy meta]}]
   (require-world! w "register!")
   (let [meta (merge {:type type :merge-rank (merge-rank type)} meta)
         sid (ygg/register! w sys (cond-> {:meta meta}
                                    id (assoc :id id)
                                    policy (assoc :policy policy)))]
     (swap! (record-of w) assoc sid {:handle sys :meta meta})
     sid)))

(defn unregister!
  "Drops system `sid` from `w`, the world that registered it. The store's
   lifetime stays the caller's. True when it was registered."
  [w sid]
  (require-world! w "unregister!")
  (let [layer? (when-not (complete? w) (ygg/unregister! w sid))
        [before _] (swap-vals! (record-of w) dissoc sid)]
    (boolean (or layer? (contains? before sid)))))

(defn metas
  "{sid meta} of the systems `w` holds (of a complete world: those dvergr
   registered and has not unregistered)."
  [w]
  (require-world! w "metas")
  (if (complete? w)
    (update-vals @(record-of w) :meta)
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
    (if (complete? w)
      (get-in @(record-of w) [sid :handle])
      (ygg/system w sid))))

(defn view
  "A read-only view of system `sid` in `w` that never branches, or nil when
   `w` holds no such system (the layer's `view`; of a complete world, the
   handle dvergr registered)."
  [w sid]
  (when (has? w sid)
    (if (complete? w)
      (get-in @(record-of w) [sid :handle])
      (ygg/view w sid))))

(defn registered
  "{sid handle} of the systems `w` holds, or of those whose `:type` is in
   `types` (a set). Resolves each one: in a fork that branches every system
   it returns, so callers that need one system name it (`system`)."
  ([w] (registered w nil))
  ([w types]
   (into {}
         (keep (fn [[sid meta]]
                 (when (or (nil? types) (contains? types (:type meta)))
                   [sid (system w sid)])))
         (metas w))))
