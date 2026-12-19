(ns dvergr.benchmarks.candidate-bound-test
  "The candidate's model-step bound in the multi-turn benchmark protocols
   (BIRD, SpreadsheetBench, AutomationBench): a candidate allowed one step
   that queries first and submits second is stopped before its second model
   call (`program/candidate-limit`), keeps what it did as evidence, and under
   `:on-limit :fault` is a fault a resume runs again; the protocol's own
   `:max-turns` stays an ordinary ending. No dataset, checkout or provider:
   the data each protocol reads and the AutomationBench service are fakes."
  (:require [dvergr.agent.experiment.funding :as funding]
            [dvergr.test-support :as ts]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.roster :as roster]
            [dvergr.benchmarks.automationbench.provider :as ab]
            [dvergr.benchmarks.automationbench.sidecar :as sc]
            [dvergr.benchmarks.bird.provider :as bird]
            [dvergr.benchmarks.spreadsheetbench.provider :as sheets]
            [dvergr.benchmarks.spreadsheetbench.experiment :as sheets-experiment]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [org.replikativ.spindel.core :as spindel])
  (:import (org.apache.poi.xssf.usermodel XSSFWorkbook)))

(defn- twice!
  "The experiment of `team`'s candidates in `env` run, then resumed:
   `[first again]` (`experiment/run` results)."
  [team env {:keys [evaluator protocol world-setup]}]
  (let [prev (paths/home)
        _ (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-candidate-bound-" (random-uuid)))
        _ (sdb/reset-conn!)
        ;; a store with a ledger: the candidates run on grants
        room-id (keyword "candidate-bound" (str "room-" (random-uuid)))
        room (d/make-room {:id room-id :ctx (rctx/world) :store (ts/ledger-store room-id)})
        exp (experiment/make-experiment
             {:id :candidate-bound/experiment
              :dataset (experiment/make-dataset {:id :candidate-bound/one :environments [env]})
              :candidates (roster/agents team)
              :repetitions 1})
        run! #(spindel/with-world (:ctx room)
                @(experiment/run room team exp {(evaluation/evaluator-ref evaluator) evaluator}
                                 (cond-> {:protocols {(evaluation/protocol-ref protocol) protocol}
                                          :funding (funding/plan team exp {})
                                          :resume? true}
                                   world-setup (assoc :world-setups {(evaluation/world-setup-ref world-setup)
                                                                     world-setup}))))]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)]
        [(run!) (run!)])
      (finally
        (d/close-room! room)
        (sdb/reset-conn!)
        (paths/set-home! prev)))))

(defn- only-attempt [result]
  (let [as (:attempts result)]
    (is (= 1 (count as)))
    (first as)))

(defn- check-stopped
  "A run's Attempt stopped by the candidate's bound under `:on-limit :fault`,
   before its second model call (`seen`: the calls made), and rerun."
  [[first-run again] seen]
  (let [a (only-attempt first-run)
        r (:attempt/receipt a)]
    (is (= :failed (:attempt/status r)))
    (is (= :model-steps (get-in r [:attempt/metrics :stopped-by])))
    (is (= :max-model-steps (get-in a [:attempt/evidence :result :termination])))
    (is (not (experiment/verdict? a)) "a fault under :on-limit :fault")
    (is (not-any? :resumed? (:results again)) "a resume runs its cell again")
    (is (= 2 @seen) "one model call a run: the submitting second is never made")
    a))

(defn- check-own-end
  "A run's Attempt ended by the protocol's own `:max-turns`: an ordinary
   completion, kept by a resume."
  [[first-run again]]
  (let [a (only-attempt first-run)
        r (:attempt/receipt a)]
    (is (= :completed (:attempt/status r)))
    (is (= :max-turns (get-in a [:attempt/evidence :result :termination])))
    (is (not (contains? (:attempt/metrics r) :stopped-by)))
    (is (experiment/verdict? a))
    (is (every? :resumed? (:results again)))
    a))

;; ---------------------------------------------------------------------------
;; BIRD

(def ^:private question
  {:db-id "toy" :question-id 1 :question "How many rows?" :evidence "" :sql "SELECT 1"
   :difficulty "simple"})

(defn- query-then-submit
  "A BIRD candidate that queries on its first step and submits on its second,
   counting its calls in `seen`."
  [seen]
  (fn [_question]
    (let [steps (atom 0)]
      (fn [_request]
        (swap! seen inc)
        (let [n (swap! steps inc)]
          {:content "" :tool-calls [{:id (str "c" n) :name (if (= 1 n) "query" "submit")
                                     :arguments {:query "SELECT COUNT(*) FROM t"}}]})))))

