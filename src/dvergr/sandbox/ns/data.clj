(ns dvergr.sandbox.ns.data
  "SCI injectors — spindel sync/combinators/signals,
   and probabilistic inference. Split out of dvergr.sandbox (Phase 4)."
  (:require [dvergr.runtime.allocation :as allocation] [dvergr.substrate.load :as load]
            [sci.core :as sci]
            [dvergr.agent.roster :as roster]
            [dvergr.resource :as resource]
            [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.sandbox.ns.doc :as doc]
            [dvergr.sandbox.work :as sandbox-work]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.v2.core :as v2]
            [org.replikativ.spindel.v2.combinators :as comb]
            [org.replikativ.spindel.incremental.interval :as iv]
            [org.replikativ.spindel.engine.core :as rtc]
            [org.replikativ.spindel.engine.protocols :as rtp]
            [org.replikativ.spindel.effects.await :as sp-await]
            [org.replikativ.spindel.spin.cps :as sp]
            [org.replikativ.spindel.core :as sync]))

(defn- portable-posterior
  "Project a native Spindel measure before it crosses into SCI. Execution
   contexts and their process-local executors deliberately do not survive."
  [measure]
  (let [measure-ns  (find-ns 'org.replikativ.foerster.measure)
        contexts    (@(ns-resolve measure-ns 'get-contexts) measure)
        value-of    @(ns-resolve measure-ns 'get-value)
        log-weights (vec (@(ns-resolve measure-ns 'get-log-weights) measure))
        values      (mapv value-of contexts)
        worlds      (@(ns-resolve measure-ns 'world-descriptors) measure)
        posterior   {:posterior/values values
                     :posterior/log-weights log-weights
                     :posterior/weights
                     (@(ns-resolve measure-ns 'normalize-log-weights) log-weights)
                     :posterior/ess
                     (@(ns-resolve measure-ns 'effective-sample-size) measure)
                     :posterior/log-marginal
                     (@(ns-resolve measure-ns 'log-marginal) measure)
                     :posterior/worlds worlds}]
    (when-not (roster/data-value? posterior)
      (throw (ex-info "Inference result is not portable data"
                      {:type ::non-portable-posterior})))
    posterior))

(defn- posterior-spin [native-spin]
  (sp/spin
   (portable-posterior (sp-await/await native-spin))))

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
  (let [measure-ns (find-ns 'org.replikativ.foerster.measure)
        indices    (@(ns-resolve measure-ns 'systematic-resample)
                    (:posterior/weights posterior) samples)
        values     (:posterior/values posterior)]
    (mapv #(pred-fn (nth values %)) indices)))

(defn- in-current
  "`(f world & args)` in the world the calling code acts in: the slice's in a
   body, else `v2/*world*` (bound by the evaluation)."
  [f]
  (fn [& args] (apply f (v2/current-world) args)))

(defn add-spindel-extras-ns!
  "Expose engine v2 coordination primitives to SCI (port step 6c):

   - `sync`         — deferred, deliver!, mailbox, post!, semaphore, release!,
                      permits, stream, append!, close! (`await`, `take!` and
                      `acquire!` act on them in a body)
   - `spindel.comb` — org.replikativ.spindel.v2.combinators: parallel, race,
                      timeout, sleep, attempt, absolve, debounce, throttle
   - `spindel.sig`  — signal, value, write!, swap! (in a body
                      `(value (track s))` reads it)
   - `spindel.work` — room-owned latest/serial/busy/parallel admission
                      (`dvergr.sandbox.work`)

   Creations act in the current world: the slice's in a body, else the
   world the evaluation binds."
  ([sci-ctx spindel-ctx]
   (add-spindel-extras-ns! sci-ctx spindel-ctx {}))
  ([sci-ctx spindel-ctx {:keys [room-id room-incarnation ceiling world-binding]}]
   (let [create-work (fn [strategy opts work-fn]
                       ;; starts work in the room: a host operation (Q-6c-6)
                       (host/refuse-in-body! (str "spindel.work/" (name strategy)) {})
                       (let [binding (when world-binding (world-binding))]
                         (sandbox-work/create!
                          (or (:room-runtime-id binding) room-id)
                          (or (:room-incarnation binding) room-incarnation)
                          (runtime-ctx/selected-world spindel-ctx)
                          ceiling strategy opts work-fn)))
         work-fns (fn [strategy]
                    (fn ([work-fn] (create-work strategy {} work-fn))
                      ([opts work-fn] (create-work strategy opts work-fn))))
         task-var (allocation/call-with-scope
                   #(sci/eval-string* sci-ctx "(var org.replikativ.spindel.v2.core/task)"))]
     (sci/add-namespace! sci-ctx 'sync
                         (doc/with-docs
                           {'deferred  (in-current v2/deferred)
                            'deliver!  v2/deliver!
                            'mailbox   (in-current v2/mailbox)
                            'post!     v2/post!
                            'semaphore (fn [n] (v2/semaphore (v2/current-world) n))
                            'release!  v2/sem-release!
                            'permits   v2/permits
                            'stream    (in-current v2/stream)
                            'append!   v2/append!
                            'close!    v2/close!}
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
                            'sleep    comb/sleep
                            'attempt  comb/attempt
                            'absolve  comb/absolve
                            'debounce comb/debounce
                            'throttle comb/throttle}
                           '{parallel [([& hs]) "A computation of the vector of the values of hs, failing on the first error."]
                             race     [([& hs]) "A task of the first completion of hs (errors included). It never cancels a task passed in; a losing computation only loses demand. To race hired Runs with cancellation use dvergr.agent/race-runs."]
                             timeout  [([h ms fallback]) "A task of h's value, or fallback after ms. Like race, it does not cancel a task passed in."]
                             sleep    [([ms] [ms value]) "A computation that settles with value (nil) after ms."]
                             attempt  [([h]) "A computation that always succeeds, with a 0-argument fn that returns h's value or throws its error."]
                             absolve  [([h]) "The inverse of attempt: a computation of calling the fn h delivers."]
                             debounce [([source ms]) "A computation that waits ms, then delivers source's value."]
                             throttle [([source max-hz merge-fn]) "A computation that waits 1000/max-hz ms, then delivers (merge-fn nil value)."]}))
     (sci/add-namespace! sci-ctx 'spindel.sig
                         (doc/with-docs
                           {'signal (in-current v2/signal)
                            'value  iv/get-new
                            'write! v2/write!
                            'swap!  v2/swap-changed?}
                           '{signal [([v]) "A signal with initial value v: in a body (track s) returns an Interval, (spindel.sig/value (track s)) its current value; write it with write!/swap!."]
                             value  [([interval]) "The current value of the Interval track returns."]
                             write! [([s v]) "Set the signal's value."]
                             swap!  [([s f & args]) "Apply f to the signal's value; returns whether it changed."]}))
     (sci/add-namespace! sci-ctx 'spindel.work
                         (doc/with-docs
                           {'latest     (work-fns :latest)
                            'serial     (work-fns :serial)
                            'busy       (work-fns :busy)
                            'parallel   (work-fns :parallel)
                            'controller (fn ([work-fn] (create-work :serial {} work-fn))
                                          ([opts work-fn] (create-work (:strategy opts :serial) (dissoc opts :strategy) work-fn)))
                            'task       task-var
                            'submit!    sandbox-work/submit!
                            'snapshot   sandbox-work/snapshot
                            'completion sandbox-work/completion
                            'close!     sandbox-work/close!
                            'cancel!    sandbox-work/cancel!
                            'events     sandbox-work/not-ported
                            'next-event sandbox-work/not-ported
                            'untap!     sandbox-work/not-ported}
                           '{latest      [([work-fn] [opts work-fn]) "Switch-to-latest admission: a new value cancels the running item; the replacement starts once it has ended."]
                             serial      [([work-fn] [opts work-fn]) "FIFO admission, one item at a time, bounded waiting :capacity."]
                             busy        [([work-fn] [opts work-fn]) "Exhaust admission: a value arriving while an item runs or waits is dropped."]
                             parallel    [([work-fn] [opts work-fn]) "FIFO admission with up to :concurrency items at a time."]
                             controller  [([work-fn] [opts work-fn]) "Admission with explicit :strategy (:latest :serial :busy :parallel)."]
                             task        [([& body]) "org.replikativ.spindel.v2.core/task: the work fn returns a task (or computation, or a plain value) per item."]
                             submit!     [([controller value] [controller id value]) "Hand a value to the controller without waiting; its id, or nil when closed or full."]
                             snapshot    [([controller]) "Counters and lifecycle (:work/active :work/queued … :terminal?), no live handles."]
                             completion  [([controller]) "The controller's task: await it to join its end (passive)."]
                             close!      [([controller]) "Stop admission; accepted values still run, then it ends."]
                             cancel!     [([controller]) "Stop admission, drop waiting values, cancel running items."]
                             events      [([controller]) "Not available on this engine (event taps); use completion and snapshot."]
                             next-event  [([source]) "Not available on this engine."]
                             untap!      [([controller source]) "Not available on this engine."]})))))

(defn- funded-world-opts
  "The inference options of a sandbox call. `:grant-microdollars` funds the
   inference from the calling world's wallet (doc/design/speculation.md):
   the particles, forked from this world, split the grant and pay their
   model spend from their share, and what they leave returns when they are
   discarded. It needs `:world-policy :fork` and a world whose savepoint
   session carries the ledger authority (a Run's world). An `:authority`
   never comes from the sandbox."
  [opts]
  (let [opts (dissoc opts :authority :grant)
        amount (:grant-microdollars opts)]
    (if (nil? amount)
      opts
      (let [authority (some-> rtc/*execution-context*
                              (rtp/get-state [:savepoint/session])
                              :scope deref :authority)]
        (when-not (and (number? amount) (pos? amount))
          (throw (ex-info ":grant-microdollars is a positive number"
                          {:type ::invalid-grant :grant-microdollars amount})))
        (when-not (= :fork (:world-policy opts))
          (throw (ex-info "A grant funds particle worlds forked from this one: pass :world-policy :fork"
                          {:type ::grant-needs-fork :world-policy (:world-policy opts)})))
        (when-not authority
          (throw (ex-info "This world has no budget to grant from (it is not a Run's world)"
                          {:type ::no-authority})))
        (-> opts
            (dissoc :grant-microdollars)
            (assoc :authority authority
                   :grant {resource/microdollars (bigdec amount)}))))))

(defn- install-infer-effects!
  "sample, observe, factor and deterministic in the sandbox's infer/, as
   foerster.core re-exports them outside: a model needs one require besides
   the distributions, `(require '[infer :refer [sample observe factor]])`.
   They are named SCI vars (the CPS transform resolves a call to its var's
   qualified name) with breakpoints dispatching to foerster's effects, like
   their org.replikativ.foerster.effects names (`add-inference-ns!`)."
  [sci-ctx]
  (allocation/call-with-scope (fn [] (sci/eval-string* sci-ctx
                                                       "(in-ns 'infer)
     (defn sample [& _] (throw (ex-info \"sample called outside spin context\" {})))
     (defn observe [& _] (throw (ex-info \"observe called outside spin context\" {})))
     (defn factor [& _] (throw (ex-info \"factor called outside spin context\" {})))
     (defn deterministic [& _] (throw (ex-info \"deterministic called outside spin context\" {})))
     (in-ns 'is.simm.partial-cps.async)
     (def breakpoints
       (assoc breakpoints
         'infer/sample        'is.simm.partial-cps.async/sample-bp
         'infer/observe       'is.simm.partial-cps.async/observe-bp
         'infer/factor        'is.simm.partial-cps.async/factor-bp
         'infer/deterministic 'is.simm.partial-cps.async/deterministic-bp))
     (in-ns 'user)"))))

(defn add-inference-ns!
  "Add probabilistic programming primitives to SCI context.

   Extends the SCI spin macro's breakpoints to recognise choose/sample/observe
   as CPS effects (same mechanism as await).  After calling this, agents can
   write probabilistic models directly inside (spin ...) forms:

     (spin
       (let [p (sample (dist/beta 1 1))]
         (observe (dist/flip p) true)
         p))

   And run inference with:

     (spin
       (let [measure (await (infer/smc-infer (my-model) 100))]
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
     (`(factor w :barrier true)` resamples there), deterministic (as CPS
     breakpoints)

   NOTE: must be called AFTER fork-for-session (needs the SCI spin/await context)."
  [sci-ctx]
  ;; Load JVM-side namespaces (auto-registers effects on load)
  (require '[org.replikativ.foerster.effects])
  (require '[org.replikativ.foerster.core :as infer*])
  (require '[org.replikativ.foerster.measure   :as measure*])
  (require '[org.replikativ.spindel.engine.effects      :as eff*])
  (require '[org.replikativ.foerster.dist :as dist*])
  (require '[org.replikativ.foerster.steer :as steer*])

  ;; Inject dispatch-symbol-call as a native function accessible from SCI code.
  ;; Also add it to the org.replikativ.spindel.engine.effects namespace for
  ;; use in the generated CPS code (handler bodies reference it by qualified symbol).
  (sci/add-namespace! sci-ctx 'org.replikativ.spindel.engine.effects
                      {'dispatch-symbol-call @(resolve 'org.replikativ.spindel.engine.effects/dispatch-symbol-call)})

  ;; Define sample/observe/choose as proper SCI vars using defn so that SCI's
  ;; (resolve sym) returns a Var whose (meta v) has :name/:ns.
  ;; ioc/var-name relies on (meta (resolve sym)) to get the fully-qualified symbol
  ;; for breakpoint lookup — plain functions added via sci/add-namespace! lack
  ;; this metadata and are invisible to the CPS transformer.
  (allocation/call-with-scope (fn [] (sci/eval-string* sci-ctx
                                                       "(ns org.replikativ.foerster.effects)
     (defn choose [& _] (throw (ex-info \"choose called outside spin context\" {})))
     (defn sample [& _] (throw (ex-info \"sample called outside spin context\" {})))
     (defn observe [& _] (throw (ex-info \"observe called outside spin context\" {})))
     (defn factor [& _] (throw (ex-info \"factor called outside spin context\" {})))
     (defn deterministic [& _] (throw (ex-info \"deterministic called outside spin context\" {})))")))

  ;; Extend pcps-async/breakpoints inside SCI so the spin macro CPS-transforms
  ;; calls to sample/observe/choose (mirrors how spindel's await was wired in macro.clj).
  ;;
  ;; IMPORTANT: breakpoints values must be SYMBOLS pointing to named SCI vars, not
  ;; function values. invert-impl calls (resolve <value-from-breakpoints>) expecting
  ;; a symbol.  We define named handler fns (choose-bp, sample-bp, observe-bp) in
  ;; the is.simm.partial-cps.async namespace and store their symbols.
  (allocation/call-with-scope (fn [] (sci/eval-string* sci-ctx
                                                       "(in-ns 'is.simm.partial-cps.async)

     (defn choose-bp [_ r e]
       (fn [args]
         `(let [resolve# (fn [v#] (is.simm.partial-cps.async/invoke-continuation ~r v#))
                reject#  (fn [err#] (is.simm.partial-cps.async/invoke-continuation ~e err#))
                spin-id# org.replikativ.spindel.engine.core/*spin-id*]
            (org.replikativ.spindel.engine.effects/dispatch-symbol-call
              org.replikativ.spindel.engine.core/*execution-context*
              'org.replikativ.foerster.effects/choose
              [~@args]
              spin-id#
              \"infer\"
              resolve#
              reject#))))

     (defn sample-bp [_ r e]
       (fn [args]
         `(let [resolve# (fn [v#] (is.simm.partial-cps.async/invoke-continuation ~r v#))
                reject#  (fn [err#] (is.simm.partial-cps.async/invoke-continuation ~e err#))
                spin-id# org.replikativ.spindel.engine.core/*spin-id*]
            (org.replikativ.spindel.engine.effects/dispatch-symbol-call
              org.replikativ.spindel.engine.core/*execution-context*
              'org.replikativ.foerster.effects/sample
              [~@args]
              spin-id#
              \"infer\"
              resolve#
              reject#))))

     (defn observe-bp [_ r e]
       (fn [args]
         `(let [resolve# (fn [v#] (is.simm.partial-cps.async/invoke-continuation ~r v#))
                reject#  (fn [err#] (is.simm.partial-cps.async/invoke-continuation ~e err#))
                spin-id# org.replikativ.spindel.engine.core/*spin-id*]
            (org.replikativ.spindel.engine.effects/dispatch-symbol-call
              org.replikativ.spindel.engine.core/*execution-context*
              'org.replikativ.foerster.effects/observe
              [~@args]
              spin-id#
              \"infer\"
              resolve#
              reject#))))

     (defn factor-bp [_ r e]
       (fn [args]
         `(let [resolve# (fn [v#] (is.simm.partial-cps.async/invoke-continuation ~r v#))
                reject#  (fn [err#] (is.simm.partial-cps.async/invoke-continuation ~e err#))
                spin-id# org.replikativ.spindel.engine.core/*spin-id*]
            (org.replikativ.spindel.engine.effects/dispatch-symbol-call
              org.replikativ.spindel.engine.core/*execution-context*
              'org.replikativ.foerster.effects/factor
              [~@args]
              spin-id#
              \"infer\"
              resolve#
              reject#))))

     (defn deterministic-bp [_ r e]
       (fn [args]
         `(let [resolve# (fn [v#] (is.simm.partial-cps.async/invoke-continuation ~r v#))
                reject#  (fn [err#] (is.simm.partial-cps.async/invoke-continuation ~e err#))
                spin-id# org.replikativ.spindel.engine.core/*spin-id*]
            (org.replikativ.spindel.engine.effects/dispatch-symbol-call
              org.replikativ.spindel.engine.core/*execution-context*
              'org.replikativ.foerster.effects/deterministic
              [~@args]
              spin-id#
              \"infer\"
              resolve#
              reject#))))

     (def breakpoints
       (assoc breakpoints
         'org.replikativ.foerster.effects/choose  'is.simm.partial-cps.async/choose-bp
         'org.replikativ.foerster.effects/sample  'is.simm.partial-cps.async/sample-bp
         'org.replikativ.foerster.effects/observe 'is.simm.partial-cps.async/observe-bp
         'org.replikativ.foerster.effects/factor  'is.simm.partial-cps.async/factor-bp
         'org.replikativ.foerster.effects/deterministic 'is.simm.partial-cps.async/deterministic-bp))")))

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
  (let [smc*        @(resolve 'org.replikativ.foerster.core/smc-infer)
        importance* @(resolve 'org.replikativ.foerster.core/importance-sampling)
        kernel*     @(resolve 'org.replikativ.foerster.core/kernel-infer)
        steer*      @(resolve 'org.replikativ.foerster.steer/model)
        world-opts  (fn [opts]
                      (funded-world-opts (merge {:world-policy :fresh} (or opts {}))))]
    (sci/add-namespace!
     sci-ctx 'infer
     (doc/with-docs
       {'smc-infer (fn
                     ([model particles]
                      (posterior-spin
                       (smc* model particles (world-opts nil))))
                     ([model particles opts]
                      (posterior-spin
                       (smc* model particles (world-opts opts)))))
        'importance-sampling
        (fn
          ([model particles]
           (posterior-spin
            (importance* model particles (world-opts nil))))
          ([model particles opts]
           (posterior-spin
            (importance* model particles (world-opts opts)))))
        'kernel-infer
        (fn
          ([model kernel particles]
           (posterior-spin
            (kernel* model kernel particles (world-opts nil))))
          ([model kernel particles opts]
           (posterior-spin
            (kernel* model kernel particles (world-opts opts)))))
        'steer       (fn [opts] (steer* opts))
        'query       posterior-query
        'predict     posterior-predict
        'values      :posterior/values
        'log-weights :posterior/log-weights
        'ess         :posterior/ess
        'worlds      :posterior/worlds}
       '{smc-infer [([model particles] [model particles opts]) "Run SMC, in fresh worlds by default; pass {:world-policy :fork} for a model that needs room state. With :grant-microdollars n (and :world-policy :fork) the particles split n microdollars of this Run's budget and pay their model calls from their share."]
         importance-sampling [([model particles] [model particles opts]) "Run importance sampling with canonical particle worlds by default."]
         kernel-infer [([model kernel particles] [model kernel particles opts]) "Run a Spindel inference kernel with canonical particle worlds by default."]
         steer [([{:keys [init step value reward done? max-steps]}]) "A model that steers a process by SMC: `step` (state → next state, a spin or value; its randomness — a model call, a tool — is the proposal), `value` (state → log ψ, the reward to come: a verifier, judge or process reward), `reward` (final state → log potential), `done?`. Targets p(trajectory)·exp(reward); resamples at every step on the twist log ψ_t − log ψ_{t−1}. Run it with smc-infer, e.g. (infer/smc-infer (infer/steer {...}) 8 {:resampling :stratified})."]
         query [([posterior query-fn]) "Compute numeric posterior statistics from portable program results."]
         predict [([posterior pred-fn samples]) "Resample portable posterior values and apply pred-fn; execution contexts never enter SCI."]
         values [([posterior]) "Return each particle's portable program result in posterior order."]
         log-weights [([measure]) "Return posterior particle log weights."]
         ess [([measure]) "Return effective sample size."]
         worlds [([measure]) "Return portable canonical world descriptors retained in posterior projections; never live settlement handles."]})))
  (install-infer-effects! sci-ctx))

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
  (binding [rtc/*execution-context* execution-ctx]
    (add-inference-ns! sci-ctx))
  (let [namespaces @(requiring-resolve 'org.replikativ.foerster.sandbox/namespaces)
        docs @(requiring-resolve 'org.replikativ.foerster.sandbox/docs)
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

(defn release-foerster!
  "Cancel the background inference jobs `sci-ctx` started (its release)."
  [sci-ctx]
  (when-let [{:keys [jobs]} (locking foerster-sessions
                              (let [s (.get foerster-sessions (:env sci-ctx))]
                                (.remove foerster-sessions (:env sci-ctx))
                                s))]
    (let [cancel-job! @(requiring-resolve 'org.replikativ.foerster.sandbox/cancel-job!)]
      (doseq [job (locking jobs (vec jobs))] (try (cancel-job! job) (catch Throwable _ nil))))))
