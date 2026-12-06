(ns dvergr.discourse.llm
  "LLM-backed participant constructor for `dvergr.discourse` rooms.

   `(llm-agent {…})` returns a Participant whose `on-message` handler (a
   task in the room's world) runs one or more LLM turns via
   `dvergr.chat.agent/run-agent-turn!`. The blocking LLM call is bridged in
   as host work of a child task (`dvergr.discourse.generation/future-handle`);
   other host work (store writes, chat-ctx reads, Room posts) runs off the
   world through `dvergr.runtime.host/blocking` (the offload effect) — the
   participant's task remains non-blocking. A turn is a task owning its Run
   (`turn-task`): cancelling the Run, a cancel directive, the agent leaving or
   the room closing cancels it, and the Run ends once it has joined. Tools, accounting, and compaction flow through
   `dvergr.chat.context` and `dvergr.tools` unchanged.

   Usage:

     (require '[dvergr.discourse :as d] '[dvergr.discourse.llm :as llm])

     (d/join room
       (llm/llm-agent
         {:id     :researcher
          :spec   {:provider :anthropic
                   :model    \"claude-sonnet-4-6\"
                   :system-prompt \"You are a research assistant.\"}
          :tools  :knowledge-worker         ; a named profile — or an explicit set
          :budget {:dollars 0.50}}))

   When the dollar budget hits zero the turn simply ENDS: the room gets a
   non-triggering row saying so, the process is marked :awaiting-decision, and
   nothing further is spent. Resumption is an ordinary inbound message — raise
   the room's budget and speak, and the next turn re-enters with the chat-ctx
   seeded from the room store.

   It used to block for :checkpoint-grace-ms waiting on a manager directive.
   That block ran on spindel's DRAIN thread and froze every room in the process;
   see `dvergr.agent.process/budget-exhausted!` for the autopsy.

   Tests pass `:run-turn-fn` (a stub returning :continue/:complete and
   writing to chat-ctx directly) to avoid real LLM calls — see
   `dvergr.discourse.llm-test/make-mock-turn-fn`.

   Defaults override-able via :ctx, :tool-ctx, :compaction options.
   Conversation state is per-participant (one chat-ctx per agent instance).
   On fork-room, the agent is re-created fresh (no history carryover; this
   matches ToM probe semantics). Future: snapshot-based history carryover."
  (:require [clojure.string :as str]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as host-scope]
            [dvergr.discourse :as d]
            [dvergr.discourse.attention :as attention]
            [dvergr.discourse.enrichment :as enr]
            [dvergr.discourse.generation :as gen]
            [dvergr.chat.context :as cc]
            [dvergr.chat.agent :as ca]
            [dvergr.chat.outcome :as turn-outcome]
            [dvergr.agent.run :as run]
            [dvergr.agent.turn :as turn]
            [dvergr.agent.room-context :as room-context]
            [dvergr.sandbox.extensions :as extensions]
            [dvergr.agent.prompt :as prompt]
            [dvergr.discourse.commands :as commands]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.accounting :as acct]
            [dvergr.participant.context :as pctx]
            [dvergr.agent.process :as proc]
            [dvergr.room.store :as rstore]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.system.rooms :as srooms]
            [dvergr.model.registry :as model-registry]
            [dvergr.model.quirks :as quirks]
            [taoensso.telemere :as tel]
            [dvergr.tools :as tools]))

;; ============================================================================
;; Helpers
;; ============================================================================

(defn- default-run-turn
  "Default `run-turn-fn`: delegates to `dvergr.chat.agent/run-agent-turn!`."
  [chat-ctx opts]
  (ca/run-agent-turn! chat-ctx opts))

(defn- admit-model-spec
  "Complete one call-boundary model policy without overriding an explicit
   provider. Unknown models retain the prior nil-provider failure semantics."
  [spec]
  (if (or (:provider spec) (nil? (:model spec)))
    spec
    (if-let [provider (some-> (:model spec) model-registry/get-model :provider)]
      (assoc spec :provider provider)
      spec)))

(defn- release-preparation! [cleanups participant completion]
  ;; A single owner runs each pass. Keep only unacknowledged releases, in
  ;; their original unwind order, before waking the caller or a close retry.
  (let [failed (reduce (fn [failed release!]
                         (try (release!) failed
                              (catch Throwable error
                                (tel/log! {:level :warn :id ::preparation-cleanup-failed
                                           :data {:participant (:id participant) :error (ex-message error)}})
                                (conj failed [release! error]))))
                       [] @cleanups)]
    (reset! cleanups (mapv first failed))
    (deliver completion
             (if (seq failed)
               (ex-info "Participant preparation cleanup failed"
                        {:type ::preparation/cleanup-failed :participant (:id participant)}
                        (second (first failed)))
               true))))

