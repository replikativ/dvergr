(ns dvergr.runtime.control
  "The daemon's control plane: host level, one per daemon (research F1).

   A daemon holds no root execution context. What used to live in it lives
   here, in a control world of the daemon's own:
     - the peer bus: a bus (a stream) every room relays into
       (`dvergr.runtime.peer-bus`);
     - the rooms tree: a signal, recomputed in the control world whenever
       a room changes (`dvergr.rooms.tree` feeds it with `send-world!`).
   The room registry stays the host registry (`dvergr.room.registry`): Room
   records are host objects keyed by room id, never world state.

   Rooms are independent worlds: nothing in a room's world reads the control
   world, and nothing here reaches into a room's world. Crossing is host
   level: a room relays from a host worker, frontends read with `observe!` /
   `value`.

   One daemon runs per process (`runner/open-home!` refuses a second), so the
   running daemon's plane is named in a host slot (`current`): rooms made
   without a daemon (tests, library use) find none and relay nowhere."
  (:require [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]
            [taoensso.telemere :as tel]))

(defrecord Control [world peer-bus tree stats-refreshes])

(defmethod print-method Control [_ ^java.io.Writer w]
  (.write w "#Control{}"))

;; The running daemon's control plane, or nil.
(defonce ^:private current* (atom nil))

(defn current
  "The running daemon's control plane, or nil."
  []
  @current*)

(defn create!
  "A new control plane: its world, the peer bus in it and the rooms-tree
   signal. Becomes `current`; refuses while another plane is current (one
   daemon per process)."
  []
  (let [w (rctx/world)
        c (->Control w
                     (bus/create-bus {:ctx w})
                     (spindel/signal w {:roots [] :agents [] :built-at (java.util.Date.)})
                     (atom {:stopping? false :tasks #{}}))]
    (when-not (compare-and-set! current* nil c)
      (spindel/release-world! w)
      (throw (ex-info "A daemon control plane is already running in this process"
                      {:type ::already-running})))
    (tel/log! {:id ::created} "Daemon control plane created")
    c))

(defn stop!
  "Release `control`'s world (the peer bus and the tree go with it) and wait
   up to `timeout-ms` for it to complete. Later relays into it are refused
   (and logged by the relaying room). Returns true when the world completed
   in time; only then it stops being `current`, so no second plane starts
   while work of this one still runs. A later call resumes the wait."
  ([control] (stop! control 5000))
  ([control timeout-ms]
   (when control
     (spindel/release-world! (:world control))
     (let [complete? (true? (spindel/await-complete (:world control) timeout-ms false))]
       (when complete? (compare-and-set! current* control nil))
       complete?))))
