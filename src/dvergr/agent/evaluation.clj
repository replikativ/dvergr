(ns dvergr.agent.evaluation
  "Algorithm-neutral execution of verified EnvironmentDefs.

   Evaluation does not introduce another scheduler, world, or inference model.
   `evaluate` returns a task which admits an ordinary isolated Run, observes
   its durable outcome, invokes a matching host-owned verifier, and produces
   an attempt receipt. Parallelism, races, quorums, and later inference
   policies compose these tasks with Spindel's `await-all`/`await-any` and
   semaphores; cancelling an evaluation is cancelling its task (K1), and it
   has stopped once that task joined (K3)."
  (:require [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as host-scope]
            [clojure.string :as str]
            [dvergr.agent.environment :as environment]
            [dvergr.effects :as effects]
            [dvergr.sandbox.extensions :as extensions]
            [dvergr.artifact :as artifact]
            [dvergr.agent.attempt :as attempt]
            [dvergr.discourse :as d]
            [dvergr.agent.experiment.funding :as funding]
            [dvergr.agent.program :as program]
            [dvergr.agent.run :as run]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.spend :as spend]
            [dvergr.resource.statement :as statement]
            [dvergr.resource :as resource]
            [dvergr.room.registry :as registry]
            [dvergr.rooms.forks :as forks]
            [dvergr.substrate.systems :as systems]
            [hasch.core :as hasch]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [replikativ.logging :as log]))

(defrecord Evaluator [ref observe verify capture tier])

(def trust-tiers
  "Who vouches for a verifier, weakest last. `:trusted` verifiers ship with
   the host; `:room` verifiers were authored in a Room and vetted; `:ad-hoc`
   ones are unvetted. The tier is recorded on every receipt
   (`:verifier-trust` in its metrics), so a reward is never read without it."
  [:trusted :room :ad-hoc])
(defrecord WorldSetup [ref prepare checkpoints])
(defrecord Protocol [ref run limit-keys inputs])

(defn- remaining-ms [deadline-nanos]
  ;; Ceiling avoids expiring a still-positive sub-millisecond remainder.
  (max 0 (long (Math/ceil (/ (- deadline-nanos (System/nanoTime)) 1000000.0)))))

(defn- error-summary [error]
  (when error
    (try
      (let [message (or (ex-message error) "Native operation failed")]
        (cond-> {:class (.getName (class error))
                 :message (subs message 0 (min 512 (count message)))}
          (keyword? (:type (ex-data error))) (assoc :type (:type (ex-data error)))))
      (catch Throwable _
        {:class "java.lang.Throwable" :message "Native error details unavailable"}))))

;; ---------------------------------------------------------------------------
;; Checkpoint worlds: a layer fork at checkpoint bases, discarded after use

(def ^:private checkpoint-discard-deadline-ms
  "The one deadline of a checkpoint world's discard (its close)."
  30000)

;; [room id, cleanup token] -> the layer Fork whose discard did not finish:
;; held for `recover-native-cleanup!` (process-local)
(defonce ^:private held-cleanups (atom {}))

