(ns dvergr.catalog.run-limits-test
  "The limits that stop a Run, witnessed with fake models (no provider is
   called: `model.chat/chat` is a function of the conversation): the default
   model-step bound and the interpreter version that names it, and how an
   Attempt stopped by a limit is scored and certified (doc/room-workflows.md,
   doc/evaluation-model.md)."
  (:require [dvergr.test-support :as ts]
            [dvergr.agent.experiment.runner :as runner]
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
            [datahike.api :as dh]
            [dvergr.agent.episode :as episode]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.ops :as ops]
            [malli.core :as m]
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
   played by `model`, planned with `plan-opts` (`room-wf/experiment-plan`).
   `funding`: `run!`'s funding options (default: paid into the experiment's
   room by the test's operator, and named as its source)."
  [fs model plan-opts dir & [funding]]
  (let [prev (paths/home)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat model]
        (runner/run! (merge (assoc (room-wf/experiment-plan (room-wf/bundle "competitors" fs)
                                                            (merge {:models ["claude-haiku-4-5"] :timeout-ms 60000}
                                                                   plan-opts))
                                   :dir dir :repetitions 1 :parallelism 1 :experiment-id :run-limits)
                            ;; D8: paid into the experiment's room by the
                            ;; test's operator, and named as its source
                            (or funding
                                {:source :development :amount-dollars 1000.0 :top-up (:top-up (ts/funds))}))))
      (finally
        (paths/set-home! prev)
        (sdb/reset-conn!)))))

(defn- only-receipt [result]
  (let [rs (:receipts result)]
    (is (= 1 (count rs)) (pr-str (:scorecard result)))
    (first rs)))

(def ^:private heavy
  "4000 input and 50 output tokens a call: $0.00425 at Haiku's price, so a $0.01 budget
   is spent after three calls."
  {:input-tokens 4000 :output-tokens 50})

;; ---------------------------------------------------------------------------
;; D8: run! takes its money from a source its caller names

