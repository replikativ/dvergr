(ns dvergr.agent.evaluators
  "The trusted Evaluators and WorldSetups this host offers by reference.

   An EnvironmentDef names its verifier (and world setup) by portable ref;
   the capability that scores it is host code. Agent code can build an
   Environment and an Experiment as data, but cannot hand the host a scoring
   function: an experiment an agent starts is scored only by what is
   registered here (the data checks, `expect-evaluator`; the wiki benchmark
   sets' checkers and fixtures, `dvergr.catalog`; the workflow completion
   check, `dvergr.agent.workflow`), and one naming anything else is refused
   before any Run starts."
  (:require [dvergr.agent.checks :as checks]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.invocations :as invocations]))

(defonce ^:private registry (atom {:evaluators {} :world-setups {}}))

(defn register-evaluator!
  "Offer `evaluator` (an Evaluator capability) under its verifier ref."
  [evaluator]
  (swap! registry assoc-in [:evaluators (evaluation/evaluator-ref evaluator)] evaluator)
  evaluator)

(defn register-world-setup!
  "Offer `setup` (a WorldSetup capability) under its ref."
  [setup]
  (swap! registry assoc-in [:world-setups (evaluation/world-setup-ref setup)] setup)
  setup)

(defn evaluator [ref] (get-in @registry [:evaluators ref]))

(def expect-evaluator
  "`{:id :checks/expect :version 1}`: scores a Run by its EnvironmentDef's
   `:expect`, a check written as data (`dvergr.agent.checks`), applied to the
   Run's value (`:run/value`). Reward 1.0 when the Run completed and the check
   holds, else 0.0; `:checks` names every clause. Registered here, so offered
   wherever the host catalog is; an explicit capability scope offers it only
   when it names it."
  (evaluation/make-evaluator
   {:id checks/verifier-id :version 1
    :observe (fn [{:keys [default]}] default)
    :verify (fn [environment evidence]
              (checks/verify (:environment/expect environment) evidence))}))

(register-evaluator! expect-evaluator)

(defn offered
  "The refs on offer. An explicit host capability scope replaces (never
   extends) the global catalog; {} offers nothing. No scope preserves the
   ordinary host catalog for existing callers."
  ([] (offered @registry))
  ([scope]
   (cond-> {:evaluators (vec (keys (:evaluators scope)))
            :world-setups (vec (keys (:world-setups scope)))}
     (contains? scope :invocations) (assoc :invocations (vec (invocations/refs scope))))))
(defn world-setup [ref] (get-in @registry [:world-setups ref]))

(defn- environments [experiment]
  (get-in experiment [:experiment/dataset :dataset/environments]))

(defn capabilities-for
  "The host capabilities `experiment` needs: `{:evaluators {ref Evaluator}
   :world-setups {ref WorldSetup}}` for its environments' refs. Throws naming
   every ref this host does not offer."
  ([experiment] (capabilities-for experiment @registry))
  ([experiment scope]
   (let [envs (environments experiment)
         verifier-refs (into #{} (map :environment/verifier) envs)
         setup-refs (into #{} (keep #(get-in % [:environment/world :setup])) envs)
         evaluators (select-keys (:evaluators scope) verifier-refs)
         setups (select-keys (:world-setups scope) setup-refs)
         missing (concat (remove evaluators verifier-refs) (remove setups setup-refs))]
     (when (seq missing)
       (throw (ex-info "The experiment names verifiers or world setups this host does not offer"
                       {:type ::unknown-capability :missing (vec missing)
                        :offered (offered scope)})))
     {:evaluators evaluators :world-setups setups})))
