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
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.provider :as model-provider]
            [dvergr.model.providers :as providers]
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
  "A candidate that writes the answer on its first call and reads it back on
   every later one, `delay-ms` before each later call, every call reporting
   `usage`. It ends its turn once the conversation holds `finish-after` tool
   results; without it, never: a limit stops it."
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
                        {:id (str "r" (random-uuid)) :name "read_file"
                         :input {:path "/out/competitors.md"}})]}))))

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
  "4000 input tokens a call: $0.004 at Haiku's list price, so a $0.01 budget
   is spent after three calls."
  {:input-tokens 4000 :output-tokens 50})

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

(defn- evaluate-stop
  "The receipt of an evaluation of an LLM candidate with `program` options,
   played by `model`, in an environment with `limits`."
  [program limits model]
  (let [prev (paths/home)]
    (paths/set-home! (home-dir))
    (sdb/reset-conn!)
    (let [room (d/make-room {:id (keyword "run-limits" (str "stop-" (random-uuid)))
                             :ctx (rctx/world) :store (memory/make)})
          team (roster/make-agent (roster/make-roster)
                                  {:id :candidate :tools #{:clojure-eval}
                                   :model-policy {:provider :anthropic :model "claude-haiku-4-5"}
                                   :program (merge {:kind :llm :auto-compact? false} program)})
          env (environment/make-environment
               {:id :run-limits/stop :task "count"
                :verifier {:id :run-limits/stopped :version 1}
                :limits (merge {:cancel-timeout-ms 2000} limits)
                :world {:isolation :ctx :settlement :discard}})]
      (try
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/messages->api-format (fn [messages _ _] messages)
                      model-chat/chat model]
          (spindel/with-world (:ctx room)
            (:attempt-receipt (spindel/value (evaluation/evaluate room team :candidate env stop-evaluator)))))
        (finally
          (d/close-room! room)
          (sdb/reset-conn!)
          (paths/set-home! prev))))))

(deftest without-on-limit-a-timeout-is-a-fault-and-a-step-or-budget-stop-a-verdict
  (doseq [[stopped-by program limits model unset explicit]
          [[:timeout {} {:timeout-ms 3000} (counting-model {:delay-ms 300}) false :verdict]
           [:model-steps {:max-model-steps 3} {:timeout-ms 60000} (counting-model {}) true :fault]
           [:budget {:budget-dollars 0.01} {:timeout-ms 60000} (counting-model {:usage heavy}) true :fault]]
          [label limits verdict?] [["unset: per cause" limits unset]
                                   [(str "explicit " explicit) (assoc limits :on-limit explicit) (not unset)]]]
    (testing (str (name stopped-by) ", :on-limit " label)
      (let [r (evaluate-stop program limits model)]
        (is (= stopped-by (get-in r [:attempt/metrics :stopped-by])) (pr-str (:attempt/metrics r)))
        (is (= verdict? (experiment/verdict? {:attempt/receipt r}))
            (if verdict? "a verdict: counted against the candidate" "a fault: the cell re-runs"))))))
