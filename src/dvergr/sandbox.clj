(ns dvergr.sandbox
  "The SCI sandbox behind `clojure_eval`: one SCI context per session, forked
   from a locked-down base, with the agent namespaces (`setup-agent-namespaces!`)
   bound to the room's Spindel context, so files, databases and Runs fork and
   merge with the room. Also holds the agent-facing text that teaches it: the
   system-prompt pointer and the `(sandbox/overview)`/`(sandbox/doc …)` guide."
  (:require [clojure.walk :as walk]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.sandbox.ns.malli :as ns-malli]
            [sci.core :as sci]
            [sci.ctx-store :as sci-ctx-store]
            [org.replikativ.spindel.sci :as spindel-sci]
            [org.replikativ.spindel.host :as spindel-host]
            [replikativ.logging :as log]
            [dvergr.sandbox.interpreters :as interpreters]
            [sci.impl.utils :refer [clojure-core-ns]]
            [clojure.string :as str]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.sci.clojure-test :as sci-test]
            [dvergr.sci.fork :as sci-fork]
            [dvergr.sandbox.ns.intake :as ns-intake]
            [dvergr.sandbox.ns.code :as ns-code]
            [dvergr.sandbox.ns.codec :as ns-codec]
            [dvergr.sandbox.ns.dev :as ns-dev]
            [dvergr.sandbox.ns.data :as ns-data]
            [dvergr.sandbox.ns.kb :as ns-kb]
            [dvergr.sandbox.ns.room :as ns-room]
            [dvergr.sandbox.ns.mail :as ns-mail]
            [dvergr.sandbox.ns.doc :as ns-doc]
            [dvergr.sandbox.ns.datahike :as ns-datahike]
            [dvergr.sandbox.workspace :as workspace]
            [dvergr.sandbox.retired :as retired]
            [dvergr.sandbox.ns.agent :as ns-agent]
            [dvergr.sandbox.ns.io :as ns-io]
            [dvergr.authority :as authority]
            [dvergr.effects :as effects]
            [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.runtime.allocation :as allocation]
            [dvergr.runtime.memory :as memory]
            [dvergr.runtime.bounded-output :as output]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.system.db :as sdb]
            [dvergr.room.registry :as rreg]
            [dvergr.substrate.config :as cfg]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.system.rooms :as sys-rooms]))

;; ---------------------------------------------------------------------------
;; Consumer namespace-injector registry
;;
;; dvergr is a generic agent harness — it must not depend on any domain kernel.
;; A consumer (e.g. an accounting kernel) registers an injector fn here at
;; startup; the sandbox setup runs every registered injector so its surface is
;; available in `clojure_eval`, WITHOUT dvergr knowing what it is. Each injector
;; is `(fn [sci-ctx opts])`; opts also carries a fork-safe `:world-binding`
;; resolver for host closures that can survive an interpreter fork.
;; ---------------------------------------------------------------------------

(defonce ^:private ns-injectors* (atom []))

