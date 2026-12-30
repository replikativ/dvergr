(ns dvergr.sandbox.ns.agent
  "SCI injectors — agent identity + work: agents (self/inbox), actors (durable
   identity), skills, tasks, scheduler. Split out of dvergr.sandbox (Phase 4).
   Subsystems reached via inline require + ns-resolve.

   Each `sci/add-namespace!` map is wrapped in `doc/with-docs` so the injected
   closures carry `:doc`/`:arglists` — without it `(clojure.repl/doc …)` and
   `(find-doc …)` answer nothing for them inside the sandbox. See
   `dvergr.sandbox.ns.doc`."
  (:require [clojure.string :as str]
            [dvergr.substrate.load :as load]
            [sci.core :as sci]
            [dvergr.effects :as effects]
            [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.sandbox.ns.doc :as doc]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.activity :as activity]
            [dvergr.actors :as actors]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.invocations :as invocations]
            [dvergr.agent.roster :as roster]
            [dvergr.discourse.definitions :as definitions]
            [dvergr.orchestration.skills :as skills]
            [dvergr.orchestration.tasks :as tasks]
            [dvergr.resource :as resource]
            [dvergr.room.registry :as rreg]
            [dvergr.sandbox.workspace :as workspace]
            [dvergr.scheduler.core :as scheduler]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.system.rooms :as sys-rooms]))

;; ============================================================================
;; Malli shapes for the injected fns' function schemas.
;;
;; These are plain literal malli forms (data), shared across the doc tables
;; below via `with-schemas`, so each fn's `:malli/schema` states the exact map
;; keys it takes and returns. They mirror the host validators
;; (`dvergr.agent.roster`, `.environment`, `.experiment`, `.program`,
;; `dvergr.room.store/validate-run!`, `dvergr.actors`, ...), which remain the
;; enforcing authority — these schemas describe, they do not validate.
;; ============================================================================

(def ^:private PosInt [:int {:min 1}])

(def ^:private SkillName
  "Skill/definition names are `str`-ed by the wrappers."
  [:or :string :keyword :symbol])

(def ^:private KeywordColl
  "Accepted wherever the host calls `(set x)` on a keyword collection."
  [:or [:set :keyword] [:sequential :keyword]])

