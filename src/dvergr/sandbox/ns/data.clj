(ns dvergr.sandbox.ns.data
  "SCI injectors — spindel sync/combinators/signals,
   and probabilistic inference. Split out of dvergr.sandbox (Phase 4)."
  (:require [dvergr.runtime.allocation :as allocation]
            [sci.core :as sci]
            [dvergr.agent.roster :as roster]
            [dvergr.resource :as resource]
            [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.sandbox.ns.doc :as doc]
            [dvergr.sandbox.work :as sandbox-work]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.combinators :as comb]
            [org.replikativ.spindel.incremental.interval :as iv]
            [org.replikativ.spindel.sci :as spindel-sci]
            [org.replikativ.foerster.core :as foerster]
            [org.replikativ.foerster.dist]
            [org.replikativ.foerster.effects]
            [org.replikativ.foerster.inference.steer :as steer]
            [org.replikativ.foerster.measure :as measure]
            [org.replikativ.foerster.sandbox :as foerster-sandbox]
            [org.replikativ.foerster.weights :as weights]))

(defn- portable-posterior
  "Project a native Spindel measure before it crosses into SCI. Execution
   contexts and their process-local executors deliberately do not survive."
  [measure]
  (let [contexts    (measure/get-contexts measure)
        log-weights (vec (measure/get-log-weights measure))
        values      (mapv measure/get-value contexts)
        worlds      (measure/world-descriptors measure)
        posterior   {:posterior/values values
                     :posterior/log-weights log-weights
                     :posterior/weights
                     (weights/normalize-log-weights log-weights)
                     :posterior/ess
                     (measure/effective-sample-size measure)
                     :posterior/log-marginal
                     (measure/log-marginal measure)
                     :posterior/worlds worlds}]
    (when-not (roster/data-value? posterior)
      (throw (ex-info "Inference result is not portable data"
                      {:type ::non-portable-posterior})))
    posterior))

(defn- posterior-spin
  "A task of the portable posterior of foerster's inference task `native`."
  [native]
  (spindel/task (portable-posterior (spindel/await native))))

(defn- posterior-query [posterior query-fn]
  (let [values  (mapv query-fn (:posterior/values posterior))
        weights (:posterior/weights posterior)]
    (when-not (every? number? values)
      (throw (ex-info "infer/query requires numeric projected values"
                      {:type ::non-numeric-query})))
    (let [mean      (reduce + (map * weights values))
          variance (reduce + (map (fn [weight value]
                                    (* weight (Math/pow (- value mean) 2)))
                                  weights values))
          sorted    (vec (sort values))
          n         (count sorted)
          quantile  (fn [p]
                      (nth sorted (min (dec n)
                                       (long (Math/floor (* p n))))))]
      {:mean mean
       :variance variance
       :std-dev (Math/sqrt variance)
       :samples values
       :weights weights
       :quantiles {:p50 (quantile 0.5)
                   :p025 (quantile 0.025)
                   :p975 (quantile 0.975)}
       :type :empirical})))

