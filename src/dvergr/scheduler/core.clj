(ns dvergr.scheduler.core
  "Room-scoped schedule management — RF5.

   A schedule is a per-room project artifact: its transparent `:schedule/*` row
   lives in the room's OWN msgs store, and the room's reactive scheduler spin
   (`dvergr.rooms.scheduler`) fires it by tracking the daemon clock. This
   namespace is just the CRUD over those rows — create / cancel / list, plus a
   `current-room` resolver for callers (the SCI `scheduler` ns) that only have a
   bound execution context. The firing itself is reactive; there is no
   per-schedule timer here anymore.

   Usage:
     (create-schedule! room {:agent-id :var
                             :task \"Check email inbox and triage\"
                             :interval-ms 300000})           ; or :schedule {:every :day :at \"09:00\"}
     (list-schedules room)
     (cancel-schedule! room schedule-id)"
  (:require [datahike.api :as d]
            [dvergr.room.registry :as rreg]
            [dvergr.scheduler.cron :as cron]
            [dvergr.scheduler.schema :as schema]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util Date]))

(defn- room-conn
  "The room's own datahike store connection (where :schedule/* live)."
  [room]
  (some-> room :store :conn))

(defn current-room
  "The registered room whose world is the current one — i.e. the room a body
   runs in. nil outside a body or when no room owns the world."
  []
  (when-let [w (spindel/current-world)]
    (first (filter #(identical? (:ctx %) w) (rreg/list-rooms)))))

;; ============================================================================
;; CRUD over the room's :schedule/* rows
;; ============================================================================

(defn- put-schedule [db row]
  ;; Reusing an ID replaces the definition. In particular, an old code
  ;; body must never win over the new prompt. Keep the separate fire journal.
  (let [id [:schedule/id (:schedule/id row)]
        old (when (d/entity db id) (d/pull db '[*] id))]
    (into [row]
          (for [[k v] old
                :when (and (= "schedule" (namespace k)) (not (contains? row k)))]
            [:db/retract (:db/id old) k v]))))

(defn create-schedule!
  "Create a schedule in `room`. `cfg`:
     :agent-id    keyword — a participant in this room to fire the task at
     :task        string  — the message posted on each fire (prompt turn), OR
     :code        string  — a Clojure form evaluated in that agent's sandbox
                            on each fire (deterministic; no LLM turn). The
                            pattern for durable pipelines: put the fns in a
                            namespace in the room workspace repo, schedule
                            \"(require 'my.ns) (my.ns/run!)\".
     :interval-ms long    — simple fixed interval, OR
     :schedule    map      — a cron spec {:every :day :at \"09:00\"} | {:at ISO :once true} | …
     :description string  — optional label

   Writes the transparent `:schedule/*` row (+ materialized `:schedule/next-fire`)
   into the room's own store; the room's scheduler spin fires it. Returns the id."
  [room {:keys [agent-id task code interval-ms schedule description] :as cfg}]
  {:pre [(keyword? agent-id)
         (or (string? task) (string? code))
         (or (pos-int? interval-ms) (map? schedule))]}
  (let [conn (room-conn room)]
    (when-not conn
      (throw (ex-info "Room has no datahike store — cannot persist a schedule"
                      {:room (:id room)})))
    (let [id   (or (:id cfg) (random-uuid))
          now  (Date.)
          spec (or schedule {:interval-ms interval-ms})
          row  (merge {:schedule/id        id
                       :schedule/agent-id  agent-id
                       :schedule/active?   true
                       :schedule/created-at now}
                      (when task {:schedule/task task})
                      (when code {:schedule/code code})
                      (when description {:schedule/description description})
                      (cron/spec->attrs spec now))]
      ;; a room provisioned before `:schedule/second` existed lacks it;
      ;; installing a schema attribute is an idempotent upsert
      (when (and (:schedule/second row)
                 (not (contains? (d/schema @conn) :schedule/second)))
        (d/transact conn [(schema/attribute :schedule/second)]))
      (d/transact conn [[:db.fn/call put-schedule row]])
      id)))

(defn cancel-schedule!
  "Flag a schedule inactive in `room` (keeps the row). Returns :cancelled, or
   nil if the id is unknown / the room has no store."
  [room schedule-id]
  (when-let [conn (room-conn room)]
    (when (d/q '[:find ?s . :in $ ?id :where [?s :schedule/id ?id]] @conn schedule-id)
      (d/transact conn [{:schedule/id schedule-id :schedule/active? false}])
      :cancelled)))

(defn- ent->display
  "Normalize a `:schedule/*` entity to a display map (UI / tools)."
  [e]
  (cond-> {:id          (:schedule/id e)
           :agent-id    (:schedule/agent-id e)
           :task        (:schedule/task e)
           :code        (:schedule/code e)
           :kind        (:schedule/kind e)
           :active?     (:schedule/active? e)
           :next-fire   (:schedule/next-fire e)
           :last-run    (:schedule/last-run e)
           :description (:schedule/description e)}
    (:schedule/interval-ms e)  (assoc :interval-ms (:schedule/interval-ms e))
    (:schedule/every e)        (assoc :every (:schedule/every e))
    (:schedule/time-of-day e)  (assoc :at (cron/entity-at e))
    (:schedule/weekday e)      (assoc :on (:schedule/weekday e))
    (:schedule/day-of-month e) (assoc :on-day (:schedule/day-of-month e))))

(defn list-schedules
  "Active schedules in `room` as display maps (newest next-fire first)."
  [room]
  (if-let [conn (room-conn room)]
    (->> (d/q '[:find [(pull ?s [*]) ...]
                :where [?s :schedule/id _] [?s :schedule/active? true]]
              @conn)
         (mapv ent->display)
         (sort-by #(some-> ^Date (:next-fire %) .getTime))
         vec)
    []))

(defn list-all-schedules
  "Cross-room aggregation: every active schedule across every registered room,
   each tagged with its :room slug. The fan-out read that replaces the old single
   global query (used by /api/schedules)."
  []
  (->> (rreg/list-rooms)
       (mapcat (fn [room]
                 (map #(assoc % :room (:slug room)) (list-schedules room))))
       vec))

(defn activity-at
  "Passive room snapshot of active plans and unsettled code deliveries.
   Cancellation does not erase claims. The plan alone says nothing about
   clock ownership or execution. Never include task bodies or claim tokens."
  [db]
  (let [attrs (when db (d/schema db))]
    {:plans
     (if (contains? attrs :schedule/id)
       (->> (d/q '[:find [(pull ?e [:schedule/id :schedule/agent-id :schedule/kind
                                    :schedule/next-fire :schedule/last-run]) ...]
                   :where [?e :schedule/active? true]] db)
            (sort-by (juxt :schedule/next-fire :schedule/id))
            (mapv (fn [s]
                    (select-keys (ent->display s) [:id :agent-id :kind :next-fire :last-run]))))
       [])
     :outstanding
     (if (contains? attrs :schedule.fire/id)
       (->> (d/q '[:find [(pull ?e [:schedule.fire/id :schedule.fire/schedule
                                    :schedule.fire/definition :schedule.fire/agent
                                    :schedule.fire/intended :schedule.fire/state]) ...]
                   :in $ [?state ...] :where [?e :schedule.fire/state ?state]]
                 db [:claimed :ready])
            (sort-by (juxt :schedule.fire/intended :schedule.fire/id))
            (mapv (fn [r]
                    {:id (:schedule.fire/id r) :schedule (:schedule.fire/schedule r)
                     :definition (:schedule.fire/definition r) :agent-id (:schedule.fire/agent r)
                     :intended (:schedule.fire/intended r) :state (:schedule.fire/state r)})))
       [])}))

(defn activity
  "Read the room's current schedule activity. Use activity-at for a pinned DB."
  [room]
  (activity-at (some-> (room-conn room) deref)))
