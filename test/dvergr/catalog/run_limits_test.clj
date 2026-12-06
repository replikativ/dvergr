(ns dvergr.catalog.run-limits-test
  "The limits that stop a Run, witnessed with fake models (no provider is
   called: `model.chat/chat` is a function of the conversation): what its
   budget counts (doc/agent-programs.md), the default model-step bound and
   the interpreter version that names it, and how an Attempt stopped by a
   limit is scored (doc/room-workflows.md, doc/evaluation-model.md)."
  (:require [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.tools.llm-call]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.catalog.room :as room-wf]
            [dvergr.chat.agent :as chat-agent]
            [clojure.string :as str]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.context :as chat-context]
            [datahike.api :as dh]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.ops :as ops]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.tools :as tools]
            [malli.core :as m]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.provider :as model-provider]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [org.replikativ.spindel.core :as spindel]))

(def ^:private answer "Wato\nPromptQL\nDust\nBuzz\n")

(def ^:private files
  {"workflow.edn" (pr-str {:title "Competitors"
                           :task "Read /docs/market.md and write the products competing with {product}, one per line, to /out/competitors.md."
                           :params {:product "Simmis"}
                           :capture ["/out"]})
   "checker.clj" "(ns competitors.checker (:require [clojure.string :as str]))
                  (defn check [{:keys [files gold]}]
                    (let [text (str/lower-case (get files \"/out/competitors.md\" \"\"))
                          found (filter #(str/includes? text (str/lower-case %)) (:competitors gold))]
                      {:checks {:found-all? (= (count found) (count (:competitors gold)))}
                       :reward (double (/ (count found) (max 1 (count (:competitors gold)))))}))"
   "gold.edn" (pr-str {:competitors ["Wato" "PromptQL" "Dust" "Buzz"]})
   "fixtures/docs/market.md" "Simmis competes with Wato, PromptQL, Dust and Buzz."})

(defn- with-definition [fs f & args]
  (assoc fs "workflow.edn" (pr-str (apply f (read-string (get fs "workflow.edn")) args))))

(defn- tool-results [messages]
  (count (filter #(= :tool-result (or (:role %) (:message/role %))) messages)))

(defn- writer-model
  "A candidate that writes the answer on its first call and a note of its
   own on every later one (each call another: never a repeated call the
   doom-loop guard stops), `delay-ms` before each later call, every call
   reporting `usage`. It ends its turn once the conversation holds
   `finish-after` tool results; without it, never: a limit stops it."
  [{:keys [usage delay-ms finish-after] :or {usage {:input-tokens 800 :output-tokens 50}}}]
  (fn [messages _opts]
    ;; the handoff to the transport, as a provider's send makes it
    (model-provider/before-dispatch!)
    (let [n (tool-results messages)]
      (when (and delay-ms (pos? n)) (Thread/sleep (long delay-ms)))
      (if (and finish-after (>= n finish-after))
        {:content "Done." :tool-calls nil :usage usage :stop-reason :end-turn}
        {:content "" :usage usage :stop-reason :tool-use
         :tool-calls [(if (zero? n)
                        {:id (str "w" (random-uuid)) :name "write_file"
                         :input {:path "/out/competitors.md" :content answer}}
                        {:id (str "n" (random-uuid)) :name "write_file"
                         :input {:path (str "/out/note-" n ".md") :content (str "note " n)}})]}))))

(defn- counting-model
  "A candidate that evaluates `(+ 1 n)` at its n-th call, `delay-ms` before
   each call after the first, every call reporting `usage`. It ends its turn
   at call `finish-after`; without it, never: a limit stops it."
  [{:keys [usage finish-after delay-ms] :or {usage {:input-tokens 800 :output-tokens 50}}}]
  (fn [messages _opts]
    (model-provider/before-dispatch!)
    (let [n (tool-results messages)]
      (when (and delay-ms (pos? n)) (Thread/sleep (long delay-ms)))
      (if (and finish-after (>= n finish-after))
        {:content "Done." :tool-calls nil :usage usage :stop-reason :end-turn}
        {:content "" :usage usage :stop-reason :tool-use
         :tool-calls [{:id (str "e" (random-uuid)) :name "clojure_eval"
                       :input {:code (str "(+ 1 " n ")")}}]}))))

(defn- home-dir []
  (str (System/getProperty "java.io.tmpdir") "/dvergr-run-limits-" (random-uuid)))

(defn- run-experiment!
  "The runner's result for bundle `fs` in the home `dir`, its candidates
   played by `model`, planned with `plan-opts` (`room-wf/experiment-plan`)."
  [fs model plan-opts dir]
  (let [prev (paths/home)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat model]
        (runner/run! (assoc (room-wf/experiment-plan (room-wf/bundle "competitors" fs)
                                                     (merge {:models ["claude-haiku-4-5"] :timeout-ms 60000}
                                                            plan-opts))
                            :dir dir :repetitions 1 :parallelism 1 :experiment-id :run-limits)))
      (finally
        (paths/set-home! prev)
        (sdb/reset-conn!)))))

(defn- only-receipt [result]
  (let [rs (:receipts result)]
    (is (= 1 (count rs)) (pr-str (:scorecard result)))
    (first rs)))

(def ^:private heavy
  "4000 input and 50 output tokens a call: $0.00425 at Haiku's list price
   ($1/M in, $5/M out), so a $0.01 budget is spent after three calls."
  {:input-tokens 4000 :output-tokens 50})

;; ---------------------------------------------------------------------------
;; The budget basis

(def ^:private subscription
  "A subscription model: it bills nothing per call, and its tokens are worth
   Haiku's list price ($1/M input)."
  {:id "test-subscription" :name "Test subscription" :provider :anthropic
   :capabilities #{:tools :system-prompt :streaming} :context 200000 :max-output 32000
   :pricing {:input 0 :output 0} :list-price-of "claude-haiku-4-5"})

(defn- with-subscription [f]
  (registry/ensure-models-loaded!)
  (registry/register-model! subscription)
  (try (f) (finally (registry/unregister-model! (:id subscription)))))

(deftest a-subscription-run-is-bounded-by-its-notional-budget-in-an-evaluation-only
  (with-subscription
    (fn []
      (testing "in an evaluation the budget counts the tokens at list price: it stops"
        (let [r (only-receipt (run-experiment! files (writer-model {:usage heavy})
                                               {:models [(:id subscription)] :budget-dollars 0.01}
                                               (home-dir)))
              m (:attempt/metrics r)]
          (is (= :notional (:budget-basis m)) "the receipt records the basis")
          (is (= {:kind :model :cause "budget exhausted" :limit :budget-dollars}
                 (select-keys (:failure m) [:kind :cause :limit])))
          (is (= :budget (:stopped-by m)))
          (is (= 3 (:model-steps m)))
          (is (zero? (get-in m [:spend :microdollars])) "the bill stays what was paid")
          (is (= 12750 (get-in m [:spend :notional-microdollars]))
              "the receipt's list price is what the budget counted when it stopped")))
      (testing "the same model in an interactive Run counts the bill: it is not stopped"
        (let [room (d/make-room {:id :run-limits/interactive :ctx (rctx/world) :store (memory/make)})
              team (roster/make-agent (roster/make-roster)
                                      {:id :subscriber :tools #{:clojure-eval}
                                       :model-policy {:provider :anthropic :model (:id subscription)}
                                       :program {:kind :llm :budget-dollars 0.01 :auto-compact? false}})]
          (try
            (with-redefs [providers/ensure-initialized! (constantly nil)
                          chat-agent/messages->api-format (fn [messages _ _] messages)
                          model-chat/chat (counting-model {:usage heavy :finish-after 5})]
              (let [result (spindel/with-world (:ctx room)
                             @(program/hire! room team :subscriber {:task "write the list"}))
                    m (:run/metrics result)]
                (is (= :completed (:run/status result)) (pr-str (:failure m)))
                (is (= :billed (:budget-basis m)))
                (is (= 6 (:model-steps m)) "past the three steps its notional budget allows")
                (is (zero? (get-in m [:usage :used])))))
            (finally (d/close-room! room))))))))

(deftest an-explicit-basis-is-part-of-the-agent-and-validated
  (let [agent {:id :a :model-policy {:provider :test :model "stub"}}
        team (fn [program] (roster/make-agent (roster/make-roster) (assoc agent :program program)))]
    (is (= :notional (get-in (roster/agent (team {:kind :llm :budget-basis :notional}) :a)
                             [:agent/program :budget-basis]))
        "in the AgentDef, so in its content id")
    (let [room (d/make-room {:id :run-limits/invalid-basis :ctx (rctx/world) :store (memory/make)})]
      (try
        (is (thrown-with-msg? Exception #":budget-basis"
                              (spindel/with-world (:ctx room)
                                (program/hire! room (team {:kind :llm :budget-basis :list}) :a {:task "x"}))))
        (finally (d/close-room! room))))))

;; ---------------------------------------------------------------------------
;; The default step bound and the interpreter version

(deftest a-run-without-an-explicit-step-limit-stops-at-128
  (let [room (d/make-room {:id :run-limits/default-steps :ctx (rctx/world) :store (memory/make)})
        team (roster/make-agent (roster/make-roster)
                                {:id :busy :model-policy {:provider :test :model "stub"}
                                 :program {:kind :llm :auto-compact? false}})
        calls (atom 0)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn! (fn [_ _] (swap! calls inc) :continue)]
        (let [result (spindel/with-world (:ctx room)
                       @(program/hire! room team :busy {:task "never done"}))]
          (is (= :failed (:run/status result)))
          (is (= 128 @calls (get-in result [:run/metrics :model-steps])))
          (is (= :max-model-steps (get-in result [:run/metrics :failure :limit])))))
      (finally (d/close-room! room)))))

(deftest receipts-of-two-interpreter-versions-are-not-pooled
  (let [dir (home-dir)
        model (writer-model {:finish-after 1})
        old (with-redefs [program/interpreter-version 12]
              (run-experiment! files model {} dir))
        new (run-experiment! files model {} dir)
        [r12 r13] (map only-receipt [old new])]
    (is (= 12 (get-in r12 [:attempt/metrics :interpreter-version])))
    (is (= 1.0 (:attempt/reward r12)))
    (testing "the same ExperimentDef, resumed at version 13: its version 12 cell runs again"
      (is (= (:experiment/content-id (:experiment old)) (:experiment/content-id (:experiment new))))
      (is (= 1 (:stale-cells new)))
      (is (= 13 (get-in r13 [:attempt/metrics :interpreter-version])))
      (is (not= (:attempt/id r12) (:attempt/id r13))))
    (testing "and the Scorecard holds the version 13 Attempt only"
      (is (= [(:attempt/id r13)] (mapv :attempt/id (get-in new [:scorecard :scorecard/entries])))))))

;; ---------------------------------------------------------------------------
;; One rule for an Attempt stopped by a limit

(def ^:private limits
  "Three candidates that write the answer and then run until a limit stops
   them: `[stopped-by status plan-opts model]`."
  [[:timeout :cancelled {:timeout-ms 4000} (writer-model {:delay-ms 300})]
   [:model-steps :failed {:max-model-steps 3} (writer-model {})]
   [:budget :failed {:budget-dollars 0.01} (writer-model {:usage heavy})]])

(deftest an-attempt-stopped-by-any-limit-is-scored-on-its-files-only-under-score-on-limit
  (doseq [[stopped-by status plan-opts model] limits
          [label fs reward] [["without :score-on-limit it scores 0" files 0.0]
                             ["with :score-on-limit the checker scores what it wrote"
                              (with-definition files assoc :score-on-limit true) 1.0]]]
    (testing (str (name stopped-by) ": " label)
      (let [r (only-receipt (run-experiment! fs model plan-opts (home-dir)))
            m (:attempt/metrics r)]
        (is (= status (:attempt/status r)))
        (is (= stopped-by (:stopped-by m)) "the receipt says which limit stopped it")
        (is (= (= :timeout stopped-by) (boolean (:timed-out? m))))
        (is (= :model (get-in m [:failure :kind])) "a room workflow counts it against the candidate")
        (is (= reward (:attempt/reward r)))
        (is (false? (get-in r [:attempt/checks :completed?])))
        (is (true? (get-in r [:attempt/checks :found-all?])) "it had written the answer")))))

(def ^:private stop-evaluator
  (evaluation/make-evaluator
   {:id :run-limits/stopped :version 1
    :observe (fn [{:keys [default]}] default)
    :verify (fn [_ _] {:checks {:observed? true} :reward 0.0})}))

(defn- evaluate!
  "The result of evaluating `:candidate` of `team` in `env` under `evaluator`
   (evaluate `opts`), its model calls answered by `model`
   (`model.chat/chat`), in a fresh home and Room that `setup` (optional)
   prepares; `store` (optional) is the Room's store."
  [team env evaluator model & [opts setup store]]
  (let [prev (paths/home)]
    (paths/set-home! (home-dir))
    (sdb/reset-conn!)
    (let [id (keyword "run-limits" (str "eval-" (random-uuid)))
          room (d/make-room {:id id :ctx (rctx/world) :store (if store (store id) (memory/make))})]
      (try
        (when setup (setup room))
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/messages->api-format (fn [messages _ _] messages)
                      model-chat/chat model]
          (spindel/with-world (:ctx room)
            (spindel/value (evaluation/evaluate room team :candidate env evaluator (or opts {})))))
        (finally
          (d/close-room! room)
          (sdb/reset-conn!)
          (paths/set-home! prev))))))

(defn- candidate-team
  "A team of one LLM `:candidate` with `program` options and `policy`
   (default Haiku 4.5)."
  [program & [policy tools]]
  (roster/make-agent (roster/make-roster)
                     {:id :candidate :tools (or tools #{:clojure-eval})
                      :model-policy (or policy {:provider :anthropic :model "claude-haiku-4-5"})
                      :program (merge {:kind :llm :auto-compact? false} program)}))

(defn- stop-env [limits & [world]]
  (environment/make-environment
   {:id :run-limits/stop :task "count"
    :verifier {:id :run-limits/stopped :version 1}
    :limits (merge {:cancel-timeout-ms 2000} limits)
    :world (merge {:isolation :ctx :settlement :discard} world)}))

(defn- evaluate-stop
  "The receipt of an evaluation of an LLM candidate with `program` options,
   played by `model`, in an environment with `limits`."
  [program limits model & [opts]]
  (:attempt-receipt (evaluate! (candidate-team program) (stop-env limits) stop-evaluator model opts)))

(def ^:private looping-program
  "A SCI program that never returns: its own `:timeout-ms` (5 s; it runs from
   the Run's start, world setup included) stops it."
  {:kind :sci :source "(ns example.program)\n(defn main [_] (loop [] (recur)))"
   :entrypoint 'example.program/main :args [] :timeout-ms 5000})

(defn- evaluate-program-timeout
  "The receipt of an evaluation of `looping-program` in an environment with
   `limits` (a timeout longer than the program's own)."
  [limits]
  (:attempt-receipt
   (evaluate! (roster/make-agent (roster/make-roster)
                                 {:id :candidate :tools #{} :sandbox #{} :program looping-program})
              (stop-env limits) stop-evaluator (fn [& _] (throw (ex-info "no model call" {}))))))

(deftest without-on-limit-a-timeout-is-a-fault-and-a-step-or-budget-stop-a-verdict
  (doseq [[stopped-by program limits model unset explicit]
          [[:timeout {} {:timeout-ms 3000} (counting-model {:delay-ms 300}) false :verdict]
           [:model-steps {:max-model-steps 3} {:timeout-ms 60000} (counting-model {}) true :fault]
           [:budget {:budget-dollars 0.01} {:timeout-ms 60000} (counting-model {:usage heavy}) true :fault]
           [:program-timeout ::sci {:timeout-ms 60000} nil true :fault]]
          [label limits verdict?] [["unset: per cause" limits unset]
                                   [(str "explicit " explicit) (assoc limits :on-limit explicit) (not unset)]]]
    (testing (str (name stopped-by) ", :on-limit " label)
      (let [r (if (= ::sci program)
                (evaluate-program-timeout limits)
                (evaluate-stop program limits model))]
        (is (= stopped-by (get-in r [:attempt/metrics :stopped-by])) (pr-str (:attempt/metrics r)))
        (is (= verdict? (experiment/verdict? {:attempt/receipt r}))
            (if verdict? "a verdict: counted against the candidate" "a fault: the cell re-runs"))))))

(deftest a-program-s-own-timer-is-a-limit-of-the-candidate
  (let [r (evaluate-program-timeout {:timeout-ms 60000})
        m (:attempt/metrics r)]
    (is (= :program-timeout (:stopped-by m)))
    (is (false? (:timed-out? m)) "not the environment's deadline")
    (is (= {:timer :program :timeout-ms 5000} (:deadline m)) "the timer that fired, and how long it was")
    (is (= {:kind :model :cause "timed out after 5000 ms (the program's own :timeout-ms)"} (:failure m)))
    (is (experiment/verdict? {:attempt/receipt r}) "a verdict, by default"))
  (testing "the environment's timeout is still the environment's, a fault by default"
    (let [r (evaluate-stop {} {:timeout-ms 3000} (counting-model {:delay-ms 300}))
          m (:attempt/metrics r)]
      (is (= :timeout (:stopped-by m)))
      (is (true? (:timed-out? m)))
      (is (= {:timer :environment :timeout-ms 3000} (:deadline m))))))

;; ---------------------------------------------------------------------------
;; What the receipt says the attempt cost

(def ^:private banded-subscription
  "A subscription whose tokens are worth Haiku 5.5's: $0.10/M input up to
   100,000 input tokens a request, $0.50/M over."
  {:id "test-subscription-banded" :name "Test subscription (banded)" :provider :anthropic
   :capabilities #{:tools :system-prompt :streaming} :context 200000 :max-output 32000
   :pricing {:input 0 :output 0} :list-price-of "claude-haiku-5-5"})

(deftest the-receipt-s-list-price-is-the-amount-the-budget-counted
  (registry/ensure-models-loaded!)
  (registry/register-model! banded-subscription)
  (try
    (let [team (candidate-team {} {:provider :anthropic :model (:id banded-subscription)})
          r (:attempt-receipt (evaluate! team (stop-env {:timeout-ms 60000}) stop-evaluator
                                         (counting-model {:usage {:input-tokens 60000 :output-tokens 0}
                                                          :finish-after 1})))
          spend (get-in r [:attempt/metrics :spend])]
      (is (= :completed (:attempt/status r)))
      (testing "two 60,000-token calls, each in the lower band, as the budget counted them"
        (is (= 12000 (:notional-microdollars spend))
            "not 120,000 tokens priced as one request in the upper band ($0.06)")
        (is (= 12000 (get-in spend [:by-model (:id banded-subscription) :notional-microdollars])))
        (is (zero? (:microdollars spend)))))
    (finally (registry/unregister-model! (:id banded-subscription)))))

;; ---------------------------------------------------------------------------
;; A notional budget needs a list price

(defn- hire-deferred [model-def model]
  (let [room (d/make-room {:id (keyword "run-limits" (str "admit-" (random-uuid)))
                           :ctx (rctx/world) :store (memory/make)})
        team (candidate-team {} {:provider :anthropic :model model})]
    (when model-def (registry/register-model! model-def))
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)]
        (spindel/with-world (:ctx room)
          (program/hire! room team :candidate {:task "count" :settlement :deferred})))
      (finally
        (when model-def (registry/unregister-model! (:id model-def)))
        (d/close-room! room)))))

(deftest a-notional-run-of-a-model-without-a-list-price-is-refused
  (registry/ensure-models-loaded!)
  (let [unpriced {:id "test-unpriced" :name "Unpriced" :provider :anthropic
                  :capabilities #{:tools} :pricing {:input 0 :output 0}}]
    (doseq [[label model-def model message]
            [["a model that bills nothing and names no list price" unpriced "test-unpriced"
              #"test-unpriced has no price and names no :list-price-of"]
             ["a list price model that is not registered"
              (assoc unpriced :id "test-dangling" :list-price-of "no-such-model") "test-dangling"
              #"test-dangling names list price model no-such-model, which is not registered"]
             ["a model that is not registered" nil "no-such-candidate"
              #"no-such-candidate is not registered"]]]
      (testing label
        (is (thrown-with-msg? Exception message (hire-deferred model-def model)))
        (try (hire-deferred model-def model)
             (catch Exception e
               (is (= ::program/unpriced-notional-model (:type (ex-data e))))
               (is (= model (:model (ex-data e)))))))))
  (testing "a model free by intent (`:free? true`) is admitted"
    (let [r (:attempt-receipt
             (evaluate! (candidate-team {} {:provider :anthropic :model "test-free"})
                        (stop-env {:timeout-ms 60000}) stop-evaluator
                        (counting-model {:finish-after 1})
                        nil
                        (fn [_] (registry/register-model! {:id "test-free" :name "Free" :provider :anthropic
                                                           :capabilities #{:tools} :pricing {:input 0 :output 0}
                                                           :free? true}))))]
      (registry/unregister-model! "test-free")
      (is (= :completed (:attempt/status r)))))
  (testing "a billed Run of it is admitted: its budget counts the bill"
    (let [room (d/make-room {:id :run-limits/billed-unpriced :ctx (rctx/world) :store (memory/make)})
          team (candidate-team {} {:provider :anthropic :model "no-such-candidate"})]
      (try
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/messages->api-format (fn [messages _ _] messages)
                      model-chat/chat (counting-model {:finish-after 1})]
          (is (= :completed (:run/status (spindel/with-world (:ctx room)
                                           @(program/hire! room team :candidate {:task "count"}))))))
        (finally (d/close-room! room))))))

;; ---------------------------------------------------------------------------
;; The pricing a budget counts is an input

(deftest the-list-price-a-budget-counts-is-part-of-the-inputs
  (registry/ensure-models-loaded!)
  (let [reference {:id "test-list-price" :name "List price" :provider :anthropic
                   :capabilities #{:tools} :pricing {:input 1 :output 5}}
        agent (roster/agent (candidate-team {} {:provider :anthropic :model (:id subscription)}) :candidate)
        id #(with-redefs [providers/ensure-initialized! (constantly nil)]
              (program/inputs-id (program/run-inputs agent)))]
    (try
      (registry/register-model! reference)
      (registry/register-model! (assoc subscription :list-price-of (:id reference)))
      (let [a (id)]
        (registry/register-model! (assoc reference :pricing {:input 3 :output 15}))
        (let [b (id)]
          (is (not= a b) "the reference's price changed: the same budget goes less far")
          (registry/register-model! (assoc subscription :list-price-of "claude-haiku-4-5"))
          (is (not= b (id)) "another reference")))
      (finally
        (registry/unregister-model! (:id reference))
        (registry/unregister-model! (:id subscription))))))

;; ---------------------------------------------------------------------------
;; Compaction spends the same budget

(def ^:private summarizer
  {:id "test-summarizer" :name "Test summarizer" :provider :anthropic
   :capabilities #{:tools} :pricing {:input 1 :output 1}})

(deftest a-compaction-summary-is-counted-before-the-candidate-is-called-again
  (let [candidate-calls (atom 0)
        candidate (counting-model {:usage heavy})
        ;; the summarizer is asked without tools; 7,000 tokens at $1/M
        model (fn [messages opts]
                (if (= (:id summarizer) (:model opts))
                  {:content "summary" :usage {:input-tokens 7000 :output-tokens 0} :stop-reason :end-turn}
                  (do (swap! candidate-calls inc) (candidate messages opts))))
        r (with-redefs [compaction/maybe-compact!
                        ;; compaction is due once the conversation holds a
                        ;; tool result: the summary of it
                        (fn [chat-ctx & {:keys [model provider on-response]}]
                          (when (some #(= :tool-result (:message/role %)) (chat-context/get-messages chat-ctx))
                            (compaction/summarize-messages [] {:model model :provider provider
                                                               :on-response on-response})))]
            (:attempt-receipt
             (evaluate! (candidate-team {:budget-dollars 0.01 :auto-compact? true
                                         :compaction-model (:id summarizer)})
                        (stop-env {:timeout-ms 60000}) stop-evaluator model nil
                        (fn [_] (registry/ensure-models-loaded!) (registry/register-model! summarizer)))))
        m (:attempt/metrics r)]
    (registry/unregister-model! (:id summarizer))
    (is (= :budget (:stopped-by m)) (pr-str (:failure m)))
    (is (= 1 @candidate-calls) "the summary spent what was left: the candidate was not called again")
    (testing "the summary is the summarizer's, on the same counter"
      (is (= 4250 (get-in m [:spend :by-model "claude-haiku-4-5" :notional-microdollars])))
      (is (= 7000 (get-in m [:spend :by-model (:id summarizer) :notional-microdollars])))
      (is (= 11250 (get-in m [:spend :notional-microdollars]))))))

;; ---------------------------------------------------------------------------
;; The budget tool reads what the budget counts

(deftest the-budget-tool-reports-the-notional-balance
  (let [chat (chat-context/create-chat-context {:budget-dollars 0.5 :budget-basis :notional
                                                :execution-context (rctx/world) :with-sci? false})]
    (chat-context/account-tokens! chat :input-tokens 1000 {:model "test-subscription" :cost 0 :notional-cost 490000})
    (let [budget-tool (:execute (tools/get-tool "budget"))
          check (budget-tool {:operation "check"} {:chat-ctx chat})
          breakdown (budget-tool {:operation "breakdown"} {:chat-ctx chat})]
      (is (= 10000 (get-in check [:metadata :status :remaining])) "$0.49 of $0.50 counted")
      (is (re-find #"Counted at list price; billed so far: \$0\.0000" (:content check)))
      (is (re-find #"Billed cost by resource" (:content breakdown))))))

;; ---------------------------------------------------------------------------
;; What the evaluation owns

(deftest a-caller-cannot-say-which-limit-stopped-an-attempt
  (let [r (evaluate-stop {} {:timeout-ms 60000} (counting-model {:finish-after 1})
                         {:metrics {:stopped-by :budget :cell :a}})]
    (is (= :completed (:attempt/status r)))
    (is (not (contains? (:attempt/metrics r) :stopped-by)))
    (is (= :a (get-in r [:attempt/metrics :cell])) "the caller's other metrics are kept")))

(deftest the-retired-on-timeout-is-refused
  (is (thrown-with-msg? Exception #":on-timeout is retired: use :on-limit"
                        (stop-env {:timeout-ms 1000 :on-timeout :verdict})))
  (is (thrown-with-msg? Exception #"cannot declare the retired :on-timeout"
                        (evaluation/make-protocol {:id :run-limits/old :run (fn [_] nil)
                                                   :limit-keys #{:on-timeout}}))))

(deftest an-op-s-budget-is-positive-and-finite
  (doseq [[op args] [[:catalog/benchmark {:workflow "x" :models ["m"]}]
                     [:catalog/start {:workflow "x"}]
                     [:workflow/attempt {:room "r" :task "t"}]]]
    (testing (str op)
      (is (m/validate (ops/malli-schema op) (assoc args :budget-dollars 0.5)))
      (doseq [bad [0.0 -1.0 ##Inf ##NaN]]
        (is (not (m/validate (ops/malli-schema op) (assoc args :budget-dollars bad))) (str bad)))
      (is (map? (ops/input-schema op)) "it still projects to JSON Schema"))))

;; ---------------------------------------------------------------------------
;; An environment protocol's candidate

(defn- protocol-of
  "A protocol whose `:run` is `run`, its candidate's `:budget` kept in `seen`."
  [seen run]
  (evaluation/make-protocol
   {:id :run-limits/protocol :version 1
    :run (fn [{:keys [budget] :as ctx}] (reset! seen budget) (run ctx))}))

(defn- protocol-env [protocol limits]
  (stop-env limits {:protocol (evaluation/protocol-ref protocol)}))

(deftest a-protocol-s-candidate-has-the-run-s-budget-and-a-typed-stop
  (let [seen (atom nil)
        p (protocol-of seen (fn [{:keys [budget]}]
                              (program/candidate-limit :max-model-steps {:turns (:max-model-steps budget)})))
        team (candidate-team {:max-model-steps 7 :budget-dollars 0.02})
        receipt (fn [limits]
                  (:attempt-receipt (evaluate! team (protocol-env p limits) stop-evaluator
                                               (counting-model {}) {:protocol p})))]
    (let [r (receipt {:timeout-ms 60000})
          m (:attempt/metrics r)]
      (is (= {:max-model-steps 7 :dollars 0.02 :basis :notional} @seen)
          "resolved once by the Run, at the evaluation's basis")
      (is (= :failed (:attempt/status r)))
      (is (= :model-steps (:stopped-by m)))
      (is (= :notional (:budget-basis m)))
      (is (= {:kind :model :cause "model-step bound reached" :limit :max-model-steps} (:failure m)))
      (is (= {:turns 7} (:attempt/result r)) "its value so far is the evaluator's")
      (is (experiment/verdict? {:attempt/receipt r}) "a verdict, by default"))
    (testing "explicit :on-limit :fault"
      (is (not (experiment/verdict? {:attempt/receipt (receipt {:timeout-ms 60000 :on-limit :fault})}))))
    (testing "a protocol that ends on its own terms completes"
      (let [p (protocol-of seen (fn [_] {:turns 3}))
            r (:attempt-receipt (evaluate! team (protocol-env p {:timeout-ms 60000}) stop-evaluator
                                           (counting-model {}) {:protocol p}))]
        (is (= :completed (:attempt/status r)))
        (is (not (contains? (:attempt/metrics r) :stopped-by)))))))

(deftest receipts-of-two-interpreter-versions-are-not-pooled-for-a-protocol-candidate
  (let [p (protocol-of (atom nil) (fn [_] {:turns 1}))
        evaluator (evaluation/make-evaluator
                   {:id :run-limits/stopped :version 1
                    :observe (fn [{:keys [default]}] default)
                    :verify (fn [_ _] {:checks {:observed? true} :reward 1.0})})
        team (candidate-team {})
        env (protocol-env p {:timeout-ms 60000})
        exp (experiment/make-experiment
             {:id :run-limits/protocol-versions
              :dataset (experiment/make-dataset {:id :run-limits/one :environments [env]})
              :candidates (roster/agents team)
              :repetitions 1})
        prev (paths/home)
        room (do (paths/set-home! (home-dir)) (sdb/reset-conn!)
                 (d/make-room {:id :run-limits/protocol-versions :ctx (rctx/world) :store (memory/make)}))
        run-exp #(with-redefs [providers/ensure-initialized! (constantly nil)]
                   (spindel/with-world (:ctx room)
                     @(experiment/run room team exp {(evaluation/evaluator-ref evaluator) evaluator}
                                      {:protocols {(evaluation/protocol-ref p) p} :resume? true})))]
    (try
      (let [v12 (with-redefs [program/interpreter-version 12] (run-exp))
            v13 (run-exp)
            again (run-exp)]
        (is (= 1 (count (:attempts v12))))
        (is (not-any? :resumed? (:results v13)) "the version 12 cell runs again at version 13")
        (is (every? :resumed? (:results again)) "and the version 13 one is kept")
        (is (not= (set (map :attempt/id (:attempts v12))) (set (map :attempt/id (:attempts v13))))))
      (finally
        (d/close-room! room)
        (sdb/reset-conn!)
        (paths/set-home! prev)))))

;; ---------------------------------------------------------------------------
;; Delegated work draws from the attempt's allowance

(defn- subtask? [messages]
  (some #(and (= :user (or (:role %) (:message/role %)))
              (str/includes? (str (or (:content %) (:message/content %))) "SUBTASK"))
        messages))

(defn- delegating-model
  "The candidate hands its work to a child (`spawn_agent`) at its first call
   and then evaluates as `counting-model` does; the child, which never ends
   on its own, evaluates. Every call reports `heavy` usage."
  []
  (let [work (counting-model {:usage heavy})]
    (fn [messages opts]
      (if (and (not (subtask? messages)) (zero? (tool-results messages)))
        (do (model-provider/before-dispatch!)
            {:content "" :usage heavy :stop-reason :tool-use
             :tool-calls [{:id (str "s" (random-uuid)) :name "spawn_agent"
                           :input {:task "SUBTASK: count" :profile "worker" :budget 0.5}}]})
        (work messages opts)))))

(defn- ledger-store
  "A Datahike store for Room `id` that keeps conserved resources."
  [id]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title (name id)})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      (datahike-store/make conn))))

(defn- funded [room]
  (resource/install-unit! room {:symbol resource/model-dispatches :precision 0})
  (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 10000000M
                                                      resource/model-dispatches 10000M}}))

(deftest a-delegate-draws-from-the-attempt-s-allowance
  (with-subscription
    (fn []
      (let [policy {:provider :anthropic :model (:id subscription)}
            env (stop-env {:timeout-ms 60000}
                          {:resources {resource/microdollars 5000000M resource/model-dispatches 1000M}})
            receipt (fn [tools model]
                      (:attempt-receipt
                       (evaluate! (candidate-team {:budget-dollars 0.01} policy tools)
                                  env stop-evaluator model nil funded ledger-store)))
            delegated (receipt #{:spawn-agent :clojure-eval} (delegating-model))
            alone (receipt #{:clojure-eval} (counting-model {:usage heavy}))]
        (testing "the child's list-priced calls spend the candidate's $0.01: the attempt stops at its budget"
          (let [m (:attempt/metrics delegated)]
            (is (= :budget (:stopped-by m)) (pr-str (:failure m)))
            (is (= 1 (:model-steps m)) "the candidate's one call handed the work over")
            (is (= 12750 (get-in m [:spend :notional-microdollars]))
                "its call and its child's two, as the allowance counted them")
            (is (= 12750 (get-in m [:spend :by-model (:id subscription) :notional-microdollars])))
            (is (zero? (get-in m [:spend :microdollars])))))
        (testing "a candidate doing the same work itself stops at the same amount"
          (let [m (:attempt/metrics alone)]
            (is (= :budget (:stopped-by m)))
            (is (= 3 (:model-steps m)))
            (is (= 12750 (get-in m [:spend :notional-microdollars])))))))))
