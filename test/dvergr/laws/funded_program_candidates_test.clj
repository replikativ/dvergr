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
   L9 A grant admits one model call at a time: calls a program fans out
      through its tasks cannot pass the budget check together.
   L10 A call that fails on the way to the model ends the Run as a fault,
      whatever the program does with the error; a refusal by the grant is
      the program's own and stays a verdict.
   L11 `:max-model-calls` stops a program that loops over a model priced at
      zero, as a verdict stopped by `:model-steps`; it is part of the
      candidate's identity.

   Also: vision calls go through the grant (each model call counted, the
   Run's cancellation check and room, a failed one a fault), and
   `doc/extract-text`, which calls no model, stops nothing over budget.

   (L8, the catalog, is `dvergr.laws.funded-program-candidates-catalog-test`;
   L12, Claude Code models, `dvergr.laws.funded-program-candidates-cli-test`.)

   No test calls a provider: the models are registry entries on a provider
   key of their own, in a copy of the registry, and
   `dvergr.model.chat/chat` is redefined to answer with fixed usage."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.agent.authority :as authority]
            [dvergr.agent.experiment.funding :as funding]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment-admission :as admission]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.sci-program :as sci-program]
            [dvergr.agent.workspace :as ws]
            [dvergr.catalog.workspace :as files]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox.model-grant :as model-grant]
            [dvergr.test-support :as ts]
            [dvergr.test-world :as tw]
            [hasch.core :as hasch]
            [kontor.governance :as kontor-governance]
            [kontor.resource :as kontor]
            [org.replikativ.spindel.core :as spindel]))

;; ---------------------------------------------------------------------------
;; The fake models

(def granted-model "The model the programs declare." "law-fpc-granted")
(def other-model "A registered model no program declares." "law-fpc-other")
(def free-model "A model priced at zero, as a subscription's is." "law-fpc-free")
(def vision-model "A model that reads images." "law-fpc-vision")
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
                               :pricing {:input 1.0 :output 2.0}}))
  (registry/register-model! {:id free-model :provider provider-key
                             :pricing {:input 0.0 :output 0.0}})
  (registry/register-model! {:id vision-model :provider provider-key
                             :capabilities #{:vision}
                             :pricing {:input 1.0 :output 2.0}}))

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

(defn sci
  "A pinned SCI program running `body` (it defines `main`), with `more`
   merged into the program (`:models`, `:budget-dollars`)."
  ([body] (sci body nil))
  ([body more]
   (merge {:kind :sci :source (str "(ns law.program)\n(require '[llm])\n" body)
           :entrypoint 'law.program/main :args [] :timeout-ms 60000}
          more)))

(defn team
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

(defn with-memory-room
  "`(f room)` in a registered storeless room, closed afterwards."
  [id f]
  (let [room (memory-room id)]
    (try
      (spindel/with-world (:ctx room)
        (rreg/register! room)
        (f room))
      (finally (d/close-room! room)))))

(defn- with-workspace [id f]
  (tw/with-room! {:id id :systems {"room-repo" {:type :repo}}}
    (fn [root]
      (let [room (d/fork-room root {:isolation :ctx :clone-participants? false})]
        (try (spindel/with-world (:ctx room) (f room))
             (finally (d/discard room)))))))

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

(defn with-ledger-room [id f]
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
  "Evaluate `:candidate` of `team` in `environment` in `room`: the result. A
   candidate that calls models runs on a grant (D6): when the environment
   names no resources, the grant an experiment's funding gives the cell
   (`funding/cell-grant`), which the host authorizes in the Room's root."
  [room team environment]
  (let [grant (when-not (get-in environment [:environment/world :resources])
                (some-> (funding/cell-grant (roster/agent team :candidate) environment) :microdollars))]
    (when grant (resource/pay-in! room {:microdollars grant :who "test" :why "a grant"}))
    (spindel/with-world (:ctx room)
      (spindel/value (evaluation/evaluate room team :candidate environment scorer
                                          (cond-> {} grant (assoc :grant {resource/microdollars grant})))))))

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
      (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 100000M}})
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

(defn- reserving
  "Run `f` with model calls on the real money path (review 2, finding 14):
   each call reserves its bound, 4197 microdollars ((1 + 4096) input tokens
   at $1 and 50 output tokens at $2 per million), before the double answers
   it with `usage`, and settles what that costs; a call the wallet does not
   cover is refused before the double is asked. The fixture's double redefines `chat` and
   reserves nothing, so it accepted spend beyond the grant as unpaid."
  [f]
  (let [calls *calls*
        provider (ts/reserving-provider
                  (fn [_messages opts]
                    (swap! calls conj (:model opts))
                    {:content "an answer" :usage usage :model (:model opts)})
                  (fn [_messages _opts] {:body-bytes 1 :max-output 50}))]
    (with-redefs [providers/ensure-initialized! (constantly nil)
                  providers/get-provider! (constantly provider)
                  model-chat/chat ts/real-chat]
      (f))))

