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

   The host executor (`host-scope`: `executor`, `submit!`, `settle!`, O1a) runs
   host work no task can own: bookkeeping after a join and the I/O pumps of
   processes; `after-join!` hands it work once a task joined.
   `stall-bounded` keeps a stream's stall bound as an owned timer task (K5).

   What the work registers while it runs (cancel hooks, stall watches) is the
   engine-free `dvergr.runtime.host-scope`, so provider clients call it
   without loading the engine. Requiring `dvergr.runtime.ctx` installs its
   engine fallback wherever these macros run."
  (:require [dvergr.runtime.ctx]
            [dvergr.runtime.host-scope :as host-scope]
            [org.replikativ.spindel.core :as spindel]))

(defmacro blocking
  "Run `body` off the world as the `offload` effect of the enclosing task or
   computation, with the caller's dynamic bindings, and return its value
   (rethrowing its exception). Lexical inside the body (it is an effect, like
   `spindel/await`)."
  [& body]
  `(spindel/offload (bound-fn* (fn [] ~@body))))

(defn cancellable*
  "The op of `cancellable`: runs `f` on the world's executor as an `await-op`
   start and settles with its value. On cancel the hooks registered with
   `host-scope/on-cancel!` run, each whatever the others did (a failing one
   is logged), then the op's thread is interrupted (only while `f` runs),
   also when a hook failed: what a hook records is visible to the code the
   interrupt unwinds. The op settles, and the task joins, once `f` has
   returned (K3)."
  [f]
  (fn [resolve reject]
    (let [t (Thread/currentThread)
          live (volatile! true)
          {:keys [gate] :as scope} (host-scope/cancel-scope)]
      (spindel/on-cancel! (fn []
                            (try (host-scope/cancel! scope)
                                 (finally
                                   (locking gate (when @live (.interrupt t)))))))
      (try (resolve (host-scope/call-in-scope scope f))
           (catch Throwable e (reject e))
           (finally
             (locking gate (vreset! live false))
             ;; an interrupt that raced the end must not reach the next job
             ;; of this executor thread
             (Thread/interrupted))))))

(defmacro cancellable
  "Run `body` as host work of the enclosing task through `spindel/await-op` and
   return its value: like `blocking`, but code inside it can register what
   stops it on cancel (`host-scope/on-cancel!`: close a stream, kill a
   subprocess), for host work an interrupt does not reach (K4). Lexical
   inside the body."
  [& body]
  `(spindel/await-op (cancellable* (fn [] ~@body))))

(defmacro uninterrupted
  "Run `body` as host work of the enclosing task through `spindel/await-op` and
   return its value, like `cancellable`, but a cancel does not interrupt it:
   the task joins once the work has finished. For host work that must not be
   cut short (a store sweep). Lexical inside the body."
  [& body]
  `(spindel/await-op (fn [resolve# reject#]
                       (try (resolve# (do ~@body))
                            (catch Throwable e# (reject# e#))))))

(defn after-join!
  "Call `(f)` on the host once task `h` has joined (K3: it and everything it
   ran have stopped), off the world's processing thread. Returns a fn that
   withdraws it."
  [h f]
  (spindel/on-joined h #(host-scope/settle! f)))

;; ---------------------------------------------------------------------------
;; Stall bounds (spec-v2 K5): a stream that sends nothing for its bound stalls
;; the work reading it. The bound is kept by an owned timer task racing the
;; work inside the provider call's task; on a stall the work is the loser, is
;; cancelled, and its `host-scope/on-cancel!` closes the stream.

(defn stalled-ex
  "The error of work that stalled under `arm`."
  [arm]
  (ex-info (str "timed out: no data for " (:stall-ms arm) " ms")
           (merge {:type ::stalled :stall-ms (:stall-ms arm)} (:data arm))))

(defn stall-timer
  "The owned timer task of `stall-bounded` (call it in a body): it fails with
   `::stalled` when the armed stream of `w` stalled, and runs the arm's soft
   stop when its `:stop?` holds. It never ends otherwise."
  [w]
  (spindel/task
   (loop [stopped nil]
     (let [[step x ms] (host-scope/watch-step w stopped)]
       (cond
         (= :stalled step) (throw (stalled-ex x))
         (= :sleep step) (do (spindel/sleep x) (recur stopped))
         :else (if (blocking ((:stop? x)))
                 (do (blocking ((:stop! x))) (recur x))
                 (do (spindel/sleep ms) (recur stopped))))))))

(defmacro stall-bounded
  "Run `body` as `cancellable` host work of a child task, raced against the
   stall timer of the streams it reads (`host-scope/watch-stream!`,
   `host-scope/progress!`) inside the enclosing task (K5). Returns the work's
   value or rethrows its error. When an armed stream sent nothing for its
   bound, the work is cancelled (its `host-scope/on-cancel!` closes the
   stream; it joins with the enclosing task) and this throws `::stalled` at
   once. Lexical inside the body."
  [& body]
  ;; the stall reaches the caller as the timer's failure, through the race
  ;; (an effect), not as a throw after it
  `(let [w# (host-scope/watch)]
     (spindel/await-any [(spindel/task (cancellable (binding [host-scope/*watch* w#] ~@body)))
                         (stall-timer w#)])))

(defn refuse-in-body!
  "Throw `::requires-host` when called inside a body: `operation` is host
   only (it spawns or joins work, or blocks)."
  [operation data]
  (when (spindel/in-run?)
    (throw (ex-info (str operation " is a host operation: it cannot run inside a body")
                    (merge {:type ::requires-host :operation operation} data)))))

(defn host-only
  "`f`, refusing (`refuse-in-body!`) when called inside a body: for sandbox
   capabilities that block on outside I/O (a model call, an HTTP request, a
   process), which would hold the world for their duration (port step 6c,
   Q-6c-6). Keeps `f`'s metadata."
  [operation f]
  (with-meta (fn [& args] (refuse-in-body! operation {}) (apply f args)) (meta f)))
