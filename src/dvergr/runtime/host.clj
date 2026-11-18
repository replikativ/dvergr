(ns dvergr.runtime.host
  "The host/body boundary (spec-v2 H2, H3, K4).

   `blocking` runs host work (a store write, a commit lock, provider I/O, a
   callback that may block) from a body, as the `offload` effect of the body's
   own run: the work is a resource of that task, so cancelling the task
   interrupts it and the task joins only once the work has exited (K3). The
   engine's `blocking` combinator is a computation instead, which a task join
   does not wait for; bodies never use it.

   `refuse-in-body!` is the refusal of a host-only operation called from a
   body (H2)."
  (:require [org.replikativ.spindel.v2.core :as v2]))

(defmacro blocking
  "Run `body` off the world as the `offload` effect of the enclosing task or
   computation, with the caller's dynamic bindings, and return its value
   (rethrowing its exception). Lexical inside the body (it is an effect, like
   `v2/await`)."
  [& body]
  `(v2/offload (bound-fn* (fn [] ~@body))))

(defonce ^:private ^java.util.concurrent.ExecutorService settler
  ;; Host bookkeeping that follows a join (a Run's durable end, a job's
  ;; cleanup stages, a preparation's cleanups). An `on-joined` callback runs on
  ;; the world's processing thread, after its gate, and must not block it.
  (java.util.concurrent.Executors/newCachedThreadPool
   (reify java.util.concurrent.ThreadFactory
     (newThread [_ r]
       (doto (Thread. ^Runnable r "dvergr-host-settler") (.setDaemon true))))))

(defn settle!
  "Run `(f)` on the host settler: host work an owner does after a join."
  [f]
  (.execute settler ^Runnable f)
  nil)

(defn after-join!
  "Call `(f)` on the host once task `h` has joined (K3: it and everything it
   ran have stopped), off the world's processing thread. Returns a fn that
   withdraws it."
  [h f]
  (v2/on-joined h #(settle! f)))

(defn refuse-in-body!
  "Throw `::requires-host` when called inside a body: `operation` is host
   only (it spawns or joins work, or blocks)."
  [operation data]
  (when (v2/active-run)
    (throw (ex-info (str operation " is a host operation: it cannot run inside a body")
                    (merge {:type ::requires-host :operation operation} data)))))
