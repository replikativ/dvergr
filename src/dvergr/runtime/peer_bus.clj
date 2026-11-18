(ns dvergr.runtime.peer-bus
  "Daemon-wide pub/sub bus — one per JVM, in a host slot (`create!`): a bus
   (a v2 stream) in a host-level world of its own. Every per-room bus (and every fork bus) is created with
   `:relay-to <peer-bus>` so messages mirror up automatically, tagged
   with `:dvergr/origin <room-id>` + `:dvergr/scope :room | :fork`.

   Cross-cutting concerns subscribe to the peer-bus instead of each
   room individually:

     - TUI dashboard's `pending-reviews` badge
     - audit log / governance
     - oversight agents that watch many rooms

   Control-plane events that aren't tied to a specific room
   (`:dvergr/fork-created`, `:dvergr/merge-proposed`,
   `:dvergr/fork-merged`, `:dvergr/fork-discarded`) post **directly**
   here, never through a room's bus — so room conversation logs stay
   pure conversation.

   Matches the replikativ/kabel peer-bus idiom: a `:type`-keyed
   `bus-in`/`bus-out` pair carrying every event on the machine,
   subscribers filter.

   A room relays into it with a task in the room's world that hands each
   message over with `send-world!` (never blocking the room)."
  (:require [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.v2.core :as v2]))

;; ============================================================================
;; Construction + lookup
;; ============================================================================

;; The daemon's peer-bus: a host object, so it lives in this host slot, never
;; in a world's state (which forks by value).
(defonce ^:private peer (atom nil))

(defn create!
  "Create the peer-bus, a bus in a new host-level world, and register it in
   the host slot. Returns the bus. Called by daemon init (`_base-ctx` is the
   daemon's context, unused: the peer bus has its own world); idempotent —
   re-creating would orphan existing subscribers, so we no-op if one's
   already there."
  [_base-ctx]
  (or @peer
      (let [b (bus/create-bus {:ctx (rctx/world)})
            winner (swap! peer #(or % b))]
        (when-not (identical? winner b) (v2/release-world! (:world b)))
        winner)))

(defn release!
  "Forget the peer-bus (daemon stop) and release its world: later rooms relay
   nowhere."
  []
  (let [[old _] (reset-vals! peer nil)]
    (when old (v2/release-world! (:world old))))
  nil)

(defn current
  "Return the daemon's peer-bus, or nil if none registered."
  []
  @peer)

;; ============================================================================
;; Post / subscribe
;; ============================================================================

(defn post!
  "Post a control-plane event to the peer-bus. `msg` should at minimum
   carry `:type` (so `[:type …]` subscribers see it). Adds nothing
   else — callers attach `:dvergr/origin`, `:dvergr/scope`, etc.
   themselves as needed.

   No-op (logs a warning via the bus layer's own telemetry) when no
   peer-bus is registered, so library callers don't have to guard."
  [msg]
  (when-let [b (current)]
    (bus/post! b msg))
  nil)

(defn subscribe!
  "Subscribe to peer-bus events. Topic forms and opts are the same as
   `dvergr.runtime.bus/subscribe!` — `[:to id]` or `[:type tag]`. Returns a
   `dvergr.runtime.bus.Subscription` (`:position` is a position in the
   peer-bus world).

   Throws if no peer-bus is registered — there's no sensible
   fallback for a subscriber."
  ([topic] (subscribe! topic nil))
  ([topic opts]
   (if-let [b (current)]
     (bus/subscribe! b topic opts)
     (throw (ex-info "dvergr.runtime.peer-bus: no peer-bus registered"
                     {:topic topic})))))

(defn log
  "Full peer-bus log (vector). nil if no peer-bus registered."
  []
  (some-> (current) bus/log))