(defn- prepare-participant
  "One owned preparation of `participant`'s working context: a task (a child
   of the handler that creates it) whose host work constructs the context
   (`construct`, given the Room lease and a cleanup registrar) and publishes
   it (`publish`). The Room lease is the room's handle on it: cancelling the
   lease cancels the task (K1), joining it waits for the task's join and then
   for the registered cleanups, which run on the host after the join (K3) in
   reverse order. The turn continues once all releases succeed. A room keeps
   failed releases for its next explicit close. A room-less participant has no lease."
  [participant construct publish]
  (let [room (:room participant)
        lease-d (spindel/deferred (spindel/current-world))
        cleanups (atom ())
        initial (promise)
        current (atom initial)
        prepared (spindel/task
                  (let [lease (spindel/await lease-d)]
                    (host/blocking
                     (let [value (construct lease (fn [f] (swap! cleanups conj f) nil))]
                       (if lease
                         (preparation/with-current! lease #(publish value))
                         (publish value))))))]
    (host/after-join! prepared #(release-preparation! cleanups participant initial))
    (spindel/task
     (let [lease (when room
                   (try
                     (host/blocking
                      (preparation/admit!
                       room participant
                       {:cancel! #(spindel/cancel-task! prepared)
                        :cleanup-error #(let [result (deref initial 0 nil)]
                                          (when (instance? Throwable result) result))
                        :retry-cleanup!
                        (fn []
                          (let [previous @current]
                            (when (instance? Throwable (deref previous 0 nil))
                              (let [next-pass (promise)]
                                (when (compare-and-set! current previous next-pass)
                                  (host-scope/settle! #(release-preparation! cleanups participant next-pass)))))))
                        :join! (fn [timeout-ms]
                                 (let [result (deref @current timeout-ms nil)]
                                   (cond (instance? Throwable result) (throw result)
                                         (nil? result) (throw (ex-info "Participant preparation has not physically exited"
                                                                       {:type ::preparation-not-joined})))))
                        :finished? #(true? (deref @current 0 nil))}))
                     (catch Throwable t
                       (spindel/cancel-task! prepared)
                       (throw t))))]
       (spindel/deliver! lease-d lease)
       (let [value (spindel/await prepared)
             acknowledgement (host/blocking @initial)]
         (when (instance? Throwable acknowledgement) (throw acknowledgement))
         value)))))

(defn- turn-runtime
  [room chat-ctx configured-tool-ctx configured-tools spec actor db-conn interpreter]
  (let [tool-map (tools/normalize-tools configured-tools)]
    {:chat-ctx chat-ctx
     :tool-map tool-map
     :tool-ctx (or configured-tool-ctx
                   (-> (tools/make-context
                        {:db-conn (or (:db-conn chat-ctx) db-conn)
                         :chat-ctx chat-ctx :sci-ctx (or interpreter (cc/sci-context chat-ctx))
                         :tools tool-map :isolation (or (:isolation spec) :sci)
                         :actor actor :room room})
                       (assoc :workspace-roots
                              (when room
                                (srooms/roots-for-slug
                                 (:ctx room) (rstore/room-id->slug (:id room)))))
                       (assoc :kb-conn
                              (when room
                                (srooms/kb-conn-for-slug
                                 (:ctx room) (rstore/room-id->slug (:id room)))))
                       (assoc :room room)))}))

(defn- assistant-text
  "Extract a string from an assistant message entity. Handles plain-string
   content and block-vector content (Anthropic-style)."
  [msg]
  (let [content (or (:message/content msg) (:content msg))]
    (cond
      (nil?        content) nil
      (string?     content) content
      (sequential? content)
      (->> content
           (filter #(or (= "text" (:type %)) (= :text (:type %))))
           (map :text)
           (str/join "\n"))
      :else (str content))))

(defn- last-assistant-message
  [chat-ctx]
  (->> (cc/get-messages chat-ctx)
       reverse
       (filter #(let [r (or (:role %) (:message/role %))]
                  (or (= r :assistant) (= r "assistant"))))
       first))

;; ============================================================================
;; Public API
;; ============================================================================

;; ============================================================================
;; Directive effects — ONE implementation for both entry points
;; ============================================================================
;; A directive can arrive while the agent is IDLE (handled by the on-message
;; `case`) or WHILE A TURN IS RUNNING (handled by the turn's inbox arbiter,
;; below). Both paths apply these same fns, so idle and mid-turn behavior
;; cannot drift apart.

(defn- apply-raise-budget!
  "Bump the chat-ctx dollar budget by the directive's :dollars (default 0.25)."
  [chat-ctx msg]
  (let [dollars (or (get-in msg [:payload :dollars]) 0.25)
        micro   (long (* dollars acct/MICRODOLLARS-PER-DOLLAR))]
    (swap! (:budget-signal chat-ctx)
           (fn [b] (update b :total + micro)))))

(defn- apply-system-message!
  "Inject the directive's content as a system note the agent reads next turn."
  [chat-ctx msg]
  (cc/add-system-note! chat-ctx (get-in msg [:payload :content])))

(defn- probe-memory-reply
  "Read-only memory probe response (reply-spec shape)."
  [chat-ctx msg]
  {:to (:from msg)
   :type :probe/memory-response
   :payload {:messages (cc/get-messages chat-ctx)}})

(defn default-attention-policy
  "Classify conversational input arriving during an active generation.

   The policy receives {:active-message :incoming-message :participant :room}
   and returns a structured attention decision. The former :steer, :queue, and
   :observe keywords remain accepted for compatibility. The default preserves the current
   direct-conversation behavior: same-thread input steers, while another thread
   queues a separate execution. Products with durable actor identity can refine
   this by sender/addressing (for example, human correction versus peer-agent
   chatter) without changing the Room/thread contract."
  [{:keys [active-message incoming-message]}]
  (if (d/same-thread? active-message incoming-message)
    (attention/restart :conversation/same-thread)
    (attention/enqueue :conversation/different-thread)))

(def llm-attention-capabilities
  "Provider-neutral attention subset implemented by the native LLM arbiter.
   Richer products remain durable/queued until an adapter advertises the needed
   integration boundary; they are never silently projected to a weaker action."
  {:memory attention/memory-modes
   ;; This interpreter can retain later work. It cannot wake a suspended
   ;; continuation because LLM calls currently have no durable continuation.
   :activation #{:none :enqueue}
   :control #{:continue :restart :suspend :cancel}
   :boundaries #{:now :next-safe-boundary :quiescent}
   :priority? false
   :accept? (fn [{:keys [memory activation control at]}]
              (cond
                (and (#{:restart :suspend :cancel} control)
                     (not (#{:now :next-safe-boundary} at)))
                {:axes [:control :at]
                 :values [control at]}

                (and (= :enqueue activation) (not= :continue control))
                {:axes [:activation :control]
                 :values [activation control]}

                ;; The current adapter has one disposition per decision. Do not
                ;; claim atomic replay for "include now and enqueue later" until
                ;; partial-axis acknowledgements exist.
                (and (= :enqueue activation) (= :include memory))
                {:axes [:memory :activation]
                 :values [memory activation]}))})

(defn- record-attention!
  "Persist one participant's decision over `incoming` as typed Room activity.

   The activity is deliberately not conversational input and does not claim a
   thread. It is the durable projection used to rebuild participant-specific
   provider context and to explain deferred decisions after restart."
  [room participant-id incoming plan run-id]
  (let [room-store (:store room)
        room-id (some-> room d/conversation-id)
        decision (:decision plan)
        decision-id (rstore/attention-id room-id participant-id (:id incoming)
                                         run-id :decision)
        fact
        (cond-> {:attention/id decision-id
                 :attention/participant participant-id
                 :attention/message-id (:id incoming)
                 :attention/status (:status plan)
                 :attention/created-at (java.util.Date.)}
          run-id (assoc :attention/run-id run-id)
          (:memory decision) (assoc :attention/memory (:memory decision))
          (:activation decision) (assoc :attention/activation (:activation decision))
          (:control decision) (assoc :attention/control (:control decision))
          (:at decision) (assoc :attention/at (:at decision))
          (some? (:priority decision))
          (assoc :attention/priority (:priority decision))
          (:reason decision) (assoc :attention/reason (:reason decision))
          (:metadata decision) (assoc :attention/metadata (:metadata decision)))]
    (when room
      (when room-store
        (when-not (satisfies? rstore/PAttentionStore room-store)
          (throw (ex-info "Configured Room store lacks durable attention support"
                          {:type ::attention-store-unsupported
                           :room (:id room)})))
        (rstore/-store-attention! room-store (d/conversation-id room) fact)))
    decision-id))

(defn- record-attention-applied!
  "Append the disposition proving that every supported axis was applied."
  ([room participant-id incoming plan run-id decision-id]
   (record-attention-applied! room participant-id incoming plan run-id
                              decision-id nil))
  ([room participant-id incoming plan run-id decision-id result-run-id]
   (when (and room (:store room))
     (let [room-id (d/conversation-id room)
           decision (:decision plan)
           fact
           (cond-> {:attention/id
                    (rstore/attention-id room-id participant-id (:id incoming)
                                         run-id :applied)
                    :attention/decision-id decision-id
                    :attention/participant participant-id
                    :attention/message-id (:id incoming)
                    :attention/status :applied
                    :attention/created-at (java.util.Date.)}
             run-id (assoc :attention/run-id run-id)
             result-run-id (assoc :attention/result-run-id result-run-id)
             (:memory decision) (assoc :attention/memory (:memory decision))
             (:activation decision) (assoc :attention/activation (:activation decision))
             (:control decision) (assoc :attention/control (:control decision))
             (:at decision) (assoc :attention/at (:at decision))
             (some? (:priority decision))
             (assoc :attention/priority (:priority decision))
             (:reason decision) (assoc :attention/reason (:reason decision))
             (:metadata decision) (assoc :attention/metadata (:metadata decision)))]
       (rstore/-store-attention! (:store room) room-id fact)))))

(defn- classify-attention!
  "Host side of the arbiter for one conversational message `incoming` read
   ahead while a provider call runs: the attention decision, its durable
   record, and what applies now. Returns
     {:disposition :enqueue :deferred {...}} — a later execution's: leave it
                                              at its position with this data;
     {:preempt {:tag :attention ...}}       — consumed; preempt the call;
     {}                                      — consumed; continue."
  [{:keys [attention-policy active incoming participant room agent run-id
           fold-inbound! pending-safe pending-quiescent]}]
  (let [attention-decision (attention-policy
                            {:active-message active
                             :incoming-message incoming
                             :participant participant
                             :room room})
        plan (try
               (attention/execution-plan attention-decision llm-attention-capabilities)
               (catch Throwable error
                 (tel/log! {:level :warn
                            :id ::invalid-attention-decision
                            :data {:agent agent
                                   :decision attention-decision
                                   :error (.getMessage error)}}
                           "Invalid attention decision retained for diagnosis")
                 {:status :invalid}))]
    (if (= :ready (:status plan))
      (let [{:keys [memory activation control at] :as decision} (:decision plan)
            decision-id (rstore/attention-id (some-> room d/conversation-id)
                                             agent (:id incoming) run-id :decision)
            entry {:message incoming :plan plan :decision-id decision-id}]
        ;; Stage boundary/queue state before publishing a ready decision. The
        ;; applied fact is written only after every axis actually takes effect.
        (cond
          (= :enqueue activation) nil
          (and (= :continue control) (= :include memory) (= :next-safe-boundary at))
          (swap! pending-safe conj entry)
          (and (= :continue control) (= :include memory) (= :quiescent at))
          (swap! pending-quiescent conj entry))
        (record-attention! room agent incoming plan run-id)
        (when (and (#{:restart :suspend :cancel} control)
                   (= :include memory)
                   (= :now at))
          (fold-inbound! incoming))
        (case control
          (:restart :suspend :cancel)
          {:preempt {:tag :attention
                     :control control
                     :msg incoming
                     :decision decision
                     :plan plan
                     :decision-id decision-id}}
          :continue
          (cond
            (= :enqueue activation)
            {:disposition :enqueue
             :deferred {:plan plan :decision-id decision-id :run-id run-id}}

            (and (= :include memory) (= :now at))
            (do (fold-inbound! incoming)
                (record-attention-applied! room agent incoming plan run-id decision-id)
                {})

            (= :include memory) {}

            :else
            (do (record-attention-applied! room agent incoming plan run-id decision-id)
                {}))))
      (do
        (record-attention! room agent incoming plan run-id)
        (when (= :deferred (:status plan))
          (tel/log!
           {:level :warn
            :id ::unsupported-attention-decision
            :data {:agent agent
                   :decision (:decision plan)
                   :unsupported (:unsupported plan)}}
           "Unsupported attention decision retained as durable deferred attention"))
        {}))))

(defn- final-reply!
  "Host side of a turn's end: surface a failed or silent turn as a
   non-triggering row, else the reply spec (carrying the Run's obligation).
   Returns `{:reply spec}` or `{:outcome [status opts]}`: how the turn's Run
   ends when no reply carries its obligation."
  [{:keys [room agent msg run-id chat-ctx errored stopped?
           wait-reason pre-turn-last-asst obligation]}]
  ;; A FAILED turn produced no new reply — surface it as a NON-triggering
  ;; :_activity row and DON'T fall through to re-post the STALE last reply
  ;; (which the room's other agents answer, looping — the "repeating" bug).
  (when @errored (turn/post-turn-error! room agent @errored run-id msg))
  ;; #38: the SILENT-failure shape — the turn ended with no error tag AND no
  ;; new assistant message (e.g. provider resolution failed before any
  ;; generation). The last assistant message is then the store-SEEDED prior
  ;; reply; posting it is the repeating bug. Surface it instead. A deliberate
  ;; cancel stays quiet.
  (when (and (not @errored) (not stopped?)
             (not @wait-reason)
             (not= :cancelled (cc/get-status chat-ctx))
             (= pre-turn-last-asst (last-assistant-message chat-ctx)))
    (let [error "turn ended without producing a reply — likely a provider/model resolution failure"]
      (reset! errored error)
      (turn/post-turn-error! room agent error run-id msg)))
  (or
   (when-let [last-asst (when-not @errored
                          (let [la (last-assistant-message chat-ctx)]
                            (when (not= la pre-turn-last-asst) la)))]
     (when-let [reply (assistant-text last-asst)]
      ;; Last line of defence: a model that fumbled code into the prose
      ;; channel TWICE (agent.clj nudged it once) must still not have that
      ;; fragment posted as its reply. Surface it as a non-triggering
      ;; activity row instead.
       (if (quirks/code-fragment? reply)
         (do (tel/log! {:level :warn :id ::reply-was-code-fragment
                        :data {:agent agent}}
                       "Suppressed a code fragment posing as a reply")
             (when room
               (let [error (str "emitted code instead of a reply — the tool call "
                                "never reached the tool channel, so nothing ran")]
                 (reset! errored error)
                 (turn/post-turn-error! room agent error run-id msg)))
             nil)
        ;; Carry this turn's interleaved-thinking trace into the room record
        ;; (metadata → store → seeding) so reasoning models keep their
        ;; <think> context across a rehydrate/restart.
         (let [reasoning (or (:message/reasoning last-asst) (:reasoning last-asst))
               reply-spec
               (cond-> {:to (:from msg) :content reply
                        :metadata {:run-id run-id}}
                 (seq reasoning) (assoc-in [:metadata :reasoning] reasoning))]
          ;; The outer participant owns Room emission. Completion is
          ;; acknowledged only after its durability-first post succeeds,
          ;; or when the reply is dropped on its way there.
           {:reply (cond-> reply-spec run-id (d/carry-obligation obligation))}))))
   {:outcome (cond
               (or stopped? (= :cancelled (cc/get-status chat-ctx)))
               [:cancelled {:reason :cancel-requested}]
               @errored [:failed {:reason (or (turn-outcome/error-stop-reason @errored) :error)
                                  :error @errored}]
               @wait-reason [:waiting {:reason @wait-reason}]
               :else [:completed {}])}))

(defn- end-on-budget!
  "Host side of a turn that ends on its budget: said in the room, the process
   marked awaiting a decision. Nothing is held: resumption is an ordinary
   inbound message (a human raises the room budget and speaks)."
  [room id chat-ctx run-id msg]
  (when room
    (let [b (cc/get-budget chat-ctx)
          used  (/ (:used b) (double acct/MICRODOLLARS-PER-DOLLAR))
          total (/ (:total b) (double acct/MICRODOLLARS-PER-DOLLAR))]
      (turn/post-budget-warning! room id used total run-id msg)))
  (proc/budget-exhausted! id chat-ctx))

(defn- cancel-sampled
  "The `[status opts]` a turn settles its Run with once it has taken the
   Run's obligation back (its finalization boundary): a cancellation requested
   before then wins over how the turn's work ended."
  [run-id outcome]
  (if (run/cancel-requested? run-id)
    [:cancelled {:reason :cancel-requested}]
    outcome))

(defn- turn-task
  "One execution of `id`'s turn for `msg`: a task (the handler's child) that
   runs the provider/tool loop, with every provider call a child task of its
   own (K4), and returns the reply spec (carrying the Run's obligation) or nil.
   The Run's work is this task (`run/own!`): cancelling the Run cancels it,
   and its end is written once it joined (R7, R9). Without a reply the task
   settles its Run itself (`run/settle!`); with one, the reply's posting does
   (`emitted-outcome`, an atom: how a posted reply settles the Run, a turn that
   stopped at a resumable boundary `:waiting` with its reason)."
  [{:keys [p room id msg run-id obligation emitted-outcome chat-ctx runtime turn-ctx spec-atom
           compaction-opts race-compaction? run-turn-fn tools on-reply attention-policy]}]
  (spindel/task
   (let [compaction (atom nil)]
     (let [posted   (atom (host/blocking (turn/tool-activity-count chat-ctx)))
           pending-safe-inclusions (atom [])
           pending-quiescent-inclusions (atom [])
                     ;; Normalize once: name→tool-def map (also the execute-side
                     ;; authoritative allowlist below).
           tool-ctx (:tool-ctx runtime)
                         ;; Convenience delegation tools still target the same
                         ;; Run interpreter. Give them the current structural
                         ;; parent and world instead of making them rediscover
                         ;; daemon-global state. Long-lived Participants are a
                         ;; trusted/root surface and therefore carry no nested
                         ;; AgentDef ceiling unless their caller supplied one.
           tool-ctx          (cond-> (assoc tool-ctx
                                            :execution-ctx turn-ctx
                                            :control-room room
                                            :actor id)
                               run-id (assoc :run-id run-id))
           turn-opts (host/blocking
                      {:tools            tools
                       :tool-ctx         tool-ctx
                                ;; SSE-abort predicate: the arbiter's preemption flips
                                ;; the chat status (a steer settles the call softly).
                                ;; Cancelling the turn cancels its task instead (K1):
                                ;; the call's host work is interrupted.
                       :cancel?          (turn/cancel?-fn chat-ctx turn-ctx)
                                ;; TRANSIENT per-turn system note(s) — applied to
                                ;; THIS call only, never persisted (run-agent-turn!
                                ;; appends to the first system message): always the
                                ;; current date/time (so the model anchors 'today'
                                ;; to reality, not its training cutoff), plus the
                                ;; /plan guideline when the room is in plan mode.
                       :system-suffix    (str/join
                                          "\n\n"
                                          (cond-> [(prompt/now-note)]
                                            (and room (= :plan (commands/room-mode (:id room))))
                                            (conj prompt/planning-mode-guideline)))
                       :auto-compact?    (and (:auto? compaction-opts true)
                                              (not race-compaction?))
                       :compaction-model (:model compaction-opts)
                                ;; Product reference hook (see run-agent-turn!):
                                ;; rewrites outbound refs in the reply + returns
                                ;; system notes for unresolvable ones.
                       :on-reply         on-reply})
                         ;; how the turn ended: accumulated in this body, read at its end
           errored           (atom nil)
           wait-reason       (atom nil)
           stopped?          (atom false)   ; a cancel directive or the attention policy
                     ;; #38: the last assistant message BEFORE this invocation
                     ;; runs (the store-seeded prior reply, or nil) — the exit
                     ;; path uses it to tell a genuinely NEW reply from stale
                     ;; seeded history.
           pre-turn-last-asst (host/blocking (last-assistant-message chat-ctx))
                     ;; Inbound admission: ROOM path append-inbound! (deduped
                     ;; against the durable seed by msg id, decorated with author
                     ;; + time); room-less adds directly to the fallback ctx.
                     ;; Used for the triggering message AND for steer folds.
                     ;; Host fns: call them through `host`.
           fold-inbound!
           (fn [m]
             (if room
               (room-context/append-inbound! room id (:id m)
                                             :user (:content m)
                                                           ;; a plain message (an evaluation world's
                                                           ;; simulated user) reads as sent: no
                                                           ;; `[author · HH:mm]`, no wall clock
                                             (when-not (get-in m [:metadata :plain?])
                                               (room-context/display-name room (:from m)))
                                             (:ts m))
               (cc/add-message! chat-ctx {:role :user :content (:content m)})))
           drain-inclusions!
           (fn [pending]
             (let [[included _]
                   (swap-vals! pending (constantly []))]
               (doseq [{:keys [message plan decision-id]} included]
                 (fold-inbound! message)
                 (record-attention-applied!
                  room id message plan run-id decision-id))))
                         ;; Where this execution reads the participant's inbox
                         ;; ahead of the participant (nil: not joined, no
                         ;; steering). Advanced across provider calls.
           ahead (atom (when (:inbox p) (d/inbox-cursor p)))]
                 ;; The just-arrived user message (and any message that STEERS a
                 ;; running turn, below) folds in via fold-inbound! from the let.
       (try
         (host/blocking
                        ;; A queued enqueue is only durably applied once its
                        ;; successor Run exists. Until this handler starts, the
                        ;; message waits at its inbox position and the ready
                        ;; fact intentionally remains visible to recovery.
          (when-let [{prior-plan :plan
                      prior-decision-id :decision-id
                      prior-run-id :run-id}
                     (::deferred-attention msg)]
            (record-attention-applied!
             room id msg prior-plan prior-run-id prior-decision-id run-id))
                        ;; The trigger is the first attention admission for this
                        ;; Run. Persist it before provider input changes.
          (let [trigger-plan
                {:status :ready
                 :decision (attention/decision
                            {:memory :include
                             :reason :run/trigger})}
                trigger-decision-id
                (record-attention! room id msg trigger-plan run-id)]
            (fold-inbound! msg)
            (record-attention-applied!
             room id msg trigger-plan run-id trigger-decision-id)))
                 ;; ONE CONTROL PLANE (steerable turn). Every influence on a
                 ;; running turn arrives as a message on the participant's own
                 ;; inbox. While a turn runs, the participant's task awaits this
                 ;; whole handler, so the arbiter below reads the inbox AHEAD of
                 ;; the participant: it waits on `await-any [inbox-position
                 ;; call-done]`. A message it handles it marks consumed; one that
                 ;; belongs to a later execution stays at its position (marked
                 ;; deferred, with its attention decision), so the participant
                 ;; reaches it after this handler in log order — loss-free, no
                 ;; message twice.
                 ;;
                 ;;   same-thread content → STEER: cooperatively cancel the
                 ;;                        in-flight call (status :cancelled →
                 ;;                        the SSE poll aborts; model.chat
                 ;;                        throws CancellationException BEFORE
                 ;;                        anything is persisted), await its
                 ;;                        settle, fold the message in, and
                 ;;                        continue with a fresh call.
                 ;;   other-thread content → QUEUE: leave it at its position for
                 ;;                        a separate execution after this one.
                 ;;   :directive/cancel  → settle, then END the turn (the
                 ;;                        durable room log + a later message
                 ;;                        is the resumption).
                 ;;   :directive/switch-model → swap spec, settle, restart the
                 ;;                        call under the new model.
                 ;;   raise-budget / system-message / probe → applied inline
                 ;;                        via the SAME helpers as the idle
                 ;;                        path; never preempt.
                 ;;
                 ;; In :race-with-turn mode, kick off a parallel future-handle
                 ;; running compact! whenever (should-compact?) AND no
                 ;; compaction is already in flight. The next turn picks up
                 ;; the compacted chat-ctx state once it lands.
         (loop [turn 0]
           (do
                             ;; the turn's own compaction: a child task, joined
                             ;; with the turn. Its summary is a paid call: none
                             ;; is launched once the budget is spent (the
                             ;; candidate's admission below ends the turn)
             (when (and race-compaction? (nil? @compaction)
                        (not (host/blocking (cc/budget-exceeded? chat-ctx)))
                        (host/blocking (compaction/should-compact? chat-ctx)))
               (reset! compaction
                       (spindel/task
                        (host/blocking
                         ;; its summary is a model call of this chat: accounted
                         ;; in its budget, under its own model, as a sync one is
                         (let [summarizer (ca/summarizer-model (:model compaction-opts))]
                           (try (compaction/maybe-compact!
                                 chat-ctx :model summarizer
                                 :on-response (ca/summary-accounting chat-ctx summarizer))
                                (catch Throwable _ nil)))))))
             (if (host/blocking (cc/budget-exceeded? chat-ctx))
               ;; Admission of a candidate call (the first, after a
               ;; `:continue`, a restart or a switch): none once the budget
               ;; is spent, a racing summary's charge included. The turn
               ;; ENDS here; nothing is held: we say so in the room, mark
               ;; the process :awaiting-decision, and stop. Resumption is an
               ;; ordinary inbound message: a human raises the room budget
               ;; and speaks; the next turn re-enters with the chat-ctx
               ;; seeded from the store. The durable room log IS the
               ;; continuation. A call admitted before a charge lands may
               ;; finish.
               (do
                 (host/blocking (end-on-budget! room id chat-ctx run-id msg))
                 (reset! wait-reason :budget-exhausted)
                 nil)
               (let [;; Admit one immutable spec snapshot for the
                                   ;; whole provider/tool step. A switch directive
                                   ;; changes `spec-atom`, settles this call, and
                                   ;; the restart admits the new snapshot. `/model`
                                   ;; remains the room-local model override.
                     admitted-spec
                     (host/blocking
                      (let [room-model-override
                            (when room
                              (commands/model-override (:id room) id))]
                        (admit-model-spec
                         (cond-> @spec-atom
                           room-model-override
                           (assoc :model room-model-override)))))
                     admitted-tool-ctx
                     (assoc tool-ctx :model-policy
                            (select-keys admitted-spec
                                         [:provider :model]))
                                   ;; the provider call: host work of a child task (K4)
                     h (gen/future-handle
                        turn-ctx
                        #(run-turn-fn chat-ctx
                                      (assoc turn-opts
                                             :provider (:provider admitted-spec)
                                             :model (:model admitted-spec)
                                             :tool-ctx admitted-tool-ctx
                                             :turn-number turn
                                             :spec admitted-spec
                                             :tools tools
                                             :run-id run-id)))
                     decision
                     (if-let [start @ahead]
                                   ;; Arbiter: reads the inbox ahead of the
                                   ;; participant until the call settles.
                       (let [done (spindel/spin {::llm-done (spindel/await (:done h))})]
                         (loop [pos start]
                           (let [r (spindel/await-any [pos done])]
                             (cond
                               (and (map? r) (contains? r ::llm-done))
                               (do (reset! ahead pos)
                                   {:tag :llm-done :result (::llm-done r)})

                                             ;; the room's log ended: wait for the call
                               (nil? r)
                               (do (reset! ahead nil)
                                   {:tag :llm-done :result (spindel/await (:done h))})

                               :else
                               (let [[m nx] r]
                                 (if (= ::d/consumed (d/inbox-mark p m))
                                   (recur nx)
                                   (case (:type m)
                                     :directive/raise-budget
                                     (do (d/consume! p m)
                                         (host/blocking (apply-raise-budget! chat-ctx m))
                                         (recur nx))

                                     :directive/system-message
                                     (do (d/consume! p m)
                                         (host/blocking (apply-system-message! chat-ctx m))
                                         (recur nx))

                                     :probe/memory
                                     (do (d/consume! p m)
                                         (when room
                                           (let [probe (host/blocking (probe-memory-reply chat-ctx m))]
                                             (d/post room (assoc probe :from id))))
                                         (recur nx))

                                     :directive/cancel
                                     (do (d/consume! p m)
                                         (reset! ahead nx)
                                         {:tag :cancel})

                                     :directive/switch-model
                                     (do (d/consume! p m)
                                         (swap! spec-atom merge (:payload m))
                                         (reset! ahead nx)
                                         {:tag :switch})

                                                 ;; Default: classify conversational
                                                 ;; content at the thread-aware attention
                                                 ;; boundary.
                                     (let [arbitration
                                           (host/blocking (classify-attention!
                                                           {:attention-policy attention-policy
                                                            :active msg :incoming m
                                                            :participant p :room room :agent id
                                                            :run-id run-id
                                                            :fold-inbound! fold-inbound!
                                                            :pending-safe pending-safe-inclusions
                                                            :pending-quiescent pending-quiescent-inclusions}))]
                                       (if (= :enqueue (:disposition arbitration))
                                                       ;; a later execution: it stays at its
                                                       ;; position, with its decision
                                         (do (d/defer! p m {::deferred-attention (:deferred arbitration)})
                                             (recur nx))
                                         (do (d/consume! p m)
                                             (if-let [preempt (:preempt arbitration)]
                                               (do (reset! ahead nx) preempt)
                                               (recur nx))))))))))))
                                   ;; No inbox (room-less participant that was
                                   ;; never joined): plain await, no steering.
                       {:tag :llm-done :result (spindel/await (:done h))})]
                         ;; Mirror this turn's tool calls into the room as 🔧
                         ;; play-by-play rows (same as daemon agents).
                 (when room
                   (host/blocking (turn/post-turn-activity! room id chat-ctx posted run-id msg)))
                 (if (not= :llm-done (:tag decision))
                               ;; Preempted: cancel the in-flight call through
                               ;; the SAME path as Esc (status :cancelled → the
                               ;; SSE :cancel? poll → CancellationException
                               ;; before anything is persisted; between tools
                               ;; the reduce synthesizes :cancelled results so
                               ;; every committed tool_use keeps a paired
                               ;; result). Then AWAIT THE SETTLE — never a hard
                               ;; future-cancel — so history is coherent before
                               ;; the next step.
                   (do
                     (if (= :cancel (:tag decision))
                                     ;; the turn ends: stop its call (K1); :done
                                     ;; is delivered once the call joined
                       ((:cancel! h))
                                     ;; a steer: the call settles softly (the
                                     ;; :cancel? poll), keeping history coherent
                       (host/blocking (cc/set-status! chat-ctx :cancelled)))
                     (spindel/await (:done h))
                     (host/blocking
                      (cc/set-status! chat-ctx :active)
                                   ;; `:next-safe-boundary` is reached when the
                                   ;; provider call settles. Admit all earlier
                                   ;; non-preempting includes before restarting.
                      (drain-inclusions! pending-safe-inclusions))
                     (case (:tag decision)
                       :cancel (do (reset! stopped? true) nil)
                       :switch (recur turn)
                       :attention
                       (let [{:keys [control plan decision-id]
                              attention-decision :decision} decision
                             incoming (:msg decision)]
                         (host/blocking
                          (when (and (= :include (:memory attention-decision))
                                     (not= :now (:at attention-decision)))
                            (fold-inbound! incoming))
                          (record-attention-applied!
                           room id incoming plan run-id decision-id))
                         (case control
                           :restart (recur (inc turn))
                           :suspend (do (reset! wait-reason :attention-suspended) nil)
                           :cancel (do (reset! stopped? true) nil)))))
                   (let [result (:result decision)]
                     (cond
                       (gen/error-result? result)
                       (do (reset! errored (:dvergr.discourse.generation/error result)) nil)

                       (turn-outcome/stopped? result)
                       (do (reset! errored (turn-outcome/as-error result)) nil)

                               ;; LLM finished cleanly (no more tool calls).
                     ;; (`:budget-exhausted`: the turn's own summary spent
                     ;; the budget before its model call; the next
                     ;; admission ends it)
                       (not (#{:continue :budget-exhausted} result)) nil

                               ;; :continue → the next call, if it is admitted
                       :else (do
                                             ;; Provider/tool `:continue` is the
                                             ;; next safe integration boundary,
                                             ;; not the end of the whole Run.
                               (host/blocking (drain-inclusions! pending-safe-inclusions))
                               (recur (inc turn))))))))))
                       ;; a compaction still in flight ends with the turn; a
                       ;; summary that landed after the turn's last budget
                       ;; check and spent what was left ends it on its budget
         (when-let [c @compaction]
           (spindel/await c)
           (when (and (not= :budget-exhausted @wait-reason)
                      (host/blocking (cc/budget-exceeded? chat-ctx)))
             (host/blocking (end-on-budget! room id chat-ctx run-id msg))
             (reset! wait-reason :budget-exhausted)))

                     ;; Resolve the final safe boundary, then quiescence. Keeping
                     ;; these queues distinct makes `:quiescent` strictly later
                     ;; than provider/tool continuation boundaries. Then the
                     ;; reply (host/blocking work: chat-ctx reads, error rows).
         (let [{:keys [reply outcome]}
               (host/blocking
                (drain-inclusions! pending-safe-inclusions)
                (drain-inclusions! pending-quiescent-inclusions)
                (final-reply!
                 {:room room :agent id :msg msg :run-id run-id :chat-ctx chat-ctx
                  :errored errored :stopped? @stopped?
                  :wait-reason wait-reason :pre-turn-last-asst pre-turn-last-asst
                  :obligation obligation}))]
                         ;; No reply carries the obligation: the turn settles its
                         ;; Run itself; the end is written once this task joined (R9).
           (when (and outcome run-id (d/release-obligation! p obligation))
             (apply run/settle! run-id (cancel-sampled run-id outcome)))
           (when (and reply run-id)
             ;; a turn that ended at a resumable boundary (its budget, say)
             ;; waits however its reply is posted: posting it does not
             ;; complete the Run
             (when-let [reason @wait-reason]
               (reset! emitted-outcome [:waiting {:reason reason}]))
             (run/awaiting-reply! run-id))
           reply)
         (catch Throwable t
                         ;; A cancellation records nothing: the Run reads as
                         ;; cancelled once this task joined. A failure is the
                         ;; turn's outcome.
           (when-not (d/spin-cancellation? t)
             (when (and run-id (d/release-obligation! p obligation))
               (apply run/settle! run-id
                      (cancel-sampled run-id
                                      [:failed {:reason (or (turn-outcome/error-stop-reason t) :error)
                                                :error t}]))))
           (throw t)))))))

(defn llm-agent
  "Construct a discourse Participant backed by an LLM.

   :id          — keyword participant id (required)
   :spec        — {:provider :model :system-prompt} (required)
   :tools       — a `dvergr.tools` profile keyword (:dev-toolbelt,
                  :knowledge-worker), a set/vector of tool names, OR a map of
                  name → tool-def (pre-wrapped). Default: :dev-toolbelt
                  (`minimal-coding-tools`). Pass `#{}` for a no-tools agent.
   :sandbox     — the sandbox extensions its clojure_eval gets, a set of
                  `dvergr.sandbox.extensions` ids (e.g. #{:foerster/inference});
                  an unknown id fails here. Applies to the contexts llm-agent
                  builds, not to a caller's :chat-ctx/:participant-context.
   :db-conn     — datahike connection for chat persistence (optional)
   :budget      — {:dollars n} (default {:dollars 1.0}). When it runs out the
                  turn ends and the process is marked :awaiting-decision; a
                  human raises the budget and the next message resumes it.
   :compaction  — {:auto? bool :model str} (default {:auto? true})
   :chat-ctx    — pre-built ChatContext (optional). When provided, llm-agent
                  uses it as-is (no fresh creation, no system-prompt seeding).
                  Use this when the caller needs richer setup — replayed
                  history, custom SCI bindings, owner-specific persistence.
   :tool-ctx    — pre-built tool execution context (optional). Default is
                  `(tools/make-context {:db-conn :chat-ctx})`. Override
                  when SCI sandbox, KB write namespaces, or pre-wrapped
                  tools are needed.
   :run-turn-fn — (fn [chat-ctx opts] → :complete | :continue | :error,
                  or the closed `dvergr.chat.outcome` stopped outcome)
                  Override for testing or to inject per-turn behaviour
                  (e.g. usage logging). Default calls
                  `dvergr.chat.agent/run-agent-turn!`.
   :on-reply    — (fn [reply-content] → {:content str :notes [str…]}) optional
                  embedder hook threaded to `run-agent-turn!` — rewrites the
                  agent's outbound reply (e.g. resolve references) and returns
                  system notes injected into the chat-ctx for the next turn.
   :attention-policy — (fn [{:active-message :incoming-message :participant
                             :room}] → AttentionDecision).
                  Defaults to same-thread steer and different-thread queue.
                  Legacy :steer/:queue/:observe returns remain accepted.
                  Override to distinguish human correction from peer chatter
                  using the deployment's authoritative actor identity. See
                  dvergr.discourse.attention.
   :ctx         — world for a room-less agent (defaults to the current world)"
  [{:keys [id spec tools sandbox db-conn budget compaction
           chat-ctx participant-context tool-ctx run-turn-fn ctx room-safe? on-reply
           attention-policy]
    :or   {budget      {:dollars 1.0}
           compaction  {:auto? true :strategy :sync-before-turn}
           run-turn-fn default-run-turn
           attention-policy default-attention-policy
           room-safe?  true
           ;; Sane default toolbelt instead of the bare `#{:clojure_eval}` poverty
           ;; trap — file ops + jailed shell + clojure_eval (web/data/knowledge via
           ;; the SCI sandbox). Override with a `dvergr.tools` profile keyword
           ;; (:dev-toolbelt / :knowledge-worker) or an explicit tool set.
           tools       tools/minimal-coding-tools}}]
  {:pre [(keyword? id) (map? spec)]}
  (let [ctx       (or ctx (spindel/current-world))
        sandbox   (some-> sandbox extensions/checked-ids)
        ;; Room-less FALLBACK working ctx (sidecar / tests). When the
        ;; agent is joined to a ROOM, the per-[room,agent] room-context ctx is
        ;; used instead — seeded from the room store and admitted by attention,
        ;; stable id (budget + persistence across restart/fork) — resolved per
        ;; turn in on-message. Priority: :participant-context > :chat-ctx > fresh.
        ;; :with-sci? true so a room-less agent's clojure_eval has a sandbox.
        fallback-chat-ctx
        (delay
          (or (when participant-context
                (pctx/->chat-context participant-context))
              chat-ctx
              (let [c (turn/new-working-ctx
                       {:execution-ctx  ctx
                        :agent-id       id
                        :title          (str "agent " (name id))
                        :budget-dollars (:dollars budget 1.0)
                        :db-conn        db-conn
                        :sandbox-extensions sandbox})]
                (when-let [sp (:system-prompt spec)]
                  (cc/add-message! c {:role :system :content sp}))
                c)))
        compaction-strategy (:strategy compaction :sync-before-turn)
        ;; In race mode, disable run-turn-fn's internal sync compaction — we
        ;; drive it from the agent's spin-race below.
        race-compaction?    (= :race-with-turn compaction-strategy)]
    (let [;; Mutable state controlled by directives (message-channel).
          spec-atom    (atom spec)              ; swap on :directive/switch-model
          participant
          (d/participant
           {:id  id
            :ctx ctx
            :on-message
            (fn [p msg]
              (spindel/task
               (let [room     (:room p)        ; the Room this participant is joined to
                     turn-ctx (if room (:ctx room) ctx)  ; run the turn in the ROOM's world
                   ;; Per-[room,agent] working chat-ctx (design D): seeded from the
                   ;; room store, updated by explicit attention admission, stable id (budget +
                   ;; persistence across restart/fork). Room-less → the fallback ctx.
                   ;; Directives AND the turn loop share this resolved chat-ctx.
                     runtime
                     (spindel/await
                      (prepare-participant
                       p
                       (fn [lease own-cleanup!]
                         (let [stage (when room
                                       (room-context/stage-ctx!
                                        room id {:system-prompt (:system-prompt spec)
                                                 :budget-dollars (:dollars budget 1.0)
                                                 :sandbox (or sandbox #{})}
                                        lease own-cleanup!))
                               chat-ctx (if stage (get-in stage [:entry :chat-ctx]) @fallback-chat-ctx)]
                           (model-registry/ensure-models-loaded!)
                           (assoc (turn-runtime room chat-ctx tool-ctx tools spec id db-conn (:interpreter stage))
                                  :stage stage)))
                       (fn [{:keys [stage] :as runtime}]
                         (when stage (room-context/publish-staged! stage))
                         runtime)))
                     chat-ctx (:chat-ctx runtime)]
                 (case (:type msg)

               ;; --- directive: extend the dollar budget ---
               ;; Bumps :total on the chat-ctx budget signal.
                   :directive/raise-budget
                   (do (host/blocking (apply-raise-budget! chat-ctx msg)) nil)

               ;; --- directive: cancel the running turn. A turn in flight
               ;; reads it ahead (the arbiter) and ends; arriving idle it
               ;; has nothing to stop.
                   :directive/cancel
                   nil

               ;; --- directive: swap the model (or provider) live ---
                   :directive/switch-model
                   (do (swap! spec-atom merge (:payload msg)) nil)

               ;; --- directive: inject a system message into chat-ctx ---
                   :directive/system-message
                   (do (host/blocking (apply-system-message! chat-ctx msg)) nil)

               ;; --- probe: read-only inspection of memory ---
                   :probe/memory
                   (host/blocking (probe-memory-reply chat-ctx msg))

               ;; --- default: user/agent content → run generation ---
                   (let [run-id (when room (:run/id (host/blocking (run/start! room id msg chat-ctx))))
                         ;; The Run ends with the turn, however the turn ends:
                         ;; its outcome is the reply obligation's (posted, failed
                         ;; to post, dropped by a wrapper ([SKIP]), the agent left)
                         ;; or the turn's own; it is written once the turn's task
                         ;; has joined (R9).
                         ;; how a posted reply settles the Run (`turn-task`)
                         emitted-outcome (atom [:completed])
                         obligation
                         (when run-id
                           (d/reply-obligation!
                            p
                            {:on-emitted (fn [_emitted] (apply run/settle! run-id @emitted-outcome))
                             :on-failed (fn [error]
                                          (run/settle! run-id :failed
                                                       {:reason :reply-emission-failed
                                                        :error error}))
                             :on-dropped
                             (fn [reason error]
                               (case reason
                                 ;; the participant left: the Run is
                                 ;; cancelled (`:cancelling` until its work,
                                 ;; e.g. an in-flight call, has joined)
                                 :abandoned
                                 (do (run/settle! run-id :cancelled
                                                  {:reason (if (run/cancel-requested? run-id)
                                                             :cancel-requested
                                                             :participant-left)})
                                     (run/cancel-run! run-id))
                                 :handler-failed
                                 (run/settle! run-id :failed
                                              {:reason (or (turn-outcome/error-stop-reason error) :error)
                                               :error error})
                                 (run/settle! run-id :completed {:reason reason})))}))
                         work (turn-task {:p p :room room :id id :msg msg :run-id run-id
                                          :obligation obligation :emitted-outcome emitted-outcome
                                          :chat-ctx chat-ctx
                                          :runtime runtime :turn-ctx turn-ctx :spec-atom spec-atom
                                          :compaction-opts compaction :race-compaction? race-compaction?
                                          :run-turn-fn run-turn-fn :tools tools :on-reply on-reply
                                          :attention-policy attention-policy})]
                     ;; before `work` runs: it starts after this slice
                     (when run-id (run/own! run-id work))
                     (spindel/await work))))))

            :factory
            (fn [new-ctx]
         ;; `fork-room :ctx` installs the inherited room working context before
         ;; invoking this factory, so the clone selects forked signals and SCI
         ;; through the stable component ref. `:none` remains a lightweight
         ;; message-only clone. The room-less fallback stays lazy in both cases.
              (llm-agent {:id          id
                          ;; A fork snapshots the latest admitted participant
                          ;; policy, then owns an independent spec atom. Existing
                          ;; forks therefore remain isolated from later switches.
                          :spec        @spec-atom
                          :tools       tools
                          :sandbox     sandbox
                          :db-conn     db-conn
                          :budget      budget
                          :compaction  compaction
                          :run-turn-fn run-turn-fn
                          :attention-policy attention-policy
                          :on-reply    on-reply
                          ;; Built bare: the room-safety wrappers below re-thread
                          ;; through this factory and wrap the clone themselves, so
                          ;; a room-safe agent's clone is wrapped once and a bare
                          ;; one (:room-safe? false) stays bare.
                          :room-safe?  false
                          :ctx         new-ctx}))})]
      ;; Room-safe by DEFAULT: self-filter (never answer your own messages —
      ;; the echo-loop guard), silence ([SKIP] → no post), plain-reply. The
      ;; daemon, sidecar, and raw callers all get a loop-safe agent. Pass
      ;; :room-safe? false for a bare agent (ask-only, single-recipient use).
      ;; :sandbox on the Participant: room code that builds this agent's
      ;; working context outside a turn (scheduled code tasks) names the same
      ;; extensions (`dvergr.rooms.scheduler`)
      (cond-> (assoc participant :sandbox sandbox)
        room-safe? enr/with-self-filter
        room-safe? enr/with-silence
        room-safe? enr/with-plain-reply))))
