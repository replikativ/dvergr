(ns dvergr.sandbox.model-grant
  "The model grant of a SCI program's Run, as the Run builds it and its
   sandbox applies it.

   A `:sci` program that declares `:models` may call those models from its
   own code (`llm/call`, `llm/summarize`, `vision/describe`,
   `vision/extract`). Its Run carries the grant in its ceiling
   (`:model-grant`, `dvergr.agent.program`), beside `:provider-effects?
   false`, which stays: the grant opens the Run's own calls to the granted
   models and nothing else. A grant is a host value:

     :models    the granted models, each alias resolved to its registry id
                when the Run started
     :scope     the charge scope the Run's program executes in
                (`resource/*spend-wallet*`, bound around it): a call made
                outside it is refused, so a function a session kept carries
                the grant to no other Run
     :cancel?   the Run's cancellation check, which each call takes (R8)
     :room-id   the id of the room the Run works in, which each call names
                (`:room-id`), as an LLM Run's model calls do: `fake/replay`
                plays the script installed in that room
     :max-calls how many model calls the Run may make (the program's
                `:max-model-calls`); nil: unbounded (a host's own grant)
     :provider-policy  the Claude Code execution policy the Run's inputs
                record, which a call to a Claude Code model is held to
     :account   an atom of what the calls did:
                `:calls`      how many reached the provider path
                `:in-flight?` a call is being made: the grant admits one
                              at a time
                `:stop`       the limit a refused call hit
                              (`:budget-dollars`, `:max-model-calls`): the
                              Run stops, a verdict
                `:fault`      why a call failed on the way to the model:
                              the Run ends as a fault
                `:usage-unknown?` a call ended without a usage report
                `:closed?`    the program has ended (`close!`): the grant
                              admits no call

   A call goes through `model!` (is it this Run's program, and a granted
   model?) and then `call!` (one at a time; within the call bound and the
   budget?). Refusals by the grant itself (`::outside-run`,
   `::model-not-granted`, `::call-in-flight`) are the program's own
   mistakes: it may handle them, and they stop nothing.

   Host-side only: none of this is injected into SCI."
  (:require [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]))

(def max-output-tokens
  "The most output tokens one call of a granted program may ask for
   (`:max-tokens`): what one call can cost past the budget check is bounded
   by it. A larger request is lowered to it."
  4096)

(defn grant
  "The grant of Run `run-id` for `models` (registry ids), cancelled by
   `cancel?`, working in the room `room-id` (its id as a string, or nil).
   `opts`: `:max-calls`, `:provider-policy`."
  ([run-id models cancel?] (grant run-id models cancel? nil nil))
  ([run-id models cancel? room-id] (grant run-id models cancel? room-id nil))
  ([run-id models cancel? room-id {:keys [max-calls provider-policy]}]
   (cond-> {:models (set models)
            :scope [:sci-program run-id]
            :cancel? cancel?
            :account (atom {:calls 0 :in-flight? false})}
     room-id (assoc :room-id room-id)
     max-calls (assoc :max-calls max-calls)
     provider-policy (assoc :provider-policy provider-policy))))

(defn spending
  "The `resource/*spend-wallet*` value the granted Run's program executes
   under: its calls are charged in the grant's charge scope, each debit by
   its ordinal. A Run's world pays from its own wallet
   (`resource/current-payer`); `payer` (the Run's spend wallet, or nil to
   only record) is what a charge falls back to where no world with a wallet
   is selected, and the Run checks that the two are one."
  [grant payer]
  (resource/spending payer (:scope grant)))

(defn- resolved
  "The registry id `model` names, or nil when it names none."
  [model]
  (when (and (string? model) (seq model))
    (try (registry/resolve-alias model)
         (catch clojure.lang.ExceptionInfo _ nil))))

(defn model!
  "The registry id of `model`, the model a call from the granted Run's
   program names, or throws: `::outside-run` when the call is not made by
   that program while it runs (another Run holds the function, or the
   program has ended), `::model-not-granted` when
   it names no model or one outside the grant. There is no default model:
   the environment's default is not in the Run's inputs."
  [{:keys [models scope account]} model]
  (when (or (:closed? @account) (not= scope (:scope resource/*spend-wallet*)))
    (throw (ex-info "This model grant is for its own Run's program, while it runs"
                    {:type ::outside-run})))
  (let [id (resolved model)]
    (when-not (contains? models id)
      (throw (ex-info (if (some? model)
                        (str "Model " (pr-str model) " is not among the models this program declares")
                        "A model call from this program names its :model, one of the models it declares")
                      {:type ::model-not-granted
                       :model model
                       :granted (vec (sort models))})))
    id))

(defn call-opts
  "What a call to the granted model `id` takes from the grant, over whatever
   its caller asked for: the Run's cancellation check and room, and for a
   Claude Code model the explicit text mode (one bounded CLI call, the only
   one a governed Run may make) under the execution policy the Run's inputs
   record."
  [{:keys [cancel? room-id provider-policy]} id]
  (let [cli? (= :claude-code (registry/provider-of id))]
    (cond-> {:cancel? cancel?}
      room-id (assoc :room-id room-id)
      cli? (assoc :execution-mode :text)
      (and cli? provider-policy) (assoc :expected-provider-policy provider-policy))))

(defn bounded-max-tokens
  "The `:max-tokens` a granted program's call may ask for: `requested`, at
   most `max-output-tokens`; nil stays nil (the call's default). Throws
   `::invalid-max-tokens` unless it is a positive integer."
  [requested]
  (cond
    (nil? requested) nil
    (pos-int? requested) (min requested max-output-tokens)
    :else (throw (ex-info "A model call's :max-tokens is a positive integer"
                          {:type ::invalid-max-tokens :max-tokens requested}))))

(defn close!
  "The granted Run's program has ended: the grant admits no further call (a
   thread the program left behind makes none)."
  [grant]
  (swap! (:account grant) assoc :closed? true)
  nil)

(defn call!
  "`(f)` as the grant's one model call in flight. A call made while another
   of the grant has not returned is refused (`::call-in-flight`): the
   program's own mistake, which stops nothing. Holding the grant, in one
   step: the call that would exceed `:max-calls` is refused and stops the
   Run (`stop`: `:max-model-calls`); so is one made when `(over-budget?)`
   holds (`:budget-dollars`); else `(f)` runs. So no two calls of a grant
   pass the budget check together, whatever threads its program starts."
  [{:keys [account max-calls]} over-budget? f]
  (let [[before _] (swap-vals! account assoc :in-flight? true)]
    (when (:in-flight? before)
      (throw (ex-info "This program has a model call in flight: its grant admits one call at a time"
                      {:type ::call-in-flight})))
    (try
      (cond
        (and max-calls (>= (:calls before) max-calls))
        (do (swap! account update :stop #(or % :max-model-calls))
            (throw (ex-info "Model-call bound reached — model call refused"
                            {:type ::call-bound-reached :max-model-calls max-calls})))

        (over-budget?)
        (do (swap! account update :stop #(or % :budget-dollars))
            (throw (ex-info "Budget exceeded — model call refused" {:type :budget-exceeded})))

        :else (f))
      (finally (swap! account assoc :in-flight? false)))))

(defn provider-call!
  "The call in flight is about to enter the provider path (the model's
   provider, its transport): it counts as a model call of the Run. One
   `vision/extract` may make several."
  [grant]
  (swap! (:account grant) update :calls inc)
  nil)

(defn usage-unknown!
  "A call ended without a usage report (it threw): what the Run used is not
   fully known."
  [grant]
  (swap! (:account grant) assoc :usage-unknown? true)
  nil)

(defn fault!
  "A call failed on the way to the model (`cause`, a message): the Run ends
   as a fault (`fault`), whatever its program does with the error."
  [grant cause]
  (swap! (:account grant) update :fault #(or % (str cause)))
  nil)

(defn budget-refused!
  "The call in flight was refused before it started because the Run's
   wallet did not cover it (`dvergr.resource.dispatch/insufficient-funds?`):
   it reached no provider, so it is no model call of the Run
   (`provider-call!` counted it), and the Run stops (`stop`:
   `:budget-dollars`), whatever its program does with the refusal."
  [grant]
  (swap! (:account grant) #(-> % (update :calls dec) (update :stop (fn [s] (or s :budget-dollars)))))
  nil)

(defn fault
  "Why a call of the grant failed on the way to the model, or nil."
  [grant]
  (:fault @(:account grant)))

(defn stop
  "The limit a refused call of the grant hit (`:budget-dollars`,
   `:max-model-calls`), or nil: the Run stops, whatever its program does
   with the refusal."
  [grant]
  (:stop @(:account grant)))

(defn calls
  "How many model calls of the granted Run's program reached the provider
   path."
  [grant]
  (:calls @(:account grant)))

(defn usage-incomplete?
  "Is what the Run's calls used not fully reported: a call has not returned,
   or one ended without a usage report?"
  [grant]
  (let [{:keys [in-flight? usage-unknown?]} @(:account grant)]
    (boolean (or in-flight? usage-unknown?))))