(defn- discard-checkpoint-world!
  "Discard `fork` with one deadline; nil when it is discarded and cleaned,
   else the error (the record stays `:incomplete` or its cleanup `:failed`
   or `:pending`, for `ygg/recover!`)."
  [fork]
  (try
    (let [{:keys [status cleanup]} (ygg/discard! fork {:deadline-ms checkpoint-discard-deadline-ms})]
      (when-not (and (= :discarded status) (not (#{:failed :pending} cleanup)))
        (ex-info "Checkpoint world discard did not finish"
                 {:type ::checkpoint-discard-incomplete :status status :cleanup cleanup})))
    (catch Throwable t t)))

(defn recover-native-cleanup!
  "HOST-only retry of a retained checkpoint world's cleanup, by its cleanup
   token: `ygg/recover!` of the layer fork whose discard did not finish (an
   `:incomplete` discard resumes, a failed cleanup reruns). Never exposed to
   SCI. True once the world is discarded and cleaned."
  [room token]
  (host/refuse-in-body! "evaluation/recover-native-cleanup!" {})
  (let [key [(:id room) token]
        fork (get @held-cleanups key)]
    (when-not fork
      (throw (ex-info "Unknown native cleanup token" {:type ::unknown-native-cleanup :cleanup/token token})))
    (let [error (try
                  (let [{:keys [status cleanup]} (ygg/recover! fork)]
                    (when-not (and (= :discarded status) (not (#{:failed :pending} cleanup)))
                      (ex-info "Checkpoint world discard did not finish"
                               {:type ::checkpoint-discard-incomplete :status status :cleanup cleanup})))
                  (catch Throwable t t))]
      (if error
        (throw (ex-info "Native prediction cleanup still requires recovery"
                        {:type ::native-cleanup-recovery-required :cleanup/token token
                         :cleanup-error (error-summary error)}))
        (do (swap! held-cleanups dissoc key) true)))))

(defn- with-owned-checkpoint-world!
  [purpose room world-parent checkpoints f]
  (when (spindel/in-run?)
    (throw (ex-info "Checkpoint computation must run off the engine drain" {:type ::native-on-drain})))
  (when-not (fn? f) (throw (ex-info "Checkpoint computation requires a host function" {:type ::invalid-native-computation})))
  (let [prediction? (= purpose :input-prediction)
        label (if prediction? "Checkpoint prediction" "Checkpoint fixture construction")
        checkpoints (environment/validate-checkpoints checkpoints)
        token (random-uuid)
        failure (fn [cleanup-error error]
                  (ex-info (str label (if cleanup-error " cleanup remains owned" " failed"))
                           (cond-> {:type (if prediction?
                                            (if cleanup-error ::checkpoint-prediction-cleanup-required ::checkpoint-prediction-failed)
                                            (if cleanup-error ::checkpoint-fixture-cleanup-required ::checkpoint-fixture-failed))
                                    :cleanup/token token
                                    :room/id (:id room) :room/incarnation (:incarnation room)}
                             cleanup-error (assoc :cleanup-error (error-summary cleanup-error))
                             error (assoc (if prediction? :prediction-error :fixture-error)
                                          (error-summary error)))))
        ;; a layer fork of the source world at the checkpoint bases: its
        ;; stores branch from the checkpoints the first time `f` resolves them
        fork (try (systems/fork! (:ctx world-parent)
                                 {:bases (update-vals checkpoints #(hash-map :checkpoint %))
                                  :meta {:purpose purpose :room-id (:id room) :cleanup/token token}})
                  (catch Throwable error (throw (failure nil error))))
        outcome (try
                  {:ok (spindel/with-world (:world fork)
                         (let [value (f)]
                           (when-not (roster/data-value? value)
                             (throw (ex-info (str label " must return portable metadata")
                                             {:type (if prediction? ::non-portable-prediction ::non-portable-fixture)})))
                           value))}
                  (catch Throwable error {:error error}))
        interrupted? (or (Thread/interrupted) (instance? InterruptedException (:error outcome)))
        cleanup-error (discard-checkpoint-world! fork)]
    (when cleanup-error
      (swap! held-cleanups assoc [(:id room) token] fork))
    (when interrupted? (.interrupt (Thread/currentThread)))
    (if (or cleanup-error (:error outcome))
      (throw (failure cleanup-error (:error outcome)))
      (:ok outcome))))

(defn with-checkpoint-world!
  "HOST-only blocking metadata computation in a checkpoint world: a layer
   fork of `world-parent`'s world whose stores start at `checkpoints`, with
   `spindel/with-world` of it while `f` runs, then discarded with one
   deadline. No Run, Room, wallet, preparer or provider dispatch is created.
   A discard that does not finish leaves the fork held under the failure's
   `:cleanup/token` for `recover-native-cleanup!`. Never call in a body."
  [room world-parent checkpoints f]
  (with-owned-checkpoint-world! :input-prediction room world-parent checkpoints f))

(defn with-checkpoint-fixture!
  "HOST-only bounded fixture construction in a temporary checkpoint world (as
   `with-checkpoint-world!`). Returns portable metadata only. Caller retains
   original authorization and source lifetime through the call, preflights
   byte/count bounds and bounds callback execution; this helper does not
   impose those limits itself. Only the temporary fork belongs to this scope:
   persist any external durable pin intent before pin IO, and retain
   uncertain outcomes separately. Never call in a body."
  [room world-parent checkpoints f]
  (with-owned-checkpoint-world! :fixture-construction room world-parent checkpoints f))

(defn make-evaluator
  "Create a process-local trusted evaluator capability.

   `id`, `version`, and optional portable `basis` must exactly match an
   EnvironmentDef verifier reference. `observe` receives durable execution
   facts (`:result :durable :room :world/room :run-id :environment :agent`,
   `:timed-out?` when the Run was cancelled at the environment's deadline,
   `:stopped-by`, the limit that stopped the Run (`stopped-by`: `:timeout`,
   `:program-timeout`, `:model-steps` or `:budget`), and the setup and execution evidence) and returns portable evidence; a
   `:spend` it returns (`dvergr.agent.spend`) is the Attempt's bill on the
   receipt, else the Run's own metrics are; for a Run that ran on a grant
   its cost is the ledger's (`dvergr.resource.statement/reconcile`:
   `:microdollars` what its wallet was charged, `:ledger` the totals), and
   reported usage that cost more than the wallet paid is a fault
   (`::spend-mismatch`, no Attempt). Model calls `observe` makes (a
   judge's) are paid from the observation's own grant (`evaluate`'s
   `:judge-grant`; without one a call that costs is refused) and recorded
   apart, as `:judge-spend` in the receipt's metrics, read from the ledger
   as the Attempt's spend is (`:microdollars` what was paid,
   `:notional-microdollars` what a subscription's calls are worth): the
   experiment's cost, not the candidate's.
   `verify` receives the EnvironmentDef plus that evidence and returns
   `{:checks {keyword boolean} :reward number}`,
   and optionally `:metrics`, a portable map of what it measured (the receipt
   records it under `:metrics :verification`).
   Optional `capture` receives `{:room control-room :world/room work-room
   :run-id uuid :environment EnvironmentDef}` after candidate work and owned
   resource cleanup quiesce, before world settlement (including failure and
   cancellation). It must perform bounded, read-only collection of portable
   data, not execute candidate source or depend on already-closed resources.
   Its result is passed to `observe` as `:execution/evidence`; the observer must
   include it in its returned map to persist it. Capture errors fail
   certification, not the candidate Run. Capture is supervised cleanup and
   must terminate promptly. Capture time counts toward the Run deadline, but
   cancellation does not interrupt cleanup.
   `tier` is one of `trust-tiers` (default `:trusted`: only host code can
   construct an Evaluator; hosts building one from agent-authored source pass
   the weaker tier). Evaluators are deliberately not portable and are never
   exposed to SCI."
  [{:keys [id version basis observe verify capture tier]
    :or {version 1 tier :trusted}}]
  (when-not (some #{tier} trust-tiers)
    (throw (ex-info "Evaluator :tier must be a trust tier"
                    {:type ::invalid-evaluator-tier :tier tier
                     :allowed trust-tiers})))
  (when-not (keyword? id)
    (throw (ex-info "Evaluator :id must be a keyword"
                    {:type ::invalid-evaluator-id :id id})))
  (when-not (and (integer? version) (pos? version))
    (throw (ex-info "Evaluator :version must be a positive integer"
                    {:type ::invalid-evaluator-version :version version})))
  (when-not (fn? observe)
    (throw (ex-info "Evaluator :observe must be a function"
                    {:type ::invalid-observer})))
  (when-not (fn? verify)
    (throw (ex-info "Evaluator :verify must be a function"
                    {:type ::invalid-verifier})))
  (when-not (or (nil? capture) (fn? capture))
    (throw (ex-info "Evaluator :capture must be a function"
                    {:type ::invalid-capture})))
  (when-not (roster/data-value? basis)
    (throw (ex-info "Evaluator :basis must contain only portable data"
                    {:type ::invalid-evaluator-basis :basis basis})))
  (->Evaluator (cond-> {:verifier/id id :verifier/version version}
                 (some? basis) (assoc :verifier/basis basis))
               observe verify capture tier))

(defn make-world-setup
  "Create a process-local trusted preparer for one exact world setup.

   `prepare` runs after the candidate Run and its isolated world exist, but
   before resource allocation or candidate work. This is host work with the
   candidate's world selected with `spindel/with-world`. Its private causal trigger is
   already durable. It receives
   `{:room isolated-work-room :run/id uuid :environment EnvironmentDef}` and may
   transact only against that fork-local world. Its optional return value must
   be portable data and is supplied to the trusted Evaluator observer as
   `:setup/evidence`. Optional HOST :checkpoints select the initial repository
   state before prepare runs and become a distinct :setup/checkpoints reference
   field. The admitting host must retain those origins before admission and
   through cleanup/evidence obligations. Wrappers must explicitly forward the
   checkpoint map as well as compose their basis. The capability itself is
   never portable or exposed to SCI."
  [{:keys [id version basis prepare checkpoints]
    :or {version 1}}]
  (when-not (keyword? id)
    (throw (ex-info "World setup :id must be a keyword"
                    {:type ::invalid-setup-id :id id})))
  (when-not (and (integer? version) (pos? version))
    (throw (ex-info "World setup :version must be a positive integer"
                    {:type ::invalid-setup-version :version version})))
  (when-not (roster/data-value? basis)
    (throw (ex-info "World setup :basis must contain only portable data"
                    {:type ::invalid-setup-basis :basis basis})))
  (when-not (fn? prepare)
    (throw (ex-info "World setup :prepare must be a function"
                    {:type ::invalid-setup-preparer})))
  (let [checkpoints (environment/validate-checkpoints checkpoints)]
    (->WorldSetup (cond-> {:setup/id id :setup/version version}
                    (some? basis) (assoc :setup/basis basis)
                    (seq checkpoints) (assoc :setup/checkpoints checkpoints))
                  prepare checkpoints)))

(defn validate-world-setup
  "Validate a HOST WorldSetup capability without executing its preparer.
   Rebuild its portable reference through the constructor so altered records
   cannot bypass constructor validation or name a different admission policy."
  [setup]
  (when-not (instance? WorldSetup setup)
    (throw (ex-info "Expected a host WorldSetup capability"
                    {:type ::invalid-world-setup})))
  (let [ref (:ref setup)
        rebuilt (make-world-setup
                 {:id (:setup/id ref) :version (:setup/version ref)
                  :basis (:setup/basis ref) :prepare (:prepare setup)
                  :checkpoints (:checkpoints setup)})]
    (when (and (seq (:checkpoints setup)) (not (contains? rebuilt :checkpoints)))
      (throw (ex-info "Installed WorldSetup does not support checkpoint admission"
                      {:type ::unsupported-setup-checkpoints})))
    (when (not= (:checkpoints rebuilt)
                (environment/validate-checkpoints (:setup/checkpoints ref)))
      (throw (ex-info "WorldSetup checkpoint admission does not match its exact reference"
                      {:type ::setup-checkpoint-mismatch})))
    (when-not (= ref (:ref rebuilt))
      (throw (ex-info "WorldSetup does not match its canonical reference"
                      {:type ::invalid-world-setup-reference}))))
  setup)

(defn make-protocol
  "Create a process-local trusted interaction protocol.

   By default a Run interprets its AgentDef's program against one task. An
   environment that names a protocol instead has the Run host an interaction
   in its isolated world, e.g. a conversation between the candidate and an
   environment driver (a simulated counterpart with its own tools and private
   scenario).

   `run` is blocking host work, called under the Run's supervisor with
   `{:control-room :room (the isolated work Room) :run/id :agent (AgentDef)
   :task :limits :max-model-steps :model-scope :cancelled? (fn [])}`. It must
   leave the work Room quiescent (no participants, no live Runs) and return
   the Run's portable value. `:max-model-steps` (an LLM AgentDef's; nil for
   another) is its candidate's model-step bound, the environment's override
   applied; the protocol applies it to the candidate's model calls, never to
   its driver's. A candidate stopped there is returned as
   `dvergr.agent.program/candidate-limit`: the Attempt is then stopped by
   that bound (`:stopped-by :model-steps`, certified by the environment's
   `:on-limit`) and its value is the Run's for the evaluator.
   `limit-keys` names the environment limits this protocol interprets, beyond
   the evaluator's own.

   `inputs` (optional, `(fn [agent])` → portable data) says what the protocol
   resolves at Run start and presents to the candidate `agent`, beyond its
   ref, the AgentDef and the EnvironmentDef: e.g. the system prompt it
   assembles, or the tool schemas it offers. It enters the Attempt's inputs
   id (`dvergr.agent.program/run-inputs`), so a resume re-runs cells made
   when it said something else. The capability is never portable or exposed
   to SCI."
  [{:keys [id version basis run limit-keys inputs]
    :or {version 1 limit-keys #{}}}]
  (when-not (keyword? id)
    (throw (ex-info "Protocol :id must be a keyword"
                    {:type ::invalid-protocol-id :id id})))
  (when-not (and (integer? version) (pos? version))
    (throw (ex-info "Protocol :version must be a positive integer"
                    {:type ::invalid-protocol-version :version version})))
  (when-not (roster/data-value? basis)
    (throw (ex-info "Protocol :basis must contain only portable data"
                    {:type ::invalid-protocol-basis :basis basis})))
  (when-not (fn? run)
    (throw (ex-info "Protocol :run must be a function"
                    {:type ::invalid-protocol-run})))
  (when-not (and (set? limit-keys) (every? keyword? limit-keys))
    (throw (ex-info "Protocol :limit-keys must be a set of keywords"
                    {:type ::invalid-protocol-limit-keys :limit-keys limit-keys})))
  ;; retired spellings (`:on-limit`, a room workflow's `:score-on-limit`):
  ;; no protocol interprets them
  (doseq [[retired use] [[:on-timeout :on-limit] [:score-on-timeout :score-on-limit]]]
    (when (contains? limit-keys retired)
      (throw (ex-info (str "Protocol :limit-keys cannot declare the retired " retired ": use " use)
                      {:type ::retired-limit-key :limit retired :use use}))))
  (when-not (or (nil? inputs) (fn? inputs))
    (throw (ex-info "Protocol :inputs must be a function"
                    {:type ::invalid-protocol-inputs})))
  (->Protocol (cond-> {:protocol/id id :protocol/version version}
                (some? basis) (assoc :protocol/basis basis))
              run limit-keys inputs))

(defn protocol-ref
  "Return the portable exact reference named by a Protocol capability."
  [protocol]
  (:ref protocol))

(defn evaluator-ref
  "Return the portable verifier reference named by an Evaluator capability."
  [evaluator]
  (:ref evaluator))

(defn evaluator-tier
  "The trust tier an Evaluator capability was constructed with."
  [evaluator]
  (:tier evaluator))

(defn world-setup-ref
  "Return the portable exact reference named by a WorldSetup capability."
  [setup]
  (:ref setup))

(defn- require-matching-evaluator! [definition evaluator]
  (when-not (instance? Evaluator evaluator)
    (throw (ex-info "Evaluation requires a host Evaluator capability"
                    {:type ::invalid-evaluator})))
  (let [expected (:environment/verifier definition)
        actual (evaluator-ref evaluator)]
    (when-not (= expected actual)
      (throw (ex-info "Evaluator does not match the EnvironmentDef verifier"
                      {:type ::evaluator-mismatch
                       :expected expected
                       :actual actual}))))
  evaluator)

(defn- require-matching-setup! [definition setup]
  (let [expected (get-in definition [:environment/world :setup])]
    (cond
      (nil? expected)
      (when setup
        (throw (ex-info "Environment without :setup received a WorldSetup"
                        {:type ::unexpected-world-setup
                         :actual (when (instance? WorldSetup setup)
                                   (:ref setup))})))

      (not (instance? WorldSetup setup))
      (throw (ex-info "Environment requires an exact host WorldSetup"
                      {:type ::missing-world-setup :expected expected}))

      (not= expected (:ref setup))
      (throw (ex-info "WorldSetup does not match EnvironmentDef"
                      {:type ::world-setup-mismatch
                       :expected expected :actual (:ref setup)})))
    (when setup (validate-world-setup setup))
    setup))

(defn- require-matching-protocol! [definition protocol]
  (let [expected (get-in definition [:environment/world :protocol])]
    (cond
      (nil? expected)
      (when protocol
        (throw (ex-info "Environment without :protocol received a Protocol"
                        {:type ::unexpected-protocol
                         :actual (when (instance? Protocol protocol)
                                   (:ref protocol))})))

      (not (instance? Protocol protocol))
      (throw (ex-info "Environment requires an exact host Protocol"
                      {:type ::missing-protocol :expected expected}))

      (not= expected (:ref protocol))
      (throw (ex-info "Protocol does not match EnvironmentDef"
                      {:type ::protocol-mismatch
                       :expected expected :actual (:ref protocol)})))
    protocol))

(defn- default-evidence [{:keys [result durable]}]
  {:result (:run/value result)
   :trace
   {:runs [(select-keys durable
                        [:run/id :run/parent :run/caused-by :run/actor
                         :run/status :run/error :run/settlement-status
                         :run/roster :run/agent-version :run/agent-def-hash
                         :run/program-kind :run/interpreter-version])]}})

(defn- execution-identity [agent result durable]
  (let [metrics (:run/metrics result)
        kind (or (:run/program-kind durable)
                 (get-in agent [:agent/program :kind]))
        model-policy (:agent/model-policy agent)
        resolved? (and (:provider metrics) (:model metrics))
        intended? (and (:provider model-policy) (:model model-policy))]
    {:provider (or (:provider metrics) (:provider model-policy) :dvergr)
     :model (or (:model metrics) (:model model-policy) (name kind))
     :metrics
     (merge {:program-kind kind
             :model-resolution (cond resolved? :resolved
                                     intended? :intended
                                     :else :not-applicable)
             :agent-version (or (:run/agent-version durable)
                                (:agent/version agent))
             :agent-def-hash (or (:run/agent-def-hash durable)
                                 (hasch/uuid agent))
             :interpreter-version (or (:run/interpreter-version durable)
                                      program/interpreter-version)}
            (when-let [roster-id (:run/roster durable)]
              {:roster roster-id})
            ;; what the AgentDef's :sandbox names resolved to in this process
            (when-let [ids (seq (:agent/sandbox agent))]
              {:sandbox-extensions (extensions/refs ids)})
            metrics)}))

(defn- positive-timeout! [label value]
  (when-not (and (integer? value) (pos? value))
    (throw (ex-info (str label " must be a positive integer")
                    {:type ::invalid-timeout :label label :value value})))
  value)

(def ^:private default-timeout-ms
  "An environment's deadline when its `:limits` name no `:timeout-ms`."
  120000)

(defn- require-supported-policy! [definition agent protocol]
  (let [limits (:environment/limits definition)
        world (:environment/world definition)
        model-limits (select-keys limits [:max-model-steps :budget-dollars])]
    ;; a persisted EnvironmentDef may name a retired limit; new work may not
    (environment/refuse-retired-limits! limits)
    (when-let [unknown (seq (remove (into #{:timeout-ms :cancel-timeout-ms :on-limit
                                            :max-model-steps :budget-dollars :required-outputs}
                                          (:limit-keys protocol))
                                    (keys limits)))]
      (throw (ex-info "Evaluation environment contains unsupported limits"
                      {:type ::unsupported-evaluation-limits
                       :unknown (set unknown)})))
    ;; what an Attempt stopped by a limit is (`stopped-by`): :fault, re-run;
    ;; :verdict, scored
    (when-not (contains? #{nil :fault :verdict} (:on-limit limits))
      (throw (ex-info "Environment :on-limit must be :fault or :verdict"
                      {:type ::invalid-on-limit :on-limit (:on-limit limits)})))
    (when-let [unknown (seq (remove #{:isolation :settlement :resources :setup
                                      :protocol :effects}
                                    (keys world)))]
      (throw (ex-info
              "Evaluation environment contains unsupported world policy; setup requires a trusted resolver"
              {:type ::unsupported-evaluation-world
               :unknown (set unknown)})))
    ;; the world's effect handlers (dvergr.effects/environment-handlers!)
    (when-let [fx (:effects world)]
      (let [bad (or (seq (remove #{:faults :record :read-only :admit :deny-hosts :allow-hosts :quota-bytes :speculative} (keys fx)))
                    (when-let [hs (:allow-hosts fx)] (when-not (and (coll? hs) (every? string? hs)) [:allow-hosts]))
                    (when-let [q (:quota-bytes fx)] (when-not (pos-int? q) [:quota-bytes]))
                    (when-let [hs (:deny-hosts fx)] (when-not (and (coll? hs) (every? string? hs)) [:deny-hosts]))
                    (seq (remove #{:seed :rate :only :kinds} (keys (:faults fx))))
                    (when-let [r (get-in fx [:faults :rate])]
                      (when-not (and (number? r) (<= 0 r 1)) [:rate]))
                    (seq (remove #{:error :timeout :rate-limit :server-error}
                                 (get-in fx [:faults :kinds]))))]
        (when bad
          (throw (ex-info "Environment :world :effects is not a supported handler configuration"
                          {:type ::unsupported-world-effects :effects fx :invalid (vec bad)})))))
    (when-let [paths (:required-outputs limits)]
      (when-not (and (sequential? paths) (seq paths) (every? #(and (string? %) (str/starts-with? % "/")) paths))
        (throw (ex-info "Environment :required-outputs must be absolute paths"
                        {:type ::invalid-required-outputs :required-outputs paths}))))
    ;; model limits bound a candidate that calls models: an LLM program, or
    ;; a SCI program that declares models, whose one limit is its budget
    (when (and (seq model-limits)
               (not= :llm (get-in agent [:agent/program :kind]))
               (not (and (roster/granted-models agent)
                         (= #{:budget-dollars} (set (keys model-limits))))))
      (throw (ex-info "Environment model limits require an LLM AgentDef, or :budget-dollars a SCI program that declares models"
                      {:type ::model-limits-require-llm
                       :agent/id (:agent/id agent)
                       :limits model-limits})))
    ;; the files the task is scored on: an LLM program is told when it ends its
    ;; turn without them; other programs are not asked to stop, so it does not
    ;; apply to them
    (cond-> model-limits
      (and (seq (:required-outputs limits)) (= :llm (get-in agent [:agent/program :kind])))
      (assoc :required-outputs (vec (:required-outputs limits))))))

(defn- settle-certified! [fork requested claim!]
  (when-not fork
    (throw (ex-info "Deferred evaluation world is no longer available"
                    {:type ::missing-evaluation-world})))
  (case requested
    :review (forks/release-deferred! fork :evaluation-certified claim!)
    :discard (forks/discard-deferred! fork :evaluation-policy claim!)))

(defn- discard-uncertified! [fork reason]
  (when fork
    (let [r (forks/discard-deferred! fork reason)]
      (when-not (:ok? r)
        (log/warn ::uncertified-world-not-discarded "An uncertified evaluation world could not be discarded; it stays deferred for recovery" {:fork (:id fork) :reason reason :error (:error r)}))
      r)))

(defn- uncertified-world
  "The deferred world of Run `run-id` (`result` is its result), when it is
   still held behind the deferred gate, else nil."
  [result run-id]
  (when (= :deferred (:run/settlement-status result))
    (let [fork (some-> (:run/world result) registry/lookup)]
      (when (and fork (= run-id (:run-id @(:meta fork))) (forks/deferred? fork))
        fork))))

(declare effect-log certification-candidate)

(defn- limit-disposition
  "What an Attempt stopped by the limit `stopped` (`stopped-by`) is, given its
   EnvironmentDef's `:on-limit` (`on-limit`): `:fault`, re-run, or
   `:verdict`, counted against the candidate. An explicit `:on-limit` holds
   for every limit. Unset, the rule is per cause: the environment's timeout
   is a fault (the deadline may have passed for the host's reasons: a slow
   provider, a loaded machine), a step-bound, budget or program-timer stop a
   verdict (how the candidate used the bounds it was given, a SCI program's
   own `:timeout-ms` among them)."
  [stopped on-limit]
  (or on-limit (if (= :timeout stopped) :fault :verdict)))

(defn- stopped-by
  "The limit that stopped the Run (`result`), or nil when none did: its
   deadline (`timeout?`), the environment's (`:timeout`) or a SCI program's
   own shorter timer (`deadline-timer`, `program/run-deadline`:
   `:program-timeout`), its LLM program's model-step bound or its SCI
   program's model-call bound (`:model-steps`)
   or its budget (`:budget`), as the program's failure names it (`:limit`)."
  [result timeout? deadline-timer]
  (cond
    (and timeout? (= :program (:timer deadline-timer))) :program-timeout
    timeout? :timeout
    :else
    (case (get-in result [:run/metrics :failure :limit])
      :max-model-steps :model-steps
      ;; a SCI program's bound on its own model calls
      :max-model-calls :model-steps
      :budget-dollars :budget
      nil)))

(defn- effect-log
  "What an Attempt's world did, for its metrics: how many effects, the
   denials by who decided them, how many may not be redone (`:once`), and,
   when the control room's store keeps artifacts, the content address of the
   receipts (`:log`). Writes nothing: the receipts are an artifact the
   Attempt's persistence writes and references under the commit claim
   (`attempt/persist!`), returned as `:artifact`."
  [room receipts]
  (let [totals (effects/receipt-totals receipts)
        retained (count receipts)
        store? (and (pos? retained)
                    (or (some-> room :store :artifacts) (some-> room :store :conn)))
        prepared (when store? (artifact/prepare-value {:dvergr/effect-log (vec receipts)}))]
    {:metrics (cond-> (assoc totals :retained retained)
                prepared (assoc :log (str (:ref prepared))))
     :artifact prepared}))

(def ^:private ungranted-observation
  "The model scope of an observation that was granted no money: a model call
   that costs is refused before it is sent (`dispatch/reserve-dispatch!`,
   `::dispatch/insufficient-funds` with `:ungranted? true`); a fake model, or
   one whose call is bounded at nothing, is called as before."
  {:ungranted? true :admission? false :list-price? true})

(defn- observe!
  "Call `observe` (the evaluator's, on `observation`) for the Attempt of Run
   `run-id` and return `{:evidence e :judge-spend spend-or-nil :judge-run
   id-or-nil}`.

   Judging is the experiment's cost, never the candidate's, and it is paid
   work as any: with `judge-grant` (microdollars, an experiment's
   `:judge-per-cell`) the observation is the work of a Run of its own (actor
   `:judge`, a child of `parent`, the Run the candidate's was granted from,
   else a root) whose wallet holds exactly that grant, split from `parent`'s
   wallet or the Room's root: every model call reserves a bound of its cost
   from it before it starts, subscription models at their list price, none
   exceeds it, its dispatches are reconciled and its wallet closed before
   the observation returns (`program/on-granted-worker!`), and its spend is
   read from the ledger (`statement/reconcile`: `:microdollars` what was
   paid, `:notional-microdollars` what a subscription's calls are worth).
   Without a grant no model call that costs is made (`ungranted-observation`):
   the calls it records cost nothing."
  [room parent run-id judge-grant observe observation]
  (if (and judge-grant (pos? judge-grant))
    (let [judge-run (atom nil)
          calls (atom nil)
          evidence (program/on-granted-worker!
                    room parent :judge {resource/microdollars (bigdec judge-grant)}
                    (fn [scope id]
                      (reset! judge-run id)
                      ;; its own charge scope: the wallet pays each call when
                      ;; it settles, the scope records the usage
                      (let [judging (resource/spending (resource/spend-wallet room id) [:observe run-id])]
                        (try
                          (resource/with-spend-scope judging
                            (binding [resource/*model-scope* scope]
                              (observe observation)))
                          (finally (reset! calls @(:calls judging)))))))
          reported (some-> (seq @calls) spend/of-calls)
          {:keys [spend]} (statement/reconcile (or reported spend/zero) (statement/subtree room @judge-run))]
      {:evidence evidence
       :judge-run @judge-run
       ;; a judge that made no call cost nothing: no line
       :judge-spend (when (or reported (pos? (get-in spend [:ledger :charged] 0))) spend)})
    (let [judging (resource/spending nil [:observe run-id])
          evidence (resource/with-spend-scope judging
                     (binding [resource/*model-scope* (assoc ungranted-observation :room room)]
                       (observe observation)))]
      {:evidence evidence
       :judge-spend (some-> (seq @(:calls judging)) spend/of-calls)})))

(defn- certification-candidate
  [{:keys [room world-room setup-evidence execution-evidence definition evaluator agent run-id
           result durable started-at started-nanos timeout? extra-metrics effect-receipts
           deadline-timer timeout-ms judge-grant]}]
  (let [;; which timer the deadline was: the environment's, or a SCI
        ;; program's own shorter `:timeout-ms` (`program/run-deadline`), and
        ;; how long it was
        deadline (when timeout?
                   (if (= :program (:timer deadline-timer))
                     {:timer :program :timeout-ms (:timeout-ms deadline-timer)}
                     ;; the environment's, as `evaluate` resolved it (its
                     ;; default when the definition names none)
                     {:timer :environment :timeout-ms timeout-ms}))
        stopped (stopped-by result timeout? deadline-timer)
        ;; the environment's deadline, not the program's own timer
        environment-timeout? (= :timeout stopped)
        disposition (when stopped
                      (limit-disposition stopped (get-in definition [:environment/limits :on-limit])))
        ;; the observation, on the judge's own grant or on none (`observe!`)
        {:keys [evidence judge-spend]}
        (observe! room (:run/parent durable) run-id judge-grant (:observe evaluator)
                  {:room room
                   :agent agent
                   :world/room world-room
                   :setup/evidence setup-evidence
                   :execution/evidence execution-evidence
                   :environment definition
                   :run-id run-id
                   :result result
                   :durable durable
                   ;; the Run was cancelled at the environment's deadline
                   :timed-out? environment-timeout?
                   ;; the limit that stopped it, if one did
                   :stopped-by stopped
                   :default (default-evidence {:result result
                                               :durable durable})})
        _ (when-not (and (map? evidence) (roster/data-value? evidence))
            (throw (ex-info "Evaluator evidence must be a portable map"
                            {:type ::invalid-evidence :evidence evidence})))
        {:keys [checks reward] verification :metrics} ((:verify evaluator) definition evidence)
        _ (when (and (some? verification) (not (and (map? verification) (roster/data-value? verification))))
            (throw (ex-info "Evaluator :verify :metrics must be a portable map"
                            {:type ::invalid-verification :metrics verification})))
        {:keys [provider model metrics]} (execution-identity agent result durable)
        ;; What the Attempt cost, on every receipt: an LLM program's Run
        ;; carries its chat budget in :run/metrics; a protocol Run's observer
        ;; puts its provider's usage, folded by `spend`, under :spend.
        reported-spend (or (:spend evidence)
                           (spend/of-metrics (:run/metrics result)))
        ;; A Run that ran on a grant: its cost is what its wallet (and the
        ;; wallets of the Runs under it) was charged, read from the ledger
        ;; (`dvergr.resource.statement`). Usage it reports that costs more
        ;; than that was not paid through the ledger: no Attempt.
        {attempt-spend :spend spend-mismatch :mismatch}
        (statement/reconcile reported-spend (statement/subtree room run-id))
        _ (when spend-mismatch
            (throw (ex-info "The Run reported model usage that cost more than its wallet was charged"
                            (merge {:type ::spend-mismatch :run/id run-id} spend-mismatch))))
        ;; what judging the Attempt cost (`judge-spend`, the observation's
        ;; model calls) is kept apart: the experiment's cost, not the
        ;; candidate's
        log (effect-log room effect-receipts)
        elapsed-ms (long (/ (- (System/nanoTime) started-nanos) 1000000))
        receipt
        (environment/make-attempt-receipt
         definition
         (cond-> {:run-id run-id
                  :provider provider
                  :model model
                  :status (:run/status result)
                  :started-at started-at
                  :elapsed-ms elapsed-ms
                  ;; Host-supplied metrics (e.g. an experiment's cell
                  ;; identity) never override what the evaluation measured.
                  :metrics (cond-> (assoc (merge (dissoc extra-metrics :failure :stopped-by :deadline) metrics)
                                          :timed-out? environment-timeout?
                                          :verifier-trust (:tier evaluator)
                                          :spend attempt-spend
                                          :effects (:metrics log))
                             judge-spend (assoc :judge-spend judge-spend)
                             ;; what the verifier measured beside its checks
                             ;; (which cells mismatched, how many compared)
                             (seq verification) (assoc :verification verification)
                             ;; a limit stopped it: "scored at the limit", not
                             ;; "finished"
                             stopped (assoc :stopped-by stopped)
                             deadline (assoc :deadline deadline)
                             ;; A limit stop is a fault (no model failure: the
                             ;; cell re-runs) or a verdict (a model failure),
                             ;; as `limit-disposition` rules. A candidate
                             ;; failure (model or program) the deadline's
                             ;; cancellation caused is the timeout's.
                             (and timeout? (#{:model :program} (get-in metrics [:failure :kind])))
                             (dissoc :failure)
                             (and (#{:model-steps :budget} stopped) (= :fault disposition))
                             (dissoc :failure)
                             (and timeout?
                                  (= :verdict disposition)
                                  (contains? #{nil :model :program} (get-in metrics [:failure :kind])))
                             (assoc :failure {:kind :model
                                              :cause (str "timed out after " (:timeout-ms deadline) " ms"
                                                          (when (= :program (:timer deadline))
                                                            " (the program's own :timeout-ms)"))}))
                  :checks checks
                  :reward reward}
           (contains? evidence :result) (assoc :result (:result evidence))
           (contains? evidence :trace) (assoc :trace (:trace evidence))
           (contains? evidence :resources) (assoc :resources
                                                  (:resources evidence))))]
    {:evidence evidence :receipt receipt
     :artifacts (if-let [a (:artifact log)] [a] [])}))

(defn- execution-fault
  "Why the ended Run (`result`, its durable row `durable`) cannot be scored,
   or nil when its finish acknowledged a scoreable execution
   (doc/evaluation-model.md, \"What is certified\"): the candidate's program
   was entered (`:candidate-not-entered`: setup, allocation, a deadline or a
   cancel before it), every registered cleanup succeeded (`:cleanup-failed`:
   the evidence may be partial), and a completion or model failure returned
   by the deadline (`:overdue-completion`, `:overdue-model-failure`). A
   deadline verdict requires that the Run was still waiting on the candidate
   (`:late-publication`) and, for an LLM program, that it reached its
   transport (`:provider-not-entered`). Capture and the effect log's write
   are checked where they happen (`score!`, `commit!`)."
  [result durable execution]
  (let [{:keys [phase cleanup candidate-returned? overdue-ms provider-entered?]} execution
        status (:run/status result)
        model-failure? (contains? #{:model :program} (get-in result [:run/metrics :failure :kind]))
        deadline? (= :deadline (:run/reason durable))]
    (cond
      (not= :candidate phase) :candidate-not-entered
      (not= :ok cleanup) :cleanup-failed
      (and (= :completed status) overdue-ms) :overdue-completion
      (and (= :failed status) model-failure? overdue-ms) :overdue-model-failure
      (and deadline? candidate-returned?) :late-publication
      (and deadline? (false? provider-entered?)) :provider-not-entered)))

(defonce ^:private settlement-outcomes
  (java.util.Collections/synchronizedMap (java.util.WeakHashMap.)))

(defn await-settlement
  "HOST: wait for an evaluation task's join and return its world settlement
   acknowledgement. A terminal decision can coexist with `:status
   :recovery-required` and the report of what remains. `:not-needed` means
   the evaluation left no world to settle. On join timeout returns
   `timeout-value`."
  ([task] (await-settlement task nil nil))
  ([task timeout-ms timeout-value]
   (let [outcome (.get ^java.util.Map settlement-outcomes task)]
     (when-not outcome
       (throw (ex-info "Expected an evaluation task" {:type ::not-evaluation-task})))
     (if (true? (spindel/await-joined task timeout-ms false))
       @outcome
       timeout-value))))

(defn- record-discard! [outcome fork result]
  (reset! outcome
          (assoc result :fork/id (:id fork)
                 :status (if (:ok? result) :discarded :recovery-required)))
  result)

(defn- discard-once
  "A discard of the uncertified world, run once whatever asks first (the
   scorer's failure, the custody's abandonment): `(f fork reason)`, the
   cleanup's result after."
  [outcome]
  (let [cleanup-result (atom ::pending)]
    (fn [fork reason]
      (when fork
        (locking cleanup-result
          (if (= ::pending @cleanup-result)
            (let [cleanup (try (discard-uncertified! fork reason)
                               (catch Throwable t {:ok? false :error (ex-message t)}))]
              (reset! cleanup-result cleanup)
              (record-discard! outcome fork cleanup))
            @cleanup-result))))))

(defn- abandon!
  "Claim the Run's world for abandonment unless the certification's commit
   claimed it first (`:certifying`, `:certified`). Return the previous owner record on success."
  [state]
  (let [[old _] (swap-vals! state #(if (#{:certifying :certified} (:phase %)) % (assoc % :phase :abandoned)))]
    (when-not (#{:certifying :certified} (:phase old)) old)))

(defn- settle-abandoned!
  "The custody's cancel hook, on the host, once the evaluation's body ended
   without certifying (or was cancelled): its join waits for this. Cancel the
   Run when the evaluation never received its result (a late admission, or
   one cancelled with the evaluation), wait for the Run's end through the
   host's witness (`program/await-ended`, whatever became of the hiring
   world), then discard the Run's world if it is still held, uncertified,
   behind the deferred gate. A world the commit claimed is left to it."
  [state handle discard! settlement-outcome]
  (when-let [held (and handle (abandon! state))]
    ;; Claim first so a scorer that has not started cannot acquire the fork.
    (when-let [exited (:scorer-exited held)] @exited)
    (let [id (program/run-id handle)
          seen (:result held)]
      (when-not seen
        (run/cancel-room-run! (:run/room handle) id))
      (let [result (or seen (program/await-ended handle))]
        (if-let [fork (uncertified-world result id)]
          (discard! fork :evaluation-cancelled)
          (when (= :not-needed (:status @settlement-outcome))
            (when-let [status (:run/settlement-status result)]
              (let [report (:run/settlement-report result)]
                (reset! settlement-outcome
                        {:status (if report :recovery-required status)
                         :fork/id (:run/world result)
                         :settlement report})))))))))

(defn- custody-op
  "The await-op that holds an evaluation's Run, a child of its task that is
   never awaited: its start admits the Run (`admit!`, host work, not
   interrupted) and delivers the outcome to `admitted` (the handle, or
   `{::admission-error e}`); it settles only when it is cancelled, which
   happens when the evaluation's body ends however it ends (an unawaited
   child is cancelled at its parent's completion) or is cancelled. Its cancel
   hook, which the op's join and so the evaluation's join wait for, runs
   `settle-abandoned!`: late-admission cancellation, the Run's end and
   the discard's acknowledgement precede the join (`await-settlement`)."
  [admit! admitted state discard! settlement-outcome]
  (fn [resolve _reject]
    (let [admission (promise)]
      (spindel/on-cancel! (fn []
                            (try (settle-abandoned! state @admission discard! settlement-outcome)
                                 (catch Throwable t
                                   (reset! settlement-outcome
                                           {:status :recovery-required :error (ex-message t)}))
                                 (finally (resolve nil)))))
      (let [outcome (try (admit!) (catch Throwable t {::admission-error t}))
            handle (when-not (::admission-error outcome) outcome)]
        (deliver admission handle)
        ;; the start never settles the op: only its hook does. A hiring
        ;; world released meanwhile refuses the delivery; its release cancels
        ;; the evaluation, and so this custody.
        (try (spindel/deliver! admitted outcome)
             (catch Throwable t
               (log/debug ::admission-not-delivered {:error (ex-message t)})))))))

(defn- scored-attempt
  "Observe and verify the ended Run while its deferred stores are held."
  [{:keys [room definition evaluator agent result durable fork run-id handle timeout? timeout-ms
           setup-evidence captured world-sink started-at started-nanos metrics settlement judge-grant]}]
  (when-let [report (:run/settlement-report result)]
    (throw (ex-info "Run world teardown requires recovery"
                    {:type ::settlement-recovery-required :run/id run-id
                     :run/world (:run/world result)
                     :run/settlement-status (:run/settlement-status result)
                     :run/settlement-report report})))
  (when-let [fault (execution-fault result durable (program/execution handle))]
    ;; The Run's finish did not acknowledge a scoreable execution
    ;; (doc/evaluation-model.md, "What is scored"): no Attempt, the
    ;; uncertified world is discarded, the terminal Run stays for diagnosis.
    (throw (ex-info (str "The Run's execution cannot be scored: " (name fault))
                    {:type (if (= :overdue-completion fault) ::overdue-completion ::unscoreable-execution)
                     :fault fault :run/id run-id
                     :run/status (:run/status result) :run/reason (:run/reason durable)
                     :run/execution (program/execution handle)})))
  (when (and (:capture evaluator)
             (not (and (map? @captured) (contains? @captured :ok))))
    (throw (ex-info "Execution evidence capture failed"
                    {:type ::capture-failed :run/id run-id}
                    (:error @captured))))
  (let [{:keys [evidence receipt artifacts]}
        (certification-candidate
         {:room room :definition definition
          :evaluator evaluator :agent agent :run-id run-id
          :world-room fork
          :setup-evidence @setup-evidence
          :execution-evidence (:ok @captured)
          :effect-receipts @world-sink
          :result result :durable durable
          :started-at started-at :started-nanos started-nanos
          :timeout? timeout? :timeout-ms timeout-ms :extra-metrics metrics
          :judge-grant judge-grant
          :deadline-timer (:deadline-timer (program/execution handle))})]
    {:attempt (attempt/make-attempt definition agent receipt evidence settlement)
     :evidence evidence
     :receipt receipt
     :artifacts artifacts}))

(defn- score!
  "Hold the deferred fork's stores until the synchronous scorer exits.
   Custody can abandon an evaluation before its scoring worker starts."
  [{:keys [state room fork cleanup! run-id result] :as ctx}]
  (let [exited (promise)
        held (swap! state #(if (= :running (:phase %))
                             (assoc % :phase :scoring :scorer-exited exited)
                             %))]
    (when-not (identical? exited (:scorer-exited held))
      (throw (ex-info "Evaluation abandoned before scoring" {:run/id run-id})))
    (try
      (d/with-deferred-store-use!
        fork exited
        (fn []
          (host-scope/on-cancel! #(swap! state (fn [s] (cond-> s (= :scoring (:phase s)) (assoc :phase :cancelled)))))
          (when (and (= :deferred (:run/settlement-status result)) (nil? fork))
            (throw (ex-info "Deferred evaluation world is no longer available"
                            {:type ::missing-evaluation-world :run/id run-id})))
          (d/with-run-world-use! room (or fork room) #(scored-attempt ctx))))
      (catch Throwable error
        (let [cleanup (cleanup! fork (if (#{:cancelled :abandoned} (:phase @state))
                                       :evaluation-cancelled
                                       :evaluation-certification-failed))]
          (throw (ex-info "Evaluation certification failed"
                          {:type ::certification-failed
                           :run/id run-id
                           :run/world (:run/world result)
                           :cleanup cleanup}
                          error)))))))

(defn- commit!
  "Host work of the evaluation's task, uninterrupted, started by the claim
   (its start is the certification's commit point): persist the Attempt and
   settle the deferred world. The Attempt is persisted inside the fork's affine settlement lock
   (`settle-certified!`): the world cannot become reviewable or disappear
   before its trusted certification is durable. A cancel that arrives now
   waits for this to finish: the claim was the certification's commit
   point. Returns the evaluation's value."
  [{:keys [room definition result fork run-id handle settlement hold? state cleanup! settlement-outcome]}
   {:keys [attempt evidence receipt artifacts]}]
  (let [persisted (atom nil)
        settlement-result (volatile! nil)
        ;; the Attempt and the artifacts it names (its effect log) in one
        ;; write: the store references them from the Attempt (GC-tracked)
        persist! (fn [] (when-not @persisted (reset! persisted (attempt/persist! room attempt artifacts))) true)
        deferred? (= :deferred (:run/settlement-status result))]
    (try
      (let [final-settlement
            (cond
              ;; host-only: a search holds its members behind the deferred
              ;; gate until it has decided (dvergr.agent.search); the
              ;; certification is durable either way
              (and deferred? hold?) (do (persist!) :deferred)
              deferred?
              (let [r (settle-certified! fork settlement persist!)]
                (vreset! settlement-result r)
                (case settlement
                  :review :review
                  :discard (do
                             (record-discard! settlement-outcome fork r)
                             (when-not (:ok? r)
                               (throw (ex-info "Certified evaluation world discard requires recovery"
                                               {:type ::settlement-failed :fork/id (:id fork)})))
                             :discarded)))
              ;; the world was settled when the Run ended
              :else (do (persist!) (:run/settlement-status result)))
            report (:settlement @settlement-result)
            result (cond-> (assoc result :run/settlement-status final-settlement)
                     report (assoc :run/settlement-report report))]
        (reset! settlement-outcome {:status final-settlement :fork/id (:run/world result) :settlement report})
        (when-not @persisted
          (throw (ex-info "The settlement did not take the certification"
                          {:type ::settlement-failed :run/id run-id :fork/id (:id fork)})))
        (swap! state assoc :phase :certified)
        {:environment definition
         :attempt @persisted
         :attempt-receipt receipt
         :evidence evidence
         :run/id run-id
         :run/result result
         :run/handle handle})
      (catch Throwable error
        (if @persisted
          (let [report (:settlement @settlement-result)
                decision (if (= :discarded (:decision report)) :discarded (:run/settlement-status result))]
            (reset! settlement-outcome {:status :recovery-required
                                        :fork/id (:run/world result)
                                        :settlement report
                                        :error (or (:error @settlement-result) (ex-message error))})
            (throw (ex-info "Evaluation was certified but world settlement requires recovery"
                            {:type ::settlement-recovery-required
                             :run/id run-id
                             :run/world (:run/world result)
                             :attempt @persisted
                             :run/settlement-status decision
                             :run/settlement-report report}
                            error)))
          (throw (ex-info "Evaluation certification failed"
                          {:type ::certification-failed
                           :run/id run-id
                           :run/world (:run/world result)
                           :cleanup (cleanup! fork :evaluation-certification-failed)}
                          error)))))))

(defn- preflight
  "Validate one evaluation before it starts anything; returns what `evaluate`
   uses."
  [room team agent-ref definition evaluator
   {:keys [world-setup protocol metrics] :as opts}]
  (environment/validate-environment definition)
  (require-matching-evaluator! definition evaluator)
  (when-not (or (nil? metrics) (and (map? metrics) (roster/data-value? metrics)))
    (throw (ex-info "Evaluation :metrics must be a portable map"
                    {:type ::invalid-metrics :metrics metrics})))
  (let [world-setup (require-matching-setup! definition world-setup)
        protocol (require-matching-protocol! definition protocol)
        agent (roster/agent team agent-ref)
        {:keys [timeout-ms cancel-timeout-ms]
         :or {timeout-ms default-timeout-ms cancel-timeout-ms 10000}}
        (:environment/limits definition)
        {:keys [settlement resources]
         :or {settlement :review}}
        (:environment/world definition)
        model-limits (when agent (require-supported-policy! definition agent protocol))
        {:keys [grant overdraft judge-grant]} opts]
    (when-let [unknown (seq (remove #{:from :parent-run :world-setup
                                      :protocol :metrics :world-parent
                                      :hold? :experiment-capabilities :delegation-policy
                                      :grant :overdraft :judge-grant}
                                    (keys opts)))]
      (throw (ex-info "Evaluation contains unknown options"
                      {:type ::unknown-evaluation-options
                       :unknown (set unknown)})))
    (when-not (or (nil? grant)
                  (and (map? grant) (pos? (get grant resource/microdollars 0))
                       (not (contains? resources resource/microdollars))))
      (throw (ex-info "An evaluation's :grant is a resource vector with microdollars, for an environment whose :resources name none"
                      {:type ::invalid-grant :grant grant :resources resources})))
    (when-not (or (nil? overdraft)
                  (and (or grant (pos? (get resources resource/microdollars 0)))
                       (:parent-run opts) (number? overdraft) (pos? overdraft)))
      (throw (ex-info (str "An evaluation's :overdraft is a positive microdollar limit beside a :grant (or the "
                           "microdollars its environment names), drawn from its :parent-run's wallet")
                      {:type ::invalid-overdraft :overdraft overdraft})))
    (when-not (or (nil? judge-grant) (and (number? judge-grant) (pos? judge-grant)))
      (throw (ex-info "An evaluation's :judge-grant is a positive amount of microdollars: what its observation may spend"
                      {:type ::invalid-judge-grant :judge-grant judge-grant})))
    ;; every paid call is funded: a candidate that calls models that cost
    ;; runs on a grant, a wallet of its own (fake models are free)
    (when (and agent (funding/needs-grant? agent)
               (not (pos? (get (merge resources grant) resource/microdollars 0))))
      (throw (ex-info (str "A candidate that calls models needs a grant: its cell's :grant (an experiment's "
                           "funding gives it, dvergr.agent.experiment.funding), or :resources with microdollars "
                           "in its environment's world")
                      {:type ::unfunded-candidate :agent/id (:agent/id agent)
                       :models (funding/models agent)})))
    (when-not agent
      (throw (ex-info "Evaluation AgentDef does not exist in the Roster"
                      {:type ::unknown-agent :agent-ref agent-ref})))
    (positive-timeout! "Environment :timeout-ms" timeout-ms)
    (positive-timeout! "Environment :cancel-timeout-ms" cancel-timeout-ms)
    (when-not (contains? #{nil :ctx}
                         (get-in definition [:environment/world :isolation]))
      (throw (ex-info "Evaluation environments currently require :ctx isolation"
                      {:type ::unsupported-evaluation-isolation
                       :isolation (get-in definition
                                          [:environment/world :isolation])})))
    (when-not (#{:review :discard} settlement)
      (throw (ex-info
              "Evaluations must retain successful worlds for review or discard them"
              {:type ::unsafe-evaluation-settlement
               :settlement settlement
               :allowed #{:review :discard}})))
    {:world-setup world-setup :protocol protocol :agent agent :timeout-ms timeout-ms
     :settlement settlement :resources (merge resources grant) :model-limits model-limits
     :judge-grant judge-grant
     ;; money a cell is given is a hard ceiling, whether its host grants
     ;; it (`:grant`) or its environment names it (`:resources`): its Run
     ;; reserves every dispatch from it, subscription models at their list
     ;; price, and exceeds it only by the overdraft it was given, drawn
     ;; from its parent's wallet
     :allocation (when (pos? (get (merge resources grant) resource/microdollars 0))
                   (cond-> {:money-governed? true :list-price? true}
                     overdraft (assoc :draw-from [(resource/run-wallet-id (:parent-run opts))]
                                      :overdraft overdraft)))}))

(defn validate-evaluation
  "Throw when `evaluate` would refuse these arguments; nil otherwise. Starts
   nothing (an experiment preflights its cells with it)."
  ([room team agent-ref definition evaluator]
   (validate-evaluation room team agent-ref definition evaluator {}))
  ([room team agent-ref definition evaluator opts]
   (preflight room team agent-ref definition evaluator opts)
   nil))

(defn evaluate
  "Return a task which evaluates one AgentDef in one EnvironmentDef: created
   in the caller's run (a body), or in the runtime of `:world-parent` (default
   `room`) on the host (`d/owned-task`); its world is the one the Run's handle
   belongs to.

   The Run is the causal execution identity and its ordinary RunWorld is the
   isolated scenario. Environment `:world` may specify `:isolation`,
   `:settlement`, a conserved `:resources` vector, a `:setup` reference (with
   a matching `:world-setup` capability), a `:protocol` reference (with a
   matching `:protocol` capability) and `:effects` (the world's effect
   handlers: faults, record, read-only, admission, host lists, quota).
   `:limits` may specify `:timeout-ms`, `:on-limit` (what an Attempt stopped
   by its deadline, model-step bound or budget is: `:fault`, re-run, or
   `:verdict`, scored; unset, per cause, `limit-disposition`), for an `:llm` program `:max-model-steps`, `:budget-dollars`
   and `:required-outputs` (absolute paths the task is scored on: a turn that
   ends without them is told once and continues), for a `:sci` program that
   declares models `:budget-dollars`, and the limit keys a protocol declares. `:cancel-timeout-ms` is accepted and has no effect: a
   cancelled Run is waited for until it joined (K3).

   One monotonic deadline (K5, R8) covers admission, setup, allocation and
   execution: admission is raced against it in this task, the rest is the
   Run's own deadline race. Admission expiry is a host fault, not a
   model-quality Attempt; a late Run ends by the same deadline. Which limit
   stopped a Run is the receipt's `:stopped-by`; `:timed-out?` is only the
   environment's deadline (`:stopped-by :timeout`): a SCI program's own
   shorter timer also ends the Run with `:run/reason :deadline`, but it is
   `:stopped-by :program-timeout`, `:timed-out?` false. A deadline's receipt
   says which timer and how long (`:deadline`).
   Verification/certification run after the Run ended, outside the deadline.

   Cancelling the task cancels the Run (it holds it through a custody, a
   child of the task) or the scoring in progress: no Attempt is persisted;
   the Run has ended and its world, when it was held uncertified, is
   discarded before the task has joined (`custody-op`). Only an execution
   the Run's finish acknowledged is scored (`execution-fault`,
   doc/evaluation-model.md \"What is certified\"). Certification commits
   at one point, the claim that starts the commit after scoring, which the
   engine orders with the task's cancel: a cancel after it waits until the
   Attempt is persisted and the world settled. So a cancelled task can still
   leave a committed Attempt: callers (experiment runners, RL loops) learn
   what was certified from the store, not from the task's outcome; a resumed
   experiment keeps such a cell.

   A candidate that calls models that cost (`funding/needs-grant?`: an LLM
   program, a SCI program that declares models, unless every model is a fake
   one) runs on a grant or not at all (`::unfunded-candidate`): HOST `:grant`
   (a resource vector with microdollars, split from `:parent-run`'s wallet
   or the Room's root) gives its Run a wallet that is a hard ceiling: every
   dispatch reserves a bound of its cost from it before it starts,
   subscription models at their list price, and one it does not cover is
   refused: the Attempt's budget verdict (`:stopped-by :budget`). HOST
   `:overdraft` (microdollars, with `:grant` and `:parent-run`) lets the
   wallet draw up to that much more from its parent's. Microdollars an
   environment's own `:resources` name are its cell's grant in the same
   way: a hard ceiling, reserved from, at list prices. The model calls of
   the observation (a judge) are paid from a grant of their own: HOST
   `:judge-grant` (microdollars, an experiment's `:judge-per-cell`) gives
   the observation a Run with a wallet of exactly that, split from
   `:parent-run`'s wallet or the Room's root, a hard ceiling too; without
   one the observation makes no model call that costs (it is refused before
   it is sent).

   Options may provide `:from` and structural `:parent-run`. `:world-parent`
   (default `room`) is the Room the attempt's world forks: a world inside
   another Run's world, while `room` keeps the durable Run and Attempt. The
   task's value contains portable evidence/receipt plus the process-local
   RunHandle; callers settle a retained world through the existing room-fork
   APIs."
  ([room team agent-ref definition evaluator]
   (evaluate room team agent-ref definition evaluator {}))
  ([room team agent-ref definition evaluator
    {:keys [from parent-run world-setup protocol metrics world-parent hold?]
     :or {from :environment} :as opts}]
   (let [{:keys [world-setup protocol agent timeout-ms settlement resources model-limits allocation judge-grant]}
         (preflight room team agent-ref definition evaluator opts)]
     (let [;; the evaluation's process-local claim record: who holds the Run's
           ;; world (admission, the Run, the scorer, the commit, the custody)
           state (atom {:phase :admitting})
           settlement-outcome (atom {:status :not-needed})
           discard! (discard-once settlement-outcome)
           ;; the world-parent's runtime owns it on the host (F9)
           owner-room (or world-parent room)
           task
           (d/owned-task
            owner-room
            (fn [] (spindel/task
                    (let [started-at (System/currentTimeMillis)
                          started-nanos (System/nanoTime)
                          deadline-nanos (+ started-nanos (* 1000000 timeout-ms))
                          hire-opts (cond-> {:task (:environment/task definition)
                                             :from from
                                     ;; Verification is a two-phase gate over
                                     ;; this same RunWorld. Existing merge/adoption
                                     ;; operations reject it until trusted scoring.
                                             :settlement :deferred}
                                      parent-run (assoc :parent-run parent-run)
                                      (seq resources) (assoc :resources resources)
                                      (seq model-limits) (assoc :limits model-limits))
                          setup-evidence (atom nil)
                  ;; Per-invocation host handoff, not another world-state store.
                  ;; Portable captured evidence enters the durable Attempt.
                          captured (atom ::pending)
                          world-effects (get-in definition [:environment/world :effects])
                  ;; every Attempt world keeps its receipts: what the candidate's
                  ;; effects were, kept with the Attempt (durable, content-addressed)
                          world-sink (effects/make-sink)
                          prepare-world!
                          (fn [context]
                            (effects/set-world-sink! (:ctx (:room context)) world-sink)
                    ;; The environment's effect handlers (faults, recording,
                    ;; read-only) apply to everything that runs in the isolated
                    ;; world, the candidate's sandbox and an external agent's MCP
                    ;; eval alike. The same seed for every Attempt: candidates
                    ;; meet the same faults, so comparisons stay paired.
                    ;; Registered before the capture below, so released after it
                    ;; (cleanup is LIFO): a capture may read the world's recording.
                            (when world-effects
                              (let [{:keys [specs release recording]} (effects/environment-handlers! world-effects)
                                    world (:ctx (:room context))]
                                ((:register-cleanup! context) (fn [] (release) nil))
                                (effects/install-world! world specs)
                                (when recording (effects/set-world-recording! world recording))))
                            (when-let [capture (:capture evaluator)]
                      ;; Register first: cleanup is LIFO, so capture sees the
                      ;; final substrate after other resource cleanup.
                              ((:register-cleanup! context)
                               (fn []
                                 (reset! captured
                                         (try
                                           (let [evidence
                                                 (capture {:room room
                                                           :world/room (:room context)
                                                           :run-id (:run/id context)
                                                           :environment definition})]
                                             (when-not (roster/data-value? evidence)
                                               (throw (ex-info "Captured evidence must be portable"
                                                               {:type ::invalid-captured-evidence})))
                                             {:ok evidence})
                                           (catch Throwable error {:error error})))
                                 nil)))
                            (when world-setup
                              (let [evidence ((:prepare world-setup)
                                              (assoc context :environment definition))]
                                (when-not (roster/data-value? evidence)
                                  (throw (ex-info "World setup evidence must be portable"
                                                  {:type ::non-portable-setup-evidence
                                                   :setup (:ref world-setup)})))
                                (reset! setup-evidence evidence))))
                  ;; Like the world setup, the protocol is told which exact
                  ;; environment it is hosting.
                          hosted-protocol
                          (when protocol
                            (update protocol :run
                                    (fn [run] (fn [context]
                                                (run (assoc context :environment definition))))))
                          admit! (fn []
                                   (let [handle (program/hire-prepared-in!
                                                 room (or world-parent room) team agent-ref
                                                 hire-opts prepare-world! hosted-protocol
                                                 (cond-> (assoc (select-keys opts [:experiment-capabilities :delegation-policy])
                                                                :deadline-nanos deadline-nanos)
                                                   allocation (assoc :allocation allocation)
                                                   (seq (:checkpoints world-setup))
                                                   (assoc :checkpoints (:checkpoints world-setup))))]
                                     (swap! state #(cond-> (assoc % :handle handle)
                                                     (= :admitting (:phase %)) (assoc :phase :running)))
                                     handle))
                  ;; Admission (fork the world, the Run's durable start) blocks
                  ;; on the store: host work of the custody, raced against the
                  ;; deadline (K5), not interrupted half way. The custody holds
                  ;; the Run until this body ends: a late admission's Run is
                  ;; cancelled, has ended and its world is discarded before the
                  ;; evaluation has joined.
                          left (remaining-ms deadline-nanos)
                          _ (when-not (pos? left)
                              (throw (ex-info "Environment deadline expired before admission"
                                              {:type ::admission-timeout :timeout-ms timeout-ms
                                               :phase :admission})))
                          admitted (spindel/deferred (spindel/current-world))
                          _custody (spindel/task (spindel/await-op (custody-op admit! admitted state discard! settlement-outcome)))
                          handle (spindel/await-any [(spindel/task (spindel/await admitted))
                                                     (spindel/task (spindel/sleep left) ::admission-timeout)])
                          _ (when (= ::admission-timeout handle)
                              (throw (ex-info "Environment deadline expired during admission; late Run cleanup remains owned"
                                              {:type ::admission-timeout :timeout-ms timeout-ms
                                               :phase :admission})))
                          _ (when-let [e (::admission-error handle)] (throw e))
                  ;; the evaluation holds the Run through its custody: a cancel
                  ;; (or this body's end without a certification) cancels the
                  ;; Run and waits for its end
                          result (spindel/await (program/result handle))
                          _ (swap! state assoc :result result)
                          run-id (program/run-id handle)
                          durable (host/blocking (program/observe room handle))
                  ;; the Run's deadline stopped it; a Run someone else cancelled
                  ;; before its deadline is not timed out
                          timeout? (= :deadline (:run/reason durable))
                          fork (host/blocking (some-> (:run/world result) registry/lookup))]
                      (when (contains? #{:world-setup-failed :world-setup-cancelled} (:run/reason durable))
                ;; Setup is trusted environment construction, not candidate
                ;; work. It has an auditable Run and settled world but must
                ;; never produce a reward-bearing Attempt or enter the evaluator.
                        (throw
                         (ex-info (or (:run/error durable)
                                      "Environment world setup did not complete")
                                  {:type ::world-setup-failed
                                   :run/id run-id
                                   :run/world (:run/world result)
                                   :run/status (:run/status durable)
                                   :run/reason (:run/reason durable)})))
                      (let [ctx {:room room :definition definition :evaluator evaluator :agent agent
                                 :result result :durable durable :fork fork :run-id run-id
                                 :handle handle :timeout? timeout? :timeout-ms timeout-ms
                                 :setup-evidence setup-evidence :captured captured :world-sink world-sink
                                 :started-at started-at :started-nanos started-nanos :metrics metrics
                                 :settlement settlement :hold? hold? :state state
                                 :judge-grant judge-grant
                                 :cleanup! discard! :settlement-outcome settlement-outcome}
                            scored (host/cancellable (score! ctx))]
                        ;; The claim is the first act of the commit's start:
                        ;; the engine arbitrates that start against the task's
                        ;; cancel (an operation either starts or never does). A
                        ;; cancel first: no claim, nothing persisted, and the
                        ;; world is discarded once the task joined
                        ;; (settle-abandoned!). The start first: the commit
                        ;; runs, uninterrupted, and the cancel waits for it.
                        (host/uninterrupted
                         (let [[old _] (swap-vals! state #(if (= :abandoned (:phase %)) % (assoc % :phase :certifying)))]
                           (when (= :abandoned (:phase old))
                             ;; the custody claimed the world first (the
                             ;; evaluation was cancelled): nothing persists
                             (throw (ex-info "Evaluation abandoned before its certification"
                                             {:type ::certification-failed :run/id run-id}))))
                         (commit! ctx scored)))))))]
       (.put ^java.util.Map settlement-outcomes task settlement-outcome)
       task))))
