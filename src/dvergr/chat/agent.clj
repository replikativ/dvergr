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
  (:require [clojure.string :as str]
            [dvergr.chat.context :as chat-ctx]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.outcome :as outcome]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.provider :as model-provider]
            [dvergr.model.providers :as model-providers]
            [dvergr.model.registry :as model-registry]
            [dvergr.model.quirks :as quirks]
            [dvergr.tools :as tools]
            [dvergr.sandbox.workspace :as workspace]
            [datahike.api :as dh]
            [replikativ.logging :as log]))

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

(def ^:private infrastructure-error
  #"(?i)max retries|rate.?limit|too many requests|usage limit|quota|timed? ?out|timeout|connection|connect|unavailable|overloaded|provider not registered|http (5\d\d|40[18])|status (5\d\d|40[18])|interrupted|reset by peer|eof")

(defn- failure-of-exception
  "Classify a turn exception: one that names its failure
   (`::failure {:kind :cause}` in its ex-data, e.g. a fake model's script that
   does not fit, `{:kind :fake-script}`) is that; transport and provider
   failures are infrastructure; anything else is a harness error, also not a
   verdict."
  [^Throwable e]
  (let [chain (take-while some? (iterate ex-cause e))
        msgs (->> chain (keep ex-message) (str/join " | "))]
    (or (some #(::failure (ex-data %)) chain)
        ;; a dispatch its wallet did not cover was refused before egress
        ;; (`dvergr.resource.dispatch/insufficient-funds?`): the budget is
        ;; spent, a verdict on the candidate
        (when (some #(= :dvergr.resource.dispatch/insufficient-funds (:type (ex-data %))) chain)
          {:kind :model :cause "budget exhausted" :limit :budget-dollars})
        {:kind :infrastructure
         :cause (subs msgs 0 (min 300 (count msgs)))
         :harness? (not (re-find infrastructure-error msgs))})))

(defn- record-failure! [failure]
  (when-let [v *turn-failure*] (vreset! v failure)))

(defn- record-tool-call-start!
  "Record a tool call as `:running` before it executes, so a call in flight is
   visible (and timed from its real start). Returns its id, or nil when the
   record could not be written; analytics never fail a turn."
  [conn {:keys [name input tool-use-id run-id started-at]}]
  (let [call-id (java.util.UUID/randomUUID)]
    (try
      (dh/transact conn [(cond-> {:tool-call/id call-id
                                  :tool-call/name name
                                  :tool-call/input (pr-str input)
                                  :tool-call/tool-use-id tool-use-id
                                  :tool-call/status :running
                                  :tool-call/started-at (java.util.Date. (long started-at))}
                           run-id (assoc :tool-call/run-id run-id))])
      call-id
      (catch Exception e
        (log/warn :agent/tool-call-persist-error "Failed to persist tool-call start" {:error e})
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
      (log/warn :agent/tool-call-persist-error "Failed to persist tool-call result" {:error e}))))

(defn summarizer-model
  "The model a compaction of a chat summarizes with: its `compaction-model`,
   else the registry default."
  [compaction-model]
  (or compaction-model
      (model-registry/get-default :compaction-model)
      "accounts/fireworks/models/minimax-m3"))

(defn summary-route
  "An explicit summary model selects its registered provider. Never switch
   providers implicitly for a registry default. Unknown ids are validated
   by model/chat on dispatch, after provider initialization."
  [{:keys [model provider]} compaction-model]
  (model-registry/ensure-models-loaded!)
  (let [candidate (model-registry/resolve-alias model)
        current (or provider (:provider (model-registry/get-model candidate)))
        summary (model-registry/resolve-alias (summarizer-model compaction-model))
        target (:provider (model-registry/get-model summary))]
    (if (and (nil? compaction-model) candidate target (not= current target))
      {:model candidate :provider current}
      {:model summary :provider target})))

(defn turn-window [model]
  (or (model-registry/context-window (model-registry/resolve-alias model)) 128000))

(defn summary-accounting
  "The `:on-response` of a compaction's summary (`compaction/compact!`): the
   summary is a model call of the chat, accounted in `chat-ctx` under its
   own model (`summarizer` when the answer names none), so its spend counts
   against the chat's budget whoever started the compaction."
  [chat-ctx summarizer]
  (fn [response]
    (chat-ctx/account-answer! chat-ctx
                              (or (:model response) (model-registry/resolve-alias summarizer))
                              response)))

(defn- definitions [tools]
  (if tools (tools/tool-definitions tools) (tools/tool-definitions)))

(defn- history-window [window messages {:keys [system-suffix model-opts]} schemas]
  ;; Tool definitions carry the same schema under two provider-specific keys.
  ;; Count it once. Only reserve an output cap the caller actually requested.
  (- window
     (max 0 (or (:max-tokens model-opts) 0))
     (compaction/estimate-tokens (:system model-opts))
     (if (and system-suffix (= :system (or (:message/role (first messages))
                                           (:role (first messages)))))
       (compaction/estimate-tokens (str "\n\n" system-suffix)) 0)
     (if (seq schemas)
       (compaction/estimate-tokens (pr-str (mapv #(dissoc % :input_schema) schemas)))
       0)))

(defn- turn-history
  "History and usable capacity for one request, before provider formatting."
  [chat-ctx window opts schemas]
  (let [messages (compaction/get-active-messages chat-ctx)]
    {:messages messages :capacity (history-window window messages opts schemas)}))

(defn request-estimate
  "Estimate an active history before provider formatting, without opening a
   chat or running a summary. Use the same tool and output accounting as a
   turn. A fit does not authorize dispatch or guarantee provider admission."
  [messages window opts]
  (let [capacity (history-window window messages opts (definitions (:tools opts)))
        size (compaction/total-context-tokens messages)]
    {:estimated-input size :capacity capacity :fits? (<= size capacity)
     :output-reserve (max 0 (or (get-in opts [:model-opts :max-tokens]) 0))}))

(defn racing-capacity
  "A racing summary cannot make room for a candidate already in flight.
   Return the same history allowance used for synchronous compaction, or
   nil when the candidate must compact synchronously."
  [chat-ctx window opts]
  (let [{:keys [fits? capacity]} (request-estimate (compaction/get-active-messages chat-ctx) window opts)]
    (when fits? capacity)))

(defn- protected-overflow? [messages capacity compact-tool-steps?]
  ;; Only construct compaction groups on the overflow path. Even removing
  ;; every eligible group cannot help if the protected remainder is too big.
  (let [total (compaction/total-context-tokens messages)]
    (and (> total capacity)
         (> (- total (reduce + 0 (map :tokens (compaction/select-for-compaction messages Long/MAX_VALUE :compact-tool-steps? compact-tool-steps?))))
            capacity))))

(defn- formatted-tokens [messages]
  ;; Provider formatting may expand stored tool arguments or insert text.
  ;; Use a second estimate, separate from the history count, to avoid
  ;; charging both representations. This is still a text heuristic.
  (transduce (comp (mapcat (fn [m] (keep #(get m %) [:content :arguments :output :tool_calls])))
                   (map #(compaction/estimate-tokens (if (string? %) % (pr-str %)))))
             + 0 messages))

(declare run-model-step!)

(defn- admit-candidate! [chat-ctx {:keys [model provider system-suffix] :as opts} window schemas]
  (let [messages (compaction/get-active-messages chat-ctx)]
    (if (> (compaction/total-context-tokens messages)
           (history-window window messages opts schemas))
      outcome/context-limit
      (let [first-msg (first messages)
            ;; A transient note belongs only to this call. Never write it back.
            augmented (if (and system-suffix (= :system (or (:message/role first-msg) (:role first-msg))))
                        (update-in (vec messages) [0 (if (contains? first-msg :message/content)
                                                       :message/content :content)]
                                   str "\n\n" system-suffix)
                        messages)
            resolved (model-registry/resolve-alias model)
            formatted (messages->api-format augmented provider resolved)]
        ;; The suffix is already in the formatted messages.
        (if (> (formatted-tokens formatted)
               (history-window window messages (dissoc opts :system-suffix) schemas))
          outcome/context-limit
          (run-model-step! chat-ctx (assoc opts :model resolved) formatted schemas))))))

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
   - :summary-route - Host-resolved model and provider pinned for a bounded Run
   - :turn-number - Current turn number (for message grouping)
   - :before-dispatch - trusted Run hook at each summary or candidate transport handoff
   - :model-opts - further options of the model call, as `model.chat/chat`
                   takes them (`:parallel-tool-calls`, `:effort`, ...)

   Returns:
   - :continue if more turns needed (tool calls made)
   - :complete if agent is done (no tool calls)
   - :cancelled if the turn was cancelled
   - :budget-exhausted if its compaction's summary spent the chat's budget:
     the model was not called
   - outcome/context-limit when the estimated candidate cannot fit
   - :error if something failed"
  [chat-ctx {:keys [model auto-compact? compaction-model]
             :or {auto-compact? true}
             :as opts}]
  (try
    (let [window (turn-window model)
          schemas (definitions (:tools opts))
          {before :messages capacity :capacity} (turn-history chat-ctx window opts schemas)
          summarized? (volatile! false)]
      (if (protected-overflow? before capacity (:compact-tool-steps? opts))
        outcome/context-limit
        (do
          (when (and auto-compact? (not (chat-ctx/budget-exceeded? chat-ctx)))
            (let [{summarizer :model summary-provider :provider} (or (:summary-route opts)
                                                                     (summary-route opts compaction-model))
                  account! (summary-accounting chat-ctx summarizer)]
              (binding [model-provider/*before-dispatch* (:before-dispatch opts)]
                (compaction/maybe-compact! chat-ctx
                                           :compact-tool-steps? (:compact-tool-steps? opts)
                                           :model summarizer
                                           :provider summary-provider
                                           :context-window capacity
                                           :cancel? (:cancel? opts)
                                           :on-response
                                           (fn [response]
                                             (vreset! summarized? true)
                                             (account! response))))))
          (if (and @summarized? (chat-ctx/budget-exceeded? chat-ctx))
            :budget-exhausted
            (admit-candidate! chat-ctx opts window schemas)))))
    (catch java.util.concurrent.CancellationException _
      (log/info :agent/turn-cancelled "Agent turn cancelled")
      :cancelled)
    (catch Exception e
      (let [failure (failure-of-exception e)
            data (cond-> {}
                   (uuid? (:run-id opts)) (assoc :run (:run-id opts))
                   (int? (:turn-number opts)) (assoc :turn (:turn-number opts)))]
        (record-failure! failure)
        ;; The verdict may contain provider text. Keep it out of the log,
        ;; and do not page operators for an expected refusal before egress.
        (if (= :budget-dollars (:limit failure))
          (log/info :agent/dispatch-refused "The wallet could not cover the dispatch" data)
          (log/error :agent/turn-error "Agent turn failed"
                     (assoc data :exception (.getName (class e)))))
        :error))))

(defn observe-stage
  "Call f once. A local observer receives only the stage and elapsed nanoseconds
   (nil on entry). Its failure must never turn success into a retry."
  [observer stage f]
  (if-not observer
    (f)
    (let [signal (fn [elapsed] (try (observer stage elapsed) (catch Exception _ nil)))
          _ (signal nil)
          start (System/nanoTime)]
      (try (f)
           (finally (signal (- (System/nanoTime) start)))))))

(defn- run-model-step!
  "The model call of `run-agent-turn!` and what follows it: its answer
   accounted, its tool calls executed."
  [chat-ctx {:keys [provider model tools tool-ctx actor on-text turn-number cancel?
                    on-reply run-id model-opts before-dispatch on-stage]}
   api-messages schemas]
  (let [_ (log/info :agent/llm-call "LLM call starting" {:provider provider :model model
                                                         :messages (count api-messages)
                                                         :tools (count tools)
                                                         :turn turn-number})

          ;; Call LLM using new model abstraction. :cancel? is polled
          ;; per SSE event inside model-chat/chat so Esc closes the
          ;; socket mid-stream and stops billed-token generation.
        response (observe-stage
                  on-stage :provider
                  (fn []
                    (binding [model-provider/*before-dispatch* before-dispatch]
                      (model-chat/tracked-chat
                       api-messages
                       (merge model-opts {:model model :provider provider :tools schemas
                                          :on-text (or on-text (fn [_])) :cancel? cancel?})
                       #(chat-ctx/mark-usage-incomplete! chat-ctx nil)))))

          ;; Extract from new response format
        {:keys [content tool-calls usage stop-reason reasoning]} response
          ;; Charge and attribute the execution id returned by model.chat.
        model (or (:model response) model)
        _ (log/info :agent/llm-response "LLM response received" {:stop-reason stop-reason
                                                                 :tool-calls (mapv :name tool-calls)
                                                                 :content-len (count content)
                                                                 :tokens usage})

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
                             (log/warn :agent/on-reply-failed "on-reply hook threw; using raw reply" {:error (.getMessage t)})
                             nil)))
        content     (or (:content reply-hook) content)
        reply-notes (:notes reply-hook)

          ;; Account for token usage and capture threshold warnings. A
          ;; governed call's settlement already paid it (`:usage-settled`):
          ;; recorded and counted, not charged again.
        results (chat-ctx/account-answer! chat-ctx model response)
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
        _ (when (or (not (str/blank? content)) (seq tool-calls))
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
      (let [_ (log/info :agent/tool-calls "Executing tools" {:tools (mapv :name tool-calls)
                                                             :turn turn-number})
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
                     (fn [acc {:keys [id name input]}]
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
                                                                          :started-at start-time}))
                                    ;; P2c: resolve clojure_eval's (require …) against
                                    ;; the room's own and attached repos.
                                 result (try
                                          (binding [workspace/*workspace-roots* (:workspace-roots ctx)]
                                            (observe-stage on-stage :tool #(tools/execute name input (assoc ctx :tool-use-id id))))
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
                     tool-calls)

            _ (log/info :agent/tool-results "Tool results ready" {:tools (mapv (fn [r]
                                                                                 {:id (:id r)
                                                                                  :error? (= :error (get-in r [:result :type]))
                                                                                  :duration-ms (:duration-ms r)})
                                                                               results)
                                                                  :turn turn-number})]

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
        (if (some #(:budget-refused? (:result %)) results)
          ;; A model call one of the tools made (`llm_call`) was refused
          ;; before it started: the Run's wallet did not cover it. The
          ;; budget is spent, as when the turn's own call is refused
          ;; (`failure-of-exception`): the turn ends here and says why, a
          ;; verdict on the candidate, instead of handing the model an
          ;; error it may ignore.
          (do
            (log/warn :agent/tool-budget-refused "A tool's model call was refused: the Run's budget is spent" {:turn turn-number :run-id run-id})
            (record-failure! {:kind :model :cause "budget exhausted" :limit :budget-dollars})
            :error)
          (if-let [looped (detect-doom-loop (chat-ctx/get-messages chat-ctx))]
            (do
              (log/warn :agent/doom-loop "Repeated identical tool call with no progress — ending turn cycle" {:tool (:tool-use/name looped) :turn turn-number})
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
            :continue)))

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
              (log/warn :agent/output-truncated "Model output cut off at the token limit — requesting smaller steps" {:turn turn-number :run-id run-id})
              (chat-ctx/add-system-note! chat-ctx note :important? true)
              :continue)
            (do
              (log/error :agent/repeated-output-truncation "Model output cut off at the token limit again" {:turn turn-number :run-id run-id})
              (record-failure! {:kind :model
                                :cause "output cut off at the output-token limit"})
              :error)))

        (str/blank? content)
        (let [note (empty-response-note chat-ctx run-id)]
          (if-not (has-system-note? chat-ctx note)
            (do
              (log/warn :agent/empty-response "Model returned no content or tools — requesting one bounded retry" {:turn turn-number :run-id run-id})
              (chat-ctx/add-system-note! chat-ctx note :important? true)
              :continue)
            (if (some-> *run-activity* deref :acted?)
                ;; Twice silent after this Run acted: done, with no reply
                ;; (the Run answers "", not an earlier message)
              (do
                (vswap! *run-activity* assoc :silent? true)
                (log/warn :agent/silent-finish "Model ended silently after acting — turn complete without a reply" {:turn turn-number :run-id run-id})
                :complete)
              (do
                (log/error :agent/repeated-empty-response "Model returned an empty response after corrective retry" {:turn turn-number :run-id run-id})
                (record-failure! {:kind :model
                                  :cause "empty response after a corrective retry"})
                :error))))

        (and (quirks/code-fragment? content)
             (not (nudged-for-fragment? chat-ctx)))
        (do
          (log/warn :agent/code-in-prose-channel "Model emitted code as content instead of a tool call — nudging" {:turn turn-number
                                                                                                                   :preview (subs (str content) 0 (min 80 (count (str content))))})
          (chat-ctx/add-system-note! chat-ctx fragment-nudge :important? true)
          :continue)

        :else
        :complete))))
