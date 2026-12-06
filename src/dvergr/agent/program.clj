(ns dvergr.agent.program
  "Run-backed execution of portable AgentDefs.

   Roster construction is pure; `hire!` is the effect boundary that admits a
   durable Run, posts its precise task trigger, and starts the Run's work.

   A Run's world is a `:ctx` fork room of its world parent (`agent/world`).
   Its work is one task in that fork room's runtime (O1): host work
   (world setup, resource allocation, provider calls, a protocol's `:run`)
   runs in `blocking` inside it (K4), its deadline is one race inside it
   (K5), and cancelling the Run cancels it (K1). Once it has joined (K3) the
   host finishes the Run (R9): the Run family's return, the registered
   cleanups, the dispatch reconciliation and resource return, the world's
   settlement by its policy, then the durable end and the result
   (`result`, `@handle`).

   `run-inputs`/`inputs-id` say what a Run presents to its candidate when it
   starts (assembled prompt, tools, resolved model), which an experiment's
   resume compares per cell. `resume!` continues a stopped LLM Run from the
   checkpoint it wrote at its last turn gap (`dvergr.agent.checkpoint`)."
  (:require [clojure.string :as str]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.sci-program :as sci-program]
            [dvergr.agent.authority :as delegation]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.agent.invocations :as invocations]
            [dvergr.sandbox.extensions :as extensions]
            [dvergr.agent.prompt :as prompt]
            [dvergr.agent.room-context :as room-context]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.agent.run :as run]
            [dvergr.agent.turn :as turn]
            [dvergr.agent.world :as world]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.outcome :as turn-outcome]
            [dvergr.discourse :as d]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.model.api.claude-code :as claude-code]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.seal :as seal]
            [dvergr.room.store :as room-store]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as host-scope]
            [dvergr.system.rooms :as system-rooms]
            [dvergr.tools :as tools]
            [hasch.core :as hasch]
            [org.replikativ.spindel.core :as spindel]
            [sci.interrupt :as interrupt]
            [taoensso.telemere :as tel])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]))

(def run-sink
  "Reserved non-subscribed Room address for private Run inputs and outputs.
   Internal coordination is returned through the Run's result; publishing
   to a Participant is a separate, explicit speech act."
  :_runs)

(def interpreter-version 13)

(def ^:private default-max-model-steps 128)

;; ---------------------------------------------------------------------------
;; The Run's execution context (process-local, never durable or forked)
;;
;; What the Run's work and its host finish share: its identity, the dispatch
;; owner its provider calls reserve under, the metrics it collects, the
;; cleanups its world setup registered, and the host capabilities its hire
;; was given. It is not a supervisor: the Run's task owns the work (O1).

(defn- run-context
  [control-room run-id {:keys [deadline-nanos] :as host-options}]
  (cond-> {:run-id run-id
           :control-room control-room
           :dispatch-owner (dispatch/make-dispatch-owner)
           :metrics (atom nil)
           ;; LIFO; closed once the host finish runs them
           :cleanups (atom {:open? true :stack []})}
    deadline-nanos (assoc :deadline-nanos deadline-nanos)
    (contains? host-options :experiment-capabilities)
    (assoc :experiment-capabilities (:experiment-capabilities host-options))
    (contains? host-options :delegation-policy)
    (assoc :delegation-policy (:delegation-policy host-options))
    (contains? host-options :attempt-allowance)
    (assoc :attempt-allowance (:attempt-allowance host-options))))

(defn- shared-allowance
  "The allowance Run `rc` draws from with the Runs of its attempt, once its
   owner (the evaluated candidate, `attempt-allowance`) has set it: an atom
   of a chat budget, `{:basis :total :used :by-type :notional-used
   :by-model}`. Nil for a Run outside an evaluated attempt."
  [rc]
  (when-let [cell (:budget (:attempt-allowance rc))]
    (when @cell cell)))

(defn- update-llm-metrics! [rc f & args]
  (apply swap! (:metrics rc) f args)
  nil)

