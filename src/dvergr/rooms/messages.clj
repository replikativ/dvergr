(ns dvergr.rooms.messages
  "Room-level reactive message view: ONE signal per room holding the room's
   transcript (render shape), seeded once and kept current by a fold over the
   room's log.

   This is the shared projection every frontend (TUI, web, simmis) reads — no
   per-client bus subscription, no per-render store re-read, no race. It is
   distinct from the per-[room,agent] working ctxs in `dvergr.agent.room-context`
   (those carry an agent's POV roles + private tool scratch); this is the room's
   conversation as everyone sees it (global roles, including tool-activity rows).

   The signal and its fold live in the room's world, owned by the room's
   scope: they end when the room closes. The fold is a task that
   reads the room log from a seed position: for a room with a store, a
   position taken together with the store read (`bus/position-with!`, no post
   published in between); for a room without one, the log's start. Every
   message is folded once, by construction."
  (:require [dvergr.activity :as activity]
            [dvergr.discourse :as d]
            [dvergr.runtime.bus :as bus]
            [dvergr.room.registry :as rreg]
            [dvergr.runtime.room-scope :as room-scope]
            [dvergr.room.store :as store]
            [org.replikativ.spindel.core :as spindel]
            [taoensso.telemere :as tel]))

;; room-id → {:incarnation uuid :ready promise}: one record per Room
;; incarnation (a replacement gets its own). `:ready` is delivered
;; `{:signal handle :fold (atom task)}` (or the error that prevented it) by
;; the caller that created the record. Dropped when the incarnation's scope
;; ends (`room-scope/on-end!`) or the room unregisters.
(defonce ^:private room-signals (atom {}))

;; --- diagnostics: a ring buffer of fold lifecycle events, inspectable from
;; the REPL via `(dvergr.rooms.messages/recent-debug)`. Tells us, for a given
;; room, whether the fold spin SEEDED, RECEIVED live messages, hit an APPEND
;; error, or EXITED (died) — i.e. whether the bug is "spin dies" or "never
;; receives". Cheap; capped at 300 entries.
(defonce debug-events (atom []))

(defn- dbg! [room-id ev data]
  (swap! debug-events
         (fn [v] (conj (if (> (count v) 300) (subvec v 1) v)
                       [(System/currentTimeMillis) room-id ev data]))))

(defn recent-debug
  "Recent fold events, optionally filtered by room-id."
  ([] @debug-events)
  ([room-id] (filterv #(= room-id (nth % 1)) @debug-events)))

(defn- msg->view
  "Normalize a message to the render shape the views consume. `d/messages`
   already returns this shape (the store normalizes); a raw bus Message carries
   :role/:tool-uses in :metadata — lift them so live + seeded rows match.
   Role uses the SAME `store/infer-role` the persisted store uses, so a live
   agent reply (keyword :from, no explicit role) is `:assistant` just like its
   reloaded-from-disk twin — no live/restart drift."
  [m]
  {:id        (:id m)
   :from      (:from m)
   :to        (:to m)
   :content   (:content m)
   :ts        (:ts m)
   :in-reply-to (:in-reply-to m)
   :thread-root-id (d/thread-root-id m)
   :role      (store/infer-role m)
   :run-id    (activity/message-run-id m)
   :activities (activity/message-activities m)
   :tool-uses (or (:tool-uses m) (:tool-uses (:metadata m)))
   :reasoning (or (:reasoning m) (:reasoning (:metadata m)) (:message/reasoning m))})

(defn- seed
  "`[position views]`: where the fold starts and the transcript before it. A
   room with a store reads its conversation (for a fork, inherited + its own,
   with a `:divider?` marker after the inherited prefix) together with a tail
   position; a room without one starts at the log's start, after the history
   a `:none` fork inherited (the log is its whole history)."
  [room]
  (if (:store room)
    (bus/position-with!
     (:bus room)
     (fn []
       (let [fork?  (some-> room :meta deref :forked-from)
             parent (when (and fork? (:parent-id room)) (rreg/lookup (:parent-id room)))
             pids   (when parent (set (map :id (d/messages parent {:limit 200}))))
             own    (d/messages room {:limit 200})
             ;; inherited = the leading messages the parent also has (pre-fork
             ;; prefix); the fork's own messages follow. The divider goes AFTER
             ;; the inherited prefix even if there are no own messages yet, so
             ;; live fork messages append below it.
             inherited-n (if pids (count (take-while #(pids (:id %)) own)) 0)]
         (dbg! (:id room) :seed (count own))
         (-> (mapv msg->view (take inherited-n own))
             (cond-> (and parent (pos? inherited-n))
               (conj {:id       (str "::fork-divider/" (:id room))
                      :divider? true
                      :content  (str "forked from #" (:slug parent))}))
             (into (map msg->view) (drop inherited-n own))))))
    (let [history (filterv #(= :user/message (:type %)) (:history (:bus room)))
          fork? (some-> room :meta deref :forked-from)]
      [(bus/start-position (:bus room))
       (cond-> (mapv msg->view history)
         (and fork? (seq history))
         (conj {:id       (str "::fork-divider/" (:id room))
                :divider? true
                :content  (str "forked from #" (or (some-> (rreg/lookup fork?) :slug)
                                                   (name fork?)))}))])))

(defn- start-fold!
  "A task in the room's world folding the room's conversational messages
   (`[:type :user/message]`) from `position` into `signal`."
  [room signal position]
  (let [view (bus/filtered (:bus room) position #(= :user/message (:type %)))]
    (d/spawn-in!
     room
     #(spindel/task
       (loop [p view]
         (when-let [[m nx] (spindel/await p)]
           (dbg! (:id room) :recv (:id m))
           ;; Error-ISOLATED: a throwing message must NOT stop the fold.
           (try (swap! signal conj (msg->view m))
                (catch Throwable t
                  (dbg! (:id room) :append-error (.getMessage t))))
           (recur nx)))))))

(defn- current-record
  "`room`'s record, when it is this incarnation's."
  [room]
  (let [r (get @room-signals (:id room))]
    (when (= (:incarnation room) (:incarnation r)) r)))

(defn- ready-value [{:keys [ready]}]
  (when (realized? ready)
    (let [v @ready] (when (map? v) v))))

(defn- cancel-fold! [record]
  (when-let [{:keys [fold]} (ready-value record)]
    (try (spindel/cancel-task! @fold)
         (catch Throwable t
           (tel/log! {:level :debug :id ::fold-cancel-failed :data {:error (ex-message t)}})))))

(defn- drop-record!
  "Remove the record `ready` names, if it is still the room's."
  [room-id ready]
  (swap! room-signals #(if (identical? ready (:ready (get % room-id))) (dissoc % room-id) %))
  nil)

(declare refresh!)

(defn messages-signal
  "Get-or-create the room's message signal — a reactive vector of the room's
   transcript (render shape), in the room's world. Created on first use (at
   room registration, see below), one per room incarnation. No lock is held
   while the fold is started (a `:none` fork's owner runs it)."
  [room]
  (let [id (:id room)
        p (promise)
        [old new] (swap-vals! room-signals
                              (fn [m]
                                (if (= (:incarnation room) (:incarnation (get m id)))
                                  m
                                  (assoc m id {:incarnation (:incarnation room) :ready p}))))
        record (get new id)]
    (when (identical? p (:ready record))
      ;; a predecessor's fold (a replaced incarnation) stops here
      (some-> (get old id) cancel-fold!)
      (room-scope/on-end! (:ctx room) (:scope room) #(drop-record! id p))
      (try
        (let [[position views] (seed room)
              signal (spindel/signal (:ctx room) views)
              fold (start-fold! room signal position)]
          (dbg! id :spawn nil)
          (deliver p {:signal signal :fold (atom fold)})
          ;; part of the room's runtime: a rebuilt runtime (a fork whose
          ;; merge was refused) re-seeds it and folds again
          (d/add-runtime-restart! room ::fold refresh!))
        (catch Throwable t
          (deliver p t)
          (drop-record! id p))))
    (let [v @(:ready record)]
      (if (instance? Throwable v) (throw v) (:signal v)))))

(defn refresh!
  "Re-seed a room's message signal — e.g. after a merge collapses a fork's
   branch into the parent, bringing new messages into the conversation. The
   fold restarts from the new seed position; the SAME signal is reset, so
   existing readers (TUI/web mirrors) re-render in place."
  [room]
  (when-let [record (current-record room)]
    (when-let [{:keys [signal fold]} (ready-value record)]
      ;; one refresh of this incarnation at a time
      (locking fold
        (spindel/cancel-task! @fold)
        (let [[position views] (seed room)]
          (reset! signal views)
          (reset! fold (start-fold! room signal position))))))
  nil)

(defn drop-room!
  "Tear down a room's message signal (room delete / fork discard)."
  [room-id]
  (when-let [record (get @room-signals room-id)]
    (cancel-fold! record)
    (drop-record! room-id (:ready record)))
  nil)

(defn clear-all!
  "Drop every room signal (daemon stop — the cache survives same-process
   restart, so a fresh start must rebuild rather than reuse stale folds)."
  []
  (doseq [rid (keys @room-signals)] (drop-room! rid))
  nil)

;; One hook covers every room teardown path (delete, fork discard).
(rreg/add-unregister-hook! ::drop-room drop-room!)

;; Establish the fold at room registration, so every frontend finds it.
;; Idempotent: messages-signal is get-or-create.
(rreg/add-register-hook! ::eager-signal
                         (fn [room]
                           (try (messages-signal room) (catch Throwable _ nil))))
