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
   A context fork selects inherited working state. A message-only clone
   builds its own context. Each clone owns its model selection."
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
            [dvergr.room.speaker :as speaker]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.system.rooms :as srooms]
            [dvergr.model.registry :as model-registry]
            [dvergr.model.quirks :as quirks]
            [replikativ.logging :as log]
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
                                (log/warn ::preparation-cleanup-failed {:participant (:id participant) :error (ex-message error)})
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

(defn- take-control!
  "Recognize a control before admitting conversational work. A reader
   looking ahead claims it before any mutation or suspension. Switch and
   cancel take effect in this slice. Only :host work leaves the world."
  [reader room id chat-ctx spec-atom msg]
  (let [action (case (:type msg)
                 :directive/cancel :cancel
                 :directive/switch-model :switch
                 :directive/raise-budget
                 (fn []
                   (let [dollars (or (get-in msg [:payload :dollars]) 0.25)]
                     (swap! (:budget-signal chat-ctx) update :total +
                            (long (* dollars acct/MICRODOLLARS-PER-DOLLAR))))
                   nil)
                 :directive/system-message
                 (fn [] (cc/add-system-note! chat-ctx (get-in msg [:payload :content])) nil)
                 ;; A response is for observation. Delivery to another
                 ;; listening agent must not trigger a paid turn or steering.
                 :probe/memory-response :observe
                 :probe/memory
                 (fn []
                   ;; A typed event must bypass conversational reply formatting.
                   ;; Never turn a missing return address into a broadcast.
                   (when-let [to (:from msg)]
                     (let [reply {:type :probe/memory-response :to to
                                  :payload {:messages (cc/get-messages chat-ctx)}}]
                       (if room
                         (do (d/post! room (assoc reply :from id)) nil)
                         reply))))
                 nil)]
    (when action
      (when reader (d/consume! reader msg))
      (case action
        :observe {}
        :cancel {:preempt {:tag :cancel}}
        :switch (do (swap! spec-atom merge (:payload msg))
                    {:preempt {:tag :switch}})
        {:host action}))))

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

(defn- observe-failure!
  "Admit failure reply `msg` (`d/handler-failure?`) into agent `id`'s
   context without starting a turn. It answers a message the agent sent; the
   agent reads it on its next turn. A turn on it could answer the failing
   handler, fail again and loop."
  [room id chat-ctx msg]
  (if room
    (let [plan {:decision (attention/decision {:memory :include :activation :none
                                               :reason :handler-failure})
                :status :ready}
          store? (satisfies? rstore/PAttentionStore (:store room))
          decision-id (when store? (record-attention! room id msg plan nil))]
      (room-context/append-inbound! room id (:id msg) :user (:content msg)
                                    (room-context/display-name room (:from msg)) (:ts msg))
      (when store? (record-attention-applied! room id msg plan nil decision-id)))
    (cc/add-message! chat-ctx {:role :user :content (:content msg)})))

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
                 (log/warn ::invalid-attention-decision "Invalid attention decision retained for diagnosis" {:agent agent
                                                                                                             :decision attention-decision
                                                                                                             :error (.getMessage error)})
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
          (log/warn ::unsupported-attention-decision "Unsupported attention decision retained as durable deferred attention" {:agent agent
                                                                                                                              :decision (:decision plan)
                                                                                                                              :unsupported (:unsupported plan)}))
        {}))))

