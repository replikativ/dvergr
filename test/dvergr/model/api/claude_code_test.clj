(ns dvergr.model.api.claude-code-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [jsonista.core :as json]
            [dvergr.mcp.server]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.model.api.claude-code :as claude-code]
            [dvergr.model.cli-process :as cli-process]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.provider]
            [dvergr.substrate.paths]
            [dvergr.model.subscription :as subscription]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent CancellationException]))

(def ^:private project-free-dir @#'claude-code/cli-work-dir)

(use-fixtures :each
  (fn [test]
    (let [base (.toPath (io/file (System/getProperty "java.io.tmpdir")))
          dir (Files/createTempDirectory base "mock-claude-" (make-array FileAttribute 0))]
      ;; The subprocesses in this namespace are test scripts. Exercise real
      ;; cwd selection separately from stream and process behavior.
      (try
        (with-redefs-fn {#'claude-code/cli-work-dir (constantly (.toFile dir))} test)
        (finally (Files/deleteIfExists dir))))))

(def ^:private result-json
  (str "{\"type\":\"result\",\"result\":\"transport ok\","
       "\"session_id\":\"session-1\",\"total_cost_usd\":0.01,"
       "\"usage\":{\"input_tokens\":3,\"output_tokens\":2},"
       "\"modelUsage\":{\"claude-test\":{}}}"))

(defn- run-with-command [command opts]
  (with-redefs-fn
    {#'claude-code/build-command (constantly command)}
    #(@#'claude-code/run-claude-streaming
      [{:role :user :content "test prompt"}]
      opts)))

(defn- in-call-task
  "Run `(f)` as a provider call does: host work of a task under its stall
   bound (`host/stall-bounded`, spec-v2 K5). A future of its value, or of the
   Throwable it failed with, delivered once the task has joined."
  [f]
  (future
    (let [w (rctx/world)]
      (try
        (let [t (spindel/with-world w (spindel/task (host/stall-bounded (f))))
              r (try (spindel/value t 30000 ::timeout) (catch Throwable e e))]
          (spindel/await-joined t 30000 false)
          r)
        (finally
          (spindel/release-world! w)
          (spindel/await-complete w 5000 false))))))

(deftest explicit-text-never-acquires-agent-authority
  (with-redefs-fn {#'claude-code/relay-command (fn [] (throw (AssertionError. "No relay lookup in explicit text mode")))}
    #(is (nil? (@#'claude-code/agent-invocation
                {:execution-mode :text :room-id "work-room" :tools [{:name "clojure_eval"}]}))))
  (is (thrown? clojure.lang.ExceptionInfo
               (@#'claude-code/agent-invocation {:execution-mode :unknown}))))

(deftest cli-transport-does-not-leak-claude-codes-native-harness
  (let [command (#'claude-code/build-command
                 {:model "claude-code-sonnet"
                  :system "Dvergr owns the tool protocol."})
        option-value (fn [option]
                       (second (drop-while #(not= option %) command)))]
    (testing "subscription auth remains usable but customizations and tools do not"
      (is (some #{"--safe-mode"} command))
      (is (some #{"--disable-slash-commands"} command))
      (is (= "" (option-value "--tools")))
      (is (= "{\"mcpServers\":{}}" (option-value "--mcp-config"))))
    (testing "older CLI versions receive an explicit native-tool denylist"
      (let [denied (set (str/split (option-value "--disallowedTools") #" "))]
        (is (every? denied
                    ["Bash" "Read" "Edit" "Write" "Glob" "Grep" "Task"
                     "WebFetch" "WebSearch" "ToolSearch" "Skill" "Workflow"
                     "ListAgents" "ReportFindings" "ScheduleWakeup"]))))))

(deftest cli-transport-drains-stderr-concurrently
  (testing "stderr larger than a pipe buffer cannot block the result on stdout"
    (let [command ["sh" "-c"
                   (str "cat >/dev/null\n"
                        "head -c 1048576 /dev/zero >&2\n"
                        "printf '%s\\n' '" result-json "'")]
          result (deref (future (run-with-command command {})) 5000 ::timeout)]
      (is (not= ::timeout result))
      (is (= "transport ok" (:content result)))
      (is (= {:input-tokens 3
              :output-tokens 2
              :raw-input-tokens 3}
             (:usage result))))))

(deftest absent-usage-is-not-zero
  (is (nil? (@#'claude-code/parse-result-usage {})))
  (is (= {:output-tokens 0} (@#'claude-code/parse-result-usage {:usage {:output_tokens 0}})))
  (is (= {:input-tokens 0 :raw-input-tokens 0}
         (@#'claude-code/parse-result-usage {:usage {:input_tokens 0}}))))

(deftest replacing-the-cli-invalidates-its-version-and-policy
  (let [script (doto (java.io.File/createTempFile "cli-policy" ".sh") (.setExecutable true))
        before (claude-code/settings-snapshot)]
    (try
      (spit script "#!/bin/sh\necho version-one\n")
      (claude-code/configure! {:cli (.getAbsolutePath script) :env {"CLAUDE_CONFIG_DIR" "/private/first"}})
      (let [first (claude-code/execution-policy)]
        (spit script "#!/bin/sh\necho version-two-changed\n")
        (let [second (claude-code/execution-policy)]
          (is (= "version-one" (:cli-version first)))
          (is (= "version-two-changed" (:cli-version second)))
          (is (not= (:binary-id first) (:binary-id second)))
          (claude-code/configure! {:env {"CLAUDE_CONFIG_DIR" "/private/second"}})
          (is (not= (:environment-id second) (:environment-id (claude-code/execution-policy))))))
      (finally (claude-code/restore-settings! before) (.delete script)))))

(deftest version-probe-stops-its-process-session
  (let [script (doto (java.io.File/createTempFile "cli-probe" ".sh") (.setExecutable true))
        receipt (java.io.File/createTempFile "cli-probe-session" ".txt")
        before (claude-code/settings-snapshot)]
    (try
      (spit script (str "#!/bin/sh\necho $$ > '" (.getAbsolutePath receipt) "'\nsleep 30 & wait\n"))
      (claude-code/configure! {:cli (.getAbsolutePath script)})
      (let [started (System/currentTimeMillis)]
        (is (nil? (claude-code/cli-version true)))
        (is (< (- (System/currentTimeMillis) started) 6000))
        (is (empty? (dvergr.model.cli-process/live-members (Long/parseLong (str/trim (slurp receipt)))))))
      (finally (claude-code/restore-settings! before) (.delete script) (.delete receipt)))))

(deftest legacy-version-probe-does-not-require-linux-session-support
  (let [script (doto (java.io.File/createTempFile "cli-portable" ".sh") (.setExecutable true))
        before (claude-code/settings-snapshot)]
    (try
      (spit script "#!/bin/sh\necho portable-version\n")
      (claude-code/configure! {:cli (.getAbsolutePath script)})
      (with-redefs [cli-process/command (fn [_] (throw (UnsupportedOperationException. "No Linux sessions")))]
        (is (= "portable-version" (claude-code/cli-version)))
        (is (nil? (claude-code/cli-version true))))
      (finally (claude-code/restore-settings! before) (.delete script)))))

(deftest failed-version-discovery-is-not-cached-but-success-is
  (let [script (doto (java.io.File/createTempFile "cli-recover-probe" ".sh") (.setExecutable true))
        receipt (doto (java.io.File/createTempFile "cli-recover-probe-count" ".txt") (.delete))
        before (claude-code/settings-snapshot)]
    (try
      (spit script (str "#!/bin/sh\nif test ! -f '" receipt "'; then echo first > '" receipt "'; exit 1; fi\necho successful-probe\n"))
      (claude-code/configure! {:cli (.getAbsolutePath script)})
      (is (nil? (claude-code/cli-version true)))
      (is (= "successful-probe" (claude-code/cli-version true)))
      ;; The fingerprint remains unchanged; changing the marker to force a
      ;; failure proves a third call uses the already cached success.
      (.delete receipt)
      (is (= "successful-probe" (claude-code/cli-version true)))
      (is (not (.exists receipt)))
      (finally (claude-code/restore-settings! before) (.delete script) (.delete receipt)))))

(deftest explicit-text-executes-the-resolved-binary-outside-sanitized-path
  (let [script (doto (java.io.File/createTempFile "cli-outside-path" ".sh") (.setExecutable true))
        before (claude-code/settings-snapshot)]
    (try
      (spit script (str "#!/bin/sh\ncat >/dev/null\nprintf '%s\\n' '" result-json "'\n"))
      (claude-code/configure! {:cli (.getAbsolutePath script) :env nil})
      (is (= (.getCanonicalPath script)
             (first (@#'claude-code/build-command {:execution-mode :text :model "claude-code-haiku"}))))
      (is (= "transport ok" (:content (@#'claude-code/run-claude-streaming
                                       [{:role :user :content "fixture"}]
                                       {:execution-mode :text :model "claude-code-haiku"}))))
      (finally (claude-code/restore-settings! before) (.delete script)))))

(deftest explicit-text-stops-descendants-after-parent-exit
  (let [cancel? (atom false)
        command ["sh" "-c" "cat >/dev/null; sleep 30 & exit 0"]
        ;; the CLI sends nothing: the steering stop is polled by the call's
        ;; stall timer
        task (in-call-task #(run-with-command command {:execution-mode :text :cancel? (fn [] @cancel?)}))]
    (Thread/sleep 300)
    (reset! cancel? true)
    (is (not= ::timeout (deref task 5000 ::timeout)))))

(deftest cli-capture-is-bounded
  (doseq [command [["sh" "-c" "cat >/dev/null; head -c 2200000 /dev/zero"]
                   ["sh" "-c" "cat >/dev/null; head -c 2200000 /dev/zero >&2; sleep 30"]]]
    (let [outcome (deref (future (try (run-with-command command {:execution-mode :text})
                                      (catch Throwable e e))) 10000 ::timeout)]
      (is (not= ::timeout outcome))
      (is (instance? Throwable outcome)))))

(deftest cli-transport-cancellation-destroys-subprocess
  (testing ":cancel? terminates an in-flight subscription CLI call"
    (let [cancelled? (atom false)
          started (promise)
          start-process @#'claude-code/start-process
          {:keys [process outcome]}
          (with-redefs-fn
            {#'claude-code/build-command (constantly ["sh" "-c" "cat >/dev/null; exec sleep 30"])
             #'claude-code/start-process (fn [cmd]
                                           (let [process (start-process cmd)]
                                             (deliver started process)
                                             process))}
            (fn []
              (let [call (in-call-task
                          #(@#'claude-code/run-claude-streaming
                            [{:role :user :content "test prompt"}]
                            {:cancel? (fn [] @cancelled?)}))
                    process (deref started 5000 ::not-started)]
                (reset! cancelled? true)
                {:process process
                 :outcome (let [r (deref call 5000 ::timeout)]
                            (if (instance? Throwable r) {:throwable r} {:value r}))})))]
      (is (not= ::not-started process))
      (let [{:keys [throwable]} outcome]
        (is (not= ::timeout outcome))
        (is (instance? CancellationException throwable))
        (is (false? (.isAlive ^Process process)))))))

(deftest cli-transport-cleans-up-after-stream-callback-failure
  (testing "all failure paths terminate the subprocess and release its streams"
    (let [stream-json (str "{\"type\":\"stream_event\","
                           "\"event\":{\"type\":\"content_block_delta\","
                           "\"delta\":{\"text\":\"partial\"}}}")
          command ["sh" "-c"
                   (str "cat >/dev/null\n"
                        "printf '%s\\n' '" stream-json "'\n"
                        "exec sleep 30")]
          process-ref (atom nil)
          start-process @#'claude-code/start-process
          t0 (System/currentTimeMillis)
          outcome
          (with-redefs-fn
            {#'claude-code/build-command (constantly command)
             #'claude-code/start-process (fn [cmd]
                                           (let [process (start-process cmd)]
                                             (reset! process-ref process)
                                             process))}
            (fn []
              (try
                {:value (@#'claude-code/run-claude-streaming
                         [{:role :user :content "test prompt"}]
                         {:on-text (fn [_]
                                     (throw (ex-info "callback failed" {})))})}
                (catch Throwable t
                  {:throwable t}))))
          elapsed (- (System/currentTimeMillis) t0)
          process @process-ref
          {:keys [throwable]} outcome]
      (is (not= ::not-started process))
      (is (not= ::timeout outcome))
      (is (= "callback failed" (ex-message throwable)))
      (is (false? (.isAlive ^Process process)))
      (is (< elapsed 20000)
          "the failure ends the call at once, not when the CLI exits by itself (sleep 30)"))))

(deftest unwrapped-tool-calls-are-recovered-only-when-unambiguous
  (let [parse #(@#'claude-code/parse-tool-calls %1 #{"cancel_pending_order"})
        call "{\"name\":\"cancel_pending_order\",\"input\":{\"order_id\":\"#W1\",\"reason\":\"ordered by mistake\"}}"]
    (testing "a response that is solely one offered call becomes a tool call"
      (let [{:keys [text tool-calls]} (parse call)]
        (is (= "" text))
        (is (= [["cancel_pending_order" {:order_id "#W1" :reason "ordered by mistake"}]]
               (mapv (juxt :name :input) tool-calls))))
      (is (= "cancel_pending_order"
             (-> (parse (str "```json\n" call "\n```")) :tool-calls first :name))))
    (testing "half of the wrapper garbled or missing"
      (doseq [text [(str "::tool_use\n" call "\n</tool_use>") (str "<tool_use>\n" call) (str call "\n</tool_use>")]]
        (is (= "cancel_pending_order" (-> (parse text) :tool-calls first :name)) text)))
    (testing "everything else stays text"
      (doseq [text [(str "Here is the call: " call)
                    (str "::tool_use is the marker: " call)
                    "{\"name\":\"delete_everything\",\"input\":{}}"
                    "{\"name\":\"cancel_pending_order\",\"input\":{},\"extra\":1}"
                    "{\"name\":\"cancel_pending_order\",\"input\":\"x\"}"
                    "{\"order_id\":\"#W1\"}"
                    "{not json}"]]
        (is (nil? (:tool-calls (parse text))) text)))
    (testing "wrapped calls keep precedence"
      (is (= 1 (count (:tool-calls (parse (str "<tool_use>\n" call "\n</tool_use>")))))))))

(defn- emit-lines [& lines]
  ["sh" "-c" (apply str "cat >/dev/null\n"
                    (map #(str "printf '%s\\n' '" % "'\n") lines))])

(deftest usage-limits-are-tracked-and-error-results-are-not-replies
  (let [rate-limits @#'claude-code/rate-limits
        resets (+ 3600 (quot (System/currentTimeMillis) 1000))
        event (fn [status]
                (str "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"" status "\","
                     "\"resetsAt\":" resets ",\"rateLimitType\":\"seven_day\",\"utilization\":0.99,"
                     "\"unifiedWindows\":{\"five_hour\":{\"utilization\":0.1,\"resetsAt\":" resets "},"
                     "\"seven_day\":{\"utilization\":0.99,\"resetsAt\":" resets "}}}}"))]
    (try
      (testing "a reply records the latest usage report"
        (reset! rate-limits nil)
        (is (= "transport ok" (:content (run-with-command (emit-lines (event "allowed_warning") result-json) {}))))
        (is (= :allowed_warning (:status (claude-code/rate-limit-status))))
        (is (not (claude-code/usage-limited?)))
        (is (zero? (claude-code/usage-wait-ms 0.995)) "below the threshold: no pause")
        (is (< 3600000 (claude-code/usage-wait-ms 0.97)) "a window over the threshold pauses until it resets"))
      (testing "an error result is thrown, classified as a usage limit when rejected"
        (reset! rate-limits nil)
        (let [e (try (run-with-command
                      (emit-lines (event "rejected")
                                  "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,\"result\":\"You have hit your limit\"}")
                      {})
                     nil
                     (catch Exception e e))]
          (is (claude-code/usage-limit-error? e))
          (is (claude-code/usage-limited?))
          (is (= (* 1000 resets) (:resets-at-ms (ex-data e))))))
      (testing "other error results are errors, not usage limits"
        (reset! rate-limits nil)
        (let [e (try (run-with-command
                      (emit-lines "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,\"result\":\"Invalid API key\"}")
                      {})
                     nil
                     (catch Exception e e))]
          (is (some? e))
          (is (not (claude-code/usage-limit-error? e)))))
      (finally
        (reset! rate-limits nil)
        ;; the faked report reached the shared subscription meter too
        (subscription/forget! :claude-code)))))

(deftest native-invoke-calls-are-parsed
  ;; What claude-code-haiku emitted on a wiki task, instead of <tool_use> JSON
  ;; (2026-09-26): nothing was parsed, no tool ran, the Attempt scored 0.
  (let [parse #(@#'claude-code/parse-tool-calls %1 #{"shell" "read_file" "write_file"})
        haiku (str "<function_calls>\n<invoke name=\"shell\">\n<parameter name=\"command\">ls -la /docs/</parameter>\n"
                   "</invoke>\n</function_calls>\n<function_calls>\n<invoke name=\"read_file\">\n"
                   "<parameter name=\"path\">/docs/blog-history.md</parameter>\n</invoke>\n</tool_use>\n\n"
                   "Let me check the rest.")]
    (testing "the first block's calls only: later blocks were written without results"
      (let [{:keys [text tool-calls]} (parse haiku)]
        (is (= [["shell" {:command "ls -la /docs/"}]] (mapv (juxt :name :input) tool-calls)))
        (is (= "" text))))
    (testing "calls of one block, in order, and the prose before them as text"
      (let [{:keys [text tool-calls]}
            (parse (str "Reading the sources.\n<function_calls>\n<invoke name=\"shell\"><parameter name=\"command\">ls /docs</parameter></invoke>\n"
                        "<invoke name=\"read_file\"><parameter name=\"path\">/docs/blog-history.md</parameter></invoke>\n</function_calls>\n"
                        "<function_calls><invoke name=\"shell\"><parameter name=\"command\">ls /docs</parameter></invoke></function_calls>"))]
        (is (= [["shell" {:command "ls /docs"}] ["read_file" {:path "/docs/blog-history.md"}]]
               (mapv (juxt :name :input) tool-calls)))
        (is (= "Reading the sources." text))))
    (testing "multi-line values keep their lines, JSON values are parsed, writes dedupe by path"
      (let [{:keys [tool-calls]}
            (parse (str "<function_calls><invoke name=\"write_file\"><parameter name=\"path\">/wiki/a.md</parameter>"
                        "<parameter name=\"content\">\n# A\n\nfirst\n</parameter></invoke>"
                        "<invoke name=\"write_file\"><parameter name=\"path\">/wiki/a.md</parameter>"
                        "<parameter name=\"content\">\n# A\n\nsecond\n</parameter></invoke>"
                        "<invoke name=\"shell\"><parameter name=\"command\">[\"ls\", \"-la\"]</parameter></invoke>"
                        "</function_calls>"))]
        (is (= #{["write_file" {:path "/wiki/a.md" :content "# A\n\nsecond"}]
                 ["shell" {:command ["ls" "-la"]}]}
               (set (map (juxt :name :input) tool-calls))))))
    (testing "a call opened with a tag mixed from both formats"
      ;; claude-code-haiku, 2026-12-24: the markup was posted as its answer
      (doseq [[open close] [["invoke_tool" "invoke"] ["invoke_tool" "invoke_tool"] ["tool_use" "tool_use"] ["tool_call" "invoke"]]]
        (is (= {:text "Reading." :calls [["shell" {:command "ls /docs"}]]}
               (let [{:keys [text tool-calls]} (parse (str "Reading.\n<" open " name=\"shell\">\n<parameter name=\"command\">ls /docs</parameter>\n</" close ">"))]
                 {:text text :calls (mapv (juxt :name :input) tool-calls)}))
            open)))
    (testing "an unoffered tool is never called"
      (is (nil? (:tool-calls (parse "<invoke_tool name=\"delete_everything\"></invoke_tool>"))))
      (is (nil? (:tool-calls (parse "<function_calls><invoke name=\"delete_everything\"></invoke></function_calls>")))))
    (testing "<tool_use> JSON keeps precedence"
      (is (= ["read_file"]
             (mapv :name (:tool-calls (parse (str "<tool_use>{\"name\":\"read_file\",\"input\":{\"path\":\"/x\"}}</tool_use>"
                                                  "<invoke name=\"shell\"><parameter name=\"command\">ls</parameter></invoke>")))))))))

(deftest a-cli-agent-works-into-its-room-over-mcp
  (let [invocation @#'claude-code/agent-invocation
        build @#'claude-code/build-command
        tools [{:name "read_file"} {:name "write_file"}]]
    (is (nil? (invocation {:tools tools})) "no room: the text protocol")
    (is (nil? (invocation {:room-id "w"})) "no tools: nothing to call")
    (with-redefs [claude-code/relay-command (constantly "/x/bin/dvergr-mcp")
                  dvergr.mcp.server/ensure-listening! (constantly {})]
      (let [agent (invocation {:room-id "world-1" :tools tools})
            cmd (build {:model "claude-code-haiku" :agent agent})
            after (fn [flag] (second (drop-while #(not= flag %) cmd)))
            config (jsonista.core/read-value (after "--mcp-config"))]
        (is (= ["mcp__dvergr__read_file" "mcp__dvergr__write_file"] (:allowed agent)))
        (is (= ["--no-start" "--room" "world-1" "--tools" "read_file,write_file"]
               (get-in config ["mcpServers" "dvergr" "args"])) "pinned to its room and tools")
        (is (= (dvergr.substrate.paths/home) (get-in config ["mcpServers" "dvergr" "env" "DVERGR_HOME"]))
            "the relay keeps its files in this process's home")
        (is (= "mcp__dvergr__read_file mcp__dvergr__write_file" (after "--allowedTools")))
        (is (= "" (after "--tools")) "no built-in tools")
        (is (not (some #{"--safe-mode"} cmd)) "safe mode would drop the MCP config")
        (is (not= "0" (after "--max-turns")) "its own loop")))
    (is (some #{"--safe-mode"} (build {:model "claude-code-haiku"})) "the text protocol keeps safe mode")))

(deftest the-cli-runs-outside-any-project
  ;; the CLI reads project settings, skills and CLAUDE.md from its working
  ;; directory and the git root above it: a candidate launched from a
  ;; checkout saw that project's configuration
  (letfn [(git-ancestor? [dir]
            (some #(.exists (io/file % ".git"))
                  (take-while some? (iterate #(.getParentFile ^java.io.File %) (.getCanonicalFile dir)))))]
    (try
      (let [dir (project-free-dir)]
        (is (.isDirectory dir))
        (is (not (git-ancestor? dir)) "no repository above it"))
      (catch clojure.lang.ExceptionInfo error
        (is (= ::claude-code/unsafe-directory (:type (ex-data error))))
        (is (every? (fn [path]
                      (let [dir (io/file path)]
                        (or (not (.isDirectory dir)) (not (.canWrite dir)) (git-ancestor? dir))))
                    ["/tmp" "/var/tmp" (System/getProperty "java.io.tmpdir")])
            "refusal requires every directory candidate to be unavailable or part of a project")))))

(deftest haiku-tool-use-calls-parse-flat-arguments-and-stop-at-the-first-run
  ;; SpreadsheetBench, verbatim shape: flat arguments, the same calls again
  ;; with `input`, then calls written from imagined results and a submit
  (let [parse #(@#'claude-code/parse-tool-calls % #{"read" "write" "submit"})
        text (str "Let me look at both sheets.\n"
                  "<tool_use>\n{\"name\": \"read\", \"range\": \"Result!A1:L13\"}\n</tool_use>\n"
                  "<tool_use>\n{\"name\": \"read\", \"range\": \"Master-RM!A1:K22\"}\n</tool_use>"
                  "<tool_use>\n{\"name\":\"read\",\"input\":{\"range\":\"Result!A1:L13\"}}\n</tool_use>\n"
                  "Looking at the data, I'll use INDEX/MATCH:\n"
                  "<tool_use>\n{\"name\":\"write\",\"input\":{\"cells\":[{\"cell\":\"Result!G10\",\"formula\":\"=1\"}]}}\n</tool_use>\n"
                  "Perfect! G10 = 202.\n<tool_use>\n{\"name\":\"submit\",\"input\":{}}\n</tool_use>")
        {:keys [text tool-calls]} (parse text)]
    (is (= [["read" {:range "Result!A1:L13"}] ["read" {:range "Master-RM!A1:K22"}]]
           (mapv (juxt :name :input) tool-calls))
        "flat arguments parse; the repeat is one call; nothing after the first run runs")
    (is (= "Let me look at both sheets." text) "the guesses after the calls are not the turn's text")))

(deftest a-predicted-result-ends-the-response
  ;; BIRD, Haiku: a query, the result it imagined, then the submit; the
  ;; submit ran without the query's result ever being seen
  (let [parse #(@#'claude-code/parse-tool-calls % #{"query" "submit"})
        {:keys [tool-calls]} (parse (str "<tool_use>\n{\"name\": \"query\", \"input\": {\"sql\": \"SELECT 1\"}}\n</tool_use>\n"
                                         "<tool_result name=\"query\">1</tool_result>\n"
                                         "<tool_use>\n{\"name\": \"submit\", \"input\": {\"sql\": \"SELECT 1\"}}\n</tool_use>"))]
    (is (= ["query"] (mapv :name tool-calls)))))

(deftest a-text-tool-call-stops-before-inventing-its-result
  ;; Sonnet went on for 32,000 tokens after its first call, writing results
  ;; and further calls
  (let [dir (doto (.getAbsoluteFile (java.io.File/createTempFile "extras" "")) (.delete) (.mkdirs))
        script (doto (java.io.File. dir "claude") (.createNewFile) (.setExecutable true))
        event #(json/write-value-as-string {:type "stream_event" :event %})
        lines [(event {:type "content_block_start" :content_block {:type "thinking" :thinking ""}})
               (event {:type "content_block_delta" :delta {:type "thinking_delta" :thinking "Look "}})
               (event {:type "content_block_delta" :delta {:type "thinking_delta" :thinking "first."}})
               (event {:type "content_block_delta" :delta {:type "text_delta" :text "ok"}})
               (json/write-value-as-string {:type "result" :subtype "success" :result "ok"
                                            :usage {:input_tokens 1 :output_tokens 1}
                                            :modelUsage {"claude-haiku-5-5" {}}})]
        before (claude-code/settings-snapshot)
        call (fn [opts]
               (let [r (deref (in-call-task #(@#'claude-code/run-claude-streaming [{:role :user :content "hi"}] opts))
                              20000 ::timeout)
                     body (slurp (java.io.File. dir "body"))]
                 [r (when (seq body) (json/read-value body json/keyword-keys-object-mapper))]))
        tools [{:name "look" :parameters {:type "object"}}]]
    (try
      (spit (java.io.File. dir "lines") (str (str/join "\n" lines) "\n"))
      (spit script (str "#!/bin/sh\ncat >/dev/null\nprintf '%s' \"$CLAUDE_CODE_EXTRA_BODY\" > '" dir "/body'\ncat '" dir "/lines'\n"))
      (claude-code/configure! {:cli (.getAbsolutePath script) :env nil})
      (doseq [mode [nil :text]]
        (testing (str "mode " mode)
          (let [[response body] (call (cond-> {:model "claude-code-haiku" :tools tools} mode (assoc :execution-mode mode)))]
            (is (some #{"<tool_result"} (:stop_sequences body)))
            (is (= "summarized" (get-in body [:thinking :display])))
            (is (= ["ok" "Look first."] ((juxt :content :reasoning) response)))
            (is (= 1 (get-in response [:usage :output-tokens])) "its usage is still the reported one"))
          (is (nil? (second (call (cond-> {:model "claude-code-haiku"} mode (assoc :execution-mode mode)))))
              "a call without tools is sent as it is")))
      (let [parsed (@#'claude-code/parse-tool-calls
                    "<function_calls>\n<invoke name=\"look\"><parameter name=\"n\">1</parameter></invoke>\n" #{"look"})]
        (is (= ["look"] (mapv :name (:tool-calls parsed))) "a native block cut at its closing tag still parses")
        (is (= "" (:text parsed))))
      (finally
        (claude-code/restore-settings! before)
        (run! #(.delete ^java.io.File %) (reverse (file-seq dir)))))))

(deftest native-invoke-arguments-are-typed-by-the-tool-schema
  ;; BFCL: `<parameter name="n">5</parameter>` arrived as "5" and failed the
  ;; call's type check
  (let [coerce @#'claude-code/coerce-arguments
        tools [{:name "f" :parameters {:type "object"
                                       :properties {:n {:type "integer"} :x {:type "number"}
                                                    :ok {:type "boolean"} :s {:type "string"}}}}]]
    (is (= {:n 5 :x 2.5 :ok true :s "5"}
           (:input (first (coerce tools [{:name "f" :input {:n "5" :x "2.5" :ok "true" :s "5"}}])))))
    (is (= {:n "five"} (:input (first (coerce tools [{:name "f" :input {:n "five"}}]))))
        "a value that does not read as its type stays as it is")))

(deftest a-stalled-cli-call-is-abandoned
  ;; a dropped connection left `claude -p` waiting 74 minutes, holding a
  ;; benchmark slot: a call that sends nothing for the stall timeout is
  ;; abandoned as a retryable timeout
  (let [script (doto (java.io.File/createTempFile "fake-claude" ".sh")
                 (spit "#!/bin/sh\nsleep 60\n")
                 (.setExecutable true))
        before (claude-code/settings-snapshot)]
    (try
      (claude-code/configure! {:cli (.getAbsolutePath script) :stall-timeout-ms 1000})
      (let [t0 (System/currentTimeMillis)
            e (deref (in-call-task #(@#'claude-code/run-claude-streaming [{:role :user :content "hi"}]
                                                                         {:model "claude-code-haiku"}))
                     20000 ::timeout)]
        (is (= ::claude-code/stalled (:type (ex-data e))) (pr-str e))
        (is (= 504 (:status (ex-data e))) "retried like an upstream timeout")
        (is (< (- (System/currentTimeMillis) t0) 10000) "abandoned after the timeout, not after the sleep"))
      (finally
        (reset! @#'claude-code/settings before)
        (.delete script)))))

(deftest cli-candidates-ask-for-an-exact-model
  ;; a family alias moves to the CLI's latest model and mixes versions
  (doseq [[candidate exact] {"claude-code-haiku" "claude-haiku-5-5"
                             "claude-code-sonnet" "claude-sonnet-5-5"
                             "claude-code-opus" "claude-opus-5-5"
                             "claude-code-sonnet-5-6" "claude-sonnet-5-6"
                             "claude-code-opus-5-6" "claude-opus-5-6"}]
    (let [command (#'claude-code/build-command {:model candidate})]
      (is (= exact (second (drop-while #(not= "--model" %) command))) candidate))))

(deftest another-model-served-is-a-fault
  (let [provider (claude-code/create {})
        served (fn [model] (constantly {:content "ok" :tool-calls nil :usage {} :stop-reason :end-turn
                                        :model model :served #{model}}))]
    (with-redefs-fn {#'claude-code/run-claude-streaming (served "claude-haiku-5-5")}
      #(is (= "ok" (:content (dvergr.model.provider/direct-chat provider [{:role :user :content "hi"}]
                                                                {:model "claude-code-haiku"})))))
    (with-redefs-fn {#'claude-code/run-claude-streaming (served "claude-haiku-4-5")}
      #(let [e (try (dvergr.model.provider/direct-chat provider [{:role :user :content "hi"}]
                                                       {:model "claude-code-haiku"})
                    nil (catch clojure.lang.ExceptionInfo e e))]
         (is (some? e) "the call fails instead of answering under the wrong model")
         (is (= 502 (:status (ex-data e))) "as a fault: retried, the cell runs again")))))

;; ---------------------------------------------------------------------------
;; The prompt cache: what one call sent, the next one reads

(def ^:private step-messages
  [{:role "system" :content "Be brief."} {:role "user" :content "Fix it"}
   {:role "assistant" :content "Looking"} {:role "tool" :tool-use-id "t1" :content "one \"two\""}
   {:role "tool" :tool-use-id "t2" :content "three"}
   {:role "assistant" :content "Done?"} {:role "user" :content "Yes"}])

(def ^:private a-tool {:name "read" :description "d" :parameters {:type "object"}})

(defn- call-input [messages opts] (@#'claude-code/text-call-input messages opts nil))

(defn- sent-blocks [messages opts]
  (get-in (json/read-value (:prompt (call-input messages opts)) json/keyword-keys-object-mapper) [:message :content]))

(deftest a-call-begins-with-the-blocks-of-the-one-before-it
  (let [opts {:tools [a-tool]}
        texts (fn [n] (mapv :text (sent-blocks (take n step-messages) opts)))]
    (testing "whole blocks, from the first call on"
      (is (= (texts 2) (take 1 (texts 5)) (take 1 (texts 7))))
      (is (= (texts 5) (take 3 (texts 7)))))
    (testing "the texts joined are the conversation"
      (is (= (@#'claude-code/format-conversation step-messages) (str/join (texts 7)))))
    (testing "the last block, and only it, is marked for the cache"
      (is (= [nil nil {:type "ephemeral" :ttl "1h"}] (map :cache_control (sent-blocks (take 5 step-messages) opts)))))
    (testing "the results of one step are one block, however many: a mark is looked for 20 blocks back"
      (is (= 3 (count (sent-blocks (concat (take 3 step-messages)
                                           (for [i (range 40)] {:role "tool" :tool-use-id (str i) :content "x"}))
                                   opts)))))
    (testing "a changed history is sent as it is now"
      (let [edited (assoc-in (vec step-messages) [3 :content] "pruned")]
        (is (= (str/join (map :text (sent-blocks edited opts))) (@#'claude-code/format-conversation edited)))
        (is (= (texts 2) (take 1 (map :text (sent-blocks edited opts)))) "what is before the change is read from the cache")))))

(deftest a-single-question-stays-plain-text
  (is (= {:message nil :cached? false :prompt "Fix it"}
         (select-keys (call-input (take 2 step-messages) {}) [:message :cached? :prompt])))
  (testing "an answered one goes on, also without tools"
    (is (true? (:cached? (call-input step-messages {}))))))

(deftest a-conversation-with-images-is-marked-too
  (let [image {:type "image_url" :image_url {:url "data:image/png;base64,AA=="}}
        messages [{:role "user" :content [{:type "text" :text "what?"} image]}
                  {:role "assistant" :content "A dot"} {:role "user" :content "Sure?"}]
        marks #(map :cache_control (get-in (call-input % {}) [:message :message :content]))]
    (is (some? (last (marks messages))))
    (is (every? nil? (butlast (marks messages))))
    (is (every? nil? (marks (take 1 messages))) "a single question about an image is not")))

(deftest a-note-added-while-the-conversation-runs-does-not-change-its-start
  ;; in the system prompt, which comes first, it would have every later call
  ;; write the whole conversation to the cache again
  (let [format* #(dvergr.model.provider/format-messages (claude-code/create {}) % "claude-code-sonnet")
        start [{:message/role :system :message/content "You are an agent."}
               {:message/role :user :message/content "Fix it"}
               {:message/role :assistant :message/content "Looking"}
               {:message/role :user :message/content "Go on"}]
        note {:message/role :system :message/content "BUDGET ALERT: 50% used"}
        opts {:tools [a-tool]}
        before (call-input (format* start) opts)
        after (call-input (format* (conj start note)) opts)]
    (is (= (:system before) (:system after)))
    (is (= "\n\nHuman: Go on\n\nSystem: BUDGET ALERT: 50% used" (:text (peek (get-in after [:message :message :content])))))
    (testing "a summary stands for what came before, and stays in the system prompt"
      (let [input (call-input (format* (conj start (assoc note :message/compacted? true :message/content "Summary"))) opts)]
        (is (str/starts-with? (:system input) "You are an agent.\nSummary"))
        (is (= (:message before) (:message input)))))))

(deftest the-cli-is-told-how-long-the-cache-is-kept
  ;; its own breakpoints must not have a shorter lifetime than ours: the API
  ;; refuses a longer one after a shorter one
  (let [dir (doto (.getAbsoluteFile (java.io.File/createTempFile "cli-env" "")) (.delete) (.mkdirs))
        script (doto (io/file dir "claude") (.createNewFile) (.setExecutable true))
        before (claude-code/settings-snapshot)
        call! (fn [messages opts]
                (@#'claude-code/run-claude-streaming messages (merge {:model "claude-code-haiku"} opts))
                [(str/trim (slurp (io/file dir "ttl"))) (slurp (io/file dir "args"))
                 (slurp (io/file dir "stdin"))])]
    (try
      (spit script (str "#!/bin/sh\ncat > '" dir "/stdin'\necho \"$CLAUDE_CODE_PROMPT_CACHE_TTL\" > '" dir "/ttl'\n"
                        "printf '%s\\n' \"$@\" > '" dir "/args'\nprintf '%s\\n' '" result-json "'\n"))
      (claude-code/configure! {:cli (.getAbsolutePath script)})
      (doseq [opts [{} {:execution-mode :text}]]
        (let [[ttl args stdin] (call! step-messages opts)]
          (is (= "1h" ttl))
          (is (re-find #"--input-format\nstream-json" args))
          (is (str/ends-with? stdin "\n"))
          (is (= "user" (:type (json/read-value stdin json/keyword-keys-object-mapper)))))
        (let [[ttl args stdin] (call! (take 2 step-messages) opts)]
          (is (= ["" "Fix it"] [ttl stdin]) "a single question keeps the CLI's own choice")
          (is (not (str/includes? args "--input-format")))))
      (finally
        (claude-code/restore-settings! before)
        (run! #(.delete ^java.io.File %) (reverse (file-seq dir)))))))

;; ---------------------------------------------------------------------------
;; What a call used: results as Claude Code 2.1.353 reports them

(defn- model-usage [in read write-5m write-1h out usd]
  {:inputTokens in :outputTokens out :cacheReadInputTokens read :cacheCreationInputTokens (+ write-5m write-1h)
   :cacheCreationEphemeral5mInputTokens write-5m :cacheCreationEphemeral1hInputTokens write-1h :costUSD usd})

(defn- used [result wanted] (@#'claude-code/parse-result-usage result wanted))

(deftest a-call-costs-what-the-cli-says-it-costs
  (doseq [[model usd usage] [["claude-sonnet-5-5" 0.00503 (model-usage 2 3714 0 1060 41 0.00503)]
                             ["claude-opus-5-6" 0.00974 (model-usage 2 4388 0 1004 41 0.00974)]
                             ["claude-opus-5-6" 0.00636 (model-usage 2 0 0 699 38 0.00636)]
                             ["claude-haiku-5-5" 0.007619 (model-usage 3 150000 0 100 7 0.007619)]
                             ["claude-haiku-5-5" 0.0937715 (model-usage 3 50 150000 0 7 0.0937715)]
                             ["claude-haiku-5-5" 0.1500215 (model-usage 3 50 0 150000 7 0.1500215)]]
          :let [priced (pricing/priced-usage model (used {:modelUsage {(keyword model) usage}} model))]]
    (is (<= (abs (- (* 1e6 usd) (:microdollars priced))) 6) (str model " " usd))))

(deftest every-request-of-a-call-is-counted
  (testing "a classifier stopped the model twice, another model answered: `usage` has two of the three requests"
    (let [usage (used {:usage {:input_tokens 4 :output_tokens 41 :cache_creation_input_tokens 10076}
                       :total_cost_usd 0.060878
                       :modelUsage {:claude-sonnet-5-6 (model-usage 4 0 0 10076 0 0.040312)
                                    :claude-sonnet-5-5 (model-usage 2 0 0 5038 41 0.020566)}}
                      "claude-sonnet-5-6")]
      (is (= {:input-tokens 10080 :output-tokens 0 :cache-write-1h-tokens 10076 :other-models-microdollars 20566}
             (select-keys usage [:input-tokens :output-tokens :cache-write-1h-tokens :other-models-microdollars])))
      (is (= 60878 (:microdollars (pricing/priced-usage "claude-sonnet-5-6" usage))))
      (is (= 0 (:microdollars (pricing/priced-usage "claude-code-sonnet-5-6" usage))) "a subscription is not billed for it")))
  (testing "only another model answered"
    (is (= {:input-tokens 0 :output-tokens 0 :other-models-microdollars 5}
           (select-keys (used {:modelUsage {:claude-opus-5 (model-usage 1 0 0 0 1 0.000005)}} "claude-opus-5-5")
                        [:input-tokens :output-tokens :other-models-microdollars]))))
  (testing "a cost the CLI does not say leaves the usage unknown"
    (is (nil? (used {:modelUsage {:claude-opus-5-5 (model-usage 1 0 0 0 1 0.1)
                                  :claude-opus-5 (dissoc (model-usage 1 0 0 0 1 0) :costUSD)}} "claude-opus-5-5")))
    (is (nil? (used {:modelUsage {:claude-opus-5-5 {:costUSD 0.1}
                                  :claude-opus-5 (model-usage 1 0 0 0 1 0.1)}} "claude-opus-5-5"))))
  (testing "a family alias is the model it was served as, a dated id the model it is"
    (is (= 1 (:input-tokens (used {:modelUsage {:claude-sonnet-5-6 (model-usage 1 0 0 0 1 0.1)}} "sonnet"))))
    (is (= 1 (:input-tokens (used {:modelUsage {:claude-haiku-5-5-20260901 (assoc (model-usage 1 0 0 0 1 0.1) :canonicalModel "claude-haiku-5-5")}}
                                  "claude-haiku-5-5")))))
  (testing "a CLI without `modelUsage`"
    (is (= {:input-tokens 13 :cache-write-1h-tokens 10}
           (select-keys (used {:usage {:input_tokens 3 :output_tokens 2 :cache_creation_input_tokens 10
                                       :cache_creation {:ephemeral_1h_input_tokens 10}}} "claude-haiku-5-5")
                        [:input-tokens :cache-write-1h-tokens])))))

(defn- printing [& events]
  ["sh" "-c" (str "cat >/dev/null; " (str/join "; " (map #(str "printf '%s\\n' '" (json/write-value-as-string %) "'") events)))])

(deftest running-totals-are-not-added-up
  ;; `modelUsage` runs over the whole process, `usage` over one turn
  (let [result (fn [n] {:type "result" :result "ok" :usage {:input_tokens 3 :output_tokens 7}
                        :modelUsage {:claude-haiku-5-5 (model-usage (* n 3) 0 0 0 (* n 7) 0.1)}})
        start (fn [n] {:type "stream_event" :event {:type "message_start" :message {:usage {:input_tokens 3 :cache_read_input_tokens n}}}})
        answer (run-with-command (printing (start 10) (result 1) (start 60000) (result 2)) {:model "claude-code-haiku"})]
    (is (= [6 14] ((juxt :input-tokens :output-tokens) (:usage answer))))
    (is (= 60003 (:largest-request-tokens (:usage answer))) "a price band goes by one request")
    (is (nil? (:largest-request-tokens (:usage (run-with-command (printing (start 10) (result 1)) {:model "claude-code-haiku"})))))))

(deftest a-failed-call-says-what-it-used
  (let [failure (fn [m] (try (run-with-command (printing (merge {:type "result" :is_error true :result "API Error"} m))
                                               {:model "claude-code-haiku"})
                             (catch clojure.lang.ExceptionInfo e (ex-data e))))]
    (is (= 7 (get-in (failure {:subtype "success" :total_cost_usd 0.1 :modelUsage {:claude-haiku-5-5 (model-usage 3 0 0 0 7 0.1)}}) [:usage :output-tokens])))
    (is (= 0 (get-in (failure {:subtype "success" :api_error_status 429 :usage {:input_tokens 0 :output_tokens 0}}) [:usage :input-tokens]))
        "the API refused it")
    (is (nil? (:usage (failure {:subtype "success" :api_error "connection_failed" :total_cost_usd 0.1
                                :modelUsage {:claude-haiku-5-5 (model-usage 3 0 0 0 7 0.1)}})))
        "the request whose connection broke may be billed")
    (is (nil? (:usage (failure {:subtype "error_during_execution" :total_cost_usd 0 :usage {:input_tokens 0 :output_tokens 0}})))
        "after a crash zeros say nothing")))
