(ns dvergr.chat.agent
  "The non-reactive agent-turn core.

   `run-agent-turn!` executes exactly ONE LLM round-trip against a ChatContext:
   maybe-compact, format messages per provider, call the model, run the
   on-reply hook, account tokens, persist the assistant message + sanitized
   tool-uses, execute tool calls, persist tool results, and return
   :continue | :complete | :cancelled | :error, or the closed controlled-stop
   outcome in `dvergr.chat.outcome`. The LOOPING around this core
   is the driver's job — production rooms drive it from
   `dvergr.discourse.llm` (the participant on-message turn loop)."
  (:require [boring.core :as boring]
            [clojure.string :as str]
            [dvergr.artifact :as artifact]
            [dvergr.chat.context :as chat-ctx]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.outcome :as outcome]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.provider :as model-provider]
            [dvergr.model.provider-errors :as provider-errors]
            [dvergr.model.providers :as model-providers]
            [dvergr.model.registry :as model-registry]
            [dvergr.model.quirks :as quirks]
            [dvergr.tools :as tools]
            [dvergr.sandbox.workspace :as workspace]
            [datahike.api :as dh]
            [taoensso.telemere :as tel]
            [dvergr.model.pricing :as pricing]))

;; ============================================================================
;; Convert ChatContext messages to API format
;; ============================================================================

(defn messages->api-format
  "Convert chat-ctx messages to the provider's API format via its
   MessageFormatter protocol implementation — the ONE formatting path.

   Throws loudly for an unregistered provider or one without a formatter:
   the LLM call itself requires a registered instance (model.chat resolves
   via get-provider!), so a silent fallback formatter could only produce
   messages for a call that cannot happen — while drifting out of sync with
   the real per-provider formatting (tool-call conventions, replay guards,
   model quirks)."
  [messages provider model]
  (let [instance (model-providers/get-provider! provider)]
    (when-not (model-provider/implements-message-formatter? instance)
      (throw (ex-info "Provider has no MessageFormatter implementation"
                      {:provider provider :model model})))
    (model-provider/format-messages instance messages model)))

;; ============================================================================
;; Doom Loop Detection
;; ============================================================================

(def ^:const doom-loop-threshold
  "Number of identical tool calls before injecting a warning."
  3)

