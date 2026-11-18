(ns dvergr.runtime.room-scope
  "Who owns what a room runs (port step 3, research F2).

   A room is a v2 world. Everything a top-level room runs (participants,
   listeners, the relay, projections, the scheduler) is a task created by the
   host in the room's world, so the world's root scope owns it: closing the
   room is `release-world!` + `await-complete`, which cancels and joins all of
   it at once.

   A `:none` fork (a message-only probe: `simulate-reply`,
   `imagine-conversation`) stays in its parent's world, so the parent can
   await the fork's asks. It gets an owner of its own: a room task in the
   parent's world (D1). The host never spawns the fork's work directly; it
   appends a spawn request to the owner's control stream, and the owner's
   body runs it, so every task the fork runs is a structured child of the
   owner's run scope. Closing the fork is `cancel-task!` on the owner +
   `await-joined`: it cancels and joins exactly the fork's work, nothing of
   the parent's.

   `spawn!` is the one entry for both: `(spawn! world owner f)` calls `f`, a
   function that creates a task (`v2/task`) and returns its handle, in the
   room's scope."
  (:require [org.replikativ.spindel.v2.core :as v2]
            [taoensso.telemere :as tel]))

(defrecord Owner [world task control pending])

(defmethod print-method Owner [_ ^java.io.Writer w]
  (.write w "#Owner{}"))

(defn start!
  "A room task in world `w` owning a `:none` fork's work: it reads spawn
   requests from its control stream and runs each in its body. Host only."
  [w]
  (when (v2/active-run)
    (throw (ex-info "A room task is started from the host" {:type ::in-body})))
  (let [control (v2/stream w)
        pos (v2/position control)
        pending (atom #{})
        task (binding [v2/*world* w]
               (v2/task
                (loop [p pos]
                  (when-let [[{:keys [f reply]} nx] (v2/await p)]
                    ;; `f` creates its task here: a child of this run's scope
                    (deliver reply (try [(f) nil] (catch Throwable t [nil t])))
                    (recur nx)))))]
    ;; a request the owner will never run (it was closed) fails its caller
    (v2/on-joined task (fn []
                         (doseq [reply @pending]
                           (deliver reply [nil (ex-info "The room's owner is closed"
                                                        {:type ::closed})]))))
    (->Owner w task control pending)))

(defn- owner-spawn! [{:keys [control pending task]} f]
  (when (v2/active-run)
    (throw (ex-info "A fork's work is spawned from the host" {:type ::in-body})))
  (let [reply (promise)]
    (swap! pending conj reply)
    (try
      (v2/append! control {:f f :reply reply})
      (let [[h t] (deref reply 30000 [nil (ex-info "The room's owner did not run the spawn request"
                                                   {:type ::spawn-timeout})])]
        (when t (throw t))
        h)
      (finally (swap! pending disj reply)))))

(defn spawn!
  "Run `f` (creates a task, returns its handle) in the room's scope: the
   root scope of world `w` when `owner` is nil, else `owner`'s run scope.
   Returns the handle."
  [w owner f]
  (if owner
    (owner-spawn! owner f)
    (binding [v2/*world* w] (f))))

(defn close!
  "Cancel `owner` and wait up to `timeout-ms` until it and everything it ran
   are joined. Returns true when joined in time, else false (the owner stays
   cancelled; a later close joins it again)."
  [{:keys [task]} timeout-ms]
  (try (v2/cancel-task! task)
       (catch Throwable t
         (tel/log! {:level :debug :id ::cancel-refused :data {:error (ex-message t)}})))
  (true? (v2/await-joined task timeout-ms false)))

(defn joined?
  "Whether `owner` and everything it ran are joined (a snapshot)."
  [{:keys [task]}]
  (true? (v2/await-joined task 0 false)))
