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
   task can own: bookkeeping after a join and the I/O pumps of processes.
   `stall-bounded` keeps a stream's stall bound as an owned timer task (K5)."
  (:require [org.replikativ.spindel.core :as spindel]))

(defmacro blocking
  "Run `body` off the world as the `offload` effect of the enclosing task or
   computation, with the caller's dynamic bindings, and return its value
   (rethrowing its exception). Lexical inside the body (it is an effect, like
   `spindel/await`)."
  [& body]
  `(spindel/offload (bound-fn* (fn [] ~@body))))

(def ^:private ^:dynamic *cancel-scope*
  "The hooks of the `cancellable` work running on this thread."
  nil)

(defn cancellable*
  "The op of `cancellable`: runs `f` on the world's executor as an `await-op`
   start and settles with its value. On cancel the hooks registered with
   `on-cancel!` run, then the op's thread is interrupted (only while `f`
   runs): what a hook records is visible to the code the interrupt unwinds.
   The op settles, and the task joins, once `f` has returned (K3)."
  [f]
  (fn [resolve reject]
    (let [t (Thread/currentThread)
          gate (Object.)
          live (volatile! true)
          scope {:gate gate :cancelled (volatile! false) :hooks (volatile! [])}]
      (spindel/on-cancel! (fn []
                            (let [hooks (locking gate
                                          (vreset! (:cancelled scope) true)
                                          (let [hs @(:hooks scope)] (vreset! (:hooks scope) []) hs))]
                              (doseq [h hooks] (h))
                              (locking gate (when @live (.interrupt t))))))
      (try (resolve (binding [*cancel-scope* scope] (f)))
           (catch Throwable e (reject e))
           (finally
             (locking gate (vreset! live false))
             ;; an interrupt that raced the end must not reach the next job
             ;; of this executor thread
             (Thread/interrupted))))))

(defmacro cancellable
  "Run `body` as host work of the enclosing task through `spindel/await-op` and
   return its value: like `blocking`, but code inside it can register what
   stops it on cancel (`on-cancel!`: close a stream, kill a subprocess), for
   host work an interrupt does not reach (K4). Lexical inside the body."
  [& body]
  `(spindel/await-op (cancellable* (fn [] ~@body))))

(defn on-cancel!
  "Inside `cancellable` host work: run `(f)` once if that work is cancelled
   (at once if it already is), before its join. Elsewhere a no-op. Returns
   nil."
  [f]
  (if-let [{:keys [gate cancelled hooks]} *cancel-scope*]
    (when (locking gate (or @cancelled (do (vswap! hooks conj f) false)))
      (f))
    (when (spindel/can-register-cancel-hook?) (spindel/on-cancel! f)))
  nil)

(defmacro uninterrupted
  "Run `body` as host work of the enclosing task through `spindel/await-op` and
   return its value, like `cancellable`, but a cancel does not interrupt it:
   the task joins once the work has finished. For host work that must not be
   cut short (a store sweep). Lexical inside the body."
  [& body]
  `(spindel/await-op (fn [resolve# reject#]
                       (try (resolve# (do ~@body))
                            (catch Throwable e# (reject# e#))))))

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
  (spindel/on-joined h #(settle! f)))

;; ---------------------------------------------------------------------------
;; Stall bounds (spec-v2 K5): a stream that sends nothing for its bound stalls
;; the work reading it. The bound is kept by an owned timer task racing the
;; work inside the provider call's task; on a stall the work is the loser, is
;; cancelled, and its `on-cancel!` closes the stream.

(deftype Watch [^java.util.concurrent.atomic.AtomicLong last
                ^java.util.concurrent.atomic.AtomicReference arm])

(def ^:dynamic *watch*
  "The stall watch of the enclosing `stall-bounded` work, or nil."
  nil)

(defn watch
  "A stall watch with no stream armed."
  []
  (->Watch (java.util.concurrent.atomic.AtomicLong. 0)
           (java.util.concurrent.atomic.AtomicReference. nil)))

(defn watch-stream!
  "Inside `stall-bounded` work: arm the stall bound of a stream this work
   reads. From now on `:stall-ms` without `progress!` stalls the work (it is
   cancelled; its `on-cancel!` closes the stream). Options:
     :stall-ms  the bound (required)
     :data      merged into the stall error's data
     :stop?     a soft stop (steering): while armed, the stall timer polls
                `(stop?)` and once it holds runs `(stop!)`, once
     :stop!
   One stream at a time: arming replaces what was armed. Elsewhere a no-op.
   Returns nil."
  [{:keys [stall-ms] :as arm}]
  (when-let [^Watch w *watch*]
    (.set ^java.util.concurrent.atomic.AtomicLong (.-last w) (System/currentTimeMillis))
    (.set ^java.util.concurrent.atomic.AtomicReference (.-arm w) (assoc arm :stall-ms (long stall-ms))))
  nil)

(defn progress!
  "The armed stream made progress (it sent data)."
  []
  (when-let [^Watch w *watch*]
    (.set ^java.util.concurrent.atomic.AtomicLong (.-last w) (System/currentTimeMillis)))
  nil)

(defn unwatch-stream!
  "The armed stream closed: nothing is watched until the next arm."
  []
  (when-let [^Watch w *watch*]
    (.set ^java.util.concurrent.atomic.AtomicReference (.-arm w) nil))
  nil)

(def ^:private unarmed-poll-ms 1000)
(def ^:private stop-poll-ms 50)

(defn watch-step
  "The stall timer's next step for watch `w` (`stopped`: the arm whose stop
   already ran): `[:sleep ms]`, `[:poll-stop arm]` or `[:stalled arm]`."
  [^Watch w stopped]
  (let [arm (.get ^java.util.concurrent.atomic.AtomicReference (.-arm w))]
    (if (nil? arm)
      [:sleep unarmed-poll-ms]
      (let [left (- (+ (.get ^java.util.concurrent.atomic.AtomicLong (.-last w)) (long (:stall-ms arm)))
                    (System/currentTimeMillis))
            stop? (and (:stop? arm) (not (identical? arm stopped)))]
        (cond
          (<= left 0) [:stalled arm]
          stop? [:poll-stop arm (min left stop-poll-ms)]
          :else [:sleep left])))))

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
     (let [[step x ms] (watch-step w stopped)]
       (cond
         (= :stalled step) (throw (stalled-ex x))
         (= :sleep step) (do (spindel/sleep x) (recur stopped))
         :else (if (blocking ((:stop? x)))
                 (do (blocking ((:stop! x))) (recur x))
                 (do (spindel/sleep ms) (recur stopped))))))))

(defmacro stall-bounded
  "Run `body` as `cancellable` host work of a child task, raced against the
   stall timer of the streams it reads (`watch-stream!`, `progress!`) inside
   the enclosing task (K5). Returns the work's value or rethrows its error.
   When an armed stream sent nothing for its bound, the work is cancelled
   (its `on-cancel!` closes the stream; it joins with the enclosing task) and
   this throws `::stalled` at once. Lexical inside the body."
  [& body]
  ;; the stall reaches the caller as the timer's failure, through the race
  ;; (an effect), not as a throw after it
  `(let [w# (watch)]
     (spindel/await-any [(spindel/task (cancellable (binding [*watch* w#] ~@body)))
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
