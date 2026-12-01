(ns dvergr.rooms.tree
  "Signal-backed view of the room registry: the rooms tree of the running
   daemon, a v2 signal in the daemon's control world
   (`dvergr.runtime.control`).

   `dvergr.room.registry` is the single source of truth for which Rooms
   exist (persistent + forks). This namespace projects it into the tree
   signal so the TUI and the web dashboard read one value (host `observe!` /
   `value`).

   The tree is fed by room observers: when a room registers, watches on its
   participants and metadata hand a recompute to the control world with
   `send-world!`; registering and unregistering a room do the same. Changes
   are coalesced: one recompute is queued at a time. No poller, no peer-bus
   subscription."
  (:require [dvergr.runtime.control :as control]
            [dvergr.actors :as actors]
            [dvergr.room.registry :as rreg]
            [org.replikativ.spindel.core :as spindel]
            [taoensso.telemere :as tel]))

;; =============================================================================
;; The signal
;; =============================================================================

(defn tree-signal
  "The rooms-tree signal (a v2 handle in the daemon's control world), or nil
   when no daemon runs."
  []
  (some-> (control/current) :tree))

(defn current-tree
  "The current tree value (host read), or nil when no daemon runs."
  []
  (when-let [s (tree-signal)] (spindel/value s 5000 nil)))

;; =============================================================================
;; Tree projection from the registry
;; =============================================================================

(defn- normalize-room
  "Project a discourse Room into a UI-friendly node map. The full Room
   carries an atom, bus, etc. — strip to the data the renderers need."
  [room]
  (let [m @(:meta room)]
    (cond-> {:kind       (if (:forked-from m) :fork :room)
             :id         (:id room)
             :slug       (:slug room)
             :title      (:title room)
             :parent-id  (:parent-id room)
             :agent-ids  (set (:agent-ids m))
             :forked-from (:forked-from m)
             :children   []}
      (:type m)              (assoc :type (:type m))
      (:telegram-chat-id m)  (assoc :telegram-chat-id (:telegram-chat-id m))
      (:chat-id m)           (assoc :chat-id (:chat-id m)))))

(defn- attach-children
  "Given a flat seq of node maps, return the roots with each node's
   :children populated by recursive resolution. Stable order by slug."
  [nodes]
  (let [by-parent (group-by :parent-id nodes)
        sort-fn   (fn [coll] (vec (sort-by :slug coll)))
        build     (fn build [parent-id]
                    (sort-fn
                     (mapv (fn [node]
                             (assoc node :children (build (:id node))))
                           (get by-parent parent-id []))))]
    (build nil)))

(defn- compute-tree
  "Read the room registry + agent registry, return a fresh tree value.
   Pure — no signal write.

   The internal discourse ROOT room (`rreg/discourse-root`) is
   system plumbing — it holds the :_system reply-drain and is the base every
   agent joins for dispatch, not a place you'd chat. Filter it out so the tree
   shows real rooms (Boardroom, DMs, project rooms, forks), never the root."
  []
  (let [root-id (some-> (rreg/discourse-root) :id)
        nodes  (into []
                     (comp (remove #(= root-id (:id %)))
                           (map normalize-room))
                     (rreg/list-rooms))
        roots  (attach-children nodes)
        agents (actors/online-actors)]
    {:roots    roots
     :agents   agents
     :built-at (java.util.Date.)}))

;; the value last written into a plane's signal (an item cannot block on a
;; host read of its own world)
(defonce ^:private last-written (atom {}))

(defn- refresh-in!
  "Recompute the tree into `control`'s signal: an item of its world. Skips
   no-op writes (= against the current value) so readers see no redundant
   changes."
  [control]
  (let [signal (:tree control)
        next-value (compute-tree)
        prev (get @last-written control)]
    (when (not= (dissoc next-value :built-at) (dissoc prev :built-at))
      (reset! signal next-value)
      (reset! last-written {control next-value}))))

;; a recompute is queued for the control world (coalescing)
(defonce ^:private queued? (atom false))

(defn refresh!
  "Queue a recompute of the tree in the running daemon's control world (one at
   a time: changes while one is queued are covered by it). No-op without a
   daemon. Never blocks; usable from any thread."
  []
  (when-let [c (control/current)]
    (when (compare-and-set! queued? false true)
      (try
        (spindel/send-world! (:world c)
                             (fn []
                               (reset! queued? false)
                               (try (refresh-in! c)
                                    (catch Throwable t
                                      (tel/log! {:level :warn :id :rooms-tree/refresh-failed
                                                 :data {:error (ex-message t)}})))))
        (catch Throwable t
          (reset! queued? false)
          (tel/log! {:level :debug :id :rooms-tree/refresh-refused
                     :data {:error (ex-message t)}})))))
  nil)

;; =============================================================================
;; Room observers
;; =============================================================================

;; room-id -> the atoms of the registered Room that the tree watches
(defonce ^:private watched (atom {}))

(defn- unwatch! [atoms]
  (doseq [a atoms] (remove-watch a ::tree)))

(defn- observe-room!
  "Watch `room`'s participants and metadata: a change refreshes the tree."
  [room]
  (let [atoms (filterv some? [(:participants room) (:meta room)])
        [old _] (swap-vals! watched assoc (:id room) atoms)]
    ;; a replaced incarnation's atoms (unless the replacement shares them)
    (unwatch! (remove (set atoms) (get old (:id room))))
    (doseq [a atoms]
      (add-watch a ::tree (fn [_ _ old new] (when-not (= old new) (refresh!))))))
  (refresh!))

(defn- unobserve-room! [room-id]
  (let [[old _] (swap-vals! watched dissoc room-id)]
    (unwatch! (get old room-id)))
  (refresh!)
  room-id)

(rreg/add-register-hook! ::tree observe-room!)
(rreg/add-unregister-hook! ::tree unobserve-room!)
