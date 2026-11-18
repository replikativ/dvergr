(ns dvergr.runtime.peer-bus
  "Daemon-wide pub/sub bus — one per JVM, in a host slot (`create!`). Every per-room bus (and every fork bus) is created with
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
   subscribers filter."
  (:require [dvergr.runtime.bus :as bus]))

;; ============================================================================
;; Construction + lookup
;; ============================================================================

;; The daemon's peer-bus: a host object, so it lives in this host slot, never
;; in a world's state (which forks by value).
(defonce ^:private peer (atom nil))

(defn create!
  "Create the peer-bus on `base-ctx` and register it in the host slot.
   Returns the bus. Called by daemon init; idempotent — re-creating would
   orphan existing subscribers, so we no-op if one's already there."
  [base-ctx]
  (or @peer
      (let [b (bus/create-bus {:ctx base-ctx})]
        (swap! peer #(or % b)))))

(defn release!
  "Forget the peer-bus (daemon stop): later rooms relay nowhere."
  []
  (reset! peer nil)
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
   carry `:type` (so :type-pub subscribers can route it). Adds nothing
   else — callers attach `:dvergr/origin`, `:dvergr/scope`, etc.
   themselves as needed.

   No-op (logs a warning via the bus layer's own telemetry) when no
   peer-bus is registered, so library callers don't have to guard."
  [msg]
  (when-let [b (current)]
    (bus/post! b msg))
  nil)

(defn subscribe!
  "Subscribe to peer-bus events. Topic forms are the same as
   `dvergr.runtime.bus/subscribe!` — `[:to id]` or `[:type tag]`. Returns a
   `dvergr.runtime.bus.Subscription` (`:aseq` is a `PAsyncSeq` of events).

   Throws if no peer-bus is registered — there's no sensible
   fallback for a subscriber."
  ([topic]
   (if-let [b (current)]
     (bus/subscribe! b topic)
     (throw (ex-info "dvergr.runtime.peer-bus: no peer-bus registered"
                     {:topic topic}))))
  ([topic buffer]
   (if-let [b (current)]
     (bus/subscribe! b topic buffer)
     (throw (ex-info "dvergr.runtime.peer-bus: no peer-bus registered"
                     {:topic topic})))))

(defn log
  "Full peer-bus log (vector). nil if no peer-bus registered."
  []
  (some-> (current) bus/log))
