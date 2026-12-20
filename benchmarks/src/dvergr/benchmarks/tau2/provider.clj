(ns dvergr.benchmarks.tau2.provider
  "tau2 as a benchmark provider for the generic evaluation path
   (doc/evaluation-model.md).

   A benchmark brings four things; everything else is
   `dvergr.agent.evaluation/evaluate` and `dvergr.agent.experiment/run`:

     world setup   the task's initial world, installed in the Run's forked world
     protocol      the conversation with the simulated customer (the driver),
                   hosted by the Run inside that world
     verifier      tau2's grader, behind the evaluator boundary: the observer
                   reads the final world and asks the judge, the verifier sees
                   portable evidence (the judge's answers among it)
     private data  gold actions and assertions never leave this namespace's
                   closures; candidates see the policy, the tools and the
                   customer

   The customer simulator and the judge are part of what a score means, so
   their models are in the capability references (`:basis`), hence in every
   EnvironmentDef's content id."
  (:require [clojure.string :as str]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.program :as program]
            [dvergr.agent.spend :as spend]
            [dvergr.benchmarks.tau2.core :as t2]
            [dvergr.benchmarks.tau2.episode :as episode]
            [dvergr.benchmarks.live :as live]
            [dvergr.benchmarks.pyjson :as pj]
            [dvergr.resource.dispatch :as dispatch]))

(def version
  "2: the customer's messages reach a Dvergr-harness candidate as sent, without
   the room's `[customer · HH:mm]` prefix (the wall clock leaked into a
   frozen-clock world; reference candidates got the raw text). 3: a durable
   room store keeps that metadata (`:plain?`); under 2 it refused every
   customer message, so episodes in a durable room lost the customer's turns.
   4: the judge's answers on a task's natural-language assertions are asked
   when the Attempt is observed and kept in its evidence (`:nl-assertions`);
   verify grades from the evidence alone, so a certified Attempt re-verifies
   without a model call (under 3 verify asked the judge live)."
  4)

(defn- task-of [domain definition]
  (let [task-id (get-in definition [:environment/task :task-id])]
    (or (get-in domain [:tasks task-id])
        (throw (ex-info "EnvironmentDef names an unknown tau2 task"
                        {:type ::unknown-task :domain (:domain domain) :task-id task-id})))))

(defn- basis [domain role]
  (cond-> {:upstream (:revision t2/upstream) :domain (:domain domain)}
    (:retrieval-config domain) (assoc :retrieval-config (:retrieval-config domain))
    role (assoc :model (select-keys role [:model :provider]))))

