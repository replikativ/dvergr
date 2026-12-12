(ns dvergr.runtime.peer-bus
  "Daemon-wide pub/sub bus: the session log of the running daemon's
   control plane (`dvergr.runtime.control`), in the daemon's control world.
   Every per-room bus (and every fork bus) is created with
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

   A room relays into it with an owned task that posts each message from
   a host worker outside both world gates. The peer bus
   lives as long as its daemon: `dvergr.runtime.control/create!` makes it,
   `stop!` releases it."
  (:require [dvergr.runtime.bus :as bus]
            [dvergr.runtime.control :as control]))

(defn current
  "Return the running daemon's peer-bus, or nil when no daemon runs."
  []
  (some-> (control/current) :peer-bus))

;; ============================================================================
;; Post / subscribe
;; ============================================================================

(defn post!
  "Post a control-plane event. The one-argument form uses the current
   daemon, and the two-argument form uses an explicitly supplied peer bus.
   `msg` should carry `:type` so `[:type …]` subscribers see it. Callers
   attach `:dvergr/origin` and `:dvergr/scope` as needed.

   With no peer bus, or after its world is released, the event has no
   live destination."
  ([msg] (post! (current) msg))
  ([peer msg]
   (when peer
     (try (bus/post! peer msg)
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::bus/closed :org.replikativ.spindel.core/released} (:type (ex-data error)))
              (throw error)))))
   nil))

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
