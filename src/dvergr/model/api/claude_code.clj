(ns dvergr.model.api.claude-code
  "Claude Code CLI provider implementation.

   Uses `claude -p` (print mode) to make LLM calls through the Claude Code
   CLI, leveraging a Claude Code subscription (Pro/Max) for billing.

   Supports streaming via --output-format stream-json --verbose --include-partial-messages.

   Tool calling has two paths. With a work room (`:room-id`) and tools, and
   the stdio relay `bin/dvergr-mcp` under the working directory (or
   DVERGR_MCP_RELAY; it needs babashka), the CLI runs as an agent over MCP for
   up to 60 turns. Otherwise it answers once (`--max-turns 0`) and tools are
   text: definitions in the system prompt, `<tool_use>` blocks parsed from the
   response, of which only the opening run of calls executes.

   Each text call is a fresh process that gets the whole conversation, so what
   the CLI answers from is always dvergr's own history. What an earlier call
   sent is read from Anthropic's prompt cache, not written again, because a
   conversation is sent as one content block per step with a cache breakpoint
   on the last (`conversation-blocks`).

   Under a model scope (a dispatch-governed Run, `dvergr.resource/model-scope`)
   a call that is no agent call runs in the explicit text mode
   (`:execution-mode :text`, also when its caller did not ask for it: a
   judge, a tool's model call, a compaction): one CLI call is one bounded
   dispatch (`dvergr.model.provider/BoundedDirectChat`), reserved and settled
   at the list price of the model its tokens are worth (`:list-price-of`,
   when the Run opted into it) with the output limit set through
   `CLAUDE_CODE_MAX_OUTPUT_TOKENS` (`dispatch-extent`). Only the MCP agent
   mode (`agent-call?`: the Run's own agent into its work room) has no
   per-call bound, its up to 60 internal turns: under a money-governed scope
   it reserves all its Run's wallet holds before the CLI starts
   (`dvergr.resource.dispatch/whole-wallet-bound`), the CLI is given that
   reservation as its ceiling (`--max-budget-usd`), and what the CLI reports
   at the end is settled at list price; a CLI that stopped on its ceiling, or
   reports a cost above the reservation, ended the Run's budget
   (`dvergr.model.chat`). Under a scope governed by dispatch admissions alone
   an agent call is refused.

   Subscription usage limits are tracked from the CLI's `rate_limit_event`s:
   `rate-limit-status`, `usage-limited?` and `await-usage-window!` let long
   runs pause until a window resets instead of failing call after call.
   `configure!` pins the CLI binary and appends an optional note to every
   system prompt (the CLI injects host context -- the account email and the
   current date -- that cannot be switched off)."
  (:require [dvergr.runtime.host-scope :as host-scope]
            [dvergr.model.provider :as p]
            [dvergr.model.quirks :as quirks]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.model.subscription :as subscription]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.substrate.paths :as paths]
            [dvergr.principal :as principal]
            [hasch.core :as hasch]
            [dvergr.model.cli-process :as cli-process]
            [dvergr.model.image-content :as image-content]
            [jsonista.core :as json]
            [clojure.string :as str]
            [replikativ.logging :as log]
            [dvergr.substrate.load :as load])
  (:import [java.io BufferedReader Closeable InputStreamReader]
           [java.util.concurrent CancellationException TimeUnit]))

;; ============================================================================
;; Settings
;; ============================================================================

(defonce ^:private settings
  (atom {:cli "claude" :system-note nil :env nil}))

(def ^:dynamic *call-settings* nil)
(def ^:dynamic *owned-session?* false)
(def ^:private ^:dynamic *max-output-tokens*
  "The output token limit set for the CLI of a governed call
   (`CLAUDE_CODE_MAX_OUTPUT_TOKENS`, `dispatch-extent`), or nil."
  nil)
(def ^:private ^:dynamic *request-extras*
  "What the CLI merges into its API request (`CLAUDE_CODE_EXTRA_BODY`,
   `text-tool-extras`), or nil."
  nil)
(def ^:private ^:dynamic *cache-ttl*
  "How long the CLI asks the prompt cache to keep what this call writes
   (`CLAUDE_CODE_PROMPT_CACHE_TTL`), or nil for the CLI's own choice."
  nil)
(defn- call-settings [] (or *call-settings* @settings))