(defn- final-reply!
  "Host side of a turn's end: surface a failed or silent turn as a
   non-triggering row, else the reply spec (carrying the Run's obligation).
   Returns `{:reply spec}` or `{:outcome [status opts]}`: how the turn's Run
   ends when no reply carries its obligation."
  [{:keys [room agent msg run-id chat-ctx error stopped?
           wait-reason paused? pre-turn-last-asst obligation]}]
  ;; A previous tool round can have added assistant text even if the
  ;; current round was cancelled. Never publish it, or a seeded reply (#38).
  (let [cancelled? (or stopped? (= :cancelled (cc/get-status chat-ctx)))
        latest (when-not (or cancelled? error paused?)
                 (last-assistant-message chat-ctx))
        fresh (when (not= pre-turn-last-asst latest) latest)
        text (some-> fresh assistant-text)
        fragment? (and text (quirks/code-fragment? text))
        failure (cond
                  error error
                  cancelled? nil
                  (and (not fresh) (not wait-reason))
                  "turn ended without producing a reply — likely a provider/model resolution failure"
                  (and room fragment?)
                  "emitted code instead of a reply — the tool call never reached the tool channel, so nothing ran")]
    (when fragment?
      (log/warn ::reply-was-code-fragment "Suppressed a code fragment posing as a reply" {:agent agent}))
    (when failure (turn/post-turn-error! room agent failure run-id msg))
    (cond
      cancelled? {:outcome [:cancelled {:reason :cancel-requested}]}
      failure {:outcome [:failed {:reason (or (turn-outcome/error-stop-reason failure) :error)
                                  :error failure}]}
      (and text (not fragment?))
      (let [reasoning (or (:message/reasoning fresh) (:reasoning fresh))]
        {:reply (cond-> {:to (:from msg) :content text :metadata {:run-id run-id}}
                  (seq reasoning) (assoc-in [:metadata :reasoning] reasoning)
                  run-id (d/carry-obligation obligation))})
      wait-reason {:outcome [:waiting {:reason wait-reason}]}
      :else {:outcome [:completed {}]})))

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

(defn- turn-obligation!
  "The participant claims exactly one callback. A wrapper can suppress
   publication without changing a resumable stop into completion."
  [p run-id emitted-outcome]
  (d/reply-obligation!
   p
   {:on-emitted (fn [_] (apply run/settle! run-id @emitted-outcome))
    :on-failed (fn [error]
                 (run/settle! run-id :failed {:reason :reply-emission-failed :error error}))
    :on-dropped
    (fn [reason error]
      (case reason
        :abandoned
        (do (run/settle! run-id :cancelled
                         {:reason (if (run/cancel-requested? run-id)
                                    :cancel-requested :participant-left)})
            (run/cancel-run! run-id))
        :handler-failed
        (run/settle! run-id :failed {:reason (or (turn-outcome/error-stop-reason error) :error)
                                     :error error})
        (if (= :waiting (first @emitted-outcome))
          (apply run/settle! run-id @emitted-outcome)
          (run/settle! run-id :completed {:reason reason}))))}))

(defn- turn-options
  "Host preparation shared by all model steps of this turn. The spec and
   tool policy are selected again at each call boundary."
  [{:keys [room id run-id chat-ctx runtime turn-ctx compaction-opts
           race-compaction? on-reply]}]
  {:tools (:tool-map runtime)
   :tool-ctx (cond-> (assoc (:tool-ctx runtime)
                            :execution-ctx turn-ctx :control-room room :actor id)
               run-id (assoc :run-id run-id))
   :cancel? (turn/cancel?-fn chat-ctx turn-ctx)
   :system-suffix (str/join "\n\n"
                            (cond-> [(prompt/now-note)]
                              (and room (= :plan (commands/room-mode (:id room))))
                              (conj prompt/planning-mode-guideline)))
   :auto-compact? (and (:auto? compaction-opts true) (not race-compaction?))
   :compaction-model (:model compaction-opts)
   :on-reply on-reply})

(defn- call-options [opts spec step run-id sync-required?]
  (let [policy (select-keys spec [:provider :model])]
    (-> (merge opts policy)
        (assoc :turn-number step :run-id run-id :spec spec
               :auto-compact? (or (:auto-compact? opts) (boolean sync-required?)))
        (assoc-in [:tool-ctx :model-policy] policy))))

(defn- mark-attention!
  "A deferred input keeps its position for the participant. All other
   decisions have been handled by this turn, even if they preempt it."
  [p message arbitration]
  (if (= :enqueue (:disposition arbitration))
    (d/defer! p message {::deferred-attention (:deferred arbitration)})
    (d/consume! p message))
  (:preempt arbitration))

(defn- native-result [result]
  (cond
    (turn-outcome/needs-admission? result) ::speaker/request
    (#{::speaker/request ::speaker/paused} result)
    (throw (ex-info "Unexpected speaker control from native exchange" {}))
    :else result))

(defn- turn-session
  "A trusted, lazy host resource per admitted Run. Open on first demand.
   Closing before publication and the joined fallback share one result."
  [open! room id msg run-id chat-ctx]
  (when open!
    (let [cleanup (volatile! nil)
          included (atom [])
          exchange (delay
                     (when-not run-id (throw (ex-info "A turn session requires a room Run" {})))
                     (let [{:keys [exchange! program! close!]}
                           (open! {:room room :actor id :message msg :run-id run-id :chat-ctx chat-ctx
                                   :included (fn [] @included)})]
                       (when (fn? close!) (vreset! cleanup close!))
                       (when-not (and (fn? close!) (or (and (fn? exchange!) (nil? program!))
                                                       (and (fn? program!) (nil? exchange!))))
                         (throw (ex-info "Invalid turn session" {})))
                       (if program!
                         (fn [opts]
                           (let [result (program! opts)]
                             (when (= :continue result)
                               (throw (ex-info "A program must request its next exchange" {})))
                             result))
                         (fn [opts] (native-result (exchange! opts))))))
          closed (delay (when-let [close! @cleanup] (close!)))]
      {:include! (fn [message] (swap! included conj message))
       :exchange! (fn [_ opts] (@exchange opts))
       :close! (fn [] @closed)})))

(defn- listener-end [result]
  (cond
    (gen/error-result? result) {:error (or (::gen/error result) "Generation failed")}
    (#{::paused ::speaker/paused} result) {:wait-reason :speaker-paused :paused? true}
    :else (case (turn-outcome/disposition result)
            :complete nil
            :cancelled {:stopped? true}
            :stopped {:error (turn-outcome/as-error result)}
            :error {:error "Model exchange failed"}
            {:error "Unknown model exchange outcome"})))

(defn- turn-task
  "One execution of `id`'s turn for `msg`: a task (the handler's child) that
   runs the provider/tool loop, with every provider call a child task of its
   own (K4), and returns the reply spec (carrying the Run's obligation) or nil.
   The Run's work is this task (`run/own!`): cancelling the Run cancels it,
   and its end is written once it joined (R7, R9). Without a reply the task
   settles its Run itself (`run/settle!`); with one, the reply's posting does
   (`emitted-outcome`, an atom: how a posted reply settles the Run, a turn that
   stopped at a resumable boundary `:waiting` with its reason)."
  [{:keys [p room id msg run-id obligation emitted-outcome chat-ctx turn-ctx spec-atom
           compaction-opts race-compaction? run-turn-fn attention-policy session] :as opts}]
  (spindel/task
   (let [compaction (atom nil)]
     (let [posted   (atom (host/blocking (turn/tool-activity-count chat-ctx)))
           pending-safe-inclusions (atom [])
           pending-quiescent-inclusions (atom [])
           turn-opts (host/blocking (turn-options opts))
           ;; A seeded reply from the previous turn is never fresh (#38).
           pre-turn-last-asst (host/blocking (last-assistant-message chat-ctx))
           ;; Trigger and steering use the same durable, deduplicated fold.
           fold-inbound!
           (fn [m]
             (if room
               (room-context/append-inbound! room id (:id m)
                                             :user (:content m)
                                             ;; Simulated users omit author and time.
                                             (when-not (get-in m [:metadata :plain?])
                                               (room-context/display-name room (:from m)))
                                             (:ts m))
               (cc/add-message! chat-ctx {:role :user :content (:content m)}))
             (when session ((:include! session) m)))
           drain-inclusions!
           (fn [pending]
             (let [[included _]
                   (swap-vals! pending (constantly []))]
               (doseq [{:keys [message plan decision-id]} included]
                 (fold-inbound! message)
                 (record-attention-applied!
                  room id message plan run-id decision-id))))
           attention-context {:attention-policy attention-policy :active msg
                              :participant p :room room :agent id :run-id run-id
                              :fold-inbound! fold-inbound!
                              :pending-safe pending-safe-inclusions
                              :pending-quiescent pending-quiescent-inclusions}
           start (when (:inbox p) (d/inbox-cursor p))]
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
         ;; Read ahead while the participant awaits this handler. Keep
         ;; deferred messages at their positions for the next execution.
         (let [end
               (speaker/drive
                [turn 0 cursor start]
                 ;; Both paths use the same snapshot, including a room-local /model.
                (let [admitted-spec
                      (host/blocking
                       (let [override (when room (commands/model-override (:id room) id))]
                         (admit-model-spec (cond-> @spec-atom override (assoc :model override)))))
                      window (when (and race-compaction? (:auto? compaction-opts true))
                               (host/blocking (ca/turn-window (:model admitted-spec))))
                       ;; When the current request needs space, run compaction
                       ;; synchronously so the candidate observes its result.
                      capacity (when window (host/blocking (ca/racing-capacity chat-ctx window turn-opts)))
                       ;; A tool result or model switch can change the fit.
                       ;; Join before a second summary and recheck the updated
                       ;; history. The budget check below sees its charge.
                      sync-required?
                      (when (and window (nil? capacity))
                        (if-let [pending @compaction]
                          (do (spindel/await pending)
                              (nil? (host/blocking (ca/racing-capacity chat-ctx window turn-opts))))
                          true))]
                  (when (and capacity (nil? @compaction)
                             (not (host/blocking (cc/budget-exceeded? chat-ctx)))
                             (host/blocking (compaction/should-compact? chat-ctx :context-window capacity)))
                    (reset! compaction
                            (spindel/task
                             (host/blocking
                              (try
                                (let [{:keys [model provider]} (ca/summary-route admitted-spec (:model compaction-opts))]
                                  (compaction/maybe-compact!
                                   chat-ctx :model model :provider provider :context-window capacity
                                   :on-response (ca/summary-accounting chat-ctx model)))
                                (catch Exception e
                                  (log/warn :compaction/race-failed "Background compaction failed" {:error e})))))))
                  (if (host/blocking (cc/budget-exceeded? chat-ctx))
                     ;; A charge from a racing summary also stops new calls.
                    (do
                      (host/blocking (end-on-budget! room id chat-ctx run-id msg))
                      (speaker/finish {:wait-reason :budget-exhausted}))
                    (let [h (gen/future-handle
                             turn-ctx
                             #(run-turn-fn chat-ctx (call-options turn-opts admitted-spec turn run-id sync-required?)))
                           ;; The cursor belongs to this turn. Only read-ahead
                           ;; marks are shared with the outer participant.
                          [decision next-pos]
                          (if-not cursor
                            [{:tag :llm-done :result (spindel/await (:done h))} nil]
                            (let [done (spindel/spin {::llm-done (spindel/await (:done h))})]
                              (loop [pos cursor]
                                (let [r (spindel/await-any [pos done])]
                                  (cond
                                    (nil? r) [{:tag :llm-done :result (spindel/await (:done h))} nil]
                                    (and (map? r) (contains? r ::llm-done))
                                    [{:tag :llm-done :result (::llm-done r)} pos]
                                    :else
                                    (let [[m nx] r
                                          preempt
                                          (when-not (= ::d/consumed (d/inbox-mark p m))
                                            (if-let [control (take-control! p room id chat-ctx spec-atom m)]
                                              (do (when-let [apply! (:host control)] (host/blocking (apply!)))
                                                  (:preempt control))
                                              (mark-attention!
                                               p m (host/blocking
                                                    (classify-attention! (assoc attention-context :incoming m))))))]
                                      (if preempt [preempt nx] (recur nx))))))))]
                      (when room
                        (host/blocking (turn/post-turn-activity! room id chat-ctx posted run-id msg)))
                      (if (not= :llm-done (:tag decision))
                        (do
                           ;; A cancel interrupts owned work. Steering asks
                           ;; the provider to stop cooperatively so tool calls
                           ;; keep their results. Both must settle before reuse.
                          (if (= :cancel (:tag decision))
                            ((:cancel! h))
                            (host/blocking (cc/set-status! chat-ctx :cancelled)))
                          (spindel/await (:done h))
                          (host/blocking
                           (cc/set-status! chat-ctx :active)
                            ;; Include earlier safe-boundary messages before restarting.
                           (drain-inclusions! pending-safe-inclusions))
                          (case (:tag decision)
                            :cancel (speaker/finish {:stopped? true})
                            :switch (speaker/retry-step next-pos)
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
                                :restart (speaker/again next-pos)
                                :suspend (speaker/finish {:wait-reason :attention-suspended})
                                :cancel (speaker/finish {:stopped? true})))))
                        (let [result (:result decision)]
                          (case result
                            ::speaker/request
                            (do (host/blocking (drain-inclusions! pending-safe-inclusions))
                                (speaker/again next-pos))
                            :budget-exhausted
                            (do (host/blocking (end-on-budget! room id chat-ctx run-id msg))
                                (speaker/finish {:wait-reason :budget-exhausted}))
                            (speaker/finish (listener-end result)))))))))
               ;; A racing summary can exhaust the budget after the final call.
               wait-reason
               (do
                 (when-let [c @compaction] (spindel/await c))
                 (if (and @compaction (not= :budget-exhausted (:wait-reason end))
                          (host/blocking (cc/budget-exceeded? chat-ctx)))
                   (do (host/blocking (end-on-budget! room id chat-ctx run-id msg))
                       :budget-exhausted)
                   (:wait-reason end)))
               ;; No answer leaves the listener before the adapter joins.
               _ (when session (host/uninterrupted ((:close! session))))
               {:keys [reply outcome]}
               (host/blocking
                (drain-inclusions! pending-safe-inclusions)
                (drain-inclusions! pending-quiescent-inclusions)
                (final-reply!
                 {:room room :agent id :msg msg :run-id run-id :chat-ctx chat-ctx
                  :error (:error end) :stopped? (:stopped? end) :paused? (:paused? end)
                  :wait-reason wait-reason :pre-turn-last-asst pre-turn-last-asst
                  :obligation obligation}))]
           ;; Without a reply the turn takes back its obligation (R9).
           (when (and outcome run-id (d/release-obligation! p obligation))
             (apply run/settle! run-id (cancel-sampled run-id outcome)))
           (when (and reply run-id)
             ;; a turn that ended at a resumable boundary (its budget, say)
             ;; waits however its reply is posted: posting it does not
             ;; complete the Run
             (when wait-reason
               (reset! emitted-outcome [:waiting {:reason wait-reason}]))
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
   :run-turn-fn — (fn [chat-ctx opts] → exchange result). See
                  `dvergr.chat.outcome/disposition`. Errors and unknown
                  results fail the Run without publishing partial text.
                  A host returning ::paused at a gap waits without replying.
                  Override for testing or to inject per-turn behaviour
                  (e.g. usage logging). Default calls
                  `dvergr.chat.agent/run-agent-turn!`.
   :open-turn!  — Optional trusted host factory for a room Run. Receives
                  {:room :actor :message :run-id :chat-ctx :included} on first call.
                  :included reads inputs folded into this turn in order.
                  Return {:exchange! (fn [opts] ...) :close! (fn [] ...)}.
                  Alternatively return :program! in place of :exchange!
                  for a demand-driven speaker (dvergr.room.sci-speaker/open!).
                  Each invocation handles one exchange. Close joins work
                  before publication or on cancellation after task join.
                  Mutually exclusive with :run-turn-fn.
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
           chat-ctx participant-context tool-ctx run-turn-fn open-turn! ctx room-safe? on-reply
           attention-policy]
    :or   {budget      {:dollars 1.0}
           compaction  {:auto? true :strategy :sync-before-turn}
           attention-policy default-attention-policy
           room-safe?  true
           ;; Sane default toolbelt instead of the bare `#{:clojure_eval}` poverty
           ;; trap — file ops + jailed shell + clojure_eval (web/data/knowledge via
           ;; the SCI sandbox). Override with a `dvergr.tools` profile keyword
           ;; (:dev-toolbelt / :knowledge-worker) or an explicit tool set.
           tools       tools/minimal-coding-tools}}]
  {:pre [(keyword? id) (map? spec)]}
  (when (and open-turn! run-turn-fn)
    (throw (ex-info "Choose one listener exchange driver" {})))
  (when (and open-turn! (:auto? compaction true) (= :race-with-turn (:strategy compaction)))
    (throw (ex-info "A turn session requires synchronous or disabled compaction" {})))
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
                 (if (d/handler-failure? msg)
                   (do (host/blocking (observe-failure! room id chat-ctx msg)) nil)
                   (if-let [control (take-control! nil room id chat-ctx spec-atom msg)]
                     (when-let [apply! (:host control)] (host/blocking (apply!)))
                     (let [run-id (when room (:run/id (host/blocking (run/start! room id msg chat-ctx))))
                           session (turn-session open-turn! room id msg run-id chat-ctx)
                           emitted-outcome (atom [:completed])
                           obligation (when run-id (turn-obligation! p run-id emitted-outcome))
                           work (turn-task {:p p :room room :id id :msg msg :run-id run-id
                                            :obligation obligation :emitted-outcome emitted-outcome
                                            :chat-ctx chat-ctx
                                            :runtime runtime :turn-ctx turn-ctx :spec-atom spec-atom
                                            :compaction-opts compaction :race-compaction? race-compaction?
                                            :session session
                                            :run-turn-fn (or (:exchange! session)
                                                             (fn [ctx opts]
                                                               (native-result ((or run-turn-fn default-run-turn) ctx opts))))
                                            :on-reply on-reply
                                            :attention-policy attention-policy})]
                     ;; before `work` runs: it starts after this slice
                       (when run-id (run/own! run-id work {:before-finish (:close! session)}))
                       (spindel/await work)))))))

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
                          ;; A fork must explicitly install its own host authority.
                          :open-turn! (when open-turn!
                                        (fn [_] (throw (ex-info "Turn session is not granted in this fork" {}))))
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
