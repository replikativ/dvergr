(ns dvergr.catalog.room-run-test
  "The `room-run` shell is a client of the room path: the bundle goes into a
   room of a dvergr home through room_write, the benchmark runs through
   catalog_benchmark, the report comes from experiment_report. Nothing is
   written beside the home's stores, and running again resumes."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.tools.cli :as cli]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.catalog.room :as room-wf]
            [dvergr.catalog.room-run :as room-run]
            [dvergr.catalog.room-test :as room-test]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.model.api.claude-code :as claude-code]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.principal]
            [dvergr.ops :as ops]
            [dvergr.room.store :as store]
            [dvergr.substrate.log :as log]
            [dvergr.substrate.paths :as paths]
            [dvergr.test-support]))

(defn- tmp [prefix]
  ;; The CLI writes observations from its own working directory.
  (.getAbsolutePath (io/file (System/getProperty "java.io.tmpdir") (str prefix (random-uuid)))))

(defn- bundle-dir
  "The test bundle as a directory, as `room-run` is given one."
  []
  (let [dir (io/file (tmp "dvergr-room-run-bundle-") "competitors")]
    (doseq [[p t] room-test/files]
      (let [f (io/file dir p)] (io/make-parents f) (spit f t)))
    (str dir)))

(defn- writer
  "Writes `answer` on an attempt's first call, ends the turn on its second;
   counts its calls."
  [calls answer]
  (fn [messages _]
    (swap! calls inc)
    (if (not-any? #(= :tool-result (or (:role %) (:message/role %))) messages)
      {:content "" :tool-calls [{:id (str "w" (random-uuid)) :name "write_file"
                                 :input {:path "/out/competitors.md" :content answer}}]
       :usage {:input-tokens 800 :output-tokens 50} :stop-reason :tool-use}
      {:content "Done." :tool-calls nil :usage {:input-tokens 900 :output-tokens 5} :stop-reason :end-turn})))

(defn- broken [_ _] (throw (ex-info "Max retries exceeded" {:status 503})))

(defn- bench!
  "D8: the benchmark's money is paid into its room by the test's operator
   and named as its source (`dvergr.test-support/funds`), unless `:funding`
   gives the funding options (`{}`: none)."
  [model b home & {:as opts}]
  (with-redefs [providers/ensure-initialized! (constantly nil)
                chat-agent/messages->api-format (fn [messages _ _] messages)
                model-chat/chat model]
    (room-run/benchmark! b (merge (get opts :funding (dvergr.test-support/funds))
                                  {:home home :models ["claude-haiku-4-5"] :repetitions 2 :timeout-ms 60000}
                                  (dissoc opts :funding)))))

(defn- loose-files
  "Files and directories under `dir` named like the old side channels."
  [dir]
  (->> (file-seq (io/file dir))
       (filter #(#{"report.md" "artifacts"} (.getName ^java.io.File %)))
       (mapv str)))

(deftest a-bundle-directory-runs-in-a-room-of-its-home
  (let [prev (paths/home)
        dir (bundle-dir)
        before (into {} (map (juxt str slurp)) (filter #(.isFile ^java.io.File %) (file-seq (io/file dir))))
        home (tmp "dvergr-room-run-home-")
        calls (atom 0)
        b (room-wf/read-dir dir)
        first-run (bench! (writer calls "Wato\nPromptQL\nDust\nBuzz\n") b home)]
    (testing "scored by the bundle's checker, through the ops"
      (is (zero? (:failed-cells first-run)) (pr-str (dissoc (:job first-run) :result)))
      (is (= "competitors" (:room first-run)))
      (is (= 1.0 (get-in first-run [:scorecard :scorecard/summary 0 :reward-mean])))
      (is (= 4 @calls)))
    (testing "the report is the room's, with the frontier"
      (is (str/starts-with? (:report first-run) "# Competitors"))
      (is (str/includes? (:report first-run) "## Frontier"))
      (is (str/includes? (:report first-run) "| 2 | 2 (100%)")))
    (testing "nothing is written beside the home's stores, nor into the bundle"
      (is (= [] (loose-files home)))
      (is (= before (into {} (map (juxt str slurp)) (filter #(.isFile ^java.io.File %) (file-seq (io/file dir)))))))
    (testing "the process gets its home back"
      (is (= prev (paths/home))))
    (testing "running again resumes: no cell runs again"
      (let [again (bench! (writer calls "nothing") b home)]
        (is (= 4 @calls))
        (is (= (:experiment first-run) (:experiment again)))
        (is (some? (get-in again [:job :result :scorecard])) "the fully resumed job names its Scorecard")
        (is (= (get-in first-run [:job :result :scorecard]) (get-in again [:job :result :scorecard])))
        (is (= 1.0 (get-in again [:scorecard :scorecard/summary 0 :reward-mean])))))
    (testing "another library version is another experiment: nothing resumes into it"
      (let [bumped (with-redefs [runner/library-versions (constantly {"org.replikativ/spindel" "9.9.9"})]
                     (bench! (writer calls "Wato\nPromptQL\nDust\nBuzz\n") b home))]
        (is (not= (:experiment first-run) (:experiment bumped)))
        (is (= 8 @calls) "its cells ran")))
    (testing "the report reads back through experiment_report, and the bundle is in the room"
      (runner/with-home home
        (fn [daemon]
          (let [{:keys [markdown complete]} (ops/invoke daemon dvergr.principal/local-principal :experiment/report {:room "competitors"})]
            (is complete)
            (is (str/includes? markdown "## Frontier")))
          (is (= (get room-test/files "checker.clj")
                 (:text (ops/invoke daemon dvergr.principal/local-principal :room/read {:room "competitors"
                                                                                        :path "workflows/competitors/checker.clj"})))))))
    (testing "a file of the bundle that became a directory syncs"
      (runner/with-home home
        (fn [daemon]
          (room-run/sync-bundle! daemon "competitors" "competitors" (assoc room-test/files "fixtures/notes" "a file"))
          (room-run/sync-bundle! daemon "competitors" "competitors" (assoc room-test/files "fixtures/notes/a.md" "now a directory"))
          (is (= "now a directory" (:text (ops/invoke daemon dvergr.principal/local-principal :room/read {:room "competitors"
                                                                                                          :path "workflows/competitors/fixtures/notes/a.md"})))))))
    (testing "and a directory that became a file again, across a reopened home"
      (runner/with-home home
        (fn [daemon]
          (room-run/sync-bundle! daemon "competitors" "competitors" (assoc room-test/files "fixtures/deep/er/a.md" "nested"))))
      (runner/with-home home
        (fn [daemon]
          (room-run/sync-bundle! daemon "competitors" "competitors" (assoc room-test/files "fixtures/deep" "a file again"))
          (is (= "a file again" (:text (ops/invoke daemon dvergr.principal/local-principal :room/read {:room "competitors"
                                                                                                       :path "workflows/competitors/fixtures/deep"})))))))
    (testing "a file removed from the bundle is removed from the room"
      (let [smaller (room-wf/bundle "competitors" (dissoc room-test/files "gold.edn"))]
        (runner/with-home home
          (fn [daemon]
            (room-run/sync-bundle! daemon "competitors" "competitors" (:files smaller))
            (is (thrown? Exception (ops/invoke daemon dvergr.principal/local-principal :room/read {:room "competitors"
                                                                                                   :path "workflows/competitors/gold.edn"})))))))))

(deftest faulted-cells-run-again-on-resume
  (let [home (tmp "dvergr-room-run-home-")
        b (room-wf/bundle "competitors" room-test/files)
        calls (atom 0)
        failed (bench! broken b home :repetitions 1 :fault-retries 0)]
    (is (= 1 (:failed-cells failed)))
    (is (nil? (:scorecard failed)))
    (is (str/includes? (:report failed) "**Incomplete:**") (:report failed))
    (let [done (bench! (writer calls "Wato\nPromptQL\nDust\nBuzz\n") b home :repetitions 1)]
      (is (zero? (:failed-cells done)))
      (is (= (:experiment failed) (:experiment done)) "the same experiment, resumed")
      (is (= 2 @calls) "only the faulted cell ran")
      (is (= 1.0 (get-in done [:scorecard :scorecard/summary 0 :reward-mean]))))))

;; Review 2, finding 4: `max-total-dollars` bounds the whole call. A retry of
;; faulted cells is a job of its own; it gets what the earlier jobs left of
;; the ceiling, not the ceiling again.
(deftest max-total-dollars-bounds-the-benchmark-across-its-fault-retries
  (let [b (room-wf/bundle "competitors" room-test/files)
        calls (atom 0)
        ;; answers once, at $0.00105, then loses its connection: a fault
        model (fn [messages _]
                (if (not-any? #(= :tool-result (or (:role %) (:message/role %))) messages)
                  (do (swap! calls inc)
                      {:content "" :tool-calls [{:id (str "w" (random-uuid)) :name "write_file"
                                                 :input {:path "/out/competitors.md" :content "Wato"}}]
                       :usage {:input-tokens 800 :output-tokens 50} :stop-reason :tool-use})
                  (throw (ex-info "Max retries exceeded" {:status 503}))))
        run (fn [max-total]
              (reset! calls 0)
              (bench! model b (tmp "dvergr-room-run-home-") :repetitions 1 :fault-retries 1
                      :budget-dollars 0.01 :max-total-dollars max-total))]
    (testing "a ceiling that covers the cell twice: the faulted cell runs again"
      (let [r (run 0.02)]
        (is (= 2 @calls) "the first job's cell and its retry")
        (is (not= "unfunded" (get-in r [:job :reason])))))
    (testing "a ceiling the first job's spend leaves too little of: the retry's cell is not funded"
      ;; the cell is granted $0.01 and spends $0.00105 before it faults:
      ;; $0.00945 of the $0.0105 are left, less than its grant
      (let [r (run 0.0105)]
        (is (= 1 @calls) "the retry started no cell")
        (is (= "unfunded" (get-in r [:job :reason])))
        (is (= 1 (get-in r [:job :result :unfunded :cells])))))))

;; Review 3, finding 2: what a job took of the amount is read from its
;; statement. A statement that cannot be read confirms nothing, so the job
;; counts as having taken all it was given: the amount is not granted again.
(deftest an-amount-is-not-granted-again-when-its-first-use-cannot-be-confirmed
  (let [b (room-wf/bundle "competitors" room-test/files)
        calls (atom 0)
        ;; answers once, at $0.00105, then loses its connection: a fault
        model (fn [messages _]
                (if (not-any? #(= :tool-result (or (:role %) (:message/role %))) messages)
                  (do (swap! calls inc)
                      {:content "" :tool-calls [{:id (str "w" (random-uuid)) :name "write_file"
                                                 :input {:path "/out/competitors.md" :content "Wato"}}]
                       :usage {:input-tokens 800 :output-tokens 50} :stop-reason :tool-use})
                  (throw (ex-info "Max retries exceeded" {:status 503}))))
        ;; an amount that covers the cell's grant of $0.01 twice
        run (fn []
              (reset! calls 0)
              (bench! model b (tmp "dvergr-room-run-home-") :repetitions 1 :fault-retries 1 :budget-dollars 0.01
                      :funding (assoc (dvergr.test-support/funds) :amount-dollars 0.02)))]
    (testing "a statement that says what the first job took: the retry gets the rest of the amount"
      (run)
      (is (= 2 @calls) "the first job's cell and its retry"))
    (testing "a statement that cannot be read: the first job counts as having taken the whole amount"
      (with-redefs-fn {#'ops/run-spend-data (fn [_ _] {:available false :reason "the ledger could not be read"})}
        (fn []
          (let [r (run)]
            (is (= 1 @calls) "no second job was granted the amount again")
            (is (= 1 (get-in r [:job :result :failed-cells])) "the faulted cell stays faulted: running again resumes it")))))
    (testing "nor a statement without what the wallet was granted and returned"
      (with-redefs-fn {#'ops/run-spend-data (fn [_ _] {:available true})}
        (fn []
          (run)
          (is (= 1 @calls)))))))

(deftest an-old-experiment-directory-is-refused
  (let [home (tmp "dvergr-room-run-old-")]
    (.mkdirs (io/file home "artifacts"))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"old layout"
                          (room-run/benchmark! (room-wf/bundle "competitors" room-test/files)
                                               {:home home :models ["claude-haiku-4-5"]})))
    (is (= ["artifacts"] (mapv #(.getName ^java.io.File %) (.listFiles (io/file home)))) "left as it was")))

(deftest options-cross-the-op-or-are-refused
  (let [home (tmp "dvergr-room-run-home-")
        b (room-wf/bundle "competitors" room-test/files)
        calls (atom 0)]
    (testing "a judge function or a granted tier cannot cross catalog_benchmark"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not through catalog_benchmark"
                            (room-run/benchmark! b {:home home :models ["claude-haiku-4-5"] :judge-fn identity}))))
    (testing "params, prompt and parallelism reach the experiment"
      (let [{:keys [scorecard]} (bench! (writer calls "Wato\nPromptQL\nDust\nBuzz\n") b home
                                        :params {:product "Acme"} :prompt "You list competitors." :parallelism 2)
            exp (:scorecard/experiment scorecard)]
        (is (str/includes? (pr-str (get-in exp [:experiment/dataset :dataset/environments])) "competing with Acme"))
        (is (= (map :candidate/agent-content-id
                    (:experiment/candidates
                     (runner/experiment-def (assoc (room-wf/experiment-plan b {:models ["claude-haiku-4-5"]
                                                                               :prompt "You list competitors."})
                                                   :id :any))))
               (map :candidate/agent-content-id (:experiment/candidates exp)))
            "the candidate is the one with that prompt")))))

(def ^:private case-files
  {"workflow.edn" (pr-str {:title "Sums" :task "Answer /docs/q.txt in /out/a.txt." :capture ["/out"]})
   "checker.clj" "(ns s) (defn check [{:keys [files gold]}] (let [ok (= (:a gold) (get files \"/out/a.txt\"))] {:checks {:right? ok} :reward (if ok 1.0 0.0)}))"
   "cases/one/gold.edn" (pr-str {:a "2"}) "cases/one/fixtures/docs/q.txt" "1+1"
   "cases/two/gold.edn" (pr-str {:a "4"}) "cases/two/fixtures/docs/q.txt" "2+2"})

(deftest a-case-selection-by-id-faults-and-resumes
  (let [home (tmp "dvergr-room-run-home-")
        b (room-wf/bundle "sums" case-files)
        failed (bench! broken b home :repetitions 1 :fault-retries 0 :cases ["two"])]
    (is (= 1 (:failed-cells failed)) "one selected case, one cell")
    (is (str/includes? (:report failed) "**Incomplete:**"))))

(deftest retry-receipts-cannot-hide-a-cell-with-unpredicted-inputs
  (let [home (tmp "dvergr-room-run-home-")
        b (room-wf/bundle "competitors" room-test/files)
        calls (atom 0)]
    ;; Each attempt earns a verdict for inputs other than those admitted.
    ;; Two attempts across a retry still leave exactly one unfinished cell.
    (with-redefs [dvergr.agent.experiment/inputs-id (constantly (random-uuid))]
      (let [r (bench! (writer calls "Wato") b home :repetitions 1)]
        (is (= 4 @calls))
        (is (nil? (:scorecard r)))
        (is (= 1 (:failed-cells r) (get-in r [:job :result :failed-cells])))))))

(deftest refused-cells-are-not-retried-with-a-fresh-allowance
  (let [home (tmp "dvergr-room-run-home-")
        b (room-wf/bundle "competitors" room-test/files)
        asked (atom 0)
        benchmarks (atom 0)
        calls (atom 0)
        invoke ops/invoke]
    (with-redefs [runner/admit-for (fn [& _] (fn [_] (swap! asked inc) {:reason "allowance reached"}))
                  ops/invoke (fn [d p k args] (when (= :catalog/benchmark k) (swap! benchmarks inc)) (invoke d p k args))]
      (let [r (bench! (writer calls "Wato") b home)]
        (is (= "refused" (get-in r [:job :reason])) (pr-str (:job r)))
        (is (pos? @asked))
        (is (= 1 @benchmarks) "no second catalog_benchmark: it would grant a fresh share")
        (is (zero? @calls))
        (is (= 2 (:failed-cells r)))))))

(deftest a-bundle-of-more-files-than-a-listing-reads-is-read-back-whole
  ;; a workspace listing reads at most `max-files` (500): with it at 3, the
  ;; bundle (six files) is still read whole, else it would lose cases and
  ;; still score
  (let [home (tmp "dvergr-room-run-home-")
        b (room-wf/bundle "sums" case-files)]
    (with-redefs-fn {#'dvergr.catalog.workspace/max-files 3}
      (fn []
        (let [r (room-run/benchmark! b {:home home :check? true})]
          (is (= (str (:id b)) (get-in r [:calibration :bundle]))))
        (runner/with-home home
          (fn [daemon]
            (let [room (ops/resolve-room daemon "sums")]
              (is (= 3 (count (dvergr.catalog.workspace/read-tree room "/workflows/sums")))
                  "an ordinary listing stops at its bound"))))))
    (testing "a second run writes nothing: the room already holds the bundle"
      (let [writes (atom 0)
            invoke ops/invoke]
        (with-redefs [ops/invoke (fn [d p k a] (when (= :room/write k) (swap! writes inc)) (invoke d p k a))]
          (room-run/benchmark! b {:home home :check? true}))
        (is (zero? @writes))))))

(deftest a-bundle-that-cannot-be-listed-whole-is-not-read
  (let [home (tmp "dvergr-room-run-home-")
        list-dir muschel.fs/list-dir]
    (runner/with-home home
      (fn [daemon]
        (ops/invoke daemon dvergr.principal/local-principal :room/create {:title "Sums" :slug "sums"})
        (room-run/sync-bundle! daemon "sums" "sums" case-files)
        (let [r (ops/resolve-room daemon "sums")]
          (with-redefs [muschel.fs/list-dir (fn [fs path]
                                              (if (str/includes? (str path) "cases/two")
                                                (throw (ex-info "listing failed" {}))
                                                (list-dir fs path)))]
            (is (thrown-with-msg? Exception #"listing failed"
                                  (room-wf/bundle-files r "sums")))))))))

(def ^:private fake-claude
  ;; `claude -p` as far as a room workflow sees it: it launches the MCP relay
  ;; its --mcp-config names (with that config's env), lists the tools,
  ;; writes the answer through write_file, and reports a result
  "#!/usr/bin/env bb
(require '[cheshire.core :as json] '[babashka.process :as p])
(def args *command-line-args*)
(when (some #{\"--version\"} args) (println \"2.1.999 (Claude Code)\") (System/exit 0))
(defn opt [f] (second (drop-while #(not= % f) args)))
(slurp *in*)
(when-let [cfg (get-in (json/parse-string (opt \"--mcp-config\")) [\"mcpServers\" \"dvergr\"])]
  (let [proc (p/process (into [(get cfg \"command\")] (get cfg \"args\")) {:extra-env (get cfg \"env\") :err :inherit})
        w (java.io.PrintWriter. (:in proc) true)
        r (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc)))
        rpc (fn [id method params]
              (.println w (json/generate-string {:jsonrpc \"2.0\" :id id :method method :params params}))
              (loop [] (let [m (json/parse-string (.readLine r) true)] (if (= id (:id m)) m (recur)))))]
    (rpc 1 \"initialize\" {:protocolVersion \"2025-06-18\" :capabilities {} :clientInfo {:name \"fake-claude\" :version \"0\"}})
    (.println w (json/generate-string {:jsonrpc \"2.0\" :method \"notifications/initialized\"}))
    (rpc 2 \"tools/list\" {})
    (rpc 3 \"tools/call\" {:name \"write_file\" :arguments {:path \"/out/competitors.md\" :content \"Wato\\nPromptQL\\nDust\\nBuzz\\n\"}})
    (.close w)
    (p/destroy proc)))
(println (json/generate-string {:type \"result\" :result \"Done.\" :session_id \"s\" :total_cost_usd 0
                                :usage {:input_tokens 10 :output_tokens 2} :modelUsage {(opt \"--model\") {}}}))
")

(defn- bb? []
  (some #(.canExecute (io/file % "bb")) (str/split (str (System/getenv "PATH")) #":")))

(deftest a-claude-code-candidate-writes-nothing-into-the-checkout
  ;; the CLI's MCP relay was launched without DVERGR_HOME, so it kept its
  ;; tool cache in <checkout>/.dvergr/mcp, whatever the home
  (if-not (bb?)
    (dvergr.test-support/skip! "a-claude-code-candidate-writes-nothing-into-the-checkout: no bb on PATH")
    (let [home (tmp "dvergr-room-run-cc-")
          script (doto (io/file (tmp "fake-claude-") "claude") io/make-parents (spit fake-claude) (.setExecutable true))
          checkout-mcp (io/file (System/getProperty "user.dir") ".dvergr" "mcp")
          listing #(set (map str (file-seq checkout-mcp)))
          before (listing)
          settings (claude-code/settings-snapshot)
          b (room-wf/bundle "competitors" room-test/files)]
      (try
        (claude-code/configure! {:cli (.getAbsolutePath ^java.io.File script)})
        (let [r (with-redefs-fn
                  {#'providers/ensure-initialized! (fn [] (providers/register-claude-code! {}))
                   #'claude-code/cli-work-dir (constantly (.getParentFile ^java.io.File script))}
                  ;; D8: funded from the room's development account,
                  ;; which the test's operator paid into
                  #(room-run/benchmark! b (merge (dvergr.test-support/funds)
                                                 {:home home :models ["claude-code-haiku"] :repetitions 1 :timeout-ms 120000})))]
          (is (zero? (:failed-cells r)) (pr-str (dissoc (:job r) :result)))
          (is (= 1.0 (get-in r [:scorecard :scorecard/summary 0 :reward-mean])) "it answered through the relay")
          (is (= before (listing)) "nothing new under the checkout's .dvergr")
          (is (seq (filter #(re-find #"tools-.*-room-.*\.json$" (str %)) (file-seq (io/file home "mcp"))))
              "the relay's tool cache is in the home, keyed by its room")
          ;; D5: a CLI agent call has no bound of its own, so the cell
          ;; reserves its whole grant before the CLI starts and settles what
          ;; the CLI reported, at the list price of the model it stands for
          (testing "the cell reserved its whole grant and settled the CLI's reported usage at list price"
            (let [s (runner/with-home home
                      #(ops/invoke % dvergr.principal/local-principal :run/spend
                                   {:room "competitors" :run (get-in r [:job :id])}))
                  [cell] (:children s)
                  totals (:totals cell)
                  list-model (:list-price-of (registry/get-model! "claude-code-haiku"))
                  cost (/ (double (:microdollars (pricing/priced-usage list-model {:input-tokens 10 :output-tokens 2})))
                          1e6)]
              (is (:available s) (pr-str s))
              (is (= 1 (count (:children s))) "the job's one cell")
              (is (pos? (:granted s)) "the job Run is the experiment's wallet")
              (is (= 1 (:calls totals)) "one reservation for the CLI's whole agent loop")
              (is (pos? (:granted cell)))
              (is (== (:granted cell) (:reserved totals)) "all the cell was granted")
              (is (pos? cost))
              (is (== cost (:settled totals)) "the reported usage at list price")
              (is (zero? (:forfeited totals)))
              (is (== cost (:charged s)) "what the experiment cost"))))
        (finally (claude-code/restore-settings! settings))))))

;; Review 2, finding 1: a CLI agent cell reserves its whole grant, the CLI
;; is given it as its ceiling, and a CLI that reports a cost beyond it all
;; the same is stopped by its budget: a verdict that says so, the grant
;; consumed and not a microdollar more, the rest shown as unpaid.
(deftest a-claude-code-cell-that-overruns-its-grant-is-stopped-by-its-budget
  (if-not (bb?)
    (dvergr.test-support/skip! "a-claude-code-cell-that-overruns-its-grant-is-stopped-by-its-budget: no bb on PATH")
    (let [home (tmp "dvergr-room-run-cc-over-")
          dir (io/file (tmp "fake-claude-over-"))
          ;; the same agent, reporting two billion input tokens, and keeping
          ;; the ceiling it was started with
          over (-> fake-claude
                   (str/replace ":usage {:input_tokens 10 :output_tokens 2}"
                                ":usage {:input_tokens 2000000000 :output_tokens 2}")
                   (str "\n(spit \"" (io/file dir "ceiling") "\" (str (opt \"--max-budget-usd\")))\n"))
          script (doto (io/file dir "claude") io/make-parents (spit over) (.setExecutable true))
          settings (claude-code/settings-snapshot)
          b (room-wf/bundle "competitors" room-test/files)]
      (is (str/includes? over "2000000000"))
      (try
        (claude-code/configure! {:cli (.getAbsolutePath ^java.io.File script)})
        (let [r (with-redefs-fn
                  {#'providers/ensure-initialized! (fn [] (providers/register-claude-code! {}))
                   #'claude-code/cli-work-dir (constantly (.getParentFile ^java.io.File script))}
                  #(room-run/benchmark! b (merge (dvergr.test-support/funds)
                                                 {:home home :models ["claude-code-haiku"] :repetitions 1
                                                  :fault-retries 0 :timeout-ms 120000})))
              s (runner/with-home home
                  #(ops/invoke % dvergr.principal/local-principal :run/spend
                               {:room "competitors" :run (get-in r [:job :id])}))
              [cell] (:children s)
              receipts (runner/with-home home
                         (fn [daemon]
                           (let [room (ops/resolve-room daemon "competitors")]
                             (mapv :attempt/receipt (store/-list-attempts (:store room) (:id room) {})))))
              metrics (:attempt/metrics (first receipts))]
          (is (zero? (:failed-cells r)) (pr-str (dissoc (:job r) :result)))
          (testing "the CLI was started with the cell's grant as its ceiling"
            (is (== (:granted cell) (Double/parseDouble (slurp (io/file dir "ceiling"))))))
          (testing "the Attempt is a verdict stopped by its budget"
            (is (= 1 (count receipts)))
            (is (= :budget (:stopped-by metrics)) (pr-str (:failure metrics)))
            (is (= {:kind :model :limit :budget-dollars} (select-keys (:failure metrics) [:kind :limit]))))
          (testing "the ledger charged the grant and nothing more; the rest is unpaid, and said"
            (is (== (:granted cell) (get-in cell [:totals :charged])))
            (is (zero? (get-in cell [:left] 0)))
            (is (pos? (get-in cell [:totals :unpaid])))
            (is (pos? (:unpaid cell)))
            (is (pos? (:unpaid s)) "the job's statement says it too")
            (is (== (:charged s) (:charged-list s)) "all of it at the subscription's list price: not billed")
            (is (pos? (get-in metrics [:spend :unpaid-microdollars])))
            (is (zero? (get-in metrics [:spend :microdollars])) "a subscription's calls: nothing was paid")
            (is (== (* 1e6 (:granted cell)) (get-in metrics [:spend :notional-microdollars]))
                "at list price, what the wallet was charged"))
          (testing "the report's Grants section shows the budget stop and what stayed unpaid"
            (let [line (some #(when (re-find #"^\| claude-code-haiku\S* \| 1 \| \$" %) %)
                             (str/split-lines (subs (:report r) (str/index-of (:report r) "## Grants"))))
                  cols (mapv str/trim (str/split (str line) #"\|"))]
              (is (some? line) (:report r))
              ;; | Candidate | Attempts | Granted | Charged | Paid | Returned | Forfeited | Refused | Budget stops | Unpaid |
              (is (= (nth cols 3) (nth cols 4)) "charged all it was granted")
              (is (= "$0.0000" (nth cols 5)) "nothing paid")
              (is (= "1" (nth cols 9)) "one attempt stopped by its budget")
              (is (not= "$0.0000" (nth cols 10)) "and its unpaid cost"))))
        (finally (claude-code/restore-settings! settings))))))

;; Review 3, finding 5: a tool the CLI calls over the relay is its Run's
;; work. One that calls a model (here `llm/call` from `clojure_eval`)
;; reserves from the Run's wallet, which the CLI's own call holds reserved
;; whole: it is refused before any provider is asked, and the refusal is on
;; the Run's statement. Nothing is spent outside the cell's grant.
(deftest a-model-call-over-the-relay-is-the-run-s-and-refused-while-its-grant-is-reserved
  (if-not (bb?)
    (dvergr.test-support/skip! "a-model-call-over-the-relay-is-the-run-s-and-refused-while-its-grant-is-reserved: no bb on PATH")
    (let [home (tmp "dvergr-room-run-cc-relay-")
          dir (io/file (tmp "fake-claude-relay-"))
          starts (io/file dir "starts")
          answer (io/file dir "relay-answer")
          ;; the same agent; it also calls a model through clojure_eval and
          ;; keeps what the relay answered. Every start of the CLI is
          ;; recorded: a model call that got through would start it again
          ;; (the one provider here is the CLI itself).
          relaying (-> fake-claude
                       (str/replace "(slurp *in*)"
                                    (str "(slurp *in*)\n(spit \"" starts "\" \"start\\n\" :append true)"))
                       (str/replace "    (.close w)"
                                    (str "    (spit \"" answer "\" (json/generate-string (rpc 4 \"tools/call\" {:name \"clojure_eval\" :arguments {:code \"(llm/call \\\"Say hi.\\\" \\\"\\\" {:model \\\"claude-code-haiku\\\"})\"}})))\n    (.close w)")))
          script (doto (io/file dir "claude") io/make-parents (spit relaying) (.setExecutable true))
          settings (claude-code/settings-snapshot)
          b (room-wf/bundle "competitors" room-test/files)]
      (is (str/includes? relaying "clojure_eval"))
      (is (str/includes? relaying "starts"))
      (try
        (claude-code/configure! {:cli (.getAbsolutePath ^java.io.File script)})
        (let [r (with-redefs-fn
                  {#'providers/ensure-initialized! (fn [] (providers/register-claude-code! {}))
                   #'claude-code/cli-work-dir (constantly (.getParentFile ^java.io.File script))}
                  #(room-run/benchmark! b (merge (dvergr.test-support/funds)
                                                 {:home home :models ["claude-code-haiku"] :repetitions 1
                                                  :fault-retries 0 :timeout-ms 120000})))
              s (runner/with-home home
                  #(ops/invoke % dvergr.principal/local-principal :run/spend
                               {:room "competitors" :run (get-in r [:job :id])}))
              [cell] (:children s)
              cell-statement (runner/with-home home
                               #(ops/invoke % dvergr.principal/local-principal :run/spend
                                            {:room "competitors" :run (:run cell)}))
              list-model (:list-price-of (registry/get-model! "claude-code-haiku"))
              cost (/ (double (:microdollars (pricing/priced-usage list-model {:input-tokens 10 :output-tokens 2})))
                      1e6)]
          (is (zero? (:failed-cells r)) (pr-str (dissoc (:job r) :result)))
          (is (.exists answer) "the agent called clojure_eval over the relay")
          (testing "the model call made over the relay reached no provider"
            (is (= ["start"] (str/split-lines (slurp starts))) "the CLI started once: the cell's own call")
            (is (re-find #"(?i)insufficient|not cover|wallet|budget" (slurp answer)) (slurp answer)))
          (testing "it was the Run's call: refused on the Run's wallet, and on its statement"
            (is (= 1 (count (:refused cell-statement))) (pr-str cell-statement))
            (is (= "claude-code-haiku" (:model (first (:refused cell-statement)))))
            (is (= 1 (get-in cell [:totals :refused]))))
          (testing "the cell paid its own call and nothing else"
            (is (= 1 (get-in cell [:totals :calls])) "one reservation: the CLI's whole agent loop")
            (is (== cost (get-in cell [:totals :settled])))
            (is (== cost (:charged s)) "what the experiment cost")
            (is (nil? (:unpaid s)))))
        (finally (claude-code/restore-settings! settings))))))

(deftest a-poll-says-how-far-the-benchmark-is
  ;; job_status waits at most 25 s (below the clients' call timeouts); a
  ;; newcomer's assistant polled twenty times and learnt nothing
  (let [home (tmp "dvergr-room-run-home-")
        seen (atom [])
        r (bench! (writer (atom 0) "Wato\nPromptQL\nDust\nBuzz\n") (room-wf/bundle "competitors" room-test/files) home
                  :on-progress #(swap! seen conj %))]
    (is (zero? (:failed-cells r)))
    (is (seq @seen))
    (is (every? #(= 2 (:cells-total %)) @seen) (pr-str @seen))
    (is (= {:cells-done 2 :cells-total 2 :faults 0 :phase "done"} (last @seen)))))

;; D8: dvergr creates no money. A benchmark names its source and amount; money
;; enters the room by a top-up that names who and why.
(deftest a-benchmark-is-funded-from-the-room-s-development-account
  (let [b (room-wf/bundle "competitors" room-test/files)
        home (tmp "dvergr-room-run-home-")
        calls (atom 0)
        answer "Wato\nPromptQL\nDust\nBuzz\n"
        wallet #(runner/with-home home
                  (fn [daemon] (ops/invoke daemon dvergr.principal/local-principal :room/wallet {:room "competitors"})))]
    (testing "without a source and an amount no job starts"
      (let [e (try (bench! (writer calls answer) b home :funding {}) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= ::ops/no-source (:type (ex-data e))) (pr-str e))
        (is (zero? @calls))))
    (testing "an amount without money in the source funds nothing: both cells are reported unfunded"
      (let [r (bench! (writer calls answer) b home :funding {:source :development :amount-dollars 1000.0})]
        (is (zero? @calls) "nothing ran on credit")
        (is (= "unfunded" (get-in r [:job :reason])))
        (is (= 2 (get-in r [:job :result :unfunded :cells])))
        (is (nil? (:scorecard r)))))
    (let [funding (atom nil)
          per-cell (fn [] (/ (:total-dollars @funding) (:cells @funding)))]
      (testing "a top-up that covers one cell: one runs, the other waits"
        (let [r (bench! (writer calls answer) b home
                        :on-funding #(reset! funding %)
                        :funding {:source :development :amount-dollars 1000.0
                                  :top-up {:dollars 11.0 :who "operator" :why "one cell"}})]
          (is (< 10.0 (per-cell) 11.0) "a derived grant: one fits into the top-up")
          (is (= {:source "development" :amount-dollars 1000.0} (select-keys @funding [:source :amount-dollars])))
          (is (= 2 @calls) "the funded cell's two calls")
          (is (= "unfunded" (get-in r [:job :reason])))
          (is (= 1 (get-in r [:job :result :unfunded :cells])))
          (is (nil? (:scorecard r)) "no Scorecard while a cell has not run")))
      (testing "after another top-up, running again runs the unfunded cell and keeps the other"
        (let [r (bench! (writer calls answer) b home
                        :funding {:source :development :amount-dollars 1000.0
                                  :top-up {:dollars 11.0 :who "operator" :why "the other cell"}})]
          (is (= 4 @calls))
          (is (zero? (:failed-cells r)) (pr-str (dissoc (:job r) :result)))
          (is (nil? (get-in r [:job :result :unfunded])))
          (is (= 1.0 (get-in r [:scorecard :scorecard/summary 0 :reward-mean])))))
      (testing "the room's wallet shows the account and who paid what into it, and why"
        (let [{:keys [development]} (wallet)]
          (is (:available development))
          (is (= [{:dollars 11.0 :who "operator" :why "one cell"}
                  {:dollars 11.0 :who "operator" :why "the other cell"}]
                 (mapv #(select-keys % [:dollars :who :why]) (:top-ups development))))
          (is (< 0.0 (:dollars development) 22.0) "what was paid in less what the cells spent"))))))

(deftest the-funding-flags-reach-benchmark
  (let [seen (atom nil)]
    (with-redefs [log/to-file! (constantly nil)
                  room-run/benchmark! (fn [_ opts] (reset! seen opts) (throw (ex-info "stop here" {})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stop here"
                            (room-run/-main (bundle-dir) "--models" "claude-haiku-4-5"
                                            "--source" "development" "--amount-dollars" "20"
                                            "--top-up-dollars" "50" "--who" "operator" "--why" "a pilot"
                                            "--home" (tmp "dvergr-room-run-home-")))))
    (is (= {:source "development" :amount-dollars 20.0
            :top-up {:dollars 50.0 :who "operator" :why "a pilot"}}
           (select-keys @seen [:source :amount-dollars :top-up])))))

(deftest the-default-home-is-under-dvergr-home
  (is (str/ends-with? (room-run/default-home "vat-codes") "workflow-runs/vat-codes")))

(deftest the-step-limit-flag-overrides-the-bundle-s
  (testing "--max-model-steps is bounded like an AgentDef's"
    (let [parse #(cli/parse-opts ["--max-model-steps" %] @#'room-run/options)]
      (is (= 200 (:max-model-steps (:options (parse "200")))))
      (is (seq (:errors (parse "0"))))
      (is (seq (:errors (parse "257"))))))
  (testing "the shell hands it to benchmark!"
    (let [seen (atom nil)]
      (with-redefs [log/to-file! (constantly nil)
                    room-run/benchmark! (fn [_ opts] (reset! seen opts) (throw (ex-info "stop here" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stop here"
                              (room-run/-main (bundle-dir) "--models" "claude-haiku-4-5" "--max-model-steps" "200"
                                              "--home" (tmp "dvergr-room-run-home-")))))
      (is (= 200 (:max-model-steps @seen)))))
  (testing "through catalog_benchmark it is the candidates' bound, over workflow.edn's"
    (let [fs (assoc room-test/files "workflow.edn"
                    (pr-str (assoc (read-string (get room-test/files "workflow.edn")) :max-model-steps 200)))
          b (room-wf/bundle "competitors" fs)
          {:keys [scorecard failed-cells]} (bench! (writer (atom 0) "Wato\nPromptQL\nDust\nBuzz\n") b
                                                   (tmp "dvergr-room-run-home-")
                                                   :repetitions 1 :max-model-steps 7)
          exp (:scorecard/experiment scorecard)
          agent-ids (fn [steps]
                      (map :candidate/agent-content-id
                           (:experiment/candidates
                            (runner/experiment-def (assoc (room-wf/experiment-plan b {:models ["claude-haiku-4-5"]
                                                                                      :max-model-steps steps})
                                                          :id :any)))))]
      (is (zero? failed-cells))
      (is (= (agent-ids 7) (map :candidate/agent-content-id (:experiment/candidates exp))))
      (is (not= (agent-ids 200) (agent-ids 7))))))

(deftest a-retry-one-microdollar-short-remains-short
  (is (= 9999M (#'room-run/retry-amount 10002M {:available true :granted 0.01 :returned 0.009997}))))

(deftest room-splits-cross-the-operation
  (let [home (tmp "dvergr-room-run-home-")
        b (room-wf/bundle "sums" (assoc case-files "benchmark.edn"
                                        (pr-str {:version 1 :splits {:development ["one"] :held-out ["two"]}})))]
    (is (thrown? Exception (room-run/benchmark! b {:home home :cases ["one"]})))
    (is (empty? (.listFiles (io/file home))))
    (let [result (bench! (writer (atom 0) "4") b home :split "held-out" :repetitions 1)
          metadata (get-in result [:scorecard :scorecard/experiment :experiment/dataset :dataset/metadata])]
      (is (= ["two"] (:cases metadata)))
      (is (= "held-out" (get-in metadata [:partition :split]))))))
