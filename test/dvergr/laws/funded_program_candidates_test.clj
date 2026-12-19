(ns dvergr.laws.funded-program-candidates-test
  "Laws of program candidates that call models: a `:sci` program that
   declares `:models` calls them from its own code, metered and bounded as
   an LLM candidate is; one that declares none calls no model.

   L1 A program without `:models` cannot call a model.
   L2 A granted program's call with a model outside its grant, or with no
      `:model`, is refused.
   L3 A granted call's usage appears in the Attempt's `:spend`, per model,
      and in `:model-calls`; a Run with a wallet pays it on the ledger, each
      charge once.
   L4 Exhausting the budget is a verdict with `:stopped-by :budget`, not a
      fault.
   L5 The inputs id covers the granted models: a changed registry entry
      gives another id, and one that changes while the Run executes leaves
      the Attempt without one.
   L6 A child hired by a granted Run cannot use the parent's grant.
   L7 Unfunded admission paths refuse a granted program.

   No test calls a provider: the models are registry entries on a provider
   key of their own, in a copy of the registry, and
   `dvergr.model.chat/chat` is redefined to answer with fixed usage."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.agent.authority :as authority]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment-admission :as admission]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.sci-program :as sci-program]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox.model-grant :as model-grant]
            [kontor.governance :as kontor-governance]
            [kontor.resource :as kontor]
            [org.replikativ.spindel.core :as spindel]))

;; ---------------------------------------------------------------------------
;; The fake models

(def granted-model "The model the programs declare." "law-fpc-granted")
(def other-model "A registered model no program declares." "law-fpc-other")
(def ^:private provider-key :law-fpc)

(def ^:private usage
  "What every fake answer reports. At $1 per 1M input tokens and $2 per 1M
   output tokens one call costs 200 microdollars."
  {:input-tokens 100 :output-tokens 50})

(def ^:private call-microdollars 200)

(def ^:dynamic *calls*
  "The model ids the redefined `chat` was called with, in order."
  nil)

(defn- register-models! []
  (doseq [id [granted-model other-model]]
    (registry/register-model! {:id id :provider provider-key
                               :pricing {:input 1.0 :output 2.0}})))

(defn- with-fake-models
  "Fixture: the two models in a copy of the registry, and `chat` answering
   every call with `usage`, recording the model it was asked for."
  [f]
  (registry/ensure-models-loaded!)
  (let [calls (atom [])]
    (with-redefs-fn {#'registry/registry (atom @registry/registry)
                     #'model-chat/chat (fn [_messages opts]
                                         (swap! calls conj (:model opts))
                                         {:content "an answer" :usage usage :model (:model opts)})}
      (fn []
        (register-models!)
        (binding [*calls* calls] (f))))))

(use-fixtures :each with-fake-models)

;; ---------------------------------------------------------------------------
;; Programs, rooms, evaluations

(defn- sci
  "A pinned SCI program running `body` (it defines `main`), with `more`
   merged into the program (`:models`, `:budget-dollars`)."
  ([body] (sci body nil))
  ([body more]
   (merge {:kind :sci :source (str "(ns law.program)\n(require '[llm])\n" body)
           :entrypoint 'law.program/main :args [] :timeout-ms 60000}
          more)))

(defn- team
  "A roster of one agent, `:candidate`, running `program`."
  [program]
  (roster/make-agent (roster/make-roster {:id :law-fpc})
                     {:id :candidate :tools #{} :sandbox #{} :program program}))

(defn- call-source
  "Source of a `main` that calls `model` `n` times and returns the texts."
  [model n]
  (str "(defn main [_] (mapv (fn [i] (:text (llm/call \"extract\" (str i) {:model " (pr-str model) "})))"
       " (range " n ")))"))

(def ^:private refusal-source
  "Source of a helper `refusal`: the `:type` of what calling `(f)` threw, or
   `:ran`."
  "(defn refusal [f] (try (f) :ran (catch Exception e (:type (ex-data e)))))\n")

(defn- memory-room [id]
  (d/make-room {:id id :ctx (rctx/world) :store (memory/make)}))

(defn- with-memory-room
  "`(f room)` in a registered storeless room, closed afterwards."
  [id f]
  (let [room (memory-room id)]
    (try
      (spindel/with-world (:ctx room)
        (rreg/register! room)
        (f room))
      (finally (d/close-room! room)))))

(defn- ledger-room
  "A room whose store keeps a resource ledger: `[room conn]`."
  [id]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title (name id)})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      [(d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)}) conn])))

