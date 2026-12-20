(ns dvergr.agent.experiment-inputs-test
  "Resume keeps a cell only while its candidate would be presented with the
   same inputs: the assembled system prompt, the tools offered, the resolved
   model (`program/run-inputs`)."
  (:refer-clojure :exclude [run!])
  (:require [dvergr.test-support :as ts]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.environment :as environment-def]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.catalog.report :as report]
            [dvergr.catalog.workspace :as catalog-workspace]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.room.store.memory :as memory]
            [dvergr.sandbox]
            [dvergr.sandbox.extensions :as extensions]
            [dvergr.substrate.git]
            [dvergr.substrate.paths :as paths]
            [dvergr.tools]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.ctx :as rctx]))

(def ^:private evaluator
  (evaluation/make-evaluator
   {:id :test/inputs-exact :version 1 :basis "experiment-inputs-test:v1"
    :observe (fn [{:keys [default]}] default)
    :verify (fn [definition evidence]
              (let [ok? (= (:environment/task definition) (:result evidence))]
                {:checks {:exact? ok?} :reward (if ok? 1.0 0.0)}))}))

(def ^:private evaluators {(:ref evaluator) evaluator})

(defn- environment [n]
  (environment-def/make-environment
   {:id (keyword "inputs-test" (str "task-" n))
    :task (str "answer-" n)
    :verifier {:id :test/inputs-exact :version 1 :basis "experiment-inputs-test:v1"}
    :limits {:timeout-ms 60000 :cancel-timeout-ms 10000}
    :world {:isolation :ctx :settlement :discard}}))

(def ^:private model-alias "inputs-test-model")

(defn- fixture
  "Two LLM candidates (one with the sandbox tool, so its system prompt has
   the sandbox pointer) on three tasks."
  []
  (let [team (-> (roster/make-roster {:id :inputs-test/team})
                 (roster/make-agent {:id :sandboxed :tools #{:clojure_eval}
                                     :model-policy {:provider :test :model model-alias}
                                     :program {:kind :llm :max-model-steps 2 :budget-dollars 1.0
                                               :auto-compact? false}})
                 (roster/make-agent {:id :plain :tools #{}
                                     :model-policy {:provider :test :model "inputs-test-plain"}
                                     :program {:kind :llm :max-model-steps 2 :budget-dollars 1.0
                                               :auto-compact? false}}))]
    {:team team
     :definition (experiment/make-experiment
                  {:id :inputs-test/experiment
                   :dataset (experiment/make-dataset
                             {:id :inputs-test/tasks
                              :environments (mapv environment (range 3))})
                   :candidates [(roster/agent team :sandboxed) (roster/agent team :plain)]})}))

(defn- task-of [messages]
  (some (fn [m] (let [c (or (:message/content m) (:content m))]
                  (when (and (string? c) (str/starts-with? c "answer-")) c)))
        messages))