(deftest run-names-its-funding-source-and-leaves-unfunded-cells-for-a-top-up
  (let [dir (home-dir)
        model #(writer-model {:finish-after 1})
        run (fn [funding] (run-experiment! files (model) {} dir funding))
        ;; as `run-experiment!`: the process gets its home back
        at-home (fn [f] (let [prev (paths/home)]
                          (try (f) (finally (paths/set-home! prev) (sdb/reset-conn!)))))]
    (testing "without a source and an amount nothing starts"
      (is (= :dvergr.agent.experiment.funding/no-source
             (try (run {:fault-retries 0}) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
    (testing "an empty development account funds nothing: the cell is unfunded and no Scorecard is persisted"
      (let [r (run {:source :development :amount-dollars 50.0})]
        (is (= 1 (get-in r [:unfunded :cells])))
        (is (zero? (get-in r [:unfunded :available-dollars])))
        (is (pos? (get-in r [:unfunded :short-dollars])))
        (is (empty? (:receipts r)) "nothing ran on credit")
        (is (nil? (get-in r [:scorecard :scorecard/content-id])))
        (is (= "development" (get-in r [:funding :source])))
        (is (= 50.0 (get-in r [:funding :amount-left-dollars])) "nothing was taken of the amount")))
    (testing "after a top-up of the experiment's room the same call runs the cell"
      (let [top (at-home #(runner/top-up! dir {:dollars 50.0 :who "operator" :why "the competitors pilot"}))
            r (run {:source :development :amount-dollars 50.0})
            left (get-in r [:funding :amount-left-dollars])]
        (is (= 50.0 (get-in top [:development :dollars])))
        (is (nil? (:unfunded r)))
        (is (= 1 (count (:receipts r))))
        (is (uuid? (get-in r [:scorecard :scorecard/content-id])))
        (is (< 49.0 left 50.0) "the call took what its cell spent of the amount")))
    (testing "run!'s :top-up pays in before the first cell, once per id"
      (let [id (random-uuid)
            top-up {:id id :dollars 5.0 :who "operator" :why "again"}
            _ (run {:source :development :amount-dollars 50.0 :top-up top-up})
            again (run {:source :development :amount-dollars 50.0 :top-up top-up})
            {:keys [development]} (at-home
                                   #(runner/with-home dir
                                      (fn [daemon]
                                        (ops/invoke daemon dvergr.principal/local-principal
                                                    :room/wallet {:room (:room again)}))))]
        (is (= [50.0 5.0] (mapv :dollars (:top-ups development))) "the same top-up twice paid in once")
        (is (= ["the competitors pilot" "again"] (mapv :why (:top-ups development))))))))

;; Review 2, finding 4: `:max-total-dollars` bounds the whole call. A retry
;; of faulted cells is a job of its own, funded again; it gets what the
;; earlier jobs left of the ceiling, not the ceiling again.
(deftest max-total-dollars-bounds-the-call-across-its-fault-retries
  (let [calls (atom 0)
        ;; answers once, at $0.00425, then loses its connection: a fault
        model (fn [messages _opts]
                (model-provider/before-dispatch!)
                (if (zero? (tool-results messages))
                  (do (swap! calls inc)
                      {:content "" :usage heavy :stop-reason :tool-use
                       :tool-calls [{:id (str "w" (random-uuid)) :name "write_file"
                                     :input {:path "/out/competitors.md" :content answer}}]})
                  (throw (java.io.IOException. "connection reset by peer"))))
        run (fn [max-total]
              (reset! calls 0)
              (run-experiment! files model {:budget-dollars 0.01} (home-dir)
                               {:source :development :amount-dollars 1000.0 :max-total-dollars max-total
                                :top-up (:top-up (ts/funds))}))]
    (testing "a ceiling that covers the cell twice: the faulted cell runs again"
      (let [r (run 0.02)]
        (is (= 2 @calls) "the first job's cell and its retry")
        (is (nil? (:unfunded r)))))
    (testing "a ceiling the first job's spend leaves too little of: the retry's cell is not funded"
      ;; the cell is granted $0.01 and spends $0.00425 before it faults:
      ;; $0.00775 of the $0.012 are left, less than its grant
      (let [r (run 0.012)]
        (is (= 1 @calls) "the retry started no cell: the call took $0.00425 in all, not $0.0085")
        (is (= 1 (get-in r [:unfunded :cells])))
        (is (< 0.0077 (get-in r [:funding :amount-left-dollars]) 0.0078))))))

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
        [r12 r14] (map only-receipt [old new])]
    (is (= 12 (get-in r12 [:attempt/metrics :interpreter-version])))
    (is (= 1.0 (:attempt/reward r12)))
    (testing "the same ExperimentDef, resumed at version 14: its version 12 cell runs again"
      (is (= (:experiment/content-id (:experiment old)) (:experiment/content-id (:experiment new))))
      (is (= 1 (:stale-cells new)))
      (is (= 14 (get-in r14 [:attempt/metrics :interpreter-version])))
      (is (not= (:attempt/id r12) (:attempt/id r14))))
    (testing "and the Scorecard holds the version 14 Attempt only"
      (is (= [(:attempt/id r14)] (mapv :attempt/id (get-in new [:scorecard :scorecard/entries])))))))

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
          ;; a store with a ledger: a candidate that calls models runs on a grant
          room (d/make-room {:id id :ctx (rctx/world) :store (if store (store id) (ts/ledger-store id))})]
      (try
        (when setup (setup room))
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/messages->api-format (fn [messages _ _] messages)
                      model-chat/chat model]
          (spindel/with-world (:ctx room)
            (spindel/value (evaluation/evaluate room team :candidate env evaluator
                                                (ts/granted room team :candidate env (or opts {}))))))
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
      (is (= {:timer :environment :timeout-ms 3000} (:deadline m)))))
  (testing "an environment that names no :timeout-ms: its default, as the evaluation resolved it"
    (let [r (with-redefs [evaluation/default-timeout-ms 3000]
              (evaluate-stop {} {:on-limit :verdict} (counting-model {:delay-ms 300})))
          m (:attempt/metrics r)]
      (is (= :timeout (:stopped-by m)))
      (is (= {:timer :environment :timeout-ms 3000} (:deadline m)))
      (is (= {:kind :model :cause "timed out after 3000 ms"} (:failure m))))))