(defn register-ns-injector!
  "Register an SCI namespace-injector `f` — `(fn [sci-ctx opts])`, opts =
   {:room-id :room-conn :kb-conn :world-binding} (`:room-conn` a connection or a delay of
   one: `force` it; a fork's store branches when first used) — run for every agent sandbox after the
   built-in surface. Lets a consumer expose extra namespaces (a domain kernel)
   in `clojure_eval` without dvergr depending on it. A host closure which may
   survive a fork MUST call the zero-argument `:world-binding` resolver rather
   than capture a room id or raw resource. Idempotent per identical fn.
   Returns `f`."
  [f]
  (swap! ns-injectors* (fn [v] (if (some #{f} v) v (conj v f))))
  f)

(defn unregister-ns-injector! [f] (swap! ns-injectors* (fn [v] (vec (remove #{f} v)))) nil)

(defn registered-ns-injectors [] @ns-injectors*)

;; ---------------------------------------------------------------------------
;; Base Context Creation
;; ---------------------------------------------------------------------------

(def ^:private base-classes
  "Java classes exposed in all SCI contexts (base and spindel-backed)."
  {'Math Math
   'String String
   'Integer Integer
   'Long Long
   'Double Double
   'Boolean Boolean
   ;; Bare exception class names so idiomatic `(catch Throwable t …)` / `(catch
   ;; Error e …)` work — SCI provides bare Exception/RuntimeException by default
   ;; but NOT Throwable/Error, which agents reach for to catch broadly.
   'Throwable Throwable
   'Error Error
   'java.lang.Throwable Throwable
   'java.lang.Exception Exception
   'java.lang.AssertionError AssertionError
   'java.lang.Error Error
   'clojure.lang.ExceptionInfo clojure.lang.ExceptionInfo
   'java.time.Instant java.time.Instant
   'java.time.LocalDate java.time.LocalDate
   'java.time.LocalDateTime java.time.LocalDateTime
   'java.time.ZonedDateTime java.time.ZonedDateTime
   'java.time.ZoneOffset java.time.ZoneOffset
   'java.time.Duration java.time.Duration
   'java.time.format.DateTimeFormatter java.time.format.DateTimeFormatter
   'java.time.temporal.ChronoUnit java.time.temporal.ChronoUnit
   'java.util.UUID java.util.UUID
   'java.util.regex.Pattern
   {:class java.util.regex.Pattern
    :closed true
    :static-methods {'quote true 'compile true}
    :instance-methods (zipmap '[pattern split toString equals hashCode] (repeat true))}
   ;; Keep URI data operations, but never produce URL objects: their ordinary
   ;; hash/equality methods can resolve DNS even without explicit URL interop.
   'java.net.URI
   {:class java.net.URI
    :closed true
    :static-methods {'create true}
    :instance-methods
    (zipmap '[resolve normalize relativize parseServerAuthority
              getScheme getAuthority getRawAuthority getHost getPort
              getUserInfo getRawUserInfo getPath getRawPath getQuery getRawQuery
              getFragment getRawFragment getSchemeSpecificPart getRawSchemeSpecificPart
              isAbsolute isOpaque toString toASCIIString equals hashCode compareTo]
            (repeat true))}
   'java.util.Date java.util.Date
   ;; Seeded randomness for simulations: the same seed gives the same worlds,
   ;; so plans compare on common random numbers and a run can be repeated.
   ;; Draws only: the stream methods (`doubles`, `ints`, …) are left out.
   'java.util.Random
   {:class java.util.Random
    :closed true
    :instance-methods
    (zipmap '[nextInt nextLong nextDouble nextFloat nextBoolean nextGaussian
              nextExponential setSeed toString equals hashCode]
            (repeat true))}
   ;; `split` gives each world, customer or invoice its own stream of one seed.
   'java.util.SplittableRandom
   {:class java.util.SplittableRandom
    :closed true
    :instance-methods
    (zipmap '[nextInt nextLong nextDouble nextBoolean nextGaussian nextExponential
              split toString equals hashCode]
            (repeat true))}})

(defn- interrupted-cause?
  "Whether `error` comes from an interruption of its thread: an
   InterruptedException in its causes, or the resource limits' interrupt
   check (which clears the thread's flag)."
  [error]
  (loop [cause error remaining 8]
    (when (and cause (pos? remaining))
      (or (instance? InterruptedException cause)
          (= :thread-interrupt (:cause (ex-data cause)))
          (recur (.getCause ^Throwable cause) (dec remaining))))))

;; The stop of the evaluation running on this thread: `(stop)` throws when
;; the evaluation must stop (deadline, cancel predicate, an interruption seen
;; before), `(stop kind)` records why. A ThreadLocal, not a dynamic var: B10
;; conveys dynamic bindings into the tasks an evaluation starts, and detached
;; work must not inherit the evaluation's deadline.
(def ^:private ^ThreadLocal evaluation-stop (ThreadLocal.))

(defn- check-stop!
  "Throw when the evaluation on this thread must stop. Only its own code:
   a body's slice the engine runs on this thread (a world turn processed
   inline by a host call of the evaluation, a task's finalizer when it
   cancels one) belongs to that task, not to the evaluation."
  []
  (when-not (spindel/in-run?)
    (when-let [stop (.get evaluation-stop)] (stop))))

(defn- interrupted!
  "The evaluation on this thread saw an interruption (`t`, the exception that
   reports it): it stays stopped, also when its code catches the exception
   and goes on."
  [t]
  (when-not (spindel/in-run?)
    (when-let [stop (.get evaluation-stop)] (stop :interrupted t))))

(def ^:private wait-slice-ms 50)

(defn- host-wait
  "Wait on this host thread for handle `h` (`spindel/value`), in slices that
   re-check the evaluation's stop. With `timeout-ms`, returns `timeout-val`
   when it passes. When the evaluation stops (deadline, cancel) or the
   thread is interrupted, a task `h` names is cancelled before this throws:
   the work an evaluation awaited stops with it."
  [h timeout-ms timeout-val]
  (when (spindel/in-run?)
    (throw (ex-info "A blocking deref inside a body (B7): use await" {:type ::deref-in-body})))
  (let [p (promise)
        unawait (spindel/value-async h (fn [v err?] (deliver p [v err?])))
        until (when timeout-ms (+ (System/nanoTime) (* 1000000 (long timeout-ms))))]
    (try
      (loop []
        (check-stop!)
        (let [left (if until (quot (- until (System/nanoTime)) 1000000) wait-slice-ms)
              r (if (pos? left) (deref p (min left wait-slice-ms) ::pending) ::timeout)]
          (cond
            (identical? ::timeout r) (do (unawait) timeout-val)
            (identical? ::pending r) (recur)
            :else (let [[v err?] r] (if err? (throw v) v)))))
      (catch Throwable t
        (when (instance? InterruptedException t) (interrupted! t))
        (when-not (realized? p)
          (unawait)
          (try (spindel/cancel-task! h) (catch Throwable _ nil)))
        (throw t)))))

(defn- sandbox-deref
  "`clojure.core/deref` for the sandbox. A handle (`@(task …)`, a
   deferred, a signal) is a host wait (`spindel/value`); a task it waits for is
   cancelled when the evaluation stops or is interrupted, so the computation
   stops with the evaluation, not only its thread. Inside a body a blocking
   deref is refused (B7: use `await`)."
  ([x] (if (spindel/handle? x) (host-wait x nil nil) (deref x)))
  ([x timeout-ms timeout-val]
   (if (spindel/handle? x) (host-wait x timeout-ms timeout-val) (deref x timeout-ms timeout-val))))

(defn- regex-result-snapshot
  "Snapshot matches from one finite input; never export a native Matcher cursor."
  [pattern text]
  (some-> (re-seq pattern text) vec seq))

(defn- core-extras
  "clojure.core 1.11/1.12 additions SCI's default set lacks. Copied from the REAL
   vars (docs + arglists intact) via `sci/copy-var` — the babashka approach (see
   `babashka.impl.clojure.core/core-extras`) — so the sandbox's clojure.core is
   reasonably complete, not a hand-rolled subset. Merged into BOTH the base ctx and
   the spindel-backed agent ctx (the spindel SCI starts fresh, so it needs these
   re-merged like the classes + clojure.test runners). Host is Clojure 1.12, so all
   these resolve. Each interpreter gets fresh Var handles: retiring one world
   must not poison the next interpreter through process-global imported Vars."
  []
  {'random-uuid    (sci/copy-var random-uuid clojure-core-ns)
   'parse-uuid     (sci/copy-var parse-uuid clojure-core-ns)
   'parse-long     (sci/copy-var parse-long clojure-core-ns)
   'parse-double   (sci/copy-var parse-double clojure-core-ns)
   'parse-boolean  (sci/copy-var parse-boolean clojure-core-ns)
   'update-vals    (sci/copy-var update-vals clojure-core-ns)
   'update-keys    (sci/copy-var update-keys clojure-core-ns)
   'abs            (sci/copy-var abs clojure-core-ns)
   'NaN?           (sci/copy-var NaN? clojure-core-ns)
   'infinite?      (sci/copy-var infinite? clojure-core-ns)
   'iteration      (sci/copy-var iteration clojure-core-ns)
   'splitv-at      (sci/copy-var splitv-at clojure-core-ns)
   'partitionv     (sci/copy-var partitionv clojure-core-ns)
   'partitionv-all (sci/copy-var partitionv-all clojure-core-ns)
   're-seq         (sci/new-var 're-seq regex-result-snapshot
                                (assoc (select-keys (meta #'clojure.core/re-seq) [:doc :arglists])
                                       :ns clojure-core-ns))
   'tap>           (sci/copy-var tap> clojure-core-ns)
   ;; add-tap/remove-tap are withheld: the tap set is JVM-global, so a sandbox
   ;; fn registered there would see every other sandbox's (and the host's) taps.
   'Throwable->map (sci/copy-var Throwable->map clojure-core-ns)
   'deref          (sci/new-var 'deref sandbox-deref
                                (assoc (select-keys (meta #'clojure.core/deref) [:doc :arglists])
                                       :ns clojure-core-ns))})

;; ---------------------------------------------------------------------------
;; Resource Limits
;; ---------------------------------------------------------------------------

(defn call-with-allocation-scope
  "Run direct SCI work in a fresh HOST allocation scope on its actual thread.
   eval-code already provides this, including realization.
   Raw SCI embedders should use this around each top-level evaluation."
  [f]
  (allocation/call-with-scope f))

(defn make-resource-limits
  "Return SCI's interruption/memory callback. It stops an evaluation whose
   room keeps more heap than it may (`dvergr.runtime.memory`).

   `:max-bytes` also bounds what one evaluation allocates in all, garbage
   included; the default is no such bound. Owned evaluator entries start fresh
   observations on their actual threads; callbacks carry only policy across
   interpreter forks. Unscoped raw embedding keeps a conservative cumulative
   fallback per physical thread, not per eval call. Custom callbacks and
   explicit nil in create-base-ctx retain their existing behavior."
  [& {:keys [max-bytes]}]
  (let [limits (allocation/interrupt-policy max-bytes)]
    (fn []
      (if (spindel/in-run?)
        ;; a run's slice, maybe another task's running inline on this
        ;; thread: the thread's state (its interrupt flag, allocation scope,
        ;; the evaluation's stop) is not its; the slice budget and the memory
        ;; of the slice's own room apply (`charge-slice`)
        (do (spindel-sci/check-budget!)
            (memory/check!))
        (do
          (memory/check!)
          (try (limits)
               (catch clojure.lang.ExceptionInfo e
                 ;; it cleared the thread's flag: the evaluation stays stopped
                 (when (= :thread-interrupt (:cause (ex-data e))) (interrupted! e))
                 (throw e)))
          ;; the deadline/cancellation of the evaluation on this thread
          (check-stop!))))))

;; ---------------------------------------------------------------------------
;; IO Audit Log + Policies
;; ---------------------------------------------------------------------------

(defn make-audit-log
  "Return a fresh receipt sink (`dvergr.effects/make-sink`): the effects a
   sandbox performed, newest last."
  []
  (effects/make-sink))

(defn create-base-ctx
  "Create base SCI context with safe Clojure core and exposed tool functions.

   This context is created once and forked for each session. It provides:
   - Safe subset of clojure.core
   - Standard Clojure namespaces (clojure.string, clojure.set, clojure.walk, clojure.edn)
   - Basic Java classes (Math, String, numeric wrappers, exception types, java.time, UUID,
     seeded Random and SplittableRandom)
   - Denies dangerous operations (eval, load-file, load-string)
   - Cooperative interruption and the room's memory limit

   Options:
     :resource-limits - result of (make-resource-limits ...) or nil to disable.
                        Defaults to (make-resource-limits) with standard bounds.
     :load-fn         - how `require` finds source (default: the workspace's;
                        `(constantly nil)` for an interpreter with no load path)."
  [& {:keys [resource-limits load-fn]
      :or   {resource-limits (make-resource-limits)
             load-fn workspace/load-fn}}]
  ;; SCI includes most of clojure.core and standard namespaces by default.
  ;; clojure.string, clojure.set, clojure.walk, clojure.edn are built-in.
  ;; Agents must use standard (require ...) forms - no magic aliases.
  (let [ctx
        (sci/init
         {;; Allow access to safe Java classes
           ;; NOTE: System is NOT exposed — it allows System/exit, System/getenv (leaks secrets)
           ;; System/currentTimeMillis is available via (inst-ms (java.util.Date.))
          :classes base-classes

           ;; Deny dangerous operations. `require`/`load-string` stay allowed —
           ;; with the workspace `:load-fn` below they resolve agent code from the
           ;; sandbox's workspace dir only, and loaded source still resolves classes
           ;; solely from `base-classes` (the JVM-escape barrier), so it can't widen
           ;; reach. `eval`/`load-file` (arbitrary host path) remain denied.
          :deny '[eval load-file
                  clojure.core/eval
                  clojure.core/load-file]

           ;; Resolve `(require '[ns] :reload)` against the agent's workspace repo,
           ;; path-clamped (dvergr.sandbox.workspace). nil → not found → SCI throws.
          :load-fn load-fn

           ;; Clojure 1.11 core additions SCI's clojure.core lacks — agents reach for
           ;; `(random-uuid)`/`(parse-long …)` constantly, so provide equivalents
           ;; (pure, drop-in) rather than have them error with "Unable to resolve".
          :namespaces {'clojure.core (core-extras)}

           ;; Features (for reader conditionals if needed)
          :features #{:clj}

           ;; interrupt-fn fires at the start of every user-defined fn body evaluation —
           ;; catches infinite loops and deep recursion without OS-level involvement.
          :interrupt-fn resource-limits})]
    ;; clojure.test is always available — agents write tests via clojure_eval
    ;; and run them with (clojure.test/run-tests) inside SCI, fully isolated.
    ;; Use ctx-aware-test-namespace so run-tests can find vars via the real SCI ctx.
    (sci/merge-opts ctx {:namespaces {'clojure.test (sci-test/ctx-aware-test-namespace ctx)}
                         :fork-fns sci-test/clojure-test-fork-fns})
    ctx))

(def ^:private base-context
  "Shared base context - DO NOT MUTATE. Fork this for each session."
  (delay (create-base-ctx)))

;; ---------------------------------------------------------------------------
;; Spindel SCI Context (Full FRP)
;; ---------------------------------------------------------------------------

(def ^:dynamic *slice-budget-ms*
  "The hard elapsed-time budget of one adapter activation of an agent task's
   SCI code (spindel.sci `:slice-budget-ms`, spec Z#80), read when an interpreter
   is created. It bounds how long effect-free SCI code holds its world: an
   activation past it is aborted, its finalizers may be skipped, and its run
   fails with `::spindel-sci/budget-exceeded`. 10 s: legitimate interpreted loops
   of 20–30 M iterations took over 1 s in the probes, so 10 s leaves about
   10× headroom, and it stays well below the evaluation timeout. Long
   compute belongs in `offload` or in loops with effects."
  10000)

(defn- slice-abandoned!
  "spindel.sci `:on-abandon`: an activation was hard-aborted past its budget."
  [{:keys [run-id regions budget-ms]}]
  (log/warn ::slice-abandoned "An agent task's SCI code ran past its slice budget and was aborted; finalizers of its open regions were skipped" {:run-id run-id :regions-abandoned regions :budget-ms budget-ms}))

(defn- charge-slice
  "spindel.sci `:around`: what an agent task's code allocates counts for the
   room of the world it runs in, on whichever thread that is."
  [world interpreter run]
  (memory/call-charged (:sci.impl/world interpreter) world run))

(defn create-interpreter
  "A fresh agent interpreter: a forkable SCI context (`:runtime-mode
   :forkable`) with dvergr's base classes, core shims, denials, the workspace
   `:load-fn`, the resource limits (which also stop an evaluation at its
   deadline or cancellation) and Spindel's body surface
   (`org.replikativ.spindel.sci`: `task`, `spin`, `await`, … in
   `org.replikativ.spindel.core`; retired spellings are rejected with the
   current name, see `dvergr.sandbox.retired`). Its resolver is the
   registry's (`dvergr.sandbox.interpreters`): code resumes in the
   interpreter registered for the world it runs in. Interop stays gated by the
   class allowlist (no `:allow :all`). Agent task code has a hard slice
   budget (`*slice-budget-ms*`). Not registered: see `register-interpreter!`."
  []
  (let [ctx (sci/init {:runtime-mode :forkable
                       :fork-fn sci-fork/fork-value
                       :classes base-classes
                       :deny '[eval load-file clojure.core/eval clojure.core/load-file]
                       :load-fn workspace/load-fn
                       :namespaces {'clojure.core (core-extras)}
                       :features #{:clj}
                       :interrupt-fn (make-resource-limits)})
        ctx (spindel-sci/install! ctx {:slice-budget-ms *slice-budget-ms*
                                       :on-abandon slice-abandoned!
                                       :around charge-slice})]
    (spindel-sci/set-resolver! ctx (interpreters/resolver (interpreters/key-of ctx)))
    (sci/merge-opts ctx {:namespaces {'clojure.test (sci-test/ctx-aware-test-namespace ctx)}
                         :fork-fns sci-test/clojure-test-fork-fns})
    ctx))

(defn register-interpreter!
  "A fresh interpreter (`create-interpreter`) registered for world `w` as a
   working context's heap (`:copy`: a managed fork copies it). Returns its
   registry key, the stable ref a ChatContext keeps."
  [w]
  (interpreters/key-of (interpreters/register! (create-interpreter) w {:policy :copy})))

(defn sci-context-in
  "The interpreter of key `ref` registered for exactly world `w`, else nil."
  [w ref]
  (interpreters/own ref w))

(defn release-interpreter!
  "Retire the interpreter of key `ref` registered for world `w` (if any).

   This releases only the process-local interpreter. It is deliberately
   separate from closing durable room resources."
  [w ref]
  (when ref (interpreters/release! ref w))
  nil)

;; ---------------------------------------------------------------------------
;; Session Context Management
;; ---------------------------------------------------------------------------

(defn fork-for-session
  "Fork base context for a new session. Returns isolated SCI context.

   Each session gets its own isolated context where:
   - (def x 1) persists within the session
   - Changes don't affect other sessions
   - clojure.test run-tests/test-ns enumerate vars in THIS forked ctx

   With a world, returns a fresh agent interpreter (`create-interpreter`)
   registered for it (Spindel bodies; retired when the world completes).
   It is private to that world: a managed fork (a `:ctx` Room fork, a Run)
   refuses its code, unless `{:share-into-forks? true}` (the world needs a
   dvergr token) lets managed descendants share it (port step 6d)."
  ([] (fork-for-session nil))
  ([world] (fork-for-session world {}))
  ([world {:keys [share-into-forks?]}]
   (if world
     (interpreters/register! (create-interpreter) world
                             {:policy (if share-into-forks? :share :private)})
     (let [forked (sci/fork @base-context)]
       ;; Re-bind high-level test runners to close over the forked ctx, not the base.
       ;; Without this, run-tests would look up vars in the base context and find none.
       (sci/merge-opts forked {:namespaces {'clojure.test (sci-test/ctx-aware-test-namespace forked)}
                               :fork-fns sci-test/clojure-test-fork-fns})
       forked))))

;; ---------------------------------------------------------------------------
;; Evaluation
;; ---------------------------------------------------------------------------

(defn- metered
  "Run `f` (an eval, on the thread that evaluates) and add `:meter {:cpu-ms
   :wall-ms}` to its result: eval time as a recorded resource (doc/effects.md),
   not charged."
  [f]
  (let [mx (java.lang.management.ManagementFactory/getThreadMXBean)
        cpu0 (.getCurrentThreadCpuTime mx)
        t0 (System/nanoTime)
        r (f)]
    (cond-> r
      (map? r) (assoc :meter {:cpu-ms (quot (- (.getCurrentThreadCpuTime mx) cpu0) 1000000)
                              :wall-ms (quot (- (System/nanoTime) t0) 1000000)}))))

(defn print-value
  "Print a result inside its owned interpreter scope, bounding captured text
   while printing. The caller still controls print-length/level and realization."
  ([value] (print-value value 65536))
  ([value limit]
   (let [{:keys [writer snapshot]} (output/create limit)]
     (binding [*out* writer] (pr value))
     (snapshot))))

(defn call-charged
  "Run `f`, which evaluates in `interpreter` on this thread, and charge what it
   allocates to the room of `world` (`dvergr.runtime.memory`)."
  [interpreter world f]
  (memory/call-charged (:sci.impl/world interpreter) world #(call-with-allocation-scope f)))

(defn- eval-value! [sci-ctx world code stdout stderr realize? output-limit]
  (call-charged
   sci-ctx world
   (fn []
     (sci-ctx-store/with-ctx sci-ctx
       (sci/binding [sci/out stdout sci/err stderr]
         (let [value (do (retired/check! code) (sci/eval-string* sci-ctx code))
               printed (when realize? (print-value value output-limit))]
           (cond-> {:value (if realize? (:text printed) value) :success true}
             (:truncated? printed) (assoc :value-truncated? true))))))))

(defn- captured-output [stdout stderr result]
  (let [out ((:snapshot stdout)) err ((:snapshot stderr))]
    (cond-> (assoc result :stdout (:text out) :stderr (:text err))
      (:truncated? out) (assoc :stdout-truncated? true)
      (:truncated? err) (assoc :stderr-truncated? true))))

(defn- evaluation-error [error]
  {:success false
   :error {:message (.getMessage ^Throwable error) :type (str (class error))
           :data (when (instance? clojure.lang.ExceptionInfo error) (ex-data error))
           :stacktrace (when (instance? Exception error) (sci/stacktrace error))}})

(defn- stop-result
  "The result of an evaluation stopped by `kind` (:timeout, :cancelled or
   :released, its world released)."
  [kind timeout-ms entered?]
  {:success false :partial? entered?
   :error {:type (case kind :timeout "TimeoutException" "CancellationException")
           :message (case kind
                      :timeout (str "Timed out after " timeout-ms "ms")
                      :released "Evaluation was cancelled: its world was released"
                      "Evaluation was cancelled")
           :data {:cause kind :timeout-ms timeout-ms}}})

(defn- release-watcher!
  "A task of world `w` that waits forever: it joins only when cancelled, by
   the world's release or by `stop-watching!` at the evaluation's end. Its
   join calls `(on-join)`, which acts only while the evaluation runs.

   Its registration is acknowledged: the watcher and its join callback are
   made in one host item of `w`, and the caller waits for that item. Under
   `spindel/without-inline-turns` a creation the caller only queued could be
   refused at item time by a release queued ahead of it, leaving an unbound
   handle whose join never comes; here a release that came first refuses the
   item itself (`::released`), which the caller treats as the release."
  [w on-join own-watcher!]
  (spindel/host-call!
   w
   (fn []
     (let [never (spindel/with-world w (spindel/deferred))
           t (spindel/with-world w (spindel/task (spindel/await never)))]
       (try
         (spindel/on-joined t on-join)
         (finally (own-watcher! t)))))))

(defn- stop-watching! [watcher]
  (when watcher
    (try (spindel/cancel-task! watcher) (catch Throwable _ nil))))

(declare eval-code*)

(defn eval-code
  "Evaluate `code` in interpreter `sci-ctx`, inline on the calling thread:
   the host work of the caller's task (K4), so cancelling that task interrupts
   it and the task joins once the evaluation has exited. Refused inside a
   body (B7).

   `spindel/with-world` selects `:execution-context`, else the world the
   interpreter is registered in, so a `(task …)` the code starts runs there.

   Options: `:timeout-ms` (a deadline: interpreted fn entries and sandbox
   derefs check it, and an owned timer task interrupts a blocking host call),
   `:cancel?` (polled at the same points), `:caller-cancelled?` (whether the
   caller's task was cancelled: an interruption pending when the evaluation
   ends that merged with the deadline timer's is the caller's when it says
   so), `:realize?` (print the value
   inside the interpreter, bounded), `:output-limit` (captured output bound,
   default 64K). A deadline or cancel cancels the task a sandbox deref is
   waiting for. The result is returned once the code has stopped; a stopped
   evaluation answers a TimeoutException/CancellationException map with
   `:partial?` and the output captured so far.

   The evaluation runs no inline turns (`spindel/without-inline-turns`, spec H2,
   Z#79): its host operations are handed to their world's drainer, so no
   other task's slice runs on its thread with its interrupt, allocation scope
   or stop."
  [sci-ctx code & opts]
  (when (spindel/in-run?)
    (throw (ex-info "SCI evaluation is host work: it cannot run inside a body"
                    {:type ::engine-thread})))
  (spindel/without-inline-turns #(apply eval-code* sci-ctx code opts)))

(defonce ^:private document-sessions (atom {}))

(defn- document-key [room party]
  [(:incarnation room) party])

(defn- retire-document-ref! [room key ref]
  (swap! document-sessions
         #(if (= ref (get % key)) (dissoc % key) %))
  (release-interpreter! (:ctx room) ref))

(defn- retire-document-or-retain! [lease key ref on-cleanup-held!]
  (try
    (retire-document-ref! (:room lease) key ref)
    (catch Throwable error
      (let [cleanup (preparation/retain-host-cleanup!
                     lease {ref ref}
                     #(retire-document-ref! (:room lease) key %))]
        (when on-cleanup-held! (on-cleanup-held! (:join! cleanup)))
        (log/warn ::document-cleanup-held {:room (:id (:room lease)) :error (ex-message error)})))))

(defn retire-document-session!
  "Retire the session of this exact Room and party only if `ref` is still
   selected. Host only. Returns true if retirement was selected, else false."
  [room party ref]
  (let [key (document-key room party)]
    (preparation/with-host-operation!
      room {:exclusive-key [::document party]}
      (fn [lease]
        (if (and ref (= ref (get @document-sessions key)))
          (do (retire-document-or-retain! lease key ref nil) true)
          false)))))

(defn eval-document!
  "Evaluate in the exact Room and party's private document session, on the
   calling host worker. A fork gets an independent session. Requires a finite
   positive `:timeout-ms` and `:authorize!` (zero arguments, throws on refusal).
   Optional `:configure!` installs trusted SCI bindings before evaluation.
   Returns the eval-code result with the selected `:session-ref`. An entered
   error, cancellation or partial adapter result retires that ref and sets
   `:session-quarantined?`. `:on-cleanup-held!`, if given, receives the join
   function of any retained cleanup for an outer application owner."
  [room party code {:keys [authorize! configure! timeout-ms on-cleanup-held!] :as opts}]
  (when-not (and (some? party) (fn? authorize!) (pos-int? timeout-ms))
    (throw (ex-info "Document evaluation requires a party, authorization and a finite timeout"
                    {:type ::invalid-document-evaluation})))
  (let [key (document-key room party)
        w (:ctx room)]
    (preparation/with-host-operation!
      room {:exclusive-key [::document party]}
      (fn [lease]
        (authorize!)
        (preparation/with-host-current! lease (constantly nil))
        (let [ref (or (get @document-sessions key)
                      (let [ref (interpreters/key-of (fork-for-session w))]
                        (swap! document-sessions assoc key ref)
                        ref))
              interpreter (sci-context-in w ref)
              cancelled? #(= :cancelled @(:state lease))
              quarantine? (volatile! true)]
          (try
            (when configure! (configure! interpreter))
            (let [result (eval-code interpreter code
                                    (assoc (select-keys opts [:timeout-ms :realize? :output-limit])
                                           :execution-context w :cancel? cancelled?
                                           :caller-cancelled? cancelled?))
                  result (try
                           (preparation/with-host-current! lease (constantly result))
                           (catch clojure.lang.ExceptionInfo e
                             (if (= ::preparation/stale-host-operation (:type (ex-data e)))
                               (merge (select-keys result [:stdout :stderr])
                                      (stop-result :cancelled timeout-ms true))
                               (throw e))))]
              (vreset! quarantine? (or (not (:success result)) (:partial? (:value result))))
              (assoc result :session-ref ref :session-quarantined? (boolean @quarantine?)))
            (finally
              (when @quarantine?
                (retire-document-or-retain! lease key ref on-cleanup-held!)))))))))

(rreg/add-pre-unregister-hook!
 ::document-sessions
 (fn [room]
   (preparation/drain-room! room)
   (let [entries (into {} (for [[[incarnation _ :as key] ref] @document-sessions
                                :when (= (:incarnation room) incarnation)]
                            [key [key ref]]))]
     (when (seq entries)
       (preparation/retain-room-cleanup! room entries
                                         (fn [[key ref]] (retire-document-ref! room key ref)))
       (preparation/drain-room! room)))))

(defn- eval-code*
  [sci-ctx code & {:keys [timeout-ms cancel? caller-cancelled? realize? execution-context output-limit]
                   :or {output-limit 65536}}]
  (let [world (or execution-context (interpreters/world-of sci-ctx))
        stdout (output/create output-limit) stderr (output/create output-limit)
        thread (Thread/currentThread)
        deadline (when timeout-ms (+ (System/nanoTime) (* 1000000 (long timeout-ms))))
        state (Object.)
        reason (volatile! nil)          ; :timeout | :cancelled | :interrupted, the first
        running? (volatile! true)
        watcher (volatile! nil)
        ;; Interrupting host-call! does not retract its queued item. Hand off
        ;; the handle to the evaluation, or cancel it here if cleanup won.
        own-watcher! (fn [task]
                       (when-not (locking state
                                   (when @running?
                                     (vreset! watcher task)))
                         (stop-watching! task)))
        stop! (fn [kind] (locking state
                           (when @running?
                             (when-not @reason (vreset! reason kind))
                             true)))
        polled (volatile! (System/nanoTime))
        ;; the interruptions the evaluation observed (each consumed the
        ;; thread's flag once), by the exception that reported it
        observed (java.util.Collections/newSetFromMap (java.util.IdentityHashMap.))
        observe! (fn [t]
                   (when-not (loop [c t n 8]
                               (when (and c (pos? n))
                                 (or (.contains observed c) (recur (.getCause ^Throwable c) (dec n)))))
                     (.add observed t))
                   (stop! :interrupted))
        stop (fn
               ([kind t] (when (= :interrupted kind) (observe! t)))
               ([]
                (let [now (System/nanoTime)]
                  (cond
                    (and deadline (not (pos? (- deadline now)))) (stop! :timeout)
                   ;; the predicate reads world state: at most every 50 ms
                    (and cancel? (> (- now @polled) 50000000))
                    (do (vreset! polled now) (when (cancel?) (stop! :cancelled)))))
                (when @reason
                  (throw (ex-info "Evaluation stopped" {:type ::stopped :cause @reason})))))
        ;; sticky states, each recorded before its own interrupt: the host
        ;; deadline timer's, the release watcher's; `sent` counts the
        ;; interrupts this evaluation sent its own thread (interrupts coalesce,
        ;; so the caller's interruption is told from ours by counting)
        timed-out? (volatile! false)
        released? (volatile! false)
        sent (volatile! 0)
        ;; stop the evaluation and interrupt a blocking host call, unless it
        ;; is over: the deadline (a host timer, off the world: it fires also
        ;; while the world is busy) or the world's release
        expire! (fn [kind]
                  (locking state
                    (when @running?
                      (case kind :timeout (vreset! timed-out? true) :released (vreset! released? true))
                      (when (nil? @reason)
                        (vreset! reason kind)
                        (vswap! sent inc)
                        (.interrupt thread)))))
        stopped-result #(captured-output stdout stderr (stop-result @reason timeout-ms %))]
    (if (and cancel? (cancel?))
      (do (stop! :cancelled) (stopped-result false))
      (let [timer (when deadline
                    (spindel-host/schedule! (max 0 (inc (quot (- deadline (System/nanoTime)) 1000000)))
                                            #(expire! :timeout)))
            prev (.get evaluation-stop)]
        (try
          (.set evaluation-stop stop)
          (when (and world (not @reason))
            (try
              (release-watcher! world (fn [] (expire! :released)) own-watcher!)
              (catch InterruptedException e (observe! e))
              (catch clojure.lang.ExceptionInfo e
                (if (= ::spindel/released (:type (ex-data e)))
                  (expire! :released)
                  (throw e)))))
          (let [entered? (nil? @reason)
                result (when entered?
                         (captured-output
                          stdout stderr
                          (metered (fn []
                                     (try (spindel/with-world world
                                            (eval-value! sci-ctx world code (:writer stdout) (:writer stderr)
                                                         realize? output-limit))
                                          (catch Throwable error
                                            (when (interrupted-cause? error) (observe! error))
                                            (if @reason {:success false} (evaluation-error error))))))))]
            (case @reason
              nil result
              ;; the caller's task was cancelled: its interruption stays one
              :interrupted (throw (InterruptedException. "Evaluation interrupted"))
              (stopped-result entered?)))
          (finally
            (.set evaluation-stop prev)
            (locking state (vreset! running? false))
            ;; the host calls below run with the interrupt status cleared;
            ;; it is restored unless only our own interrupts set it. Each of
            ;; ours is observed at most once: beyond them, an observed or a
            ;; still pending interruption is the caller's (one arriving before
            ;; ours were observed merges with them; `caller-cancelled?` tells)
            (let [pending? (Thread/interrupted)
                  n (.size observed)
                  k (long @sent)]
              (when timer (spindel-host/unschedule! timer))
              ;; queued (no inline turns): its join finds the evaluation over
              (stop-watching! @watcher)
              (when (or (= :interrupted @reason)
                        (if (pos? k)
                          (or (> n k) (and pending? (>= n k))
                              (and pending? caller-cancelled?
                                   (try (caller-cancelled?) (catch Throwable _ false))))
                          pending?))
                (.interrupt thread)))))))))

;; ---------------------------------------------------------------------------
;; Datahike Integration
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; File Namespace (code persistence)
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Enhanced Filesystem Namespace
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Process Namespace (capability-gated subprocess execution)
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Git Namespace (structured git operations for worktree agents)
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; LLM Namespace (cheap sub-calls)
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; Sandbox self-reflection — what namespaces/fns are available in the SCI ctx
;; ---------------------------------------------------------------------------

(def ^:private hidden-ns-prefixes
  ["clojure" "sci.impl" "sci.lang" "is.simm.partial-cps"
   "org.replikativ.spindel" "hiccup"])

(defn- plumbing-ns?
  "Internal SCI/spindel/host namespaces an agent shouldn't need to see — the
   reactive primitives stay reachable via the friendly `spindel.comb`/
   `spindel.sig`/`sync` aliases, which are NOT hidden. `intake.bash` is hidden
   because the same fns are surfaced under the shorter `bash`."
  [s]
  (or (#{"user" "h" "intake.bash"} s)
      ;; clojure.data.xml is a library WE mount (the hardened parser) — keep it
      ;; visible even though it's clojure-prefixed. clojure.test is kept for a
      ;; different reason: unlike clojure.string, whether a test RUNNER exists
      ;; in a sandbox is not something an agent can assume. Hiding it is why
      ;; agents reached for kaocha (denied by the mirror allowlist) instead of
      ;; the runner they already had.
      (and (not (#{"clojure.data.xml" "clojure.test"} s))
           (some #(str/starts-with? s %) hidden-ns-prefixes))))

(defn- interesting-ns?
  "Keep the INTEGRATED namespaces (dvergr.intake.*, d, dvergr.room, llm, scheduler,
   room, fs, git, bash, …) plus anything the agent defined itself this session;
   drop stock Clojure + SCI/spindel plumbing."
  [ns-sym]
  (not (plumbing-ns? (str ns-sym))))

;; Curated [purpose example] per integrated namespace. The fn LIST stays
;; auto-derived (drift-free); this supplies only the "what is it for + one real
;; call" that the erased fn metadata (raw injected fns carry no :doc/:arglists)
;; can't. Examples are checked against the live fn lists.
;; The borrowed surfaces are the REAL babashka/clojure namespaces (sandboxed) so
;; the model's training transfers; require + alias them as you would in babashka.
(def ^:private ns-guide
  {"babashka.fs" ["filesystem — babashka.fs over the workspace. Paths and file times are strings; `**/` also matches the top folder; copy/move need {:replace-existing true} to overwrite; what cannot work here (which, owner, permissions, links) throws and says what to do instead. Content I/O is slurp/spit."
                  "(require '[babashka.fs :as fs]) (fs/list-dir \"src\")  (fs/glob \".\" \"**/*.clj\")  (slurp \"f.clj\")"]
   "babashka.http-client" ["outbound HTTP (domain-gated). Body is a RAW string — parse it yourself."
                           "(require '[babashka.http-client :as http]) (-> (http/get url) :body (cheshire.core/parse-string true))"]
   "babashka.process" ["shell, muschel-backed + jailed (pipes/builtins/redirects parsed in the string)."
                       "(require '[babashka.process :as p]) (p/shell {:dir \"src\"} \"git log --oneline -5\")  ;=> {:exit :out :err}"]
   "cheshire.core" ["JSON (the real cheshire). parse-string defaults string keys; pass true for keywords."
                    "(cheshire.core/parse-string s true)   (cheshire.core/generate-string m)"]
   "clojure.data.xml" ["XML → {:tag :attrs :content} (our hardened, XXE-safe parser under the standard name)."
                       "(require '[clojure.data.xml :as xml]) (xml/parse-str s)"]
   "datahike.api" ["the REAL datahike API on any conn (q/pull/transact/create-database)."
                   "(require '[datahike.api :as d]) (d/q '[:find ?t :where [?e :entity/title ?t]] @dvergr.room/*kb*)"]
   "dvergr.codec" ["base64 / url / html helpers (dvergr extras — no babashka equivalent)."
                   "(dvergr.codec/base64-encode s)  (dvergr.codec/url-encode s)  (dvergr.codec/strip-tags html)"]
   "dvergr.room" ["YOUR room: *kb*/*room* conns, databases, fork!/merge!, post to other rooms, + queries"
                  "(dvergr.room/kb-search \"datahike\")  (dvergr.room/post! \"research\" {:content \"found a lead\"})"]
   "dvergr.mail" ["YOUR room's attached mailbox: `(dvergr.mail/inbox)` is its conn (fork-aware; nil when none is attached); `*inbox*` is the same live handle (a deref fails while none is attached). Read helpers are seed source."
                  "(require '[dvergr.mail.inbox]) (dvergr.mail.inbox/recent :limit 10)"]
   "dvergr.intake" ["read-only world sources as require-able SOURCE (dvergr/intake/*.clj — read/extend): hn github sec stock rss arxiv wikidata …"
                    "(require '[dvergr.intake.hn]) (dvergr.intake.hn/search-stories \"clojure\")"]
   "llm"      ["cheap one-shot LLM calls (extract/summarize)"
               "(llm/summarize text {:max-tokens 300})"]
   "git"      ["structured git for the workspace (dvergr convenience; or `(babashka.process/shell \"git …\")`)"
               "(git/status)   (git/diff)"]
   "code"     ["what YOUR files define, use and do, with your edits: ask before you change something and after. Clojure in full; other languages, Markdown and Office files by name"
               "(code/uses \"shop.price/total\")   (code/affected {:tests? true})   (code/check)   (code/ask :callers \"shop.price/total\")"]
   "env"      ["read config keys granted to you (not the host environment; a secret comes back as a placeholder that HTTP substitutes at its bound API)"
               "(env/keys)   (env/get \"BRAVE_API_KEY\")"]
   "dvergr.scheduler" ["schedule recurring / one-off work — this IS your calendar. Cadence forms: {:every :day :at \"07:00\"} (daily wall-clock), {:every :hour :n 4} (every 4h — :n multiplies :minute/:hour/:day/:week into an interval), {:every-ms N}, {:at \"ISO\" :once true}. Unknown keys are rejected."
                       "(dvergr.scheduler/create {:agent-id :var :schedule {:every :hour :n 4} :code \"(require 'my.ns)(my.ns/run!)\" :description \"…\"})  (dvergr.scheduler/list)  (dvergr.scheduler/cancel id)"]
   "dvergr.tasks"    ["the shared task ledger — list/accept/complete work items"
                      "(dvergr.tasks/list)   (dvergr.tasks/complete! id \"what was done\")"]
   "dvergr.agent"    ["program specialized agents as immutable rosters; define content-addressed verified environments as portable data; exact programs are {:kind :echo :delay-ms n}, {:kind :scripted :delay-ms n :reply value}, or {:kind :llm ...}, for which the agent also names its :tools; hire! starts a durable Run (at the top level, not inside a task) and returns a handle: @(agent/result h) waits for its result"
                      "a first-result race that cancels the losing Runs: (require '[dvergr.agent :as agent]) (let [team (-> (agent/roster) (agent/make-agent {:id :fast :program {:kind :scripted :delay-ms 10 :reply :fast}}) (agent/make-agent {:id :slow :program {:kind :scripted :delay-ms 5000 :reply :slow}})) a (agent/hire! team :fast {:task :solve}) b (agent/hire! team :slow {:task :solve})] (:run/value @(agent/race-runs a b)))"]
   "spindel.work"    ["room-owned work with latest, serial, busy and bounded parallel policies. A submission ID confirms receipt. Check snapshot for completed, cancelled and dropped counts."
                      "(require '[org.replikativ.spindel.core :refer [task]]) (let [c (spindel.work/latest (fn [x] (task x)))] (spindel.work/submit! c :first) (spindel.work/submit! c :newest) (spindel.work/close! c) @(spindel.work/completion c) (spindel.work/snapshot c))"]
   "dvergr.agents"   ["directory of agents (read-only): who exists / is online"
                      "(dvergr.agents/list)   (dvergr.agents/online? :var)"]
   "dvergr.actors"   ["durable participant identities — register/retire agents or humans and assign skills"
                      "(dvergr.actors/spawn-agent! {:id :scribe :name \"Scribe\" :profile-ref \"scribe.md\" :skills #{:writing} :config {}})"]
   "dvergr.skills"   ["reusable skills you can find + dispatch"
                      "(dvergr.skills/find :research)"]
   "clojure.test"    ["how you test IN here — the real clojure.test, run inside clojure_eval; failures print expected/actual to your stdout. This is the ONLY runner available to you, by design: kaocha/lein/clj are not reachable (handing control to a second runtime would let it read+write outside the sandbox), so requiring kaocha fails and the shell has no `clj`. To exercise code that lives in a FILE, load it — (load-string (slurp \"src/foo.clj\")) — then deftest against it here."
                      "(require '[clojure.test :refer [deftest is]]) (deftest t (is (= 4 (+ 2 2)))) (clojure.test/run-tests)  ;=> {:test 1 :pass 1 :fail 0 …}"]})

(def ^:private guide-order
  ["babashka.fs" "babashka.http-client" "babashka.process" "cheshire.core" "clojure.data.xml"
   "datahike.api" "dvergr.room" "dvergr.mail" "dvergr.intake" "dvergr.codec" "git" "code" "env" "llm"
   "dvergr.scheduler" "dvergr.tasks" "dvergr.agent" "spindel.work" "dvergr.agents" "dvergr.actors" "dvergr.skills"
   "clojure.test"])

(defn ns-overview-data
  "Introspect the SCI ctx's injected namespaces → sorted seq of
   {:ns \"intake.hn\" :fns [\"search\" \"top\"]}. Drift-free: it reflects exactly
   what `setup-agent-namespaces!` injected (plus the agent's own defs), not a
   hand-maintained list."
  [sci-ctx & {:keys [only]}]
  (let [registered (ns-malli/fn-schemas)]
    (->> (:namespaces @(:env sci-ctx))
       ;; An explicitly requested namespace is shown even when the overview
       ;; hides it (e.g. `user`, where the agent's own defs live).
         (filter (fn [[ns-sym _]] (if only (= (str only) (str ns-sym)) (interesting-ns? ns-sym))))
         (keep (fn [[ns-sym vars]]
                 (let [fns  (->> (keys vars) (filter symbol?) (map str) sort vec)
                     ;; Signatures too, not just names. `sci/copy-var` carries a
                     ;; var's :doc and :arglists across (45 core vars already do),
                     ;; but this fn used to take `(keys vars)` and throw the
                     ;; VALUES away — so every one of those docstrings rendered
                     ;; as nothing and an agent had no way to learn an arity
                     ;; except by calling and reading the error. Keeping the
                     ;; values is what makes documenting anything worthwhile.
                       sigs (into (sorted-map)
                                  (keep (fn [[sym v]]
                                          (when (symbol? sym)
                                            (let [m (meta v)
                                                ;; m/=> registrations (world state) or
                                                ;; :malli/schema metadata
                                                  schema (or (get-in registered [ns-sym sym :form])
                                                             (:malli/schema m))]
                                              (when (or (:doc m) (:arglists m) schema)
                                                [(str sym)
                                                 (cond-> {}
                                                   (:arglists m) (assoc :arglists (:arglists m))
                                                   (:doc m) (assoc :doc (first (str/split-lines (str (:doc m)))))
                                                   schema (assoc :schema schema))])))))
                                  vars)]
                   (when (seq fns)
                     (cond-> {:ns (str ns-sym) :fns fns}
                       (seq sigs) (assoc :sigs sigs))))))
         (sort-by :ns)
         vec)))

(defn ns-overview-md
  "A markdown overview of the sandbox: curated Core namespaces (purpose + a real
   call + fn list), the dvergr.intake.* family, everything else, and the agent's own
   defs — so a code-first agent can see WHAT exists and HOW to call it."
  [sci-ctx]
  (let [data    (ns-overview-data sci-ctx)
        by-ns   (into {} (map (juxt :ns identity)) data)
        intake? (fn [n] (str/starts-with? n "intake."))
        guided  (set guide-order)
        others  (->> data
                     (remove (fn [{:keys [ns]}] (or (guided ns) (intake? ns))))
                     (sort-by :ns))
        core-ln (fn [n]
                  (let [[purpose eg] (ns-guide n)]
                    (str "- `" n "` — " purpose "\n"
                         "    e.g. " eg "\n"
                         "    fns: " (str/join " " (:fns (by-ns n))))))]
    (str
     "# clojure_eval sandbox\n\n"
     "Write Clojure that calls these integrated namespaces and compose/transform "
     "in ONE eval — state persists across your evals. Call fns fully-qualified, "
     "no `require` needed: `(ns/fn …)`.\n\n"
     "## Core\n"
     (str/join "\n" (for [n guide-order :when (by-ns n)] (core-ln n)))
     "\n\n## dvergr.intake.* — read-only external sources\n"
     (str/join "\n"
               (for [{:keys [ns fns]} data :when (intake? ns)]
                 (str "- `" ns "`: " (str/join " " fns))))
     "\n\n## More\n"
     (str/join "\n"
               (for [{:keys [ns fns]} others]
                 (str "- `" ns "`: " (str/join " " fns))))
     "\n\nReactive primitives live in `spindel.comb` `spindel.sig` `sync`. "
     "Your own `(def …)`/`(defn …)` persist across evals this session and appear "
     "here under their namespace — that's how you grow your own helpers/tools. "
     "Use `(sandbox/doc 'some-ns)` for one namespace at a time.")))

(defn- schema-form? [x]
  (and (vector? x) (keyword? (first x)) (nil? (namespace (first x)))))

(defn- named-schemas
  "`{schema-form display-name}` for the public, non-fn vars in the sandbox
   holding a malli vector schema (e.g. `dvergr.intake.hn/Story`), so a doc can
   print the name instead of the expansion. Names are unqualified inside
   `home-ns`, qualified elsewhere. A form claimed by several names outside
   `home-ns` stays expanded (no arbitrary pick), and tiny forms are never
   replaced (a name would not read better than `[:or :int :double]`)."
  [sci-ctx home-ns]
  (let [candidates (for [[ns-sym vars] (:namespaces @(:env sci-ctx))
                         [sym v] vars
                         :when (symbol? sym)
                         :when (not (:private (meta v)))
                         :let [x (try (deref v) (catch Throwable _ nil))]
                         :when (and (schema-form? x) (not (fn? x))
                                    (> (count (pr-str x)) 40))]
                     {:form x :home? (= (str ns-sym) (str home-ns))
                      :name (if (= (str ns-sym) (str home-ns)) (str sym) (str ns-sym "/" sym))})]
    (into {}
          (keep (fn [[form cs]]
                  (let [home (filter :home? cs)]
                    (cond (= 1 (count home)) [form (:name (first home))]
                          (and (empty? home) (= 1 (count cs))) [form (:name (first cs))]))))
          (group-by :form candidates))))

(defn compact-schema
  "A malli form for reading: named schemas print by name, keyword-argument
   patterns `[:* [:alt [:cat [:= k] s] ...]]` as `& {k s ...}`."
  [form names]
  (walk/prewalk
   (fn [x]
     (cond
       (and (schema-form? x) (contains? names x)) (symbol (names x))
       (and (vector? x) (= :* (first x)) (= 2 (count x))
            (vector? (second x)) (= :alt (first (second x)))
            (every? #(and (vector? %) (= :cat (first %)) (= 3 (count %))
                          (vector? (second %)) (= := (first (second %))))
                    (rest (second x))))
       (list '& (into (array-map) (map (fn [[_ [_ k] s]] [k s])) (rest (second x))))
       :else x))
   form))

(defn ns-doc-md
  "Focused help for ONE namespace (token-cheaper than the whole overview)."
  [sci-ctx ns-name]
  (let [n     (name ns-name)
        entry (first (ns-overview-data sci-ctx :only n))
        names (named-schemas sci-ctx n)]
    (if-not entry
      (str "No sandbox namespace `" n "`. Run `(sandbox/overview)` for the list.")
      (let [[purpose eg] (ns-guide n)]
        (str "`" n "`" (when purpose (str " — " purpose)) "\n"
             (when eg (str "e.g. " eg "\n"))
             ;; Signatures when the vars carry them, names otherwise. An agent
             ;; that can read an arity does not have to discover it by calling.
             (if-let [sigs (seq (:sigs entry))]
               (str/join "\n"
                         (for [[sym {:keys [arglists doc schema]}] sigs]
                           (str "  (" sym (when (seq arglists)
                                            (str " " (str/join " | "
                                                               (map #(str/join " " %) arglists))))
                                ")" (when doc (str "  — " doc))
                                (when schema (str "\n      schema: " (pr-str (compact-schema schema names)))))))
               (str "fns: " (str/join " " (:fns entry)))))))))

(def sandbox-prompt-pointer
  "System-prompt block teaching the agent how to use its `clojure_eval` sandbox
   (a pointer + the essentials, not a full namespace dump — keeps tokens down).

   This text is part of every eval-capable LLM Run's prompt id and so of its
   inputs id (`dvergr.agent.program/run-inputs`, doc/benchmarks.md): any edit
   makes those candidates' certified cells stale, and an experiment resumed
   afterwards runs them again. Every call it shows must run as written
   (test/dvergr/sandbox/prompt_examples_test.clj)."
  (str "## Your sandbox (`clojure_eval`)\n\n"
       "`clojure_eval` is your main tool: it runs Clojure in a sandbox preloaded "
       "with the libraries you already know, mounted under their REAL names (sandboxed): "
       "`babashka.fs` (+ `slurp`/`spit`), `babashka.http-client`, `babashka.process` (shell), "
       "`cheshire.core` (JSON), `clojure.data.xml` (hardened), `datahike.api`; plus dvergr's "
       "own — `dvergr.room` (your room's data + ops), `dvergr.mail`, `dvergr.intake.*` "
       "(read/extend the SOURCE), `dvergr.codec`, `dvergr.scheduler`/`dvergr.tasks`/"
       "`dvergr.agents`/`dvergr.actors`/`dvergr.skills`, `llm`, `git`, `env`; and media: "
       "`(doc/extract-text path)` (PDF/text → string) and `(vision/describe path)` "
       "or `(vision/describe path {:prompt …})` (image → description/OCR). "
       "Inspect directly by default. For batches, costly calls or tight budgets, `(vision/estimate path opts)` "
       "quotes the hold in microdollars without a model call (nil if unknown). "
       "With Astra, choose `:detail \"low\"` for an overview or `\"high\"` or `\"original\"` for fine detail. "
       "`:max-tokens` includes reasoning. These take the "
       "same relative or absolute paths as the file tools. Use full names "
       "or alias as in babashka — `(require '[babashka.fs :as fs])`. Prefer composing "
       "Clojure that calls these — chain + transform results in one eval, state "
       "persists across evals — over asking for separate tools. In SCI, only the LAST "
       "form's value is returned; return a map/vector to inspect several values. "
       "Wrap multiple forms in `(do ...)` for portability to native mode, which "
       "currently evaluates only its first top-level form. "
       "`println`/`prn` output is also captured. Keep complete HTTP/intake responses "
       "in a binding before projecting: `:dvergr/acquisition` is an ordinary map "
       "entry, not metadata. For example, with a saved web-search response `r`, "
       "return `{:receipt (get-in r [:dvergr/acquisition :id]) :results "
       "(mapv #(select-keys % [:title :url :description]) (:results r))}`. "
       "Intake snippets are `:description`, not `:snippet`; raw Brave JSON "
       "results are under `[:web :results]`. A receipt identifies an acquisition, "
       "not proof that a quote supports a claim. Your own `(defn …)` "
       "persist across evals but NOT across restarts — anything worth keeping "
       "goes in your workspace repo (your shell filesystem `/`): write a real "
       "namespace under `src/`, `(require 'my.ns)` it (the repo is on your load "
       "path), and commit with git. THE PIPELINE PATTERN: prototype in eval → "
       "materialize into `src/my/ns.clj` → require + test → schedule it as a "
       "CODE task `(dvergr.scheduler/create {:agent-id <you> :schedule "
       "{:every :day :at \"07:00\"} :code \"(require 'my.ns)(my.ns/run!)\" "
       ":description \"…\"})` — code schedules run WITHOUT an LLM turn and "
       "post their result to the room; use prompt schedules (`dvergr.scheduler/every` "
       "with a task string) only when each run needs your judgment. To publish a STATIC SITE for "
       "this room, write `app/index.html` (+ assets under `app/`) in your "
       "workspace — served at `/apps/<room-slug>/`.\n\n"
       "**Editing and testing Clojure.** Prefer `slurp`/`spit` and small REPL "
       "expressions for source edits. Generate new forms with `pr-str` on quoted "
       "data rather than hand-escaping Clojure inside strings. After saving, "
       "`(require 'my.ns :reload)` reloads your workspace code. Require "
       "`clojure.test` separately WITHOUT `:reload`: sandbox-provided namespaces "
       "cannot be replaced. `test/` is not a source root; use "
       "`(load-string (slurp \"test/my_test.clj\"))`, then "
       "`(clojure.test/run-tests 'my-test)`. Inspect `:fail` and `:error` in the "
       "summary: successful evaluation alone does not mean tests passed. "
       "`java.net.URI` supports immutable URI parsing/resolution, e.g. "
       "`(str (.resolve (java.net.URI. \"https://example.org/blog/\") \"feed.xml\"))`. "
       "`toURL` is unavailable; fetching uses the HTTP capability.\n\n"
       "**Reactive agent programs.** `dvergr.agent` provides immutable rosters "
       "and Run-backed execution; `agent/environment` creates a content-addressed "
       "task/verifier/policy definition without starting an attempt. Tasks and "
       "spins come from `(require '[org.replikativ.spindel.core :refer [task spin await]])`: "
       "`task` is one-shot work (it starts at once and runs to its end), `spin` a "
       "cached computation of a value (it may re-run or not run at all: keep side "
       "effects in tasks). At the top level `@t` waits; inside a body use `await`. "
       "`agent/roster`, `agent/make-agent`, and `agent/revise-agent` return new "
       "values (`(require '[dvergr.agent :as agent])`); `agent/hire!` starts a Run (at the top level: starting work, model "
       "calls, HTTP and shell commands refuse inside a body). `@(agent/result h)` waits "
       "for a Run; `(agent/race-runs a b)` takes the first and cancels the others; "
       "inspect exact signatures with `(sandbox/doc 'dvergr.agent)`. For ongoing event sources, use "
       "`spindel.work/latest`, `serial`, `busy`, or bounded `parallel`; their work "
       "fns return a `task`. Inspect `(sandbox/doc "
       "'spindel.work)`. Agent task code that runs more than 10 s between effects is aborted: "
       "long computation belongs in `offload` or a loop with effects.\n\n"
       "**Your databases.** Your room owns its data — NOT a shared global DB. "
       "`dvergr.room/*kb*` is your knowledge base, `dvergr.room/*room*` your room's "
       "messages store (read-only: post with `dvergr.room/post!`); query them with ordinary datahike, e.g. "
       "`(require '[datahike.api :as d])` then `(d/q '[:find ?t :where [?e :entity/title ?t]] @dvergr.room/*kb*)`. "
       "`(dvergr.room/databases)` lists them; `(dvergr.room/db \"name\")` connects "
       "one by name, and transacts only where `databases` says `:writable?` (a KB "
       "attached with a :read grant is read-only). Make a NEW room-owned database with real datahike — "
       "`(d/create-database {:store {:backend :file :id \"notes\"}})` then "
       "`(d/connect {:store {:id \"notes\"}})` — it's confined to your room and "
       "forks/merges/discards with it. (`:backend :mem` = throwaway scratch.) "
       "Everything you write here is fork-isolated and shows in the merge diff.\n\n"
       "**Discover at runtime:** `(sandbox/overview)` lists every namespace with a "
       "purpose + example + its fns; `(sandbox/doc 'babashka.fs)` zooms into one; "
       "`(dvergr.shell/builtins)` lists the muschel shell's built-in commands. The "
       "usual `clojure.repl` tools work too and answer about THIS sandbox — "
       "`(clojure.repl/doc dvergr.room/kb-search)`, `(clojure.repl/dir dvergr.room)`, "
       "`(clojure.repl/apropos \"schedule\")`, `(clojure.repl/find-doc \"knowledge\")`.\n\n"
       "**Types:** `malli.core` (validate/explain, `malli.error/humanize`, "
       "`malli.provider/provide` to infer a schema from sample data) is loaded. Annotate "
       "your fns with `(m/=> f [:=> [:cat …] ret])` (after `(require '[malli.core :as m])`) or `{:malli/schema …}` metadata; "
       "schemas belong to your room (they fork with it) and `sandbox/doc` shows them.\n\n"
       "**Your workspace is the room** — a persistent project with its OWN git repo "
       "(your code), knowledge base, and schedules. Read/write code with `fs`/`git`/"
       "shell (changes live in the room's repo); recall/save facts with the "
       "knowledge tools; automate recurring work with `dvergr.scheduler` "
       "(`(dvergr.scheduler/every :day \"09:00\" :agent \"task\")`, `(dvergr.scheduler/at \"2026-11-01T09:00\" :agent \"task\")`). "
       "For a substantial or risky change, FORK first: `(dvergr.room/fork! room)` "
       "gives an isolated branch (own git + DB) you can experiment in freely; when "
       "it's good `(dvergr.room/merge! parent fork)` collapses your work back (the "
       "merge surfaces a git + database diff for review), or `(dvergr.room/discard! "
       "fork)` throws it away. This is your safe edit→test→merge loop.\n\n"
       "**Shell:** `(require '[babashka.process :as p])` then `(p/shell \"…\")` — a "
       "muschel shell (the `shell` tool is the same thing), returns "
       "`{:exit :out :err}`. Your workspace is the PROJECT mounted at `/`. **Use "
       "relative paths** (`(p/shell \"ls\")`, `(p/shell \"cat src/foo.clj\")`) — "
       "absolute system paths like `/etc` don't exist. Built-in POSIX tools include ls cat "
       "grep sed awk find sort uniq cut tr jq xargs wc head tail diff git — no "
       "external binary needed, and `sed -i` edits in place. These are IN-PROCESS "
       "implementations, not the system binaries: `git` is backed by your room's "
       "geschichte workspace, and there is deliberately no `clj`/`python3`/`node` "
       "(a second runtime could read and write outside the sandbox — use "
       "clojure_eval for scripting). Destructive ops (rm -rf, sudo, git push --force) "
       "are blocked by design; that's expected, not a failure. `(dvergr.shell/builtins)` "
       "lists what this session actually has, if you are unsure.\n\n"
       "**Knowledge:** recall with `knowledge_search`/`(dvergr.room/kb-search …)` BEFORE "
       "researching, and save findings with `knowledge_add` so they persist past "
       "this session (sandbox `(defn …)` do not)."))

(def ^:private main-namespaces
  "The namespaces `help` names first, when the session has them, with how to
   start: [ns purpose example]."
  [["dvergr.agent" "agents, Runs and experiments (rosters, hire!, environments, run-experiment!)"
    "(require '[dvergr.agent :as agent]) (agent/offered)"]
   ["dvergr.room" "this room: its databases, knowledge base, forks, posts"
    "(dvergr.room/databases)"]
   ["infer" "probabilistic inference (the :foerster/inference extension)"
    "(dir infer)"]
   ["dvergr.ops" "every op this MCP connection may call, one function per op"
    "(dvergr.ops/room-list {})"]])

(defn help-md
  "Where to start in this session: the main namespaces it has (`main-namespaces`,
   read from the live context, so `dvergr.ops` shows once an MCP connection
   installed it) and the discovery tools."
  [sci-ctx]
  (let [present (set (map str (keys (:namespaces @(:env sci-ctx)))))]
    (str "Main namespaces here:\n"
         (str/join "\n" (for [[n purpose eg] main-namespaces :when (present n)]
                          (str "  " n " — " purpose "\n      e.g. " eg)))
         "\n\nDiscover: (dir dvergr.agent)  (doc dvergr.agent/hire!)  (apropos \"experiment\")"
         "  (find-doc \"verifier\")  (sandbox/doc 'dvergr.agent)  (sandbox/overview) for every namespace.")))

(def ^:private repl-shortcuts
  "What `user` has at hand, as in a Clojure REPL: the `clojure.repl` tools and
   `help`, by the namespace that defines each."
  {'doc 'clojure.repl 'dir 'clojure.repl 'apropos 'clojure.repl 'find-doc 'clojure.repl
   'source 'clojure.repl 'pst 'clojure.repl 'help 'sandbox})

(defn- shortcut? [sci-ctx v]
  ;; A user Var can have been defined in a since-retired ancestor.
  ;; Its value belongs to the interpreter being inspected or rebound.
  (boolean (::shortcut (meta (if (instance? clojure.lang.IDeref v)
                               (sci/call-with-context sci-ctx #(deref v))
                               v)))))

(defn- add-repl-shortcuts!
  "Put `repl-shortcuts` into `user`: `(doc agent/hire!)`, `(dir dvergr.agent)`,
   `(help)`. Interned rather than referred, so code that defines its own `help`
   or `doc` replaces them instead of failing, and a later rebind of the
   context (which runs this again) keeps that definition."
  [sci-ctx]
  (let [nss (:namespaces @(:env sci-ctx))]
    (sci/add-namespace! sci-ctx 'user
                        (into {} (for [[sym from] repl-shortcuts
                                       :let [v (get-in nss [from sym])
                                             current (get-in nss ['user sym])]
                                       :when (and v (or (nil? current) (shortcut? sci-ctx current)))]
                                   [sym (vary-meta v assoc ::shortcut true)])))))

(defn- add-reflection-ns!
  "Expose `sandbox/*` introspection INSIDE the sandbox so a code-first agent can
   discover what's available at runtime (the closure reads the live ctx env, so
   it sees every namespace injected by `setup-agent-namespaces!`)."
  [sci-ctx]
  (sci/add-namespace! sci-ctx 'sandbox
                      (ns-doc/with-docs
                        {'namespaces (fn [] (ns-overview-data sci-ctx))
                         'overview   (fn [] (ns-overview-md sci-ctx))
                         'help       (fn [] (help-md sci-ctx))
                         'doc        (fn [ns-name] (ns-doc-md sci-ctx ns-name))}
                        '{namespaces [([]) "What is loaded, as DATA: a seq of {:ns \"dvergr.room\" :fns [\"kb-search\" …]}. Derived from the live context, so it never drifts from what was actually injected."
                                      [:=> [:cat] [:sequential [:map [:ns :string] [:fns [:vector :string]] [:sigs {:optional true} [:map-of :string [:map [:arglists {:optional true} :any] [:doc {:optional true} :string] [:schema {:optional true} :any]]]]]]]]
                          overview   [([]) "The same inventory as readable markdown — what each namespace is for plus one real call. Start here when you do not know what you can do." [:=> [:cat] :string]]
                          help       [([]) "Where to start: the main namespaces this session has (dvergr.agent, dvergr.room, infer, dvergr.ops) and the discovery tools. Also `(help)`." [:=> [:cat] :string]]
                          doc        [([ns-name]) "Markdown for ONE namespace: its purpose, an example, and its fns with signatures — e.g. (sandbox/doc 'dvergr.room). For a single fn use (clojure.repl/doc dvergr.room/kb-search)." [:=> [:cat [:or :symbol :string]] :string]]})))

(defn lock-interop!
  "Remove `:allow :all` from a sandbox context's class config, so JVM interop is
   gated by the class allowlist instead of wide open.

   THIS IS THE JVM-ESCAPE BARRIER. Without it, SCI ≥0.14 (ADR 0007) will still
   let an agent reach a host shell, because the agent context is spindel-backed
   and `spindel.sci.core/common-classes` sets `:allow :all` — correct for the
   TRUSTED frontend it was written for, fatal for an UNTRUSTED agent sandbox.
   Under `:allow :all` every instance method on every class is permitted, so:

     (-> (atom 1) .getClass .getClassLoader (.loadClass \"java.lang.Runtime\"))

   loads Runtime and reflective `.invoke` runs `exec` — a full RCE, verified.
   Removing `:allow :all` makes interop fall back to per-class registration:
   `.getClass` on a registered class is fine, but `.getClassLoader` on the
   unregistered `java.lang.Class` throws \"not allowed\", and the escape dies
   there. The curated classes the engine and agents actually use (Atom, Spin,
   Thunk, IFn, String, java.time, …) stay registered, so defn/records/try-catch/
   sync/spin keep working — the class allowlist is the boundary, as SCI intends.

   `dissoc` produces a fresh `:class->opts` map; SCI's per-site interop cache is
   keyed on that map's identity (ADR 0007 decision 2), so already-analysed code
   re-resolves under the tightened config on its next call — no stale `:allow`."
  [sci-ctx]
  (swap! (:env sci-ctx) update :class->opts dissoc :allow)
  sci-ctx)

(defn agent-effect-boundary
  "The shared effect boundary for agent namespaces and working-context
   remounts. `execution-ctx` is the world owning the capability binding."
  [execution-ctx capability-id room-id receipts]
  (let [binding-resolver (when capability-id
                           (runtime-ctx/sandbox-binding-resolver execution-ctx capability-id))
        relations #(authority/relations (rreg/list-rooms))]
    (effects/boundary-resolver
     binding-resolver receipts
     {:relations relations
      :write-refusal (fn [effect]
                       ;; Database handles check their exact target themselves.
                       (when-not (= :db/transact (:effect effect))
                         (sys-rooms/effect-write-refusal
                          (runtime-ctx/selected-world execution-ctx)
                          (or (some-> binding-resolver (apply []) :room-id) room-id) effect)))
      :world #(effects/world-handlers (runtime-ctx/selected-world execution-ctx))
      :world-sink #(effects/world-sink (runtime-ctx/selected-world execution-ctx))})))

(defn setup-agent-namespaces!
  "Wire execution-context-aware namespaces into a SCI context.

   Call after fork-for-session, passing the spindel execution context
   (which for worker agents is the forked context with isolated systems).

   Sets up (the live list: `(sandbox/overview)`):
   - datahike.api (alias d)          - datahike (the real API; fork-local conns)
   - sync, spindel.comb, spindel.sig, spindel.work - spindel primitives
   - dvergr.intake.*                 - intake SOURCE in the workspace (require + extend)
   - babashka.fs                     - filesystem (path-clamped to base-path)
   - babashka.process, dvergr.shell  - the muschel-jailed shell
   - babashka.http-client            - outbound HTTP (domain-gated)
   - git/status, git/log, git/diff, git/add, git/commit - structured git
   - code/uses, code/affected, code/check, code/ask - what the code defines, uses and does
   - llm/call, llm/summarize         - cheap one-shot LLM calls
   - dvergr.room/kb-find, kb-search, *kb* - the room's knowledge base
   - dvergr.scheduler, dvergr.tasks, dvergr.skills, dvergr.actors, dvergr.agent,
     env, clojure.repl, malli and `sandbox` reflection

   Because writes go to the fork-local datahike conn, transact! in a worker
   agent context writes to the isolated fork — nothing lands in the parent
   until merge! is called.

   Filesystem operations use the room's managed workspace or an explicit
   host-provided base-path. The shell and structured Git use the managed
   workspace.

   allowed-http-domains is a set of URL prefixes; non-empty restricts outbound HTTP.

   Every file, git and HTTP operation is an effect (`dvergr.effects`): decided by
   the boundary the world binding carries (mode, admission, acting identity) and
   receipted into `receipts` (a sink; a fresh one when absent), which is returned."
  [sci-ctx spindel-ctx & {:keys [base-path allowed-http-domains room-conn kb-conn room-id
                                 room-runtime-id room-incarnation capability-id
                                 agent-program-ceiling receipts]}]
  (let [audit-log  (or receipts (make-audit-log))
        binding-resolver (when capability-id
                           (runtime-ctx/sandbox-binding-resolver spindel-ctx capability-id))
        boundary (agent-effect-boundary spindel-ctx capability-id room-id audit-log)
        binding-swap! (when capability-id
                        (fn [f & args]
                          (apply runtime-ctx/update-sandbox-binding!
                                 spindel-ctx capability-id f args)))
        workspace-resolver
        (fn []
          (geschichte/optional-workspace
           (runtime-ctx/selected-world spindel-ctx)))
        ;; whether there is a workspace, without opening it: a fork branches
        ;; its parent's workspace when the agent first uses it
        workspace  (geschichte/workspace-available? spindel-ctx)
        ;; the file tools' and the shell's view: the workspace with the host's mounts
        filesystem-resolver
        (when workspace
          #(when-let [workspace (workspace-resolver)]
             (mounts/filesystem (:world workspace) workspace {:room-id room-id})))]
    (spindel/with-world spindel-ctx
      ;; The agent's DATA lives in ITS room (fork-aware) — `*room*` = the room's own
      ;; datahike (messages store), `*kb*` = its knowledge base — never system-db.
      ;; system-db (`sys-conn`) backs ONLY the global registry surface: the narrow
      ;; actor/skill/task API. Room-less ctxs (sidecar/tests) have no room → the generic `dh`
      ;; falls back to sys-conn so it still has a queryable db (flagged: give them a
      ;; scratch db so even room-less never writes the registry).
      (let [sys-conn (sdb/get-conn)]
        (when binding-swap!
          (binding-swap! #(if (contains? % :ephemeral-databases)
                            %
                            (assoc % :ephemeral-databases {}))))
        (ns-datahike/add-datahike-ns! sci-ctx room-id spindel-ctx
                                      binding-resolver binding-swap! boundary) ; the ONE datahike surface: faithful `d`/`datahike.api`
        ;; ONE `dvergr.room` (+ legacy `room` alias): the Room ops MERGED with the
        ;; room's DB surface (*room*/*kb*/databases/db + queries). The KB is reached
        ;; via `dvergr.room/*kb*` + `kb-find`/`kb-search` + `d` — no separate `entity`
        ;; namespace (dropped as redundant; a global entity CRM can return later).
        (ns-room/add-room-ns! sci-ctx room-conn kb-conn room-id spindel-ctx
                              agent-program-ceiling
                              {:binding-resolver binding-resolver
                               :effects boundary
                               :source-room {:id (or room-runtime-id room-id)
                                             :incarnation room-incarnation}})
        ;; dvergr.mail/*inbox* — the room's attached mailbox conn (fork-aware),
        ;; nil when no mailbox attached. Read helpers are seed source (dvergr/mail/).
        (ns-mail/add-mail-ns! sci-ctx spindel-ctx)
        (ns-agent/add-actors-ns! sci-ctx sys-conn binding-resolver boundary)
        (ns-agent/add-skills-ns! sci-ctx sys-conn boundary)
        (ns-agent/add-tasks-ns! sci-ctx sys-conn binding-resolver boundary)))
    (ns-agent/add-agents-ns! sci-ctx)
    ;; Pure AgentDef/Roster construction plus the explicit, Run-backed `hire!`
    ;; effect. No roster is kept in a host atom: callers thread the immutable
    ;; value, and live execution state belongs to the Room's Spindel context.
    (ns-agent/add-programming-ns! sci-ctx (or room-runtime-id room-id) spindel-ctx
                                  agent-program-ceiling binding-resolver boundary)
    (ns-data/add-spindel-extras-ns!
     sci-ctx spindel-ctx
     {:room-id (or room-runtime-id room-id)
      :room-incarnation room-incarnation
      :ceiling (:work-admission agent-program-ceiling)
      :world-binding binding-resolver})
    (ns-codec/add-codec-namespaces! sci-ctx)   ; cheshire.core / clojure.data.xml / dvergr.codec
    (ns-intake/add-intake-namespaces! sci-ctx boundary)
    (ns-io/add-fs-ns!   sci-ctx :base-path base-path
                        :workspace-resolver (when workspace workspace-resolver)
                        :filesystem-resolver filesystem-resolver
                        ;; An explicit physical directory belongs to the world
                        ;; where the host installed it.
                        :check-physical-access!
                        #(when-let [active (spindel/current-world)]
                           (when-not (identical? active spindel-ctx)
                             (throw (ex-info "The host-provided filesystem is unavailable in a forked execution world"
                                             {:type ::physical-workspace-refused
                                              :muschel/denied true}))))
                        :effects boundary)
    ;; (proc folded into the muschel-backed babashka.process — add-bash-ns! in turn.clj)
    (ns-io/add-git-ns!  sci-ctx
                        :workspace-resolver (when workspace workspace-resolver)
                        :effects boundary)
    (ns-code/add-code-ns! sci-ctx
                          :workspace-resolver (when workspace workspace-resolver)
                          :filesystem-resolver filesystem-resolver
                          :effects boundary)
    (ns-kb/add-llm-ns!  sci-ctx agent-program-ceiling nil boundary)
    ;; Boundary secret injection (doc/effects.md, section Secrets at the boundary): build the
    ;; host-side secret registry from config `:secrets` (resolved against the host
    ;; env), and share it between `env` (returns placeholders) and `http`
    ;; (substitutes at egress and scrubs the response).
    (let [fixture (spindel/get-in-world spindel-ctx [:dvergr.sandbox.ns.io/http-fixture])
          secret-specs (when-not fixture
                         (try (cfg/secret-specs)
                              (catch Throwable _ nil)))
          sandbox-env  (if fixture (:env fixture)
                           (try (cfg/sandbox-env)
                                (catch Throwable _ nil)))
          secrets      (ns-io/build-secret-registry secret-specs)]
      (when binding-swap!
        (binding-swap! #(if (contains? % :sandbox-env)
                          %
                          (assoc % :sandbox-env (or sandbox-env {})))))
      ;; :user-config = non-secret config values returned verbatim (identifiers,
      ;; site URLs); :secrets = sensitive values returned as placeholders.
      (ns-io/add-env-ns! sci-ctx
                         :user-config (atom (or sandbox-env {}))
                         :config-resolver (when binding-resolver
                                            #(merge (or (:sandbox-env (binding-resolver)) {})
                                                    (:env fixture)))
                         :config-swap! (when binding-swap!
                                         (fn [f & args]
                                           (binding-swap!
                                            #(update % :sandbox-env
                                                     (fn [m]
                                                       (apply f (or m {}) args))))))
                         :secrets secrets)
      (ns-io/add-http-ns! sci-ctx :effects boundary :allowed-domains allowed-http-domains
                          :secrets secrets :fixture-transport (:transport fixture)))
    (ns-agent/add-scheduler-ns! sci-ctx boundary)
    ;; Default coder kit: discovery, dep-add, HTML, tests — these are
    ;; safe and useful for any coding agent regardless of role. Each
    ;; is still individually callable if a caller wants just one.
    (ns-dev/add-clojure-repl-ns! sci-ctx)
    (ns-dev/add-clojure-repl-deps-ns! sci-ctx boundary)
    (ns-dev/add-hiccup-ns! sci-ctx)
    ;; Consumer-registered injectors (register-ns-injector!) — domain kernels
    ;; expose their surface here without dvergr depending on them. Run before
    ;; reflection so overview sees them; a failing injector never breaks setup.
    (doseq [f (registered-ns-injectors)]
      (try (f sci-ctx {:room-id room-id :room-conn room-conn :kb-conn kb-conn
                       :world-binding binding-resolver})
           (catch Throwable e
             (binding [*out* *err*] (println "ns-injector failed:" (.getMessage e))))))
    ;; Self-reflection LAST, so (sandbox/overview) sees every ns injected above.
    (ns-malli/add-malli-ns! sci-ctx)
    (add-reflection-ns! sci-ctx)
    (add-repl-shortcuts! sci-ctx)
    ;; SECURITY, last of all: lock JVM interop to the class allowlist.
    (lock-interop! sci-ctx)
    audit-log))

(defn- binding-of
  "The capability binding `capability-id` in world `ctx`, nil when the world
   is released: its state, and the scratch databases it recorded, went with
   it (a room closed before the Run's cleanup ran)."
  [ctx capability-id]
  (try (runtime-ctx/sandbox-binding ctx capability-id)
       (catch clojure.lang.ExceptionInfo e
         (when-not (= ::spindel/released (:type (ex-data e))) (throw e)))))

(defn release-agent-resources!
  "Release disposable resources for the exact selected capability world.
   Failed scratch cleanup remains owned and prevents interpreter removal."
  [ctx capability-id]
  (when capability-id
    (spindel/with-world ctx
      (when (binding-of ctx capability-id)
        (let [resolver (runtime-ctx/sandbox-binding-resolver ctx capability-id)
              swap! (fn [f & args]
                      (apply runtime-ctx/update-sandbox-binding! ctx capability-id f args))
              errors (ns-datahike/dispose-ephemeral-databases! resolver swap!)]
          (when (seq errors)
            (throw (ex-info "SCI scratch database cleanup is incomplete"
                            {:type ::resource-cleanup-incomplete
                             :databases (mapv :name errors)}
                            (:error (first errors))))))))))

;; ---------------------------------------------------------------------------
;; clojure.test Integration (from Babashka)
;; ---------------------------------------------------------------------------

(defn add-binding!
  "Add a new binding to the SCI context.

   This mutates the context atom. Use for:
   - Injecting values from JVM into SCI
   - Setting up initial context state
   - Providing session-specific data

   Example:
   (add-binding! ctx 'session-id \"session-123\")"
  [sci-ctx sym val]
  (allocation/call-with-scope (fn [] (sci/eval-string* sci-ctx (str "(def " sym " " (pr-str val) ")")))))

(defn add-namespace!
  "Add a namespace with bindings to the SCI context.

   Example:
   (add-namespace! ctx 'my.tools {'read-file read-file-fn
                                   'write-file write-file-fn})"
  [sci-ctx ns-sym bindings]
  (sci/add-namespace! sci-ctx ns-sym bindings))

;; ---------------------------------------------------------------------------
;; Namespace Loading/Reloading
;; ---------------------------------------------------------------------------

(defn load-source!
  "Load Clojure source code into SCI context.

   The source should contain a (ns ...) form. All definitions become
   available in the SCI context. Can be called multiple times to 'reload'
   a namespace - new definitions replace old ones.

   Returns the result of the last evaluated form."
  [sci-ctx source]
  (retired/check! source)
  (allocation/call-with-scope (fn [] (sci/eval-string* sci-ctx source))))

(defn load-file!
  "Load a Clojure source file into SCI context.

   Reads the file and evaluates it. The file should contain a (ns ...) form.
   Can be called after file edits to reload the namespace.

   Example:
   (load-file! ctx \"src/myapp/tasks.clj\")
   ;; Later, after editing the file:
   (load-file! ctx \"src/myapp/tasks.clj\")  ;; reloads with new definitions"
  [sci-ctx file-path]
  (let [source (slurp file-path)]
    (load-source! sci-ctx source)))

(defn ns-publics-in-sci
  "Get public vars of a namespace in the SCI context.
   Returns a map of symbol -> var, like clojure.core/ns-publics."
  [sci-ctx ns-sym]
  (allocation/call-with-scope (fn [] (sci/eval-string* sci-ctx (str "(ns-publics '" ns-sym ")")))))

(defn sandbox-status
  "Read-only snapshot of a session SCI sandbox — for the UI/`/sandbox` command.
   Returns `{:vars [names…] :namespaces [names…] :ns-count n}`:
     :vars       — the agent's OWN defs this session (the `user` ns), i.e. the
                   helpers it built; the dynamic, interesting part.
     :namespaces — the injected namespaces it can call (dh, room, bash, dvergr.intake.*,
                   …), drift-free from `ns-overview-data`.
   Pure inspection — does not mutate the sandbox. nil sci-ctx → nil."
  [sci-ctx]
  (when sci-ctx
    {:vars       (try (->> (ns-publics-in-sci sci-ctx 'user)
                           ;; the REPL tools `user` starts with are not its defs
                           (remove #(shortcut? sci-ctx (val %)))
                           (map (comp str key)) sort vec)
                      (catch Throwable _ []))
     :namespaces (try (->> (ns-overview-data sci-ctx) (map :ns) (remove #{"user"}) sort vec)
                      (catch Throwable _ []))
     :ns-count   (try (count (remove #(= "user" (:ns %)) (ns-overview-data sci-ctx)))
                      (catch Throwable _ 0))}))

;; ---------------------------------------------------------------------------
;; Future: Virtual Filesystem
;; ---------------------------------------------------------------------------

(comment
  "Virtual filesystem will be implemented when integrating with datahike.

   Design:
   - Each session has a virtual FS (map of paths -> content)
   - Stored in datahike for persistence
   - Later: backed by yggdrasil for CoW branching
   - Even later: can mount real folders via .git or podman

   Interface:
   (vfs/read-file ctx path)
   (vfs/write-file ctx path content)
   (vfs/list-files ctx pattern)

   This keeps sessions isolated and enables:
   - Safe concurrent agent execution
   - Rollback/replay
   - Diffing between session states")

;; ---------------------------------------------------------------------------
;; REPL Testing
;; ---------------------------------------------------------------------------

(comment
  ;; Test basic evaluation
  (def ctx (fork-for-session))
  (eval-code ctx "(+ 1 2 3)")
  ;; => {:value 6, :stdout "", :stderr "", :success true}

  ;; Test isolation
  (def ctx1 (fork-for-session))
  (def ctx2 (fork-for-session))

  (eval-code ctx1 "(def x 10)")
  (eval-code ctx1 "x")
  ;; => {:value 10 ...}

  (eval-code ctx2 "x")
  ;; => {:success false, :error {:message "Could not resolve symbol: x" ...}}

  ;; Test stdout capture
  (eval-code ctx1 "(println \"hello\") (+ 1 2)")
  ;; => {:value 3, :stdout "hello\n", ...}

  ;; Test error handling
  (eval-code ctx1 "(/ 1 0)")
  ;; => {:success false, :error {:message "Divide by zero" ...}}

  ;; Test denied operations
  (eval-code ctx1 "(eval '(+ 1 2))")
  ;; => {:success false, :error {:message "eval is not allowed!" ...}}

  ;; Test stateful REPL
  (eval-code ctx1 "(defn square [x] (* x x))")
  (eval-code ctx1 "(square 5)")
  ;; => {:value 25 ...}
  )