(defmacro ^:private with-model
  "Run `body` with a model that answers every task exactly, counting its
   calls in `prompts` by recording the system prompt of each call."
  [prompts & body]
  `(with-redefs [providers/ensure-initialized! (constantly nil)
                 chat-agent/messages->api-format (fn [messages# _# _#] messages#)
                 model-chat/chat (fn [messages# _#]
                                   (swap! ~prompts conj
                                          (some (fn [message#]
                                                  (when (= :system (or (:message/role message#) (:role message#)))
                                                    (or (:message/content message#) (:content message#))))
                                                messages#))
                                   {:content (or (task-of messages#) "no task")
                                    :tool-calls nil
                                    :usage {:input-tokens 10 :output-tokens 5}
                                    :stop-reason :end-turn})]
     ~@body))

(defn- run! [room team definition & [opts]]
  (spindel/with-world (:ctx room)
    (spindel/value (experiment/run room team definition evaluators
                                   ;; the LLM candidates run on grants
                                   (merge {:resume? true :complete-only? true
                                           :funding (ts/funded-plan room team definition)}
                                          opts)))))

(defn- with-room [id f]
  (let [room (d/make-room {:id id :ctx (rctx/world) :store (ts/ledger-store id)})
        alias-before (get @registry/aliases model-alias)]
    (try
      (registry/register-alias! model-alias "inputs-test-model-a")
      ;; a candidate that is granted money names a model a granted Run can
      ;; call (`funding/require-boundable!`): one the registry prices
      (with-redefs-fn {#'registry/registry (atom @registry/registry)}
        (fn []
          (registry/register-model! {:id "inputs-test-model-a" :provider :test :pricing {:input 1.0 :output 2.0}})
          (f room)))
      (finally
        (if alias-before
          (registry/register-alias! model-alias alias-before)
          (swap! registry/aliases dissoc model-alias))
        (d/close-room! room)))))

(deftest a-run-with-a-workspace-guide-matches-its-predicted-inputs
  (with-room :workspace-guide-inputs
    (fn [world-parent]
      (catalog-workspace/ensure-workspace! world-parent)
      (catalog-workspace/seed! world-parent {"/AGENTS.md" "Use the experiment's own workspace guide."})
      (with-room :workspace-guide-results
        (fn [results-room]
          (catalog-workspace/ensure-workspace! results-room)
          (catalog-workspace/seed! results-room {"/AGENTS.md" "This workspace stores the results."})
          (let [{:keys [team]} (fixture)
                definition (experiment/make-experiment
                            {:id :inputs-test/workspace-guide
                             :dataset (experiment/make-dataset
                                       {:id :inputs-test/workspace-guide
                                        :environments [(environment 0)]})
                             :candidates [(roster/agent team :sandboxed)]})]
            (doseq [[room opts] [[world-parent {}] [results-room {:world-parent world-parent}]]]
              (let [prompts (atom [])]
                (with-model prompts
                  (let [first-run (run! room team definition opts)
                        resumed (run! room team definition opts)]
                    (is (some? (get-in first-run [:scorecard :scorecard/content-id]))
                        (pr-str (:scorecard first-run)))
                    (is (true? (get-in resumed [:results 0 :resumed?])))
                    (is (= 1 (count @prompts)))
                    (is (str/includes? (str (first @prompts)) "Use the experiment's own workspace guide."))
                    (is (not (str/includes? (str (first @prompts)) "This workspace stores the results.")))))))))))))

(deftest a-protocol-s-inputs-enter-the-inputs-id
  (let [agent (-> (roster/make-roster {:id :inputs-test/protocol})
                  (roster/make-agent {:id :p :model-policy {:provider :test :model "inputs-test-plain"}
                                      :program {:kind :llm}})
                  (roster/agent :p))
        protocol (fn [prompt] (evaluation/make-protocol
                               {:id :inputs-test/protocol :version 1 :run (constantly {})
                                :inputs (fn [_agent] {:system-prompt prompt})}))
        id (fn [p] (program/inputs-id (program/run-inputs agent p)))]
    (is (= (id (protocol "a")) (id (protocol "a"))))
    (is (not= (id (protocol "a")) (id (protocol "b"))))
    (is (not= (id (protocol "a")) (id nil)) "a protocol Run is not the LLM program")))

(deftest an-attempt-without-inputs-says-nothing-about-the-current-ones
  (let [attempt (fn [id inputs t status]
                  {:attempt/id id :attempt/certified-at t
                   :attempt/environment {:environment/content-id :e :environment/world {}}
                   :attempt/receipt {:attempt/status status
                                     :attempt/environment {:environment/content-id :e}
                                     :attempt/metrics (cond-> {:experiment-candidate :c :experiment-repetition 0}
                                                        inputs (assoc :inputs-id inputs))}})
        current (fn [xs] (set (map :attempt/id (experiment/current-attempts xs))))]
    (is (= #{1} (current [(attempt 2 nil 20 :failed) (attempt 1 :a 10 :completed)]))
        "a Run that faulted before it assembled its inputs does not make them nil")
    (is (= #{2} (current [(attempt 2 :b 20 :completed) (attempt 1 :a 10 :completed)])))
    (is (= #{2} (current [(attempt 2 :b 20 :completed) (attempt 1 nil 10 :completed)]))
        "Attempts from before inputs ids are superseded once one has them")
    (is (= #{1 2} (current [(attempt 2 nil 20 :completed) (attempt 1 nil 10 :completed)]))
        "a deterministic candidate's (or an old experiment's) all count")
    (is (= #{1} (current [(assoc-in (attempt 2 nil 20 :completed) [:attempt/receipt :attempt/metrics :inputs-drifted?] true)
                          (attempt 1 nil 10 :completed)]))
        "an Attempt whose inputs drifted counts for nothing")))

(deftest the-compaction-model-is-an-input
  (let [agent (-> (roster/make-roster {:id :inputs-test/compacting})
                  (roster/make-agent {:id :c :model-policy {:provider :test :model "inputs-test-plain"}
                                      :program {:kind :llm}})
                  (roster/agent :c))
        before (get @registry/defaults :compaction-model)
        id #(with-redefs [providers/ensure-initialized! (constantly nil)]
              (program/inputs-id (program/run-inputs agent)))]
    (try
      (swap! registry/defaults assoc :compaction-model "inputs-test-compactor-a")
      (let [a (id)]
        (swap! registry/defaults assoc :compaction-model "inputs-test-compactor-b")
        (is (not= a (id)) "another default compaction model is other inputs"))
      (finally (swap! registry/defaults assoc :compaction-model before)))))

(deftest a-tool-a-sandbox-registers-resolves-before-any-sandbox
  ;; The model-call, mail and native await tools register when their namespaces
  ;; load, which building a sandbox does: resolving a name loads them first.
  ;; A cold process is simulated: the tool is not registered until its
  ;; namespace is (re)required.
  (let [_ (require 'dvergr.tools.llm-call)
        saved (get @dvergr.tools/registry "llm_call")
        required (atom [])
        require! dvergr.substrate.load/require!]
    (try
      (is (some? saved))
      (swap! dvergr.tools/registry dissoc "llm_call")
      (with-redefs [dvergr.substrate.load/require!
                    (fn [& args]
                      (swap! required into (filter symbol? args))
                      (when (some #{'dvergr.tools.llm-call} args)
                        (swap! dvergr.tools/registry assoc "llm_call" saved))
                      (apply require! args))]
        (is (= {"llm_call" saved} (dvergr.tools/normalize-tools #{:llm_call})))
        (is (= '[dvergr.tools.llm-call clojure-mail.message org.replikativ.briefkasten.core
                 dvergr.intake.mail dvergr.tools.await-child]
               @required)))
      (finally (swap! dvergr.tools/registry assoc "llm_call" saved)))))

(deftest a-cold-model-registry-is-read-only-once-loaded
  ;; a caller that arrives while models.edn loads waits for the whole load
  (let [started (promise)
        release (promise)
        load! @#'registry/load-models-into!]
    (with-redefs-fn {#'registry/registry (atom registry/default-models)
                     #'registry/aliases (atom @registry/aliases)
                     #'registry/defaults (atom @registry/defaults)
                     #'registry/load-models-into! (fn [r] (deliver started true) @release (load! r))}
      (fn []
        (try
          (let [first-caller (future (registry/ensure-models-loaded!) :done)
                _ (is (deref started 30000 nil) "the first caller is loading")
                second-thread (promise)
                second-caller (future (deliver second-thread (Thread/currentThread))
                                      (registry/ensure-models-loaded!)
                                      (registry/models-loaded?))
                ^Thread t (deref second-thread 30000 nil)
                ;; until it has returned or blocks on the load
                blocked? (loop [n 0]
                           (cond (realized? second-caller) false
                                 (= Thread$State/BLOCKED (.getState t)) true
                                 (< n 3000) (do (Thread/sleep 10) (recur (inc n)))
                                 :else false))]
            (is blocked? "the second caller waits for the load")
            (is (not (realized? second-caller)))
            (deliver release true)
            (is (= :done (deref first-caller 30000 nil)))
            (is (true? (deref second-caller 30000 nil)) "and returns once it is complete")
            (is (some? (registry/get-model "accounts/fireworks/models/glm-5p3-flash"))))
          (finally (deliver release true)))))))

(deftest program-effort-is-in-the-resolved-model-inputs
  (with-redefs [providers/ensure-initialized! (constantly nil)]
    (let [agent {:agent/id :effort-inputs
                 :agent/model-policy {:provider :codex-subscription
                                      :model "codex-subscription-sol-6.1"}
                 :agent/program {:kind :llm :auto-compact? false :effort :medium}}
          medium (program/run-inputs agent nil)
          high (program/run-inputs (assoc-in agent [:agent/program :effort] :high) nil)]
      (is (= "codex-subscription-sol-6.1@medium" (get-in medium [:model :model])))
      (is (= "medium" (get-in medium [:model :effort])))
      (is (not= (program/inputs-id medium) (program/inputs-id high))))))

(deftest bounded-compaction-respects-delegation-and-pins-the-provider
  (with-redefs [registry/resolve-alias identity
                registry/get-default (constantly "other")
                registry/get-model (fn [id] {:provider (if (= id "other") :paid :registered)})]
    (let [turn {:model "candidate" :provider :custom}
          policy {:providers #{:custom}}
          choose (fn [program] (#'program/compaction-spec {:agent/program program} turn policy))]
      (is (= turn (choose {})))
      (is (nil? (choose {:auto-compact? false :compaction-model "other"})))
      (is (thrown-with-msg? Exception #"Summary provider" (choose {:compaction-model "other"}))))))
