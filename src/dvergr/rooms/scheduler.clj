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
   attrs) under its control ledger. Definitions in forks are inert: neither registration nor direct
   firing attaches them to real time. Explicit simulation scheduling is a
   separate capability, not implied by copying a room. The due-check is one
   indexed query on the materialized `:schedule/next-fire`."
  (:require [datahike.api :as dh]
            [dvergr.agent.room-context :as room-context]
            [dvergr.chat.context :as chat-context]
            [dvergr.discourse :as disc]
            [dvergr.rooms.world :as world]
            [dvergr.resource :as budget]
            [dvergr.substrate.systems :as systems]
            [dvergr.runtime.clock :as clock]
            [dvergr.room.registry :as rreg]
            [dvergr.sandbox :as sandbox]
            [dvergr.scheduler.occurrence :as occurrence]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.room-scope :as room-scope]
            [dvergr.runtime.host :as host]
            [hasch.core :as hasch]
            [replikativ.logging :as log]))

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

(def ^:private code-task-ms
  "A code schedule's deadline (S3)."
  (* 5 60 1000))

(defn- code-outcome
  "Host work of a code schedule: evaluate its :schedule/code in the agent's
   working-ctx sandbox (`:realize? true` forces the result while SCI's ctx
   is bound) and return the line to post. Errors are the outcome."
  [room aid s]
  (try
    (let [cctx (room-context/ensure-ctx!
                room aid
                ;; the extensions its Participant declares now (a context
                ;; built before the agent joined gets them on its first turn)
                {:sandbox :participant})
          {:keys [success value error]}
          (sandbox/eval-code
           (chat-context/sci-context-in cctx (:ctx room)) (:schedule/code s)
           :timeout-ms code-task-ms :realize? true
           :execution-context (:ctx room))]
      (if success
        (str "⏱ " (or (:schedule/description s) "code task") " → "
             (subs value 0 (min 500 (count value))))
        (str "⏱ " (or (:schedule/description s) "code task")
             " FAILED: " (:message error))))
    (catch Throwable t
      (str "⏱ " (or (:schedule/description s) "code task")
           " FAILED: " (ex-message t)))))

(defn- publish! [room receipt]
  (let [id (:schedule.fire/id receipt)]
    (disc/post! room (assoc (disc/message :scheduler :_activity
                                          (:schedule.fire/result receipt) nil
                                          {:role :assistant :source :scheduler
                                           :schedule-id (:schedule.fire/schedule receipt)})
                            :id id :thread-root-id id))
    (occurrence/published! (room-conn room) receipt)))

(defn- evaluate-task! [room aid s]
  (spindel/task
   (let [outcome (spindel/await-any [(spindel/task (host/blocking (code-outcome room aid s)))
                                     (spindel/timer code-task-ms ::timeout)])]
     (if (= ::timeout outcome)
       (str "⏱ " (or (:schedule/description s) "code task") " FAILED: timed out")
       outcome))))

(defn- fire-hosted! [h room s now]
  (let [funds (when-let [allocation (:schedule-resources h)] (allocation room s))]
    (world/fire!
     h (room-conn room) s now funds
     (fn [{:keys [run-id receipt]}]
       (budget/with-spend-scope
         (budget/spending (budget/spend-wallet room run-id) [::schedule (:schedule.fire/id receipt)])
         (code-outcome room (:schedule/agent-id s) s))))))

(defn- live-clock? [{:keys [ctx] :as room} h]
  (and (clock/wall-clock-room? room)
       (if h
         (and (identical? ctx (get-in h [:room :ctx])) (world/active? h))
         ;; A sealed world cannot fall back to a plain scheduler after teardown.
         (or (nil? ctx) (not (systems/versioned? ctx))))))

