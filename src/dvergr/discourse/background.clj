(ns dvergr.discourse.background
  "Background tasks + notification envelopes for `dvergr.discourse`.

   Pattern: the caller hands off a long-running unit of work (a goal for
   some agent) to fire-and-forget, and the result lands as a *notification
   message* in some recipient's inbox — typically a human-participant
   that renders it however the embedding app likes (toast, badge, push
   notification, etc.). Mirrors Claude Code's background-mode +
   notifications, opencode's async tasks, and the general
   'subagent-with-callback' pattern.

   Notifications are just `dvergr.discourse` Messages with conventional
   `:metadata` keys:

     {:notification/type     :task-complete | :task-failed | :progress
      :notification/agent    <agent-id>          ;; who did the work
      :notification/task     <original-task-id>  ;; correlation id
      :notification/elapsed  <ms>}              ;; time spent

   The recipient's `on-receive` (typically `human-participant`'s
   pluggable handler) can dispatch on `:notification/type` to render
   differently than a regular reply.

   A background task is a task in the room's scope (spec-v2 O1): the room's
   close cancels and joins it. Its deadline is a race inside it (K5): the ask
   loses to the timeout and is cancelled with its asker. Cancelling it is
   cancelling the task (K1); its status is derived from its completion."
  (:require [dvergr.discourse :as d]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.room-scope :as room-scope]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.combinators :as comb]))

;; ===========================================================================
;; Notification envelopes
;; ===========================================================================

(defn notification
  "Build a notification message addressed to `to-id`, from `from-id`,
   carrying `content` and the conventional :notification/* metadata.
   See ns docstring for the metadata vocabulary."
  [{:keys [from to content type agent task elapsed extra]
    :or {type :task-complete}}]
  (d/message from to content nil
             (merge {:notification/type    type
                     :notification/agent   agent
                     :notification/task    task
                     :notification/elapsed elapsed}
                    extra)))

(defn notification?
  "True if `msg` is a notification envelope (has :notification/type in its
   :metadata)."
  [msg]
  (some? (:notification/type (:metadata msg))))

;; ===========================================================================
;; spawn-task!
;; ===========================================================================

;; room-id -> {task-id entry}: the live background tasks of each room, a host
;; registry (O2). An entry leaves when its task has joined; a room's entries
;; leave with the room's scope.
(defonce ^:private registry (atom {}))

(defn- ended-status
  "The status of a joined task, from its completion: its value, or
   :cancelled for a task that was stopped."
  [h cb]
  (try (spindel/value-async h (fn [v err?] (cb (if err? :cancelled v))))
       (catch Throwable _ (cb :cancelled))))

(defn spawn-task!
  "Fire-and-forget background task: a task in `room`'s scope that asks
   `agent-id` to do `task-msg`, then posts a notification to `notify-id` when
   done.

   The agent must already be joined to `room` (typically via
   `dvergr.discourse.llm/llm-agent` or `dvergr.discourse.personas/*`).

   Required keys:
     :room      — dvergr.discourse Room
     :agent     — id of the agent that will do the work (already joined)
     :task      — message-spec for d/ask: at minimum `{:content '…'}`
     :notify    — participant id to receive the notification (a human
                  via `dvergr.discourse.human` is the canonical choice;
                  any joined participant works)

   Optional keys:
     :from         — :from id on the goal message sent to the agent.
                     Default `:background`. Mostly informational.
     :timeout-ms   — give up if the agent doesn't reply in this window: the
                     ask is cancelled and a :task-failed notification with
                     content '[timed out]' is posted. Default 300000 (5 min).
     :metadata     — extra typed durable metadata merged into the notification;
                     keys must belong to
                     `dvergr.room.store/durable-message-metadata-keys`.

   Returns a TASK HANDLE map:

     {:task-id <uuid>     ;; correlation id (also on the notification's
                          ;;   :notification/task)
      :status  (fn [])    ;; → :running | :complete | :failed | :cancelled
      :cancel! (fn [])    ;; cancel the task (and its ask)
      :task    <v2 task handle>}

   The task is listed by `list-tasks` and can be cancelled by id
   (`cancel-task!`) without holding the handle. Cancelling it stops the ask
   and suppresses the notification; it does not abort the agent's turn for
   the message (cancel that turn's Run for that)."
  [{:keys [room agent task notify from timeout-ms metadata]
    :or   {from        :background
           timeout-ms  300000}}]
  {:pre [(some? room) (some? agent) (some? task) (some? notify)]}
  (let [task-id (random-uuid)
        room-id (:id room)
        ended (atom nil)
        h (d/spawn-in!
           room
           #(spindel/task
             (let [start-ts (System/currentTimeMillis)
                   ;; one deadline: the ask races the timeout inside this task
                   reply (spindel/await-any
                          [(d/ask room agent
                                  (-> task
                                      (update :metadata (fnil merge {})
                                              {:notification/task task-id
                                               :from from})))
                           (comb/timer timeout-ms ::timeout)])
                   elapsed (- (System/currentTimeMillis) start-ts)
                   timed-out? (= reply ::timeout)]
               (d/post room
                       (notification
                        {:from   agent :to notify
                         :content (if timed-out? "[timed out]" (:content reply))
                         :type   (if timed-out? :task-failed :task-complete)
                         :agent  agent :task task-id :elapsed elapsed :extra metadata}))
               (if timed-out? :failed :complete))))
        entry {:task-id task-id :agent agent :notify notify
               :started-at (System/currentTimeMillis) :task h
               :status (fn [] (or @ended :running))}]
    (swap! registry assoc-in [room-id task-id] entry)
    (host/after-join! h (fn []
                          (ended-status h #(reset! ended %))
                          (swap! registry update room-id dissoc task-id)))
    (room-scope/on-end! (:ctx room) (:scope room)
                        #(swap! registry dissoc room-id))
    {:task-id task-id
     :status  (:status entry)
     :task    h
     :cancel! (fn [] (spindel/cancel-task! h) nil)}))

(defn list-tasks
  "Live background tasks of `room`, as entries
   `{:task-id :agent :notify :started-at :status (fn) :task}`."
  [room]
  (vec (vals (get @registry (:id room)))))

(defn cancel-task!
  "Cancel a live background task of `room` by id (for callers that don't hold
   the handle — a supervisor, `/cancel`, or the web UI). Returns true if
   found."
  [room task-id]
  (when-let [entry (get-in @registry [(:id room) task-id])]
    (spindel/cancel-task! (:task entry))
    true))

;; ===========================================================================
;; Progress streaming
;; ===========================================================================

(defn post-progress!
  "Post a `:progress` notification to `notify-id` from inside an agent's
   on-message body. Useful for long-running tasks that want to stream
   status updates while still in flight.

       (post-progress! room {:from :coder :to :user
                             :content \"Wrote 12/40 tests\"
                             :agent :coder :task task-id})

   The recipient's on-receive sees a notification with
   :notification/type :progress and can update a live indicator
   (progress bar, ticker, etc.). The final :task-complete notification
   from `spawn-task!` follows when the agent's body resolves."
  [room {:keys [from to content agent task extra]}]
  (d/post! room
           (notification {:from    from
                          :to      to
                          :content content
                          :type    :progress
                          :agent   agent
                          :task    task
                          :extra   extra})))
