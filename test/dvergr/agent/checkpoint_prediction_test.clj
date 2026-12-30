(ns dvergr.agent.checkpoint-prediction-test
  (:require [dvergr.test-support :as ts]
            [dvergr.test-model :as test-model]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [datahike.api :as db]
            [dvergr.agent.checkpoint-admission-test :as fixture]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.sandbox.workspace :as workspace]
            [geschichte.bytes :as bytes]
            [geschichte.query :as query]
            [geschichte.repo :as repo]
            [muschel.fs :as fs]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.stores :as stores]))

(use-fixtures :each test-model/with-scripted-model)

(defn- commit-files! [conn marker]
  (repo/write! conn "AGENTS.md" (bytes/utf8 (str "# Instructions\n" marker "\n")))
  (repo/write! conn "state.md" (bytes/utf8 marker))
  (repo/stage-all! conn)
  (repo/commit! conn {:message marker :author "checkpoint-prediction-test"}))

(defn- checkpoint [conn]
  {"workspace" {:version 1 :kind :datahike :commit (db/commit-id @conn)
                :source {:store (get-in @conn [:config :store :id])
                         :repository (:geschichte.repo/id (query/repository @conn))}}})

(defn- setup [selected preparations]
  (evaluation/make-world-setup
   {:id :checkpoint/prediction :basis "v1" :checkpoints selected
    :prepare (fn [_] (swap! preparations inc) {:prepared true})}))

(def scorer
  (evaluation/make-evaluator
   {:id :checkpoint/prediction :observe (fn [{:keys [default]}] default)
    :verify (fn [_ evidence]
              (let [ok? (= "answer" (:result evidence))]
                {:checks {:answer? ok?} :reward (if ok? 1.0 0.0)}))}))

(defn- fixture-experiment [room capability]
  (let [team (roster/make-agent
              (roster/make-roster)
              {:id :candidate :tools #{:clojure_eval} :sandbox #{}
               :model-policy {:provider :test-scripted :model test-model/scripted-model}
               :program {:kind :llm :max-model-steps 2 :budget-dollars 1.0 :auto-compact? false}})
        env (environment/make-environment
             {:id :checkpoint/prediction :task "answer" :verifier {:id :checkpoint/prediction :version 1}
              :limits {:timeout-ms 15000 :cancel-timeout-ms 3000}
              :world {:isolation :ctx :settlement :discard :setup (evaluation/world-setup-ref capability)}})
        definition (experiment/make-experiment
                    {:id :checkpoint/prediction
                     :dataset (experiment/make-dataset {:id :checkpoint/data :environments [env]})
                     :candidates [(roster/agent team :candidate)] :repetitions 1})]
    {:team team :definition definition
     :options {:world-setups {(evaluation/world-setup-ref capability) capability}
               ;; the LLM candidate runs on a grant
               :funding (ts/funded-plan room team definition)
               :resume? true :complete-only? true}}))

(deftest explicit-host-workspace-override-refuses-before-checkpoint-allocation
  (#'fixture/with-room-workspace
   (fn [room conn]
     (commit-files! conn "C1")
     (let [preparations (atom 0) capability (setup (checkpoint conn) preparations)
           {:keys [team definition options]} (fixture-experiment room capability)
           branches (db/branches conn)]
       (binding [workspace/*workspace-dir* "/not-the-selected-checkpoint"]
         (let [error (try (experiment/run room team definition {(evaluation/evaluator-ref scorer) scorer} options)
                          nil (catch Exception error error))]
           (is (= ::experiment/checkpoint-workspace-override (:type (ex-data error))))))
       (is (= branches (db/branches conn)))
       (is (zero? @preparations))
       (is (empty? (run/runs room)))))))

(deftest a-checkpoint-s-workspace-guide-is-predicted-and-sent
  (#'fixture/with-room-workspace
   (fn [room conn]
     (commit-files! conn "Checkpoint guide marker")
     (let [preparations (atom 0)
           capability (setup (checkpoint conn) preparations)
           {:keys [team definition options]} (fixture-experiment room capability)
           prompts (atom [])
           execute! #(spindel/value
                      (experiment/run room team definition
                                      {(evaluation/evaluator-ref scorer) scorer}
                                      options))]
       (commit-files! conn "Current guide marker")
       (stores/refresh! (:ctx room))
       (with-redefs [providers/ensure-initialized! (constantly nil)
                     chat-agent/messages->api-format (fn [messages _ _] messages)
                     model-chat/chat (fn [messages _]
                                       (swap! prompts into (map #(or (:message/content %) (:content %)))
                                              (filter #(= :system (or (:message/role %) (:role %))) messages))
                                       {:content "answer" :stop-reason :end-turn
                                        :usage {:input-tokens 10 :output-tokens 5}})]
         (let [first-run (execute!)
               resumed (execute!)]
           (is (some? (get-in first-run [:scorecard :scorecard/content-id]))
               (pr-str (:scorecard first-run)))
           (is (true? (get-in resumed [:results 0 :resumed?])))
           (is (= 1 @preparations (count @prompts)))
           (is (str/includes? (str (first @prompts)) "Checkpoint guide marker"))
           (is (not (str/includes? (str (first @prompts)) "Current guide marker")))))))))