(def ^:private AgentProgram
  "The program kinds `hire!` has interpreters for (validated at hire time)."
  [:multi {:dispatch :kind}
   [:sci [:map {:closed true}
          [:kind [:= :sci]]
          [:source [:string {:min 1 :max 65536}]]
          [:entrypoint 'qualified-symbol?]
          [:args {:optional true} [:vector {:max 32} :any]]
          [:timeout-ms [:int {:min 1 :max 600000}]]
          [:models {:optional true} [:set {:min 1 :max 16} [:string {:min 1}]]]
          [:budget-dollars {:optional true} [:and 'number? 'pos?]]
          [:max-model-calls {:optional true} 'pos-int?]]]
   [:echo [:map {:closed true}
           [:kind [:= :echo]]
           [:delay-ms {:optional true} [:int {:min 0 :max 600000}]]]]
   [:scripted [:map {:closed true}
               [:kind [:= :scripted]]
               [:delay-ms {:optional true} [:int {:min 0 :max 600000}]]
               [:reply {:optional true} :any]
               [:result {:optional true} :any]]]
   [:llm [:map {:closed true}
          [:kind [:= :llm]]
          [:max-model-steps {:optional true} [:int {:min 1 :max 256}]]
          [:budget-dollars {:optional true} [:and 'number? 'pos?]]
          [:max-output-tokens {:optional true} 'pos-int?]
          [:auto-compact? {:optional true} :boolean]
          [:compaction-model {:optional true} :string]]]])

(def ^:private ModelPolicy [:map {:closed true} [:provider :keyword] [:model :string]])

(def ^:private AgentSpec
  "Friendly keys shown; canonical `:agent/*` spellings are accepted too."
  [:map
   [:id :keyword]
   [:version {:optional true} PosInt]
   [:status {:optional true} :keyword]
   [:skills {:optional true} KeywordColl]
   [:name {:optional true} :string]
   [:prompt {:optional true} :string]
   [:program {:optional true} AgentProgram]
   [:tools {:optional true} KeywordColl]
   [:sandbox {:optional true} KeywordColl]
   [:model-policy {:optional true} ModelPolicy]
   [:metadata {:optional true} :any]])

(def ^:private AgentDef
  [:map {:closed true}
   [:agent/id :keyword]
   [:agent/version PosInt]
   [:agent/status :keyword]
   [:agent/skills [:set :keyword]]
   [:agent/name {:optional true} :string]
   [:agent/prompt {:optional true} :string]
   [:agent/program {:optional true} AgentProgram]
   [:agent/tools {:optional true} [:set :keyword]]
   [:agent/sandbox {:optional true} [:set :keyword]]
   [:agent/model-policy {:optional true} ModelPolicy]
   [:agent/metadata {:optional true} :any]])

(def ^:private AgentRef [:map [:agent/id :keyword] [:agent/version PosInt]])

(def ^:private AgentIdOrRef [:or :keyword AgentRef])

(def ^:private Roster
  [:map {:closed true}
   [:roster/agents [:map-of :keyword AgentDef]]
   [:roster/defaults :map]
   [:roster/scope :map]
   [:roster/id {:optional true} :keyword]
   [:roster/metadata {:optional true} :map]])

(def ^:private RosterOpts
  [:map {:closed true}
   [:id {:optional true} :keyword]
   [:defaults {:optional true} :map]
   [:scope {:optional true} :map]
   [:metadata {:optional true} :map]])

(def ^:private AgentSelector
  [:map
   [:id {:optional true} :keyword]
   [:status {:optional true} :keyword]
   [:skill {:optional true} :keyword]
   [:skills {:optional true} KeywordColl]
   [:where {:optional true} :map]])

(def ^:private SetupRef
  [:map {:closed true}
   [:setup/id :keyword]
   [:setup/version PosInt]
   [:setup/basis {:optional true} :any]
   [:setup/checkpoints {:optional true}
    [:map-of [:or :string :keyword :uuid] [:not :nil]]]])

(def ^:private EnvironmentSpec
  [:map {:closed true}
   [:id :keyword]
   [:version {:optional true} PosInt]
   [:task :any]
   [:verifier [:map {:closed true}
               [:id :keyword]
               [:version {:optional true} PosInt]
               [:basis {:optional true} :any]]]
   [:expect {:optional true} :map]
   [:limits {:optional true} :map]
   [:world {:optional true} [:map [:setup {:optional true} SetupRef]]]
   [:metadata {:optional true} :map]])

(def ^:private EnvironmentDef
  [:map {:closed true}
   [:environment/id :keyword]
   [:environment/version PosInt]
   [:environment/task :any]
   [:environment/verifier [:map {:closed true}
                           [:verifier/id :keyword]
                           [:verifier/version PosInt]
                           [:verifier/basis {:optional true} :any]]]
   [:environment/expect {:optional true} :map]
   [:environment/limits :map]
   [:environment/world [:map [:setup {:optional true} SetupRef]]]
   [:environment/metadata {:optional true} :map]
   [:environment/content-id :uuid]])

(def ^:private EnvironmentRef
  [:map [:environment/id :keyword] [:environment/version PosInt]
   [:environment/content-id :uuid]])

(def ^:private DatasetSpec
  [:map {:closed true}
   [:id :keyword]
   [:version {:optional true} PosInt]
   [:environments [:vector {:min 1} EnvironmentDef]]
   [:metadata {:optional true} :map]])

(def ^:private DatasetDef
  [:map {:closed true}
   [:dataset/id :keyword]
   [:dataset/version PosInt]
   [:dataset/environments [:vector {:min 1} EnvironmentDef]]
   [:dataset/metadata {:optional true} :map]
   [:dataset/content-id :uuid]])

(def ^:private DatasetRef
  [:map [:dataset/id :keyword] [:dataset/version PosInt] [:dataset/content-id :uuid]])

(def ^:private ExperimentSpec
  [:map {:closed true}
   [:id :keyword]
   [:version {:optional true} PosInt]
   [:dataset DatasetDef]
   [:candidates [:vector {:min 1} AgentDef]]
   [:repetitions {:optional true} PosInt]
   [:metadata {:optional true} :map]])

(def ^:private ExperimentDef
  [:map {:closed true}
   [:experiment/id :keyword]
   [:experiment/version PosInt]
   [:experiment/dataset DatasetDef]
   [:experiment/candidates
    [:vector {:min 1} [:map {:closed true}
                       [:candidate/id :keyword]
                       [:candidate/agent AgentRef]
                       [:candidate/agent-content-id :uuid]]]]
   [:experiment/repetitions PosInt]
   [:experiment/metadata {:optional true} :map]
   [:experiment/content-id :uuid]])

(def ^:private ExperimentRef
  [:map [:experiment/id :keyword] [:experiment/version PosInt]
   [:experiment/content-id :uuid]])

(def ^:private RunHandle
  "Opaque `dvergr.agent.program.RunHandle`; `(:run/id h)`/`(:run/room h)` read it."
  :any)

(def ^:private HireOpts
  [:map {:closed true}
   [:task :any]
   [:from {:optional true} :keyword]
   [:parent-run {:optional true} :uuid]
   [:settlement {:optional true} [:enum :automatic :review :discard]]
   [:role {:optional true} :keyword]
   [:workspace {:optional true} [:or :uuid [:= :default]]]
   [:continue {:optional true} RunHandle]
   [:access {:optional true} [:map-of :string [:enum :read :fork]]]
   [:resources {:optional true}
    [:map-of {:min 1} [:or :string :keyword] [:and 'number? 'pos?]]]
   [:limits {:optional true}
    [:map {:closed true}
     [:max-model-steps {:optional true} [:int {:min 1 :max 256}]]
     [:budget-dollars {:optional true} [:and 'number? 'pos?]]]]])

(def ^:private Balance
  "Conserved resource vector: coordinate symbol (e.g. \"microUSD\") → amount
   (BigDecimal); zero coordinates are omitted."
  [:map-of :string 'number?])

(def ^:private Run
  "Durable Run projection (`dvergr.room.store/validate-run!`)."
  [:map
   [:run/id :uuid]
   [:run/kind :keyword]
   [:run/room :keyword]
   [:run/actor :keyword]
   [:run/trigger :uuid]
   [:run/status [:enum :running :waiting :completed :failed :cancelled]]
   [:run/created-at 'inst?]
   [:run/started-at 'inst?]
   [:run/updated-at 'inst?]
   [:run/ended-at {:optional true} 'inst?]
   [:run/parent {:optional true} :uuid]
   [:run/caused-by {:optional true} [:set :uuid]]
   [:run/reason {:optional true} :any]
   [:run/error {:optional true} :any]
   [:run/world {:optional true} :keyword]
   [:run/isolation {:optional true} :keyword]
   [:run/settlement-policy {:optional true} :keyword]
   [:run/settlement-status {:optional true} :keyword]
   [:run/settlement-reason {:optional true} :keyword]
   [:run/settlement-error {:optional true} :string]
   [:run/roster {:optional true} :keyword]
   [:run/agent-version {:optional true} PosInt]
   [:run/program-kind {:optional true} :keyword]
   [:run/interpreter-version {:optional true} PosInt]
   [:run/agent-def-hash {:optional true} :uuid]
   [:run/chat-id {:optional true} :uuid]])

(def ^:private RunSummary
  "`inspect`'s compact Run: instants become epoch millis."
  [:map
   [:run/id :uuid]
   [:run/kind :keyword]
   [:run/room :keyword]
   [:run/actor :keyword]
   [:run/trigger :uuid]
   [:run/status :keyword]
   [:run/started-at [:maybe :int]]
   [:run/ended-at [:maybe :int]]
   [:run/parent {:optional true} :uuid]
   [:run/world {:optional true} :keyword]
   [:run/settlement-status {:optional true} :keyword]
   [:run/settlement-reason {:optional true} :keyword]
   [:run/settlement-error {:optional true} :string]
   [:run/caused-by {:optional true} [:set :uuid]]
   [:run/caused-by-count {:optional true} :int]
   [:run/caused-by-truncated? {:optional true} :boolean]
   [:run/reason {:optional true} :any]
   [:run/error {:optional true} :any]])

(def ^:private MessageSummary
  [:map
   [:message/id :any]
   [:message/from :any]
   [:message/to :any]
   [:message/at :any]
   [:message/in-reply-to :any]
   [:message/thread-root-id :any]
   [:message/run-id [:maybe :uuid]]
   [:message/content-preview {:optional true} :string]
   [:message/content-truncated? {:optional true} :boolean]
   [:message/activities {:optional true} [:vector :map]]
   [:message/activity-count {:optional true} :int]
   [:message/activities-truncated? {:optional true} :boolean]
   [:message/tool-uses {:optional true}
    [:vector [:map [:tool-use/id :any] [:tool-use/name :any]]]]
   [:message/tool-use-count {:optional true} :int]
   [:message/tool-uses-truncated? {:optional true} :boolean]])

(def ^:private InspectOpts
  [:map {:closed true}
   [:run-limit {:optional true} PosInt]
   [:message-limit {:optional true} PosInt]
   [:content-limit {:optional true} PosInt]
   [:content-budget {:optional true} PosInt]
   [:detail-limit {:optional true} PosInt]])

(def ^:private Observation
  [:map
   [:observation/room-id :keyword]
   [:observation/scope-run-id :uuid]
   [:observation/runs [:vector RunSummary]]
   [:observation/frontier [:vector :uuid]]
   [:observation/messages [:vector MessageSummary]]
   [:observation/activities [:vector :map]]
   [:observation/failures [:vector :map]]
   [:observation/summary [:map
                          [:runs :int] [:active :int] [:messages :int]
                          [:activities :int] [:failures :int]
                          [:possibly-truncated? :boolean]]]
   [:observation/resources {:optional true}
    [:map [:scope Balance] [:runs [:map-of :uuid Balance]]
     [:possibly-truncated? :boolean]]]
   [:observation/receipt-id :uuid]])

(def ^:private OnlineAgent
  [:map [:id :keyword] [:status :keyword] [:tags [:set :keyword]] [:description :any]])

(def ^:private Actor
  "Durable actor row as `dvergr.actors/lookup` returns it (nil fields dropped)."
  [:map
   [:id :keyword]
   [:kind :keyword]
   [:status :keyword]
   [:skills [:set :keyword]]
   [:created-at 'inst?]
   [:name {:optional true} :string]
   [:profile-ref {:optional true} :string]
   [:system-prompt {:optional true} :string]
   [:cost {:optional true} :any]
   [:config {:optional true} :any]
   [:external-refs {:optional true} [:map-of :keyword :any]]
   [:skill-priorities {:optional true} [:map-of :keyword :int]]])

(def ^:private ActorFields
  [:map
   [:name {:optional true} :string]
   [:profile-ref {:optional true} :string]
   [:system-prompt {:optional true} :string]
   [:skills {:optional true} KeywordColl]
   [:status {:optional true} :keyword]
   [:cost {:optional true} :any]
   [:config {:optional true} :map]
   [:external-refs {:optional true} [:map-of :keyword :any]]
   [:skill-priorities {:optional true} [:map-of :keyword :int]]])

(def ^:private Task
  "A task-ledger row (`dvergr.orchestration.tasks`, nil fields dropped)."
  [:map
   [:id :uuid]
   [:actor-id :keyword]
   [:room-id :keyword]
   [:content :string]
   [:status [:enum :pending :accepted :completed :ignored]]
   [:created-at 'inst?]
   [:from-actor {:optional true} :keyword]
   [:skill {:optional true} :keyword]
   [:completed-at {:optional true} 'inst?]
   [:result {:optional true} :string]])

(def ^:private SkillDef
  "A parsed skill definition: frontmatter fields plus loader keys (open map)."
  [:map
   [:name :string]
   [:content :string]
   [:file :string]
   [:path :string]
   [:scope [:enum :builtin :user :project :room]]
   [:description {:optional true} :string]
   [:provides {:optional true} [:vector :keyword]]
   [:vetted {:optional true} :boolean]
   [:vetted-by {:optional true} :string]
   [:vetted-at {:optional true} :string]
   [:source {:optional true} :string]
   [:requires-tools {:optional true} [:vector :string]]
   [:requires-env {:optional true} [:vector :string]]])

(def ^:private DispatchResult
  [:map
   [:status [:enum :dispatched :no-provider :unsupported :error]]
   [:actor {:optional true} Actor]
   [:task {:optional true} [:maybe Task]]
   [:error {:optional true} :string]])

(def ^:private ScheduleSpec
  [:map {:closed true}
   [:every {:optional true} :keyword]
   [:n {:optional true} PosInt]
   [:every-ms {:optional true} PosInt]
   [:interval-ms {:optional true} PosInt]
   [:at {:optional true} :string]
   [:on {:optional true} :keyword]
   [:on-day {:optional true} :int]
   [:once {:optional true} :boolean]
   [:tz {:optional true} :string]])

(def ^:private Schedule
  [:map
   [:id :uuid]
   [:agent-id :keyword]
   [:task [:maybe :string]]
   [:code [:maybe :string]]
   [:kind [:enum :interval :once :recurring]]
   [:active? :boolean]
   [:next-fire [:maybe 'inst?]]
   [:last-run [:maybe 'inst?]]
   [:description [:maybe :string]]
   [:interval-ms {:optional true} :int]
   [:every {:optional true} :keyword]
   [:at {:optional true} :string]
   [:on {:optional true} :keyword]
   [:on-day {:optional true} :int]])

(defn- via-var
  "A metadata-carrying fn that calls through host var `v`. A `Var` is not an
   `IObj`, so `doc/with-docs` cannot attach the sandbox doc/schema to it
   directly; calling through the var keeps host redefinitions live."
  [v]
  (fn [& args] (apply v args)))

(defn- with-schemas
  "Append each fn's malli function schema as the third element of its
   `{sym [arglists doc]}` doc-table entry. A schema for a symbol the table
   does not document is a typo and throws."
  [docs schemas]
  (when-let [unknown (seq (remove #(contains? docs %) (keys schemas)))]
    (throw (ex-info "Schemas for undocumented symbols" {:unknown (vec unknown)})))
  (reduce-kv (fn [m sym schema]
               (update m sym (fn [[arglists doc]] [arglists doc schema])))
             docs
             schemas))

(defn- gated
  "`f`, performing the effect `(apply effect-of args)` through the boundary
   `effects` (`dvergr.effects`) around each call: the world's read-only mode,
   admission and receipts decide it before `f` runs."
  [effects effect-of f]
  (with-meta (fn [& args] (effects/perform! effects (apply effect-of args) #(apply f args)))
    (meta f)))

(def ^:private evaluation-permit-count
  "Evaluations of one Room in flight at once (`agent/evaluate`); the rest wait."
  16)

(defonce ^:private evaluation-permit-table (atom {}))

(defn- evaluation-permits ^java.util.concurrent.Semaphore [room]
  (or (get @evaluation-permit-table (:id room))
      (get (swap! evaluation-permit-table
                  #(cond-> % (not (contains? % (:id room)))
                           (assoc (:id room) (java.util.concurrent.Semaphore. evaluation-permit-count true))))
           (:id room))))

(defn add-programming-ns!
  "Expose immutable AgentDefs and Run-backed hiring as `dvergr.agent` in SCI.

   The namespace deliberately has no hidden current roster. `roster`,
   `make-agent`, and `revise-agent` return ordinary immutable values, so a
   Spindel computation can branch with a different team without coordinating a
   mutable registry. `hire!` is the explicit effect boundary: it resolves this
   sandbox's Room, starts a durable Run in the Room's execution context, and
   returns an opaque RunHandle with separate passive and owning observers. When
   the authority map supplies `:parent-run`, `hire!` uses it as the structural
   parent unless the caller explicitly supplies one.

   Program data:
     {:kind :echo :delay-ms 10}
     {:kind :scripted :delay-ms 10 :reply value}
     {:kind :llm :max-model-steps 32 :budget-dollars 0.5}

   Join usage:
     (require '[dvergr.agent :as agent]
              '[org.replikativ.spindel.core :refer [task await]])
     (let [team (-> (agent/roster)
                    (agent/make-agent
                     {:id :analyst
                      :skills #{:research}
                      :program {:kind :echo}}))]
       (-> @(agent/result (agent/hire! team :analyst {:task :inspect}))
           :run/value))

   Race whose losing Runs are cancelled (`race-runs` owns its branches):
     (let [a (agent/hire! team :fast {:task :solve})
           b (agent/hire! team :slow {:task :solve})]
       (:run/value @(agent/race-runs a b)))

   `hire!`, `run-experiment!`, `invoke-experiment!`, `inspect` and
   `cancel!` start or stop work and are host operations: call them at the
   top level of an evaluation, not inside a task or spin body."
  [sci-ctx room-id spindel-ctx agent-program-ceiling & [binding-resolver effects]]
  (let [make-roster*   roster/make-roster
        make-agent*    roster/make-agent
        revise-agent*  roster/revise-agent
        lookup-agent*  roster/agent
        agent-ref*     roster/agent-ref
        agents*        roster/agents
        select-agents* roster/select-agents
        make-environment* environment/make-environment
        environment-ref* environment/environment-ref
        make-dataset*   (load/resolve! 'dvergr.agent.experiment/make-dataset)
        dataset-ref*    (load/resolve! 'dvergr.agent.experiment/dataset-ref)
        make-experiment* (load/resolve! 'dvergr.agent.experiment/make-experiment)
        experiment-ref* (load/resolve! 'dvergr.agent.experiment/experiment-ref)
        hire-in*       (load/resolve! 'dvergr.agent.program/hire-in!)
        observe*       (load/resolve! 'dvergr.agent.program/observe)
        require-scoped-run!* (load/resolve! 'dvergr.agent.authority/require-scoped-run!)
        snapshot*      (load/resolve! 'dvergr.agent.observation/snapshot)
        read-output*   (load/resolve! 'dvergr.agent.output/read-output)
        issue-receipt* (load/resolve! 'dvergr.agent.observation/issue-receipt!)
        revoke-receipt* (load/resolve! 'dvergr.agent.observation/revoke-receipt!)
        lifecycle-activity* activity/lifecycle-activity
        message*       (load/resolve! 'dvergr.discourse/message)
        post*          (load/resolve! 'dvergr.discourse/post!)
        cancel*        (load/resolve! 'dvergr.agent.program/cancel!)
        run-id*        (load/resolve! 'dvergr.agent.program/run-id)
        ;; the result (a deferred) and owned result (a task); the agent
        ;; surface keeps the old names until port step 6c
        result-spin*   (load/resolve! 'dvergr.agent.program/result)
        owned-result-spin* (load/resolve! 'dvergr.agent.program/owned-result)
        room-balance*  resource/balance
        run-balance*   resource/run-funds
        room-lookup*   rreg/lookup
        start-experiment* (load/resolve! 'dvergr.agent.subexperiment/start!)
        invoke-experiment* invocations/invoke!
        offered*       (load/resolve! 'dvergr.agent.evaluators/offered)
        selected-ctx   #(runtime-ctx/selected-world spindel-ctx)
        current-room-id #(or (when binding-resolver
                               (:room-runtime-id (binding-resolver)))
                             room-id)
        current-room   (fn []
                         (when-let [room-id (current-room-id)]
                           (spindel/with-world (selected-ctx)
                             (room-lookup* room-id))))
        room!          (fn []
                         (or (current-room)
                             (throw (ex-info
                                     "No current Room — agent execution is room-scoped"
                                     {:type ::no-current-room
                                      :room-id room-id}))))
        control-room!  (fn [work-room]
                         ;; A native Run owns records/wallets in its exact
                         ;; original control Room, even when its work world
                         ;; descends from an independent clean fixture. This
                         ;; capability is not a world-store selector or lease.
                         (if (contains? agent-program-ceiling :control-room)
                           (or (:control-room agent-program-ceiling)
                               (throw (ex-info "Run has no original control owner"
                                               {:type ::missing-control-room})))
                           (loop [candidate work-room]
                             (if (some-> candidate :meta deref :run-world?)
                               (if-let [parent (room-lookup* (:parent-id candidate))]
                                 (recur parent)
                                 (throw (ex-info
                                         "Run world has no registered control ancestor"
                                         {:type ::missing-control-room
                                          :room-id (:id candidate)
                                          :parent-id (:parent-id candidate)})))
                               candidate))))
        hire-fn        (fn [roster agent-ref opts]
                         (let [work-room (room!)
                               control-room (control-room! work-room)
                               definition (lookup-agent* roster agent-ref)
                               kind (get-in definition [:agent/program :kind])
                               allowed-kinds (:program-kinds agent-program-ceiling)
                               ambient-parent (:parent-run agent-program-ceiling)]
                           (when (= :deferred (:settlement opts))
                             (throw (ex-info
                                     "Deferred settlement is reserved for trusted host policies"
                                     {:type ::deferred-settlement-forbidden})))
                           ;; a kind the ceiling allows, or one it allows when
                           ;; the grant funds provider calls (`resource/funded-grant?`)
                           (when (and allowed-kinds
                                      (not (contains? allowed-kinds kind))
                                      (not (and (contains? (:funded-program-kinds agent-program-ceiling) kind)
                                                (resource/funded-grant?
                                                 (:resources opts)
                                                 (:money-governed? agent-program-ceiling)))))
                             (throw (ex-info
                                     (if (contains? (:funded-program-kinds agent-program-ceiling) kind)
                                       (str "Without a grant a model agent exceeds this sandbox's delegation ceiling. Give it one from this Run's money (see dvergr.agent/balance): "
                                            (if (:money-governed? agent-program-ceiling)
                                              ":resources {\"microUSD\" 1000000M}, for a dollar"
                                              ":resources {\"microUSD\" 1000000M \"model-dispatch\" 40M}, for a dollar and 40 calls"))
                                       "Child program exceeds this sandbox's delegation ceiling")
                                     {:type ::program-ceiling-exceeded
                                      :agent-ref agent-ref
                                      :program-kind kind
                                      :allowed-program-kinds allowed-kinds
                                      :funded-program-kinds (:funded-program-kinds agent-program-ceiling)})))
                           ;; a program that declares models calls providers
                           ;; on its own account: under a ceiling it needs a
                           ;; grant that funds them, as an `:llm` child does.
                           ;; The hirer's own model grant funds nothing here.
                           (when (and allowed-kinds
                                      (roster/granted-models definition)
                                      (not (resource/funded-grant? (:resources opts) (:money-governed? agent-program-ceiling))))
                             (throw (ex-info
                                     "A child program that calls models needs a grant that funds them: \"microUSD\" and, unless its hirer is governed by money, \"model-dispatch\""
                                     {:type ::program-ceiling-exceeded
                                      :agent-ref agent-ref
                                      :program-kind kind
                                      :models (roster/granted-models definition)})))
                           (when (and ambient-parent
                                      (contains? opts :parent-run)
                                      (not= ambient-parent (:parent-run opts)))
                             (throw (ex-info
                                     "Child parent must be the current Run"
                                     {:type ::parent-run-exceeds-authority
                                      :parent-run (:parent-run opts)
                                      :current-run ambient-parent})))
                           (spindel/with-world (:ctx work-room)
                             (let [admit-child!
                                   #(hire-in* control-room work-room roster agent-ref
                                              (if (and ambient-parent
                                                       (not (contains? opts :parent-run)))
                                                (assoc opts :parent-run ambient-parent)
                                                opts)
                                              (select-keys agent-program-ceiling [:experiment-capabilities :delegation-policy]))]
                               (let [handle (if-let [own-child! (:own-child! agent-program-ceiling)]
                                              (own-child! admit-child!)
                                              (admit-child!))]
                                 (when-let [hired! (:hired! agent-program-ceiling)] (hired! handle))
                                 handle)))))
        ;; An agent without tools can only talk: hired for work, it answers
        ;; at once and its Run completes, which looks like success.
        sandbox-make-agent
        (fn [roster spec]
          (when (and (= :llm (:kind (or (:program spec) (:agent/program spec))))
                     (not= :text (:execution-mode (or (:program spec) (:agent/program spec))))
                     (not-any? #(or (contains? spec %) (contains? (:roster/defaults roster) %)) [:tools :agent/tools]))
            (throw (ex-info (str "A model agent names its :tools: :dev-toolbelt (files, shell and REPL), :readonly (without the file tools that write), "
                                 "a set such as #{:shell :read-file}, or #{} for one that only answers")
                            {:type ::tools-not-named :agent (or (:id spec) (:agent/id spec))})))
          (make-agent* roster spec))
        run-experiment-fn
        (fn run-experiment-fn
          ([roster experiment] (run-experiment-fn roster experiment {}))
          ([roster experiment opts]
           (let [work-room (room!)
                 control-room (control-room! work-room)]
             (spindel/with-world (:ctx work-room)
               (start-experiment* control-room work-room roster experiment opts agent-program-ceiling)))))
        evaluate-fn
        (fn evaluate-fn [roster agent-def environment]
          ;; one cell: the sub-experiment's admission checks (candidate within
          ;; the ceiling, evaluator offered, discard settlement), then the
          ;; evaluation as a task of the caller, so it may be awaited in a
          ;; body or a particle and is cancelled with it. Evaluations of one
          ;; Room wait for a permit (`evaluation-permits`): particles in
          ;; forked worlds share the Room's host capacity.
          (let [work-room (room!)
                control-room (control-room! work-room)
                definition (make-experiment* {:id :agent/evaluate
                                              :dataset (make-dataset* {:id :agent/evaluate
                                                                       :environments [environment]})
                                              :candidates [agent-def]})
                ;; with no funding opts the plan refuses a candidate that
                ;; needs a grant (run-experiment! funds it)
                {:keys [capabilities]}
                ((load/resolve! 'dvergr.agent.experiment-admission/plan)
                 roster definition {} agent-program-ceiling)
                candidate (first (:experiment/candidates definition))
                evaluator (get (:evaluators capabilities) (:environment/verifier environment))
                opts (cond-> (assoc (select-keys agent-program-ceiling [:experiment-capabilities :delegation-policy])
                                    :world-parent work-room)
                       (:parent-run agent-program-ceiling) (assoc :parent-run (:parent-run agent-program-ceiling)))
                ^java.util.concurrent.Semaphore permits (evaluation-permits control-room)
                evaluate* (load/resolve! 'dvergr.agent.evaluation/evaluate)
                passed?* (load/resolve! 'dvergr.agent.experiment/passed?)]
            (spindel/task
             (host/cancellable (.acquire permits))
             (try
               (let [{:keys [attempt] :as r}
                     (spindel/await (spindel/with-world (:ctx work-room)
                                      (evaluate* control-room roster (:candidate/agent candidate)
                                                 environment evaluator opts)))
                     receipt (:attempt/receipt attempt)]
                 {:reward (:attempt/reward receipt)
                  :passed? (passed?* receipt)
                  :checks (:attempt/checks receipt)
                  :attempt (:attempt/id attempt)
                  :value (get-in r [:run/result :run/value])})
               (finally (.release permits))))))
        invoke-experiment-fn
        (fn [ref roster opts]
          (let [work-room (room!)
                control-room (control-room! work-room)]
            (spindel/with-world (:ctx work-room)
              (invoke-experiment* control-room work-room agent-program-ceiling ref roster opts))))
        observe-fn     (fn [handle-or-id]
                         (let [work-room (room!)
                               control-room (control-room! work-room)]
                           (spindel/with-world (:ctx work-room)
                             (when-let [scope (:parent-run agent-program-ceiling)]
                               (require-scoped-run!* control-room scope (if (uuid? handle-or-id) handle-or-id (run-id* handle-or-id))))
                             (observe* control-room handle-or-id))))
        inspect-fn     (fn inspect-fn
                         ([] (inspect-fn {}))
                         ([opts]
                          (let [work-room (room!)
                                control-room (control-room! work-room)
                                scope-run-id (:parent-run agent-program-ceiling)]
                            (when-not scope-run-id
                              (throw
                               (ex-info
                                "agent/inspect requires an ambient Run scope"
                                {:type ::inspection-scope-required})))
                            (spindel/with-world (:ctx work-room)
                              (let [view (snapshot* control-room scope-run-id opts)
                                    receipt-id (issue-receipt* scope-run-id)
                                    receipt
                                    (assoc
                                     (lifecycle-activity*
                                      scope-run-id :observation :inspect
                                      :completed nil)
                                     :activity/id receipt-id)]
                                (try
                                  (post* control-room
                                         (message*
                                          :system :_activity
                                          "Inspected scoped execution tree"
                                          nil
                                          {:role :tool
                                           :run-id scope-run-id
                                           :activities [receipt]}))
                                  (assoc view :observation/receipt-id receipt-id)
                                  (catch Throwable error
                                    (revoke-receipt* scope-run-id receipt-id)
                                    (throw error))))))))
        attempt-output-fn
        (fn attempt-output-fn
          ([id] (attempt-output-fn id {}))
          ([id opts]
           (let [work-room (room!)
                 control-room (control-room! work-room)]
             (spindel/with-world (:ctx work-room)
               (read-output* control-room (:parent-run agent-program-ceiling) id opts)))))
        cancel-fn      (fn [handle-or-id]
                         ;; Run cancellation tokens are process-local. Binding
                         ;; the Room ctx keeps this boundary consistent with
                         ;; hire/observe and ready for a Spindel-local registry.
                         (let [work-room (room!)
                               control-room (control-room! work-room)]
                           (spindel/with-world (:ctx work-room)
                             (when-let [scope (:parent-run agent-program-ceiling)]
                               (require-scoped-run!* control-room scope (if (uuid? handle-or-id) handle-or-id (run-id* handle-or-id))))
                             (cancel* control-room handle-or-id))))
        result-spin-fn (fn [handle]
                         (if-let [run-id (:parent-run agent-program-ceiling)]
                           (result-spin* run-id handle)
                           (result-spin* handle)))
        owned-result-spin-fn
        (fn [handle]
          (if-let [run-id (:parent-run agent-program-ceiling)]
            (owned-result-spin* run-id handle)
            (owned-result-spin* handle)))
        race-runs-fn
        (fn [& args]
          (let [[handles {:keys [timeout-ms]}] (if (map? (last args))
                                                 [(butlast args) (last args)]
                                                 [args {}])]
            (when (empty? handles)
              (throw (ex-info "race-runs needs at least one RunHandle" {:type ::empty-race})))
            ;; the branches are created in the race's body: its children, so
            ;; the losers (no other creditor) are cancelled when one wins
            ;; (T6), and with them their Runs (`owned-result`, K1)
            (spindel/task
             (let [branches (cond-> (mapv owned-result-spin-fn handles)
                              timeout-ms (conj (spindel/task (spindel/sleep timeout-ms) ::timeout)))
                   v (spindel/await-any branches)]
               (if (= ::timeout v)
                 (throw (ex-info "No raced Run finished in time"
                                 {:type ::race-timeout :timeout-ms timeout-ms}))
                 v)))))
        host-only      (fn [op f]
                         (with-meta (fn [& args] (host/refuse-in-body! op {}) (apply f args)) (meta f)))
        message-run    (fn [kind]
                         (host-only (str "dvergr.agent/" (name kind))
                                    (gated effects
                                           (fn [to & _]
                                             {:effect :run/message
                                              :resource {:to (str (if (= :parent to) :parent (run-id* to)))}})
                                           (fn [to text & [question-id]]
                                             (let [work (room!)]
                                               (spindel/with-world (:ctx work)
                                                 ((load/resolve! 'dvergr.agent.program/send!)
                                                  (control-room! work) (:parent-run agent-program-ceiling)
                                                  to kind text question-id)))))))
        balance-fn     (fn []
                         (let [work-room (room!)
                               control-room (control-room! work-room)]
                           (if-let [run-id (:parent-run agent-program-ceiling)]
                             (run-balance* control-room run-id)
                             (room-balance* control-room))))
        ;; the current Run's subtree only, as `inspect`: no parent or sibling
        spend-by-role-fn (fn []
                           (let [run-id (or (:parent-run agent-program-ceiling)
                                            (throw (ex-info "spend-by-role needs a current Run"
                                                            {:type ::no-current-run})))]
                             ((load/resolve! 'dvergr.agent.budget/spend-by-role)
                              (control-room! (room!)) run-id)))]
    (sci/add-namespace!
     sci-ctx 'dvergr.agent
     (doc/with-docs
       {'roster       (via-var make-roster*)
        'make-agent   sandbox-make-agent
        'revise-agent (via-var revise-agent*)
        'lookup       (via-var lookup-agent*)
        'ref          (via-var agent-ref*)
        'list         (via-var agents*)
        'select       (via-var select-agents*)
        'environment  (via-var make-environment*)
        'environment-ref (via-var environment-ref*)
        'dataset      (via-var make-dataset*)
        'dataset-ref  (via-var dataset-ref*)
        'experiment   (via-var make-experiment*)
        'experiment-ref (via-var experiment-ref*)
        'room-id      (fn [] (:id (room!)))
        'message-at   (fn [position]
                        (let [work (room!)]
                          (when-not (identical? (:ctx work) (spindel/current-world))
                            (throw (ex-info "Read messages in the Run's own world" {:type ::foreign-world})))
                          ((load/resolve! 'dvergr.agent.program/message-at)
                           (control-room! work) (:parent-run agent-program-ceiling) position)))
        'send!        (message-run :note)
        'ask-parent!  (partial (message-run :ask) :parent)
        'reply!       (message-run :reply)
        'hire!        (host-only "dvergr.agent/hire!"
                                 (gated effects (fn [_ agent-ref & _] {:effect :run/start :resource {:agent (str agent-ref)}})
                                        hire-fn))
        'run-experiment! (gated effects (fn [_ experiment & _]
                                          {:effect :run/start
                                           ;; The value is an observer task,
                                           ;; not the eventual experiment data.
                                           :result-of (constantly nil)
                                           :resource {:experiment (str (or (:id experiment) (:experiment/id experiment)))}})
                                (host-only "dvergr.agent/run-experiment!" run-experiment-fn))
        'evaluate     (gated effects (fn [_ agent-def & _]
                                       {:effect :run/start :result-of (constantly nil)
                                        :resource {:agent (str (:agent/id agent-def))}})
                             evaluate-fn)
        'invoke-experiment! (gated effects (fn [ref & _]
                                             {:effect :run/start :result-of (constantly nil)
                                              :resource {:invocation ref}})
                                   (host-only "dvergr.agent/invoke-experiment!" invoke-experiment-fn))
        'offered      (fn [] (if (contains? agent-program-ceiling :experiment-capabilities)
                               (offered* (:experiment-capabilities agent-program-ceiling))
                               (offered*)))
        'delegation-policy (fn [] (:delegation-policy agent-program-ceiling))
        'current-run-id (fn [] (:parent-run agent-program-ceiling))
        'observe      observe-fn
        'inspect      (host-only "dvergr.agent/inspect" inspect-fn)
        'attempt-output attempt-output-fn
        'read-file    (fn [handle path]
                        (let [read* (load/resolve! 'dvergr.agent.program/read-file)]
                          (if-let [scope (:parent-run agent-program-ceiling)]
                            (let [hirer (room!)
                                  row (require-scoped-run!* (control-room! hirer) scope (run-id* handle))]
                              (spindel/with-world (:ctx hirer)
                                (read* handle path hirer (when (= scope (:run/parent row)) row))))
                            (read* handle path))))
        'cancel!      (host-only "dvergr.agent/cancel!"
                                 (gated effects (fn [handle] {:effect :run/cancel :resource {:run (str (or (:run/id handle) handle))}})
                                        cancel-fn))
        'balance      balance-fn
        'split        (fn [resources shares]
                        ((load/resolve! 'dvergr.agent.budget/split) resources shares))
        'spend-by-role spend-by-role-fn
        'run-id       (via-var run-id*)
        'result       result-spin-fn
        'owned-result owned-result-spin-fn
        'race-runs    race-runs-fn
        'result-spin  result-spin-fn
        'owned-result-spin owned-result-spin-fn}
       (with-schemas
         '{roster      [([] [opts]) "Create an immutable Roster value. Options may include portable :id, :defaults, :scope, and :metadata data."]
           make-agent   [([roster spec]) "Return a NEW Roster containing `spec`. Programs: :echo, :scripted, bounded :llm, or pinned {:kind :sci :source string :entrypoint qualified-symbol :args vector :timeout-ms n}. SCI runs source then invokes the entrypoint with task followed by args; returns bounded portable data. A :sci program that calls models declares them: :models #{id ...} (and :budget-dollars n, default 0.50; :max-model-calls n, default 50); its code then names one in (llm/call prompt content {:model id}), one call at a time, and it is hired or evaluated as a paid candidate (a grant that funds it). SCI requires explicit program-kind admission in a restrictive host policy. Pure: input unchanged."]
           revise-agent [([roster id patch]) "Return a NEW Roster with AgentDef `id` revised and its version incremented."]
           lookup       [([roster id-or-ref]) "Resolve an AgentDef by keyword id or versioned AgentRef. A stale versioned ref is an error."]
           ref          [([agent-def]) "Return the stable {:agent/id :agent/version} reference for an AgentDef."]
           list         [([roster]) "All AgentDefs in a Roster, deterministically ordered by id."]
           select       [([roster selector]) "Select AgentDefs by :id, :status, :skill/:skills, and exact portable :where data."]
           environment  [([spec]) "Create a portable, content-addressed EnvironmentDef. Requires :id, :task, and trusted verifier ref {:id keyword :version n}; optional :limits/:world/:metadata stay data, never live functions or handles. With verifier {:id :checks/expect :version 1}, :expect is a check as data on the Run's value: {:equals v} {:in #{v ...}} {:matches \"regex\"} (whole string) {:keys {k check}} {:all [check ...]} {:any [check ...]} {:not check}; reward 1.0 when it holds. Validated here; the candidate gets only :task."]
           environment-ref [([environment]) "Return the stable logical/version/content reference for one exact EnvironmentDef. Individual execution Run IDs remain unique."]
           dataset      [([spec]) "Create a portable DatasetDef from a non-empty vector of exact EnvironmentDefs. Dataset construction is pure and content-addressed."]
           dataset-ref  [([dataset]) "Return the stable logical/version/content reference for one exact DatasetDef."]
           experiment   [([spec]) "Create a portable full-factorial ExperimentDef. Requires a DatasetDef and a non-empty vector of AgentDefs; repetitions default to one. Candidates bind exact AgentDef content. Concurrency and admission ceilings remain host policy."]
           experiment-ref [([experiment]) "Return the stable logical/version/content reference for one exact ExperimentDef. Running and trusted scoring remain host-owned capabilities."]
           room-id      [([]) "Return the live identity of the current Room/world. In an isolated fork this is the child Room, not its parent."]
           message-at   [([position]) "SCI Run only. A passive Spindel task for one zero-based inbox position. Await the next message or reread an earlier one. Replies carry :reply-to and questions :question-id."]
           ask-parent!  [([text]) "Ask the parent a question. Returns the question UUID. The next model step waits up to 30 seconds. SCI programs choose their own wait via message-at. One outstanding question per helper."]
           reply!       [([handle text question-id]) "Reply to a live direct helper's open question UUID. A stale or duplicate reply is refused."]
           send!        [([to text]) "Send up to 1024 characters to :parent or a direct SCI or model helper's handle. Returns the post UUID. SCI observes messages by position and a model receives them between admitted steps. Never block on a helper that needs your reply."]
           hire!        [([roster agent-ref opts]) "Durably start one owned AgentDef in the current Room: (dvergr.agent/hire! team :a {:task value :resources {\"microUSD\" 1000}}). Returns a RunHandle. The current Run remains responsible for the child even if the handle is ignored. opts: :task (required); :from (a keyword sender); :settlement (:automatic, :review or :discard); :resources, a MAP of resource coordinate → positive amount (e.g. {\"microUSD\" 1000}) split from the current Run/Room's conserved balance; :limits {:max-model-steps n :budget-dollars x}, which can only TIGHTEN the agent's own limits for this Run; :parent-run, the parent Run's uuid (defaults to the current Run and, when one is ambient, must equal it); :role, a keyword naming the part the child plays (:candidate, :judge, ...), which its spend is summed under (see `split`); :workspace, a workspace id or :default (the hired agent's default workspace in this Room, opened when it has none): the Run continues the agent's session and stores held there, and a completed Run moves the workspace forward (one Run at a time per workspace; settlement :automatic or :discard); :continue, the RunHandle of an ended Run of the same model agent: a follow-up. The agent keeps that conversation and :task is your next message. If that Run's work still waits (it settled :review), the follow-up starts from the files it left, else from your current ones. Several follow-ups of one Run branch from it, each with its own copy; :access, what it may use of the mounts you have, such as {\"/memories/plans\" :read \"/memories/draft\" :fork}: :read is read only, :fork also lets it write, in its own fork, which reaches yours when it settles :automatic and vanishes with :discard. It gets nothing you do not name. When a hired Run ends, you are told between your steps, with its answer; if you have nothing else to do, just reply, and you are asked again once it ended. Unknown keys are rejected."]
           evaluate     [([roster agent-def environment]) "One certified evaluation of `agent-def` (an AgentDef of `roster`, as `lookup` returns it) on `environment`, in a fork of the current world that is discarded afterwards, verified by an offered verifier. Returns a task of {:reward n :passed? bool :checks map :attempt uuid :value v}; usable inside task/spin bodies (await-all over several runs them in parallel). Unfunded candidates only (scripted, sci, echo); run paid ones with run-experiment!. A room runs at most 16 evaluations at once; the rest wait."]
           run-experiment! [([roster experiment] [roster experiment opts]) "Run a child experiment in forks of the current world, using only offered verifiers/setups. Returns a task of {:job uuid :status keyword :scorecard ScorecardDef (when completed) :error string}. A hired parent owns it even when ignored; cancellation joins cleanup before returning resources. opts: :parallelism (default 1), :resources (explicit aggregate grant covering every candidate/case/repetition). Paid cells require funded per-cell native-provider grants; CLI/relay execution is not admitted. Verifier scope follows recursive hires; an empty scope offers nothing."]
           invoke-experiment! [([ref roster opts]) "Invoke one exact host-offered experiment with bounded candidate revisions. The host fixes dataset, evaluator, setup and clean origin; opts cannot confer authority. The offered handler determines the result. No global fallback; an ambient Run and exact offered invocation ref are required."]
           offered      [([]) "The verifier and world-setup refs this host offers to experiments: {:evaluators [ref ...] :world-setups [ref ...]}."]
           delegation-policy [([]) "The host's portable child delegation bounds, or nil for a trusted host caller. :tools bounds tools, :sandboxes enumerates exact extension combinations, :providers permits LLM transports. Optional :program-kinds bounds interpreters (omitted: :echo/:scripted/:llm only; :sci requires opt-in). :max-attempts/:max-parallelism bound child experiments. Children cannot override this policy."]
           current-run-id [([]) "The ambient consumer Run UUID, or nil outside a hired Run. This is host-issued scope, not a caller-selected Run identity."]
           observe      [([handle-or-run-id]) "Read the current Room's durable Run projection for a RunHandle or UUID."]
           inspect      [([] [opts]) "Inspect the current Run and its structural descendants as one bounded snapshot of Runs, frontier, correlated messages, semantic activities, failures, and conserved balances. Inside a hired agent this cannot see parent or sibling Runs, and inspection without an ambient Run fails closed. A durable semantic receipt identifies the inspection. Options: :run-limit, :message-limit, :content-limit, :content-budget, :detail-limit."]
           attempt-output [([attempt-id] [attempt-id opts]) "Read deliberately published :agent/output from a certified Attempt in the current Run subtree. Private verifier evidence is never returned. opts: :path (map keys/vector indices, at most 16), :offset/:length for string chunks (UTF-16 units; length at most 16384). Maps/collections are bounded; select a smaller path if too large. Returns immutable Attempt identity and :output, with :next-offset for further string chunks. A successful child read records a causal input; missing scope/publication fails closed."]
           read-file    [([handle path]) "The text of a file in the fork of an ended Run that you hired with :settlement :review, before you merge or discard it. For a repository handed to your direct child with :fork, use the absolute mounted path. You must still have read access."]
           cancel!      [([handle-or-run-id]) "Request cooperative cancellation of exactly one live Run. Returns true when the Run was found."]
           balance      [([]) "Return the conserved resource vector available to the current Run, or the Room root at top level."]
           split        [([resources shares]) "Divide a resource vector among roles: (dvergr.agent/split (dvergr.agent/balance) {:candidate 1/2 :judge 1/4}) returns {role grant}, each a :resources map for `hire!` with that :role. Shares are positive fractions summing to at most 1; amounts round down, and what is left stays with the current Run."]
           spend-by-role [([]) "What the current Run and its descendants consumed, summed by each Run's :role (:unassigned without one): {role resource-vector}, read from the ledger."]
           run-id       [([handle]) "Return the durable Run UUID represented by a RunHandle."]
           result       [([handle]) "Observe completion through a deferred at the top level or a task inside a consuming Run. Await in a body or deref at the top level. Passive: cancelling the awaiting work never cancels the Run. On resolution the current Run records the child as a causal input. Resolves to the result map {:run/id uuid :run/status :completed|:waiting|:cancelled|:failed :run/value … :run/world … :run/settlement-status :merged|:review|:discarded} (:review with :run/settlement-error: its work did not land, and why) (plus :run/output/:run/reason/:run/error/:run/metrics as applicable)."]
           owned-result [([handle]) "A task (a child of the calling task) that awaits the Run's result and owns the Run: when it ends without the result (cancelled, or a race decided against it) the Run is cancelled. Resolves to the same map as `result`."]
           race-runs    [([& handles] [& handles-then-opts]) "A task of the first of the hired Runs to finish (its result map); the other Runs are cancelled. A trailing {:timeout-ms n} fails the race with {:type :race-timeout} after n ms, cancelling all of them. (:run/value @(dvergr.agent/race-runs a b))"]
           result-spin  [([handle]) "Compatibility alias for `result`. Cancelling this observer leaves the Run active."]
           owned-result-spin [([handle]) "Compatibility alias for `owned-result`. Cancelling this observer before it receives the result cancels the Run."]}
         {'roster          [:function [:=> [:cat] Roster] [:=> [:cat RosterOpts] Roster]]
          'make-agent      [:=> [:cat Roster AgentSpec] Roster]
          'revise-agent    [:=> [:cat Roster :keyword [:map-of :keyword :any]] Roster]
          'lookup          [:=> [:cat Roster AgentIdOrRef] [:maybe AgentDef]]
          'ref             [:=> [:cat AgentDef] AgentRef]
          'list            [:=> [:cat Roster] [:vector AgentDef]]
          'select          [:=> [:cat Roster AgentSelector] [:vector AgentDef]]
          'environment     [:=> [:cat EnvironmentSpec] EnvironmentDef]
          'environment-ref [:=> [:cat EnvironmentDef] EnvironmentRef]
          'dataset         [:=> [:cat DatasetSpec] DatasetDef]
          'dataset-ref     [:=> [:cat DatasetDef] DatasetRef]
          'experiment      [:=> [:cat ExperimentSpec] ExperimentDef]
          'experiment-ref  [:=> [:cat ExperimentDef] ExperimentRef]
          'room-id         [:=> [:cat] :keyword]
          'message-at      [:=> [:cat :int] :any]
          'ask-parent!     [:=> [:cat :string] :uuid]
          'reply!          [:=> [:cat RunHandle :string :uuid] :uuid]
          'send!           [:=> [:cat [:or [:= :parent] RunHandle] :string] :uuid]
          'hire!           [:=> [:cat Roster AgentIdOrRef HireOpts] RunHandle]
          'evaluate        [:=> [:cat Roster AgentDef EnvironmentDef] :any]
          'run-experiment! [:function [:=> [:cat Roster :map] :any] [:=> [:cat Roster :map :map] :any]]
          'invoke-experiment! [:=> [:cat :map Roster :map] :any]
          'offered         [:=> [:cat] :map]
          'delegation-policy [:=> [:cat] [:maybe :map]]
          'current-run-id   [:=> [:cat] [:maybe :uuid]]
          'observe         [:=> [:cat [:or :uuid RunHandle]] [:maybe Run]]
          'inspect         [:function [:=> [:cat] Observation]
                            [:=> [:cat InspectOpts] Observation]]
          'attempt-output  [:function [:=> [:cat :uuid] :map]
                            [:=> [:cat :uuid :map] :map]]
          'read-file       [:=> [:cat RunHandle :string] :string]
          'cancel!         [:=> [:cat [:or :uuid RunHandle]] :boolean]
          'balance         [:=> [:cat] Balance]
          'split           [:=> [:cat Balance [:map-of :keyword 'number?]] [:map-of :keyword Balance]]
          'spend-by-role   [:=> [:cat] [:map-of :keyword Balance]]
          'run-id          [:=> [:cat RunHandle] :uuid]
          'result          [:=> [:cat RunHandle] :any]
          'owned-result    [:=> [:cat RunHandle] :any]
          'race-runs       [:=> [:cat [:* :any]] :any]
          'result-spin     [:=> [:cat RunHandle] :any]
          'owned-result-spin [:=> [:cat RunHandle] :any]})))))

(defn add-agents-ns!
  "Expose the agent registry as 'agents namespace in SCI.

   Lets var ground-truth which personalities are actually running in
   THIS daemon (not just which ones the profile mentions). When the
   user asks 'have Skald draft a post', var should `(agents/list)`
   first to confirm Skald is online before calling `(room/join! …)`.

   Usage:
     (require '[agents])
     (agents/list)                       ; all registered agents
     (agents/lookup :skald)               ; full entry or nil
     (agents/online? :huginn)             ; convenience boolean
     (agents/by-tag :coding)              ; ids matching a tag"
  [sci-ctx]
  (let [online-actors* actors/online-actors
        online?*       actors/online?
        list-fn      (fn [] (online-actors*))
        lookup-fn    (fn [id] (some #(when (= id (:id %)) %) (online-actors*)))
        online?-fn   (fn [id] (online?* id))
        by-tag-fn    (fn [tag] (filterv #(contains? (:tags %) tag) (online-actors*)))]
    (sci/add-namespace! sci-ctx 'dvergr.agents
                        (doc/with-docs
                          {'list    list-fn
                           'lookup  lookup-fn
                           'online? online?-fn
                           'by-tag  by-tag-fn}
                          (with-schemas
                            '{list    [([]) "Every agent currently ONLINE in this daemon, as a vector of entries. Ground-truth for who can actually take work right now — a profile mentioning an agent does not mean it is running."]
                              lookup  [([id]) "The full entry for one agent id (e.g. :skald), or nil if it is not online."]
                              online? [([id]) "Whether an agent id is running right now. Check before dispatching work to it."]
                              by-tag  [([tag]) "Online agents whose :tags contain `tag` (e.g. :coding) — a vector, possibly empty."]}
                            {'list    [:=> [:cat] [:vector OnlineAgent]]
                             'lookup  [:=> [:cat :keyword] [:maybe OnlineAgent]]
                             'online? [:=> [:cat :keyword] :boolean]
                             'by-tag  [:=> [:cat :keyword] [:vector OnlineAgent]]})))))

(defn- public-definition
  "A skill definition as sandbox code sees it: a room skill's `:storage` is
   the host's handle on the room repository, not data about the skill."
  [definition]
  (dissoc definition :storage))

(defn add-skills-ns!
  "Expose the skill registry + dispatch as the `dvergr.skills` namespace in SCI.

   Usage:
     (dvergr.skills/all)                 ; every skill on disk
     (dvergr.skills/find :research)      ; skill maps providing :research
     (dvergr.skills/providers :research) ; actor-ids that declare :research
     (dvergr.skills/rank :research)      ; ranked online providers
     (dvergr.skills/dispatch :research)  ; the single best provider (actor map or nil)"
  [sci-ctx conn & [effects]]
  (let [load-all*   skills/load-all
        read-skill* skills/read-skill
        find-prov   skills/find-providers
        rank-prov   skills/rank-providers
        dispatch    skills/dispatch-target
        dispatch!*  skills/dispatch!
        author*     definitions/author!
        promote*    definitions/promote!
        room-repo   workspace/workspace-root
        room-repo!  (fn [op]
                      (or (room-repo)
                          (throw (ex-info (str "skills/" op " needs a room sandbox repo (no room workspace bound)")
                                          {:op (symbol op)}))))
        provides?   (fn [tag s] (some #(= tag %) (:provides s)))
        ;; a skill file written into the room repo is a file write (dvergr.effects)
        ;; its size is what a quota counts: the frontmatter and the body (an
        ;; upper bound of the rendered file)
        utf8        (fn [x] (alength (.getBytes (str x) "UTF-8")))
        skill-resource (fn [skill-name]
                         ;; step 6 names the sandbox's world; the current one until then
                         (let [workspace (some-> (spindel/current-world)
                                                 (geschichte/optional-workspace))
                               id (or (:system-id workspace)
                                      (sys-rooms/connection-system-id (:world workspace) (:conn workspace)))]
                           (cond-> {:path (str "skills/" skill-name ".md")}
                             id (assoc :system-id id))))
        skill-write (fn [skill-name frontmatter body]
                      {:effect :fs/write :resource (skill-resource skill-name)
                       :bytes (+ (utf8 (pr-str frontmatter)) (utf8 body))})
        ;; promoting rewrites the room skill's file: its size, read here
        ;; (reads are free); unknown when there is no such skill, which then
        ;; fails before writing
        promote-write (fn [skill-name by date]
                        (let [d (try (get (load-all* (room-repo)) (str skill-name)) (catch Throwable _ nil))]
                          (cond-> {:effect :fs/write :resource (skill-resource skill-name)}
                            d (assoc :bytes (+ (:bytes (skill-write skill-name (dissoc d :body) (:body d)))
                                               (utf8 (str "vetted_by: " by "\nvetted_at: " date "\n")))))))]
    (sci/add-namespace! sci-ctx 'dvergr.skills
                        (doc/with-docs
                          {'all       (fn [] (update-vals (load-all* (room-repo)) public-definition))
                         ;; Progressive disclosure: the system prompt shows a
                         ;; brief index; pull a skill's FULL instructions here.
                           'read      (fn [skill-name] (read-skill* skill-name (room-repo)))
                           'find      (fn [provides-tag]
                                        (into [] (comp (filter #(provides? provides-tag %))
                                                       (map public-definition))
                                              (vals (load-all* (room-repo)))))
                           'providers (fn [skill] (find-prov conn skill))
                           'rank      (fn [skill] (rank-prov conn skill))
                           'dispatch  (fn [skill] (dispatch conn skill))
                           'dispatch! (gated effects
                                             (fn [skill & _] {:effect :task/write
                                                              :resource {:op :dispatch :skill (str skill)}
                                                              ;; a transport may deliver it
                                                              ;; (Telegram, MCP): it reaches out
                                                              :class #{:network :egress}})
                                             (fn [skill opts]
                                               (dispatch!* conn skill opts)))
                         ;; Authoring lifecycle (writes into THIS room's repo —
                         ;; versioned + forkable + mergeable). Agent-authored
                         ;; skills land `vetted: false`, so the vetting gate keeps
                         ;; them out of prompts until a reviewer promotes them.
                           'author!   (gated effects skill-write
                                             (fn [skill-name frontmatter body]
                                               (author* "skills" (room-repo! "author!") (str skill-name)
                                                        frontmatter (str body))))
                         ;; Lift external content (an openclaw/Claude skill, a URL
                         ;; you fetched) into the room as an UNVETTED skill.
                           'lift!     (gated effects (fn [skill-name source body] (skill-write skill-name {:source source} body))
                                             (fn [skill-name source body]
                                               (author* "skills" (room-repo! "lift!") (str skill-name)
                                                        {:source (str source) :vetted false} (str body))))
                         ;; Promote a room skill to vetted (reviewer action).
                         ;; Only the ROOM's own skills: user/project/builtin
                         ;; definitions live outside the room repo (a sandbox
                         ;; must not rewrite ~/.dvergr or the classpath).
                           'promote!  (gated effects promote-write
                                             (fn [skill-name by date]
                                               (let [definition (get (load-all* (room-repo! "promote!"))
                                                                     (str skill-name))]
                                                 (cond
                                                   (nil? definition)
                                                   (throw (ex-info (str "no such skill to promote: " skill-name) {}))

                                                   (not= :room (:scope definition))
                                                   (throw (ex-info (str "skills/promote!: " skill-name
                                                                        " is a " (name (:scope definition))
                                                                        " skill, not one of this room's — only room skills can be promoted here")
                                                                   {:skill (str skill-name) :scope (:scope definition)}))

                                                   :else
                                                   (do (promote* definition (str by) (str date)) true)))))}
                          (with-schemas
                            '{all       [([]) "Every skill visible here — on disk plus any this room defines (the room's own take precedence). A map of skill-name → definition."]
                              read      [([skill-name]) "The FULL instructions for one skill. The system prompt carries only a brief index; pull the body with this before following a skill."]
                              find      [([provides-tag]) "Skill definitions that provide `provides-tag` (e.g. :research) — a vector, possibly empty. Includes this room's own skills (as `all` does)."]
                              providers [([skill]) "Actor-ids that declare they can perform `skill`, whether or not they are online."]
                              rank      [([skill]) "Providers of `skill` ranked by suitability, ONLINE ones only."]
                              dispatch  [([skill]) "The single best online provider for `skill` (an actor map), or nil if nobody can take it."]
                              dispatch! [([skill opts]) "Actually hand `skill` to its best provider. `opts` carries the payload for the receiving actor."]
                              author!   [([skill-name frontmatter body]) "Write a NEW skill into this room's repo (versioned, forkable, mergeable). Lands `vetted: false`, so it stays out of prompts until a reviewer promotes it. Throws if no room workspace is bound."]
                              lift!     [([skill-name source body]) "Import external content (another agent's skill, a fetched URL) into the room as an UNVETTED skill, recording `source`. Throws if no room workspace is bound."]
                              promote!  [([skill-name by date]) "Mark one of THIS room's skills vetted — a REVIEWER action; this is what lets it appear in prompts. Throws if there is no such skill, if it is not a room skill (user/project/built-in skills are not promotable from here), or if no room workspace is bound."]}
                            {'all       [:=> [:cat] [:map-of :string SkillDef]]
                             'read      [:=> [:cat SkillName] [:maybe :string]]
                             'find      [:=> [:cat :keyword] [:vector SkillDef]]
                             'providers [:=> [:cat :keyword] [:vector :keyword]]
                             'rank      [:=> [:cat :keyword] [:vector Actor]]
                             'dispatch  [:=> [:cat :keyword] [:maybe Actor]]
                             'dispatch! [:=> [:cat :keyword
                                              [:map
                                               [:task :string]
                                               [:room-id {:optional true} :keyword]
                                               [:from-actor {:optional true} [:maybe :keyword]]]]
                                         DispatchResult]
                             'author!   [:=> [:cat SkillName [:map-of :keyword :any] :any] :string]
                             'lift!     [:=> [:cat SkillName :any :any] :string]
                             'promote!  [:=> [:cat SkillName :any :any] [:= true]]})))))

(defn- acting-agent-fn
  "The acting agent's id from the world binding, or nil for a sandbox with no
   agent (the host, tests). MCP connections act as `:mcp/<profile>`."
  [binding-resolver]
  #(some-> binding-resolver (apply []) :agent-id))

(defn- refuse! [msg data]
  (throw (ex-info msg (assoc data :refused true))))

(defn add-actors-ns!
  "Expose the durable actor table as 'actors namespace in SCI.

   The runtime 'agents namespace (above) answers \"who is alive right
   now\" by consulting the in-context registry. 'actors answers \"who
   does the system know about\" — including offline / retired actors.
   It also lets var spawn new agents and dismiss them, with changes
   persisted to Datahike.

   Usage:
     (require '[actors])
     (actors/list)                          ; every durable actor
     (actors/list :kind :agent :status :online)
     (actors/lookup :var)                   ; the durable row
     (actors/online? :var)                  ; runtime check
     (actors/spawn-agent! {:id :scribe
                            :name \"Scribe\"
                            :profile-ref \"scribe.md\"
                            :skills #{:writing}
                            :config {:provider :fireworks
                                     :model \"...\"}})
     (actors/dismiss! :scribe)              ; flag :status :retired
     (actors/update! :scribe {:skills #{:prose :writing}})
     (actors/add-skill! :scribe :prose)
     (actors/remove-skill! :scribe :writing)"
  [sci-ctx conn & [binding-resolver effects]]
  (let [acting          (acting-agent-fn binding-resolver)
        list-fn         actors/list-actors
        lookup-fn       actors/lookup
        online?-fn      actors/online?
        spawn-agent-fn  actors/spawn-agent!
        spawn-human-fn  actors/spawn-human!
        dismiss-fn      actors/dismiss!
        update-fn       actors/update-actor!
        add-skill-fn    actors/add-skill!
        remove-skill-fn actors/remove-skill!
        ;; every write is an effect (dvergr.effects) on the system-wide registry
        write (fn [op f] (gated effects (fn [x & _] {:effect :actor/write
                                                     :resource {:op op :actor (str (if (map? x) (:id x) x))}})
                                f))
        ;; An agent writes its own row and the rows of agents it spawned
        ;; (recorded as `:spawned-by` in their config), nothing else.
        own!  (fn [id]
                (let [me (acting)]
                  (when-not (or (effects/full-reach? me)
                                (= id me)
                                (= me (get-in (lookup-fn conn id) [:config :spawned-by])))
                    (refuse! (str (name me) " may change only its own actor row and agents it spawned, not " id)
                             {:actor id :acting me}))))
        spawn! (fn [opts]
                 (let [me (acting)]
                   (if (effects/full-reach? me)
                     (spawn-agent-fn conn opts)
                     (do
                       ;; spawn-agent! upserts: an existing id is not a new agent
                       (when (lookup-fn conn (:id opts))
                         (refuse! (str (:id opts) " exists; spawn-agent! creates a new agent")
                                  {:actor (:id opts) :acting me}))
                       (spawn-agent-fn conn (assoc-in opts [:config :spawned-by] me))))))]
    (sci/add-namespace! sci-ctx 'dvergr.actors
                        (doc/with-docs
                          {'list          (fn [& kvs] (apply list-fn conn kvs))
                           'lookup        (fn [id]      (lookup-fn conn id))
                           'online?       (fn [id]      (online?-fn id))
                           'spawn-agent!  (write :spawn spawn!)
                           ;; a human actor maps channel identities (e.g. a
                           ;; Telegram id) onto a person: the owner's to do
                           'spawn-human!  (write :spawn-human
                                                 (fn [opts]
                                                   (let [me (acting)]
                                                     (when-not (effects/full-reach? me)
                                                       (refuse! "spawn-human! is for the room's owner, not an agent"
                                                                {:acting me}))
                                                     (spawn-human-fn conn opts))))
                           'dismiss!      (write :dismiss (fn [id] (own! id) (dismiss-fn conn id)))
                           'update!       (write :update (fn [id patch] (own! id) (update-fn conn id patch)))
                           'add-skill!    (write :add-skill (fn [id skill] (own! id) (add-skill-fn conn id skill)))
                           'remove-skill! (write :remove-skill (fn [id skill] (own! id) (remove-skill-fn conn id skill)))}
                          (with-schemas
                            '{list          [([] [& {:keys [kind status]}]) "Every DURABLE actor the system knows — including offline and retired ones (contrast dvergr.agents/list, which is who is alive now). Filter with :kind (:agent/:human) and :status (e.g. :online, :retired)."]
                              lookup        [([id]) "The durable row for one actor id, or nil. Persisted state, not runtime state."]
                              online?       [([id]) "Runtime check — is this actor actually running now?"]
                              spawn-agent!  [([opts]) "Create a NEW agent, persisted to Datahike. `opts` takes :id :name :profile-ref :skills :config (provider/model). This grows the roster; prefer an existing agent when one fits."]
                              spawn-human!  [([opts]) "Register a HUMAN participant as an actor, so work can be assigned to and tracked for them."]
                              dismiss!      [([id]) "Retire an actor — flags :status :retired rather than deleting, so its history survives."]
                              update!       [([id patch]) "Merge `patch` into an actor's durable row (e.g. {:skills #{:prose :writing}})."]
                              add-skill!    [([id skill]) "Declare that an actor can perform `skill` — this is what makes it show up in dvergr.skills/providers."]
                              remove-skill! [([id skill]) "Withdraw a skill declaration from an actor."]}
                            {'list          [:=> [:cat [:* [:alt [:cat [:= :kind] :keyword]
                                                            [:cat [:= :status] :keyword]
                                                            [:cat [:= :skill] :keyword]]]]
                                             [:vector Actor]]
                             'lookup        [:=> [:cat :keyword] [:maybe Actor]]
                             'online?       [:=> [:cat :keyword] :boolean]
                             'spawn-agent!  [:=> [:cat (into [:map [:id :keyword]] (rest ActorFields))] Actor]
                             'spawn-human!  [:=> [:cat (into [:map [:id :keyword]
                                                              [:external-refs [:map-of {:min 1} :keyword :any]]]
                                                             (remove #(= :external-refs (first %)))
                                                             (rest ActorFields))]
                                             Actor]
                             'dismiss!      [:=> [:cat :keyword] [:maybe [:= :dismissed]]]
                             'update!       [:=> [:cat :keyword ActorFields] [:maybe Actor]]
                             'add-skill!    [:=> [:cat :keyword :keyword] Actor]
                             'remove-skill! [:=> [:cat :keyword :keyword] Actor]})))))

(defn add-tasks-ns!
  "Expose the task ledger as 'tasks namespace in SCI.

   Tasks are persistent rows for skill dispatches to non-agent actors
   (humans now; externals in phase D-externals). Agents just react to
   inbox messages — they don't need a task row.

   Usage:
     (require '[tasks])
     (tasks/list)                      ; every task
     (tasks/list :actor-id :alice :status :pending)
     (tasks/lookup task-uuid)
     (tasks/accept!   task-uuid)
     (tasks/complete! task-uuid \"done — here's what I found\")
     (tasks/ignore!   task-uuid)"
  [sci-ctx conn & [binding-resolver effects]]
  (let [acting      (acting-agent-fn binding-resolver)
        list-fn     tasks/list-tasks
        lookup-fn   tasks/lookup
        accept-fn   tasks/accept!
        complete-fn tasks/complete!
        ignore-fn   tasks/ignore!
        ;; An agent settles tasks assigned to it, dispatched by it, or posted
        ;; in the room it works in; another room's (or a person's) are not its.
        ;; settling a task writes the system-wide ledger (dvergr.effects)
        write (fn [op f] (gated effects (fn [id & _] {:effect :task/write :resource {:op op :task (str id)}}) f))
        ours! (fn [id]
                (let [me (acting)]
                  (when-not (effects/full-reach? me)
                    (let [{:keys [actor-id from-actor room-id]} (lookup-fn conn id)
                          here (some-> binding-resolver (apply []) :room-runtime-id)]
                      (when-not (or (= me actor-id) (= me from-actor)
                                    (and here (= here room-id)))
                        (refuse! (str (name me) " may settle only its own tasks and its room's")
                                 {:task id :acting me}))))))]
    (sci/add-namespace! sci-ctx 'dvergr.tasks
                        (doc/with-docs
                          {'list      (fn [& kvs] (apply list-fn conn kvs))
                           'lookup    (fn [id]    (lookup-fn conn id))
                           'accept!   (write :accept (fn [id] (ours! id) (accept-fn conn id)))
                           'complete! (write :complete (fn [id r] (ours! id) (complete-fn conn id r)))
                           'ignore!   (write :ignore (fn [id] (ours! id) (ignore-fn conn id)))}
                          (with-schemas
                            '{list      [([] [& {:keys [actor-id status]}]) "The shared task ledger — persistent rows for work dispatched to non-agent actors (humans). Filter with :actor-id and :status (e.g. :pending). Agents themselves just react to inbox messages and need no task row."]
                              lookup    [([id]) "One task by its uuid, or nil."]
                              accept!   [([id]) "Claim a task — marks it accepted so nobody else picks it up."]
                              complete! [([id result]) "Finish a task, recording `result` (a string describing what was done/found)."]
                              ignore!   [([id]) "Decline a task, leaving it for someone else."]}
                            {'list      [:=> [:cat [:* [:alt [:cat [:= :actor-id] :keyword]
                                                        [:cat [:= :status] :keyword]]]]
                                         [:vector Task]]
                             'lookup    [:=> [:cat :uuid] [:maybe Task]]
                             'accept!   [:=> [:cat :uuid] [:maybe Task]]
                             'complete! [:=> [:cat :uuid :any] [:maybe Task]]
                             'ignore!   [:=> [:cat :uuid] [:maybe Task]]})))))

(defn add-scheduler-ns!
  "Expose scheduling as 'scheduler namespace in SCI.

   Schedules are per-room (RF5): each call operates on the CURRENT room (the one
   the agent's sandbox is running in). Agents can schedule themselves or other
   agents in that room:
     (require '[scheduler])
     (scheduler/every :day \"09:00\" :huginn \"Run morning intake sweep\")
     (scheduler/every :week :monday \"14:00\" :analyst \"Weekly market review\")
     (scheduler/at \"2026-04-01T09:00\" :var \"April Fools reminder\")
     (scheduler/cancel schedule-id)
     (scheduler/list)"
  [sci-ctx & [effects]]
  ;; A raw `(fn …)` carries no metadata, so the closures below are documented
  ;; through `doc/with-docs` — otherwise an agent's only way to learn a
  ;; signature was to call it and read the error.
  (let [create*       scheduler/create-schedule!
        cancel*       scheduler/cancel-schedule!
        ;; every schedule change is an effect (dvergr.effects)
        sched-create  (fn [room cfg]
                        (effects/perform! effects {:effect :schedule/create
                                                   :resource {:agent (str (:agent-id cfg))}}
                                          #(create* (room) cfg)))
        sched-cancel  (fn [room id]
                        (effects/perform! effects {:effect :schedule/cancel :resource {:id (str id)}}
                                          #(cancel* (room) id)))
        sched-list    scheduler/list-schedules
        current-room  scheduler/current-room
        room!         (fn []
                        (or (current-room)
                            (throw (ex-info "No current room — schedules are per-room" {}))))
        create-keys   #{:agent-id :task :code :interval-ms :schedule :description :id}

        every-fn (fn [period & args]
                   ;; Dispatch on ARITY, not on the types of the first two args.
                   ;;
                   ;; The type-based cond could not tell `(every :day :var "task")`
                   ;; from `(every :week :monday "14:00" :agent "task")` — both open
                   ;; (keyword, string) — so the 4-arg branch swallowed the 2-arg
                   ;; form and then ran `(nth args 2)` off the end. That surfaced as
                   ;; a bare IndexOutOfBoundsException with a nil message, and with
                   ;; no arglists to consult an agent reasonably concluded the
                   ;; function was broken. It was not: both documented forms work.
                   ;; The 2-arg form was genuinely unreachable, and is now reachable.
                   (let [n (count args)
                         wrong (fn []
                                 (throw (ex-info
                                         (str "scheduler/every: cannot read these "
                                              n " argument(s) after the period. Expected one of:\n"
                                              "  (every period agent-id task)\n"
                                              "  (every period \"HH:MM\" agent-id task)\n"
                                              "  (every period :day-of-week \"HH:MM\" agent-id task)\n"
                                              "where agent-id is a keyword and task a string.")
                                         {:period period :args (vec args)})))
                         [opts agent-id task]
                         (case n
                           2 [{:every period} (first args) (second args)]
                           3 [{:every period :at (first args)} (second args) (nth args 2)]
                           4 [{:every period :on (first args) :at (second args)}
                              (nth args 2) (nth args 3)]
                           (wrong))]
                     ;; Check the SHAPE, not just the count. Arity alone still lets
                     ;; `(every :day "07:00" :var)` through as agent-id "07:00" and
                     ;; task :var, which only fails later against create-schedule!'s
                     ;; `(keyword? agent-id)` precondition — an AssertionError naming
                     ;; neither the caller nor what it should have passed.
                     (when-not (and (keyword? agent-id) (string? task)
                                    (or (not (:at opts)) (string? (:at opts)))
                                    (or (not (:on opts)) (keyword? (:on opts))))
                       (wrong))
                     (sched-create room!
                                   {:agent-id agent-id
                                    :task task
                                    :schedule opts
                                    :description (str "Every " (name period)
                                                      (when (:at opts) (str " at " (:at opts)))
                                                      (when (:on opts) (str " on " (name (:on opts)))))})))

        at-fn (fn [datetime agent-id task]
                (sched-create room!
                              {:agent-id agent-id :task task
                               :schedule {:at datetime :once true}
                               :description (str "One-shot at " datetime)}))

        interval-fn (fn [ms agent-id task]
                      (sched-create room!
                                    {:agent-id agent-id :task task
                                     :interval-ms ms
                                     :description (str "Every " (/ ms 60000.0) " minutes")}))]
    (sci/add-namespace!
     sci-ctx 'dvergr.scheduler
     (doc/with-docs
       {'every    every-fn
        'at       at-fn
        'interval interval-fn
        ;; CODE schedules — the durable-pipeline primitive:
        ;; the form evals in YOUR sandbox on each fire
        ;; (deterministic, no LLM turn). Put the fns in a
        ;; namespace in your workspace repo, then e.g.
        ;; (dvergr.scheduler/create
        ;;   {:agent-id :me :schedule {:every :day :at \"07:00\"}
        ;;    :code \"(require 'intake.news)(intake.news/scan!)\"
        ;;    :description \"morning news scan\"})
        ;; Cadence forms: {:every :day :at \"07:00\"} (daily at
        ;; a wall-clock time), {:every :hour :n 4} (every 4h —
        ;; :n multiplies :minute/:hour/:day/:week into a fixed
        ;; interval), {:every-ms N}, {:at \"ISO\" :once true}.
        ;; Unknown keys are REJECTED (no silent wrong cadence).
        'create   (fn [cfg]
                    ;; `:schedule` keys are checked by the cadence parser; the
                    ;; TOP-level keys are checked here, so a typo like
                    ;; `:intervall-ms` fails loudly instead of being ignored.
                    (when-let [unknown (seq (remove create-keys (keys cfg)))]
                      (throw (ex-info (str "scheduler/create: unknown key(s) "
                                           (str/join " " (map pr-str unknown))
                                           " — allowed: "
                                           (str/join " " (map pr-str (sort create-keys))))
                                      {:unknown (vec unknown) :allowed create-keys})))
                    (sched-create room! cfg))
        'cancel   (fn [id] (sched-cancel room! id))
        'list     (fn [] (sched-list (room!)))}
       (with-schemas
         '{every    [([period agent-id task]
                      [period at agent-id task]
                      [period day-of-week at agent-id task])
                     "Recurring schedule in THIS room. `period` is :day/:week/…, `at` is \"HH:MM\" wall-clock, `day-of-week` a keyword like :monday. e.g. (dvergr.scheduler/every :day \"09:00\" :huginn \"Morning sweep\")."]
           at       [([iso-datetime agent-id task])
                     "One-shot at a FULL ISO datetime — \"2026-04-01T09:00\", not \"09:00\". For a daily wall-clock time use `every` instead."]
           interval [([ms agent-id task])
                     "Repeat every `ms` milliseconds."]
           create   [([cfg])
                     "Richest form. cfg = {:agent-id kw :task \"…\" | :code \"…\" :schedule {…} | :interval-ms N :description \"…\"}. `:code` evals in your sandbox on each fire with no LLM turn. Unknown keys — top-level or inside :schedule — are REJECTED."]
           cancel   [([schedule-id])
                     "Deactivate a schedule BY ID — the uuid itself, not the map `list` returns."]
           list     [([])
                     "Active schedules in this room, as maps carrying :id :kind :next-fire …"]}
         {'every    [:function
                     [:=> [:cat :keyword :keyword :string] :uuid]
                     [:=> [:cat :keyword :string :keyword :string] :uuid]
                     [:=> [:cat :keyword :keyword :string :keyword :string] :uuid]]
          'at       [:=> [:cat :string :keyword :string] :uuid]
          'interval [:=> [:cat PosInt :keyword :string] :uuid]
          'create   [:=> [:cat [:map {:closed true}
                                [:agent-id :keyword]
                                [:task {:optional true} :string]
                                [:code {:optional true} :string]
                                [:interval-ms {:optional true} PosInt]
                                [:schedule {:optional true} ScheduleSpec]
                                [:description {:optional true} :string]
                                [:id {:optional true} :uuid]]]
                     :uuid]
          'cancel   [:=> [:cat :uuid] [:maybe [:= :cancelled]]]
          'list     [:=> [:cat] [:vector Schedule]]})))))