(deftest l4-an-exhausted-budget-is-a-verdict
  ;; A budget of $0.0045 covers two calls and not a third: a call reserves
  ;; 4197 microdollars and costs 200, so 4300 are left before the second and
  ;; 4100 before the third.
  (reserving
   (fn []
     (with-ledger-room :law-fpc-l4
       (fn [room]
         (let [;; the third call is refused. The program swallows every
               ;; refusal and goes on; the Run stops all the same.
               code (sci (str "(defn main [_]"
                              " (mapv (fn [i] (try (:text (llm/call \"extract\" (str i) {:model " (pr-str granted-model) "}))"
                              "                    (catch Throwable _ :caught)))"
                              "       (range 5)))")
                         {:models #{granted-model} :budget-dollars 0.0045})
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
           (testing "what it spent before the stop is the Attempt's, and within its grant"
             (is (= 2 (:model-calls metrics)))
             ;; the exact spend, as before the ledger's spend (it pinned
             ;; the whole grant plus an unpaid rest while the double
             ;; reserved nothing): the refused call cost nothing
             (is (= (* 2 call-microdollars) (get-in metrics [:spend :microdollars])))
             (is (not (contains? (:spend metrics) :unpaid-microdollars)) "nothing was spent beyond the grant")
             (is (= 1 (get-in metrics [:spend :ledger :refused])) "the call the grant did not cover")
             (is (= (- 4500 (* 2 call-microdollars)) (get-in metrics [:spend :ledger :returned]))
                 "the rest of the grant went back")))))
     (testing "the environment's budget limit lowers the program's"
       (with-ledger-room :law-fpc-l4-limit
         (fn [room]
           (reset! *calls* [])
           (let [code (sci (call-source granted-model 5) {:models #{granted-model}})
                 result (evaluate! room (team code)
                                   (env :law-fpc/l4-limit {:limits {:budget-dollars 0.0045}}))
                 metrics (get-in result [:attempt-receipt :attempt/metrics])]
             (is (= 2 (count @*calls*)))
             (is (= :budget (:stopped-by metrics)))
             (is (= {:budget-dollars 0.0045} (:limits metrics)))))))))
  ;; Review 3, finding 1: microdollars a cell's environment names are its
  ;; grant as any other, a hard ceiling its calls reserve from. Before, such
  ;; a cell was not money-governed (review 2, finding 6, open then): its
  ;; calls reserved nothing and were charged when they returned, so a wallet
  ;; of 300 microdollars paid two calls of 200. The assertions that pinned
  ;; that are changed: on the real path a call the wallet does not cover is
  ;; refused before it is sent.
  (testing "microdollars the environment names are a hard ceiling too"
    (reserving
     (fn []
       (with-ledger-room :law-fpc-l4-wallet
         (fn [room]
           (reset! *calls* [])
           (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 100000M}})
           (let [;; the default budget is $0.50; the environment gives the
                 ;; Run 4500 microdollars: two calls, as the grant above
                 code (sci (call-source granted-model 5) {:models #{granted-model}})
                 result (evaluate! room (team code)
                                   (env :law-fpc/l4-wallet {:world {:resources {resource/microdollars 4500M}}}))
                 metrics (get-in result [:attempt-receipt :attempt/metrics])]
             (is (= 2 (count @*calls*)) "the third call's bound is not covered: it is refused before it is sent")
             (is (= :budget (:stopped-by metrics)))
             (is (true? (experiment/verdict? (:attempt result))))
             (is (= 1 (get-in metrics [:spend :ledger :refused])))
             (is (= (* 2 call-microdollars) (get-in metrics [:spend :microdollars])))
             (is (not (contains? (:spend metrics) :unpaid-microdollars)))
             (testing "the wallet paid two calls and returned the rest"
               (is (= (- 100000M (* 2 call-microdollars)) (usd room)))))
           (testing "a wallet below one call's bound makes no call"
             (reset! *calls* [])
             (let [code (sci (call-source granted-model 5) {:models #{granted-model}})
                   before (usd room)
                   result (evaluate! room (team code)
                                     (env :law-fpc/l4-small {:world {:resources {resource/microdollars 300M}}}))
                   metrics (get-in result [:attempt-receipt :attempt/metrics])]
               (is (empty? @*calls*) "nothing was sent")
               (is (= :budget (:stopped-by metrics)))
               (is (true? (experiment/verdict? (:attempt result))))
               (is (= before (usd room)) "and nothing was paid")))))))))

;; Review 3, finding 12: a model call a tool makes for an LLM candidate
;; (`llm_call`) reserves from the Run's wallet as the candidate's own calls
;; do. One the wallet does not cover is refused before it starts, and that is
;; the Run's budget stop: the turn ends on it, a verdict that says which
;; limit stopped it. It was: the tool handed the model an error and the Run
;; went on.
(deftest r3-a-tool-s-model-call-the-grant-does-not-cover-stops-the-run-on-its-budget
  (with-ledger-room :law-fpc-llm-call-tool
    (fn [room]
      (let [asked (atom [])
            ;; a model that calls tools, at the granted model's prices
            tool-model "law-fpc-tool-user"
            _ (registry/register-model! {:id tool-model :provider provider-key :capabilities #{:tools}
                                         :pricing {:input 1.0 :output 2.0}})
            ;; the candidate asks for the tool once, and would answer after
            ;; its result; `llm_call` asks with an output limit of 500
            provider (ts/reserving-provider
                      (fn [messages opts]
                        (swap! asked conj (if (= 500 (:max-tokens opts)) :tool :candidate))
                        (cond
                          (= 500 (:max-tokens opts)) {:content "a summary" :usage usage :model (:model opts)}
                          (some #(= :tool-result (or (:role %) (:message/role %))) messages)
                          {:content "done" :usage usage :model (:model opts) :stop-reason :end-turn}
                          :else {:content "" :usage usage :model (:model opts) :stop-reason :tool-use
                                 :tool-calls [{:id "c1" :name "llm_call"
                                               :input {:prompt "Summarize." :content "text" :model granted-model}}]}))
                      ;; the candidate's call reserves 4197 microdollars,
                      ;; the tool's 14097 (5000 output tokens at $2 per million)
                      (fn [_messages opts] {:body-bytes 1 :max-output (if (= 500 (:max-tokens opts)) 5000 50)}))
            llm (roster/make-agent (roster/make-roster {:id :law-fpc-tool})
                                   {:id :candidate :tools #{:llm-call} :sandbox #{}
                                    :model-policy {:provider provider-key :model tool-model}
                                    :program {:kind :llm :max-model-steps 4}})
            run (fn [id microdollars]
                  (reset! asked [])
                  (with-redefs [providers/ensure-initialized! (constantly nil)
                                providers/get-provider! (constantly provider)
                                chat-agent/messages->api-format (fn [messages _ _] messages)
                                model-chat/chat ts/real-chat]
                    (let [result (evaluate! room llm (env id {:world {:resources {resource/microdollars microdollars}}}))]
                      (get-in result [:attempt-receipt :attempt/metrics]))))]
        (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 100000M}})
        (testing "a grant that covers the tool's call: the Run goes on and answers"
          (let [metrics (run :law-fpc/r3-tool-covered 30000M)]
            (is (= [:candidate :tool :candidate] @asked))
            (is (nil? (:stopped-by metrics)))
            (is (nil? (:failure metrics)))
            (is (= (* 3 call-microdollars) (get-in metrics [:spend :microdollars])))))
        (testing "a grant that covers the candidate's calls and not the tool's: a budget stop"
          ;; 10000 less the first call's 200 leaves 9800: enough for another
          ;; call of the candidate (4197), not for the tool's (14097)
          (let [metrics (run :law-fpc/r3-tool-short 10000M)]
            (is (= [:candidate] @asked) "the tool's call was not sent, and the candidate was not asked again")
            (is (= :budget (:stopped-by metrics)))
            (is (= {:kind :model :cause "budget exhausted" :limit :budget-dollars}
                   (select-keys (:failure metrics) [:kind :cause :limit])))
            (is (= 1 (get-in metrics [:spend :ledger :refused])) "the refusal is on the Run's statement")
            (is (= call-microdollars (get-in metrics [:spend :microdollars])) "it paid its one call")
            (is (not (contains? (:spend metrics) :unpaid-microdollars)))))))))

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

;; Review 3 (the owner's rule): this branch changes what a program candidate
;; (`:sci`) is presented with, and nothing an LLM or a protocol candidate is.
;; A cell of those stored before it keeps its inputs id, so a resume keeps
;; the cell; a stored `:sci` cell gets another (the SCI interpreter's own
;; version) and runs again once. What `run-inputs` gave before this branch is
;; written out here: its interpreter version was 13, a model was its registry
;; entry without its id, name and list price model, and a SCI program's
;; inputs were its program data and that version.
(deftest r3-only-program-candidates-get-other-inputs-than-before
  (let [stored-model (fn [id]
                       (let [entry (registry/get-model id)]
                         (merge (dissoc entry :id :name :list-price-of) {:provider (:provider entry) :model id})))
        agent (fn [spec] (roster/agent (roster/make-agent (roster/make-roster {:id :law-fpc-stored})
                                                          (merge {:id :candidate :tools #{} :sandbox #{}} spec))
                                       :candidate))
        subscription "law-fpc-subscription"
        _ (registry/register-model! {:id subscription :provider provider-key :pricing {:input 0.0 :output 0.0}
                                     :list-price-of granted-model})
        id program/inputs-id]
    (is (= 13 program/interpreter-version) "the version stored LLM and protocol cells carry")
    (doseq [model [granted-model subscription]]
      (testing (str "an LLM cell of " model " keeps its inputs id")
        (let [llm (agent {:model-policy {:provider provider-key :model model}
                          :program {:kind :llm :auto-compact? false}})
              now (with-redefs [providers/ensure-initialized! (constantly nil)] (program/run-inputs llm))
              stored {:inputs/kind :llm :interpreter-version 13
                      :prompt-id (:prompt-id now) :tools (:tools now)
                      :model (stored-model model)}]
          (is (= stored now))
          (is (= (id stored) (id now)))))
      (testing (str "a protocol cell of " model " keeps its inputs id")
        (let [protocol (evaluation/make-protocol {:id :law-fpc/stored-protocol :version 1 :run (constantly {})})
              candidate (agent {:model-policy {:provider provider-key :model model} :program {:kind :llm}})
              now (program/run-inputs candidate protocol)
              stored {:inputs/kind :protocol :interpreter-version 13
                      :protocol (:ref protocol) :model (stored-model model)}]
          (is (= stored now))
          (is (= (id stored) (id now))))))
    (testing "what a subscription model is charged as is recorded beside the inputs id, not in it"
      (is (uuid? (program/run-charging-id (agent {:model-policy {:provider provider-key :model subscription}
                                                  :program {:kind :llm :auto-compact? false}}))))
      (is (nil? (program/run-charging-id (agent {:model-policy {:provider provider-key :model granted-model}
                                                 :program {:kind :llm :auto-compact? false}})))))
    (testing "a program candidate's cell does not: it runs again once"
      (doseq [program [(sci "(defn main [_] :done)")
                       (sci (call-source granted-model 1) {:models #{granted-model}})]]
        (let [candidate (agent {:program program})
              now (program/run-inputs candidate)
              stored {:inputs/kind :sci :program (:agent/program candidate) :interpreter-version 13}]
          (is (= stored (dissoc now :sci-interpreter-version :models)) "its program data and the version, as before")
          (is (= program/sci-interpreter-version (:sci-interpreter-version now)))
          (is (not= (id stored) (id now))))))))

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

;; a function value a session kept: the scenario the grant's scope check is for
(deftest l6-a-kept-call-function-serves-no-later-run
  (with-workspace :law-fpc-l6-kept
    (fn [room]
      (let [w (ws/open! room :candidate)
            run! (fn [program]
                   @(program/hire-in! room room (team program) :candidate
                                      {:task :work :workspace (:workspace/id w)} {}))
            call (str "\"p\" \"c\" {:model " (pr-str granted-model) "}")
            keeper (sci (str "(defn main [_] (intern 'user 'kept llm/call) (:text (llm/call " call ")))")
                        {:models #{granted-model}})
            reuse (str refusal-source
                       "(defn main [_] (refusal #((deref (resolve 'user/kept)) " call ")))")
            first-run (run! keeper)
            granted-run (run! (sci reuse {:models #{granted-model}}))
            closed-run (run! (sci reuse))]
        (is (= :completed (:run/status first-run)) (pr-str (select-keys first-run [:run/error])))
        (is (= "an answer" (:run/value first-run)))
        (testing "a later Run of the session, granted the same model, cannot call through it"
          (is (= :completed (:run/status granted-run)) (pr-str (select-keys granted-run [:run/error])))
          (is (= ::model-grant/outside-run (:run/value granted-run))))
        (testing "nor can one that declares no models"
          (is (= ::model-grant/outside-run (:run/value closed-run))))
        (is (= [granted-model] @*calls*) "only the first Run's own call reached a model")))))

(deftest l6-a-funded-granted-child-calls-its-own-models
  (with-ledger-room :law-fpc-l6-funded
    (fn [room]
      (resource/install-unit! room {:symbol resource/model-dispatches :name "Admission" :precision 0})
      (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 100000M
                                                    resource/model-dispatches 16M}})
      (let [child {:id :granted :tools #{} :sandbox #{}
                   :program (sci (str "(defn main [_] (:text (llm/call \"p\" \"c\" {:model " (pr-str granted-model) "})))")
                                 {:models #{granted-model}})}
            parent (sci (str "(require '[dvergr.agent :as agent])\n"
                             "(defn main [_]"
                             " (let [team (agent/make-agent (agent/roster) '" (pr-str child) ")"
                             "       child (agent/hire! team :granted {:task :work :settlement :discard"
                             "                                         :resources {\"microUSD\" 1000 \"model-dispatch\" 2}})]"
                             "  {:value (:run/value @(agent/result-spin child)) :run (agent/run-id child)}))"))
            result @(program/hire! room (team parent) :candidate
                                   {:task :work :settlement :discard
                                    :resources {resource/microdollars 5000M resource/model-dispatches 4M}})
            child-run (get-in result [:run/value :run])
            debit (fn [n] (room-store/-resource-receipt
                           (:store room) (resource/spend-debit-id [:sci-program child-run] n)))]
        (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error])))
        (is (= "an answer" (get-in result [:run/value :value])) "the child called the model it declares")
        (is (= [granted-model] @*calls*))
        (testing "the child's own wallet paid, under the child's charge scope"
          (is (uuid? child-run))
          (is (= call-microdollars
                 (reduce + (map #(long (get-in (debit %) [:resources resource/microdollars] 0)) (range 1 3)))))
          (is (= (kontor/account-ref (resource/run-wallet-id child-run))
                 (kontor/account-ref (:source (debit 1)))))
          (is (= (- 100000M call-microdollars) (usd room)) "the rest of both grants returned"))))))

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
          ;; a candidate that calls models validates with its grant (D6)
          (is (nil? (evaluation/validate-evaluation
                     room (roster-of granted) :candidate
                     (env :law-fpc/l7-budget {:limits {:budget-dollars 0.1}}) scorer
                     {:grant {resource/microdollars 100000M}})))
          (is (= ::evaluation/unfunded-candidate
                 (try (evaluation/validate-evaluation
                       room (roster-of granted) :candidate
                       (env :law-fpc/l7-budget {:limits {:budget-dollars 0.1}}) scorer)
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
              "without one it is refused")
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

;; ---------------------------------------------------------------------------
;; L9

(defn- fan-out-source
  "Source of a `main` that starts `n` tasks, each making one call to the
   granted model as host work (`effect`, a form over `i`), and returns what
   each got: `:answered`, or the `:type` of its refusal."
  [effect n]
  (str "(require '[org.replikativ.spindel.core :refer [task offload await-op]])\n"
       "(defn call [i]"
       " (try (if (:text (llm/call \"extract\" (str i) {:model " (pr-str granted-model) "})) :answered :error)"
       "      (catch Exception e (or (:type (ex-data e)) :threw))))\n"
       "(defn main [_] (let [tasks (mapv (fn [i] (task " effect ")) (range " n "))] (mapv deref tasks)))"))

(deftest l9-a-grant-admits-one-call-at-a-time
  ;; An `await-op` op runs with its task's bindings, the program's: before
  ;; the grant admitted one call at a time, all four calls passed the budget
  ;; check together and spent 800 microdollars of a 300 microdollar budget.
  ;; An `offload` runs without them, outside the Run's charge scope.
  (doseq [[via effect answered refusal]
          [[:await-op "(await-op (fn [ok err] (ok (call i))))" 1 ::model-grant/call-in-flight]
           [:offload "(offload (fn [] (call i)))" 0 ::model-grant/outside-run]]]
    (testing (str "calls fanned out through " (name via))
      (with-ledger-room (keyword (str "law-fpc-l9-" (name via)))
        (fn [room]
          (reset! *calls* [])
          (let [n 4
                calls *calls*
                in-flight (atom 0)
                peak (atom 0)
                together (java.util.concurrent.CountDownLatch. n)
                ;; the budget covers one call and part of the next
                code (sci (fan-out-source effect n) {:models #{granted-model} :budget-dollars 0.0003})]
            ;; a call returns once all `n` are in flight together, or after
            ;; a wait: what a budget check per call cannot see
            (with-redefs [model-chat/chat (fn [_messages opts]
                                            (swap! calls conj (:model opts))
                                            (swap! peak max (swap! in-flight inc))
                                            (.countDown together)
                                            (.await together 1500 java.util.concurrent.TimeUnit/MILLISECONDS)
                                            (swap! in-flight dec)
                                            {:content "an answer" :usage usage :model (:model opts)})]
              (let [result (evaluate! room (team code) (env (keyword "law-fpc" (str "l9-" (name via))) {}))
                    receipt (:attempt-receipt result)
                    metrics (:attempt/metrics receipt)]
                (is (= :completed (:attempt/status receipt)) (pr-str (:failure metrics)))
                (is (= answered @peak) "never two calls in flight")
                (is (= answered (count @calls)) "a refused call reached no model")
                (is (= (cond-> {refusal (- n answered)} (pos? answered) (assoc :answered answered))
                       (frequencies (get-in result [:run/result :run/value]))))
                (is (= answered (:model-calls metrics)))
                (is (<= (get-in metrics [:spend :microdollars] 0) 300) "within the budget")))))))))

(deftest l9-the-grant-is-released-when-a-call-ends
  (let [grant (model-grant/grant (random-uuid) [granted-model] (constantly false) nil {:max-calls 2})
        account #(deref (:account grant))
        refusal #(try (%) :ran (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))]
    (testing "a call that throws does not hold the grant"
      (is (= ::boom (refusal #(model-grant/call! grant (constantly false) (fn [] (throw (ex-info "boom" {:type ::boom})))))))
      (is (false? (:in-flight? (account))))
      (is (= :answer (model-grant/call! grant (constantly false) (constantly :answer)))))
    (testing "a call made inside another is refused, and stops nothing"
      (is (= ::model-grant/call-in-flight
             (model-grant/call! grant (constantly false)
                                #(refusal (fn [] (model-grant/call! grant (constantly false) (constantly :nested)))))))
      (is (nil? (model-grant/stop grant))))
    (testing "the budget check and the call bound are checked holding the grant; either stops the Run"
      (is (= :budget-exceeded (refusal #(model-grant/call! grant (constantly true) (constantly :over)))))
      (is (= :budget-dollars (model-grant/stop grant)))
      (is (false? (:in-flight? (account)))))
    (testing "only a call that enters the provider path counts"
      (is (zero? (model-grant/calls grant)))
      (dotimes [_ 2] (model-grant/call! grant (constantly false) #(model-grant/provider-call! grant)))
      (is (= 2 (model-grant/calls grant)))
      (is (= ::model-grant/call-bound-reached
             (refusal #(model-grant/call! grant (constantly false) (constantly :third))))))
    (testing "what a call may ask for is bounded"
      (is (nil? (model-grant/bounded-max-tokens nil)))
      (is (= 300 (model-grant/bounded-max-tokens 300)))
      (is (= model-grant/max-output-tokens (model-grant/bounded-max-tokens 1000000)))
      (is (thrown? clojure.lang.ExceptionInfo (model-grant/bounded-max-tokens 0))))))

(deftest l9-a-granted-call-takes-the-run-s-options-not-the-program-s
  (with-memory-room :law-fpc-l9-options
    (fn [room]
      (let [seen (atom [])
            code (sci (str "(defn main [_]"
                           " (:text (llm/call \"p\" \"c\" {:model " (pr-str granted-model)
                           " :max-tokens 1000000 :cancel? (fn [] true) :room-id \"elsewhere\""
                           " :execution-mode :agent})))")
                      {:models #{granted-model}})]
        (with-redefs [model-chat/chat (fn [_messages opts]
                                        (swap! seen conj opts)
                                        {:content "an answer" :usage usage :model (:model opts)})]
          (let [result @(program/hire! room (team code) :candidate {:task :work :settlement :discard})
                [opts] @seen]
            (is (= "an answer" (:run/value result)) (pr-str (select-keys result [:run/error])))
            (is (= 1 (count @seen)))
            (is (= model-grant/max-output-tokens (:max-tokens opts)) "its output is bounded")
            (is (false? ((:cancel? opts))) "the cancellation check is the Run's")
            (is (and (string? (:room-id opts)) (not= "elsewhere" (:room-id opts))) "and so is the room")
            (is (nil? (:execution-mode opts)) "a model that is not Claude Code's has no execution mode")))))))

;; ---------------------------------------------------------------------------
;; L10

(deftest l10-a-failed-path-to-the-model-is-a-fault
  (testing "a provider failure the program swallows"
    (with-ledger-room :law-fpc-l10
      (fn [room]
        (let [calls *calls*
              code (sci (str "(defn main [_]"
                             " (let [r (llm/call \"extract\" \"c\" {:model " (pr-str granted-model) "})]"
                             "  (if (:error r) :swallowed (:text r))))")
                        {:models #{granted-model}})]
          (with-redefs [model-chat/chat (fn [_messages opts]
                                          (swap! calls conj (:model opts))
                                          (throw (ex-info "Max retries exceeded" {:status 503})))]
            (let [result (evaluate! room (team code) (env :law-fpc/l10 {}))
                  receipt (:attempt-receipt result)
                  metrics (:attempt/metrics receipt)]
              (is (= [granted-model] @calls))
              (is (= :failed (:attempt/status receipt)) "the Run does not complete on the program's say")
              (is (= :infrastructure (get-in metrics [:failure :kind])))
              (is (nil? (:stopped-by metrics)))
              (is (false? (experiment/verdict? (:attempt result))) "a fault: the cell runs again")
              (is (= 1 (:model-calls metrics)) "the call reached the provider path")))))))
  (testing "a refusal by the grant is the program's own: a verdict"
    (with-ledger-room :law-fpc-l10-refusal
      (fn [room]
        (reset! *calls* [])
        (let [result (evaluate! room (team (sci (call-source other-model 1) {:models #{granted-model}}))
                                (env :law-fpc/l10-refusal {}))
              receipt (:attempt-receipt result)]
          (is (= :failed (:attempt/status receipt)))
          (is (= :program (get-in receipt [:attempt/metrics :failure :kind])))
          (is (true? (experiment/verdict? (:attempt result))))
          (is (empty? @*calls*))))))
  (testing "and one the program handles leaves the Run to complete"
    (with-ledger-room :law-fpc-l10-handled
      (fn [room]
        (reset! *calls* [])
        (let [code (sci (str refusal-source
                             "(defn main [_] (refusal #(llm/call \"p\" \"c\" {:model " (pr-str other-model) "})))")
                        {:models #{granted-model}})
              result (evaluate! room (team code) (env :law-fpc/l10-handled {}))]
          (is (= :completed (get-in result [:attempt-receipt :attempt/status])))
          (is (= ::model-grant/model-not-granted (get-in result [:run/result :run/value])))
          (is (true? (experiment/verdict? (:attempt result)))))))))

;; ---------------------------------------------------------------------------
;; L11

(defn- looping-source
  "Source of a `main` that calls `model` `n` times, whatever a call does."
  [model n]
  (str "(defn main [_]"
       " (dotimes [i " n "]"
       "  (try (llm/call \"extract\" (str i) {:model " (pr-str model) "}) (catch Throwable _ nil)))"
       " :done)"))

(deftest l11-max-model-calls-stops-a-loop-over-an-unpriced-model
  (testing "the call that would exceed the bound stops the Run, as a verdict"
    (with-ledger-room :law-fpc-l11
      (fn [room]
        (let [code (sci (looping-source free-model 10) {:models #{free-model} :max-model-calls 3})
              result (evaluate! room (team code) (env :law-fpc/l11 {}))
              receipt (:attempt-receipt result)
              metrics (:attempt/metrics receipt)]
          (is (= (repeat 3 free-model) @*calls*) "no call past the bound")
          (is (= :failed (:attempt/status receipt)))
          (is (= {:kind :model :limit :max-model-calls} (select-keys (:failure metrics) [:kind :limit])))
          (is (= :model-steps (:stopped-by metrics)))
          (is (= :model-steps (get-in result [:evidence :stopped-by])))
          (is (true? (experiment/verdict? (:attempt result))))
          (is (= 3 (:model-calls metrics)))
          (is (zero? (get-in metrics [:spend :microdollars])) "the budget never saw it")))))
  (testing "without the key the bound is 50"
    (is (= 50 sci-program/default-max-model-calls))
    (with-ledger-room :law-fpc-l11-default
      (fn [room]
        (reset! *calls* [])
        (let [result (evaluate! room (team (sci (looping-source free-model 60) {:models #{free-model}}))
                                (env :law-fpc/l11-default {}))]
          (is (= 50 (count @*calls*)))
          (is (= :model-steps (get-in result [:attempt-receipt :attempt/metrics :stopped-by])))))))
  (testing "the bound is program data: another bound is another candidate"
    (let [agent (roster/agent (team (sci (looping-source free-model 1) {:models #{free-model}})) :candidate)
          bounded (assoc-in agent [:agent/program :max-model-calls] 3)]
      (is (not= (hasch/uuid agent) (hasch/uuid bounded)))
      (is (not= (program/inputs-id (program/run-inputs agent)) (program/inputs-id (program/run-inputs bounded))))))
  (testing "it is a positive integer, of a program that declares models"
    (is (map? (sci-program/validate! (sci "(defn main [_] 1)" {:models #{free-model} :max-model-calls 1}))))
    (doseq [bad [{:max-model-calls 3}
                 {:models #{free-model} :max-model-calls 0}
                 {:models #{free-model} :max-model-calls 2.5}]]
      (is (thrown? clojure.lang.ExceptionInfo (sci-program/validate! (sci "(defn main [_] 1)" bad)))))))

;; ---------------------------------------------------------------------------
;; Vision and documents

(deftest vision-calls-go-through-the-grant
  (with-workspace :law-fpc-vision
    (fn [room]
      (files/seed! room {"/docs/scan.png" "not an image: the model is a stub"
                         "/docs/note.txt" "a note"})
      (let [extract (str "(vision/extract \"/docs/scan.png\" {:model " (pr-str vision-model)
                         " :schema \"total (number)\" :verify-fields [:total]})")
            hire! (fn [body]
                    @(program/hire! room (team (sci (str "(require '[vision] '[doc])\n" refusal-source body)
                                                    {:models #{vision-model}}))
                                    :candidate {:task :work :settlement :discard}))]
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      providers/get-provider (constantly {:config {}})]
          (testing "an extraction with a verified field is two model calls of the Run"
            (let [seen (atom [])]
              (with-redefs [model-chat/chat (fn [_messages opts]
                                              (swap! seen conj opts)
                                              {:content "{\"total\": 42}" :usage usage :model (:model opts)})]
                (let [result (hire! (str "(defn main [_]"
                                         " {:data (:data " extract ")"
                                         "  :note (doc/extract-text \"/docs/note.txt\")"
                                         "  :other (refusal #(vision/describe \"/docs/scan.png\" {:model " (pr-str granted-model) "}))"
                                         "  :default (refusal #(vision/describe \"/docs/scan.png\"))})"))]
                  (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error])))
                  (is (= {:total 42} (get-in result [:run/value :data])))
                  (is (= "a note" (get-in result [:run/value :note])) "a document is read without a model")
                  (is (= [vision-model vision-model] (mapv :model @seen)) "the extraction and the second read")
                  (is (= 2 (get-in result [:run/metrics :model-calls])))
                  (testing "each takes the Run's cancellation check and room"
                    (is (every? #(false? ((:cancel? %))) @seen))
                    (is (every? #(string? (:room-id %)) @seen)))
                  (testing "a vision call names a granted model, as llm/call does"
                    (is (= ::model-grant/model-not-granted (get-in result [:run/value :other])))
                    (is (= ::model-grant/model-not-granted (get-in result [:run/value :default]))))))))
          (testing "a call that fails on the way to the model is a fault, though extract goes on without it"
            (with-redefs [model-chat/chat (fn [_messages _opts] (throw (ex-info "Max retries exceeded" {:status 503})))]
              (let [result (hire! (str "(defn main [_] (:error " extract "))"))]
                (is (= :failed (:run/status result)))
                (is (= :infrastructure (get-in result [:run/metrics :failure :kind])))
                (is (= 1 (get-in result [:run/metrics :model-calls])))))))))))

(deftest doc-extract-text-over-budget-stops-nothing
  (with-ledger-room :law-fpc-doc
    (fn [room]
      (let [;; two calls exhaust the budget; reading a document then is
            ;; refused, and the program, which calls no further model, ends
            code (sci (str "(require '[doc])\n" refusal-source
                           "(defn main [_]"
                           " (dotimes [i 2] (llm/call \"extract\" (str i) {:model " (pr-str granted-model) "}))"
                           " (refusal #(doc/extract-text \"/docs/report.txt\")))")
                      {:models #{granted-model} :budget-dollars 0.0003})
            result (evaluate! room (team code) (env :law-fpc/doc {}))
            receipt (:attempt-receipt result)]
        (is (= :budget-exceeded (get-in result [:run/result :run/value])) "the read is refused over budget")
        (is (= :completed (:attempt/status receipt)) "and stops nothing: no model call was refused")
        (is (nil? (get-in receipt [:attempt/metrics :stopped-by])))))))
