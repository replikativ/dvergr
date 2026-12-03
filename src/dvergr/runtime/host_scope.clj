(ns dvergr.runtime.host-scope
  "The engine-free half of the host boundary (spec-v2 K4, K5): what host work
   registers while it runs, without loading the engine.

   - Cancel hooks (`on-cancel!`): inside `dvergr.runtime.host/cancellable`
     work, a hook stops what an interrupt does not reach (close a stream,
     kill a subprocess). Outside such work, inside an engine operation's
     start, the hook goes to the engine: the runtime installs that fallback
     when it loads (`install-engine-hook!`, from `dvergr.runtime.ctx`).
   - Stall watches (`watch-stream!`, `progress!`, `unwatch-stream!`): the
     streams `dvergr.runtime.host/stall-bounded` work reads.
   - The host executor (`executor`, `submit!`, `settle!`, O1a): host work no
     task can own.

   Provider clients (`dvergr.model.*`) call these and load no engine; the
   engine half (`dvergr.runtime.host`) runs the work that binds them."
  (:require [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Cancel hooks

(def ^:private ^:dynamic *cancel-scope*
  "The hooks of the `cancellable` work running on this thread."
  nil)

(defonce ^:private engine-hook
  ;; (fn [f]) registering `f` with the engine operation being started, or a
  ;; no-op elsewhere; installed by the runtime
  (atom nil))

(defn install-engine-hook!
  "Install the runtime's fallback of `on-cancel!` outside `cancellable` work:
   `(register f)` registers `f` with the engine operation being started, if
   any. Returns nil."
  [register]
  (when-not (fn? register)
    (throw (ex-info "The engine cancel hook is a function" {:type ::invalid-hook})))
  (reset! engine-hook register)
  nil)

(defn cancel-scope
  "A fresh cancel scope for one piece of `cancellable` work: `:gate` guards
   `:cancelled` and `:hooks`."
  []
  {:gate (Object.) :cancelled (volatile! false) :hooks (volatile! [])})

(defn call-in-scope
  "Call `(f)` with `scope` as this thread's cancel scope."
  [scope f]
  (binding [*cancel-scope* scope] (f)))

(defn cancelled?
  "Whether the current cancellable host work has received cancellation."
  []
  (boolean (some-> *cancel-scope* :cancelled deref)))

(defn- run-hook
  "Run cancel hook `h`; its failure, logged, or nil. One failing hook never
   keeps the others (or the interrupt after them) from running."
  [h]
  (try (h) nil
       (catch Throwable t
         (tel/log! {:level :warn :id ::cancel-hook-failed :data {:error (ex-message t)}}
                   "A cancel hook failed; the remaining hooks still run")
         t)))

(defn cancel!
  "Mark `scope` cancelled and run the hooks registered so far, once each, in
   registration order; a hook registered later runs at once (`on-cancel!`).
   Each hook runs whatever the others did: returns the failures (a vector
   of Throwables, empty when every hook returned)."
  [{:keys [gate cancelled hooks]}]
  (let [hs (locking gate
             (vreset! cancelled true)
             (let [hs @hooks] (vreset! hooks []) hs))]
    (into [] (keep run-hook) hs)))

(defn on-cancel!
  "Inside `cancellable` host work: run `(f)` once if that work is cancelled
   (at once if it already is), before its join. Inside an engine operation's
   start: the engine's cancel hook (installed by the runtime). Elsewhere a
   no-op. Returns nil.

   The engine's hook is installed by `dvergr.runtime.ctx`, which
   `dvergr.runtime.host` loads; every engine operation Dvergr starts
   (`spindel/await-op`) is started there, so wherever an engine start can
   take a hook it is installed. Without the engine loaded (a provider client
   on its own) there is no engine start, and the fallback is the no-op."
  [f]
  (if-let [{:keys [gate cancelled hooks]} *cancel-scope*]
    (when (locking gate (or @cancelled (do (vswap! hooks conj f) false)))
      (when-let [t (run-hook f)] (throw t)))
    (when-let [register @engine-hook] (register f)))
  nil)

;; ---------------------------------------------------------------------------
;; Stall watches (spec-v2 K5): a stream that sends nothing for its bound
;; stalls the work reading it.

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