(defn- with-ledger-room [id f]
  (let [[room conn] (ledger-room id)]
    (try (f room)
         (finally
           (kontor-governance/ungovern! conn)
           (d/close-room! room)))))

(def ^:private scorer
  "Scores an Attempt by completion and keeps what stopped it."
  (evaluation/make-evaluator
   {:id :law-fpc/completion :version 1
    :observe (fn [{:keys [default stopped-by]}] (assoc default :stopped-by stopped-by))
    :verify (fn [_ evidence]
              (let [done? (= :completed (get-in evidence [:trace :runs 0 :run/status]))]
                {:checks {:completed? done?} :reward (if done? 1.0 0.0)}))}))

(defn- env
  "An EnvironmentDef for `scorer`; `world` and `limits` are merged in."
  [id {:keys [world limits]}]
  (environment/make-environment
   {:id id :task {:q 1}
    :verifier {:id :law-fpc/completion :version 1}
    :limits (merge {:timeout-ms 60000 :cancel-timeout-ms 5000} limits)
    :world (merge {:isolation :ctx :settlement :discard} world)}))

(defn- evaluate!
  "Evaluate `:candidate` of `team` in `environment` in `room`: the result."
  [room team environment]
  (spindel/with-world (:ctx room)
    (spindel/value (evaluation/evaluate room team :candidate environment scorer {}))))

(defn- usd [room] (get (resource/balance room) resource/microdollars 0M))

;; ---------------------------------------------------------------------------
;; L1

