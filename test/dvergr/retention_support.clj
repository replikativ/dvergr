(ns dvergr.retention-support
  "What the retention censuses (spec-v2 §11) look at: every process-global
   table that can hold a Room, its world or its Runs, and a bounded wait for
   the garbage collector to drop an object nothing should hold.

   A failing census names the tables that still hold what it closed, so a
   leak points at its structure, not at a heap number."
  (:require [dvergr.agent.room-context :as room-context]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.discourse.commands :as commands]
            [dvergr.effects :as effects]
            [dvergr.mcp.server :as mcp]
            [dvergr.resource :as resource]
            [dvergr.room.registry :as rreg]
            [dvergr.rooms.facts :as facts]
            [dvergr.rooms.messages :as msgs]
            [dvergr.rooms.scheduler :as rsched]
            [dvergr.rooms.tree :as tree]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox.interpreters :as interpreters]
            [dvergr.sandbox.work :as work]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.rooms :as srooms])
  (:import [java.lang.ref WeakReference]
           [java.util Map]))

(defn- private [v] @v)

(defn- keyed-by-room? [k room-id]
  (or (= k room-id) (and (vector? k) (= room-id (first k)))))

(defn- has-room-key? [m room-id]
  (boolean (some #(keyed-by-room? % room-id) (keys m))))

(def room-tables
  "Process-global tables keyed by a Room (its id, or its incarnation):
   name -> (fn [room] truthy while the table holds it)."
  {"room.registry" #(some? (rreg/lookup (:id %)))
   "system.rooms/room-ctxs" (fn [room] (some #(identical? (:ctx room) (:ctx %))
                                             (vals @(private #'srooms/room-ctxs))))
   "agent.room-context/room-agent-ctxs" #(has-room-key? @(private #'room-context/room-agent-ctxs) (:id %))
   "rooms.messages/room-signals" #(has-room-key? @(private #'msgs/room-signals) (:id %))
   "rooms.facts/feeds" #(has-room-key? @(private #'facts/feeds) (:id %))
   "rooms.scheduler/room-schedulers" #(has-room-key? @(private #'rsched/room-schedulers) (:id %))
   "rooms.tree/watched" #(has-room-key? @(private #'tree/watched) (:id %))
   "sandbox.work/rooms*" #(has-room-key? @(private #'work/rooms*) (:id %))
   "discourse/runtime-restarts" #(contains? @(private #'d/runtime-restarts) (:incarnation %))
   "discourse.commands/room-modes" #(has-room-key? @commands/room-modes (:id %))
   "discourse.commands/model-overrides" #(has-room-key? @commands/model-overrides (:id %))
   "mcp.server/room-uris" #(has-room-key? @(private #'mcp/room-uris) (:id %))
   "resource/ledger-rooms" #(some? (resource/ledger-room (:id %)))
   "agent.run/active" #(seq (run/active-runs (:id %)))})

(defn- weak-has? [^Map m w]
  (locking m (.containsKey m w)))

(def world-tables
  "Process-global tables keyed by a world: name -> (fn [world] truthy while
   the table holds it). The weakly keyed ones hold it only while something
   else does; they are listed to show what a retained world keeps alive."
  {"sandbox.interpreters/registry" (fn [w]
                                     (let [{:keys [entries worlds]} @(private #'interpreters/registry)
                                           k (or (rctx/world-token w) w)]
                                       (or (contains? worlds k)
                                           (some (fn [es] (some #(or (= k (key %)) (identical? w (:world (val %)))) es))
                                                 (vals entries)))))
   "effects/world-sinks (weak)" #(weak-has? (private #'effects/world-sinks) %)
   "agent.run/admissions (weak)" #(weak-has? (private #'run/admissions) %)
   "substrate.systems/records (weak)" #(weak-has? (private #'systems/records) %)
   "substrate.systems/retained-states (weak)" #(weak-has? (private #'systems/retained-states) %)
   "runtime.ctx/lineages (weak)" #(weak-has? (private #'rctx/lineages) %)})

(defn room-retainers
  "The names of the room-keyed tables that still hold `room`."
  [room]
  (into (sorted-set) (keep (fn [[n held?]] (when (held? room) n))) room-tables))

(defn world-retainers
  "The names of the world-keyed tables that still hold `w`."
  [w]
  (into (sorted-set) (keep (fn [[n held?]] (when (held? w) n))) world-tables))

(defn table-sizes
  "How many entries each history-prone global table has now: a census
   compares these before and after a burst of finished work."
  []
  {"room.registry" (count (rreg/list-rooms))
   "resource/ledger-rooms" (count @(private #'resource/ledger-rooms))
   "agent.run/active" (count (run/active-runs))
   "agent.room-context/room-agent-ctxs" (count @(private #'room-context/room-agent-ctxs))
   "rooms.messages/room-signals" (count @(private #'msgs/room-signals))
   "rooms.facts/feeds" (count @(private #'facts/feeds))
   "rooms.scheduler/room-schedulers" (count @(private #'rsched/room-schedulers))
   "discourse/runtime-restarts" (count @(private #'d/runtime-restarts))
   "sandbox.interpreters/registry :worlds" (count (:worlds @(private #'interpreters/registry)))
   "sandbox.interpreters/registry :entries" (reduce + 0 (map count (vals (:entries @(private #'interpreters/registry)))))})

(defn collected?
  "Whether the referent of `ref` is collected within a bounded number of
   collections (allocation between them helps a concurrent collector)."
  [^WeakReference ref]
  (loop [i 0]
    (cond
      (nil? (.get ref)) true
      (>= i 20) false
      :else (do (System/gc)
                (byte-array (* 4 1024 1024))
                (Thread/sleep 50)
                (recur (inc i))))))

(defn used-heap
  "Bytes of heap in use after collecting: a coarse measure only."
  []
  (dotimes [_ 3] (System/gc) (Thread/sleep 50))
  (let [rt (Runtime/getRuntime)]
    (- (.totalMemory rt) (.freeMemory rt))))