(defn configure!
  "Process-wide CLI settings, merged into the current ones:
     :cli          executable to run (a versioned binary pins the CLI)
     :system-note  text appended to every system prompt, or nil
     :env          environment entries added to the CLI process, e.g.
                   {\"CLAUDE_CONFIG_DIR\" dir \"CLAUDE_CODE_OAUTH_TOKEN\" token}
     :stall-timeout-ms  how long the CLI may send nothing before a call is
                   abandoned (default 180000)"
  [m]
  (swap! settings merge (select-keys m [:cli :system-note :env :stall-timeout-ms])))

(defn settings-snapshot [] @settings)

(defn restore-settings!
  "Put back settings `settings-snapshot` took: what was configured since is
   gone, not merged (`configure!` merges)."
  [snapshot]
  (reset! settings snapshot))

(defn token-env
  "CLI environment for an isolated, token-authenticated CLI: an empty config
   directory (no stored account profile, hence no injected account email) and
   a long-lived inference token from `claude setup-token`, which never
   refreshes and so cannot disturb the interactive login."
  [config-dir token]
  (.mkdirs (java.io.File. (str config-dir)))
  {"CLAUDE_CONFIG_DIR" (.getAbsolutePath (java.io.File. (str config-dir)))
   "CLAUDE_CODE_OAUTH_TOKEN" (str/trim (str token))})

(defn- cli-binary []
  (let [cli (:cli (call-settings))
        file (if (.isAbsolute (java.io.File. cli)) (java.io.File. cli)
                 (some #(let [f (java.io.File. % cli)] (when (.canExecute f) f))
                       (str/split (or (System/getenv "PATH") "") #":")))
        path (some-> file .toPath (.toRealPath (make-array java.nio.file.LinkOption 0)))]
    (when path
      {:path (str path)
       :attributes (into (sorted-map)
                         (map (fn [[k v]] [k (str v)]))
                         (try
                           (java.nio.file.Files/readAttributes path "unix:ino,size,lastModifiedTime,ctime"
                                                               (make-array java.nio.file.LinkOption 0))
                           (catch UnsupportedOperationException _
                             (java.nio.file.Files/readAttributes path "basic:size,lastModifiedTime,creationTime"
                                                                 (make-array java.nio.file.LinkOption 0)))))})))

(defn- subscription-environment []
  (let [configured (:env (call-settings))
        allowed #{"CLAUDE_CONFIG_DIR" "CLAUDE_CODE_OAUTH_TOKEN"}]
    (when-not (every? allowed (keys configured))
      (throw (ex-info "Unsupported subscription environment override" {:type ::invalid-environment})))
    (cond-> (merge {"PATH" "/usr/bin:/bin" "HOME" (or (System/getenv "HOME") (System/getProperty "user.home"))}
                   (into {} (keep #(when-let [v (System/getenv %)] [% v])) allowed)
                   configured)
      ;; a governed call's output limit, which the CLI applies to its request
      *max-output-tokens* (assoc "CLAUDE_CODE_MAX_OUTPUT_TOKENS" (str *max-output-tokens*)))))

(defn- extras-environment
  "`env` with what this call merges into the CLI's API request and how long
   its cache writes are kept."
  [env]
  (cond-> env
    *cache-ttl* (assoc "CLAUDE_CODE_PROMPT_CACHE_TTL" *cache-ttl*)
    *request-extras* (assoc "CLAUDE_CODE_EXTRA_BODY" (json/write-value-as-string *request-extras*))))

(def ^:private cli-version*
  (memoize
   (fn [binary owned?]
     (try
       (or (let [stop! (if owned? cli-process/stop-session!
                           (fn [^Process p]
                             (.destroyForcibly p)
                             (.waitFor p 1000 TimeUnit/MILLISECONDS)))
                 argv [(:path binary) "--version"]
                 process (.start (doto (ProcessBuilder. ^java.util.List (if owned? (cli-process/command argv) argv))
                                   (.redirectErrorStream true)))
                 output (host-scope/submit! #(with-open [reader (java.io.InputStreamReader. (.getInputStream process))]
                                               (cli-process/read-bounded reader 4096 (fn [] (stop! process)))))]
             (try
               (when (and (.waitFor process 2000 TimeUnit/MILLISECONDS) (zero? (.exitValue process)))
                 (let [out (deref output 1000 nil)]
                   (when out (first (str/split (str/trim out) #"\s+")))))
               (finally (stop! process) (future-cancel output))))
           ;; memoize caches values, not exceptions. A temporary discovery
           ;; failure must not permanently disable an unchanged installation.
           (throw (ex-info "CLI version probe unavailable" {:type ::probe-unavailable})))
       (catch Exception error (throw error))))))

(defn cli-version
  "Version reported by the configured CLI binary, or nil when unavailable."
  ([] (cli-version false))
  ([owned?]
   (try (when-let [binary (cli-binary)] (cli-version* binary owned?))
        (catch Exception _ nil))))

(defn execution-policy
  "Non-secret identity of the trusted CLI/text adapter. Credentials are never
   hashed or exported. Capture at admission and compare before each call."
  []
  {:version 2 :mode :text :cli-version (cli-version true)
   :binary-id (hasch/uuid (cli-binary))
   :environment-id (hasch/uuid (select-keys (subscription-environment) ["CLAUDE_CONFIG_DIR"]))
   :settings-id (hasch/uuid (select-keys (call-settings) [:cli :system-note :stall-timeout-ms]))})

;; ============================================================================
;; Usage Limits
;; ============================================================================

(defonce ^:private rate-limits (atom nil))

(defn- epoch-ms [seconds] (when seconds (* 1000 (long seconds))))

(defn- record-rate-limit! [{:keys [status resetsAt rateLimitType utilization unifiedWindows]}]
  (subscription/observe! :claude-code
                         {:windows (into {} (keep (fn [[k {:keys [utilization resetsAt]}]]
                                                    (when utilization
                                                      [(keyword k) {:used (double utilization)
                                                                    :resets-at-ms (epoch-ms resetsAt)}])))
                                         unifiedWindows)})
  (reset! rate-limits
          {:status (keyword status)
           :type (some-> rateLimitType keyword)
           :utilization utilization
           :resets-at-ms (epoch-ms resetsAt)
           :windows (into {} (map (fn [[k {:keys [utilization resetsAt]}]]
                                    [k {:utilization utilization :resets-at-ms (epoch-ms resetsAt)}]))
                          unifiedWindows)
           :observed-at-ms (System/currentTimeMillis)}))

(defn rate-limit-status
  "The most recent subscription usage report from the CLI, or nil."
  []
  @rate-limits)

(defn usage-limited?
  "True while the last report rejected calls and its window has not reset."
  []
  (let [{:keys [status resets-at-ms]} @rate-limits]
    (and (= :rejected status)
         (or (nil? resets-at-ms) (> resets-at-ms (System/currentTimeMillis))))))

(defn- usage-limit-error [message data]
  (ex-info message (merge {:claude-code/usage-limit true
                           :resets-at-ms (:resets-at-ms @rate-limits)}
                          data)))

(defn usage-limit-error?
  "True when `e` (or a cause) is a Claude Code usage-limit failure."
  [e]
  (boolean (some #(:claude-code/usage-limit (ex-data %))
                 (take-while some? (iterate #(.getCause ^Throwable %) e)))))

(defn usage-wait-ms
  "Milliseconds until every window that is rejected or at least `threshold`
   utilized has reset (plus `margin-ms`); 0 when no pause is needed."
  ([threshold] (usage-wait-ms threshold 60000))
  ([threshold margin-ms]
   (let [now (System/currentTimeMillis)
         {:keys [status resets-at-ms windows]} @rate-limits
         blocked (concat
                  (when (= :rejected status) [resets-at-ms])
                  (keep (fn [[_ {:keys [utilization resets-at-ms]}]]
                          (when (and utilization (>= utilization threshold)) resets-at-ms))
                        windows))
         until (reduce max 0 (keep #(when (and % (> % now)) %) blocked))]
     (if (pos? until) (+ (- until now) margin-ms) 0))))

(defn await-usage-window!
  "Block the calling (host) thread while the subscription is rate limited or
   a window is at least `threshold` utilized. Returns the milliseconds waited.
   Never call on the Spindel drain."
  [{:keys [threshold max-wait-ms] :or {threshold 0.97 max-wait-ms (* 8 24 3600 1000)}}]
  (let [wait (min (usage-wait-ms threshold) max-wait-ms)]
    (when (pos? wait)
      (log/warn :claude-code/usage-pause "Pausing until the Claude subscription usage window resets" {:wait-ms wait :status (rate-limit-status)})
      (Thread/sleep (long wait)))
    wait))

;; ============================================================================
;; Message Formatting
;; ============================================================================

(defn- system-message? [message] (= "system" (name (:role message))))
(defn- assistant-message? [message] (= "assistant" (name (:role message))))

(defn- message-text
  "One message as the text a model reads it as."
  [{:keys [role content] :as msg}]
  (let [result (fn [id] (str "Human: <tool_result name=\"" (or id "unknown") "\">\n" content "\n</tool_result>"))]
    (case (name role)
      "user" (str "Human: " content)
      "assistant" (str "Assistant: " content)
      ;; a system note added while the conversation ran (`format-messages`)
      "note" (str "System: " content)
      "tool" (result (or (:tool-use-id msg) (:tool_call_id msg)))
      "tool-result" (result (or (:tool-use-id msg) (:message/tool-use-id msg)))
      (str (str/capitalize (name role)) ": " content))))

(defn- format-conversation
  "Format a vector of messages into a conversation string for claude -p stdin.
   System messages are extracted separately for --system-prompt.
   Tool results are wrapped in <tool_result> blocks for natural round-trip."
  [messages]
  (let [non-system (remove system-message? messages)]
    (if (= 1 (count non-system))
      (:content (first non-system))
      (str/join "\n\n" (map message-text non-system)))))

(def ^:private cache-ttl
  "The lifetime of a conversation's cache writes: an hour, what the CLI asks
   for on a subscription, so a tool that runs for ten minutes does not cost the
   whole conversation again. Set for the CLI too (`*cache-ttl*`): alone it
   would drop to five minutes on usage credits, and the API refuses a longer
   lifetime after a shorter one."
  "1h")

(defn- mark-cached
  "`blocks` with a cache breakpoint on the last."
  [blocks]
  (assoc-in blocks [(dec (count blocks)) :cache_control] {:type "ephemeral" :ttl cache-ttl}))

(defn- conversation-blocks
  "The conversation as content blocks whose texts joined are its text: one for
   each answer of the model and one for all that stands between two answers.

   The API reads a cache up to the end of a block that an earlier call marked.
   The CLI marks only an environment note it puts after the message, which the
   next call has elsewhere, so without a mark of our own every call writes the
   whole conversation again. The next call finds the mark at most 20 blocks
   back, so a step's tool results, however many, are one block."
  [messages]
  (->> (remove system-message? messages)
       (partition-by assistant-message?)
       (map #(str/join "\n\n" (map message-text %)))
       (map-indexed (fn [i text] {:type "text" :text (str (when (pos? i) "\n\n") text)}))
       vec
       mark-cached))

(defn- image-input?
  [messages]
  (boolean (some #(vector? (:content %)) messages)))

(defn- image-input-message
  "One CLI turn, preserving ordered images without granting native tools."
  [messages]
  (doseq [{:keys [role content]} messages]
    (when-not (or (nil? content) (string? content)
                  (and (= "user" (name role)) (vector? content)))
      (throw (ex-info "Inline content requires a user message containing image/text parts"
                      {:type ::invalid-image-role}))))
  {:type "user"
   :message {:role "user"
             :content
             (vec (mapcat
                   (fn [{:keys [role content] :as message}]
                     (when-not (= "system" (name role))
                       (if (vector? content)
                         (do (when-not (= "user" (name role))
                               (throw (ex-info "Inline images require a user message"
                                               {:type ::invalid-image-role})))
                             (into [{:type "text" :text "Human:\n"}]
                                   (image-content/anthropic content)))
                         [{:type "text"
                           ;; a "note" is a system note (`format-messages`)
                           :text (str "\n" ({"note" "system"} (name role) (name role)) " "
                                      (or (:tool-use-id message) (:tool_call_id message) "")
                                      ":\n" content "\n")}])))
                   messages))}})

(defn- input-line
  "`message` as the CLI's stream-json input."
  [message]
  (str (json/write-value-as-string message) "\n"))

(defn- extract-system-prompt
  "Extract system prompt from messages or opts."
  [messages opts]
  (or (:system opts)
      (->> messages
           (filter #(= "system" (name (:role %))))
           (map :content)
           (str/join "\n")
           not-empty)))

;; ============================================================================
;; Tool Definition Formatting
;; ============================================================================

(defn- build-tools-prompt
  "Build tools section using Anthropic-native JSON schema format.
   Uses <tool_use> blocks which match Claude's native tool calling training."
  [tools]
  (when (seq tools)
    (let [tool-defs (mapv (fn [{:keys [name description parameters]}]
                            {:name name
                             :description description
                             :input_schema (or parameters {:type "object" :properties {}})})
                          tools)]
      (str "\n\n# Available Tools\n\n"
           (json/write-value-as-string tool-defs)
           "\n\n"
           "When you need to use a tool, output each call in a <tool_use> block:\n\n"
           "<tool_use>\n"
           "{\"name\": \"tool_name\", \"input\": {\"param1\": \"value1\"}}\n"
           "</tool_use>\n\n"
           "You may include a brief message before tool calls explaining your reasoning. "
           "You may output multiple <tool_use> blocks. "
           "After the last <tool_use> block, stop generating immediately. "
           "Do not predict or simulate tool results — the system executes tools and provides results in <tool_result> blocks in the next turn.\n"
           "When you call tools, output ONLY a brief message and the <tool_use> blocks, then stop.\n"))))

;; ============================================================================
;; Tool Call Parsing
;; ============================================================================

(def ^:private tool-call-pattern
  "Regex to match <tool_use>...</tool_use> blocks (Anthropic-native naming)."
  #"(?s)<tool_use>\s*(\{.*?\})\s*</tool_use>")

(def ^:private tool-result-pattern
  "Regex to match hallucinated <tool_result>...</tool_result> blocks.
   Also catches variants wrapped in </thinking> or other tags."
  #"(?s)<tool_result[^>]*>.*?</tool_result>|</thinking>")

(defn- clean-response-text
  "Strip hallucinated tool_result blocks from response BEFORE parsing tool_use.
   The model sometimes generates fake tool results alongside real tool calls."
  [text]
  (str/replace text tool-result-pattern ""))

(def ^:private bare-call-pattern
  "A whole response that is only a JSON object, optionally fenced, or with half
   of its wrapper: Haiku opens a call as `::tool_use` and closes it as one."
  #"(?s)\A\s*(?:```(?:json)?\s*|:{1,2}\s*tool_use\s*|<tool_use>\s*)?(\{.*\})\s*(?:```|</tool_use>)?\s*\z")

(defn- bare-tool-call
  "Recover a tool call the model emitted without its <tool_use> wrapper.

   Only a response consisting of exactly one JSON object with a string
   `name` naming an OFFERED tool and a map (or absent) `input` qualifies.
   Anything else stays text: prose that merely contains JSON, unknown names,
   or extra keys are never executed."
  [text tool-names]
  (when-let [[_ json-str] (re-matches bare-call-pattern text)]
    (let [parsed (try (json/read-value json-str json/keyword-keys-object-mapper)
                      (catch Exception _ nil))]
      (when (and (map? parsed)
                 (string? (:name parsed))
                 (contains? tool-names (:name parsed))
                 (every? #{:name :input} (keys parsed))
                 (or (nil? (:input parsed)) (map? (:input parsed))))
        (log/info :claude-code/bare-tool-call-recovered "Recovered unwrapped tool call" {:name (:name parsed)})
        {:id (str "tc_" (java.util.UUID/randomUUID))
         :name (:name parsed)
         :input (or (:input parsed) {})}))))

(def ^:private invoke-pattern
  "An Anthropic-native call, `<invoke name=\"tool\">` with `<parameter>`s.
   Haiku also mixes it with the format the prompt asks for, and opens a call
   as `<invoke_tool name=…>` or `<tool_use name=…>` that ends as `</invoke>`."
  #"(?s)<(?:invoke|invoke_tool|tool_use|tool_call) name=\"([^\"]+)\">(.*?)</(?:invoke|invoke_tool|tool_use|tool_call)>")

(def ^:private parameter-pattern
  #"(?s)<parameter name=\"([^\"]+)\">(.*?)</parameter>")

(def ^:private invoke-markup-pattern
  "What an Anthropic-native call leaves in the text: its blocks and wrappers
   (models mix in `</tool_use>` closers)."
  (re-pattern (str invoke-pattern "|</?function_calls>|</?tool_use>")))

(defn- parameter-value
  "A parameter's text, one surrounding newline dropped; a JSON object or
   array is parsed (the native format passes structured values as JSON)."
  [raw]
  (let [v (-> raw (str/replace #"\A\n" "") (str/replace #"\n\z" ""))
        t (str/trim v)]
    (if (and (or (str/starts-with? t "{") (str/starts-with? t "["))
             (or (str/ends-with? t "}") (str/ends-with? t "]")))
      (try (json/read-value t json/keyword-keys-object-mapper) (catch Exception _ v))
      v)))

(def ^:private first-block-end
  "Where the first native call block ends (models close with either tag)."
  #"</function_calls>|</tool_use>")

(defn- first-block
  "`text` up to the end of its first native call block: calls after it were
   written without seeing any result (Haiku goes on predicting its next steps,
   repeating calls, instead of stopping), so they are guesses, not calls."
  [text]
  (if-let [m (re-find (re-matcher first-block-end text))]
    (subs text 0 (+ (str/index-of text m) (count m)))
    text))

(defn- invoke-calls
  "Calls in Anthropic's native format (`<function_calls><invoke name=…>
   <parameter name=…>…</parameter></invoke>`), which Claude models emit
   although the prompt asks for `<tool_use>` JSON (Haiku does, reliably).
   Only the first block's calls (`first-block`), and only of OFFERED tools;
   anything else is ignored, as for bare calls."
  [text tool-names]
  (vec (for [[_ tool-name body] (re-seq invoke-pattern (first-block text))
             :when (contains? tool-names tool-name)]
         {:id (str "tc_" (java.util.UUID/randomUUID))
          :name tool-name
          :input (into {} (for [[_ k v] (re-seq parameter-pattern body)]
                            [(keyword k) (parameter-value v)]))})))

(defn- dedupe-file-writes
  "Calls with file writes deduplicated by path, last writer wins."
  [calls]
  (let [file-tools #{"write_file" "edit_file"}
        {file-writes true others false} (group-by #(contains? file-tools (:name %)) calls)]
    (vec (concat others (->> file-writes (group-by #(get-in % [:input :path])) vals (map last))))))

(def ^:private first-run-pattern
  "The first run of `<tool_use>` blocks: the calls a response opens with,
   separated only by whitespace."
  #"(?s)<tool_use>\s*\{.*?\}\s*</tool_use>(?:\s*<tool_use>\s*\{.*?\}\s*</tool_use>)*")

(defn- tool-use-input
  "A `<tool_use>` call's arguments: its `input`, or, when a model writes them
   flat beside `name` (Haiku does: `{\"name\": \"read\", \"range\": …}`),
   every other key."
  [parsed]
  (or (:input parsed) (not-empty (dissoc parsed :name :id)) {}))

(defn- coerce-argument
  "`v` as the JSON-schema `type` asks, when it is a string that reads as one:
   native `<invoke>` parameters arrive as text (`5`, `true`)."
  [schema v]
  (let [t (some-> (or (get schema :type) (get schema "type")) name)]
    (if-not (string? v)
      v
      (case t
        "integer" (or (some-> (re-matches #"\s*-?\d+\s*" v) str/trim parse-long) v)
        "number" (or (when (re-matches #"\s*-?\d+(\.\d+)?([eE][-+]?\d+)?\s*" v) (parse-double (str/trim v))) v)
        "boolean" (case (str/trim v) "true" true "false" false v)
        v))))

(defn- coerce-arguments
  "Tool calls with each argument typed by its tool's parameter schema."
  [tools calls]
  (let [props (into {} (for [{:keys [name parameters]} tools]
                         [name (or (get parameters :properties) (get parameters "properties"))]))]
    (mapv (fn [{:keys [name input] :as call}]
            (let [ps (get props name)]
              (assoc call :input (into {} (for [[k v] input]
                                            [k (coerce-argument (or (get ps k) (get ps (clojure.core/name k))) v)])))))
          calls)))

(defn- parse-tool-calls
  "Parse <tool_use> blocks from response text.
   Strips hallucinated <tool_result> blocks first to avoid matching old content.
   Deduplicates file-writing tools by path (last writer wins). Without such a
   block, calls in Anthropic's native `<invoke>` format are taken
   (`invoke-calls`); failing that, a response that is solely one well-formed
   call of an offered tool is recovered (see `bare-tool-call`).
   Returns {:text stripped-text, :tool-calls [{:id :name :input}]}."
  ([text] (parse-tool-calls text #{}))
  ([text tool-names]
   (if (str/blank? text)
     {:text "" :tool-calls nil}
     (let [;; Strip hallucinated tool_results FIRST — they may contain old tool_use blocks
           ;; a predicted <tool_result> ends the response: what follows it
           ;; was written from an imagined result (stripping it instead made
           ;; "call, predicted result, submit" one run that submitted)
           cleaned (clean-response-text (if-let [i (str/index-of text "<tool_result")] (subs text 0 i) text))
           ;; only the run of calls the response opens with: whatever follows
           ;; it was written without seeing a result (Haiku goes on, repeating
           ;; calls, writing from imagined values, submitting), as for
           ;; `first-block` of native calls
           first-run (re-find first-run-pattern cleaned)
           matches (when first-run (re-seq tool-call-pattern first-run))]
       (if (empty? matches)
         (let [invoked (invoke-calls cleaned tool-names)]
           (cond
             (seq invoked)
             (do (log/info :claude-code/invoke-calls-parsed "Parsed native-format tool calls" {:names (mapv :name invoked)})
                 {:text (str/trim (str/replace (first-block cleaned) invoke-markup-pattern ""))
                  :tool-calls (dedupe-file-writes invoked)})
             :else
             (if-let [call (bare-tool-call cleaned tool-names)]
               {:text "" :tool-calls [call]}
               {:text (str/trim cleaned) :tool-calls nil})))
         (let [raw-calls
               (into []
                     (comp
                      (map second)
                      (keep (fn [json-str]
                              (try
                                (let [parsed (json/read-value json-str json/keyword-keys-object-mapper)]
                                  {:id (or (:id parsed) (str "tc_" (java.util.UUID/randomUUID)))
                                   :name (:name parsed)
                                   :input (tool-use-input parsed)})
                                (catch Exception e
                                  (log/warn :claude-code/tool-call-parse-error "Failed to parse tool call JSON" {:json json-str :error (.getMessage e)})
                                  nil)))))
                     matches)
               tool-calls (dedupe-file-writes (->> raw-calls (group-by (juxt :name :input)) vals (map first)
                                                   (sort-by #(.indexOf ^java.util.List raw-calls %))))
               stripped (-> (subs cleaned 0 (+ (str/index-of cleaned first-run) (count first-run)))
                            (str/replace tool-call-pattern "")
                            str/trim)]
           {:text stripped
            :tool-calls (when (seq tool-calls) tool-calls)}))))))

;; ============================================================================
;; Model Mapping
;; ============================================================================

(def ^:private model-aliases
  ;; The CLI candidates name an exact model: a family alias ("haiku") moves
  ;; to whatever the CLI serves as the family's latest, so results and list
  ;; prices would silently mix versions.
  {"claude-code-haiku"        "claude-haiku-5-5"
   "claude-code-sonnet"       "claude-sonnet-5-5"
   "claude-code-opus"         "claude-opus-5-5"
   "claude-code-sonnet-5-6"   "claude-sonnet-5-6"
   "claude-code-opus-5-6"     "claude-opus-5-6"
   "claude-sonnet-4-6"        "sonnet"
   "claude-opus-4-6"          "opus"
   "claude-haiku-4-5"         "haiku"
   "claude-sonnet-4-5"        "sonnet"
   "claude-opus-4"            "opus"})

(defn- resolve-cli-model [model-id]
  (or (get model-aliases model-id)
      (cond
        (str/includes? (str model-id) "opus") "opus"
        (str/includes? (str model-id) "sonnet") "sonnet"
        (str/includes? (str model-id) "haiku") "haiku"
        :else "sonnet")))

;; ============================================================================
;; Effort Mapping
;; ============================================================================

(defn- text-tool-extras
  "The request fields of a call whose tools are text. The model writes its
   calls as text, so nothing but the model itself ends its turn, and it may go
   on to write the results it expects and further calls from them. Only
   dvergr writes results, in the next message, so a `<tool_result` in a
   response is always invented: a stop sequence ends the response there. (The
   parser drops that text anyway; this saves its cost, and the CLI still
   reports the exact usage.) Exact models also return a summary of their
   thinking (`:reasoning`); it changes neither how much they think nor the
   price."
  [opts]
  (cond-> {:stop_sequences ["<tool_result" "</function_calls>"]}
    (str/starts-with? (resolve-cli-model (:model opts)) "claude-")
    (assoc :thinking {:type "adaptive" :display "summarized"})))

(defn- resolve-effort [opts]
  (cond
    (:effort opts) (name (:effort opts))
    (:thinking opts)
    (let [budget (get-in opts [:thinking :budget-tokens] 10000)]
      (cond
        (<= budget 2000)  "low"
        (<= budget 5000)  "medium"
        (<= budget 16000) "high"
        :else             "max"))
    :else nil))

;; ============================================================================
;; CLI Command Building
;; ============================================================================

(def ^:private agent-max-turns
  "Turns an external CLI agent may take in one call before it must answer."
  60)

(defn- relay-command
  "The stdio MCP relay a CLI agent launches: `bin/dvergr-mcp` of this
   checkout (DVERGR_MCP_RELAY overrides)."
  []
  (let [f (java.io.File. (or (System/getenv "DVERGR_MCP_RELAY")
                             (str (System/getProperty "user.dir") "/bin/dvergr-mcp")))]
    (when (.isFile f) (.getAbsolutePath f))))

(defn- agent-mcp-config
  "The --mcp-config of a CLI agent working in room `room-id` with exactly
   `tool-names`: dvergr's MCP server through the stdio relay, the connection
   pinned to that room. The relay gets this process's state root as
   `DVERGR_HOME`: it keeps its files there (never in the checkout's
   `.dvergr`) and refuses a daemon on that port with another home. Its
   credential is `token`, a run token (`dvergr.principal/mint-run-token!`):
   the server pins the connection to that room and those tools whatever the
   relay asks. Nil when no relay or server is available."
  [room-id tool-names token]
  (when-let [relay (relay-command)]
    (do ((load/resolve! 'dvergr.mcp.server/ensure-listening!))
        (json/write-value-as-string
         {:mcpServers {:dvergr {:type "stdio" :command relay
                              ;; the relay reaches the server over the home's socket
                                :args ["--no-start" "--room" room-id "--tools" (str/join "," tool-names)]
                              ;; the run token: this agent, this room, these tools
                                :env {"DVERGR_HOME" (paths/home)
                                      "DVERGR_MCP_TOKEN" token}}}}))))

(defn agent-call?
  "Would a call with `opts` run the CLI as an agent into a work room
   (`agent-invocation`): not the explicit text mode, a `:room-id`, tools,
   and the relay?"
  [opts]
  (boolean (and (not= :text (:execution-mode opts))
                (:room-id opts)
                (seq (keep :name (:tools opts)))
                (relay-command))))

(defn- agent-invocation
  "When `opts` name a work room (`:room-id`) and tools, the CLI runs as an
   agent INTO that room: dvergr's tools over MCP, natively called, and the
   CLI's own loop; the call returns its final answer. Its run token
   (`:token`) is revoked when the call ends (`run-claude-streaming`), and
   carries the calling Run's model scope (`principal/run-scope`): a tool
   the CLI calls over the relay is that Run's work, paid from its wallet or
   refused. Else nil (the text protocol)."
  [opts]
  (when-not (contains? #{nil :text} (:execution-mode opts))
    (throw (ex-info "Unsupported Claude Code execution mode" {:type ::invalid-mode})))
  (let [room-id (:room-id opts)
        tool-names (vec (keep :name (:tools opts)))]
    (when (and (not= :text (:execution-mode opts)) room-id (seq tool-names) (relay-command))
      (let [token (principal/mint-run-token!
                   {:actor (or (:actor opts) :claude-code)
                    :room room-id :tools tool-names
                    ;; the tools the CLI calls over the relay are this
                    ;; call's Run's work: they run under its model scope
                    ;; (its payer and dispatch owner) and its spend binding,
                    ;; so a tool that calls a model reserves from the Run's
                    ;; wallet, which this call's reservation has emptied
                    :run-scope (when resource/*model-scope*
                                 {:model-scope resource/*model-scope*
                                  :spend-wallet resource/*spend-wallet*})})]
        (if-let [config (agent-mcp-config room-id tool-names token)]
          {:mcp-config config
           :token token
           :allowed (mapv #(str "mcp__dvergr__" %) tool-names)}
          (principal/revoke-run-token! token))))))

(defn- build-command
  "Build the claude CLI command with arguments. With `:agent` (see
   `agent-invocation`) the CLI calls dvergr's tools over MCP for up to
   `agent-max-turns` turns; else it answers once and tools are text."
  [opts]
  (let [model (resolve-cli-model (:model opts))
        system (extract-system-prompt [] opts)
        effort (resolve-effort opts)
        agent (:agent opts)]
    (cond-> [(if (= :text (:execution-mode opts)) (:path (cli-binary)) (:cli (call-settings))) "-p"
             "--output-format" "stream-json"
             "--verbose"
             "--include-partial-messages"
             "--model" model
             "--max-turns" (if agent (str agent-max-turns) "0")
             "--no-session-persistence"
             ;; Isolate the subprocess from the host's Claude Code environment,
             ;; or its leaked native tools shadow dvergr's text <tool_use>
             ;; protocol and tool calls fail non-deterministically (dvergr #11).
             ;; `--safe-mode` drops user/project customizations while retaining
             ;; subscription auth; current Claude Code versions honor an empty
             ;; `--tools` list as the authoritative way to disable built-ins.
             "--disable-slash-commands"
             "--tools" ""
             ;; Defense in depth for older CLI versions where an empty tools
             ;; list was ineffective:
             ;;  - MCP: --strict-mcp-config + an empty config drops the user's
             ;;    global MCP servers ("{}" alone is rejected — needs mcpServers).
             "--strict-mcp-config"
             "--mcp-config" (if agent (:mcp-config agent) "{\"mcpServers\":{}}")
             "--disallowedTools"
             "Bash Read Edit Write Glob Grep Task WebFetch WebSearch ToolSearch Skill Workflow ListAgents ReportFindings ScheduleWakeup"]
      ;; --safe-mode also drops --mcp-config, so only the text protocol uses
      ;; it; an agent is isolated by --tools "", --strict-mcp-config, the
      ;; disallowed built-ins and the empty config dir (no customizations)
      (not agent) (conj "--safe-mode")
      agent (into ["--allowedTools" (str/join " " (:allowed agent))])
      system (into ["--system-prompt" system])
      (:json-input? opts) (into ["--input-format" "stream-json"])
      effort (into ["--effort" effort])
      ;; a call that reserved its Run's whole grant (the agent mode): the
      ;; reservation is the ceiling the CLI enforces on its own cost
      (pos? (or (:budget-microdollars opts) 0))
      (into ["--max-budget-usd" (.toPlainString (.setScale (/ (bigdec (:budget-microdollars opts)) 1000000M)
                                                           6 java.math.RoundingMode/FLOOR))]))))

;; ============================================================================
;; Streaming Event Processing
;; ============================================================================

(def ^:private default-stall-timeout-ms
  "How long the CLI may send nothing before its call is abandoned as stalled
   (the API providers' stream timeout): a dropped connection left `claude -p`
   waiting for 74 minutes, holding a benchmark slot."
  180000)
(def ^:private process-exit-grace-ms 100)

(defn- cli-work-dir
  "An empty directory outside any repository, for the CLI to run in: it reads
   project settings, skills and CLAUDE.md from its working directory and the
   git root above it, which must never reach a model (a candidate launched
   from simmis's or dvergr's checkout saw that project's configuration)."
  ^java.io.File []
  (let [base (or (some (fn [path]
                         (let [dir (.getCanonicalFile (java.io.File. path))]
                           (when (and (.isDirectory dir) (.canWrite dir)
                                      (not-any? #(.exists (java.io.File. ^java.io.File % ".git"))
                                                (take-while some? (iterate #(.getParentFile ^java.io.File %) dir))))
                             path)))
                       ["/tmp" "/var/tmp" (System/getProperty "java.io.tmpdir")])
                 (throw (ex-info "No project-free CLI working directory" {:type ::unsafe-directory})))
        d (java.io.File. (str base) "dvergr-claude-cli")]
    (.mkdirs d)
    d))

(defn- start-process [cmd]
  (let [pb (doto (ProcessBuilder. ^java.util.List (if *owned-session?* (cli-process/command cmd) cmd))
             (.redirectErrorStream false)
             (.directory (cli-work-dir)))]
    ;; A list-priced CLI agent must not inherit API billing settings.
    ;; Keep PATH for its executable and MCP relay (e.g. /usr/bin/env bb).
    (if (or *owned-session?* (::bounded-agent? (call-settings)))
      (let [env (cond-> (extras-environment (subscription-environment))
                  (not *owned-session?*) (assoc "PATH" (or (System/getenv "PATH") "/usr/bin:/bin")))]
        (.clear (.environment pb))
        (.putAll (.environment pb) ^java.util.Map env))
      (do
        ;; it would override the lifetime this call sets
        (when *cache-ttl* (.remove (.environment pb) "FORCE_PROMPT_CACHING_5M"))
        (when-let [env (not-empty (extras-environment (:env (call-settings))))]
          (.putAll (.environment pb) ^java.util.Map env))))
    (p/before-dispatch!)
    (try (.start pb)
         (catch java.io.IOException e
           ;; nothing started: a governed call's reservation is released
           (try (dispatch/dispatch-status! :refused)
                (catch Throwable cleanup (.addSuppressed e cleanup)))
           (throw e)))))

(defn- close-quietly! [resource]
  (when (instance? Closeable resource)
    (try
      (.close ^Closeable resource)
      (catch Exception _))))

(defn- terminate-process!
  "Terminate process and its descendants (the CLI is a process tree: a child
   left alive keeps stdout open and the read waiting), escalating promptly
   when a graceful destroy is ignored."
  [^Process process]
  (when process
    (if *owned-session?*
      (cli-process/stop-session! process)
      (locking process
        (when (.isAlive process)
          (let [children (vec (iterator-seq (.iterator ^java.util.stream.Stream (.descendants (.toHandle process)))))]
            (doseq [^java.lang.ProcessHandle c children] (.destroy c))
            (.destroy process)
            (when-not (.waitFor process process-exit-grace-ms TimeUnit/MILLISECONDS)
              (.destroyForcibly process)
              (.waitFor process process-exit-grace-ms TimeUnit/MILLISECONDS))
            (doseq [^java.lang.ProcessHandle c children] (when (.isAlive c) (.destroyForcibly c)))))))))

(defn- parse-json-line [line]
  (when (and (string? line) (not (str/blank? line)))
    (try
      (json/read-value line json/keyword-keys-object-mapper)
      (catch Exception _ nil))))

(defn- request-start-tokens
  "The input tokens of the model request `event` starts, cached ones included,
   or nil when it starts none."
  [event]
  (when (and (= "stream_event" (:type event)) (= "message_start" (get-in event [:event :type])))
    (let [usage (get-in event [:event :message :usage])]
      (reduce + 0 (filter number? ((juxt :input_tokens :cache_read_input_tokens :cache_creation_input_tokens) usage))))))

(defn- extract-text-delta [event]
  (when (= "stream_event" (:type event))
    (let [inner (:event event)]
      (when (= "content_block_delta" (:type inner))
        (get-in inner [:delta :text])))))

(defn- extract-thinking-delta
  "The text of a thinking summary's delta; a new block starts a paragraph."
  [event]
  (when (= "stream_event" (:type event))
    (let [{:keys [type delta content_block]} (:event event)]
      (case type
        "content_block_start" (when (= "thinking" (:type content_block)) "\n\n")
        "content_block_delta" (:thinking delta)
        nil))))

(defn- model-usage-counts
  "One model's entry of a result's `modelUsage` under the API's names, or nil
   when it does not count both what went in and what came out."
  [{:keys [inputTokens outputTokens cacheReadInputTokens cacheCreationInputTokens cacheCreationEphemeral1hInputTokens]}]
  (when (and inputTokens outputTokens)
    {:input_tokens inputTokens :output_tokens outputTokens
     :cache_read_input_tokens (or cacheReadInputTokens 0)
     :cache_creation_input_tokens (or cacheCreationInputTokens 0)
     :cache_creation {:ephemeral_1h_input_tokens (or cacheCreationEphemeral1hInputTokens 0)}}))

(defn- usage-counts
  "The API usage `usage` under canonical keys, or nil when it is none."
  [usage]
  (let [input (or (:input_tokens usage) 0)
        output (or (:output_tokens usage) 0)
        cache-read (or (:cache_read_input_tokens usage) 0)
        cache-creation (or (:cache_creation_input_tokens usage) 0)
        hour (get-in usage [:cache_creation :ephemeral_1h_input_tokens])]
    ;; only fields this knows: a usage of nothing but unfamiliar fields is
    ;; no usage (nil), and one without `input_tokens` or `output_tokens` is
    ;; partial (it prices nothing under a grant: `dvergr.model.chat`)
    (when (and (map? usage)
               (or (nil? hour) (nat-int? hour))
               (let [counts (vals (select-keys usage [:input_tokens :output_tokens
                                                      :cache_read_input_tokens :cache_creation_input_tokens]))]
                 (and (seq counts) (every? nat-int? counts))))
      (cond-> {}
        (contains? usage :input_tokens) (assoc :input-tokens (+ input cache-read cache-creation)
                                               :raw-input-tokens input)
        (contains? usage :output_tokens) (assoc :output-tokens output)
        (contains? usage :cache_read_input_tokens) (assoc :cache-read-tokens cache-read)
        (contains? usage :cache_creation_input_tokens) (assoc :cache-creation-tokens cache-creation)
        ;; an hour's writes cost more than five minutes'
        (some-> hour pos?) (assoc :cache-write-1h-tokens hour)))))

(defn- key-of-most-output [by-model]
  (when (seq by-model)
    (key (apply max-key #(or (:outputTokens (val %)) 0) by-model))))

(defn- parse-result-usage
  "What the call that ended with `result-event` used, for the price of the
   model it asked for (`wanted`, as the CLI names it).

   `modelUsage` counts every request of the process by model: one a safety
   classifier stopped, one whose stream broke, one the CLI made again on
   another model. `usage` leaves some of them out, so it counts only when the
   CLI reports no `modelUsage`. What other models cost is what the CLI says
   (`:other-models-microdollars`, at list price). A model whose tokens or cost
   it does not say leaves the call without a known usage."
  ([result-event] (parse-result-usage result-event nil))
  ([{:keys [usage modelUsage]} wanted]
   (let [by-model (update-keys (or modelUsage {}) name)
         exact? (str/starts-with? (str wanted) "claude-")
         main (cond (contains? by-model wanted) wanted
                    exact? (some (fn [[k m]] (when (= wanted (:canonicalModel m)) k)) by-model)
                    ;; a family alias: the CLI names what it served
                    :else (key-of-most-output by-model))
         counted (into {} (keep (fn [[k m]] (when-let [c (model-usage-counts m)] [k c]))) by-model)]
     (if (empty? counted)
       (usage-counts usage)
       (let [others (dissoc by-model main)
             costs (map :costUSD (vals others))]
         ;; an entry of its own without counts is not a count of zero
         (when (and (every? number? costs)
                    (= (contains? by-model main) (contains? counted main)))
           (cond-> (usage-counts (get counted main {:input_tokens 0 :output_tokens 0}))
             (seq costs) (assoc :other-models-microdollars
                                (Math/round (* 1e6 (double (reduce + costs))))))))))))

(defn- every-request-counted?
  "Does the failed `result-event` count all its call used? It does when the
   API answered with an error status, which is not billed, and when a model's
   answer was the failure (a refusal). After a connection that broke before
   the answer, or a crash of the CLI, a request may be billed that it does not
   count."
  [{:keys [api_error api_error_status subtype total_cost_usd]}]
  (or (number? api_error_status)
      (and (not= "error_during_execution" subtype)
           (nil? api_error)
           (pos? (or total_cost_usd 0)))))

(declare run-claude-streaming*)

(defn- text-call-input
  "What one CLI call of `messages` under `opts` sends: its stdin `:prompt`,
   its `:system` prompt (the tool definitions in it as text, unless `agent`
   calls them over MCP, and the configured note), and the stream-json
   `:message` the prompt is, when it is one: a conversation that goes on (it
   has several messages, or tools whose results will follow) is sent in blocks
   the next call reads from the cache (`conversation-blocks`), one with images
   as `image-input-message`. A single question is plain text."
  [messages opts agent]
  (let [images? (image-input? messages)
        said (count (remove system-message? messages))
        goes-on? (and (not agent)
                      (or (< 1 said) (and (= 1 said) (seq (:tools opts)))))
        system-prompt (extract-system-prompt messages opts)
        tools-prompt (build-tools-prompt (when-not agent (:tools opts)))
        note (:system-note (call-settings))
        message (cond
                  images? (cond-> (image-input-message messages)
                            goes-on? (update-in [:message :content] mark-cached))
                  goes-on? {:type "user" :message {:role "user" :content (conversation-blocks messages)}})]
    {:message message
     :cached? (boolean goes-on?)
     :prompt (if message (input-line message) (format-conversation messages))
     :system (some->> [system-prompt tools-prompt (when note (str "\n\n" note))]
                      (remove nil?) seq (apply str) not-empty)}))

(defn- run-claude-streaming
  "Execute claude -p with streaming. Parses tool_call blocks from the response.
   Returns the final parsed response with :content and :tool-calls. An agent
   into a work room calls the tools natively over MCP with a run token, which
   ends with the call, however it ends."
  [messages opts]
  (binding [*call-settings* (assoc (or *call-settings* @settings) ::bounded-agent? (some? (:budget-microdollars opts)))
            *owned-session?* (= :text (:execution-mode opts))
            *max-output-tokens* (when (= :text (:execution-mode opts)) (::max-output-tokens opts))]
    (when (and (:expected-provider-policy opts)
               (not= (:expected-provider-policy opts) (execution-policy)))
      (throw (ex-info "Claude Code execution policy changed" {:type ::policy-drift})))
    (let [agent (agent-invocation opts)]
      (try (binding [*request-extras* (when (and (seq (:tools opts)) (not agent)) (text-tool-extras opts))]
             (run-claude-streaming* messages opts agent))
           (finally (some-> agent :token principal/revoke-run-token!))))))

(defn- run-claude-streaming*
  [messages opts agent]
  (let [started-nanos (System/nanoTime)
        stage! (fn [stage data]
                 ;; Bounded metadata only: never log argv, environment, prompt,
                 ;; response, MCP config or stderr (all can contain secrets).
                 (try
                   (log/debug :claude-code/lifecycle nil (merge {:run/id (:run-id opts) :room/id (:room-id opts)
                                                                 :stage stage
                                                                 :elapsed-ms (/ (- (System/nanoTime) started-nanos) 1000000.0)} data))
                   (catch Throwable _ nil)))
        ;; without an agent the tool definitions go into the system prompt
        ;; as text
        {:keys [message prompt cached?] effective-system :system} (text-call-input messages opts agent)
        tools (when-not agent (:tools opts))
        opts-with-system (cond-> opts
                           message (assoc :json-input? true)
                           effective-system (assoc :system effective-system)
                           agent (assoc :agent agent))
        cmd (build-command opts-with-system)
        _ (stage! :spawn-start {})
        process (binding [*cache-ttl* (when cached? cache-ttl)] (start-process cmd))
        _ (stage! :spawned {:pid (.pid process)})
        stdin (.getOutputStream process)
        stdout-reader (BufferedReader. (InputStreamReader. (.getInputStream process) "UTF-8"))
        stderr-reader (BufferedReader. (InputStreamReader. (.getErrorStream process) "UTF-8"))
        on-text (:on-text opts)
        ;; Claude can fill the OS stderr pipe before producing stdout. Drain it
        ;; from process start so neither stream can block the other.
        ;; an I/O pump of the process, on the host executor (O1a)
        stderr-future (host-scope/submit! #(cli-process/read-bounded stderr-reader 2097152 (fn [] (terminate-process! process))))
        stdout-remaining (volatile! 16777216)
        thinking (StringBuilder.)
        ;; the input of each model request the CLI made for this call
        requests (volatile! [])
        ;; a price band goes by one request, not by the sum of several
        call-usage (fn [result-event]
                     (cond-> (parse-result-usage result-event (resolve-cli-model (:model opts)))
                       (< 1 (count @requests)) (some-> (assoc :largest-request-tokens (reduce max @requests)))))
        cancelled? (atom false)
        cancel? (:cancel? opts)
        owned-session? *owned-session?*
        ;; also run by the stall timer and the cancel hooks, on other threads
        stop! #(binding [*owned-session?* owned-session?]
                 (reset! cancelled? true)
                 (terminate-process! process))
        stall-ms (or (:stall-timeout-ms opts) (:stall-timeout-ms (call-settings)) default-stall-timeout-ms)]
    ;; a cancelled call (its task cancelled, K1, or its output stalled, K5)
    ;; kills the subprocess; the call returns, and its task joins, once the
    ;; CLI has exited (K4)
    (host-scope/on-cancel! stop!)
    ;; the stall bound of the CLI's output, kept by the call's task (K5); its
    ;; timer also polls the steering stop (`:cancel?`) while the CLI is silent
    (host-scope/watch-stream! (cond-> {:stall-ms stall-ms
                                       :data {:type ::stalled :status 504 :stall-timeout-ms stall-ms}}
                                cancel? (assoc :stop? cancel? :stop! stop!)))
    (try
      (stage! :stall-bound-armed {:stall-timeout-ms stall-ms})
      ;; Check once synchronously so an already-cancelled request cannot feed
      ;; the subprocess before the stall timer's first poll.
      (when (and cancel? (cancel?))
        (reset! cancelled? true)
        (terminate-process! process)
        (throw (CancellationException. "LLM call cancelled")))
      (try
        (.write stdin (.getBytes prompt "UTF-8"))
        (.close stdin)
        (stage! :stdin-complete {})
        (catch java.io.IOException e
          ;; A CLI that rejects its invocation may close stdin immediately.
          ;; Preserve its exit code and stderr instead of masking them with a
          ;; broken-pipe exception. An alive process still indicates a real I/O
          ;; failure (or a cancellation race handled by the outer catch).
          (when (.isAlive process)
            (throw e))))
      (let [result-event (loop [line (cli-process/read-line-bounded stdout-reader stdout-remaining)
                                result nil first-line? true]
                           (if (nil? line)
                             result
                             (let [_ (when first-line? (stage! :first-stdout-line {}))
                                   _ (host-scope/progress!)
                                   _ (when (and cancel? (cancel?)) (stop!))
                                   event (parse-json-line line)]
                               (when (= "rate_limit_event" (:type event))
                                 (record-rate-limit! (:rate_limit_info event)))
                               (when event
                                 (some->> (request-start-tokens event) (vswap! requests conj))
                                 (some->> (extract-thinking-delta event) (.append thinking))
                                 (when on-text
                                   (when-let [text (extract-text-delta event)]
                                     (on-text text))))
                               (recur (cli-process/read-line-bounded stdout-reader stdout-remaining)
                                      (if (and event (= "result" (:type event)))
                                        event
                                        result) false))))
            exit-code (.waitFor process)
            _ (stage! :process-exited {:exit-code exit-code :pid (.pid process)})
            stderr @stderr-future]
        (when @cancelled?
          (throw (CancellationException. "LLM call cancelled")))
        ;; An error result carries an error message, never a model reply. The
        ;; CLI's own budget ceiling (`--max-budget-usd`) is not a failure of
        ;; the call: it reports what the turns cost, which is settled, and
        ;; says the budget stopped it (`:budget-stopped?`).
        (when (and (:is_error result-event) (not= "error_max_budget_usd" (:subtype result-event)))
          (let [text (str (:result result-event))
                usage (call-usage result-event)
                data (cond-> {:exit-code exit-code :subtype (:subtype result-event)
                              :result text :stderr stderr}
                       (and usage (every-request-counted? result-event)) (assoc :usage usage))]
            (throw (if (or (usage-limited?)
                           (re-find #"(?i)usage limit|hit your .*limit|rate limit" text))
                     (usage-limit-error (str "Claude subscription usage limit: " text) data)
                     (ex-info (str "claude CLI error: " text) data)))))
        (if result-event
          (let [model-usage (:modelUsage result-event)
                model-key (first (keys model-usage))
                raw-content (or (:result result-event) "")
                ;; Parse tool calls from response text
                {:keys [text tool-calls]} (if (seq tools)
                                            (update (parse-tool-calls raw-content
                                                                      (set (keep :name tools)))
                                                    :tool-calls #(some->> % (coerce-arguments tools) not-empty))
                                            {:text raw-content :tool-calls nil})]
            (cond->
             {:content text
              :reasoning (not-empty (str/trim (str thinking)))
              :tool-calls tool-calls
              :usage (call-usage result-event)
              :stop-reason (if (seq tool-calls) :tool-use :end-turn)}
              (= "error_max_budget_usd" (:subtype result-event))
              (assoc :content "" :tool-calls nil :stop-reason :budget :budget-stopped? true)
              true (assoc
                    :model (when model-key (name model-key))
                    :served (into #{} (map name) (keys model-usage))
                    :id (:session_id result-event)
                    :cost-usd (:total_cost_usd result-event))))
          (throw (ex-info (str "claude CLI failed (exit " exit-code ")")
                          {:exit-code exit-code
                           :stderr stderr
                           :result result-event}))))
      (catch Throwable t
        ;; The stop can destroy the process between any two stream
        ;; operations. Cancellation remains the public outcome regardless of
        ;; which blocked I/O operation observes process death first.
        (if (and @cancelled? (not (instance? CancellationException t)))
          (throw (doto (CancellationException. "LLM call cancelled")
                   (.initCause t)))
          (throw t)))
      (finally
        (host-scope/unwatch-stream!)
        ;; Process termination plus closing all streams releases reader
        ;; futures on success, cancellation, callback failure, and malformed
        ;; output. Terminate first: closing a reader waits for the reader's
        ;; lock, which the stderr future holds while it blocks in a read, so
        ;; with the process still alive (a callback that threw) the close
        ;; would wait for the CLI to exit by itself.
        (stage! :cleanup-start {:pid (.pid process)})
        (terminate-process! process)
        (close-quietly! stdin)
        (close-quietly! stdout-reader)
        (close-quietly! stderr-reader)
        (stage! :cleanup-complete {:pid (.pid process)})
        (when-not (.isDone stderr-future)
          (future-cancel stderr-future))))))

;; ============================================================================
;; Provider Record
;; ============================================================================

(defrecord ClaudeCodeProvider [config]
  p/LLMProvider

  (provider-id [_] :claude-code)
  (api-type [_] :claude-code-cli)

  (build-request [_ _messages _opts]
    (throw (ex-info "ClaudeCodeProvider uses DirectChat, not HTTP requests" {})))
  (create-accumulator [_ _model-def]
    (throw (ex-info "ClaudeCodeProvider uses DirectChat, not SSE accumulation" {})))
  (accumulate-event [_ _state _event-type _event-data _model-def]
    (throw (ex-info "ClaudeCodeProvider uses DirectChat, not SSE accumulation" {})))
  (extract-response [_ _state]
    (throw (ex-info "ClaudeCodeProvider uses DirectChat, not SSE accumulation" {})))

  p/DirectChat

  (direct-chat [_ messages opts]
    (log/info :claude-code/chat-start "Claude Code CLI chat" {:model (:model opts)
                                                              :message-count (count messages)
                                                              :tools (count (:tools opts))
                                                              :streaming? (some? (:on-text opts))})
    ;; Don't spend a subprocess on a call the subscription will reject.
    (when (usage-limited?)
      (throw (usage-limit-error "Claude subscription usage limit active" {})))
    (let [parsed (run-claude-streaming messages opts)
          wanted (resolve-cli-model (:model opts))]
      ;; An exact model asked for and another served: a fault (the cell runs
      ;; again), never a result recorded under the wrong model.
      (when (and (str/starts-with? wanted "claude-") (seq (:served parsed))
                 (not (contains? (:served parsed) wanted)))
        (throw (ex-info (str "Claude Code CLI served " (str/join ", " (sort (:served parsed)))
                             " for " wanted)
                        {:status 502 ::model-mismatch true
                         :wanted wanted :served (:served parsed)
                         ;; it was answered, so it is paid
                         :usage (:usage parsed)})))
      (when (pos? (or (:other-models-microdollars (:usage parsed)) 0))
        (log/warn :claude-code/other-models "The Claude Code CLI also called other models for this call; their cost is part of it" {:wanted wanted :served (:served parsed)
                                                                                                                                    :microdollars (:other-models-microdollars (:usage parsed))}))
      (log/info :claude-code/chat-complete "Claude Code CLI chat complete" {:model (:model parsed)
                                                                            :usage (:usage parsed)
                                                                            :cost-usd (:cost-usd parsed)
                                                                            :stop-reason (:stop-reason parsed)
                                                                            :tool-calls (mapv :name (:tool-calls parsed))})
      parsed))

  p/BoundedDirectChat

  (dispatch-extent [_ messages opts]
    ;; The agent mode (MCP tools into the Run's work room) takes up to
    ;; `agent-max-turns` turns: it has no bound of its own, so it reserves
    ;; the whole grant of its Run and settles what the CLI reports at the
    ;; end. Every other call under a model scope is one model call of known
    ;; input, and runs in the explicit text mode, where the CLI enforces its
    ;; output limit: also one whose caller named no mode (a judge, a tool's
    ;; model call, a compaction), which would else reserve, and on a failure
    ;; forfeit, a whole wallet for one answer.
    (if (agent-call? opts)
      {:whole-grant? true :opts opts}
      (binding [*call-settings* (or *call-settings* @settings)]
        (let [opts (assoc opts :execution-mode :text)
              {:keys [message prompt system]} (text-call-input messages opts nil)
              limit (registry/max-output (:model opts))
              requested (:max-tokens opts)
            ;; the CLI caps each request's max_tokens at
            ;; CLAUDE_CODE_MAX_OUTPUT_TOKENS, which a lower value lowers
              max-output (if (and (pos-int? requested) (pos-int? limit) (< requested limit)) requested limit)]
          {:body (or message {:prompt prompt :system system})
           :body-bytes (+ (alength (.getBytes ^String (str prompt) "UTF-8"))
                          (alength (.getBytes ^String (str system) "UTF-8")))
           :max-output max-output
           :opts (cond-> opts (pos-int? max-output) (assoc ::max-output-tokens max-output))}))))

  p/ToolFormatter

  (format-tools [_ tools]
    (mapv (fn [{:keys [name description parameters]}]
            {:name name :description description :parameters parameters})
          tools))

  p/MessageFormatter

  (format-messages [_ messages _model]
    ;; Text-based: format as Human/Assistant conversation with <tool_result> blocks
    ;; This is used when building multi-turn conversations for claude -p stdin
    (mapv (fn [msg started?]
            (let [role (:message/role msg)]
              (case role
                ;; A note added while the conversation runs (a budget alert, a
                ;; correction) stays where it was added: in the system prompt,
                ;; which comes first, it would change the start of every later
                ;; call, and the whole conversation would be written to the
                ;; cache again. A summary stands for what came before, so it
                ;; stays in the system prompt.
                :system
                {:role (if (and started? (not (:message/compacted? msg))) "note" "system")
                 :content (:message/content msg)}
                :tool-result
                {:role "user"
                 :content (str "<tool_result name=\""
                               (or (:message/tool-use-id msg) "unknown")
                               "\">\n" (:message/content msg) "\n</tool_result>")}
                :assistant
                (let [tool-uses (:message/tool-uses msg)
                      text (:message/content msg)
                      tool-blocks (when (seq tool-uses)
                                    (str/join "\n"
                                              (map (fn [tu]
                                                     (str "<tool_use>\n"
                                                          (json/write-value-as-string
                                                           {:name (quirks/clean-tool-name (:tool-use/name tu))
                                                            :input (tool-schema/input-entity->args (:tool-use/input tu))})
                                                          "\n</tool_use>"))
                                                   tool-uses)))]
                  {:role "assistant"
                   :content (str (or text "") (when tool-blocks (str "\n" tool-blocks)))})
                ;; Default
                {:role (name role)
                 :content (:message/content msg)})))
          messages
          (reductions #(or %1 (not= :system (:message/role %2))) false messages))))

;; ============================================================================
;; Constructors
;; ============================================================================

(defn create
  "Create a Claude Code CLI provider instance."
  [config]
  (->ClaudeCodeProvider config))

(defn create-if-available
  "Create Claude Code provider if the claude CLI is available."
  [config]
  (try
    (let [process (.start (ProcessBuilder. ["claude" "--version"]))
          exit (.waitFor process)]
      (when (zero? exit)
        (create config)))
    (catch Exception _ nil)))