(deftest l1-a-program-without-models-cannot-call-a-model
  (with-memory-room :law-fpc-l1
    (fn [room]
      (let [code (sci (str refusal-source
                           "(defn main [_]"
                           " [(refusal #(llm/call \"p\" \"c\" {:model " (pr-str granted-model) "}))"
                           "  (refusal #(llm/call \"p\" \"c\"))"
                           "  (refusal #(llm/summarize \"text\" {:model " (pr-str granted-model) "}))])"))
            result @(program/hire! room (team code) :candidate {:task :work :settlement :discard})]
        (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error])))
        (is (= (repeat 3 :dvergr.sandbox.ns.kb/provider-effects-disallowed) (:run/value result)))
        (is (empty? @*calls*) "no model was called")
        (testing "its Run records no models, calls or usage"
          (is (not-any? #(contains? (:run/metrics result) %) [:models :model-calls :usage]))))))
  (testing "a budget without models is not a program"
    (is (thrown? clojure.lang.ExceptionInfo
                 (sci-program/validate! (sci "(defn main [_] 1)" {:budget-dollars 0.25}))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (sci-program/validate! (sci "(defn main [_] 1)" {:models #{}}))))))

;; ---------------------------------------------------------------------------
;; L2

(deftest l2-a-call-outside-the-grant-is-refused
  (with-memory-room :law-fpc-l2
    (fn [room]
      (let [code (sci (str refusal-source
                           "(defn main [_]"
                           " [(refusal #(llm/call \"p\" \"c\" {:model " (pr-str other-model) "}))"
                           "  (refusal #(llm/call \"p\" \"c\"))"
                           "  (refusal #(llm/call \"p\" \"c\" {:max-tokens 10}))"
                           "  (refusal #(llm/summarize \"text\"))"
                           "  (refusal #(llm/call \"p\" \"c\" {:model \"no-such-model\"}))"
                           "  (:text (llm/call \"p\" \"c\" {:model " (pr-str granted-model) "}))])")
                      {:models #{granted-model}})
            result @(program/hire! room (team code) :candidate {:task :work :settlement :discard})]
        (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error])))
        (is (= (conj (vec (repeat 5 ::model-grant/model-not-granted)) "an answer")
               (:run/value result)))
        (is (= [granted-model] @*calls*) "only the granted call reached a model")
        (is (= 1 (get-in result [:run/metrics :model-calls])))))))

;; ---------------------------------------------------------------------------
;; L3

(deftest l3-granted-calls-are-metered-and-charged
  (with-ledger-room :law-fpc-l3
    (fn [room]
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 100000M}})
      (let [code (sci (call-source granted-model 2) {:models #{granted-model}})
            result (evaluate! room (team code)
                              (env :law-fpc/l3 {:world {:resources {resource/microdollars 10000M}}}))
            run-id (:run/id result)
            metrics (get-in result [:attempt-receipt :attempt/metrics])
            spend (:spend metrics)]
        (is (= 1.0 (get-in result [:attempt-receipt :attempt/reward])))
        (is (= ["an answer" "an answer"] (get-in result [:run/result :run/value])))
        (testing "the Attempt's spend is the calls', per model"
          (is (= (* 2 call-microdollars) (:microdollars spend)))
          (is (= {:input 200 :output 100} (:tokens spend)))
          (is (= #{granted-model} (set (keys (:by-model spend)))))
          (is (= (* 2 call-microdollars) (get-in spend [:by-model granted-model :microdollars])))
          (is (true? (:priced? spend))))
        (testing "the metrics count the calls and name the granted models"
          (is (= 2 (:model-calls metrics)))
          (is (= [granted-model] (:models metrics)))
          (is (uuid? (:inputs-id metrics))))
        (testing "the Run's wallet paid, each charge once under the Run's charge scope"
          (let [debit (fn [n] (room-store/-resource-receipt
                               (:store room) (resource/spend-debit-id [:sci-program run-id] n)))]
            ;; a call's input and its output are one charge each
            (is (= (* 2 call-microdollars)
                   (reduce + (map #(long (get-in (debit %) [:resources resource/microdollars] 0)) (range 1 5)))))
            (is (nil? (debit 5)))
            (is (= (kontor/account-ref (resource/run-wallet-id run-id))
                   (kontor/account-ref (:source (debit 1))))))
          (is (= (- 100000M (* 2 call-microdollars)) (usd room)) "the rest of the grant returned"))))))

;; ---------------------------------------------------------------------------
;; L4

(deftest l4-an-exhausted-budget-is-a-verdict
  (with-ledger-room :law-fpc-l4
    (fn [room]
      (let [;; the budget covers one call and part of the next: the second
            ;; call exhausts it, the third is refused. The program swallows
            ;; every refusal and goes on; the Run stops all the same.
            code (sci (str "(defn main [_]"
                           " (mapv (fn [i] (try (:text (llm/call \"extract\" (str i) {:model " (pr-str granted-model) "}))"
                           "                    (catch Throwable _ :caught)))"
                           "       (range 5)))")
                      {:models #{granted-model} :budget-dollars 0.0003})
            result (evaluate! room (team code) (env :law-fpc/l4 {}))
            receipt (:attempt-receipt result)
            metrics (:attempt/metrics receipt)]
        (is (= [granted-model granted-model] @*calls*) "no call after the budget was exhausted")
        (is (= :failed (:attempt/status receipt)))
        (is (= :budget (:stopped-by metrics)))
        (is (= {:kind :model :limit :budget-dollars}
               (select-keys (:failure metrics) [:kind :limit])))
        (is (true? (experiment/verdict? (:attempt result))) "a verdict, not a fault")
        (is (= :budget (get-in result [:evidence :stopped-by])) "the evaluator is told what stopped it")
        (testing "what it spent before the stop is the Attempt's"
          (is (= 2 (:model-calls metrics)))
          (is (= (* 2 call-microdollars) (get-in metrics [:spend :microdollars])))))))
  (testing "the environment's budget limit lowers the program's"
    (with-ledger-room :law-fpc-l4-limit
      (fn [room]
        (reset! *calls* [])
        (let [code (sci (call-source granted-model 5) {:models #{granted-model}})
              result (evaluate! room (team code)
                                (env :law-fpc/l4-limit {:limits {:budget-dollars 0.0003}}))
              metrics (get-in result [:attempt-receipt :attempt/metrics])]
          (is (= 2 (count @*calls*)))
          (is (= :budget (:stopped-by metrics)))
          (is (= {:budget-dollars 0.0003} (:limits metrics)))))))
  (testing "a wallet smaller than the program's budget is the budget"
    (with-ledger-room :law-fpc-l4-wallet
      (fn [room]
        (reset! *calls* [])
        (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 100000M}})
        (let [;; the default budget is $0.50; the Run is granted 300 microdollars
              code (sci (call-source granted-model 5) {:models #{granted-model}})
              result (evaluate! room (team code)
                                (env :law-fpc/l4-wallet {:world {:resources {resource/microdollars 300M}}}))
              metrics (get-in result [:attempt-receipt :attempt/metrics])]
          (is (= 2 (count @*calls*)) "the second call spends the wallet; the third is refused")
          (is (= :budget (:stopped-by metrics)))
          (is (true? (experiment/verdict? (:attempt result))))
          (testing "the wallet paid what it held, no more"
            (is (= (- 100000M 300M) (usd room)))))))))

;; ---------------------------------------------------------------------------
;; L5

(deftest l5-the-inputs-id-covers-the-granted-models
  (let [agent (roster/agent (team (sci (call-source granted-model 1) {:models #{granted-model}})) :candidate)
        id #(program/inputs-id (program/run-inputs %))]
    (testing "the inputs name each granted model's registry entry"
      (is (= [{:model granted-model :provider provider-key :pricing {:input 1.0 :output 2.0}}]
             (:models (program/run-inputs agent)))))
    (testing "another model or budget is another candidate; a closed program names no model"
      (let [closed (update agent :agent/program dissoc :models)]
        (is (not (contains? (program/run-inputs closed) :models)))
        (is (not= (id agent) (id closed))))
      (is (not= (id agent) (id (assoc-in agent [:agent/program :models] #{granted-model other-model}))))
      (is (not= (id agent) (id (assoc-in agent [:agent/program :budget-dollars] 0.25)))))
    (testing "a changed registry entry gives another id"
      (let [before (id agent)]
        (registry/register-model! {:id granted-model :provider provider-key
                                   :pricing {:input 3.0 :output 2.0}})
        (is (not= before (id agent)))
        (register-models!)
        (is (= before (id agent))))))
  (testing "an entry that changes while the Run executes leaves it without an inputs id"
    (with-ledger-room :law-fpc-l5
      (fn [room]
        (let [code (sci (call-source granted-model 1) {:models #{granted-model}})
              chat model-chat/chat]
          (with-redefs [model-chat/chat (fn [messages opts]
                                          (registry/register-model!
                                           {:id granted-model :provider provider-key
                                            :pricing {:input 5.0 :output 2.0}})
                                          (chat messages opts))]
            (let [result (evaluate! room (team code) (env :law-fpc/l5 {}))
                  metrics (get-in result [:attempt-receipt :attempt/metrics])]
              (is (= :completed (get-in result [:attempt-receipt :attempt/status])))
              (is (true? (:inputs-drifted? metrics)))
              (is (nil? (:inputs-id metrics))))))))))

;; ---------------------------------------------------------------------------
;; L6

(deftest l6-a-child-cannot-use-its-parents-grant
  (with-memory-room :law-fpc-l6
    (fn [room]
      (let [child-call (str refusal-source
                            "(defn main [_] (refusal #(llm/call \"p\" \"c\" {:model " (pr-str granted-model) "})))")
            closed-child {:id :closed :tools #{} :sandbox #{} :program (sci child-call)}
            granted-child {:id :granted :tools #{} :sandbox #{}
                           :program (sci child-call {:models #{granted-model}})}
            parent (sci (str "(require '[dvergr.agent :as agent])\n"
                             refusal-source
                             "(defn main [_]"
                             " (let [team (-> (agent/roster)"
                             "                (agent/make-agent '" (pr-str closed-child) ")"
                             "                (agent/make-agent '" (pr-str granted-child) "))]"
                             "  {:own (:text (llm/call \"p\" \"c\" {:model " (pr-str granted-model) "}))"
                             "   :closed (:run/value @(agent/result-spin (agent/hire! team :closed {:task :work :settlement :discard})))"
                             "   :granted (refusal #(agent/hire! team :granted {:task :work :settlement :discard}))}))")
                        {:models #{granted-model}})
            result @(program/hire! room (team parent) :candidate {:task :work :settlement :discard})]
        (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error])))
        (testing "the parent's own call is granted"
          (is (= "an answer" (get-in result [:run/value :own]))))
        (testing "a child that declares no models is closed, whatever its parent was granted"
          (is (= :dvergr.sandbox.ns.kb/provider-effects-disallowed (get-in result [:run/value :closed]))))
        (testing "a child that declares models needs a grant of its own that funds them"
          (is (= :dvergr.sandbox.ns.agent/program-ceiling-exceeded (get-in result [:run/value :granted]))))
        (is (= [granted-model] @*calls*) "only the parent called a model")))))

(deftest l6-a-grant-admits-only-its-own-runs-program
  (let [grant (model-grant/grant (random-uuid) [granted-model] (constantly false))]
    (testing "outside the Run's charge scope the grant admits nothing"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"its own Run"
                            (model-grant/model! grant granted-model)))
      (binding [resource/*spend-wallet* (resource/spending nil [:sci-program (random-uuid)])]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"its own Run"
                              (model-grant/model! grant granted-model)))))
    (testing "inside it, the granted models; once the program ended, nothing"
      (binding [resource/*spend-wallet* (model-grant/spending grant nil)]
        (is (= granted-model (model-grant/model! grant granted-model)))
        (model-grant/close! grant)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"its own Run"
                              (model-grant/model! grant granted-model)))))))

;; ---------------------------------------------------------------------------
;; L7

(deftest l7-unfunded-admission-refuses-a-granted-program
  (let [granted (sci (call-source granted-model 1) {:models #{granted-model}})
        roster-of (fn [program] (team program))
        agent (roster/agent (roster-of granted) :candidate)
        experiment-of (fn [team environment]
                        (experiment/make-experiment
                         {:id :law-fpc/experiment
                          :dataset (experiment/make-dataset {:id :law-fpc/data :environments [environment]})
                          :candidates [(roster/agent team :candidate)]}))
        ceiling {:program-kinds #{:echo :scripted :sci} :funded-program-kinds #{:llm}
                 :funded-providers #{provider-key}
                 :experiment-capabilities {:evaluators {(evaluation/evaluator-ref scorer) scorer}
                                           :world-setups {}}}
        funded {resource/microdollars 1000M resource/model-dispatches 4M}]
    (testing "a granted program is a paid candidate"
      (is (true? (roster/paid? agent)))
      (is (false? (roster/paid? (update agent :agent/program dissoc :models))))
      (is (= [provider-key] (authority/agent-providers agent))))
    (testing "a child experiment admits it only with a funded per-cell grant and accounted providers"
      (let [unfunded (env :law-fpc/l7 {})
            paid (env :law-fpc/l7-funded {:world {:resources funded}})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without funded per-cell resources"
                              (admission/plan (roster-of granted) (experiment-of (roster-of granted) unfunded) {} ceiling)))
        (is (map? (admission/plan (roster-of granted) (experiment-of (roster-of granted) paid)
                                  {:resources funded} ceiling)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"accounted native provider"
                              (admission/plan (roster-of granted) (experiment-of (roster-of granted) paid)
                                              {:resources funded} (assoc ceiling :funded-providers #{:openai}))))
        (testing "the same source without models is unpaid"
          (let [closed (sci (call-source granted-model 1))]
            (is (map? (admission/plan (roster-of closed) (experiment-of (roster-of closed) unfunded) {} ceiling)))))))
    (testing "an experiment's subscription meters count the models its programs declare"
      (is (= [{:model granted-model}] (runner/granted-models (roster-of granted))))
      (is (empty? (runner/granted-models (roster-of (sci (call-source granted-model 1))))))
      (is (empty? (runner/metered-providers (runner/granted-models (roster-of granted))))
          "a model on a provider with a bill meters no subscription")
      ;; a registered subscription model; nothing calls it
      (let [subscribed (roster-of (sci (call-source "claude-code-haiku" 1) {:models #{"claude-code-haiku"}}))]
        (is (= #{:claude-code} (runner/metered-providers (runner/granted-models subscribed))))))
    (testing "a host delegation policy bounds the providers of the granted models"
      (let [policy {:tools #{} :sandboxes #{#{}} :providers #{} :program-kinds #{:sci}}]
        (is (thrown? clojure.lang.ExceptionInfo (authority/check-agent! agent {:delegation-policy policy})))
        (is (= agent (authority/check-agent! agent {:delegation-policy (assoc policy :providers #{provider-key})})))))
    (testing "an environment's model-step bound is no limit of a program; its budget is"
      (with-memory-room :law-fpc-l7-limits
        (fn [room]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"model limits"
                                (evaluation/validate-evaluation
                                 room (roster-of granted) :candidate
                                 (env :law-fpc/l7-steps {:limits {:max-model-steps 4}}) scorer)))
          (is (nil? (evaluation/validate-evaluation
                     room (roster-of granted) :candidate
                     (env :law-fpc/l7-budget {:limits {:budget-dollars 0.1}}) scorer)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"model limits"
                                (evaluation/validate-evaluation
                                 room (roster-of (sci (call-source granted-model 1))) :candidate
                                 (env :law-fpc/l7-closed {:limits {:budget-dollars 0.1}}) scorer))))))
    (testing "agent/evaluate from a sandbox admits unfunded candidates only"
      (with-memory-room :law-fpc-l7-evaluate
        (fn [room]
          (let [candidate {:id :granted :tools #{} :sandbox #{} :program granted}
                driver (sci (str "(require '[dvergr.agent :as agent])\n"
                                 refusal-source
                                 "(defn main [_]"
                                 " (let [team (agent/make-agent (agent/roster) '" (pr-str candidate) ")"
                                 "       cell (fn [world] (agent/environment {:id :law-fpc/cell :task 1"
                                 "                                           :verifier {:id :law-fpc/completion :version 1}"
                                 "                                           :world world}))]"
                                 "  [(refusal #(deref (agent/evaluate team (agent/lookup team :granted)"
                                 "                                    (cell {:isolation :ctx :settlement :discard}))))"
                                 "   (refusal #(deref (agent/evaluate team (agent/lookup team :granted)"
                                 "                                    (cell {:isolation :ctx :settlement :discard"
                                 "                                           :resources {\"microUSD\" 1000 \"model-dispatch\" 4}}))))]))"))
                result @(program/hire-in! room room (team driver) :candidate
                                          {:task :work :settlement :discard}
                                          {:delegation-policy {:tools #{} :sandboxes #{#{}} :providers #{provider-key}
                                                               :program-kinds #{:sci :echo :scripted}
                                                               :max-attempts 2 :max-parallelism 1}
                                           :experiment-capabilities {:evaluators {(evaluation/evaluator-ref scorer) scorer}
                                                                     :world-setups {}}})]
            (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error])))
            (is (= [::admission/refused ::admission/refused] (:run/value result)))
            (is (empty? @*calls*))))))))
