(ns dvergr.rooms.scheduler
  "Per-room reactive scheduler — RF5.

   Each room runs ONE scheduler task in its own world, reading the room's
   clock (`dvergr.runtime.clock`: minute ticks appended by a sleep task in the
   room's scope). On every tick it fires the room's due schedules by posting
   their task into the room's own bus (addressed to an agent). A scheduled
   task is therefore an ordinary inbound room message (`:source :scheduler`)
   — it flows through the same persistence, message-signal fold, and turn
   handler as any human/agent message, and the agent runs it in its
   per-[room,agent] ctx/sandbox.

   The scheduler and its clock are created on the register hook, in the
   room's scope: they end when the room closes (no flag, no lingering spin).
   Schedules live in the room's OWN msgs store (`:schedule/*`, transparent
   attrs), so they fork/merge with the room and drop when it's deleted.
   Inherited definitions in forks are inert: neither registration nor direct
   firing attaches them to real time. Explicit simulation scheduling is a
   separate capability, not implied by copying a room. The due-check is one
   indexed query on the materialized `:schedule/next-fire`."
  (:require [dvergr.runtime.threads :as threads]
            [datahike.api :as dh]
            [dvergr.agent.room-context :as room-context]
            [dvergr.chat.context :as chat-context]
            [dvergr.discourse :as disc]
            [dvergr.runtime.clock :as clock]
            [dvergr.room.registry :as rreg]
            [dvergr.sandbox :as sandbox]
            [dvergr.scheduler.cron :as cron]
            [org.replikativ.spindel.v2.core :as v2]
            [dvergr.runtime.room-scope :as room-scope]
            [dvergr.runtime.host :as host]
            [taoensso.telemere :as tel]))

;; room-id → {:incarnation uuid :clock Clock :task scheduler-task}: one
;; record per Room incarnation (a replacement gets its own), dropped when the
;; incarnation's scope ends (`room-scope/on-end!`) or the room unregisters.
(defonce ^:private room-schedulers (atom {}))

(defn- room-conn
  "The room's own msgs-store datahike connection (where :schedule/* live).
   Read straight off the Room value — no execution context needed."
  [room]
  (some-> room :store :conn))

(defn- due-schedules
  "Active schedules whose materialized next-fire is at or before `now`.
   One indexed range query on :schedule/next-fire."
  [conn ^java.util.Date now]
  (try
    (dh/q '[:find [(pull ?s [*]) ...]
            :in $ ?now
            :where [?s :schedule/active? true]
            [?s :schedule/next-fire ?t]
            [(<= ?t ?now)]]
          @conn now)
    (catch Throwable _ [])))

(defn- run-code-task!
  "Evaluate a :schedule/code form in the agent's working-ctx sandbox and
   post the outcome to the room as :_activity (transcript, no agent
   turn). Fire-and-forget: the eval runs OFF the scheduler spin (the
   future conveys spindel's *execution-context*, so kb/*room* datahike
   systems resolve) — a slow or hung task must never block the engine
   drain thread. eval-code provides the watchdog-interrupt + outer
   timeout fence and binds SCI's ctx-store (`:realize? true` forces the
   result while it's bound). Errors are caught and reported the same
   way; a fire never throws out of the scheduler."
  [room aid s]
  (threads/future
    (let [outcome
          (try
            (let [cctx (room-context/ensure-ctx!
                        room aid
                        ;; the extensions its Participant declares now (a
                        ;; context built before the agent joined gets them on
                        ;; its first turn)
                        {:sandbox :participant})
                  {:keys [success value error]}
                  (sandbox/eval-code
                   (chat-context/sci-context-in cctx (:ctx room)) (:schedule/code s)
                   :timeout-ms (* 5 60 1000) :realize? true
                   :execution-context (:ctx room))]
              (if success
                (str "⏱ " (or (:schedule/description s) "code task") " → "
                     (subs value 0 (min 500 (count value))))
                (str "⏱ " (or (:schedule/description s) "code task")
                     " FAILED: " (:message error))))
            (catch Throwable t
              (str "⏱ " (or (:schedule/description s) "code task")
                   " FAILED: " (ex-message t))))]
      (disc/post! room (disc/message :scheduler :_activity outcome nil
                                     {:role :assistant
                                      :source :scheduler
                                      :schedule-id (:schedule/id s)})))))

(defn- fire-one!
  "Fire one schedule: a :schedule/code task evals in the agent's sandbox
   (deterministic, no LLM); otherwise the task message posts to the
   agent as a prompt turn. Then advance the row: bump last-run,
   recompute next-fire (or deactivate a fired :once)."
  [room conn ^java.util.Date now s]
  (let [aid (:schedule/agent-id s)]
    (if (:schedule/code s)
      (run-code-task! room aid s)
      (disc/post! room (disc/message :scheduler aid (:schedule/task s) nil
                                     {:source :scheduler
                                      :schedule-id (:schedule/id s)})))
    (let [next-fire (cron/compute-next-fire (assoc s :schedule/last-run now) now)]
      (dh/transact conn [(cond-> {:schedule/id (:schedule/id s)
                                  :schedule/last-run now}
                           next-fire        (assoc :schedule/next-fire next-fire)
                           (nil? next-fire) (assoc :schedule/active? false))]))
    (tel/log! {:id :scheduler/fired
               :data {:room (:slug room) :agent aid :schedule (:schedule/id s)}}
              "Scheduled task fired")))

