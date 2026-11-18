(ns dvergr.runtime.host
  "The host/body boundary (spec-v2 H2, H3, K4).

   `blocking` runs host work (a store write, a commit lock, provider I/O, a
   callback that may block) from a body, as the `offload` effect of the body's
   own run: the work is a resource of that task, so cancelling the task
   interrupts it and the task joins only once the work has exited (K3). The
   engine's `blocking` combinator is a computation instead, which a task join
   does not wait for; bodies never use it.

   `refuse-in-body!` is the refusal of a host-only operation called from a
   body (H2).

   The host executor (`executor`, `settle!`, `submit!`, O1a) runs host work no
   task can own: bookkeeping after a join and the I/O pumps of processes."
  (:require [org.replikativ.spindel.v2.core :as v2]))

(defmacro blocking
  "Run `body` off the world as the `offload` effect of the enclosing task or
   computation, with the caller's dynamic bindings, and return its value
   (rethrowing its exception). Lexical inside the body (it is an effect, like
   `v2/await`)."
  [& body]
  `(v2/offload (bound-fn* (fn [] ~@body))))

(defn cancellable*
  "The op of `cancellable`: runs `f` on the world's executor as an `await-op`
   start and settles with its value. On cancel the op's thread is interrupted
   (only while `f` runs) and the hooks registered with `on-cancel!` run; the
   op settles, and the task joins, once `f` has returned (K3)."
  [f]
  (fn [resolve reject]
    (let [t (Thread/currentThread)
          gate (Object.)
          live (volatile! true)]
      (v2/on-cancel! #(locking gate (when @live (.interrupt t))))
      (try (resolve (f))
           (catch Throwable e (reject e))
           (finally
             (locking gate (vreset! live false))
             ;; an interrupt that raced the end must not reach the next job
             ;; of this executor thread
             (Thread/interrupted))))))

(defmacro cancellable
  "Run `body` as host work of the enclosing task through `v2/await-op` and
   return its value: like `blocking`, but code inside it can register what
   stops it on cancel (`on-cancel!`: close a stream, kill a subprocess), for
   host work an interrupt does not reach (K4). Lexical inside the body."
  [& body]
  `(v2/await-op (cancellable* (fn [] ~@body))))

(defn on-cancel!
  "Inside `cancellable` host work: run `(f)` once if that work is cancelled
   (at once if it already is), before its join. Elsewhere a no-op. Returns
   nil."
  [f]
  (when v2/*op-ctl* (v2/on-cancel! f))
  nil)

;; ---------------------------------------------------------------------------
;; The host executor (spec-v2 O1a)

(defonce ^java.util.concurrent.ExecutorService executor
  ;; Host work no task can own: bookkeeping after a join (a Run's durable end,
  ;; a job's cleanup stages, a turn's preparation cleanups) and the I/O pumps
  ;; of a process whose owner is a task. A virtual thread per task: no pool
  ;; thread outlives its task, so none keeps a task's binding frame (a new
  ;; thread starts from the root frame).
  (java.util.concurrent.Executors/newThreadPerTaskExecutor
   (-> (Thread/ofVirtual) (.name "dvergr-host-" 0) (.factory))))

(defn- conveying
  "`f` with the caller's dynamic bindings installed around it (fresh binding
   boxes, so a `set!` in the task stays in the task; an executor that runs it
   on the calling thread gets the caller's frame back after)."
  [f]
  (let [bindings (get-thread-bindings)]
    (fn [] (with-bindings* bindings f))))

(defn submit!
  "Run `(f)` on the host executor with the caller's bindings; returns its
   `java.util.concurrent.Future` (deref, `future-cancel`). For the I/O pumps
   of a process (its stdout/stderr readers)."
  ^java.util.concurrent.Future [f]
  (.submit executor ^java.util.concurrent.Callable (conveying f)))

(defn settle!
  "Run `(f)` on the host executor: host work an owner does after a join. It
   runs with no dynamic bindings (an `on-joined` callback's thread is the
   world's): what it needs, its closure carries."
  [f]
  (.execute executor ^Runnable f)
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
