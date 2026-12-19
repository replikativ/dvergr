(ns dvergr.agent.experiment.funding
  "What an experiment's cells are granted, and the experiment's wallet.

   Every model call a cell makes is paid from a grant: the cell's Run gets a
   wallet of its own (`evaluation/evaluate` `:grant`), every dispatch
   reserves a bound of its cost from it before it starts and settles what
   the provider reports (`dvergr.resource.dispatch`), and a call the wallet
   does not cover is refused before egress: the cell's budget verdict. A
   grant is a hard ceiling. Nothing is pooled across cells, and a cell
   exceeds its grant only by an overdraft its host gave it: a limit on what
   its wallet may draw from the experiment's (`resource/allocate-run!`
   `:overdraft`).

   The experiment's wallet is its job Run's (`open!`): it holds the cells'
   grants, their overdraft limits and the judge's line, and every cell's
   Run is the job Run's child. Subscription models are reserved and settled
   at their list price (`:list-price?`), so a Claude Code or Codex
   candidate's spend is notional money, bounded and accounted as any other.

   A grant is sized to the work (`cell-grant`): what the candidate or the
   environment names as its budget, else its bound on model calls times one
   worst-case call at its model's prices, at least `floor-microdollars`."
  (:require [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.store :as store])
  (:import [java.util UUID]))

(def nominal-request-bytes
  "The request size a derived grant counts one worst-case model call at: 40
   KB of request, the model's context after a few tool results."
  40000)

(def floor-microdollars
  "The least a derived cell grant is: $2."
  2000000M)

(def ^:private default-output-tokens
  "The output limit a request carries when neither its program nor its
   model's registry entry names one (the providers' own default)."
  8192)

(defn- microdollars [dollars]
  (.setScale (* (bigdec dollars) 1000000M) 0 java.math.RoundingMode/CEILING))

(defn dollars
  "`microdollars` as dollars (a double, for display)."
  [microdollars]
  (double (/ (bigdec microdollars) 1000000M)))

(defn models
  "The models a Run of `agent` calls on its own account, as its definition
   names them, aliases resolved: an LLM program's model policy, a SCI
   program's declared models. nil when it names none (an LLM AgentDef
   without a model policy runs its provider's default)."
  [agent]
  (case (get-in agent [:agent/program :kind])
    :llm (when-let [model (get-in agent [:agent/model-policy :model])]
           [(registry/resolve-alias model)])
    :sci (some->> (roster/granted-models agent) (mapv registry/resolve-alias))
    nil))