(defn- code-task!
  "Claim immediately before evaluation. An interrupted claim remains visible.
   A hosted room records each code occurrence as a durable Run."
  [room s now]
  (spindel/task
   (try
     (let [h (world/host (:ctx room))]
       (when (live-clock? room h)
         (if h
         ;; The callback stays under the scheduler's own interruptible offload.
         ;; code-outcome also supplies the evaluator its five-minute limit.
           (host/blocking
            (world/with-room! h room
              (fn []
                (when-let [ready (fire-hosted! h room s now)]
                  (when (world/active? h) (publish! room ready))))))
           (when-let [receipt (host/blocking (occurrence/claim! (room-conn room) (:id room) s now))]
             (let [line (spindel/await (evaluate-task! room (:schedule/agent-id s) s))]
               (host/blocking
                (when-let [ready (occurrence/save-result! (room-conn room) receipt line)]
                  (publish! room ready))))))))
     (catch Throwable t
       (log/warn :scheduler/code-error "Code handoff failed"
                 {:schedule (:schedule/id s) :error (ex-message t)})))))

(defn- fire-prompt! [room conn now s]
  ;; The persisted slot names the same message after a lost advance.
  (let [id (hasch/uuid [::invocation (:id room) (:schedule/id s) (:schedule/next-fire s)])]
    (occurrence/admit-prompt! conn (:id room) s)
    (disc/post! room (assoc (disc/message :scheduler (:schedule/agent-id s) (:schedule/task s) nil
                                          {:source :scheduler :schedule-id (:schedule/id s)})
                            :id id :thread-root-id id))
    (dh/transact conn [(occurrence/advance s now)])))

(defn- dispatch-due! [room now]
  (when-let [conn (room-conn room)]
    (doseq [receipt (occurrence/outstanding @conn :ready)]
      (try (publish! room receipt)
           (catch Throwable t
             (log/warn :scheduler/publication-error "Retrying code result failed"
                       {:id (:schedule.fire/id receipt) :error (ex-message t)}))))
    (into []
          (keep (fn [s]
                  (if (:schedule/code s)
                    s
                    (try (fire-prompt! room conn now s)
                         nil
                         (catch Throwable t
                           (log/warn :scheduler/fire-one-error "Scheduled fire failed"
                                     {:room (:slug room) :schedule (:schedule/id s)
                                      :error (ex-message t)})
                           nil)))))
          (due-schedules conn now))))

(defn fire-due!
  "Retry saved activity posts, fire prompts and return due code candidates.
   Selection does not admit code. The scheduler's child claims the slot."
  [room ^java.util.Date now]
  (let [h (world/host (:ctx room))]
    (when (live-clock? room h)
      (if h
        (world/with-room! h room #(dispatch-due! room now))
        (dispatch-due! room now)))))

(defonce ^:private suspended (atom false))

(defn suspended?
  "Whether new rooms skip schedule registration."
  []
  @suspended)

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
    (try (spindel/cancel-task! h) (catch Throwable _ nil)))
  nil)

(defn- incarnation-of [room]
  ;; Reopening a durable identity starts a fresh local clock.
  [(:incarnation room) (spindel/world-id (:ctx room))])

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
  (when-not (or (not (live-clock? room (world/host (:ctx room)))) @suspended)
    (let [id (:id room) incarnation (incarnation-of room)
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
              #(spindel/task
                (loop [p start]
                  (when-let [[now nx] (spindel/await p)]
                      ;; fire-due! blocks (store reads, posts): off the world.
                      ;; Error-isolated: a failed tick never stops the scheduler.
                    (let [code (host/blocking
                                (try (fire-due! room now)
                                     (catch Throwable t
                                       (log/warn :scheduler/tick-error "Scheduler tick failed" {:room (:slug room) :error (.getMessage t)})
                                       nil)))]
                      ;; code schedules: children of this task (S3)
                      (run! (fn [s] (code-task! room s now)) code))
                    (recur nx)))))]
    (swap! room-schedulers #(if (= (incarnation-of room) (get-in % [(:id room) :incarnation]))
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