(defn- wall-clock-room?
  [room]
  (let [metadata (some-> room :meta deref)]
    (not (or (contains? metadata :forked-from) (:run-world? metadata)))))

(defn fire-due!
  "Fire every schedule in `room` due at `now`. Each fire is isolated — one
   failure does not skip the rest. Forks/Run worlds are inert, even when this
   entrypoint is called directly or an older handle still exists."
  [room ^java.util.Date now]
  (when-let [conn (when (wall-clock-room? room) (room-conn room))]
    (doseq [s (due-schedules conn now)]
      (try (fire-one! room conn now s)
           (catch Throwable t
             (tel/log! {:level :warn :id :scheduler/fire-one-error
                        :data {:room (:slug room) :schedule (:schedule/id s)
                               :error (.getMessage t)}}
                       "Scheduled fire failed"))))))

(defonce ^:private suspended (atom false))

(defn suspend!
  "With `true`, rooms registered from now on get no scheduler: nothing of
   theirs fires (an experiment's home, `runner/open-home!`, whose daemon
   must not run a room's schedules); `false` lifts it."
  [on?]
  (reset! suspended (boolean on?)))

(defn- stop-record!
  "Cancel a scheduler record's task and clock (a closed room's world has
   already joined them)."
  [{:keys [clock task]}]
  (doseq [h [task (:ticker clock)] :when h]
    (try (v2/cancel-task! h) (catch Throwable _ nil)))
  nil)

(defn- drop-record!
  "Remove `room-id`'s record when it is still `incarnation`'s."
  [room-id incarnation]
  (swap! room-schedulers #(if (= incarnation (get-in % [room-id :incarnation])) (dissoc % room-id) %))
  nil)

(declare start-record!)

(defn start-room-scheduler!
  "Start the room's scheduler (idempotent): a clock and a task in the room's
   scope that fires the due schedules on every tick. None while `suspend!`ed
   or for a fork/Run world. The canonical :forked-from marker exists before
   register hooks, unlike the later :run-world? tag."
  [room]
  (when-not (or (not (wall-clock-room? room)) @suspended)
    (let [id (:id room) incarnation (:incarnation room)
          [old _] (swap-vals! room-schedulers
                              (fn [m] (if (= incarnation (:incarnation (get m id)))
                                        m
                                        (assoc m id {:incarnation incarnation}))))]
      (when-not (= incarnation (:incarnation (get old id)))
        ;; a replaced incarnation's scheduler stops; the record is this one's
        (some-> (get old id) stop-record!)
        (room-scope/on-end! (:ctx room) (:scope room) #(drop-record! id incarnation))
        (try (start-record! room)
             (catch Throwable t (drop-record! id incarnation) (throw t)))))))

(defn- start-record!
  [room]
  (let [c (clock/start! (:ctx room) #(disc/spawn-in! room %))
        start (:start c)
        task (disc/spawn-in!
              room
              #(v2/task
                (loop [p start]
                  (when-let [[now nx] (v2/await p)]
                      ;; fire-due! blocks (store reads, posts): off the world.
                      ;; Error-isolated: a failed tick never stops the scheduler.
                    (host/blocking
                     (try (fire-due! room now)
                          (catch Throwable t
                            (tel/log! {:level :warn :id :scheduler/tick-error
                                       :data {:room (:slug room) :error (.getMessage t)}}
                                      "Scheduler tick failed"))))
                    (recur nx)))))]
    (swap! room-schedulers #(if (= (:incarnation room) (get-in % [(:id room) :incarnation]))
                              (update % (:id room) assoc :clock c :task task)
                              %))
    :started))

(defn tick!
  "Tick `room-id`'s scheduler clock at `now` (a `java.util.Date`, default the
   current minute): its due schedules fire as on a minute boundary. For tests
   and manual nudges. nil when the room has no scheduler."
  ([room-id] (tick! room-id (clock/minute-now)))
  ([room-id now]
   (when-let [c (:clock (get @room-schedulers room-id))]
     (clock/set-now! c now))))

(defn stop-room-scheduler!
  "Stop a room's scheduler and its clock (their tasks are cancelled; a closed
   room's world has already joined them)."
  [room-id]
  (when-let [record (get @room-schedulers room-id)]
    (drop-record! room-id (:incarnation record))
    (stop-record! record))
  nil)

;; Establish the scheduler at room registration (alongside the message fold) and
;; drop it on every teardown path (delete, fork discard) — same hooks as
;; dvergr.rooms.messages.
(rreg/add-register-hook! ::scheduler
                         (fn [room] (try (start-room-scheduler! room) (catch Throwable _ nil))))

(rreg/add-unregister-hook! ::scheduler stop-room-scheduler!)