;; ---------------------------------------------------------------------------
;; What the evaluation owns

(deftest a-caller-cannot-say-which-limit-stopped-an-attempt
  (let [r (evaluate-stop {} {:timeout-ms 60000} (counting-model {:finish-after 1})
                         {:metrics {:stopped-by :budget :deadline {:timer :program :timeout-ms 1} :cell :a}})]
    (is (= :completed (:attempt/status r)))
    (is (not (contains? (:attempt/metrics r) :stopped-by)))
    (is (not (contains? (:attempt/metrics r) :deadline)) "no timer fired: a caller cannot claim one")
    (is (= :a (get-in r [:attempt/metrics :cell])) "the caller's other metrics are kept")))

(deftest the-retired-on-timeout-is-refused
  (is (thrown-with-msg? Exception #":on-timeout is retired: use :on-limit"
                        (stop-env {:timeout-ms 1000 :on-timeout :verdict})))
  (doseq [[retired use] [[:on-timeout :on-limit] [:score-on-timeout :score-on-limit]]]
    (is (thrown-with-msg? Exception (re-pattern (str "cannot declare the retired " retired ": use " use))
                          (evaluation/make-protocol {:id :run-limits/old :run (fn [_] nil)
                                                     :limit-keys #{retired}})))))

(deftest an-op-refuses-a-retired-argument-or-a-bad-budget-before-it-acts
  ;; the op is never authorized, let alone run: the arguments are refused first
  (with-redefs [ops/authorize! (fn [& _] (throw (ex-info "the op was reached" {})))]
    (doseq [[k use] [[:score-on-timeout #"workflow.edn :score-on-limit"]
                     [:score_on_timeout #"workflow.edn :score-on-limit"]
                     [:on-timeout #":limits :on-limit"]]]
      (let [e (try (ops/invoke {} dvergr.principal/local-principal :catalog/benchmark
                               {:workflow "x" :models ["m"] k true})
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (some? e) (str k))
        (is (re-find #"is retired: use" (ex-message e)) (ex-message e))
        (is (re-find use (ex-message e)))))
    (doseq [bad [0.0 -1.0 ##Inf ##NaN]]
      (let [e (try (ops/invoke {} dvergr.principal/local-principal :catalog/start
                               {:workflow "x" :budget-dollars bad})
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (re-find #"budget-dollars must be a positive, finite number" (str (ex-message e))) (str bad))))))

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
  "A protocol whose `:run` is `run`."
  [run]
  (evaluation/make-protocol {:id :run-limits/protocol :version 1 :run run}))

(defn- protocol-env [protocol limits]
  (stop-env limits {:protocol (evaluation/protocol-ref protocol)}))

(deftest receipts-of-two-interpreter-versions-are-not-pooled-for-a-protocol-candidate
  (let [p (protocol-of (fn [_] {:turns 1}))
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
                 (d/make-room {:id :run-limits/protocol-versions :ctx (rctx/world)
                               :store (ts/ledger-store :run-limits/protocol-versions)}))
        run-exp #(with-redefs [providers/ensure-initialized! (constantly nil)]
                   (spindel/with-world (:ctx room)
                     @(experiment/run room team exp {(evaluation/evaluator-ref evaluator) evaluator}
                                      {:protocols {(evaluation/protocol-ref p) p} :resume? true
                                       :funding (ts/funded-plan room team exp)})))]
    (try
      (let [v12 (with-redefs [program/interpreter-version 12] (run-exp))
            v14 (run-exp)
            again (run-exp)]
        (is (= 1 (count (:attempts v12))))
        (is (not-any? :resumed? (:results v14)) "the version 12 cell runs again at version 14")
        (is (every? :resumed? (:results again)) "and the version 14 one is kept")
        (is (not= (set (map :attempt/id (:attempts v12))) (set (map :attempt/id (:attempts v14))))))
      (finally
        (d/close-room! room)
        (sdb/reset-conn!)
        (paths/set-home! prev)))))

(def ^:private protocol-evaluator
  (evaluation/make-evaluator
   {:id :run-limits/stopped :version 1
    :observe (fn [{:keys [default]}] default)
    :verify (fn [_ _] {:checks {:observed? true} :reward 1.0})}))

(defn- protocol-experiment!
  "Run (resuming) the one-cell experiment of `team`'s candidate in the
   protocol `p`'s environment with `limits`, in `room`."
  [room team p limits]
  (let [exp (experiment/make-experiment
             {:id :run-limits/protocol-stop
              :dataset (experiment/make-dataset {:id :run-limits/one
                                                 :environments [(protocol-env p limits)]})
              :candidates (roster/agents team)
              :repetitions 1})]
    (with-redefs [providers/ensure-initialized! (constantly nil)]
      (spindel/with-world (:ctx room)
        @(experiment/run room team exp {(evaluation/evaluator-ref protocol-evaluator) protocol-evaluator}
                         {:protocols {(evaluation/protocol-ref p) p} :resume? true
                          :funding (ts/funded-plan room team exp)})))))

(deftest a-protocol-s-candidate-stops-at-its-step-bound
  (let [seen (atom nil)
        ;; the protocol stops its candidate at the bound it is given
        p (protocol-of (fn [{:keys [max-model-steps]}]
                         (reset! seen max-model-steps)
                         (program/candidate-limit :max-model-steps {:turns max-model-steps})))
        team (candidate-team {:max-model-steps 7})]
    (testing "the bound is the candidate's, the environment's override applied"
      (let [r (:attempt-receipt (evaluate! team (protocol-env p {:timeout-ms 60000 :max-model-steps 5})
                                           stop-evaluator (counting-model {}) {:protocol p}))
            m (:attempt/metrics r)]
        (is (= 5 @seen))
        (is (= :failed (:attempt/status r)))
        (is (= :model-steps (:stopped-by m)))
        (is (= {:kind :model :cause "model-step bound reached" :limit :max-model-steps} (:failure m)))
        (is (= {:turns 5} (:attempt/result r)) "its value so far is the evaluator's")
        (is (experiment/verdict? {:attempt/receipt r}) "a verdict, by default")))
    (testing "without the override, its AgentDef's"
      (evaluate! team (protocol-env p {:timeout-ms 60000}) stop-evaluator (counting-model {}) {:protocol p})
      (is (= 7 @seen)))
    (testing "under :on-limit :fault it is a fault, and a resume runs its cell again"
      (let [prev (paths/home)
            room (do (paths/set-home! (home-dir)) (sdb/reset-conn!)
                     (d/make-room {:id :run-limits/protocol-stop :ctx (rctx/world)
                                   :store (ts/ledger-store :run-limits/protocol-stop)}))]
        (try
          (let [first-run (protocol-experiment! room team p {:timeout-ms 60000 :on-limit :fault})
                again (protocol-experiment! room team p {:timeout-ms 60000 :on-limit :fault})]
            (is (not-any? #(experiment/verdict? %) (:attempts first-run)))
            (is (not-any? :resumed? (:results again)) "the fault's cell runs again"))
          (finally
            (d/close-room! room)
            (sdb/reset-conn!)
            (paths/set-home! prev)))))
    (testing "a protocol that ends on its own terms completes"
      (let [r (:attempt-receipt (evaluate! team (protocol-env (protocol-of (fn [_] {:turns 3})) {:timeout-ms 60000})
                                           stop-evaluator (counting-model {})
                                           {:protocol (protocol-of (fn [_] {:turns 3}))}))]
        (is (= :completed (:attempt/status r)))
        (is (not (contains? (:attempt/metrics r) :stopped-by)))))
    (is (thrown? Exception (program/candidate-limit :budget-dollars {})) "the step bound only")
    (testing "a record made past that check still stops at the step bound, never the budget"
      (let [forged (protocol-of (fn [_] (program/->CandidateLimit :budget-dollars {:turns 1})))
            r (:attempt-receipt (evaluate! team (protocol-env forged {:timeout-ms 60000})
                                           stop-evaluator (counting-model {}) {:protocol forged}))
            m (:attempt/metrics r)]
        (is (= :model-steps (:stopped-by m)))
        (is (= {:kind :model :cause "model-step bound reached" :limit :max-model-steps} (:failure m)))))))

;; ---------------------------------------------------------------------------
;; A persisted Attempt is read as it was written

(defn- ledger-room
  "A Room `id` on a Datahike store, as a daemon's room is."
  [id]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title (name id)})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)}))))

(defn- room-workflow-plan [fs]
  (room-wf/experiment-plan (room-wf/bundle "competitors" fs)
                           {:models ["claude-haiku-4-5"] :timeout-ms 60000}))

(defn- run-room-workflow!
  "Run (resuming) the room workflow `fs` in `room`, its candidates played by
   `model`: the experiment's result."
  [room fs model]
  (let [plan (room-workflow-plan fs)
        exp (runner/experiment-def (assoc (select-keys plan [:benchmark :environments :team :dataset])
                                          :id :competitors))]
    (with-redefs [providers/ensure-initialized! (constantly nil)
                  chat-agent/messages->api-format (fn [messages _ _] messages)
                  model-chat/chat model]
      (spindel/value (runner/run-in room {:capabilities (:capabilities plan) :team (:team plan)
                                          ;; D8: its total paid into the room by the test's
                                          ;; operator, and named as its source
                                          :funding (ts/funded-plan room (:team plan) exp)
                                          :experiment exp})))))

(defn- as-249f41fe
  "Call `f` writing what dvergr 249f41fe wrote: interpreter version 12, and a
   room workflow's EnvironmentDef with `:on-timeout :verdict` where it now
   says `:on-limit :verdict`, then a valid limit (`environment`'s canonical
   form, its content ID over that data)."
  [f]
  (let [canonical @#'environment/environment-definition
        admit @#'evaluation/require-supported-policy!]
    (with-redefs [program/interpreter-version 12
                  environment/make-environment
                  (fn [opts]
                    (canonical (update opts :limits #(-> % (dissoc :on-limit) (assoc :on-timeout :verdict)))))
                  evaluation/require-supported-policy!
                  (fn [definition agent protocol]
                    (admit (update definition :environment/limits dissoc :on-timeout) agent protocol))]
      (f))))

(deftest an-attempt-of-the-old-format-stays-readable-beside-new-work
  (let [prev (paths/home)
        model (writer-model {:finish-after 1})
        room (do (paths/set-home! (home-dir)) (sdb/reset-conn!)
                 (ledger-room :run-limits/old-format))]
    (try
      (let [old (as-249f41fe #(run-room-workflow! room files model))
            [a12] (:attempts old)
            limits12 (get-in a12 [:attempt/environment :environment/limits])]
        (is (= :verdict (:on-timeout limits12)) "written as 249f41fe wrote it")
        (is (= 12 (get-in a12 [:attempt/receipt :attempt/metrics :interpreter-version])))
        (testing "a different experiment at version 14 runs, resuming, in the same Room"
          (let [new (run-room-workflow! room files model)
                [a14] (:attempts new)]
            (is (= 1 (count (:attempts new))) (pr-str (:incomplete new)))
            (is (= 14 (get-in a14 [:attempt/receipt :attempt/metrics :interpreter-version])))
            (is (= 1.0 (get-in a14 [:attempt/receipt :attempt/reward])))))
        (testing "and the old Attempt is read as it was written"
          (let [read (episode/attempt room (:attempt/id a12))]
            (is (= (:attempt/content-id a12) (:attempt/content-id read)))
            (is (= (:attempt/environment a12) (:attempt/environment read)))))
        (testing "new work naming the retired limit is refused"
          (let [{:keys [team capabilities]} (room-workflow-plan files)]
            (is (thrown-with-msg? Exception #":on-timeout is retired: use :on-limit"
                                  (spindel/with-world (:ctx room)
                                    (spindel/value
                                     (evaluation/evaluate room team (:agent/id (first (roster/agents team)))
                                                          (:attempt/environment a12) (:evaluator capabilities)
                                                          {:world-setup (:world-setup capabilities)}))))))))
      (finally
        (d/close-room! room)
        (sdb/reset-conn!)
        (paths/set-home! prev)))))

;; ---------------------------------------------------------------------------
;; What a budget counts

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
        ;; Review 2, finding 14: the calls go down the real money path
        ;; (`ts/reserving-provider`): each reserves its bound before it is
        ;; answered. A candidate call reserves (4000 + 4096) x $1 + 50 x $5
        ;; per million = 8346 microdollars and costs 4250; the summary
        ;; reserves 7000 + 4096 + 1 = 11097 and costs 7000. The $0.016
        ;; grant covers the candidate's first call (11750 left) and the
        ;; summary (4750 left), not the candidate's next call: had the
        ;; summary not been counted, 11750 would have covered it.
        provider (ts/reserving-provider
                  model
                  (fn [_ opts] (if (= (:id summarizer) (:model opts))
                                 {:body-bytes 7000 :max-output 1}
                                 {:body-bytes 4000 :max-output 50})))
        r (try
            (with-redefs [providers/get-provider! (constantly provider)
                          compaction/maybe-compact!
                          ;; compaction is due once the conversation holds a
                          ;; tool result: the summary of it
                          (fn [chat-ctx & {:keys [model provider on-response]}]
                            (when (some #(= :tool-result (:message/role %)) (chat-context/get-messages chat-ctx))
                              (compaction/summarize-messages [] {:model model :provider provider
                                                                 :on-response on-response})))]
              (:attempt-receipt
               (evaluate! (candidate-team {:budget-dollars 0.016 :auto-compact? true
                                           :compaction-model (:id summarizer)})
                          (stop-env {:timeout-ms 60000}) stop-evaluator ts/real-chat nil
                          (fn [_] (registry/ensure-models-loaded!) (registry/register-model! summarizer)))))
            (finally (registry/unregister-model! (:id summarizer))))
        m (:attempt/metrics r)]
    (is (= :budget (:stopped-by m)) (pr-str (:failure m)))
    (is (= 1 @candidate-calls) "the summary spent what was left: the candidate was not called again")
    ;; the exact spend, as before the ledger's spend (it pinned the whole
    ;; grant plus an unpaid rest while the model double reserved nothing)
    (is (= (+ 4250 7000) (get-in m [:spend :microdollars]))
        "the candidate's call and the summary, billed once")
    (is (not (contains? (:spend m) :unpaid-microdollars)) "nothing was spent beyond the grant")
    (is (= 1 (get-in m [:spend :ledger :refused])) "the candidate's next call, which the grant did not cover")
    (is (= {"claude-haiku-4-5" 4250 (:id summarizer) 7000}
           (update-vals (get-in m [:spend :by-model]) :microdollars))
        "each under its own model")
    (is (= {:input 7000 :output 0} (get-in m [:spend :by-model (:id summarizer) :tokens])))))

(deftest a-changed-billed-rate-is-a-changed-cell
  (let [dir (home-dir)
        model (writer-model {:finish-after 1})
        first-run (run-experiment! files model {} dir)
        doubled (-> @registry/registry
                    (update-in ["claude-haiku-4-5" :pricing] update-vals #(* 2 %)))
        again (with-redefs [registry/registry (atom doubled)]
                (run-experiment! files model {} dir))]
    (is (= 1.0 (:attempt/reward (only-receipt first-run))))
    (is (= 1 (:stale-cells again)) "the same ExperimentDef: its cell runs again at the new rate")
    (is (not= (get-in (only-receipt first-run) [:attempt/metrics :inputs-id])
              (get-in (only-receipt again) [:attempt/metrics :inputs-id])))))