(defn- posterior-predict [posterior pred-fn samples]
  (let [indices    (weights/systematic-resample
                    (:posterior/weights posterior) samples)
        values     (:posterior/values posterior)]
    (mapv #(pred-fn (nth values %)) indices)))

(defn- in-current
  "`(f world & args)` in the world the calling code acts in: the slice's in a
   body, else `spindel/*world*` (bound by the evaluation)."
  [f]
  (fn [& args] (apply f (spindel/current-world) args)))

(def ^:private sci-helpers
  "Agent fns a host combinator would call outside the spindel.sci adapter (no
   slice budget, no interpreter selection or SCI boundary, Z#80), compiled
   in the interpreter instead: a `spindel.work` item (calls the work fn in an
   SCI task), `absolve` and `throttle` (call an agent fn in an SCI spin)."
  "[(fn [work-task? f v]
      (org.replikativ.spindel.core/task
        (let [x (f v)] (if (work-task? x) (org.replikativ.spindel.core/await x) x))))
    (fn [h]
      (org.replikativ.spindel.core/spin ((org.replikativ.spindel.core/await h))))
    (fn [handle? source ms merge-fn]
      (if (handle? source)
        (org.replikativ.spindel.core/spin (org.replikativ.spindel.core/sleep ms)
                                          (merge-fn nil (org.replikativ.spindel.core/await source)))
        (org.replikativ.spindel.core/spin (org.replikativ.spindel.core/sleep ms)
                                          (merge-fn nil source))))]")

(defn add-spindel-extras-ns!
  "Expose Spindel coordination primitives to SCI:

   - `sync`         — deferred, deliver!, mailbox, post!, semaphore, release!,
                      permits, stream, append!, close! (`await`, `take!` and
                      `acquire!` act on them in a body)
   - `spindel.comb` — org.replikativ.spindel.combinators: parallel, race,
                      timeout, timer, attempt, absolve, debounce, throttle
                      (`spindel.comb/sleep` is retired:
                      `dvergr.sandbox.retired`)
   - `spindel.sig`  — signal, value, write!, swap! (in a body
                      `(value (track s))` reads it)
   - `spindel.work` — room-owned latest/serial/busy/parallel admission
                      (`dvergr.sandbox.work`)

   Creations act in the current world: the slice's in a body, else the
   world the evaluation binds."
  ([sci-ctx spindel-ctx]
   (add-spindel-extras-ns! sci-ctx spindel-ctx {}))
  ([sci-ctx spindel-ctx {:keys [room-id room-incarnation ceiling world-binding]}]
   (let [;; `task`, when the interpreter has Spindel's body surface (spindel.sci)
         task-var (try (allocation/call-with-scope
                        #(sci/eval-string* sci-ctx "(var org.replikativ.spindel.core/task)"))
                       (catch clojure.lang.ExceptionInfo _ nil))
         [run-item absolve* throttle*] (when task-var
                                         (allocation/call-with-scope #(sci/eval-string* sci-ctx sci-helpers)))
         ;; the work fn runs in an SCI task (budget, boundary), not in the
         ;; controller's host item task
         in-sci (fn [work-fn] (if run-item (fn [v] (run-item sandbox-work/work-task? work-fn v)) work-fn))
         create-work (fn [strategy opts work-fn]
                       ;; starts work in the room: a host operation (Q-6c-6)
                       (host/refuse-in-body! (str "spindel.work/" (name strategy)) {})
                       (let [binding (when world-binding (world-binding))]
                         (sandbox-work/create!
                          (or (:room-runtime-id binding) room-id)
                          (or (:room-incarnation binding) room-incarnation)
                          (runtime-ctx/selected-world spindel-ctx)
                          ceiling strategy opts (in-sci work-fn))))
         work-fns (fn [strategy]
                    (fn ([work-fn] (create-work strategy {} work-fn))
                      ([opts work-fn] (create-work strategy opts work-fn))))]
     (sci/add-namespace! sci-ctx 'sync
                         (doc/with-docs
                           {'deferred  (in-current spindel/deferred)
                            'deliver!  spindel/deliver!
                            'mailbox   (in-current spindel/mailbox)
                            'post!     spindel/post!
                            'semaphore (fn [n] (spindel/semaphore (spindel/current-world) n))
                            'release!  spindel/sem-release!
                            'permits   spindel/permits
                            'stream    (in-current spindel/stream)
                            'append!   spindel/append!
                            'close!    spindel/close!}
                           '{deferred  [([]) "A deferred, delivered once with deliver!; await it in a body, or deref it at the top level."]
                             deliver!  [([d v]) "Deliver a deferred once; a second delivery throws."]
                             mailbox   [([]) "A FIFO mailbox: post! adds, take! (in a body) removes the oldest."]
                             post!     [([mb v]) "Add v to a mailbox (or hand it to the first waiting take!)."]
                             semaphore [([n]) "A counting semaphore with n permits: acquire! (in a body) takes one, release! returns it."]
                             release!  [([sem]) "Return a permit; releasing above the maximum throws."]
                             permits   [([sem]) "The semaphore's available permits."]
                             stream    [([]) "A push stream: append! adds elements, close! ends it; read it with an aseq or await on positions."]
                             append!   [([s v]) "Append v to a stream."]
                             close!    [([s]) "End a stream."]}))
     (sci/add-namespace! sci-ctx 'spindel.comb
                         (doc/with-docs
                           {'parallel comb/parallel
                            'race     comb/race
                            'timeout  comb/timeout
                            'timer    comb/timer
                            'attempt  comb/attempt
                            'absolve  (if absolve* (fn [h] (absolve* h)) comb/absolve)
                            'debounce comb/debounce
                            'throttle (if throttle*
                                        (fn [source max-hz merge-fn] (throttle* spindel/handle? source (/ 1000 max-hz) merge-fn))
                                        comb/throttle)}
                           '{parallel [([& hs]) "A computation of the vector of the values of hs, failing on the first error."]
                             race     [([& hs]) "A task of the first completion of hs (errors included). It never cancels a task passed in; a losing computation only loses demand. To race hired Runs with cancellation use dvergr.agent/race-runs."]
                             timeout  [([h ms fallback]) "A task of h's value, or fallback after ms. Like race, it does not cancel a task passed in."]
                             timer    [([ms] [ms value]) "A computation that settles with value (nil) after ms; await it in a body; org.replikativ.spindel.core/sleep suspends the body itself."]
                             attempt  [([h]) "A computation that always succeeds, with a 0-argument fn that returns h's value or throws its error."]
                             absolve  [([h]) "The inverse of attempt: a computation of calling the fn h delivers."]
                             debounce [([source ms]) "A computation that waits ms, then delivers source's value."]
                             throttle [([source max-hz merge-fn]) "A computation that waits 1000/max-hz ms, then delivers (merge-fn nil value)."]}))
     (sci/add-namespace! sci-ctx 'spindel.sig
                         (doc/with-docs
                           {'signal (in-current spindel/signal)
                            'value  iv/get-new
                            'write! spindel/write!
                            'swap!  spindel/swap-changed?}
                           '{signal [([v]) "A signal with initial value v: in a body (track s) returns an Interval, (spindel.sig/value (track s)) its current value; write it with write!/swap!."]
                             value  [([interval]) "The current value of the Interval track returns."]
                             write! [([s v]) "Set the signal's value."]
                             swap!  [([s f & args]) "Apply f to the signal's value; returns whether it changed."]}))
     (sci/add-namespace! sci-ctx 'spindel.work
                         (doc/with-docs
                           (cond->
                            {'latest     (work-fns :latest)
                             'serial     (work-fns :serial)
                             'busy       (work-fns :busy)
                             'parallel   (work-fns :parallel)
                             'controller (fn ([work-fn] (create-work :serial {} work-fn))
                                           ([opts work-fn] (create-work (:strategy opts :serial) (dissoc opts :strategy) work-fn)))
                             'submit!    (fn ([c v] (sandbox-work/submit! (sandbox-work/acting! c "submit!") v))
                                           ([c id v] (sandbox-work/submit! (sandbox-work/acting! c "submit!") id v)))
                             'snapshot   sandbox-work/snapshot
                             'completion sandbox-work/completion
                             'close!     (fn [c] (sandbox-work/close! (sandbox-work/acting! c "close!")))
                             'cancel!    (fn [c] (sandbox-work/cancel! (sandbox-work/acting! c "cancel!")))
                             'events     sandbox-work/not-ported
                             'next-event sandbox-work/not-ported
                             'untap!     sandbox-work/not-ported}
                             task-var (assoc 'task task-var))
                           (cond-> '{latest      [([work-fn] [opts work-fn]) "Switch-to-latest admission: a new value cancels the running item; the replacement starts once it has ended."
                                                  [:function [:=> [:cat ifn?] :any] [:=> [:cat :map ifn?] :any]]]
                                     serial      [([work-fn] [opts work-fn]) "FIFO admission, one item at a time, bounded waiting :capacity."
                                                  [:function [:=> [:cat ifn?] :any] [:=> [:cat :map ifn?] :any]]]
                                     busy        [([work-fn] [opts work-fn]) "Exhaust admission: a value arriving while an item runs or waits is dropped."
                                                  [:function [:=> [:cat ifn?] :any] [:=> [:cat :map ifn?] :any]]]
                                     parallel    [([work-fn] [opts work-fn]) "FIFO admission with up to :concurrency items at a time."
                                                  [:function [:=> [:cat ifn?] :any] [:=> [:cat :map ifn?] :any]]]
                                     controller  [([work-fn] [opts work-fn]) "Admission with explicit :strategy (:latest :serial :busy :parallel)."
                                                  [:function [:=> [:cat ifn?] :any] [:=> [:cat :map ifn?] :any]]]
                                     task        [([& body]) "The work fn returns a plain value or creates and returns an owned task per item. Keep effectful work in that task and its owned children until the item ends. Returning a borrowed task or a computation fails the item."]
                                     submit!     [([controller value] [controller id value]) "Hand a value to the controller without waiting; its id, or nil when closed or full."
                                                  [:function [:=> [:cat :any :any] [:maybe :uuid]]
                                                   [:=> [:cat :any :any :any] :any]]]
                                     snapshot    [([controller]) "Counters and lifecycle (:work/active :work/queued … :terminal?), no live handles."
                                                  [:=> [:cat :any]
                                                   [:map [:work/active :int] [:work/queued :int]
                                                    [:work/strategy [:enum :latest :serial :busy :parallel]]
                                                    [:work/completed :int] [:work/failed :int] [:work/cancelled :int]
                                                    [:work/dropped :int] [:phase :keyword] [:terminal? :boolean]]]]
                                     completion  [([controller]) "The controller's task. Await after close! or cancel! to drain it. Direct task cancellation or world release can notify awaiters sooner; :terminal? in snapshot indicates physical completion."
                                                  [:=> [:cat :any] :any]]
                                     close!      [([controller]) "Stop admission; accepted values still run, then it ends."
                                                  [:=> [:cat :any] :nil]]
                                     cancel!     [([controller]) "Stop admission, drop waiting values, cancel running items."
                                                  [:=> [:cat :any] :nil]]
                                     events      [([controller]) "Not available on this engine (event taps); use completion and snapshot."
                                                  [:=> [:cat :any] :nil]]
                                     next-event  [([source]) "Not available on this engine."
                                                  [:=> [:cat :any] :nil]]
                                     untap!      [([controller source]) "Not available on this engine."
                                                  [:=> [:cat :any :any] :nil]]}
                             (not task-var) (dissoc 'task)))))))

(defn- funded-world-opts
  "The inference options of a sandbox call. `:grant-microdollars` funds the
   inference from the calling world's wallet (doc/design/speculation.md):
   the particles, forked from this world, split the grant and pay their
   model spend from their share, and what they leave returns when they are
   discarded. It needs `:world-policy :fork` and a world whose savepoint
   session carries the ledger authority (a Run's world); no world has one
   yet, so it is refused. An `:authority` never comes from the sandbox, and
   neither do fork options: `:world-opts` (the systems, rights and snapshots
   foerster forwards to the particles' forks) is the host's, and is refused."
  [opts]
  (when (contains? opts :world-opts)
    (throw (ex-info ":world-opts is not available in the sandbox: the particles' fork options are the host's"
                    {:type ::world-opts-refused})))
  (let [opts (dissoc opts :authority :grant)
        amount (:grant-microdollars opts)]
    (if (nil? amount)
      opts
      (let [;; a Run world's savepoint-session ledger authority: savepoint
            ;; sessions come to Spindel with port step 7, until then no
            ;; world has one
            authority nil]
        (when-not (and (number? amount) (pos? amount))
          (throw (ex-info ":grant-microdollars is a positive number"
                          {:type ::invalid-grant :grant-microdollars amount})))
        (when-not (= :fork (:world-policy opts))
          (throw (ex-info "A grant funds particle worlds forked from this one: pass :world-policy :fork"
                          {:type ::grant-needs-fork :world-policy (:world-policy opts)})))
        (when-not authority
          (throw (ex-info "This world has no budget to grant from (it is not a Run's world; funding particles from a Run's budget comes with port step 7)"
                          {:type ::no-authority})))
        (-> opts
            (dissoc :grant-microdollars)
            (assoc :authority authority
                   :grant {resource/microdollars (bigdec amount)}))))))

(def ^:private foerster-effects
  "The foerster effects agent models call: SCI name -> the name foerster
   registered it under (`spindel/register-effect!`; foerster.core re-registers
   the modelling primitives under its own names)."
  (merge (into {} (for [n '[choose sample observe factor deterministic]]
                    [(symbol "org.replikativ.foerster.effects" (name n))
                     (symbol "org.replikativ.foerster.effects" (name n))]))
         (into {} (for [n '[sample observe factor deterministic]]
                    [(symbol "infer" (name n)) (symbol "org.replikativ.foerster.core" (name n))]))))

(defn add-inference-ns!
  "Add probabilistic programming primitives to SCI context.

   Makes choose/sample/observe/factor/deterministic effects of SCI bodies.
   A model is a fn of no arguments returning a task (sample/observe need a
   task body); each particle calls it in its own world:

     (defn my-model []
       (task
         (let [p (sample (dist/beta 1 1))]
           (observe (dist/flip p) true)
           p)))

   And run inference with:

     (task
       (let [measure (await (infer/smc-infer my-model 100))]
         (infer/values measure)))

   Inference runs in fresh worlds (`:world-policy :fresh`) unless asked
   otherwise. A fresh world has no room state: a model there that calls a
   sandbox capability fails (`dvergr.runtime.ctx/selected-world`), and a
   registered Yggdrasil system is absent. A model that needs room state asks
   for `:world-policy :fork`: each particle then executes in a frozen
   canonical Yggdrasil world and only its immutable result projection
   survives; particle worlds are discarded before the inference Spin
   completes. A fork per particle costs about three times as much.

   Namespaces added:
   - dist/   — foerster distributions: every constructor of foerster.dist
               (normal, uniform, uniform-discrete, gamma (shape, SCALE), beta,
               poisson, binomial, categorical, dirichlet, mvn, student-t, …,
               and the wrappers truncated, censored, zero-inflated, hurdle)
   - infer/  — smc-infer, importance-sampling, kernel-infer, steer, query, predict,
               and sample, observe, factor, deterministic as in foerster.core:
               (require '[infer :refer [sample observe factor]])
   - org.replikativ.foerster.effects/ — sample, observe, choose, factor
     (`(factor w :barrier true)` resamples there), deterministic

   The effects are foerster's registered effects, exposed with
   `spindel.sci/expose-effect!` (port step 6c): bodies compiled after this see
   them; `infer` and `org.replikativ.foerster.effects` become read-only to
   SCI code (no `def`, `ns-unmap` or reload there), the host still adds to
   them.

   NOTE: needs an interpreter with spindel.sci installed (`sandbox/create-interpreter`)."
  [sci-ctx]
  ;; Distribution constructors (foerster.dist: raster's names and
  ;; parameterizations; gamma's second parameter is the scale)
  (sci/add-namespace! sci-ctx 'dist
                      (let [d (find-ns 'org.replikativ.foerster.dist)]
                        (into {} (map (fn [sym] [sym @(ns-resolve d sym)]))
                              '[normal uniform exponential gamma gamma-mean-sd beta
                                poisson negative-binomial binomial beta-binomial
                                bernoulli bernoulli-logit binomial-logit flip
                                discrete categorical uniform-discrete dirichlet
                                mvn student-t half-student-t chi-squared
                                log-normal half-normal cauchy half-cauchy weibull
                                laplace inverse-gamma gumbel zero-sum-normal
                                truncated censored zero-inflated hurdle])))

  ;; Inference runners — these take/return Spins and compose with await in Spin
  ;; bodies. Fresh worlds by default: they cannot reach the ambient room (a
  ;; capability call fails there, see dvergr.runtime.ctx/selected-world),
  ;; and a fork per particle costs about three times as much. A model that
  ;; needs room state asks for :world-policy :fork.
  (let [world-opts  (fn [opts]
                      (funded-world-opts (merge {:world-policy :fresh} (or opts {}))))
        ;; each particle calls the model in its own world :
        ;; a model is a fn of no arguments returning a task (its effects
        ;; need a task body; a computation body refuses them)
        model (fn [m]
                (if (and (ifn? m) (not (spindel/handle? m)))
                  m
                  (throw (ex-info "A model is a function of no arguments that returns a task, e.g. (infer/smc-infer (fn [] (task ...)) 100): each particle runs it in its own world"
                                  {:type ::model-not-a-function}))))]
    (sci/add-namespace!
     sci-ctx 'infer
     (doc/with-docs
       {'smc-infer (fn
                     ([m particles]
                      (posterior-spin
                       (foerster/smc-infer (model m) particles (world-opts nil))))
                     ([m particles opts]
                      (posterior-spin
                       (foerster/smc-infer (model m) particles (world-opts opts)))))
        'importance-sampling
        (fn
          ([m particles]
           (posterior-spin
            (foerster/importance-sampling (model m) particles (world-opts nil))))
          ([m particles opts]
           (posterior-spin
            (foerster/importance-sampling (model m) particles (world-opts opts)))))
        'kernel-infer
        (fn
          ([m kernel particles]
           (posterior-spin
            (foerster/kernel-infer (model m) kernel particles (world-opts nil))))
          ([m kernel particles opts]
           (posterior-spin
            (foerster/kernel-infer (model m) kernel particles (world-opts opts)))))
        'steer       (fn [opts] (fn [] (steer/model opts)))
        'query       posterior-query
        'predict     posterior-predict
        'values      :posterior/values
        'log-weights :posterior/log-weights
        'ess         :posterior/ess
        'worlds      :posterior/worlds}
       '{smc-infer [([model particles] [model particles opts]) "Run SMC over `model`, a fn of no arguments returning a task (each particle calls it in its own world), in fresh worlds by default; pass {:world-policy :fork} for a model that needs room state. :grant-microdollars (funding the particles from this Run's budget) is not available yet and is refused, as is :world-opts (fork options are the host's)."]
         importance-sampling [([model particles] [model particles opts]) "Run importance sampling with canonical particle worlds by default."]
         kernel-infer [([model kernel particles] [model kernel particles opts]) "Run a Spindel inference kernel with canonical particle worlds by default."]
         steer [([{:keys [init step value reward done? max-steps]}]) "A model that steers a process by SMC: `step` (state → next state, a spin or value; its randomness — a model call, a tool — is the proposal), `value` (state → log ψ, the reward to come: a verifier, judge or process reward), `reward` (final state → log potential), `done?`. Targets p(trajectory)·exp(reward); resamples at every step on the twist log ψ_t − log ψ_{t−1}. Run it with smc-infer, e.g. (infer/smc-infer (infer/steer {...}) 8 {:resampling :stratified})."]
         query [([posterior query-fn]) "Compute numeric posterior statistics from portable program results."]
         predict [([posterior pred-fn samples]) "Resample portable posterior values and apply pred-fn; execution contexts never enter SCI."]
         values [([posterior]) "Return each particle's portable program result in posterior order."]
         log-weights [([measure]) "Return posterior particle log weights."]
         ess [([measure]) "Return effective sample size."]
         worlds [([measure]) "Return portable canonical world descriptors retained in posterior projections; never live settlement handles."]})))
  ;; after the host entries: an exposed effect's namespace is read-only to
  ;; SCI code, the host still adds to it
  (doseq [[sci-sym registered] foerster-effects]
    (spindel-sci/expose-effect! sci-ctx sci-sym registered))
  sci-ctx)

(defonce ^:private foerster-sessions
  ;; sci env → {:namespaces foerster.sandbox maps :jobs atom}: the job
  ;; registry and seed sequence belong to one interpreter, survive its
  ;; rebinds, and are not shared with its forks (a fork has its own env)
  (java.util.Collections/synchronizedMap (java.util.WeakHashMap.)))

(def ^:private dvergr-infer
  "dvergr's own infer/ entries (`add-inference-ns!`), which keep their meaning."
  '#{smc-infer importance-sampling kernel-infer steer query predict values log-weights ess worlds
     sample observe factor deterministic})

(def ^:private foerster-limits
  "What one call may ask of the host (foerster.sandbox): particles or
  iterations × chains, and optimizer target evaluations."
  {:max-work 200000 :max-optimizer-work 10000000})

(defn install-foerster!
  "The `:foerster/inference` sandbox extension (`dvergr.sandbox.extensions`):
   `add-inference-ns!`, plus foerster's sandbox namespaces — `infer/run` and
   background jobs (`infer/start` …) over importance sampling, SMC, MH, RMH
   and NUTS, `model/` blocks, `opt/` (MAP, Laplace, Pathfinder), `diag/` and
   `lp/` — as plain data across the boundary. Particle runs default to
   `:world-policy :fresh`, as the `infer/` runners do; Markov chains always
   run in fresh worlds."
  [sci-ctx execution-ctx]
  (add-inference-ns! sci-ctx)
  (let [namespaces foerster-sandbox/namespaces
        docs foerster-sandbox/docs
        nss (locking foerster-sessions
              (:namespaces
               (or (.get foerster-sessions (:env sci-ctx))
                   (let [;; weak: a job is reachable through its spawned spin while
                         ;; it runs, and needs no keeping once it is done
                         jobs (java.util.Collections/synchronizedSet
                               (java.util.Collections/newSetFromMap (java.util.WeakHashMap.)))
                         session {:jobs jobs
                                  :namespaces (namespaces (assoc foerster-limits
                                                                 :world-policy :fresh
                                                                 :on-start #(.add jobs %)))}]
                     (.put foerster-sessions (:env sci-ctx) session)
                     session))))]
    ;; installed over whatever a parent interpreter's fork carried over: the
    ;; jobs of this interpreter are its own
    (doseq [[ns-sym ns-map] nss
            :let [ns-map (cond-> ns-map (= 'infer ns-sym) (#(apply dissoc % dvergr-infer)))]]
      (sci/add-namespace! sci-ctx ns-sym
                          (doc/with-docs ns-map (apply dissoc (get docs ns-sym) dvergr-infer))))
    sci-ctx))

(defn adopt-foerster-session!
  "`new`, an `sci/fork` of `old`, took `old`'s place (`interpreters/replace!`,
   a staged extension install): the background jobs `old` started — and
   those `new` starts through the namespaces it inherited, whose job set is
   `old`'s — are `new`'s to cancel on its release."
  [old new]
  (locking foerster-sessions
    (when-let [session (.get foerster-sessions (:env old))]
      (.remove foerster-sessions (:env old))
      (if-let [mine (.get foerster-sessions (:env new))]
        (let [^java.util.Set jobs (:jobs mine)]
          (.addAll jobs (locking (:jobs session) (vec (:jobs session))))
          ;; the inherited namespaces keep adding to `old`'s set
          (.put foerster-sessions (:env new)
                (assoc mine :also (conj (vec (:also mine)) (:jobs session)))))
        (.put foerster-sessions (:env new) session))))
  nil)

(defn release-foerster!
  "Cancel the background inference jobs `sci-ctx` started (its release)."
  [sci-ctx]
  (when-let [{:keys [jobs also]} (locking foerster-sessions
                                   (let [s (.get foerster-sessions (:env sci-ctx))]
                                     (.remove foerster-sessions (:env sci-ctx))
                                     s))]
    (let [cancel-job! foerster-sandbox/cancel-job!]
      (doseq [js (cons jobs also)
              job (locking js (vec js))]
        (try (cancel-job! job) (catch Throwable _ nil))))))
