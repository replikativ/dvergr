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

   dvergr creates no money. An experiment's caller names, when it creates
   it, the funding source (an account of the Room's ledger: its development
   account or a pool) and the amount it grants from it; money enters a
   Room's ledger only by a top-up (`dvergr.resource/pay-in!`), which names
   who paid it in and why.

   The experiment's wallet is its job Run's (`open!`): what the cells it
   funds need is moved into it from the source in one transfer, it holds the
   cells' grants, their overdraft limits and the judge's line, every cell's
   Run is the job Run's child, and what is left returns to the source when
   it closes (`close!`). Cells the amount does not cover are unfunded: they
   do not run until a later job funds them. Subscription models are reserved and settled
   at their list price (`:list-price?`), so a Claude Code or Codex
   candidate's spend is notional money, bounded and accounted as any other.

   A grant is sized to the work (`cell-grant`): what the candidate or the
   environment names as its budget, else its bound on model calls times one
   worst-case call at its model's prices, at least `floor-microdollars`."
  (:require [clojure.string :as str]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.model.provider :as p]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.seal :as seal]
            [dvergr.room.evidence :as evidence]
            [dvergr.room.store :as store]))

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

(defn microdollars
  "`dollars` as microdollars, rounded up."
  [dollars]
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

(defn- run-models
  "The models a Run of `agent` would call: those it names (`models`), else
   the default of the provider it would run on."
  [agent]
  (or (models agent)
      ;; no model policy: the provider default it would run
      (do (providers/ensure-initialized!)
          (some-> (providers/default-spec) :model registry/resolve-alias vector))))

(defn unboundable
  "Why a Run of `agent` on a grant could not make one model call: nil, or
   `{model-id reason}` for each model it would call (`run-models`) that a
   money-governed Run cannot call, known before anything starts:
     :unknown-model       the registry does not know it
     :unpriced            neither it nor the model its tokens are worth
                          (`:list-price-of`) has a price, so no bound of a
                          call's cost can be reserved
     :unbounded-provider  its provider answers through a CLI whose call
                          dvergr cannot bound (`p/BoundedDirectChat`: the
                          Codex CLI fallback)
   A fake model costs nothing and dispatches nothing. Content without a
   bound (a remote URL, a PDF) is known only at the call, which is refused
   then (`:dvergr.resource.dispatch/unbounded-dispatch`)."
  [agent]
  (providers/ensure-initialized!)
  (not-empty
   (into (sorted-map)
         (keep (fn [id]
                 (let [m (registry/get-model id)
                       provider (some-> m :provider providers/get-provider)]
                   (cond
                     (nil? m) [id :unknown-model]
                     (:fake? m) nil
                     (and provider (p/implements-direct-chat? provider)
                          (not (p/implements-bounded-direct-chat? provider)))
                     [id :unbounded-provider]
                     (nil? (binding [resource/*model-scope* {:list-price? true}]
                             (dispatch/dispatch-bound (dispatch/charged-model-def m) {:messages []}
                                                      nominal-request-bytes
                                                      (or (:max-output m) default-output-tokens)
                                                      {:provider (:provider m)})))
                     [id :unpriced]))))
         (run-models agent))))

(defn require-boundable!
  "Throw `::unboundable`, with the reasons (`{candidate-id {model
   reason}}`), when an agent of `agents` (`{candidate-id agent}`: the
   candidates that are granted money) names a model a Run on a grant cannot
   call (`unboundable`): every call of its cells would be refused before it
   is sent, so nothing starts."
  [agents]
  (when-let [refused (not-empty (into (sorted-map)
                                      (keep (fn [[id agent]] (when-let [why (some-> agent unboundable)] [id why])))
                                      agents))]
    (throw (ex-info (str "A granted candidate names a model a Run on a grant cannot call: "
                         (str/join "; " (for [[candidate why] refused [model reason] why]
                                          (str (name candidate) " " model " ("
                                               (case reason
                                                 :unknown-model "not in the model registry"
                                                 :unpriced "no price: a call's cost cannot be bounded"
                                                 :unbounded-provider "its provider's call cannot be bounded")
                                               ")")))
                         ". Every call of such a cell would be refused before it is sent.")
                    {:type ::unboundable :candidates refused}))))

(defn cell-grant
  "What a cell of `agent` in EnvironmentDef `definition` is granted: nil for
   a candidate that needs none (`needs-grant?`) in an environment that names
   no money, else `{:microdollars n :basis b}`. `:environment`: the
   microdollars its environment's world names (`:resources`), which are the
   cell's grant whatever its candidate (its Run is allocated them, a hard
   ceiling as any grant: `evaluation/evaluate`). `:explicit`: the least of
   the budget its program names (`:budget-dollars`) and the environment's
   limit. `:derived` (neither names one): its bound on model calls
   (`program/model-call-bound`, `:calls`) times one worst-case call of its
   dearest model (`worst-case-call` at its program's `:max-output-tokens`,
   `:call-microdollars`), at least `floor-microdollars`."
  [agent definition]
  (let [own (get-in definition [:environment/world :resources resource/microdollars])]
    (cond
      ;; an environment that names microdollars funds its cell itself: that
      ;; money is part of what the experiment may cost
      (and (number? own) (pos? own)) {:microdollars (bigdec own) :basis :environment}
      (some? own) nil
      (needs-grant? agent)
      (let [limits (:environment/limits definition)
            explicit (seq (remove nil? [(get-in agent [:agent/program :budget-dollars])
                                        (:budget-dollars limits)]))]
        (if explicit
          {:microdollars (microdollars (apply min explicit)) :basis :explicit}
          (let [ms (run-models agent)
                calls (or (program/model-call-bound agent (select-keys limits [:max-model-steps])) 1)
                call (reduce max 0M (map #(worst-case-call % (get-in agent [:agent/program :max-output-tokens])) ms))]
            {:microdollars (max floor-microdollars (* calls call))
             :basis :derived :calls calls :call-microdollars call}))))))

(defn environment-plan
  "The part of `plan` an experiment has without a host's funding: the cells
   whose environment names money (`cell-grant` `:environment`) for a
   candidate that calls providers that cost (`needs-grant?`). nil when there
   is none. Such cells are paid work too: `experiment/run` without
   `:funding` and without a job that holds their money refuses them
   (`require-source!`)."
  [team experiment]
  (let [cells (into {}
                    (for [candidate (:experiment/candidates experiment)
                          definition (get-in experiment [:experiment/dataset :dataset/environments])
                          :let [agent (roster/agent team (:candidate/agent candidate))
                                grant (when (and agent (needs-grant? agent)) (cell-grant agent definition))]
                          :when (= :environment (:basis grant))]
                      [[(:candidate/id candidate) (:environment/content-id definition)]
                       {:grant (:microdollars grant) :basis :environment}]))]
    (when (seq cells)
      {:cells cells
       :total (* (:experiment/repetitions experiment 1) (reduce + 0M (map :grant (vals cells))))})))

(defn plan
  "The funding of ExperimentDef `experiment` over `team`, computed before
   anything starts:
     :cells  `{[candidate-id environment-content-id] {:grant microdollars
             :overdraft microdollars? :basis b …}}` for the cells that are
             granted money (`cell-grant`: a grant sized here, or the money
             their environment names)
     :judge-per-cell  microdollars the judge of one cell may reserve from
             the experiment's wallet
     :lines  `{:grants n :overdraft n :judge n}`: the cells' grants and
             overdraft limits over every repetition, and the judge's line
             over every cell
     :total  their sum, in microdollars: what the experiment may cost at
             most, and what dvergr proposes its caller grants it
     :source :amount  where its money comes from and how much of it the
             experiment may take, when the caller named them (`open!`)
   Options: `:source`, the funding source, an account of the Room's ledger
   (`resource/source-wallet`: `:development` or a pool), and
   `:amount-dollars`, what the caller grants the experiment from it: with
   less than `:total`, the cells it does not cover are unfunded and do not
   run (`open!`), and a plan that grants money and names neither starts
   nothing (`require-source!`); `:overdraft-dollars`, the overdraft every granted cell may draw
   from the experiment's wallet (none by default: nothing exceeds a grant);
   `:judge`, the model calls an evaluator makes when it observes a cell,
   reserved from the experiment's wallet: `{:model id :requests n
   :max-output-tokens n}` (that many worst-case calls a cell; a fake judge
   costs nothing) or `{:dollars-per-cell n}`; `:max-total-dollars`: a plan
   above it throws `::over-total` and nothing starts. A candidate that is
   granted money and names a model no granted Run can call (`unboundable`:
   unpriced, or behind a provider whose call cannot be bounded) throws
   `::unboundable` with the reasons: its cells would fail at their first
   call."
  [team experiment {:keys [overdraft-dollars judge max-total-dollars source amount-dollars]}]
  (when-not (or (nil? amount-dollars) (and (number? amount-dollars) (pos? amount-dollars)))
    (throw (ex-info "An experiment's :amount-dollars is a positive amount"
                    {:type ::invalid-amount :amount-dollars amount-dollars})))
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
        ;; candidates whose every call would be refused: said before
        ;; anything starts, not as a fault of each cell
        _ (require-boundable!
           (into {} (for [candidate (:experiment/candidates experiment)
                          :let [agent (roster/agent team (:candidate/agent candidate))]
                          :when (and agent (needs-grant? agent)
                                     (some #(= (:candidate/id candidate) (first %)) (keys cells)))]
                      [(:candidate/id candidate) agent])))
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
    (cond-> {:cells cells :lines lines :total total :repetitions repetitions
             :judge-per-cell judge-per-cell :cell-count cell-count}
      (some? source) (assoc :source source)
      amount-dollars (assoc :amount (microdollars amount-dollars)))))

(defn summary
  "`plan` for a status or a log: dollars, and how the cells' grants were
   sized."
  [{:keys [cells lines total repetitions cell-count source amount]}]
  (cond-> {:total-dollars (dollars total)
           :grants-dollars (dollars (:grants lines))
           :overdraft-dollars (dollars (:overdraft lines))
           :judge-dollars (dollars (:judge lines))
           :cells cell-count
           :cell-grants (->> (vals cells)
                             (map (fn [{:keys [grant overdraft basis]}]
                                    (cond-> {:dollars (dollars grant) :basis basis}
                                      overdraft (assoc :overdraft-dollars (dollars overdraft)))))
                             frequencies
                             (mapv (fn [[grant n]] (assoc grant :cells (* (or repetitions 1) n)))))}
    ;; where the money comes from and how much of it the caller granted
    (some? source) (assoc :source (if (keyword? source) (name source) (str source)))
    amount (assoc :amount-dollars (dollars amount))))

(defn cell-funding
  "What `evaluation/evaluate` takes for the cell `[candidate-id
   environment-content-id]` of `plan`: `{:grant {microUSD n} :overdraft n?}`,
   or nil for a cell that is granted nothing. A cell whose environment names
   its money (`:basis :environment`) takes no `:grant` beside it: its Run is
   allocated the environment's. With a judge's line (`:judge-per-cell`)
   every cell also takes `:judge-grant`, what its observation may spend."
  [plan cell]
  (let [{:keys [grant overdraft basis]} (get-in plan [:cells cell])
        judge (:judge-per-cell plan)]
    (not-empty
     (cond-> {}
       (and grant (not= :environment basis)) (assoc :grant {resource/microdollars grant})
       overdraft (assoc :overdraft overdraft)
       ;; the judge's line of one cell: its observation's own grant
       (and judge (pos? judge)) (assoc :judge-grant judge)))))

(defn total-of
  "What the cells `cells` (`[candidate-id environment-content-id]`, one per
   cell to run, repetitions repeated) of `plan` and its judge's line need in
   the experiment's wallet, in microdollars."
  [plan cells]
  (+ (reduce + 0M (mapcat (juxt :grant #(:overdraft % 0M)) (keep #(get-in plan [:cells %]) cells)))
     (* (count cells) (:judge-per-cell plan 0M))))

(defn- ledger! [room]
  (let [st (evidence/store-of room)]
    (when-not (satisfies? store/PResourceStore st)
      (throw (ex-info "Candidates that call models that cost need a Room with a resource ledger"
                      {:type ::no-ledger :room-id (:id room)})))
    st))

(defn require-source!
  "Throw `::no-source` when `plan` grants money (its `:total` is positive)
   and names no funding source or no amount: dvergr creates no money, so
   work that costs names where its money comes from and how much of it it
   may take, before anything starts. Returns `plan`."
  [{:keys [total source amount] :as plan}]
  (when (and plan (pos? (or total 0M)) (not (and (some? source) (some? amount))))
    (throw (ex-info (str "The experiment's cells are granted up to $" (dollars total)
                         " and it names no " (if (some? source) "amount" "funding source")
                         ": name :source (:development, the Room's development account, or a pool of its"
                         " ledger) and :amount-dollars. Money enters a Room's ledger only by a top-up"
                         " (dvergr.resource/pay-in!, the wallet_topup op).")
                    {:type ::no-source :total-dollars (dollars total)
                     :source source :amount-dollars (some-> amount dollars)})))
  plan)

(defn- cell-need
  "What one cell `[candidate-id environment-content-id]` of `plan` needs in
   the experiment's wallet: its grant, its overdraft limit and the judge's
   line of one cell (0M for a cell that is granted nothing and not judged)."
  [plan cell]
  (let [{:keys [grant overdraft]} (get-in plan [:cells cell])]
    (+ (or grant 0M) (or overdraft 0M) (:judge-per-cell plan 0M))))

(defn fund
  "Which of `cells` (`[candidate-id environment-content-id]`, one per cell
   to run, in the order they run) `available` microdollars fund: each cell
   in turn whose need what is left covers (`cell-need`). `{:funded #{index}
   :unfunded [index …] :microdollars (the funded cells' needs)
   :short-microdollars (the unfunded cells' needs)}`, indexes into `cells`. A
   cell that needs nothing is funded."
  [plan cells available]
  (reduce (fn [{:keys [microdollars] :as out} [i cell]]
            (let [need (cell-need plan cell)]
              (if (<= (+ microdollars need) available)
                (-> out (update :funded conj i) (update :microdollars + need))
                (-> out (update :unfunded conj i) (update :short-microdollars + need)))))
          {:funded #{} :unfunded [] :microdollars 0M :short-microdollars 0M}
          (map-indexed vector cells)))

(defn open!
  "HOST: fund the cells `cells` of `plan` (as `fund` takes them) from the
   plan's funding source, in `room`'s ledger (`resource/source-wallet`).
   The source's money is what its caller put there: dvergr mints none.
   Cells are funded in order while the plan's `:amount` and what the source
   holds cover them (`fund`); the others are unfunded: they do not run, and
   a later job runs them once the source holds enough.

   With job Run `run-id`, that Run becomes the experiment's wallet: what the
   funded cells need is moved from the source into it in the Run's one
   allocation (`resource/allocate-run!` `:from`, money-governed and at list
   prices; a replay moves nothing more), and what the job does not spend
   returns to the source when its wallet closes (`close!`). Without one
   (`run-id` nil) nothing is moved: the cells' grants are split from the
   Room's development account, the only source such work can name.

   Returns `fund`'s result with `:source` (the wallet uuid), `:available`
   (what the amount and the source covered) and, with a job Run, `:run`.
   Nothing (nil) when the cells need nothing. A plan that names no source or
   amount is refused (`require-source!`), as is a Room without a ledger
   (`::no-ledger`). With `{:all? true}` (work whose parts cannot run later:
   a workflow's attempts) nothing is moved unless every cell is funded
   (`::short`)."
  ([room run-id plan cells] (open! room run-id plan cells nil))
  ([room run-id plan cells {:keys [all?]}]
   (when (pos? (total-of plan cells))
     (require-source! (assoc plan :total (total-of plan cells)))
     (ledger! room)
     (let [source (resource/source-wallet room (:source plan))
           _ (when (and (nil? run-id) (not= source (resource/development-account room)))
               (throw (ex-info "Without a job Run the cells' grants are split from the Room's development account"
                               {:type ::source-needs-job :source source})))
           receipt (when run-id
                     (store/-resource-receipt (evidence/store-of room) (resource/allocation-id run-id)))
          ;; a replay: what its allocation moved funds the same cells
           available (if receipt
                       (get (:resources receipt) resource/microdollars 0M)
                       (min (:amount plan) (resource/account-microdollars room source)))
           {:keys [microdollars] :as funded} (fund plan cells available)]
       (when (and all? (seq (:unfunded funded)))
         (throw (ex-info (str "The work needs $" (dollars (total-of plan cells)) " and its funding covers $"
                              (dollars available) " (the amount named, and what the source holds): nothing starts."
                              " Top up the source (wallet_topup) or name a larger amount.")
                         {:type ::short :needed-dollars (dollars (total-of plan cells))
                          :available-dollars (dollars available) :source source})))
       (when (and run-id (pos? microdollars))
         (resource/allocate-run! room run-id nil {resource/microdollars microdollars}
                                 {:money-governed? true :list-price? true :from source}))
       (cond-> (assoc funded :source source :available available)
         run-id (assoc :run run-id))))))

(def ^:dynamic *close-await-ms*
  "How long `close!` waits for the experiment's wallet to return what is
   left to its source."
  30000)

(defn close!
  "HOST: the experiment's job Run `run-id` ended: its wallet closes and what
   is left returns to its funding source (`lifecycle/close-wallet!`), which
   this waits for (`*close-await-ms*`), so a job that starts next finds it
   there. `{:state :sealed|:pending :granted n :returned n}` in
   microdollars, or nil for a Run that was never given a wallet."
  [room run-id]
  (let [st (evidence/store-of room)]
    (when-let [receipt (and (satisfies? store/PResourceStore st)
                            (store/-resource-receipt st (resource/allocation-id run-id)))]
      (let [wallet (resource/run-wallet-id run-id)
            _ (lifecycle/close-wallet! room wallet)
            {:keys [state]} (lifecycle/await-closed! room wallet *close-await-ms*)]
        {:state state
         :granted (get (:resources receipt) resource/microdollars 0M)
         :returned (get (:resources (store/-resource-receipt st (seal/return-id wallet))) resource/microdollars 0M)}))))