(defn- register-cleanup!
  "Register `cleanup`, run on the host after the Run's task has joined, in
   reverse registration order (as lexical `finally` scopes unwind). Every
   registered cleanup runs even when an earlier one fails; the first error
   fails the Run. Refused once the cleanups have started."
  [rc cleanup]
  (when-not (fn? cleanup)
    (throw (ex-info "Run cleanup must be a function" {:type ::invalid-cleanup})))
  (let [[before _] (swap-vals! (:cleanups rc)
                               #(if (:open? %) (update % :stack conj cleanup) %))]
    (when-not (:open? before)
      (throw (ex-info "Cleanup registered after the Run's cleanups began"
                      {:type ::late-cleanup-registration}))))
  nil)

(defn- run-cleanups!
  "Close cleanup registration and run the registered cleanups, last first.
   Returns the first error, or nil."
  [rc]
  (let [[{:keys [stack]} _] (swap-vals! (:cleanups rc) assoc :open? false :stack [])]
    (reduce (fn [error cleanup]
              (let [e (try (cleanup) nil (catch Throwable t t))]
                (or error e)))
            nil (rseq (vec stack)))))

(defn- cancel-requested? [rc]
  (run/cancel-requested? (:run-id rc)))

(declare own-child!)

(defn- child-program-authority
  "Authority made available to code and tools running inside one paid LLM Run.
   Keep this one value shared by the SCI and native-tool surfaces so a model
   cannot bypass delegation attenuation by choosing a different interface."
  [run-id rc]
  (cond-> {:program-kinds #{:echo :scripted :sci}
   ;; A child that calls providers is admitted only when its grant funds
   ;; them (`resource/funded-grant?`): money and dispatch admissions split
   ;; from this Run's wallet, which bound what it can spend, each dispatch's
   ;; cost reserved before it leaves (doc/design/runs-as-worlds.md, Budgets
   ;; as a tree). An unfunded child, an experiment's candidates, and provider
   ;; calls made from this Run's own sandbox stay closed.
           :funded-program-kinds #{:llm}
           :provider-effects? false
           :parent-run run-id
           ;; Native, non-forking control owner of this Run. World ancestry
           ;; may lead to a clean fixture rather than this Room. This is
           ;; never part of portable inputs or world/IO bindings.
           :control-room (:control-room rc)
           ;; Every admitted child is leased to this Run's family before
           ;; `hire!` returns to agent code (R6).
           :own-child! #(own-child! rc %)}
    (contains? rc :experiment-capabilities)
    (assoc :experiment-capabilities (:experiment-capabilities rc))
    ;; the attempt's allowance: a child draws from it at its basis, however
    ;; its own files are settled
    (shared-allowance rc)
    (assoc :attempt-allowance (:attempt-allowance rc))
    (contains? rc :delegation-policy)
    (merge (select-keys (:delegation-policy rc) [:max-attempts :max-parallelism])
           {:delegation-policy (:delegation-policy rc)})))

(defn- program-result
  ([status value] {::status status ::value value})
  ([status value reason] {::status status ::value value ::reason reason})
  ([status value reason diagnostic]
   {::status status ::value value ::reason reason ::diagnostic diagnostic}))

(defn run-chat-id
  "The chat a Run's model turns are kept under, in its control room."
  [run-id]
  (UUID/nameUUIDFromBytes
   (.getBytes (str "dvergr-agent-run|" run-id) StandardCharsets/UTF_8)))

(defn- own-child!
  "Admit a structural child under this Run's family (R6): the canonical
   admission lease is taken before `admit-child!` creates the child's world.
   A child that publishes a settlement edge (`::on-settled!`) is given its
   publication acknowledgement."
  [rc admit-child!]
  (run/with-family-admission!
    (:control-room rc) (:run-id rc)
    (fn []
      (let [handle (admit-child!)]
        (when-let [on-settled! (when (map? handle) (::on-settled! handle))]
          (on-settled! (run/require-child-publication!)))
        handle))))

(defn on-worker!
  "HOST: call `f` (host work) as the work of a `:settlement` Run admitted in
   `room` under the structural parent `owner` (nil: a root), and return its
   value (or rethrow its error). The work is a task in `room`'s runtime whose
   body runs `f` in `blocking`; cancelling the Run (or the parent's family)
   cancels it, and the Run ends once it has joined (R9). A cancelled Run
   throws `::settlement-cancelled`."
  [room owner f]
  (host/refuse-in-body! "program/on-worker!" {:room-id (:id room)})
  (run/call-with-child-admission!
   room owner (random-uuid)
   (fn [child-id]
     (let [r (run/start! room :settlement (random-uuid) nil
                         (cond-> {:id child-id :kind :settlement}
                           owner (assoc :parent owner)))
           id (:run/id r)
           outcome (atom nil)
           task (d/spawn-in!
                 room
                 #(spindel/task
                   (let [v (try (host/blocking (f))
                                (catch Throwable t
                                  (when-not (spindel/cancelled? t) (reset! outcome {:error t}))
                                  (throw t)))]
                     (reset! outcome {:value v})
                     v)))
           joined (promise)]
       (run/own! id task {:on-joined #(deliver joined true)})
       @joined
       (run/await-family! room id)
       (let [{:keys [value error] :as o} @outcome]
         (cond
           (contains? o :value) (do (run/finish-durably! id :completed) value)
           error (do (run/finish-durably! id :failed {:reason :program-error :error error})
                     (throw error))
           :else (do (run/finish-durably! id :cancelled
                                          {:reason (if (run/cancel-requested? id) :cancel-requested :abandoned)})
                     (throw (ex-info "Settlement cancelled" {:type ::settlement-cancelled :run/id id})))))))))

;; ---------------------------------------------------------------------------
;; Run handles

(declare ensure-owner-world!)

(deftype RunHandle [id room-id ^java.lang.ref.WeakReference owner completion task ended execution]
  clojure.lang.ILookup
  (valAt [_ k]
    (case k
      :run/id id
      :run/room room-id
      nil))
  (valAt [_ k not-found]
    (case k
      :run/id id
      :run/room room-id
      not-found))

  ;; Blocking is available only on the host (a REPL, a test, host work): the
  ;; Run's result once it ended, in the world that hired it.
  clojure.lang.IDeref
  (deref [this]
    (spindel/value (.-completion ^RunHandle (ensure-owner-world! this))))
  clojure.lang.IBlockingDeref
  (deref [this timeout-ms timeout-value]
    (spindel/value (.-completion ^RunHandle (ensure-owner-world! this))
                   timeout-ms timeout-value))

  Object
  (toString [_]
    (str "#<RunHandle " id " room=" room-id ">")))

(defmethod print-method RunHandle [^RunHandle handle ^java.io.Writer writer]
  (.write writer (.toString handle)))

(defn- ensure-owner-world!
  "`handle`, used in the exact world that hired it (O3): its result is a
   source of that world, never awaited from another (H4). Compared by
   identity: a world id is unique only within its family, so an unrelated
   root with the same id is another world. A handle hired with no world
   bound is used with none. The handle holds its world weakly: a collected
   world is no current world."
  [^RunHandle handle]
  (let [ref (.-owner handle)
        owner (some-> ref .get)
        w (spindel/current-world)]
    (when-not (if ref (and (some? owner) (identical? owner w)) (nil? w))
      (throw (ex-info "RunHandle belongs to another world"
                      {:type ::foreign-world
                       :run/id (:run/id handle)
                       :owner-world-id (some-> owner spindel/world-id)
                       :current-world-id (some-> w spindel/world-id)})))
    handle))

(defn run-id "The durable Run UUID represented by `handle`." [handle]
  (:run/id handle))

(defn execution
  "What the finish of the Run of `handle` acknowledged about its execution
   (`execution-acknowledgement`), set before its result is published; nil
   before that. For a scorer of the Run (`dvergr.agent.evaluation`)."
  [^RunHandle handle]
  @(.-execution handle))

(defn await-ended
  "HOST: block until the Run of `handle` has ended (its host finish ran: its
   end durable, its world settled) and return its result; nil when its host
   finish failed (its live entry stays for recovery). Independent of the
   hiring world: it answers after that world was released too. Never call
   it in a body."
  [^RunHandle handle]
  (host/refuse-in-body! "program/await-ended" {:run/id (:run/id handle)})
  (let [r @(.-ended handle)]
    (when-not (::finish-failed r) r)))

(defn result
  "The Run's result, a deferred of the world that hired it, delivered
   once the Run has ended (its task joined, its world settled, its end
   durable): `(spindel/await (result h))` in a body of that world. Awaiting it is
   a passive observation: cancelling the awaiting work never cancels the Run
   (`owned-result` does). With `consumer-run-id`, a task (a child of the
   caller's run) that records the consumer's cause once the result arrived.
   Call it in a body, or on the host with that world bound."
  ([^RunHandle handle]
   (.-completion ^RunHandle (ensure-owner-world! handle)))
  ([consumer-run-id ^RunHandle handle]
   (let [r (result handle)
         cause-run-id (run-id handle)]
     (spindel/task
      (let [value (spindel/await r)]
        (host/blocking (run/record-cause! consumer-run-id cause-run-id))
        value)))))

(defn- owning
  "A task (a child of the caller's run) that awaits `r`, the result of the
   Run `handle`, then runs `(after value)` as host work, and owns the Run:
   when the task ends without the result (a race decided against it, its
   owner cancelled, also before it started), the Run is cancelled (K1)."
  [^RunHandle handle r after]
  (let [room-id (:run/room handle)
        id (:run/id handle)
        got (volatile! false)
        observer (spindel/task
                  (let [value (spindel/await r)]
                    (vreset! got true)
                    (host/blocking (after value))
                    value))]
    (host/after-join! observer #(when-not @got (run/cancel-room-run! room-id id)))
    observer))

(defn owned-result
  "A task (a child of the caller's run) that awaits the Run's result and owns
   the Run: when it ends without the result (a race decided against it, or
   its owner cancelled, even before it started), the Run is cancelled (K1).
   Prefer `result` for shared reads. With `consumer-run-id`, it records the
   consumer's cause once the result arrived."
  ([^RunHandle handle]
   (owning handle (result handle) (fn [_] nil)))
  ([consumer-run-id ^RunHandle handle]
   (let [cause-run-id (run-id handle)]
     (owning handle (result handle)
             (fn [_] (run/record-cause! consumer-run-id cause-run-id))))))

(defn- cancelled! [run-id]
  (throw (ex-info "Run cancelled" {:type ::cancelled :run/id run-id})))

(defn- candidate-clock [] (System/nanoTime))

(defn- check-candidate-entry! [{:keys [run-id deadline-at] :as rc}]
  (when (or (cancel-requested? rc) (.isInterrupted (Thread/currentThread)))
    (cancelled! run-id))
  (when-let [deadline @deadline-at]
    (when (not (pos? (- deadline (candidate-clock))))
      (throw (ex-info "Run deadline expired before candidate entry"
                      {:type ::candidate-entry-expired :run/id run-id})))))

(defn- enter-candidate! [{:keys [phase] :as rc}]
  (check-candidate-entry! rc)
  (reset! phase :candidate))

(defn- enter-provider! [{:keys [provider-entered?] :as rc}]
  (check-candidate-entry! rc)
  (reset! provider-entered? true))

(defn- execute-deterministic-program
  "Interpret the deterministic program vocabulary. Returns a task of a
   ProgramResult (a child of the caller's run): a delay is a sleep of the
   Run's task, so cancelling the Run stops it."
  [agent task rc]
  (let [{:keys [kind delay-ms reply result] :as program} (:agent/program agent)]
    (spindel/task
     (enter-candidate! rc)
     (when (pos? (long (or delay-ms 0)))
       (spindel/sleep (long delay-ms)))
     (case kind
       :scripted (program-result
                  :completed
                  (cond
                    (contains? program :result) result
                    (contains? program :reply) reply
                    :else nil))
       :echo (program-result :completed task)
       (throw (ex-info "No interpreter for AgentDef program kind"
                       {:type ::unknown-program-kind
                        :kind kind
                        :agent/id (:agent/id agent)}))))))

(defn- result-content [value]
  (if (string? value) value (pr-str value)))

(defn- missing-outputs-note
  "The note for a model that ended its turn before writing the files the
   environment requires (`:required-outputs`), or nil when they exist."
  [tool-ctx required]
  (when-let [missing (seq (remove #(try (tools/workspace-file? tool-ctx %) (catch Exception _ false))
                                  required))]
    (str "You ended your turn, but " (str/join ", " missing)
         (if (next missing) " do not exist yet." " does not exist yet.")
         " The task is scored on " (if (next required) "those files" "that file")
         " alone: write " (if (next missing) "them" "it") " before you finish.")))

(defn- last-assistant-content [chat-ctx]
  (some->> (chat-context/get-messages chat-ctx)
           reverse
           (some (fn [message]
                   (when (= :assistant
                            (or (:message/role message) (:role message)))
                     (or (:message/content message) (:content message)))))))

(defn- resolve-model-spec [agent]
  (providers/ensure-initialized!)
  (let [spec (or (:agent/model-policy agent)
                 (providers/default-spec)
                 (throw (ex-info "No LLM provider is available for AgentDef"
                                 {:type ::no-provider :agent/id (:agent/id agent)})))]
    (cond-> spec
      (:model spec) (update :model registry/resolve-candidate
                            (get-in agent [:agent/program :effort])))))

(defn llm-instructions
  "The system prompt an LLM Run of `agent` starts with, assembled the way the
   Run assembles it (`prompt/assemble-system-prompt`) for its `tool-map`: the
   harness preamble, the agent's own prompt, skills, the tool-use guideline,
   the sandbox pointer and the workspace guide of the bound context's
   workspace. Reads that workspace (skills, AGENTS.md), so blocking work."
  [agent tool-map]
  (prompt/assemble-system-prompt
   (str "You are a model inside the Dvergr harness. Dvergr owns the tools and sandbox."
        (when-let [agent-prompt (:agent/prompt agent)]
          (str "\n\n" agent-prompt)))
   {:tools tool-map :isolation :sci :profile :workflow}))

(defn prompt-id
  "The content id of system prompt `instructions` (`:attempt/prompt-id`)."
  [instructions]
  (hasch/uuid [:dvergr/llm-system-prompt instructions]))

(defn- model-inputs
  "What the Run's model is, resolved now: the alias resolved to its registry
   id, the provider, and the registry entry that shapes every request (API
   type, quirks such as sampling defaults, output limit, context size,
   capabilities, instruction role, reasoning efforts). A models.dev refresh
   that changes a limit changes it. Its prices are in it as well, as the
   Run's dollar bound counts them: its own (`:pricing`, `:long-context`, the
   bill) and, for a model whose tokens are worth another's (`:list-price-of`),
   that model's schedule (`:list-price`, the notional basis): a changed price
   changes how far the same budget lets the candidate go. Its display name is
   not in it."
  [{:keys [provider model]}]
  (registry/ensure-models-loaded!)
  (let [id (when model (registry/resolve-alias model))
        definition (when id (registry/get-model id))
        reference (:list-price-of definition)]
    (cond-> (merge (dissoc definition :id :name :list-price-of)
                   {:provider (or provider (:provider definition))
                    :model id})
      reference (assoc :list-price
                       (merge {:model reference}
                              (select-keys (registry/get-model reference) [:pricing :long-context]))))))

(defn- tool-inputs
  "The tools a model is offered, as it is offered them: each one's name,
   description and input schema, in name order."
  [tool-map]
  (->> (vals tool-map)
       (map (fn [{:keys [name description parameters]}]
              {:name name :description description :parameters parameters}))
       (sort-by :name)
       vec))

(defn- pin-model
  "`agent` with its policy's model alias resolved: the model its Run calls
   throughout, whatever the alias names later."
  [agent]
  (registry/ensure-models-loaded!)
  (cond-> agent
    (get-in agent [:agent/model-policy :model])
    (update-in [:agent/model-policy :model] registry/resolve-alias)))

(defn- model-entry-changed!
  "When the registry entries of the models a Run calls (`specs`, nil for one
   it does not call) are no longer the ones its inputs id was computed from
   (`before`, their `model-inputs` then), the Run drops its inputs id and
   says so (`:inputs-drifted?`): its model calls were not all shaped alike,
   so no single id says what it was presented with, and it enters no
   Scorecard (a resume runs its cell again)."
  [rc run-id before specs]
  (when (not= before (mapv #(some-> % model-inputs) specs))
    (tel/log! {:level :warn :id ::model-entry-changed :data {:run/id run-id :models (mapv :model specs)}}
              "A model's registry entry changed during the Run: it records no inputs id")
    (update-llm-metrics! rc #(-> % (dissoc :inputs-id) (assoc :inputs-drifted? true)))))

(defmacro ^:private with-model-entry-checked
  "`body` (one or more model calls), then `model-entry-changed!`."
  [rc run-id before specs & body]
  `(try ~@body
        (finally (model-entry-changed! ~rc ~run-id ~before ~specs))))

(defn- compaction-spec
  "The model an LLM Run of `agent` compacts its conversation with, resolved,
   as `chat.agent/run-agent-turn!` picks it (`:compaction-model`, else the
   registry default), or nil when it does not compact."
  [agent model-spec]
  (let [{:keys [auto-compact? compaction-model] :or {auto-compact? true}} (:agent/program agent)]
    ;; the registry default comes from models.edn: loaded first, whoever asks
    (registry/ensure-models-loaded!)
    (when auto-compact?
      {:model (registry/resolve-alias (or compaction-model
                                          (registry/get-default :compaction-model)
                                          "accounts/fireworks/models/minimax-m3"))
       :provider (or (:provider model-spec) :fireworks)})))

(defn- llm-inputs
  "The `run-inputs` of an LLM Run that starts with `instructions`, offers
   `tool-map`, calls the model `model-spec`, compacts with `compaction` (a
   model spec, or nil) and installs the sandbox extensions `sandbox` (the
   AgentDef's `:sandbox` ids): what they resolve to in this process's
   registry (`extensions/refs`), since a changed extension changes what the
   candidate can call while its name, in the AgentDef, stays the same."
  [instructions tool-map model-spec compaction sandbox]
  (cond-> {:inputs/kind :llm
           :interpreter-version interpreter-version
           :prompt-id (prompt-id instructions)
           :tools (tool-inputs tool-map)
           :model (model-inputs model-spec)}
    compaction (assoc :compaction (model-inputs compaction))
    (seq sandbox) (assoc :sandbox (extensions/refs sandbox))))

(defn- with-experiment-inputs [inputs host-options]
  (cond-> inputs
    (and inputs (contains? host-options :experiment-capabilities))
    (assoc :experiment-capabilities
           (into {} (for [kind (cond-> [:evaluators :world-setups]
                                 (contains? (:experiment-capabilities host-options) :invocations) (conj :invocations))]
                      [kind (if (= :invocations kind)
                              (invocations/refs (:experiment-capabilities host-options))
                              (set (keys (get-in host-options [:experiment-capabilities kind]))))])))
    (and inputs (contains? host-options :delegation-policy))
    (assoc :delegation-policy (delegation/inputs (:delegation-policy host-options)))))

(defn run-inputs
  "What a Run of `agent` will present to its candidate when it starts now,
   as portable data: the inputs resolved at Run start that are not in the
   AgentDef or the EnvironmentDef, so not in an ExperimentDef's identity.

   - An LLM program: the interpreter version, assembled system prompt (by its `prompt-id`), the
     tools offered (`tool-inputs`), the resolved model (`model-inputs`) and,
     when its AgentDef names sandbox extensions, what they resolve to in the
     process's extension registry (`extensions/refs`), which the Run installs.
   - A protocol (`protocol`, the environment's): the interpreter version, its
     ref, the resolved model of the AgentDef's policy, and what the
     protocol's own `:inputs` says
     (`dvergr.agent.evaluation/make-protocol`).
   - A SCI program: exact program data, interpreter version and resolved
     sandbox extension revisions. Task data remains the EnvironmentDef's input.
   - Any other program: nil. A deterministic program (`:echo`, `:scripted`)
     resolves nothing at Run start: everything it does is in its AgentDef.

   The LLM case reads the bound context's workspace, as the Run reads its
   world's (`llm-instructions`). `inputs-id` is its content id."
  ([agent] (run-inputs agent nil))
  ([agent protocol]
   (cond
     protocol
     (let [agent (pin-model agent)]
       (cond-> {:inputs/kind :protocol
                ;; the interpreter runs the protocol's candidate: its limits
                ;; and how a stop is certified are this version's
                :interpreter-version interpreter-version
                :protocol (:ref protocol)
                :model (model-inputs (:agent/model-policy agent))}
         (:inputs protocol)
         (assoc :protocol-inputs
                (let [inputs ((:inputs protocol) agent)]
                  (when-not (roster/data-value? inputs)
                    (throw (ex-info "Protocol :inputs must return portable data"
                                    {:type ::non-portable-protocol-inputs :protocol (:ref protocol)})))
                  inputs))))

     (= :llm (get-in agent [:agent/program :kind]))
     (let [tool-map (tools/normalize-tools (or (:agent/tools agent) #{}))]
       (let [spec (resolve-model-spec agent)]
         (cond-> (llm-inputs (llm-instructions agent tool-map) tool-map spec (compaction-spec agent spec)
                             (:agent/sandbox agent))
           (get-in agent [:agent/program :execution-mode])
           (assoc :execution-mode (get-in agent [:agent/program :execution-mode])
                  :provider-policy (claude-code/execution-policy)))))

     (= :sci (get-in agent [:agent/program :kind]))
     (cond-> {:inputs/kind :sci :program (:agent/program agent)
              :interpreter-version interpreter-version}
       (seq (:agent/sandbox agent)) (assoc :sandbox (extensions/refs (:agent/sandbox agent))))

     :else nil))
  ([agent protocol host-options]
   (with-experiment-inputs (run-inputs agent protocol) host-options)))

(defn inputs-id
  "The content id of `run-inputs` (`:attempt/inputs-id`); nil for nil (a
   deterministic program, which resolves nothing at Run start)."
  [inputs]
  (when (some? inputs) (hasch/uuid [:dvergr/run-inputs inputs])))

(defn- new-program-context
  [control-room work-room run-id agent budget-dollars budget-basis chat-id rc]
  (let [system-id (room-context/room-system-id work-room)
        ;; Model messages, tool results, authorization receipts, and costs are
        ;; control-plane evidence. Keep that trace in the parent even when the
        ;; work plane is later discarded.
        ;; A durable control room's work database is the fork's own store.
        ;; Storeless control rooms provide a scratch database for their work.
        work-db (or (run-traces/connection work-room)
                    (when-not (get-in control-room [:store :conn])
                      (run-traces/ensure-connection! work-room)))
        trace-db (run-traces/ensure-connection! control-room)
        chat-ctx (turn/new-working-ctx
                  {:execution-ctx (:ctx work-room)
                   :chat-id chat-id
                   :title (str "agent-task " (name (:agent/id agent)))
                   :agent-id (:agent/id agent)
                   :sandbox-extensions (:agent/sandbox agent)
                   :budget-dollars budget-dollars
                   :budget-basis budget-basis
                   :db-conn work-db
                   :trace-conn trace-db
                   :kb-conn (when system-id (system-rooms/room-kb-conn (:ctx work-room) system-id))
                   :room-id system-id
                   :room-runtime-id (:id work-room)
                   :room-incarnation (:incarnation work-room)
                   ;; provider-free children, or children whose grant funds
                   ;; their provider calls (`child-program-authority`)
                   :agent-program-ceiling (child-program-authority run-id rc)})]
    (cond-> chat-ctx
      (shared-allowance rc) (assoc :allowance (shared-allowance rc)))))

(defn- llm-tool-context [control-room room chat-ctx agent run-id rc]
  (let [system-id (room-context/room-system-id room)
        tool-map (tools/normalize-tools (or (:agent/tools agent) #{}))
        work-db (run-traces/connection room)]
    {:tool-map tool-map
     :tool-ctx
     (-> (tools/make-context
          {:db-conn work-db
           :chat-ctx chat-ctx
           :sci-ctx (chat-context/sci-context-in chat-ctx (:ctx room))
           :tools tool-map
           :isolation :sci
           :execution-ctx (:ctx room)
           :control-room control-room
           ;; Delegation tools are adapters over the same Run interpreter as
           ;; the SCI API. Carry structural parentage and the identical
           ;; attenuation policy across this boundary explicitly.
           :run-id run-id
           :deadline-nanos (:deadline-nanos rc)
           :agent-program-ceiling (child-program-authority run-id rc)
           :actor (:agent/id agent)
           :model-policy (:agent/model-policy agent)})
         (assoc :workspace-roots
                (when system-id (system-rooms/room-load-roots (:ctx room) system-id)))
         (assoc :kb-conn
                (when system-id (system-rooms/room-kb-conn (:ctx room) system-id)))
         (assoc :room room))}))

;; ---------------------------------------------------------------------------
(defn- model-step-usage [budget uncertain?]
  ;; `:notional-used` what a `:notional` budget counted, `:by-model` whose
  ;; usage it was (`dvergr.agent.spend/of-budget`)
  (cond-> (select-keys budget [:used :by-type :unreported-types :notional-used :by-model])
    uncertain? (update :unreported-types (fnil into #{}) [:input-tokens :output-tokens])))

(defn- completed-model-step-usage [budget outcome cancelled? failure]
  ;; :error is also a model-quality verdict after a measured response (e.g.
  ;; repeated empty output). Provider failures already mark the chat budget
  ;; incomplete at the call boundary. Only explicit :model verdicts occur
  ;; after response accounting: :error may also be an exception during that
  ;; accounting (malformed usage). Never treat that as an acknowledged step.
  (model-step-usage budget
                    (or cancelled?
                        (not (or (contains? #{:continue :complete :budget-exhausted} outcome)
                                 (turn-outcome/stopped? outcome)
                                 (and (= :error outcome) (= :model (:kind failure))))))))

(defn- rethrow-cancelled
  "Rethrow `t` when it is the cancellation of the enclosing task, else nil."
  [t]
  (when (spindel/cancelled? t) (throw t)))

(defn- init-llm-runtime!
  "Host work: build an LLM Run's working context, tools and model inputs."
  [control-room work-room run-id chat-id agent task rc limits budget-dollars budget-basis]
  (when-let [expected (get-in agent [:agent/program :provider-policy])]
    (when-not (= expected (claude-code/execution-policy))
      (throw (ex-info "Admitted Claude Code policy changed" {:type ::provider-policy-drift}))))
  (when (get-in agent [:agent/program :single-use?])
    ;; The Run owns exactly ONE conserved admission, under one stable id per
    ;; Run, so a lost acknowledgement or a failure before the provider's
    ;; entry replays as the same debit (a duplicate), and initialization
    ;; goes on. Only its entry is claimed once (`execute-llm-program`).
    (resource/consume! control-room run-id
                       {:id (resource/cli-admission-id run-id)
                        :resources {resource/cli-run-admissions 1M}}))
  (let [chat-ctx
        (new-program-context control-room work-room run-id agent budget-dollars budget-basis chat-id rc)
        _ (register-cleanup! rc #(chat-context/release-sci-in! chat-ctx (:ctx work-room)))
        {:keys [tool-map tool-ctx]}
        (llm-tool-context control-room work-room chat-ctx agent run-id rc)
        ;; every model step calls the model the inputs id names: an alias
        ;; re-registered mid-Run does not move it
        model-spec (let [spec (resolve-model-spec agent)]
                     ;; aliases come from models.edn too
                     (registry/ensure-models-loaded!)
                     (cond-> spec
                       (:model spec) (update :model registry/resolve-alias)))
        ;; Host initialization runs outside the engine's world processing.
        instructions (spindel/with-world (:ctx work-room)
                       (llm-instructions agent tool-map))
        ;; resuming from a checkpoint: the conversation so far is the stopped
        ;; Run's, up to its checkpoint, system prompt included; the inputs id
        ;; names the system prompt it continues with
        resumed (:messages (::resume agent))
        sent (if resumed
               (some #(when (= :system (:message/role %)) (:message/content %)) resumed)
               instructions)
        compaction (compaction-spec agent model-spec)
        inputs (with-experiment-inputs
                 (cond-> (llm-inputs sent tool-map model-spec compaction (:agent/sandbox agent))
                   (get-in agent [:agent/program :execution-mode])
                   (assoc :execution-mode (get-in agent [:agent/program :execution-mode])
                          :provider-policy (claude-code/execution-policy)))
                 rc)]
    (update-llm-metrics!
     rc
     (constantly
      (cond->
       {:prompt-id (:prompt-id inputs)
        ;; what this Run presented to its model, as `run-inputs` predicts
        ;; it: what a resume compares
        :inputs-id (inputs-id inputs)
        :provider (:provider model-spec)
        :model (:model model-spec)
        ;; what the budget counted (`budget-basis`)
        :budget-basis budget-basis
        :model-steps 0
        :usage {}}
        (seq limits) (assoc :limits {:max-model-steps (:max-model-steps limits)
                                     :budget-dollars budget-dollars}))))
    (if resumed
      (chat-context/replace-messages! chat-ctx resumed)
      (do (chat-context/add-message! chat-ctx {:role :system :content instructions})
          (chat-context/add-message! chat-ctx {:role :user :content (result-content task)})))
    {:chat-ctx chat-ctx
     :tool-map tool-map
     :tool-ctx tool-ctx
     :compaction compaction
     :model-inputs [(:model inputs) (:compaction inputs)]
     :provider-policy (:provider-policy inputs)
     :model-spec model-spec}))

(defn- budget-basis
  "What an LLM Run of `agent` counts against its dollar budget: the AgentDef's
   `:budget-basis`, else the tokens at list price for a Run under
   verification (`deferred?` settlement: an evaluation), so its Runs are
   resource-bounded and comparable whatever pays for their calls, and the
   bill for an interactive Run, which is not stopped by money it does not
   spend."
  [agent deferred?]
  (get-in agent [:agent/program :budget-basis] (if deferred? :notional :billed)))

(defn- list-priced!
  "Refuse `model` (resolved) for a budget that counts tokens at list price
   when it has none: a model that bills nothing and names no `:list-price-of`,
   one whose reference is not a registered model, and one that is not
   registered at all would count nothing, and the dollar bound would not bind.
   A registry entry with `:free? true` (a deterministic fake) is free by
   intent and counts nothing."
  [model]
  (let [definition (registry/get-model model)
        reference (:list-price-of definition)
        priced (some-> (pricing/list-price-model model) registry/pricing-of)]
    (when-not (or (:free? definition)
                  (and (number? (:input priced)) (number? (:output priced))
                       (pos? (+ (:input priced) (:output priced)))))
      (throw (ex-info (cond
                        (nil? definition)
                        (str "Model " model " is not registered: a notional budget cannot price its tokens")
                        (and reference (nil? (registry/get-model reference)))
                        (str "Model " model " names list price model " reference
                             ", which is not registered: a notional budget cannot price its tokens")
                        reference
                        (str "Model " model "'s list price model " reference
                             " has no price: a notional budget cannot price its tokens")
                        :else
                        (str "Model " model " has no price and names no :list-price-of:"
                             " a notional budget cannot price its tokens"))
                      {:type ::unpriced-notional-model
                       :model model
                       :list-price-of reference})))))

(defn- admit-budget-basis!
  "At admission: a Run of `agent` whose budget will count tokens at list
   price (`budget-basis` under its `settlement`, or the basis of the
   attempt `allowance` it draws from) calls only models with a
   list price (`list-priced!`): the candidate's and, for its own program
   (no `protocol`), its compaction model's."
  [agent protocol settlement allowance]
  (when (and (= :llm (get-in agent [:agent/program :kind]))
             (= :notional (or (some-> allowance :budget deref :basis)
                              (budget-basis agent (= :deferred settlement)))))
    (let [spec (resolve-model-spec agent)]
      (registry/ensure-models-loaded!)
      (doseq [model (cond-> [(:model spec)]
                      (not protocol) (conj (:model (compaction-spec agent spec))))
              :when model]
        (list-priced! model)))))

(defn- candidate-budget
  "The limits an LLM candidate of `agent` runs under in Run `run-id`, resolved
   once, at its start: `:max-model-steps`, `:dollars` (its program's, under the
   hire's `limits`, and never above what the Run's microdollar wallet holds)
   and their `:basis` (`budget-basis`, or the attempt's for a Run that draws
   from its allowance, `shared-allowance`). Its own program's loop and an
   environment protocol's candidate (`:budget` of the protocol's context)
   count against the same."
  [control-room work-room rc agent limits]
  (let [run-id (:run-id rc)
        {:keys [max-model-steps budget-dollars]
         :or {max-model-steps default-max-model-steps budget-dollars 1.0}} (:agent/program agent)
        dollars (min (double budget-dollars)
                     (double (or (:budget-dollars limits) budget-dollars)))]
    {:max-model-steps (min max-model-steps (or (:max-model-steps limits) max-model-steps))
     ;; the one ledger (doc/worlds-and-forks.md, Worlds, savepoints and
     ;; budgets): a Run allocated microdollars spends its wallet
     :dollars (cond-> dollars
                (resource/spend-wallet control-room run-id)
                (min (/ (double (resource/wallet-microdollars control-room run-id)) 1e6)))
     ;; a Run of an evaluated attempt counts at the attempt's basis
     :basis (or (some-> (shared-allowance rc) deref :basis)
                (budget-basis agent (= :deferred (some-> work-room :meta deref :settlement-policy))))}))

(defn- execute-llm-program
  "Run a bounded Dvergr-native model/tool loop as a task (a child of the
   Run's task). Each blocking model round-trip is host work of that task
   (`host/stall-bounded`: a stalled provider stream stops it, cancelling the
   Run interrupts it and closes its stream), so cancelling the Run stops the
   loop between and within steps.

   The working context is built through the SCI sandbox (`turn/new-working-ctx`).
   At each gap between model steps the Run checkpoints itself
   (`checkpoint/write!`); a resumed Run (`::resume`) starts from its
   predecessor's checkpoint: its conversation and the next step."
  [control-room work-room run-id chat-id agent task trigger rc limits]
  (let [{:keys [auto-compact?] :or {auto-compact? true}} (:agent/program agent)
        {max-model-steps :max-model-steps budget-dollars :dollars budget-basis :basis}
        (candidate-budget control-room work-room rc agent limits)
        spend-wallet (resource/spend-wallet control-room run-id)
        ;; the evaluated candidate sets its attempt's allowance: it and every
        ;; Run it delegates to draw from one budget, at its basis
        _ (when (= run-id (get-in rc [:attempt-allowance :owner]))
            (compare-and-set! (get-in rc [:attempt-allowance :budget]) nil
                              {:basis budget-basis
                               :total (long (* budget-dollars 1e6))
                               :used 0 :by-type {}}))
        ;; A Run under verification (deferred settlement: an evaluation), or
        ;; one of its attempt (`shared-allowance`): no one extends its budget
        deferred? (or (= :deferred (some-> work-room :meta deref :settlement-policy))
                      (some? (shared-allowance rc)))
        ;; files the task is scored on: a turn that ends without them is
        ;; told once and continues
        required-outputs (seq (:required-outputs limits))
        limits (cond-> limits (seq limits) (assoc :max-model-steps max-model-steps))]
    (spindel/task
     (let [{:keys [chat-ctx tool-map tool-ctx model-spec model-inputs compaction provider-policy]}
           (try
             (host/blocking
              (init-llm-runtime! control-room work-room run-id chat-id agent task rc limits budget-dollars
                                 budget-basis))
             (catch Throwable t
               (rethrow-cancelled t)
               (throw (ex-info "LLM runtime initialization failed"
                               {:type ::runtime-initialization-failed
                                :agent/id (:agent/id agent)}
                               t))))
           posted (atom 0)
           ;; whether this Run's model called tools, and whether it then ended
           ;; silently (`chat-agent/*run-activity*`)
           activity (volatile! {})
           ;; the gaps' captures hash an unchanged large text once per Run
           text-cache (capture/text-cache)]
       ;; a resumed Run counts on from its checkpoint's step
       (loop [model-step (if-let [{:keys [step]} (::resume agent)] (inc step) 0)]
         (let [failure (volatile! nil)
               ;; An in-flight call has no complete usage report yet. If
               ;; cancellation stops it, terminal metrics must not retain the
               ;; previous step's known totals.
               _ (update-llm-metrics! rc update :usage model-step-usage true)
               outcome
               (try
                 (host/stall-bounded
                  (when (and provider-policy (not= provider-policy (claude-code/execution-policy)))
                    (throw (ex-info "Claude Code execution policy changed" {:type ::provider-policy-drift})))
                  ;; a single-use Run's provider is entered once: a second
                  ;; physical entry is refused
                  (when (and (zero? model-step) (get-in agent [:agent/program :single-use?])
                             (not (resource/claim-cli-entry! control-room run-id)))
                    (throw (ex-info "A single-use Run is entered once" {:type ::single-use-entered :run/id run-id})))
                  (binding [chat-agent/*turn-failure* failure
                            chat-agent/*run-activity* activity
                            ;; the step is the charge scope: its debits have ids
                            ;; of this Run and step, so charging the step again
                            ;; does not charge it twice
                            resource/*spend-wallet*
                            (some-> spend-wallet
                                    (resource/spending [:llm-step run-id model-step]))
                            resource/*model-scope*
                            (some-> (resource/model-scope control-room run-id)
                                    (assoc :cancel? #(cancel-requested? rc)
                                           :dispatch-owner (:dispatch-owner rc)))]
                    (let [outcome (with-model-entry-checked rc run-id model-inputs [model-spec compaction]
                                    (enter-candidate! rc)
                                    (chat-agent/run-agent-turn!
                                     chat-ctx
                                     {:provider (:provider model-spec)
                                      :model (:model model-spec)
                                      ;; The SAME normalized map defines both the
                                      ;; model schema and execute-side authority.
                                      :tools tool-map
                                      :tool-ctx tool-ctx
                                      :cancel? (turn/cancel?-fn
                                                chat-ctx (:ctx work-room)
                                                (fn [] (cancel-requested? rc)))
                                      :auto-compact? auto-compact?
                                      ;; the one its inputs id names
                                      :compaction-model (:model compaction)
                                      ;; The single-exchange core still calls this
                                      ;; trace field `turn-number`; semantically it
                                      ;; is a model integration step.
                                      :turn-number model-step
                                      :run-id run-id
                                      :before-dispatch #(enter-provider! rc)
                                      ;; The world this Run works in, for an adapter
                                      ;; whose model is an external agent (claude -p):
                                      ;; it invokes that agent INTO this room over MCP.
                                      :model-opts (cond-> {:room-id (let [id (:id work-room)]
                                                                      (if (keyword? id) (subs (str id) 1) (str id)))
                                                           ;; whose run token it gets (dvergr.principal)
                                                           :actor (:agent/id agent) :run-id run-id}
                                                    (get-in agent [:agent/program :execution-mode])
                                                    (assoc :execution-mode (get-in agent [:agent/program :execution-mode])
                                                           :expected-provider-policy provider-policy))}))]
                      ;; ended its turn without the files the environment
                      ;; requires: say so once, and go on
                      (if-let [note (when (and (= :complete outcome) required-outputs
                                               (not (:outputs-nudged? @activity)))
                                      (missing-outputs-note tool-ctx required-outputs))]
                        ;; the turn's silent finish is superseded too
                        (do (vswap! activity #(-> % (assoc :outputs-nudged? true) (dissoc :silent?)))
                            (chat-context/add-system-note! chat-ctx note :important? true)
                            :continue)
                        outcome))))
                 (catch Throwable e
                   (rethrow-cancelled e)
                   {::step-error e}))
               budget (host/blocking (chat-context/get-budget chat-ctx))]
           (update-llm-metrics!
            rc merge {:model-steps (inc model-step)
                      :usage (completed-model-step-usage budget outcome (cancel-requested? rc) @failure)})
           ;; posting the turn's rows is a durable write: host work
           (host/blocking
            (turn/post-turn-activity! control-room (:agent/id agent) chat-ctx posted run-id trigger))
           (cond
             (and (map? outcome) (contains? outcome ::step-error))
             (let [e (::step-error outcome)
                   f {:kind :infrastructure
                      :cause (str (ex-message e))
                      :model-step model-step}]
               (update-llm-metrics! rc assoc :failure f)
               (throw (ex-info (str "LLM model step failed: " (:cause f))
                               {:type ::llm-model-step-failed
                                :agent/id (:agent/id agent)
                                :model-step model-step
                                :failure f}
                               e)))

             (= :cancelled outcome)
             (cancelled! run-id)

             (= :error outcome)
             ;; Why the turn failed, as the turn recorded it: the model's own
             ;; failure is a verdict about the model, not a fault to retry.
             (let [f (assoc (or @failure {:kind :infrastructure :cause "unknown turn error"})
                            :model-step model-step)]
               (update-llm-metrics! rc assoc :failure f)
               (throw (ex-info (str "LLM model step failed (" (name (:kind f)) "): " (:cause f))
                               {:type ::llm-model-step-failed
                                :agent/id (:agent/id agent)
                                :model-step model-step
                                :failure f})))

             (turn-outcome/stopped? outcome)
             (let [reason (:reason outcome)]
               (update-llm-metrics! rc assoc :failure
                                    {:kind :model :cause turn-outcome/stop-diagnostic
                                     :reason reason :model-step model-step})
               (program-result :failed nil reason turn-outcome/stop-diagnostic))

             (= :complete outcome)
             (if-let [value (if (:silent? @activity) "" (host/blocking (last-assistant-content chat-ctx)))]
               (program-result :completed value)
               (throw (ex-info "LLM program completed without an assistant result"
                               {:type ::missing-llm-result
                                :agent/id (:agent/id agent)})))

             ;; `:budget-exhausted`: the turn's compaction spent the budget
             ;; before the model call (below)
             (not (#{:continue :budget-exhausted} outcome))
             (throw (ex-info "Unknown LLM model-step outcome"
                             {:type ::unknown-model-step-outcome
                              :outcome outcome
                              :model-step model-step}))

             (host/blocking (chat-context/budget-exceeded? chat-ctx))
             ;; An interactive Run waits for more budget. A Run under
             ;; verification (deferred settlement: an evaluation) has no one to
             ;; extend it, and a waiting Run cannot be certified: running out of
             ;; budget is then its verdict, scored like any failure.
             (if deferred?
               (let [f {:kind :model :cause "budget exhausted"
                        ;; which limit stopped it, as data (`:limit`)
                        :limit :budget-dollars :model-step model-step}]
                 (update-llm-metrics! rc assoc :failure f)
                 (throw (ex-info "LLM program exhausted its budget"
                                 {:type ::budget-exhausted
                                  :agent/id (:agent/id agent)
                                  :failure f})))
               (program-result :waiting nil :budget-exhausted))

             (>= (inc model-step) max-model-steps)
             (do (update-llm-metrics! rc assoc :failure
                                      {:kind :model :cause "model-step bound reached"
                                       ;; which limit stopped it, as data: an
                                       ;; evaluator may score it (`:stopped-by`)
                                       :limit :max-model-steps
                                       :model-step model-step})
                 (throw (ex-info "LLM program exceeded its model-step bound"
                                 {:type ::model-step-limit-exceeded
                                  :agent/id (:agent/id agent)
                                  :max-model-steps max-model-steps})))

             ;; the gap after this step: a checkpoint to resume the Run from
             ;; (port step 7). A failed write costs resumability, not progress
             :else
             (do
               (try
                 (host/blocking
                  (checkpoint/write!
                   {:control-room control-room :work-world (:ctx work-room) :run-id run-id
                    :step model-step :agent (dissoc agent ::protocol ::resume ::limits) :task task
                    ;; the hire's limits bound this loop, and so its successors'
                    :limits (::limits agent)
                    :messages (chat-context/get-messages chat-ctx) :tools tool-map
                    :family-quiescent? #(run/family-quiescent? run-id)
                    :text-cache text-cache}))
                 (catch Throwable t
                   (rethrow-cancelled t)
                   (tel/log! {:level :warn :id ::checkpoint/checkpoint-not-written
                              :data {:run/id run-id :model-step model-step
                                     :type (:type (ex-data t)) :error (ex-message t)}}
                             "A Run checkpoint was not written; the Run goes on")))
               (recur (inc model-step))))))))))

(defrecord CandidateLimit [limit value])

(def ^:private limit-causes
  ;; the failure an LLM program's loop records at each limit
  {:budget-dollars "budget exhausted"
   :max-model-steps "model-step bound reached"})

(defn candidate-limit
  "What an environment protocol's `:run` returns when its candidate reached
   a limit of its `:budget` (the protocol context's: `:max-model-steps`,
   `:dollars` and their `:basis`) and the protocol stopped it there: `limit`
   is `:max-model-steps` or `:budget-dollars`, `value` the Run's portable
   value so far. The Run fails as an LLM program's does at that limit (a
   model failure naming its `:limit`), so an evaluation says which limit
   stopped it (`:stopped-by`) and certifies it by the environment's
   `:on-limit`; `value` stays the Run's (`:run/value`) for its evaluator to
   observe. The protocol's own ends (a driver's step bound, say) are not
   limits of the candidate: it returns those as its value."
  [limit value]
  (when-not (contains? limit-causes limit)
    (throw (ex-info "A candidate limit is :max-model-steps or :budget-dollars"
                    {:type ::invalid-candidate-limit :limit limit})))
  (->CandidateLimit limit value))

(defn- execute-protocol-program
  "Run an environment protocol as this Run's program: a task (a child of the
   Run's task) whose body runs the protocol's `:run` as host work (`blocking`),
   interrupted when the Run is cancelled or its deadline passes.

   A protocol is a trusted host capability (see
   `dvergr.agent.evaluation/make-protocol`): instead of interpreting the
   AgentDef's program against one task, the Run hosts an interaction inside
   its isolated work Room, e.g. a conversation between the candidate and an
   environment driver. It returns the Run's portable value.

   Model calls a protocol makes are the Run's: the host work runs under the
   same `resource/*model-scope*` as an LLM program's turns (nil when the Run
   was allocated no `model-dispatches`), so they spend the Run's admissions.
   The binding is the host work's thread's; a protocol whose model calls happen
   on other threads (Room participants, futures) gets the scope as
   `:model-scope` and binds it there. Their cost is the Run's too: with a
   microdollar wallet, `resource/*spend-wallet*` is bound to it (charge scope
   `[:protocol run-id]`), and a protocol carries that binding to its other
   threads as `dvergr.benchmarks.live/scoped` does.

   An LLM candidate's limits are resolved once (`candidate-budget`) and given
   to the protocol as `:budget` (`{:max-model-steps :dollars :basis}`), which
   it applies to the candidate's model calls, not to its driver's; it
   returns `candidate-limit` when one stops the candidate.

   A model turn the protocol runs on its thread (`chat.agent`'s
   `run-agent-turn!`) that fails for `:infrastructure` (transport, provider
   limits; see `chat-agent/*turn-failure*`) fails the Run, whatever the
   protocol returns: the path to the model failed, so the Attempt is a fault
   to re-run, not a verdict on the model. A protocol that binds
   `*turn-failure*` itself decides for its own turns; one whose turns run on
   other threads must make such a failure fail its `:run`."
  [control-room work-room run-id agent task rc protocol]
  (spindel/task
   (let [failure (volatile! nil)
         outcome
         (try
           (host/blocking
            (let [;; the model the inputs id names, resolved once
                  pinned (pin-model (dissoc agent ::limits ::protocol))
                  inputs (run-inputs pinned protocol rc)
                  budget (when (= :llm (get-in agent [:agent/program :kind]))
                           (candidate-budget control-room work-room rc agent (::limits agent)))]
              ;; what the protocol presents, as `run-inputs` predicts it
              (update-llm-metrics! rc (constantly (cond-> {:inputs-id (inputs-id inputs)}
                                                    budget (assoc :budget-basis (:basis budget)))))
              (let [scope (some-> (resource/model-scope control-room run-id)
                                  (assoc :cancel? #(cancel-requested? rc)
                                         :dispatch-owner (:dispatch-owner rc)))]
                (binding [resource/*model-scope* scope
                          ;; the protocol's model calls, the candidate's and its
                          ;; driver's, are paid from the Run's wallet
                          ;; (`live/scoped` carries this binding to the threads
                          ;; they run on)
                          resource/*spend-wallet*
                          (some-> (resource/spend-wallet control-room run-id)
                                  (resource/spending [:protocol run-id]))
                          chat-agent/*turn-failure* failure]
                  (with-model-entry-checked rc run-id [(:model inputs)]
                    [(:agent/model-policy pinned)]
                    (enter-candidate! rc)
                    ((:run protocol)
                     {:control-room control-room
                      :room work-room
                      :run/id run-id
                      :agent pinned
                      :task task
                      :limits (::limits agent)
                      :budget budget
                      :model-scope scope
                      ;; cancelling the Run interrupts this host work; a
                      ;; protocol that polls may also ask
                      :cancelled? (fn [] (cancel-requested? rc))}))))))
           (catch Throwable t
             (rethrow-cancelled t)
             (throw (ex-info (str "Environment protocol failed: " (ex-message t))
                             {:type ::protocol-failed
                              :agent/id (:agent/id agent)}
                             t))))]
     (cond
       (= :infrastructure (:kind @failure))
       (throw (ex-info (str "Environment protocol failed: a model turn failed: "
                            (:cause @failure))
                       {:type ::protocol-failed
                        :agent/id (:agent/id agent)
                        :failure @failure}))

       (instance? CandidateLimit outcome)
       (let [{:keys [limit value]} outcome
             cause (limit-causes limit)]
         (when-not (roster/data-value? value)
           (throw (ex-info "Environment protocol must return portable data"
                           {:type ::non-portable-protocol-value
                            :agent/id (:agent/id agent)})))
         ;; as the LLM program's loop records it: which limit, as data
         (update-llm-metrics! rc assoc :failure {:kind :model :cause cause :limit limit})
         (program-result :failed value limit cause))

       (not (roster/data-value? outcome))
       (throw (ex-info "Environment protocol must return portable data"
                       {:type ::non-portable-protocol-value
                        :agent/id (:agent/id agent)}))

       :else (program-result :completed outcome)))))

(defn- execute-sci-program
  "Run a pinned SCI program as a task (a child of the Run's task): its
   evaluation is cancellable host work, interrupted when the Run is
   cancelled. Its `:timeout-ms` bounds it inside the Run's own deadline: the
   Run has one deadline (K5), so the program's is the earlier of the two,
   raced by the Run's task. The SCI working context comes with port step 6."
  [control-room work-room run-id chat-id agent task rc]
  (let [program (:agent/program agent)]
    (spindel/task
     (let [outcome
           (host/cancellable
            (let [stopped? (volatile! false)
                  ;; Setup or native work can consume the worker interrupt.
                  ;; Keep the Run cancellation visible to later SCI checkpoints.
                  _ (host-scope/on-cancel! #(vreset! stopped? true))
                  chat-ctx
                  (new-program-context control-room work-room run-id agent 0.0 :billed chat-id rc)]
              (register-cleanup!
               rc
               #(chat-context/release-sci-in! chat-ctx (:ctx work-room)))
              (let [inputs (run-inputs agent nil rc)
                    _ (update-llm-metrics! rc merge {:inputs-id (inputs-id inputs)})
                    ;; the program's code acts in the Run's world: a `(task …)`
                    ;; it starts runs there
                    result (spindel/with-world (:ctx work-room)
                             (let [sci-ctx (chat-context/sci-context-in chat-ctx (:ctx work-room))]
                               (enter-candidate! rc)
                               (sci-program/execute!
                                sci-ctx program task
                                #(when (or @stopped? (.isInterrupted (Thread/currentThread)))
                                   (interrupt/interrupt! "SCI program interrupted")))))]
                (select-keys result [:value]))))]
       (program-result :completed (:value outcome))))))

(defn- execute-agent-program
  [control-room work-room run-id chat-id agent task trigger rc]
  (case (get-in agent [:agent/program :kind])
    :llm (execute-llm-program control-room work-room run-id chat-id agent task
                              trigger rc (::limits agent))
    :sci (execute-sci-program control-room work-room run-id chat-id agent task rc)
    (execute-deterministic-program agent task rc)))

(defn- execute-program
  "The Run's program, as a task (a child of the Run's task) of a ProgramResult."
  [control-room work-room run-id chat-id agent task trigger rc]
  (if-let [protocol (::protocol agent)]
    (execute-protocol-program control-room work-room run-id agent task rc protocol)
    (execute-agent-program control-room work-room run-id chat-id agent task trigger rc)))

(def ^:private hire-option-keys
  #{:task :from :parent-run :settlement :resources :limits :role})

(defn- validate-program!
  [{:keys [kind delay-ms max-model-steps budget-dollars budget-basis auto-compact? compaction-model execution-mode single-use? provider-policy]
    :as program} agent-ref agent]
  (let [allowed (case kind
                  :scripted #{:kind :delay-ms :reply :result}
                  :echo #{:kind :delay-ms}
                  :sci #{:kind :source :entrypoint :args :timeout-ms}
                  :llm #{:kind :max-model-steps :budget-dollars :budget-basis
                         :auto-compact? :compaction-model :execution-mode :single-use? :provider-policy}
                  nil)]
    (when-not allowed
      (throw (ex-info "hire! does not have an interpreter for this program"
                      {:type ::unsupported-program
                       :agent-ref agent-ref
                       :kind kind})))
    (when-let [unknown (seq (remove allowed (keys program)))]
      (throw (ex-info "Unknown keys for AgentDef program kind"
                      {:type ::unknown-program-options
                       :agent-ref agent-ref
                       :kind kind
                       :unknown (set unknown)
                       :allowed allowed})))
    (when (and delay-ms
               (not (and (integer? delay-ms) (<= 0 delay-ms 600000))))
      (throw (ex-info "Program :delay-ms must be an integer from 0 to 600000"
                      {:type ::invalid-delay :delay-ms delay-ms})))
    (when (and (= :llm kind)
               (not (and (integer? (or max-model-steps default-max-model-steps))
                         (<= 1 (or max-model-steps default-max-model-steps) 256))))
      (throw (ex-info "LLM program :max-model-steps must be an integer from 1 to 256"
                      {:type ::invalid-max-model-steps
                       :max-model-steps max-model-steps})))
    (when (and (= :llm kind)
               (not (and (number? (or budget-dollars 1.0))
                         (Double/isFinite (double (or budget-dollars 1.0)))
                         (pos? (double (or budget-dollars 1.0))))))
      (throw (ex-info "LLM program :budget-dollars must be positive"
                      {:type ::invalid-budget :budget-dollars budget-dollars})))
    (when (and (= :llm kind) (contains? program :budget-basis)
               (not (contains? #{:billed :notional} budget-basis)))
      (throw (ex-info "LLM program :budget-basis must be :billed or :notional"
                      {:type ::invalid-budget-basis :budget-basis budget-basis})))
    (when (and (= :llm kind) (some? auto-compact?) (not (boolean? auto-compact?)))
      (throw (ex-info "LLM program :auto-compact? must be boolean"
                      {:type ::invalid-auto-compact :auto-compact? auto-compact?})))
    (when (and (= :llm kind) compaction-model (not (string? compaction-model)))
      (throw (ex-info "LLM program :compaction-model must be a string"
                      {:type ::invalid-compaction-model :compaction-model compaction-model})))
    (when (and execution-mode
               (not (and (= :text execution-mode)
                         (= :claude-code (get-in agent [:agent/model-policy :provider])))))
      (throw (ex-info "Explicit text mode requires Claude Code" {:type ::invalid-execution-mode})))
    (when (and (contains? program :single-use?)
               (not (and (true? single-use?) (= :text execution-mode) (false? auto-compact?))))
      (throw (ex-info "Single-use CLI Runs require text mode and disabled compaction" {:type ::invalid-single-use})))
    (when (and provider-policy (not (and (= :text execution-mode) (map? provider-policy)
                                         (roster/data-value? provider-policy))))
      (throw (ex-info "Provider policy requires text mode and portable data" {:type ::invalid-provider-policy})))
    (when (= :llm kind)
      (let [policy (:agent/model-policy agent)]
        (when (and policy
                   (not (and (= #{:provider :model} (set (keys policy)))
                             (keyword? (:provider policy))
                             (string? (:model policy))
                             (seq (:model policy)))))
          (throw (ex-info "LLM AgentDef :model-policy must be {:provider keyword :model string}"
                          {:type ::invalid-model-policy
                           :agent-ref agent-ref
                           :model-policy policy})))))
    (when (= :sci kind) (sci-program/validate! program))
    program))

(defn- validate-hire!
  [roster agent-ref {:keys [task from parent-run resources limits role] :as opts}]
  (when-let [unknown (seq (remove hire-option-keys (keys opts)))]
    (throw (ex-info "Unknown hire! options"
                    {:type ::unknown-hire-options
                     :unknown (set unknown)
                     :allowed hire-option-keys})))
  (when-not (contains? opts :task)
    (throw (ex-info "hire! requires :task"
                    {:type ::missing-task :agent-ref agent-ref})))
  (when-not (keyword? from)
    (throw (ex-info "hire! :from must be a keyword"
                    {:type ::invalid-hirer :from from})))
  (when (and parent-run (not (uuid? parent-run)))
    (throw (ex-info "hire! :parent-run must be a UUID"
                    {:type ::invalid-parent-run :parent-run parent-run})))
  (when (and (contains? opts :role) (not (keyword? role)))
    (throw (ex-info "hire! :role must be a keyword"
                    {:type ::invalid-role :role role})))
  (when (and (some? resources)
             (not (and (map? resources)
                       (seq resources)
                       (every? (fn [[coordinate amount]]
                                 (and (or (string? coordinate)
                                          (keyword? coordinate))
                                      (number? amount)
                                      (pos? amount)))
                               resources))))
    (throw (ex-info "hire! :resources must be a non-empty positive resource vector"
                    {:type ::invalid-resources :resources resources})))
  (when-not (or (nil? limits) (map? limits))
    (throw (ex-info "hire! :limits must be a map"
                    {:type ::invalid-limits :limits limits})))
  (when-let [unknown (seq (remove #{:max-model-steps :budget-dollars :required-outputs}
                                  (keys limits)))]
    (throw (ex-info "hire! :limits contains unknown keys"
                    {:type ::unknown-limit-options
                     :unknown (set unknown)
                     :allowed #{:max-model-steps :budget-dollars :required-outputs}})))
  (when-let [paths (:required-outputs limits)]
    (when-not (and (vector? paths) (seq paths)
                   (every? #(and (string? %) (str/starts-with? % "/")) paths))
      (throw (ex-info "hire! limit :required-outputs must be a vector of absolute paths"
                      {:type ::invalid-required-outputs :required-outputs paths}))))
  (when-let [value (:max-model-steps limits)]
    (when-not (and (integer? value) (<= 1 value 256))
      (throw (ex-info "hire! limit :max-model-steps must be an integer from 1 to 256"
                      {:type ::invalid-max-model-steps :max-model-steps value}))))
  (when-let [value (:budget-dollars limits)]
    (when-not (and (number? value)
                   (Double/isFinite (double value))
                   (pos? (double value)))
      (throw (ex-info "hire! limit :budget-dollars must be positive"
                      {:type ::invalid-budget :budget-dollars value}))))
  (when-not (roster/data-value? task)
    (throw (ex-info "Task must be portable data"
                    {:type ::non-portable-task :task task})))
  (let [agent (or (roster/agent roster agent-ref)
                  (throw (ex-info "Unknown AgentRef"
                                  {:type ::unknown-agent :agent-ref agent-ref})))]
    (validate-program! (:agent/program agent) agent-ref agent)
    (when (= :sci (get-in agent [:agent/program :kind]))
      (sci-program/portable-value! task))
    (when (and (get-in agent [:agent/program :single-use?])
               (not= {resource/cli-run-admissions 1M} resources))
      (throw (ex-info "Single-use CLI Runs require exactly one CLI admission, no other provider grants"
                      {:type ::invalid-cli-grant})))
    (when (and (seq limits) (not= :llm (get-in agent [:agent/program :kind])))
      (throw (ex-info "hire! model limits require an LLM AgentDef"
                      {:type ::limits-require-llm
                       :agent-ref agent-ref
                       :limits limits})))
    agent))

(defn- publish-result-and-release!
  "Write the finished Run's terminal state, then deliver its result and
   release its live lease (host, after the Run's task joined).

   The result is published only once its terminal state is durable, so a store
   that refuses the write (a full disk, say) is retried rather than given up on.
   It is logged when it starts failing and every minute it goes on failing, with
   a backoff from 25 ms to 5 s: otherwise it would look exactly like a hang."
  [id completion ended result finish-opts]
  (loop [attempt 0 delay-ms 25 failing-since nil logged-at nil]
    (let [retained (try
                     (run/retain-finished! id (:run/status result) finish-opts)
                     (catch Throwable t t))]
      (cond
        (instance? Throwable retained)
        (let [now (System/currentTimeMillis)
              since (or failing-since now)
              log? (or (nil? logged-at) (<= 60000 (- now logged-at)))]
          (when log?
            (tel/log! {:level (if (zero? attempt) :warn :error)
                       :id ::terminal-write-failing
                       :data {:run/id id :run/status (:run/status result)
                              :attempts (inc attempt) :failing-ms (- now since)
                              :error (ex-message retained)}}
                      "A finished Run's terminal state could not be written; retrying"))
          (Thread/sleep (long delay-ms))
          (recur (inc attempt) (min 5000 (* 2 delay-ms)) since (if log? now logged-at)))

        retained
        (do (when failing-since
              (tel/log! {:level :info :id ::terminal-write-recovered
                         :data {:run/id id :attempts (inc attempt)}}
                        "A finished Run's terminal state was written after retries"))
            (run/publish-finished!
             id
             (fn [r]
               ;; the hirer's world may have ended: the result is durable
               (try (spindel/deliver! completion r)
                    (catch Throwable t
                      (tel/log! {:level :debug :id ::result-not-delivered
                                 :data {:run/id id :error (ex-message t)}}))))
             result)
            ;; the host's witness of the end, whatever became of the hirer's
            ;; world (`await-ended`)
            (deliver ended result))

        :else nil)))
  result)

(defn- settlement-result [run-world result]
  (let [{:keys [status reason report]}
        (try
          (world/settle! run-world (:run/status result))
          (catch Throwable t
            (tel/log! {:level :error :id ::world-settlement-failed
                       :data {:run/id (:run/id result)
                              :run/world (:id run-world)
                              :error (ex-message t)}}
                      "Run world settlement failed; retaining its canonical settlement state")
            (world/settlement-failure run-world :settlement-failed t)))]
    {:result (cond-> (assoc result
                            :run/world (:id run-world)
                            :run/settlement-status status
                            :run/settlement-reason reason)
               ;; what the settlement left outstanding (its runtime's close,
               ;; its stores' cleanup, its hook), when anything
               report (assoc :run/settlement-report report))
     :finish-opts (cond-> {:settlement-status status}
                    reason (assoc :settlement-reason reason))}))

(defn- wallet-requested?
  "Was a wallet asked for this Run (whether or not it came to exist)?"
  [allocation-state]
  (contains? #{:attempting :allocated :uncertain} @allocation-state))

(defn- close-run-wallet!
  "The Run's work joined: its wallet closes (`lifecycle/close-wallet!`). No
   new liability from now; the ledger seals it, returning what is left to
   its grant source, once its last writer is done. Never waits."
  [room id allocation-state]
  (when (wallet-requested? allocation-state)
    (lifecycle/close-wallet! room (resource/run-wallet-id id))))

(defn- await-run-wallet!
  "Wait for the Run's wallet's seal, at most `lifecycle/*close-await-ms*`:
   `:sealed`, `:absent` (its allocation never committed) or `:pending` (the
   seal happens later, on its ledger's close worker or at boot)."
  [room id allocation-state]
  (when (wallet-requested? allocation-state)
    (let [{:keys [state]} (lifecycle/await-closed! room (resource/run-wallet-id id)
                                                   lifecycle/*close-await-ms*)]
      (when (= :pending state)
        (tel/log! {:level :warn :id ::run-wallet-unsealed :data {:run/id id}}
                  "A Run's wallet was not sealed in time; the Run publishes without waiting longer"))
      state)))

(defn- execution-failure-reason [error]
  (loop [error error]
    (if error
      (case (:type (ex-data error))
        ::world-setup-failed :world-setup-failed
        ::world-setup-cancelled :world-setup-cancelled
        ::resource-allocation-failed :resource-allocation-failed
        ::trigger-emission-failed :trigger-emission-failed
        (recur (ex-cause error)))
      :program-error)))

(defn- run-cancelled-error? [t]
  (loop [error t]
    (when error
      (or (= ::cancelled (:type (ex-data error)))
          (recur (ex-cause error))))))

(defn- run-pipeline
  "The Run's work: trusted world setup and resource allocation (host work),
   then the program, then the private output. A task (a child of the Run's
   task) of `{:result :finish-opts}`; a cancellation propagates."
  [{:keys [control-room work-room agent task trigger id chat-id parent-run resources
           rc allocation-state limits prepare-world! phase returned]}]
  (spindel/task
   (try
     (when prepare-world!
       (reset! phase :world-setup)
       (try
         (host/blocking
          (d/with-room work-room
            (prepare-world!
             {:room work-room
              :run/id id
              ;; Host-only affine registrar. WorldSetup code may acquire several
              ;; live resources, but cannot transfer this process-local
              ;; authority to SCI or durable definitions.
              :register-cleanup! (fn [cleanup] (register-cleanup! rc cleanup))})))
         (catch Throwable t
           (rethrow-cancelled t)
           (throw (ex-info (str "Run world setup failed: " (ex-message t))
                           {:type ::world-setup-failed :run/id id}
                           t))))
       ;; Durable resource admission can block on Datahike: host work of the
       ;; Run's task, under the same cancellation and deadline as setup.
       (when (seq resources)
         (reset! phase :resource-allocation)
         (try
           (host/blocking
            (reset! allocation-state :attempting)
            (try
              (let [allocation (resource/allocate-run! control-room id parent-run resources)]
                (reset! allocation-state :allocated)
                allocation)
              (catch Throwable t
                (reset! allocation-state :uncertain)
                (throw t))))
           (catch Throwable t
             (rethrow-cancelled t)
             (throw (ex-info "Run resource allocation failed"
                             {:type ::resource-allocation-failed :run/id id}
                             t))))))
     (let [{status ::status value ::value reason ::reason diagnostic ::diagnostic}
           ;; the candidate's return (its value or its own failure) is the
           ;; deadline's boundary: when this task has it, on the monotonic
           ;; clock (`returned`, read by the Run's finish)
           (try
             (let [r (spindel/await
                      (execute-program control-room work-room id chat-id
                                       (cond-> agent
                                         (seq limits) (assoc ::limits limits))
                                       task trigger rc))]
               (reset! returned (candidate-clock))
               r)
             (catch Throwable t
               (rethrow-cancelled t)
               (when (= :candidate @phase)
                 (reset! returned (candidate-clock)))
               (throw t)))]
       (when (cancel-requested? rc)
         (cancelled! id))
       (case status
         :completed
         (let [output (d/reply (:agent/id agent) run-sink
                               (result-content value) trigger
                               {:role :assistant :run-id id})]
           ;; Room posting is durability-first. Completion is acknowledged only
           ;; after the correlated private output exists.
           (host/blocking (d/post! control-room output))
           {:result {:run/id id
                     :run/status :completed
                     :run/value value
                     :run/output output}
            :finish-opts {}})

         :failed
         ;; a protocol's candidate stopped at a limit keeps the value so far
         {:result (cond-> {:run/id id :run/status :failed
                           :run/reason reason :run/error diagnostic}
                    (some? value) (assoc :run/value value))
          :finish-opts {:reason reason :error diagnostic}}

         :waiting
         {:result {:run/id id :run/status :waiting :run/reason reason}
          :finish-opts {:reason reason}}

         (throw (ex-info "Interpreter returned an unknown program status"
                         {:type ::unknown-program-status
                          :status status
                          :agent/id (:agent/id agent)}))))
     (catch Throwable t
       (rethrow-cancelled t)
       (if (run-cancelled-error? t)
         {:result {:run/id id :run/status :cancelled}
          :finish-opts {:reason :cancel-requested}
          ::stopped true}
         {:result {:run/id id :run/status :failed :run/error (ex-message t)}
          :finish-opts {:reason (execution-failure-reason t) :error t}
          ::stopped true})))))

(defn- remaining-ms [deadline-nanos]
  ;; Ceiling avoids expiring a still-positive sub-millisecond remainder.
  (max 0 (long (Math/ceil (/ (- deadline-nanos (System/nanoTime)) 1000000.0)))))

(defn- run-deadline
  "The Run's one deadline (R8), `[nanos timer]`: the host's absolute
   `:deadline-nanos` (`{:timer :host}`), or a SCI program's own `:timeout-ms`
   when that is earlier (`{:timer :program :timeout-ms n}`); nil without
   either."
  [rc agent]
  (let [sci-ms (when (= :sci (get-in agent [:agent/program :kind]))
                 (get-in agent [:agent/program :timeout-ms]))
        sci (when sci-ms (+ (System/nanoTime) (* 1000000 (long sci-ms))))
        host (:deadline-nanos rc)]
    (cond
      (and sci (or (nil? host) (< sci host))) [sci {:timer :program :timeout-ms (long sci-ms)}]
      host [host {:timer :host}])))

(defn- record-outcome!
  "Record `value` as the Run's outcome in `outcome` (its work's end, or
   `::unstarted` when its task never started), once: a compare-and-set from
   nil. Returns `{:accepted? bool}`."
  [outcome value]
  {:accepted? (compare-and-set! outcome nil value)})

(defn- run-task-body
  "The Run's task: the pipeline, raced against the Run's deadline inside this
   task (K5): on timeout the pipeline is the loser, cancelled and joined with
   this task; a deadline already expired starts no pipeline. Records the
   outcome in `outcome`; a cancelled Run records none."
  [{:keys [rc agent outcome phase prepare-world! deadline-at deadline-timer] :as ctx}]
  (spindel/task
   (let [[deadline timer] (run-deadline rc agent)
         _ (reset! deadline-at deadline)
         _ (reset! deadline-timer timer)
         ;; a deadline that expired before the Run's task started (a late
         ;; admission: the deadline covers admission too) leaves no time for
         ;; any work; started anyway, the pipeline would race a zero-length
         ;; timer, and a short program could do its candidate work first
         r (cond
             (and deadline (<= (- deadline (System/nanoTime)) 0)) ::deadline
             deadline (spindel/await-any [(run-pipeline ctx)
                                          (spindel/task (spindel/sleep (remaining-ms deadline)) ::deadline)])
             :else (spindel/await (run-pipeline ctx)))]
     (record-outcome!
      outcome
      (cond
        (not= ::deadline r) r
        ;; expiry before the candidate entered is a host fault of
        ;; setup or allocation, never a model-quality verdict
        (and prepare-world! (not= :candidate @phase))
        (let [error (ex-info "Run deadline expired during world setup"
                             {:type ::world-setup-cancelled :run/id (:run-id rc)})]
          {:result {:run/id (:run-id rc) :run/status :failed :run/error (ex-message error)}
           :finish-opts {:reason :world-setup-cancelled :error error}
           ::stopped true})
        :else
        {:result {:run/id (:run-id rc) :run/status :cancelled}
         :finish-opts {:reason :deadline}
         ::stopped true}))
     nil)))

(defn- execution-acknowledgement
  "What the Run's finish acknowledges about its execution, for a scorer
   (`execution`, on its handle): how far its own work got (`:phase`:
   `:admitted`, `:world-setup`, `:resource-allocation`, `:candidate` once the
   candidate's program was entered), whether the candidate's program returned
   (with its value or its own failure), by how much that return missed the
   Run's deadline (`:overdue-ms`, monotonic clock, measured when the Run's
   task had the return), whether an LLM candidate reached the transport
   (`:provider-entered?`), whether every registered cleanup succeeded
   (`:cleanup` `:ok` or `:failed`), and which timer the Run's deadline was
   (`:deadline-timer`, `run-deadline`: the host's or the program's own)."
  [phase returned deadline timer provider-entry cleanup-error]
  (cond-> {:phase phase
           :candidate-returned? (some? returned)
           :cleanup (if cleanup-error :failed :ok)}
    timer (assoc :deadline-timer timer)
    provider-entry (assoc :provider-entered? @provider-entry)
    (and returned deadline (> (- (long returned) (long deadline)) 0))
    (assoc :overdue-ms (long (Math/ceil (/ (- (long returned) (long deadline)) 1000000.0))))))

(defn- finish-run!
  "Host, once the Run's task has joined (R9): the family's return, the
   registered cleanups, dispatch reconciliation, the wallet's close request,
   the world's settlement by its policy (which settles the forks it still
   owns, so their wallets close first), the wallet's seal (or its await
   deadline), then the durable end and the result."
  [{:keys [control-room run-world id rc allocation-state completion outcome
           phase prepare-world! returned deadline-at deadline-timer ended execution world-finish]}]
  (try
    (let [cleanup-error
          (try
            (d/with-run-world-use!
              control-room (:work run-world)
              (fn []
                ;; A Run whose program did not end stops its children before
                ;; joining them. A completed, waiting or program-failed Run
                ;; waits for its children as they are.
                (let [o @outcome]
                  (when (or (nil? o) (::stopped o))
                    (run/cancel-family! control-room id)))
                (run/await-family! control-room id)
                (let [cleanup-error (run-cleanups! rc)]
                  (dispatch/reconcile-dispatch-owner! (:dispatch-owner rc) control-room (resource/run-wallet-id id))
                  (close-run-wallet! control-room id allocation-state)
                  cleanup-error)))
            ;; Settlement may already hold the fork. Publish the last-use
            ;; acknowledgement before trying to acquire that same claim.
            (finally (deliver world-finish true)))]
      (let [o @outcome]
        (let [metrics (cond-> @(:metrics rc)
                        ;; what its attempt drew from its allowance, its
                        ;; delegates' Runs included: the evaluated
                        ;; candidate's receipt spend (`spend/of-metrics`)
                        (and (= id (get-in rc [:attempt-allowance :owner])) (shared-allowance rc))
                        (assoc :attempt-usage
                               (select-keys @(shared-allowance rc)
                                            [:basis :used :by-type :notional-used :by-model])))
              stopped-reason (cond
                               (and prepare-world! (not= :candidate @phase)) :world-setup-cancelled
                               (run/cancel-requested? id) :cancel-requested
                               :else :abandoned)
              [result execution-opts]
              (cond
                cleanup-error
                [{:run/id id :run/status :failed :run/error (ex-message cleanup-error)}
                 {:reason :cleanup-error :error cleanup-error}]
                (:result o) [(:result o) (:finish-opts o)]
                :else [{:run/id id :run/status :cancelled} {:reason stopped-reason}])
              _ (reset! execution (execution-acknowledgement @phase @returned @deadline-at @deadline-timer
                                                             (:provider-entered? rc) cleanup-error))
              result (cond-> result metrics (assoc :run/metrics metrics))
              {:keys [result finish-opts]} (settlement-result run-world result)
              closure (await-run-wallet! control-room id allocation-state)
              result (cond-> result closure (assoc :run/wallet-closure closure))]
          (publish-result-and-release! id completion ended result
                                       (merge execution-opts finish-opts)))))
    (catch Throwable t
      (deliver ended {::finish-failed t})
      (tel/log! {:level :error :id ::run-finish-failed
                 :data {:run/id id :error (ex-message t)}}
                "A Run's host finish failed; its live entry stays for recovery"))))

(defn- settle-unadmitted!
  "Settle the world of a Run that failed before it executed, as failed; a
   settlement error is logged, not raised over the admission error."
  [run-world]
  (try (world/settle! run-world :failed)
       (catch Throwable t
         (tel/log! {:level :warn :id ::unadmitted-world-not-settled
                    :data {:world (:id run-world) :error (ex-message t)}}
                   "The world of a Run that was not admitted could not be settled")
         nil)))

(defn- failed-world-construction
  "Drive the original failed constructor's disposal on its HOST caller.
   Only structured native refusals carry the internal admission ACK protocol;
   interruption and fatal errors retain their original Throwable identity."
  [error cleanup!]
  (let [acknowledged?
        (when cleanup!
          (try
            (when (spindel/in-run?)
              (throw (ex-info "Constructor disposal requires a HOST worker"
                              {:type ::construction-cleanup-on-engine})))
            (cleanup!)
            (run/child-preparation-cleaned!)
            true
            (catch Throwable cleanup-error
              (when-not (identical? error cleanup-error)
                (.addSuppressed ^Throwable error cleanup-error))
              false)))]
    (if (instance? clojure.lang.ExceptionInfo error)
      (ex-info (ex-message error)
               (cond-> (dissoc (ex-data error) ::admission-cleanup)
                 acknowledged? (assoc ::admission-cleanup :acknowledged))
               error)
      error)))

(defn- hire-prepared-unowned-in!
  "Host-only Run admission with a trusted fork-local world preparer.

   `control-room` owns durable Run/message facts. `world-parent` is the
   immediate room whose world the Run's world forks and later settles into.
   They are identical for a top-level hire and intentionally differ for
   recursive hires inside an already-isolated Run world.

   The preparer runs in the Run's task against the isolated work Room after
   durable admission and before resource allocation or candidate-visible
   work. The private trigger is already durable at that point so a setup
   failure remains causally valid. The optional HOST `:bases` (`{sid
   {:snapshot id}}` or `{sid {:checkpoint origin}}`, the layer's form) or
   `:checkpoints` (`{sid origin}`, Geschichte workspace origins) select only
   this admission's initial store states. With `:resume` (`{:from predecessor
   :checkpoint id :step k :messages ms}`, `resume!`) the Run is a resumed
   Run's successor: its admission is the claim of the predecessor's
   checkpoint and its LLM loop continues from it. This entry point is
   deliberately absent from the SCI surface."
  [control-room world-parent roster agent-ref
   {:keys [task from parent-run settlement resources limits role]
    :or {from :repl settlement :automatic}
    :as raw-opts}
   prepare-world! & [protocol {preset-id :id deadline-nanos :deadline-nanos resume :resume
                               :as host-options}]]
  (host/refuse-in-body! "program/hire!" {})
  (when (and (contains? host-options :bases) (contains? host-options :checkpoints))
    (throw (ex-info "A hire takes :bases or :checkpoints, not both" {:type ::invalid-bases})))
  (when-not (or (nil? deadline-nanos) (integer? deadline-nanos))
    (throw (ex-info "Run deadline must be an absolute monotonic timestamp"
                    {:type ::invalid-deadline})))
  (when-not (or (nil? prepare-world!) (fn? prepare-world!))
    (throw (ex-info "Run world preparer must be a function"
                    {:type ::invalid-world-preparer})))
  (when-not (or (nil? protocol) (fn? (:run protocol)))
    (throw (ex-info "Run protocol must be a host capability with a :run function"
                    {:type ::invalid-protocol})))
  (let [opts      (assoc raw-opts :from from)
        agent     (delegation/check-agent! (validate-hire! roster agent-ref opts) host-options)
        _ (admit-budget-basis! agent protocol settlement (:attempt-allowance host-options))
        actor     (:agent/id agent)
        id        (or preset-id (random-uuid))
        chat-id   (run-chat-id id)
        _ (when-not (contains? world/settlement-policies settlement)
            (throw (ex-info "Unknown Run settlement policy" {:type ::invalid-settlement-policy :policy settlement})))
        ;; the world that hired the Run: its handle's result is a source there
        owner-world (spindel/current-world)
        construction-cleanup (atom nil)
        world-finish (promise)
        run-world (try
                    (world/open! world-parent id settlement control-room
                                 (cond-> {:world-finish world-finish
                                          :bases (or (:bases host-options)
                                                     (some-> (:checkpoints host-options)
                                                             (update-vals #(hash-map :checkpoint %))))}
                                   parent-run
                                   (assoc :retain-construction!
                                          (fn [cleanup!]
                                            (reset! construction-cleanup cleanup!)
                                            (run/child-preparation-entered!)
                                            (run/retain-child-preparation! cleanup!)))))
                    (catch Throwable error
                      (deliver world-finish true)
                      (throw (failed-world-construction error @construction-cleanup))))
        work-room (:work run-world)
        rc (run-context control-room id
                        (cond-> host-options
                          ;; an evaluated candidate's attempt: the Runs it
                          ;; delegates to draw from its allowance
                          ;; (`shared-allowance`), set when its LLM program
                          ;; starts. A deferred Run of an attempt has one.
                          (and (= :deferred settlement) (not (:attempt-allowance host-options)))
                          (assoc :attempt-allowance {:owner id :budget (atom nil)})))
        dispose-world! #((if (= :deferred settlement) d/discard-deferred d/discard) work-room)
        ;; The handle's completion lives in the hiring world and is made
        ;; before admission: once the Run is admitted, nothing but its own end
        ;; may touch a world a concurrent close can release (an admitted Run
        ;; that no path ends keeps that close waiting for it).
        completion (try (spindel/deferred (or owner-world (:ctx world-parent)))
                        (catch Throwable t
                          (deliver world-finish true)
                          (when-not parent-run
                            (try (dispose-world!)
                                 (catch Throwable cleanup-error (.addSuppressed t cleanup-error))))
                          (throw t)))
        allocation-state
        (atom (if (seq resources) :not-started :not-requested))
        ;; Private Run facts are still Room messages, but never addressed to an
        ;; installed Participant: direct interpretation and participant routing
        ;; must not execute the same task twice.
        trigger   (d/message from run-sink (result-content task) nil {:role :user})
        provenance (cond-> {:run/agent-version (:agent/version agent)
                            :run/program-kind (get-in agent [:agent/program :kind])
                            :run/interpreter-version interpreter-version
                            :run/agent-def-hash (hasch/uuid agent)
                            :run/world (:id run-world)
                            :run/isolation :ctx
                            :run/settlement-policy settlement
                            :run/settlement-status :open}
                     (= :llm (get-in agent [:agent/program :kind]))
                     (assoc :run/chat-id chat-id)
                     (:roster/id roster) (assoc :run/roster (:roster/id roster))
                     ;; the part the Run plays for its parent, which its spend
                     ;; is summed under (`dvergr.agent.budget/spend-by-role`)
                     role (assoc :run/role role))]
    ;; Reserve durable Run ownership before any trigger effect. Teardown either
    ;; fences us out here or includes this Run in its fixed drain set; it can
    ;; never miss an orphan trigger between posting and admission.
    (try
      (d/with-run-world-use!
        control-room work-room
        (fn []
          (run/start! control-room actor trigger nil
                      (cond-> {:id id :kind :agent-task :provenance provenance
                               :native-controls
                               {:world-finish world-finish
                                :work-room-meta (:meta work-room)
                                :settlement-observer
                                #(dispatch/dispatch-accounting-state (:dispatch-owner rc))}}
                        parent-run (assoc :parent parent-run)
                        ;; a resumed Run's successor: admitted by the claim of its
                        ;; predecessor's checkpoint, which caused it
                        resume (assoc :caused-by #{(:from resume)}
                                      :resume (select-keys resume [:from :checkpoint]))))))
      (catch Throwable t
        (deliver world-finish true)
        ;; Drop the world the Run never owned, by its own policy (a deferred
        ;; world refuses a plain discard), and keep the admission error. For a
        ;; structural child, its retained family recovery obligation disposes
        ;; the world.
        (when-not parent-run
          (try (dispose-world!)
               (catch Throwable cleanup-error (.addSuppressed t cleanup-error))))
        (throw t)))
    ;; The trigger is the Run's durable causal input, not candidate execution.
    ;; Persist it for every admitted Run—including setup failures—before any
    ;; work starts. The private run sink prevents participant routing, while
    ;; the exact message remains available to thread/audit projections.
    (try
      (d/post! control-room trigger)
      (catch Throwable t
        (deliver world-finish true)
        (let [{:keys [result finish-opts]}
              (settlement-result
               run-world
               {:run/id id :run/status :failed
                :run/error (ex-message t)})]
          (run/finish! id (:run/status result)
                       (merge {:reason :trigger-emission-failed :error t}
                              finish-opts)))
        (throw t)))
    ;; Without a trusted setup the allocation is part of admission and fails
    ;; it synchronously; with one it runs in the Run's task, behind the setup.
    (when-not prepare-world!
      (when (seq resources) (reset! allocation-state :attempting))
      (try
        (resource/allocate-run! control-room id parent-run resources)
        (when (seq resources) (reset! allocation-state :allocated))
        (catch Throwable t
          ;; The durable transfer may have committed even when its caller saw an
          ;; exception. Reconcile its stable receipt and return any authority
          ;; before publishing the failed Run; hire! retains its synchronous
          ;; admission-failure contract without leaking a committed grant.
          (when (seq resources) (reset! allocation-state :uncertain))
          (try
            (close-run-wallet! control-room id allocation-state)
            (await-run-wallet! control-room id allocation-state)
            (finally (deliver world-finish true)))
          (let [{:keys [status reason]} (world/settle! run-world :failed)]
            (run/finish! id :failed {:reason :resource-allocation-failed
                                     :error t
                                     :settlement-status status
                                     :settlement-reason reason}))
          (throw t))))
    (let [outcome (atom nil)
          phase (atom :admitted)
          deadline-at (atom nil)
          ended (promise)
          execution (atom nil)
          ctx {:control-room control-room :work-room work-room :run-world run-world
               :agent (cond-> agent
                        protocol (assoc ::protocol protocol)
                        resume (assoc ::resume (select-keys resume [:from :step :messages])))
               :task task :trigger trigger :id id :chat-id chat-id
               :parent-run parent-run :resources resources
               :rc (cond-> (assoc rc :phase phase :deadline-at deadline-at)
                     (and (nil? protocol) (= :llm (get-in agent [:agent/program :kind])))
                     (assoc :provider-entered? (atom false)))
               :allocation-state allocation-state :limits limits
               :prepare-world! prepare-world! :completion completion
               :outcome outcome :phase phase :ended ended :execution execution
               :world-finish world-finish
               :returned (atom nil) :deadline-at deadline-at :deadline-timer (atom nil)}
          started (try
                    ;; the fork room's runtime owns the Run's work (O1, F9)
                    (d/spawn-run-in! work-room #(run-task-body ctx))
                    (catch Throwable t
                      ;; Not started: nothing executed. The grant returns to
                      ;; where it came from, and the world is settled as failed.
                      (record-outcome! outcome {::unstarted true
                                                :result {:run/id id :run/status :failed :run/error (ex-message t)}
                                                :finish-opts {:reason :spawn-failed :error t}})
                      nil))]
      (if started
        ;; Cancelling the Run cancels the task (K1, a request made before is
        ;; applied at once); its end is written once it joined (R9).
        (run/own! id started {:on-joined #(finish-run! ctx)})
        (host-scope/settle! #(finish-run! ctx)))
      (RunHandle. id (:id control-room) (some-> owner-world java.lang.ref.WeakReference.) completion started ended execution))))

(defn ^:no-doc hire-prepared-in!
  "HOST preparation boundary: acquire parent custody before creating a world."
  [control-room world-parent roster agent-ref opts prepare-world! & [protocol host-options]]
  (let [id (or (:id host-options) (random-uuid))]
    (run/call-with-child-admission!
     control-room (:parent-run opts) id
     (fn [_]
       (hire-prepared-unowned-in! control-room world-parent roster agent-ref opts prepare-world!
                                  protocol (assoc host-options :id id))))))

(defn- chain-tail
  "The last Run of the resume chain of Run `run-id` of `room` (§3.2 step 1):
   while a Run was resumed (`:run/resumed-by`), its successor."
  [room run-id]
  (loop [r (or (run/run room run-id)
               (throw (ex-info "No such Run" {:type ::run-not-found :run/id run-id})))]
    (if-let [successor (:run/resumed-by r)]
      (recur (run/run room successor))
      r)))

(defn- resumable!
  "Refuse to resume chain tail `tail` unless it is a stopped LLM agent-task
   Run that holds a checkpoint (§3.2 step 2): live here (`::run-live`), not
   `:failed`/`:cancelled` (`::run-not-stopped`: also a completed or waiting
   Run, which released its checkpoint at that write), no checkpoint
   (`::no-checkpoint`: a legacy row, or a Run stopped before its first gap),
   or a single-use Run (`::resume-denied`). Returns `tail`."
  [tail]
  (let [id (:run/id tail)
        refuse! (fn [message type] (throw (ex-info message {:type type :run/id id
                                                            :run/status (:run/status tail)})))
        record (checkpoint/run-record tail)]
    (cond
      (run/live? id) (refuse! "The Run is live in this process: nothing to resume" ::run-live)
      (not (#{:failed :cancelled} (:run/status tail)))
      (refuse! "Only a failed or cancelled Run is resumed" ::run-not-stopped)
      (nil? record) (refuse! "The Run holds no checkpoint to resume from" ::no-checkpoint)
      (not (and (= :agent-task (:run/kind tail)) (= :llm (:run/program-kind tail))))
      (refuse! "Only an LLM agent-task Run is resumed" ::resume-denied)
      (get-in record [:checkpoint/agent :agent/program :single-use?])
      (refuse! "Single-use CLI Runs require a new explicitly admitted task" ::resume-denied))
    tail))

(defn- resume-request
  "The default resources of `tail`'s successor (§3.4): what the seal of the
   nearest Run of the chain that had an allocation (`tail`, else back over
   `:run/resumes`) returned to its grant source; nil when no Run of the chain
   was allocated. Refuses `::wallet-not-sealed` while that wallet's close is
   behind (after `lifecycle/*close-await-ms*`) and `::nothing-left` when its
   seal returned nothing. A request, not a reservation: the source may have
   spent it since."
  [room tail]
  (let [st (:store room)]
    (when (satisfies? room-store/PResourceStore st)
      (loop [r tail]
        (if (room-store/-resource-receipt st (resource/allocation-id (:run/id r)))
          (let [wallet (resource/run-wallet-id (:run/id r))]
            (when-not (or (lifecycle/wallet-seal room wallet)
                          (= :sealed (:state (lifecycle/await-closed! room wallet lifecycle/*close-await-ms*))))
              (throw (ex-info "The stopped Run's wallet is not sealed yet"
                              {:type ::wallet-not-sealed :run/id (:run/id tail) :wallet wallet})))
            (or (not-empty (:resources (room-store/-resource-receipt st (seal/return-id wallet))))
                (throw (ex-info "The stopped Run's wallet returned nothing at its seal"
                                {:type ::nothing-left :run/id (:run/id tail) :wallet wallet}))))
          (when-let [predecessor (:run/resumes r)]
            (recur (run/run room predecessor))))))))

(defn resume!
  "Continue a stopped Run from its checkpoint (`dvergr.agent.checkpoint`) as
   a new Run, its successor. Host only. Follows the resume chain from Run
   `run-id` of `control-room` to its last Run and resumes that one: a
   `:failed` or `:cancelled` LLM agent-task Run holding a checkpoint. Its
   successor forks `world-parent` at the checkpoint's bases, starts with the
   checkpoint's conversation and counts its model steps on from it; it keeps
   the predecessor's structural parent, settlement policy, role and the
   limits its original hire set (`:limits`: the step bound counts the whole
   chain's steps, the dollar bound applies to each Run as for any hire).

   Nothing is written before the checks: the chain tail, the checkpoint
   (loaded and validated), the funding, and every base, read-only on the
   durable stores (`checkpoint/preflight!`). Then the one hire path admits
   the successor by the claim: one transaction that admits it and moves the
   checkpoint from the predecessor onto it (`:run/resumed-by`, set once). A
   Run is resumed at most once; a refused claim changes nothing. A successor
   that fails after its claim holds the checkpoint and is resumed in turn.

   Funding (§3.4): the predecessor's wallet sealed at its end, returning what
   was left to its grant source; the successor is an ordinary allocation from
   that source (its parent Run's wallet, or the Room root), by default asking
   for that return (`resume-request`). `:resources` replace the default.
   `:deadline-nanos` is the successor's deadline; nothing is inherited.

   The step the predecessor stopped in is redone from the checkpoint; its
   `:once` effects are the caller's to reconcile."
  ([control-room world-parent run-id] (resume! control-room world-parent run-id {}))
  ([control-room world-parent run-id {:keys [resources deadline-nanos]}]
   (host/refuse-in-body! "program/resume!" {})
   (let [tail (resumable! (chain-tail control-room run-id))
         tail-id (:run/id tail)
         st (:store control-room)
         {:keys [record messages]}
         (or (when (satisfies? room-store/PRunCheckpointStore st)
               (room-store/-load-run-checkpoint st (room-store/conversation-id control-room) tail-id))
             (throw (ex-info "The Run holds no checkpoint to resume from"
                             {:type ::no-checkpoint :run/id tail-id})))
         resources (or resources (resume-request control-room tail))
         _ (checkpoint/preflight! control-room world-parent record)
         agent (:checkpoint/agent record)]
     (hire-prepared-in!
      control-room world-parent
      (assoc-in (roster/make-roster) [:roster/agents (:agent/id agent)] agent)
      (:agent/id agent)
      (cond-> {:task (:checkpoint/task record) :from :resume
               :settlement (:run/settlement-policy tail :automatic)}
        (:run/parent tail) (assoc :parent-run (:run/parent tail))
        (:run/role tail) (assoc :role (:run/role tail))
        ;; the limits the original hire set bind the whole chain
        (seq (:checkpoint/limits record)) (assoc :limits (:checkpoint/limits record))
        (seq resources) (assoc :resources resources))
      nil nil
      (cond-> {:resume {:from tail-id :checkpoint (:checkpoint/id record)
                        :step (:checkpoint/step record) :messages messages}
               :bases (:checkpoint/bases record)}
        deadline-nanos (assoc :deadline-nanos deadline-nanos))))))

(defn hire-in!
  "Start one AgentDef execution with separate control and work parents.

   `control-room` owns durable Run/message facts. `world-parent` is the
   immediate Spindel/Yggdrasil world that the child forks and later settles
   into. They are identical for a top-level hire and intentionally differ for
   recursive hires inside an already-isolated Run world.

   `agent-ref` is a keyword id or versioned ref resolved against immutable
   `roster`. Options:

   - `:task`       portable task value (required)
   - `:from`       triggering actor, default `:repl`
   - `:parent-run` explicit structural parent Run UUID
   - `:settlement` `:automatic` (default), `:review`, `:discard`, or host-owned `:deferred`
   - `:resources`  positive conserved vector split from the parent Run/Room
   - `:limits`     restrictive LLM `:max-model-steps` / `:budget-dollars`, and
                   `:required-outputs` (files a turn must not end without)
   Built-in program kinds are deterministic `:scripted` / `:echo`, pinned
   `:sci` source entrypoints and the bounded `:llm` model/tool loop. (No simulation or replay
   interpreter exists; one would implement the same boundary.)"
  ([control-room world-parent roster agent-ref opts]
   (hire-in! control-room world-parent roster agent-ref opts {}))
  ([control-room world-parent roster agent-ref opts host-options]
   (when-let [unknown (seq (remove (conj (set delegation/host-option-keys) :checkpoints :attempt-allowance)
                                   (keys host-options)))]
     (throw (ex-info "Unknown host hiring capabilities" {:unknown (set unknown)})))
   (hire-prepared-in! control-room world-parent roster agent-ref opts nil nil host-options)))

(defn hire!
  "Start a top-level AgentDef execution in `room` and return an opaque
   RunHandle. Recursive runtimes use `hire-in!` so durable control facts remain
   in the root Room while the child world forks its immediate parent."
  [room roster agent-ref opts]
  (hire-in! room room roster agent-ref opts))

(defn observe
  "Read the durable Run projection for `handle` or UUID."
  [room handle-or-id]
  (run/run room (if (uuid? handle-or-id) handle-or-id (run-id handle-or-id))))

(defn cancel!
  "Request room-scoped cancellation. A handle carries its Room capability;
   cancelling an arbitrary UUID requires the explicit Room arity."
  ([handle]
   (when (uuid? handle)
     (throw (ex-info "Cancelling a Run UUID requires an explicit Room"
                     {:type ::room-required :run/id handle})))
   (ensure-owner-world! handle)
   (run/cancel-room-run! (:run/room handle) (run-id handle)))
  ([room handle-or-id]
   (when-not (uuid? handle-or-id)
     (ensure-owner-world! handle-or-id))
   (run/cancel-room-run! (:id room)
                         (if (uuid? handle-or-id)
                           handle-or-id
                           (run-id handle-or-id)))))
