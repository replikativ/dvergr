(ns dvergr.sandbox.model-grant
  "The model grant of a SCI program's Run, as the Run builds it and its
   sandbox applies it.

   A `:sci` program that declares `:models` may call those models from its
   own code (`llm/call`, `llm/summarize`, `vision/describe`,
   `vision/extract`). Its Run carries the grant in its ceiling
   (`:model-grant`, `dvergr.agent.program`), beside `:provider-effects?
   false`, which stays: the grant opens the Run's own calls to the granted
   models and nothing else. A grant is a host value:

     :models   the granted models, each alias resolved to its registry id
               when the Run started
     :scope    the charge scope the Run's program executes in
               (`resource/*spend-wallet*`, bound around it): a call made
               outside it is refused, so a function a session kept carries
               the grant to no other Run
     :cancel?  the Run's cancellation check, which each call takes (R8)
     :room-id  the id of the room the Run works in, which each call names
               (`:room-id`), as an LLM Run's model calls do: `fake/replay`
               plays the script installed in that room
     :account  an atom of what the calls did: `:calls`, how many were made;
               `:in-flight`, how many have not returned; `:budget-stopped?`
               once a call was refused because the budget was exhausted;
               `:closed?` once the program has ended (`close!`), after
               which the grant admits no call

   Host-side only: none of this is injected into SCI."
  (:require [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]))

(defn grant
  "The grant of Run `run-id` for `models` (registry ids), cancelled by
   `cancel?`, working in the room `room-id` (its id as a string, or nil)."
  ([run-id models cancel?] (grant run-id models cancel? nil))
  ([run-id models cancel? room-id]
   (cond-> {:models (set models)
            :scope [:sci-program run-id]
            :cancel? cancel?
            :account (atom {:calls 0 :in-flight 0})}
     room-id (assoc :room-id room-id))))

(defn spending
  "The `resource/*spend-wallet*` value the granted Run's program executes
   under: its calls are charged to `payer` (the Run's spend wallet, or nil to
   only record) in the grant's charge scope, each debit by its ordinal."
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

(defn close!
  "The granted Run's program has ended: the grant admits no further call (a
   thread the program left behind makes none)."
  [grant]
  (swap! (:account grant) assoc :closed? true)
  nil)

(defn budget-stop!
  "A call was refused because the Run's budget was exhausted: the Run stops
   (`budget-stopped?`), whatever its program does with the refusal."
  [grant]
  (swap! (:account grant) assoc :budget-stopped? true)
  nil)

(defn budget-stopped? [grant]
  (boolean (:budget-stopped? @(:account grant))))

(defn calls
  "How many model calls the granted Run's program made."
  [grant]
  (:calls @(:account grant)))

(defn in-flight?
  "Has a call not returned (its usage is then not fully reported)?"
  [grant]
  (pos? (:in-flight @(:account grant))))

(defn counted
  "`(f)` as one model call of the grant: counted when it starts, in flight
   until it returned and its usage was accounted. A call that threw stays in
   flight: what it used is not known."
  [grant f]
  (swap! (:account grant) #(-> % (update :calls inc) (update :in-flight inc)))
  (let [result (f)]
    (swap! (:account grant) update :in-flight dec)
    result))