(defn needs-grant?
  "Does a Run of `agent` call providers that cost: a paid candidate
   (`roster/paid?`) unless every model it names is a fake model
   (`dvergr.model.fake`: free, and it dispatches nothing)? A candidate that
   names no model counts: what it would run is not known here."
  [agent]
  (boolean
   (and (roster/paid? agent)
        (let [ms (models agent)]
          (not (and (seq ms) (every? #(:fake? (registry/get-model %)) ms)))))))

(defn worst-case-call
  "A bound, in microdollars, of one model call of `model-id` with a request
   of `nominal-request-bytes` and output limit `output-limit` (default: what
   a request to its provider carries), at the prices it is reserved at: a
   subscription model's list price. 0M for a model the registry does not
   price."
  ([model-id] (worst-case-call model-id nil))
  ([model-id output-limit]
   (let [m (registry/get-model model-id)]
     (or (when m
           (binding [resource/*model-scope* {:list-price? true}]
             (dispatch/dispatch-bound
              (dispatch/charged-model-def m) {:messages []} nominal-request-bytes
              (or output-limit
                  ;; Anthropic's API takes the request's own default; the
                  ;; others the model's limit
                  (when-not (= :anthropic (:provider m)) (:max-output m))
                  default-output-tokens)
              {:provider (:provider m)})))
         0M))))

(defn cell-grant
  "What a cell of `agent` in EnvironmentDef `definition` is granted: nil for
   a candidate that needs none (`needs-grant?`) or an environment whose
   world names microdollars of its own (`:resources`), else `{:microdollars n
   :basis b}`. `:explicit`: the least of the budget its program names
   (`:budget-dollars`) and the environment's limit. `:derived` (neither
   names one): its bound on model calls (`program/model-call-bound`,
   `:calls`) times one worst-case call of its dearest model
   (`worst-case-call` at its program's `:max-output-tokens`,
   `:call-microdollars`), at least `floor-microdollars`."
  [agent definition]
  (when (and (needs-grant? agent)
             ;; an environment that names microdollars funds its cell itself
             (not (contains? (get-in definition [:environment/world :resources]) resource/microdollars)))
    (let [limits (:environment/limits definition)
          explicit (seq (remove nil? [(get-in agent [:agent/program :budget-dollars])
                                      (:budget-dollars limits)]))]
      (if explicit
        {:microdollars (microdollars (apply min explicit)) :basis :explicit}
        (let [ms (or (models agent)
                     ;; no model policy: the provider default it would run
                     (do (providers/ensure-initialized!)
                         (some-> (providers/default-spec) :model registry/resolve-alias vector)))
              calls (or (program/model-call-bound agent (select-keys limits [:max-model-steps])) 1)
              call (reduce max 0M (map #(worst-case-call % (get-in agent [:agent/program :max-output-tokens])) ms))]
          {:microdollars (max floor-microdollars (* calls call))
           :basis :derived :calls calls :call-microdollars call})))))

(defn plan
  "The funding of ExperimentDef `experiment` over `team`, computed before
   anything starts:
     :cells  `{[candidate-id environment-content-id] {:grant microdollars
             :overdraft microdollars? :basis b …}}` for the cells that need
             a grant (`cell-grant`)
     :judge-per-cell  microdollars the judge of one cell may reserve from
             the experiment's wallet
     :lines  `{:grants n :overdraft n :judge n}`: the cells' grants and
             overdraft limits over every repetition, and the judge's line
             over every cell
     :total  their sum, in microdollars: what the experiment may cost at
             most
   Options: `:overdraft-dollars`, the overdraft every granted cell may draw
   from the experiment's wallet (none by default: nothing exceeds a grant);
   `:judge`, the model calls an evaluator makes when it observes a cell,
   reserved from the experiment's wallet: `{:model id :requests n
   :max-output-tokens n}` (that many worst-case calls a cell; a fake judge
   costs nothing) or `{:dollars-per-cell n}`; `:max-total-dollars`: a plan
   above it throws `::over-total` and nothing starts."
  [team experiment {:keys [overdraft-dollars judge max-total-dollars]}]
  (let [overdraft (some-> overdraft-dollars microdollars)
        repetitions (:experiment/repetitions experiment 1)
        judge-per-cell (cond
                         (:dollars-per-cell judge) (microdollars (:dollars-per-cell judge))
                         (:model judge)
                         (let [model (registry/resolve-alias (:model judge))]
                           (if (:fake? (registry/get-model model))
                             0M
                             (* (:requests judge 1) (worst-case-call model (:max-output-tokens judge)))))
                         :else 0M)
        cell-count (* repetitions
                      (count (:experiment/candidates experiment))
                      (count (get-in experiment [:experiment/dataset :dataset/environments])))
        cells (into {}
                    (for [candidate (:experiment/candidates experiment)
                          definition (get-in experiment [:experiment/dataset :dataset/environments])
                          :let [agent (roster/agent team (:candidate/agent candidate))
                                {:keys [microdollars] :as grant} (when agent (cell-grant agent definition))]
                          :when grant]
                      [[(:candidate/id candidate) (:environment/content-id definition)]
                       (cond-> (assoc (dissoc grant :microdollars) :grant microdollars)
                         (and overdraft (pos? overdraft)) (assoc :overdraft overdraft))]))
        sum (fn [k] (* repetitions (reduce + 0M (keep k (vals cells)))))
        lines {:grants (sum :grant) :overdraft (sum :overdraft)
               :judge (* cell-count judge-per-cell)}
        total (reduce + 0M (vals lines))]
    (when (and max-total-dollars (> total (microdollars max-total-dollars)))
      (throw (ex-info (str "The experiment may cost up to $" (dollars total)
                           ", above its :max-total-dollars $" (double max-total-dollars))
                      {:type ::over-total :total-dollars (dollars total)
                       :max-total-dollars max-total-dollars
                       :lines (update-vals lines dollars)})))
    {:cells cells :lines lines :total total :repetitions repetitions
     :judge-per-cell judge-per-cell :cell-count cell-count}))

(defn summary
  "`plan` for a status or a log: dollars, and how the cells' grants were
   sized."
  [{:keys [cells lines total repetitions cell-count]}]
  {:total-dollars (dollars total)
   :grants-dollars (dollars (:grants lines))
   :overdraft-dollars (dollars (:overdraft lines))
   :judge-dollars (dollars (:judge lines))
   :cells cell-count
   :cell-grants (->> (vals cells)
                     (map (fn [{:keys [grant overdraft basis]}]
                            (cond-> {:dollars (dollars grant) :basis basis}
                              overdraft (assoc :overdraft-dollars (dollars overdraft)))))
                     frequencies
                     (mapv (fn [[grant n]] (assoc grant :cells (* (or repetitions 1) n)))))})

(defn cell-funding
  "What `evaluation/evaluate` takes for the cell `[candidate-id
   environment-content-id]` of `plan`: `{:grant {microUSD n} :overdraft n?}`,
   or nil for a cell that is granted nothing."
  [plan cell]
  (when-let [{:keys [grant overdraft]} (get-in plan [:cells cell])]
    (cond-> {:grant {resource/microdollars grant}}
      overdraft (assoc :overdraft overdraft))))

(defn total-of
  "What the cells `cells` (`[candidate-id environment-content-id]`, one per
   cell to run, repetitions repeated) of `plan` and its judge's line need in
   the experiment's wallet, in microdollars."
  [plan cells]
  (+ (reduce + 0M (mapcat (juxt :grant #(:overdraft % 0M)) (keep #(get-in plan [:cells %]) cells)))
     (* (count cells) (:judge-per-cell plan 0M))))

(defn- mint-id [run-id] (UUID/nameUUIDFromBytes (.getBytes (pr-str [:dvergr/experiment-funding run-id]) "UTF-8")))

(defn- ledger! [room]
  (let [st (evidence/store-of room)]
    (when-not (satisfies? store/PResourceStore st)
      (throw (ex-info "Candidates that call models that cost need a Room with a resource ledger"
                      {:type ::no-ledger :room-id (:id room)})))
    st))

(defn provision!
  "HOST: mint `microdollars` into `room`'s root wallet under the stable id
   `id` (a replay mints once): the host's authorization of what a grant made
   from the root may cost at most (`evaluation/evaluate` `:grant` without a
   parent Run). What the grant does not spend returns to the root. A Room
   without a ledger funds nothing (`::no-ledger`)."
  ([room microdollars] (provision! room microdollars (UUID/randomUUID)))
  ([room microdollars id]
   (when (pos? microdollars)
     (ledger! room)
     (resource/mint! room {:id id :resources {resource/microdollars microdollars}})
     {:microdollars microdollars})))

(defn open!
  "HOST: make job Run `run-id` of control Room `room` the wallet of work
   that needs `microdollars` (an experiment's cells, a workflow's attempts):
   mint that much into the Room's root (the host's authorization of the
   total, one mint per job Run) and allocate it to the Run, money-governed
   and at list prices (`resource/allocate-run!`). What the job does not
   spend returns to the root when its wallet closes (`close!`). Idempotent
   per Run. Nothing when it needs nothing. A Room without a ledger funds
   nothing (`::no-ledger`)."
  [room run-id microdollars]
  (when (pos? microdollars)
    (provision! room microdollars (mint-id run-id))
    (resource/allocate-run! room run-id nil {resource/microdollars microdollars}
                            {:money-governed? true :list-price? true})
    {:run run-id :microdollars microdollars}))

(defn close!
  "HOST: the experiment's job Run `run-id` ended: its wallet closes and what
   is left returns to the Room's root (`lifecycle/close-wallet!`; a Run that
   was never given one has none)."
  [room run-id]
  (when (and (satisfies? store/PResourceStore (evidence/store-of room))
             (store/-resource-receipt (evidence/store-of room) (resource/allocation-id run-id)))
    (lifecycle/close-wallet! room (resource/run-wallet-id run-id))))