(deftest a-bird-candidate-stops-at-its-step-bound
  (with-redefs-fn {#'bird/schema-text (constantly "CREATE TABLE t (x INTEGER)")
                   #'bird/run-query (constantly {:rows [[1]]})
                   #'bird/gold-rows (constantly [[1]])}
    #(let [team (bird/candidate-roster [{:id :one :model "claude-code-sonnet" :engine :sqlite}])]
       (testing "one step, under :on-limit :fault"
         (let [seen (atom 0)
               caps (bird/capabilities [question] {:agent-generate (query-then-submit seen)})
               env (bird/environment-def question caps {:timeout-ms 60000 :max-model-steps 1 :on-limit :fault})
               a (check-stopped (twice! team env caps) seen)]
           (is (= [{:query "SELECT COUNT(*) FROM t" :error nil}] (get-in a [:attempt/evidence :queries]))
               "what it did before the bound is its evidence")))
       (testing "the protocol's own :max-turns"
         (let [seen (atom 0)
               caps (bird/capabilities [question] {:agent-generate (query-then-submit seen)})]
           (check-own-end (twice! team (bird/environment-def question caps {:timeout-ms 60000 :max-turns 1})
                                  caps)))))))

;; ---------------------------------------------------------------------------
;; SpreadsheetBench

(defn- workbook-file
  "An .xlsx with 1 in Sheet1!A1."
  []
  (let [f (io/file (System/getProperty "java.io.tmpdir") (str "candidate-bound-" (random-uuid) ".xlsx"))]
    (with-open [wb (XSSFWorkbook.)
                out (io/output-stream f)]
      (-> wb (.createSheet "Sheet1") (.createRow 0) (.createCell 0) (.setCellValue 1.0))
      (.write wb out))
    f))

(defn- read-then-submit
  "A SpreadsheetBench candidate that reads on its first step and writes and
   submits on its second, counting its calls in `seen`."
  [seen]
  (fn [_task]
    (let [steps (atom 0)]
      (fn [_request]
        (swap! seen inc)
        (if (= 1 (swap! steps inc))
          {:content "" :tool-calls [{:id "r" :name "read" :arguments {:range "'Sheet1'!A1:B1"}}]}
          {:content "" :tool-calls [{:id "w" :name "write" :arguments {:cells [{:cell "'Sheet1'!B1" :value 2}]}}
                                    {:id "s" :name "submit" :arguments {}}]})))))