(defn capabilities
  "The trusted capabilities for `domain`: `{:world-setup :protocol :evaluator}`.
   `user` and `judge` are model specs (`{:model :provider}`); `:user-fn` and
   `:judge-fn` inject generate functions instead (tests), as do the per-task
   `:user-generate` and `:agent-generate` (`(fn [task]) -> generate fn`; the
   latter for the reference harness)."
  [domain {:keys [user judge user-fn judge-fn user-generate agent-generate]}]
  (let [user-gen (or user-fn (when-not user-generate (live/model-generate user)))
        judge-gen (or judge-fn (when judge (live/model-generate judge)))]
    {:world-setup
     (evaluation/make-world-setup
      {:id :tau2/initial-world :version version :basis (basis domain nil)
       :prepare (fn [{:keys [room environment]}]
                  (let [task (task-of domain environment)]
                    (episode/prepare-world! room domain task)
                    {:world/initial-hash ((:world-hash domain) ((:initial-world domain) task))}))})

     :protocol
     (evaluation/make-protocol
      {:id :tau2/conversation :version version :basis (basis domain user)
       :limit-keys #{:max-steps :max-errors}
       ;; the system prompt the candidate runs with: a resume re-runs cells
       ;; made with another
       :inputs (fn [agent] {:system-prompt (episode/agent-system-prompt domain agent)})
       :run (fn [{:keys [room agent environment cancelled? model-scope max-model-steps]}]
              (let [task (task-of domain environment)
                    limits (merge {:max-steps 200 :max-errors 10}
                                  (select-keys (:environment/limits environment)
                                               [:max-steps :max-errors]))
                    outcome (episode/converse!
                             {:room room :domain domain :task task :agent agent
                              ;; the customer's and the candidate's model
                              ;; calls are this Run's, on whatever thread
                              :model-scope model-scope
                              :agent-generate (when agent-generate
                                                (live/scoped (agent-generate task) model-scope))
                              :user (live/scoped (if user-generate (user-generate task) user-gen)
                                                 model-scope)
                              :limits limits :cancelled? cancelled?
                              ;; the candidate's own bound, resolved by the Run
                              :max-model-steps max-model-steps
                              ;; The evaluation's own timeout cancels the Run.
                              :timeout-ms nil})]
                (when-let [failure (:failure outcome)]
                  (if (:budget-refused? failure)
                    ;; A model call of the conversation (the candidate's or
                    ;; the customer's: both are this Run's) was refused
                    ;; before it started, the Run's wallet not covering it:
                    ;; the Run's budget is spent. Typed as the refusal was
                    ;; (`dispatch/insufficient-funds?`), so the Run records
                    ;; a budget stop, a verdict, and not a fault to run
                    ;; again.
                    (throw (ex-info (str "tau2 conversation stopped on the Run's budget ("
                                         (name (:source failure)) "): " (:message failure))
                                    {:type ::dispatch/insufficient-funds :failure failure}))
                    ;; An infrastructure fault is a failed Run, never a verdict.
                    (throw (ex-info (str "tau2 conversation failed (" (name (:source failure)) "): "
                                         (:message failure))
                                    {:type ::infrastructure-fault :failure failure}))))
                ;; the candidate stopped at its own bound, not at one of tau2's
                (if-let [limit (episode/candidate-limits (:termination outcome))]
                  (program/candidate-limit limit outcome)
                  outcome)))})

     :evaluator
     (evaluation/make-evaluator
      {:id :tau2/grader :version version :basis (basis domain judge) :tier :trusted
       ;; Settlement may release the world before the observer runs.
       :capture (fn [{:keys [environment] room :world/room}]
                  (let [{:keys [log world]} (episode/episode-snapshot room)]
                    (cond-> {:trajectory (vec log)}
                      world (assoc :world {:final-hash ((:world-hash domain) world)}
                                   :facts (t2/world-facts domain (task-of domain environment)
                                                          {:world world})))))
       :observe (fn [{:keys [environment result durable agent] snapshot :execution/evidence}]
                  (let [task (task-of domain environment)
                        outcome (:run/value result)
                        ;; the bill of the episode: the candidate (its chat
                        ;; budget, or the reference harness's raw counts under
                        ;; the candidate's model) and the customer
                        role-models {:agent (get-in agent [:agent/model-policy :model])
                                     :customer (:model user)}
                        log (:trajectory snapshot)
                        ;; A Run that did not complete has no outcome: an
                        ;; infrastructure fault, never a model verdict.
                        termination (or (:termination outcome) :infrastructure-error)]
                    {:result {:termination termination}
                     ;; the judge's answers, asked once here: verify grades
                     ;; from them, so re-verifying makes no model call
                     :nl-assertions (when (and (#{:agent-stop :user-stop} termination)
                                               (some #{"NL_ASSERTION"}
                                                     (get-in task ["evaluation_criteria" "reward_basis"])))
                                      (if judge-gen
                                        (t2/nl-assertion-checks task (episode/trajectory (vec log)) judge-gen)
                                        (throw (ex-info "Task requires an NL assertion judge"
                                                        {:type ::t2/judge-required :task (get task "id")}))))
                     :failure (when-not (= :completed (:run/status result))
                                {:status (:run/status result)
                                 :reason (:run/reason durable)
                                 :message (:run/error durable)})
                     :trajectory (vec log)
                     :episode (select-keys outcome [:steps :errors :usage :agent-runs])
                     :spend (spend/of-roles role-models (:usage outcome))
                     :transcript (:transcript outcome)
                     :world (:world snapshot)
                     :facts (when (#{:agent-stop :user-stop} termination) (:facts snapshot))
                     :prompts {:user-system-sha256 (pj/sha256-hex (t2/user-system-prompt domain task))}}))
       :verify (fn [definition {:keys [trajectory facts nl-assertions] :as evidence}]
                 (let [task (task-of domain definition)
                       termination (get-in evidence [:result :termination])
                       grade (t2/grade-facts task
                                             {:messages (episode/trajectory trajectory)
                                              :termination termination}
                                             facts {:nl-assertions nl-assertions})]
                   {:reward (double (:reward grade))
                    :checks (merge {:terminated-normally (contains? #{:agent-stop :user-stop} termination)}
                                   (into {} (map (fn [[k v]] [k (= 1.0 (double v))]))
                                         (:reward-breakdown grade)))}))})}))

(defn- id-name
  "`task-id` as the name part of a readable keyword: ids with characters a
   keyword cannot round-trip through EDN (telecom's
   `[mms_issue]a|b[PERSONA:Hard]`) are sanitized with a digest suffix."
  [task-id]
  (let [safe (str/replace (str task-id) #"[^A-Za-z0-9_.\-]" "_")]
    (if (= safe (str task-id))
      safe
      (str safe "-" (subs (pj/sha256-hex (str task-id)) 0 12)))))

(defn environment-def
  "EnvironmentDef for one tau2 task on the generic evaluation path.
   `capabilities` fixes the exact world setup, protocol and verifier.
   `:max-steps` and `:max-errors` are tau2's; `:max-model-steps` (optional)
   lowers the candidate's own model-step bound, `:on-limit` (optional) says
   what an Attempt stopped by a limit is (`evaluation/limit-disposition`).
   A retired limit (`:on-timeout`) is refused, not dropped."
  [domain task-id {:keys [world-setup protocol evaluator]}
   {:keys [max-steps max-errors timeout-ms cancel-timeout-ms max-model-steps on-limit]
    :or {max-steps 200 max-errors 10 timeout-ms (* 30 60 1000) cancel-timeout-ms 60000}
    :as limits}]
  ;; the limits are projected below: a key they do not name would be lost
  (environment/refuse-retired-limits! limits)
  (let [ver (evaluation/evaluator-ref evaluator)]
    (environment/make-environment
     {:id (keyword (str "tau2." (:domain domain)) (str "task-" (id-name task-id)))
      :task {:domain (:domain domain) :task-id task-id}
      :verifier (cond-> {:id (:verifier/id ver) :version (:verifier/version ver)}
                  (:verifier/basis ver) (assoc :basis (:verifier/basis ver)))
      :limits (cond-> {:max-steps max-steps :max-errors max-errors
                       :timeout-ms timeout-ms :cancel-timeout-ms cancel-timeout-ms}
                max-model-steps (assoc :max-model-steps max-model-steps)
                on-limit (assoc :on-limit on-limit))
      :world {:isolation :ctx :settlement :discard
              :setup (evaluation/world-setup-ref world-setup)
              :protocol (evaluation/protocol-ref protocol)}
      :metadata {:benchmark :tau2 :initial-db-hash (:initial-db-hash domain)}})))
