(ns dvergr.agent.experiment.runner-authority-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.program :as program]
            [dvergr.agent.run :as run]
            [dvergr.agent.subexperiment :as subexperiment]
            [dvergr.jobs :as jobs]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.discourse :as discourse]
            [dvergr.model.chat :as chat]
            [dvergr.model.providers :as providers]
            [dvergr.room.store.memory :as memory]
            [dvergr.room.registry :as registry]
            [dvergr.sandbox.ns.agent :as agent-ns]
            [sci.core :as sci]
            [org.replikativ.spindel.blocking]
            [org.replikativ.spindel.v2.core :as v2]
            [dvergr.runtime.ctx :as rctx]))

(def evaluator
  (evaluation/make-evaluator
   {:id :runner-authority/outer-private
    :observe (fn [{:keys [default]}] default)
    :verify (fn [_ _] {:checks {:completed? true} :reward 1.0})}))

(def policy {:tools #{} :sandboxes #{#{}} :providers #{:test}
             :max-attempts 1 :max-parallelism 1})

(defn- options [agent]
  (let [team (roster/make-agent (roster/make-roster) agent)
        env (environment/make-environment
             {:id :runner-authority/task :task "Return done."
              :verifier {:id :runner-authority/outer-private :version 1}
              :limits {:timeout-ms 10000 :cancel-timeout-ms 5000}
              :world {:isolation :ctx :settlement :discard}})]
    {:team team
     :experiment (experiment/make-experiment
                  {:id :runner-authority/experiment
                   :dataset (experiment/make-dataset {:id :runner-authority/cases :environments [env]})
                   :candidates [(roster/agent team :candidate)]})
     :capabilities {:evaluator evaluator}
     :experiment-capabilities {}
     :delegation-policy policy}))

(deftest a-runner-cannot-drop-a-policy-that-refuses-the-candidate
  (let [room (discourse/make-room {:id :runner-authority/refused :ctx (rctx/world) :store (memory/make)})
        opts (options {:id :candidate :tools #{:write_file} :program {:kind :echo}})]
    (try
      (binding [v2/*world* (:ctx room)]
        (let [outcome (try {:result (v2/value (runner/run-in room opts))}
                           (catch clojure.lang.ExceptionInfo e {:error (ex-data e)}))]
          (is (empty? (run/runs room {:limit 10})) "Refuse before any Run/world admission")
          (is (or (= :dvergr.agent.authority/exceeds-policy (get-in outcome [:error :type]))
                  (= ["Agent exceeds the host delegation policy"]
                     (mapv :error (get-in outcome [:result :results])))))))
      (finally
        (discourse/close-room! room)))))

(deftest omitted-child-scope-remains-distinct-from-explicit-empty
  (let [captured (atom nil)
        opts (options {:id :candidate :program {:kind :echo}})]
    (with-redefs [experiment/run (fn [_ _ _ _ options] (reset! captured options) :captured)]
      (runner/run-in {:ctx nil} (dissoc opts :experiment-capabilities :delegation-policy))
      (is (not (contains? @captured :experiment-capabilities)))
      (is (not (contains? @captured :delegation-policy)))
      (runner/run-in {:ctx nil} (assoc opts :experiment-capabilities {}))
      (is (contains? @captured :experiment-capabilities))
      (is (= {} (:experiment-capabilities @captured))))))

(deftest host-child-options-do-not-replace-private-scoring-authority
  (doseq [explicit? [false true]]
    (let [room (discourse/make-room {:id (keyword (str "runner-child-scope-" (random-uuid)))
                                     :ctx (rctx/world) :store (memory/make)})
          {:keys [team experiment]} (options {:id :candidate :program {:kind :echo}})
          scoring {:evaluators {(evaluation/evaluator-ref evaluator) evaluator} :world-setups {}}
          authority {:experiment-capabilities scoring :delegation-policy policy}
          child-options {:experiment-capabilities {} :delegation-policy policy}
          captured (atom nil) execute experiment/run]
      (try
        (binding [v2/*world* (:ctx room)]
          (with-redefs [experiment/run (fn [room team definition evaluators options]
                                         (reset! captured {:evaluators evaluators :options options})
                                         (execute room team definition evaluators options))]
            (let [result (v2/value (subexperiment/start! room room team experiment {} authority
                                                         (if explicit? {:candidate-options child-options} {})))]
              (is (= :completed (:status result)))
              (is (= 1.0 (:reward (first (get-in result [:scorecard :scorecard/entries])))))
              (is (= (:evaluators scoring) (:evaluators @captured)))
              (is (= (if explicit? {} scoring)
                     (get-in @captured [:options :experiment-capabilities])))
              (is (= policy (get-in @captured [:options :delegation-policy]))))))
        (finally
          (discourse/close-room! room))))))

(deftest ambiguous-or-forged-host-child-options-refuse-before-job-admission
  (let [room (discourse/make-room {:id :runner-authority/invalid-child-options :ctx (rctx/world) :store (memory/make)})
        {:keys [team experiment]} (options {:id :candidate :program {:kind :echo}})]
    (try
      (doseq [bad [nil {} {:experiment-capabilities {}} {:delegation-policy policy}
                   {:experiment-capabilities nil :delegation-policy policy}
                   {:experiment-capabilities {} :delegation-policy nil}
                   {:experiment-capabilities {} :delegation-policy policy :parent-run (random-uuid)}]]
        (is (thrown? clojure.lang.ExceptionInfo
                     (subexperiment/start! room room team experiment {} {}
                                           {:candidate-options bad}))))
      (is (empty? (jobs/jobs room)))
      (is (empty? (run/runs room {:limit 10})))
      (finally (discourse/close-room! room)))))

(deftest llm-resume-inputs-track-execution-semantics-without-native-owners
  (let [inputs #(@#'program/llm-inputs "Fixed instructions" {} {:provider :test :model "fixed"} nil #{})
        before (inputs)
        after (with-redefs [program/interpreter-version (inc program/interpreter-version)] (inputs))]
    (is (= program/interpreter-version (:interpreter-version before)))
    (is (not= (program/inputs-id before) (program/inputs-id after)))
    (is (roster/data-value? before))
    (is (not (contains? before :control-room)))))

(deftest a-missing-explicit-control-owner-never-falls-back-to-world-ancestry
  (let [room (discourse/make-room {:id :runner-authority/nil-control :ctx (rctx/world) :store (memory/make)})]
    (try
      (binding [v2/*world* (:ctx room)]
        (registry/register! room)
        (let [ctx (sci/init {})]
          (agent-ns/add-programming-ns! ctx (:id room) (:ctx room)
                                        {:parent-run (random-uuid) :control-room nil})
          (is (thrown-with-msg? Exception #"Run has no original control owner"
                                (sci/eval-string* ctx "(dvergr.agent/balance)")))
          (is (empty? (run/runs room {:limit 10})))
          (is (empty? (jobs/jobs room)))))
      (finally (discourse/close-room! room)))))

