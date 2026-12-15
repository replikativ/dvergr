(ns dvergr.runtime.room-scope
  "Who owns what a room runs (port step 3, research F2; F9).

   A room is a world. Everything a room runs (participants, listeners,
   the relay, projections, the scheduler, the clock, Run tasks) is a task in
   the room's runtime: the subtree of one owner task (`start!`), started
   **fork-local** (spec F9, engine Z#77). Every task the owner's runs create
   is fork-local too (structured inheritance), so in any fork of the room's
   world, whoever makes it (a `:ctx` fork room, a Run world, foerster), the
   runtime is retired at the fork's first gate entry: never resumed, no
   finalizers, no timers. Everything else of the world (its state, signals,
   root-owned sources, computations) is inherited live. A fork room starts a
   runtime owner of its own.

   The owner is a room task in the room's world. The host never spawns the
   room's work directly; it appends a spawn request to the owner's control
   stream, and the owner's body runs it, so every task the room runs is a
   structured child of the owner's run scope. Coordination sources the
   runtime shares with work outside it (semaphores, deferreds a runtime task
   delivers) live inside it: a permit held by a retired runtime task is never
   released in a fork.

   A top-level room and a `:ctx` fork room own their world: closing them is
   `release-world!` + `await-complete`, which cancels and joins the owner
   with everything else. A `:none` fork (a message-only probe:
   `simulate-reply`, `imagine-conversation`) stays in its parent's world
   with an owner of its own there (D1), so the parent can await the fork's
   asks: closing it is `cancel-task!` on the owner + `await-joined`, exactly
   the fork's work. Stopping a `:ctx` fork for its merge (F5) is the same
   cancel and join of its owner, without releasing the world.

   `spawn!` is the one entry: `(spawn! world owner f)` calls `f`, a function
   that creates a task (`spindel/task`) and returns its handle, in the owner's
   scope (the world's root scope when `owner` is nil).
"
  (:require [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.host :as host]
            [taoensso.telemere :as tel]))

(defrecord Owner [world task control joined])

(defmethod print-method Owner [_ ^java.io.Writer w]
  (.write w "#Owner{}"))

(defn start!
  "A room's runtime owner in world `w`: a fork-local task (Z#77) that reads
   spawn requests from its control stream and runs each in its body, so
   every task of the room's runtime is a fork-local child of it. Host only."
  [w]
  (when (spindel/in-run?)
    (throw (ex-info "A room task is started from the host" {:type ::in-body})))
  (let [control (spindel/stream w)
        pos (spindel/position control)
        task (spindel/with-world w
               (spindel/task-with
                {:fork-local? true}
                (loop [p pos]
                  (when-let [[{:keys [f reply claim]} nx] (spindel/await p)]
                    ;; `f` creates its task here: a child of this run's scope
                    (let [r (try [(f) nil] (catch Throwable t [nil t]))]
                      (if (.compareAndSet ^java.util.concurrent.atomic.AtomicReference claim :pending :replied)
                        (deliver reply r)
                        ;; its caller stopped waiting (interrupted): nobody
                        ;; holds the task, so it does not run (no unowned work)
                        (when-let [h (first r)] (spindel/cancel-task! h))))
                    (recur nx)))))
        ;; delivered once the owner has joined; registered once here, so a
        ;; close whose deadline has run out still reads a join that happened
        ;; (0.2 decides a join in a queued item: a 0 ms `await-joined` on a
        ;; live world answers false)
        joined (promise)]
    (spindel/on-joined task #(deliver joined true))
    (->Owner w task control joined)))

(defn- owner-spawn!
  "Hand `f` to `owner`'s body and wait for the handle it creates. A request
   the owner will never run fails: `on-joined` per request fires once the
   owner has joined (at once when it already has), so neither a request
   racing the owner's end nor a later one waits."
  [{:keys [control task]} f]
  (let [reply (promise)
        ;; :pending until the owner replies or the caller gives up waiting
        claim (java.util.concurrent.atomic.AtomicReference. :pending)
        ;; the owner's join subscription reaches the reply only until it is
        ;; withdrawn: spindel prunes withdrawn subscriptions as the list
        ;; grows, and through the reply each kept the spawned task's handle
        ;; (a Run's, with its world) alive
        reply* (volatile! reply)
        withdraw (spindel/on-joined task #(some-> @reply* (deliver [nil (ex-info "The room's owner is closed"
                                                                                 {:type ::closed})])))]
    (try
      ;; A queued append can still be refused. Only the owner can answer
      ;; an accepted request, but a refusal must settle the same promise.
      (spindel/on-receipt
       (spindel/submit! control {:f f :reply reply :claim claim})
       (fn [status failed?]
         (when (or failed? (not= :accepted status))
           (deliver reply [nil (if failed? status
                                   (ex-info "Room spawn refused"
                                            {:type ::spawn-refused :status status}))]))))
      (let [[h t] (try @reply
                       (catch InterruptedException e
                         ;; interrupted while waiting (a no-inline caller waits
                         ;; for the owner's drainer): an abandoned request's
                         ;; task is cancelled, by the owner when it has not
                         ;; replied yet, else here
                         (when-not (.compareAndSet claim :pending :abandoned)
                           (when-let [h (first (deref reply 1000 nil))] (spindel/cancel-task! h)))
                         (throw e)))]
        (when t (throw t))
        h)
      (finally (withdraw) (vreset! reply* nil)))))

(defn spawn!
  "Run `f` (creates a task, returns its handle) in the room's scope: the
   root scope of world `w` when `owner` is nil, else `owner`'s run scope.
   Returns the handle. Host only."
  [w owner f]
  ;; from a body the task would be a child of the caller's run (H2)
  (host/refuse-in-body! "room-scope/spawn!" {})
  (if owner
    (owner-spawn! owner f)
    (spindel/with-world w (f))))

(defn close!
  "Cancel `owner` and wait up to `timeout-ms` until it and everything it ran
   are joined. Returns true when joined in time, else false (the owner stays
   cancelled; a later close joins it again)."
  [{:keys [task joined]} timeout-ms]
  (try (spindel/cancel-task! task)
       (catch Throwable t
         (tel/log! {:level :debug :id ::cancel-refused :data {:error (ex-message t)}})))
  (true? (deref joined timeout-ms false)))

(defn joined?
  "Whether `owner` and everything it ran are joined, waiting at most
   `timeout-ms` (default 0) for it (for tests and diagnostics). Reads the
   join acknowledgement `start!` registered, so a join that happened is
   seen at once. Lifecycle code uses `close!`'s bounded result instead."
  ([owner] (joined? owner 0))
  ([{:keys [joined]} timeout-ms]
   (true? (deref joined timeout-ms false))))

(defn on-end!
  "Call `(f)` once when the room's scope has ended: world `w` is complete (no
   `owner`: a top-level room or a `:ctx` fork) or `owner` (a `:none` fork)
   has joined; at once when it has. What a room keeps in host registries is
   dropped here, so it never outlives the room (spec §12), also when the
   room's close was stuck and its unregister hooks have not run. Returns a fn
   that withdraws it."
  [w owner f]
  (if owner
    (spindel/on-joined (:task owner) f)
    (spindel/on-complete w f)))