(defn detect-doom-loop
  "Detect if the agent is stuck calling the same tool with the same arguments
   and getting the same result back.

   Checks the last N assistant messages for repeated tool calls. A repeat
   whose result differs is progress, not a loop: reloading a file after
   editing it is the same call, but it sees the edit.
   Returns the repeated tool-use map if a doom loop is detected, nil otherwise."
  [messages]
  (let [results (into {} (keep (fn [m]
                                 (when (= :tool-result (:message/role m))
                                   [(:message/tool-use-id m) (:message/content m)])))
                      messages)
        fingerprint #(hash [(select-keys % [:tool-use/name :tool-use/input])
                            (get results (:tool-use/id %))])
        recent-tool-calls (->> (reverse messages)
                               (filter #(= :assistant (:message/role %)))
                               (take 4)
                               (mapcat :message/tool-uses)
                               (take (* doom-loop-threshold 2)))
        freqs (frequencies (map fingerprint recent-tool-calls))]
    (when-let [repeated-hash (some (fn [[h cnt]] (when (>= cnt doom-loop-threshold) h))
                                   freqs)]
      ;; Return the actual repeated tool call for diagnostics
      (first (filter #(= repeated-hash (fingerprint %)) recent-tool-calls)))))

(def fragment-nudge
  "Corrective shown to a model that emitted code as its message instead of
   calling a tool. Names the mistake and the fix, without scolding — and it is
   idempotent: `nudged-for-fragment?` matches on this exact text so we say it at
   most once per turn loop."
  (str "Your last message was CODE or a tool call written as text, not a reply "
       "to the room. Nobody ran it and nobody read it.\n\n"
       "If you meant to execute it, call the tool itself (for code, `clojure_eval` "
       "with the code as the `code` argument) — a call or code placed in the "
       "message body is never executed.\n\n"
       "If you meant to speak to the humans, write prose."))

(def empty-response-nudge
  "One bounded retry instruction for a model that returned neither content nor
   tool calls. Without it, a tool-bearing prior assistant message can be mistaken
   for the final result."
  (str "Your last response was empty: it contained neither a reply nor a tool "
       "call. If the work is complete, reply with the concrete result. If more "
       "work is needed, call an available tool. Do not return an empty response."))

(defn- empty-response-note [chat-ctx run-id]
  (let [latest-user
        (->> (chat-ctx/get-messages chat-ctx)
             reverse
             (filter #(#{:user "user"} (or (:role %) (:message/role %))))
             first)
        latest-user-id (or (:id latest-user) (:message/id latest-user))
        scope (or run-id latest-user-id (:chat-id chat-ctx))]
    (str empty-response-nudge "\n\nRetry scope: " scope)))

(defn- has-system-note? [chat-ctx note]
  (->> (chat-ctx/get-messages chat-ctx)
       (some (fn [m]
               (and (#{:system "system"} (or (:role m) (:message/role m)))
                    (= note (or (:content m) (:message/content m))))))
       boolean))

(defn- nudged-for-fragment?
  "Have we already told this agent, in this turn loop, that it fumbled code into
   the prose channel? A second identical nudge cannot help — if the model does
   it twice, let the turn end rather than burning budget in a nudge loop."
  [chat-ctx]
  (has-system-note? chat-ctx fragment-nudge))

;; ============================================================================
;; Agent Turn (Non-Reactive Core)
;; ============================================================================

(def ^:dynamic *turn-failure*
  "When bound to a volatile, a turn that ends in `:error` records why:
   `{:kind :model|:infrastructure|:fake-script :cause text}`. `:model` is the
   model's own failure (it gave no answer), a verdict about the model;
   `:infrastructure` is the path to it failing (transport, provider limits),
   not a verdict; `:fake-script` a fake model's script that does not fit the
   conversation (`dvergr.model.fake`), not a verdict either."
  nil)

(def ^:dynamic *run-activity*
  "When a Run binds it to a volatile of a map, a turn records `:acted? true`
   when the model called tools, and `:silent? true` when the model, having
   acted, replied empty twice: done, with no reply (Codex answers its output
   schema with `{content: \"\", tool_calls: []}` then). The Run's answer is
   then empty. Unbound (room drivers, protocols, interactive use), a second
   empty reply fails the turn."
  nil)

(def ^:private named-failure-kinds
  "The kinds of failure an exception may name itself (`::failure` in its
   ex-data): a fake model's script that does not fit
   (`dvergr.model.fake/diagnostic`)."
  #{:fake-script})

(defn- failure-of-exception
  "Classify a turn exception: one that names its failure
   (`::failure {:kind :cause}` in its ex-data) of a kind in
   `named-failure-kinds`, with a text cause, is that kind and cause (the
   cause is retained only when it is one of the harness's own,
   `dvergr.chat.outcome/harness-causes`); transport and provider failures
   are infrastructure; anything else is a harness error, also not a
   verdict. Typed, never the exception's text
   (`provider-errors/exception-failure`)."
  [^Throwable e]
  (or (some #(let [{:keys [kind cause]} (::failure (ex-data %))]
               (when (and (contains? named-failure-kinds kind) (string? cause))
                 {:kind kind
                  :cause (if (provider-errors/harness-cause? cause outcome/harness-causes)
                           cause
                           "unclassified")}))
            (take-while some? (iterate ex-cause e)))
      (provider-errors/exception-failure e)))

(defn- record-failure! [failure]
  (when-let [v *turn-failure*] (vreset! v failure)))

(def ^:private max-argument-bytes
  "The largest argument a call record keeps in its encoding."
  (* 1024 1024))

(defn- kind
  "The kind of value `x` is, as `exactly=` compares it: a record by its
   class; a map, a set, sorted or not; a vector; a seq; any other value by
   its class."
  [x]
  (cond (record? x) (class x)
        (map? x) (if (sorted? x) :sorted-map :map)
        (set? x) (if (sorted? x) :sorted-set :set)
        (vector? x) :vector
        (seq? x) :seq
        :else (class x)))

(defn- exactly=
  "Whether `b` is `a` exactly, more strictly than `=`: equal, and at every
   level of the same kind (`kind`: a list is not a vector, a sorted map not
   an unsorted one, a Float not a Double), with the same metadata, and a
   floating-point number with the same bits (-0.0 is not 0.0; a NaN is not
   `=` to itself, so never exactly)."
  [a b]
  (and (= (kind a) (kind b))
       (= (meta a) (meta b))
       (cond
         (map? a) (and (= (count a) (count b))
                       (every? (fn [[k v]] (when-let [e (find b k)]
                                             (and (exactly= k (key e)) (exactly= v (val e)))))
                               a))
         (set? a) (and (= (count a) (count b))
                       (every? #(and (contains? b %) (exactly= % (get b %))) a))
         (sequential? a) (and (= (count a) (count b)) (every? true? (map exactly= a b)))
         (instance? Double a) (and (= a b) (= (Double/doubleToRawLongBits a) (Double/doubleToRawLongBits b)))
         (instance? Float a) (and (= a b) (= (Float/floatToRawIntBits a) (Float/floatToRawIntBits b)))
         (instance? java.math.BigDecimal a) (.equals ^java.math.BigDecimal a b)
         :else (= a b))))

(defn- argument-record
  "What a call record keeps of the argument `input` its call is dispatched
   with: `[bytes exact?]`, its boring encoding (the `:archival` profile,
   nesting at most 64 deep, at most `max-argument-bytes`) and whether that decodes to exactly `input`
   (`exactly=`: a NaN, a record without a registered constructor, and a
   list, which this boring version reads back as a vector, do not), or `[nil false]`
   when it has none (a type boring does not encode, too deep, too large)."
  [input]
  (try
    (let [^bytes bs (boring/encode input {:profile :archival :max-depth 64})]
      (if (<= (alength bs) max-argument-bytes)
        [bs (exactly= input (boring/decode bs {:max-depth 64}))]
        [nil false]))
    (catch Exception _ [nil false])))

(defn- record-tool-call-start!
  "Record a tool call as `:running` before it executes, so a call in flight is
   visible (and timed from its real start). Returns its id, or nil when the
   record could not be written; analytics never fail a turn."
  [conn {:keys [name input tool-use-id run-id started-at message-id position]}]
  (let [call-id (java.util.UUID/randomUUID)
        argument (argument-record input)]
    (try
      (dh/transact conn [(cond-> {:tool-call/id call-id
                                  :tool-call/name name
                                  ;; fixed printer settings: the record
                                  ;; is what the call was made with,
                                  ;; whatever the thread binds
                                  :tool-call/input (artifact/canonical-edn input)
                                  ;; the argument itself, and whether its
                                  ;; encoding is exactly it
                                  :tool-call/exact? (second argument)
                                  :tool-call/tool-use-id tool-use-id
                                  :tool-call/status :running
                                  :tool-call/started-at (java.util.Date. (long started-at))}
                           run-id (assoc :tool-call/run-id run-id)
                           (first argument) (assoc :tool-call/argument (first argument))
                           ;; the exact occurrence: the assistant message and
                           ;; the call's index among its tool uses
                           message-id (assoc :tool-call/message-id message-id
                                             :tool-call/position (long position)))])
      call-id
      (catch Exception e
        (tel/log! {:level :warn :id :agent/tool-call-persist-error :error e}
                  "Failed to persist tool-call start")
        nil))))

(defn- record-tool-call-end!
  "Complete the record `call-id` with the call's `result`: status, outcome,
   duration, authorization, and when it ended."
  [conn call-id result duration-ms]
  (try
    (let [error? (= :error (:type result))
          {:keys [decision sources subject-type subject-id action
                  resource-type resource-id grant-id]}
          (:authorization result)]
      (dh/transact conn
                   [(cond-> {:tool-call/id call-id
                             :tool-call/result (pr-str (select-keys result [:type :content :error]))
                             :tool-call/duration-ms duration-ms
                             :tool-call/error? error?
                             :tool-call/status (if error? :error :completed)
                             :tool-call/ended-at (java.util.Date.)}
                      decision (assoc :tool-call/authorization-decision decision)
                      sources (assoc :tool-call/authorization-source sources)
                      subject-type (assoc :tool-call/authorization-subject-type subject-type)
                      subject-id (assoc :tool-call/authorization-subject-id (str subject-id))
                      action (assoc :tool-call/authorization-action action)
                      resource-type (assoc :tool-call/authorization-resource-type resource-type)
                      resource-id (assoc :tool-call/authorization-resource-id (str resource-id))
                      grant-id (assoc :tool-call/authorization-grant-id (str grant-id)))]))
    (catch Exception e
      (tel/log! {:level :warn :id :agent/tool-call-persist-error :error e}
                "Failed to persist tool-call result"))))

(defn run-agent-turn!
  "Execute a single agent turn.

   This is the core non-reactive turn logic:
   1. Check for compaction (auto-compact if threshold reached)
   2. Get active messages (filtered by compaction point)
   3. Call LLM
   4. Execute tool calls if any, creating tool-call/* analytics entities
   5. Add response messages to chat with turn numbers

   Options:
   - :provider - LLM provider
   - :model - LLM model
   - :tools - Tool registry
   - :tool-ctx - Tool execution context
   - :actor - the agent the turn runs for, when there is no :tool-ctx (its
              tool calls are authorized as it; without either they are refused)
   - :on-text - Callback for text chunks
   - :on-reply - (fn [reply-content] → {:content str :notes [str…]}) optional
                 embedder hook run on the assistant's text reply BEFORE it is
                 added to the chat-ctx. :content replaces the reply (e.g. rewrite
                 references) so the agent's own next-turn copy carries it; each
                 :note is injected as a {:role :system} message the agent reads
                 next turn (same channel as budget alerts). Fail-safe: a throw or
                 nil return leaves the reply untouched.
   - :auto-compact? - Enable automatic compaction (default true)
   - :compaction-model - Model for summarization
   - :turn-number - Current turn number (for message grouping)
   - :before-dispatch - trusted Run hook at the candidate's transport handoff
   - :model-opts - further options of the model call, as `model.chat/chat`
                   takes them (`:parallel-tool-calls`, `:effort`, ...)

   Returns:
   - :continue if more turns needed (tool calls made)
   - :complete if agent is done (no tool calls)
   - :cancelled if the turn was cancelled
   - :error if something failed"
  [chat-ctx {:keys [provider model tools tool-ctx actor on-text auto-compact? compaction-model turn-number cancel?
                    system-suffix on-reply run-id model-opts before-dispatch]
             :or {auto-compact? true}}]
  (try
    ;; Check for automatic compaction before turn
    (when auto-compact?
      (compaction/maybe-compact! chat-ctx
                                 :model (or compaction-model
                                            (model-registry/get-default :compaction-model)
                                            "accounts/fireworks/models/minimax-m3")
                                 :provider (or provider :fireworks)
                                 :context-window (or (model-registry/context-window
                                                      (model-registry/resolve-alias model))
                                                     128000)))

    (let [model (model-registry/resolve-alias model)
          ;; Get active messages (filtered by compaction point)
          messages (cond->> (compaction/get-active-messages chat-ctx)
                     ;; Transient per-turn system note (e.g. the /plan-mode
                     ;; guideline): appended to the FIRST system message for THIS
                     ;; call ONLY — never written back to chat-ctx. Mirrors the
                     ;; daemon's per-turn system-prompt suffix without polluting
                     ;; the persistent conversation. Active messages carry
                     ;; ns-qualified keys (:message/role / :message/content); be
                     ;; robust to the plain-key shape too (tests).
                     system-suffix
                     (map-indexed (fn [i m]
                                    (if (and (zero? i)
                                             (= :system (or (:message/role m) (:role m))))
                                      (cond
                                        (contains? m :message/content)
                                        (update m :message/content str "\n\n" system-suffix)
                                        (contains? m :content)
                                        (update m :content str "\n\n" system-suffix)
                                        :else m)
                                      m))))
          api-messages (messages->api-format messages provider model)

          _ (tel/log! {:level :info :id :agent/llm-call
                       :data {:provider provider :model model
                              :messages (count api-messages)
                              :tools (count tools)
                              :turn turn-number}}
                      "LLM call starting")

          ;; Call LLM using new model abstraction. :cancel? is polled
          ;; per SSE event inside model-chat/chat so Esc closes the
          ;; socket mid-stream and stops billed-token generation.
          response (try
                     (let [opts (merge model-opts
                                       {:model model
                                        :provider provider
                                        :tools (if tools
                                                 (tools/tool-definitions tools)
                                                 (tools/tool-definitions))
                                        :on-text (or on-text (fn [_]))
                                        :cancel? cancel?})]
                       (binding [model-provider/*before-dispatch* before-dispatch]
                         (model-chat/chat api-messages opts)))
                     (catch Throwable error
                       ;; A failed/partial exchange can have generated
                       ;; tokens without delivering an authoritative report.
                       (try (chat-ctx/mark-usage-incomplete! chat-ctx nil)
                            (catch Throwable marking (.addSuppressed error marking)))
                       (throw error)))

          ;; Extract from new response format
          {:keys [content tool-calls usage stop-reason reasoning]} response
          ;; Charge and attribute the execution id returned by model.chat.
          model (or (:model response) model)
          _ (tel/log! {:level :info :id :agent/llm-response
                       :data {:stop-reason stop-reason
                              :tool-calls (mapv :name tool-calls)
                              :content-len (count content)
                              :tokens usage}}
                      "LLM response received")

          ;; Product reference hook: let the embedder rewrite outbound
          ;; references in the reply (e.g. bare [[Title]] → [[dh://…]]) so the
          ;; agent's OWN next-turn copy — and the reply it posts — carry
          ;; resolved links, and surface system notes for anything the embedder
          ;; couldn't resolve. The notes are injected below exactly like a
          ;; budget alert, so the agent sees the feedback next turn without a
          ;; visible message or an extra turn. Fail-safe: a hook error (or a nil
          ;; return) leaves the reply untouched — a product hook must never
          ;; break a turn.
          reply-hook  (when (and on-reply (string? content) (seq content))
                        (try (on-reply content)
                             (catch Throwable t
                               (tel/log! {:level :warn :id :agent/on-reply-failed
                                          :data {:error (.getMessage t)}}
                                         "on-reply hook threw; using raw reply")
                               nil)))
          content     (or (:content reply-hook) content)
          reply-notes (:notes reply-hook)

          ;; Account for token usage and capture threshold warnings. A
          ;; governed call's settlement already paid it (`:usage-settled`):
          ;; recorded and counted, not charged again.
          _ (chat-ctx/mark-usage-incomplete! chat-ctx usage)
          settled? (boolean (:usage-settled response))
          ;; the answer's one price (`dvergr.model.pricing`): carried from its
          ;; settlement, else priced once here; cached input (inside
          ;; :input-tokens) and the writes kept an hour at their own rates; an
          ;; unpriced model's usage is recorded without a price
          priced (or (:priced response)
                     (pricing/priced-usage model usage))
          results (chat-ctx/account-priced-usage!
                   chat-ctx model priced
                   {:settled? settled? :prompt-tokens (:input-tokens usage)
                    :parts (cond-> [] (:input-tokens usage) (conj :input) (:output-tokens usage) (conj :output))})
          input-result (:input results)
          output-result (:output results)

          ;; Inject threshold warnings as system messages
          _ (doseq [result [input-result output-result]
                    :when (:threshold-crossed? result)]
              (chat-ctx/add-system-note! chat-ctx
                                         (str "⚠️ BUDGET ALERT: " (:threshold-message result))
                                         :important? true))

          _ (when (and (seq tool-calls) *run-activity*)
              (vswap! *run-activity* assoc :acted? true))

          ;; Add assistant message if there's content
          assistant (when (or (not (str/blank? content)) (seq tool-calls))
                      (chat-ctx/add-message! chat-ctx
                                             {:role :assistant
                                              :content (if (empty? content)
                                                         (str "Tool calls: " (mapv :name tool-calls))
                                                         content)
                                              ;; Interleaved-thinking trace, fed back to
                                              ;; the model next turn (see openai provider).
                                              :reasoning reasoning
                                              ;; Sanitize BEFORE persisting: a leaked
                                              ;; GLM envelope in the name or a nil
                                              ;; argument map, once durable, makes every
                                              ;; later turn replay an invalid tool_call
                                              ;; and 400 forever (bricks the room). This
                                              ;; is the load-bearing guard.
                                              :tool-uses (when (seq tool-calls)
                                                           (mapv (fn [tc]
                                                                   (let [{:keys [id name input]}
                                                                         (quirks/sanitize-tool-call tc)]
                                                                     {:tool-use/id id
                                                                      :tool-use/name name
                                                                      :tool-use/input input}))
                                                                 tool-calls))
                                              :tokens (:output-tokens usage)
                                              :turn-number turn-number}))

          ;; Surface embedder reply notes (e.g. unresolvable links) as system
          ;; messages the agent reads next turn — same channel as budget alerts.
          _ (doseq [note reply-notes
                    :when (and (string? note) (seq note))]
              (chat-ctx/add-system-note! chat-ctx note))]

      ;; Handle tool calls
      (if (seq tool-calls)
        (let [_ (tel/log! {:level :info :id :agent/tool-calls
                           :data {:tools (mapv :name tool-calls)
                                  :turn turn-number}}
                          "Executing tools")
              ;; Use passed tool-ctx or create default. Thread cancel?
              ;; through so individual tools (clojure_eval, future shell)
              ;; can short-circuit; we also check between tools.
              ctx (or (some-> tool-ctx (assoc :cancel? cancel?))
                      (tools/make-context {:execution-ctx (chat-ctx/selected-execution-context chat-ctx)
                                           :cancel? cancel?
                                           :actor actor}))

              ;; Execute tools sequentially. Reduce instead of mapv so a
              ;; mid-batch cancel stops dispatching further calls — any
              ;; remaining tools get a synthetic :cancelled result so the
              ;; LLM history stays coherent (one result per tool_use_id).
              results (reduce
                       (fn [acc [position {:keys [id name input]}]]
                         (let [cancelled? (and cancel? (cancel?))]
                           (if cancelled?
                             (conj acc {:id id
                                        :result {:type :error
                                                 :content "[cancelled before execution]"
                                                 :error "cancelled"}
                                        :duration-ms 0})
                             (let [start-time (System/currentTimeMillis)
                                   conn (:db-conn chat-ctx)
                                   call-id (when conn
                                             (record-tool-call-start! conn {:name name :input input
                                                                            :tool-use-id id :run-id run-id
                                                                            :started-at start-time
                                                                            :message-id (:message/id assistant)
                                                                            :position position}))
                                    ;; P2c: resolve clojure_eval's (require …) against
                                    ;; the room's own and attached repos.
                                   result (try
                                            (binding [workspace/*workspace-roots* (:workspace-roots ctx)]
                                              (tools/execute name input (assoc ctx :tool-use-id id)))
                                            (catch Throwable t
                                              (when call-id
                                                (record-tool-call-end! conn call-id
                                                                       {:type :error :error (or (ex-message t) (str t))}
                                                                       (- (System/currentTimeMillis) start-time)))
                                              (throw t)))
                                   duration-ms (- (System/currentTimeMillis) start-time)]
                               (when call-id
                                 (record-tool-call-end! conn call-id result duration-ms))
                               (conj acc {:id id :result result :duration-ms duration-ms})))))
                       []
                       (map-indexed vector tool-calls))

              _ (tel/log! {:level :info :id :agent/tool-results
                           :data {:tools (mapv (fn [r]
                                                 {:id (:id r)
                                                  :error? (= :error (get-in r [:result :type]))
                                                  :duration-ms (:duration-ms r)})
                                               results)
                                  :turn turn-number}}
                          "Tool results ready")]

          ;; Add tool results to chat
          (doseq [{:keys [id result]} results]
            (chat-ctx/add-message! chat-ctx
                                   {:role :tool-result
                                    :tool-use-id id
                                    :content (or (:content result)
                                                 (:error result)
                                                 (pr-str result))
                                    :turn-number turn-number}))
          ;; Loop bound: if the agent is repeating the SAME tool call with the
          ;; same args and making no progress, stop the auto-continue cycle
          ;; instead of spinning until budget runs out. History stays coherent
          ;; (tool_uses + their results are both present); a nudge tells the
          ;; model why it stopped, and the next human turn resumes it. This
          ;; finally wires detect-doom-loop, which was dead code.
          (if-let [looped (detect-doom-loop (chat-ctx/get-messages chat-ctx))]
            (do
              (tel/log! {:level :warn :id :agent/doom-loop
                         :data {:tool (:tool-use/name looped) :turn turn-number}}
                        "Repeated identical tool call with no progress — ending turn cycle")
              (chat-ctx/add-system-note! chat-ctx
                                         (str "You have called `" (:tool-use/name looped)
                                              "` with identical arguments "
                                              doom-loop-threshold "+ times without making "
                                              "progress. Stop repeating it — either take a "
                                              "materially different approach, or reply to the "
                                              "room describing what you found and what is "
                                              "blocking you.")
                                         :important? true)
              outcome/repeated-tool-call)
            :continue))

        ;; No tool calls. Usually that means the agent is done — but a model can
        ;; also fumble its code into the PROSE channel (stop_reason=stop, no
        ;; tool_calls, content = a code fragment). Read literally, that ends the
        ;; turn and posts the fragment to the room as if it were an answer: the
        ;; agent appears to spill code and quit mid-task. It hasn't finished; it
        ;; misaddressed a tool call. Name that once and let it try again — the
        ;; turn loop is bounded by BUDGET, not by a turn cap, so one corrective
        ;; turn costs a few cents and rescues the work.
        (cond
          ;; Cut off at the output limit before any answer or tool call (a
          ;; reasoning model can spend the whole limit thinking): not an empty
          ;; answer, and a nudge to take smaller steps usually fixes it.
          (and (str/blank? content) (#{:length :max-tokens} stop-reason))
          (let [note (str "Your previous reply was cut off at the output limit before it "
                          "produced an answer or a tool call. Take smaller steps: think "
                          "briefly, and write one file per tool call.")]
            (if-not (has-system-note? chat-ctx note)
              (do
                (tel/log! {:level :warn :id :agent/output-truncated
                           :data {:turn turn-number :run-id run-id}}
                          "Model output cut off at the token limit — requesting smaller steps")
                (chat-ctx/add-system-note! chat-ctx note :important? true)
                :continue)
              (do
                (tel/log! {:level :error :id :agent/repeated-output-truncation
                           :data {:turn turn-number :run-id run-id}}
                          "Model output cut off at the token limit again")
                (record-failure! {:kind :model
                                  :cause "output cut off at the output-token limit"})
                :error)))

          (str/blank? content)
          (let [note (empty-response-note chat-ctx run-id)]
            (if-not (has-system-note? chat-ctx note)
              (do
                (tel/log! {:level :warn :id :agent/empty-response
                           :data {:turn turn-number :run-id run-id}}
                          "Model returned no content or tools — requesting one bounded retry")
                (chat-ctx/add-system-note! chat-ctx note :important? true)
                :continue)
              (if (some-> *run-activity* deref :acted?)
                ;; Twice silent after this Run acted: done, with no reply
                ;; (the Run answers "", not an earlier message)
                (do
                  (vswap! *run-activity* assoc :silent? true)
                  (tel/log! {:level :warn :id :agent/silent-finish
                             :data {:turn turn-number :run-id run-id}}
                            "Model ended silently after acting — turn complete without a reply")
                  :complete)
                (do
                  (tel/log! {:level :error :id :agent/repeated-empty-response
                             :data {:turn turn-number :run-id run-id}}
                            "Model returned an empty response after corrective retry")
                  (record-failure! {:kind :model
                                    :cause "empty response after a corrective retry"})
                  :error))))

          (and (quirks/code-fragment? content)
               (not (nudged-for-fragment? chat-ctx)))
          (do
            (tel/log! {:level :warn :id :agent/code-in-prose-channel
                       :data {:turn turn-number
                              :preview (subs (str content) 0 (min 80 (count (str content))))}}
                      "Model emitted code as content instead of a tool call — nudging")
            (chat-ctx/add-system-note! chat-ctx fragment-nudge :important? true)
            :continue)

          :else
          :complete)))

    (catch java.util.concurrent.CancellationException _
      (tel/log! {:level :info :id :agent/turn-cancelled} "Agent turn cancelled")
      :cancelled)
    (catch Exception e
      (tel/log! {:level :error :id :agent/turn-error :error e} "Agent turn error")
      (record-failure! (failure-of-exception e))
      :error)))
