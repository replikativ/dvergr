(ns dvergr.room.capacity
  "HOST: what a room may hold at a time (spec-v2 §7a).

   Money and dispatches are spent (`dvergr.resource`). A capacity is held and
   given back: it has a limit, no balance and no history. A room shares its
   capacities with its forks and with the Runs hired in it.

   `:heap`, the memory that its code keeps, is counted and enforced
   (`dvergr.runtime.memory`)."
  (:require [dvergr.room.registry :as registry]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.runtime.memory :as memory]))

(defn status
  "`{:heap {:held bytes :limit bytes :level :ok|:low|:full}}` of `room`, or nil
   where nothing can be counted (docs: tools-and-sandbox.md)."
  [room]
  (memory/status (:ctx room)))

(defn set-limits!
  "Set the limits of `room` named in `limits`, `{:heap bytes}`; nil for the
   default. They last as long as the room is loaded: a host that lets people
   set them keeps them and calls this when it opens the room. A room may
   already hold more: then its code can go on and free memory, but not take more."
  [room limits]
  (when-let [unknown (seq (remove #{:heap} (keys limits)))]
    (throw (ex-info "Unknown capacity" {:type ::unknown :capacities (vec unknown)})))
  (when (contains? limits :heap) (memory/set-limit! (:ctx room) (:heap limits)))
  nil)

(defn- own-world?
  "Not for a fork that works in its parent's world."
  [room]
  (not (identical? (:ctx room) (:ctx (some-> (:parent-id room) registry/lookup)))))

(defn- room-of [world-token]
  (first (registry/list-rooms :where #(and (= world-token (ctx/world-token (:ctx %))) (own-world? %)))))

(registry/add-pre-unregister-hook! ::close #(when (own-world? %) (memory/close-account! (:ctx %))))

(defn on-level!
  "Call `(f {:room :capacity :held :limit :level :was})` on a host thread when
   the level of a loaded room changes, for example to tell its people, and when
   it was measured again after its code ended near the limit. `:low` begins at
   80 % of the limit. `key` names the listener; `f` nil removes it."
  [key f]
  (memory/on-level! key (when f
                          (fn [{:keys [world-token] :as change}]
                            (when-let [room (room-of world-token)]
                              (f (-> change (dissoc :world-token) (assoc :room room :capacity :heap))))))))