(deftest a-spreadsheetbench-candidate-stops-at-its-step-bound
  (let [f (workbook-file)
        task {:id (str "toy-" (random-uuid)) :type "Cell-Level Manipulation" :instruction "Put 2 in B1."
              :answer-position "B1" :init (str f) :golden (str f)}
        team (sheets/candidate-roster [{:id :one :model "claude-code-sonnet"}])]
    (try
      (testing "one step, under :on-limit :fault"
        (let [seen (atom 0)
              caps (sheets/capabilities [task] {:agent-generate (read-then-submit seen)})
              env (sheets/environment-def task caps {:timeout-ms 60000 :max-model-steps 1 :on-limit :fault})
              a (check-stopped (twice! team env caps) seen)]
          (is (= 1 (get-in a [:attempt/evidence :episode :model-steps])))
          (is (re-find #"A1 = 1" (pr-str (get-in a [:attempt/evidence :transcript])))
              "what it read before the bound is its evidence")))
      (testing "the protocol's own :max-turns"
        (let [seen (atom 0)
              caps (sheets/capabilities [task] {:agent-generate (read-then-submit seen)})]
          (check-own-end (twice! team (sheets/environment-def task caps {:timeout-ms 60000 :max-turns 1})
                                 caps))))
      (finally (io/delete-file f true)))))

;; A search over episodes is one candidate Run: its particles share one
;; allowance, each call taken from it before it is made

(deftest a-spreadsheetbench-search-shares-one-step-allowance
  (let [f (workbook-file)
        task {:id (str "toy-" (random-uuid)) :type "Cell-Level Manipulation" :instruction "Put 2 in B1."
              :answer-position "B1" :init (str f) :golden (str f)}
        calls (atom 0)
        ;; every particle reads seven times and submits on its eighth call:
        ;; four of them would make 32 calls
        generate (fn [_task]
                   (fn [{:keys [messages]}]
                     (swap! calls inc)
                     (let [t (count (filter #(= :assistant (:role %)) messages))]
                       (if (< t 7)
                         {:content "" :tool-calls [{:id (str "r" t) :name "read" :arguments {:range "'Sheet1'!A1:A1"}}]}
                         {:content "" :tool-calls [{:id "s" :name "submit" :arguments {}}]}))))
        caps (sheets/capabilities [task] {:agent-generate generate
                                          :run-episode (#'sheets-experiment/search-episode
                                                        {:particles 4 :twist :none :reward :none} nil)})
        ;; the roster's bound: 30 steps
        team (sheets/candidate-roster [{:id :one :model "claude-code-sonnet"}])]
    (try
      (let [[first-run _] (twice! team (sheets/environment-def task caps {:timeout-ms 120000}) caps)
            a (only-attempt first-run)]
        (is (<= @calls 30) "the search's calls, every particle's, within the candidate's 30")
        (is (= :model-steps (get-in a [:attempt/receipt :attempt/metrics :stopped-by])))
        (is (= :max-model-steps (get-in a [:attempt/evidence :result :termination])))
        (is (= 30 (get-in a [:attempt/evidence :episode :search :model-steps])))
        (is (experiment/verdict? a) "a verdict, by default"))
      (finally (io/delete-file f true)))))

;; ---------------------------------------------------------------------------
;; AutomationBench

(def ^:private ab-tools
  [{"type" "function"
    "function" {"name" "api_search" "description" "Search the API."
                "parameters" {"type" "object" "properties" {"query" {"type" "string"}}}}}])

(defmacro ^:private with-fake-service
  "`body` with the AutomationBench service faked: one task, every call
   answered `ok` and moving the world's digest on, every world half graded."
  [& body]
  `(with-redefs [sc/shared! (constantly ::service)
                 sc/revision (constantly (:revision sc/upstream))
                 sc/start (fn [& _#] {"at" 1000 "digest" "d0" "world" "{}" "tools" ab-tools
                                      "prompt" [{"role" "system" "content" "Do the task."}
                                                {"role" "user" "content" "Mark the deal won."}]})
                 sc/call (fn [_# _# _# {n# :n}] {"world" "{}" "digest" (str "d" (inc n#)) "content" "ok"
                                                 "at" (+ 1000 n#)})
                 sc/replay (fn [_# _# _# {calls# :calls}] {"world" "{}" "digest" (str "d" (count calls#))})
                 sc/grade (constantly {"partial_credit" 0.5 "passed" false "assertions" []})]
     ~@body))

(def ^:private ab-task {"domain" "simple" "id" "1" "contract" "c"})

(defn- search-then-reply
  "An AutomationBench reference candidate that searches on its first step and
   replies on its second, counting its calls in `seen`."
  [seen]
  (fn [_task]
    (let [steps (atom 0)]
      (fn [_request]
        (swap! seen inc)
        (if (= 1 (swap! steps inc))
          {:content "" :tool-calls [{:id "c" :name "api_search" :arguments {"query" "deal"}}]}
          {:content "Marked it won." :tool-calls []})))))

(deftest an-automationbench-candidate-stops-at-its-step-bound
  (with-fake-service
    (testing "the reference loop: one step, under :on-limit :fault"
      (let [seen (atom 0)
            caps (ab/capabilities {:agent-generate (search-then-reply seen)})
            env (ab/environment-def ab-task caps {:timeout-ms 60000 :max-model-steps 1 :on-limit :fault})
            a (check-stopped (twice! (ab/candidate-roster [{:id :one :model "claude-code-sonnet"}]) env caps)
                             seen)]
        (is (= ["api_search"] (mapv :name (get-in a [:attempt/evidence :calls])))
            "the call it made before the bound is its evidence")))
    (testing "Dvergr's loop: one step, under :on-limit :fault"
      (let [seen (atom 0)
            caps (ab/capabilities {})
            env (ab/environment-def ab-task caps {:timeout-ms 60000 :max-model-steps 1 :on-limit :fault})
            usage {:input-tokens 10 :output-tokens 5}]
        (with-redefs [chat-agent/messages->api-format (fn [messages _ _] messages)
                      model-chat/chat (fn [messages _]
                                        (swap! seen inc)
                                        ;; a search first, a reply once it has the search's result
                                        (if (not-any? #(= :tool-result (or (:role %) (:message/role %))) messages)
                                          {:content "" :usage usage :stop-reason :tool-use
                                           :tool-calls [{:id (str "c" (random-uuid)) :name "api_search"
                                                         :input {:query "deal"}}]}
                                          {:content "Marked it won." :usage usage :tool-calls []}))]
          (let [team (ab/candidate-roster [{:id :dv :model "claude-code-sonnet" :harness :dvergr}])
                a (check-stopped (twice! team env caps) seen)]
            (is (= ["api_search"] (mapv :name (get-in a [:attempt/evidence :calls]))))))))
    (testing "the protocol's own :max-turns"
      (let [seen (atom 0)
            caps (ab/capabilities {:agent-generate (search-then-reply seen)})
            a (check-own-end (twice! (ab/candidate-roster [{:id :one :model "claude-code-sonnet"}])
                                     (ab/environment-def ab-task caps {:timeout-ms 60000 :max-turns 1})
                                     caps))]
        (is (= 0.5 (get-in a [:attempt/receipt :attempt/reward])))))))

(deftest every-environment-refuses-a-retired-limit
  ;; each projects the limits it is given: the retired key would be lost
  (with-fake-service
    (doseq [[label env] [["BIRD" #(bird/environment-def question (bird/capabilities [question] {}) %)]
                         ["SpreadsheetBench" #(sheets/environment-def {:id "t"} (sheets/capabilities [] {}) %)]
                         ["AutomationBench" #(ab/environment-def ab-task (ab/capabilities {}) %)]]]
      (testing label
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #":on-timeout is retired"
                              (env {:on-timeout :verdict})))))))
