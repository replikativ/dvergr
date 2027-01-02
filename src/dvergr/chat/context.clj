(ns dvergr.chat.context
  "SpindelContext-based chat management.

   Each chat is backed by:
   1. SpindelContext - for reactive state (messages, budget)
   2. Datahike - for durable persistence: the `:db-conn` passed in (on the
      room path, the room's own store), else a local DB of its own
   3. SCI context - for sandboxed agent computation

   Budget tracking uses microdollars (μ$) as the numéraire:
   1 USD = 1,000,000 μ$"
  (:require [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.chat.schema :as schema]
            [dvergr.chat.accounting :as acct]
            [dvergr.chat.persist :as persist]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.extensions :as extensions]
            [replikativ.logging :as log]
            [datahike.api :as dh]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.provider :as provider]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]))

;; ============================================================================
;; Chat Context Record
;; ============================================================================

(defrecord ChatContext
           [;; Identity
            chat-id
            title

     ;; Spindel
            spindel-ctx       ; the owning world of the reactive state

     ;; Reactive signals: signal handles of spindel-ctx
            messages-signal   ; vector of messages
            budget-signal     ; {:total :used :by-type}
            status-signal     ; :active :paused :completed etc

     ;; Datahike
            db-conn           ; Datahike connection for persistence

     ;; SCI (optional - for agent computation)
            sci-component     ; the interpreter registry key (`dvergr.sandbox.interpreters`):
                              ; resolves to the interpreter of a world
            ])

(defn sci-context-in
  "`chat-ctx`'s SCI interpreter registered for exactly world
   `execution-context`, else nil.

   The ChatContext retains only the interpreter's registry key. A world with
   no interpreter of its own (a `:ctx` fork until port step 6d forks
   interpreters) has none here; code inherited by it reads through to its
   ancestor's (`dvergr.sandbox.interpreters/resolve`)."
  [chat-ctx execution-context]
  (sandbox/sci-context-in execution-context (:sci-component chat-ctx)))

(defn selected-execution-context
  "The world selected for ChatContext signals and ambient capabilities.

   A bound descendant wins; calls made outside execution fall back to the
   context's owner. This keeps the ChatContext value stable while its signals
   and SCI interpreter select fork-local realizations."
  [chat-ctx]
  (runtime-ctx/selected-world (:spindel-ctx chat-ctx)))

(defn- selected
  "Signal `k` of `chat-ctx`, in its selected world."
  [chat-ctx k]
  (let [h (get chat-ctx k)
        w (selected-execution-context chat-ctx)]
    (if (identical? w (:spindel-ctx chat-ctx)) h (spindel/in-world w h))))

(defn sci-context
  "Resolve `chat-ctx`'s SCI interpreter in the bound world, falling back to
   the ChatContext's owning world when called outside a Spindel binding."
  [chat-ctx]
  (sci-context-in chat-ctx (selected-execution-context chat-ctx)))

(defn extension-owner
  "One process-local extension acquisition, owned by exactly one world.
   This is a cleanup lease, not agent-visible/forkable semantic state."
  [execution-context interpreter plan]
  {:execution-context execution-context :interpreter interpreter
   :extensions plan :pending (atom (set (keys plan)))})

(defn install-extension-owner!
  "Install the exact functions captured by an already retained HOST owner."
  [{:keys [execution-context interpreter extensions]}]
  (extensions/install-snapshot! interpreter execution-context extensions))

(defn release-extension-owner!
  "Acknowledge each captured extension only after its callback succeeds.
   Failures retain that callback and interpreter for retry. This callback ACK
   does not manufacture a physical join for work the extension started."
  [{:keys [interpreter extensions pending]}]
  (locking pending
    (doseq [id (reverse (sort @pending))]
      (when-let [release (get-in extensions [id :release])]
        (release interpreter))
      (swap! pending disj id)))
  nil)

(defn install-owned-extensions!
  "Install requested extensions from this interpreter's captured acquisitions."
  [chat-ctx execution-context ids]
  (let [interpreter (sci-context-in chat-ctx execution-context)
        plan (into (sorted-map)
                   (mapcat :extensions)
                   (filter #(and (identical? execution-context (:execution-context %))
                                 (identical? interpreter (:interpreter %)))
                           (:extension-owners chat-ctx)))
        missing (remove #(contains? plan %) ids)]
    (when (seq missing)
      (throw (ex-info "Sandbox extensions have no acquisition owner"
                      {:type ::unowned-extensions :extensions (set missing)})))
    (extensions/install-snapshot! interpreter execution-context (select-keys plan ids))))

(defn reset-extension-owners
  "Give a newly constructed/projected facade its own extension cleanup chain.
   A child facade must never inherit its parent's raw interpreter leases."
  [chat-ctx execution-context plan]
  (assoc chat-ctx :extension-owners
         (if (seq plan)
           [(extension-owner execution-context (sci-context-in chat-ctx execution-context) plan)]
           [])))
;; ============================================================================
;; Signal Accessors (host reads, in the selected world)
;; ============================================================================

(defn get-messages
  "Get current messages vector from chat context."
  [chat-ctx]
  @(selected chat-ctx :messages-signal))

(defn get-budget
  "Get current budget map from chat context."
  [chat-ctx]
  @(selected chat-ctx :budget-signal))

(defn get-status
  "Get current status from chat context."
  [chat-ctx]
  @(selected chat-ctx :status-signal))

;; ============================================================================
;; Signal Mutations
;; ============================================================================

(defn- count-usage!
  "Count and charge resource usage without recording it (`account-usage!`)."
  [chat-ctx resource-type amount & {:keys [model settled?] :as opts}]
  ;; `opts` may carry :prompt-tokens, for the pricing band (`acct/calculate-cost`);
  ;; `:cost`, the price the usage already has (`dvergr.model.pricing`, nil when
  ;; its model is unpriced: then nothing is priced or charged for it, and the
  ;; budget says it holds unpriced usage);
  ;; `:settled?` when the answer's settlement already paid it on the ledger
  ;; (`:usage-settled`): recorded and counted, not charged again
  (let [given? (contains? opts :cost)
        unpriced? (and given? (nil? (:cost opts)))
        cost (if given? (or (:cost opts) 0) (acct/calculate-cost resource-type amount opts))
        ;; Atomic threshold detection: the crossed threshold is computed INSIDE
        ;; the swap (pure) and read back from the resulting state — never via a
        ;; side-effected outer atom, since swap!'s fn may retry under contention
        ;; and a side effect in it would record an abandoned computation. The
        ;; transient `::just-crossed` key always reflects this call (nil if none).
        new-state
        (swap! (selected chat-ctx :budget-signal)
               (fn [{:keys [total used by-type crossed-thresholds] :as budget}]
                 (let [new-used (+ used cost)
                       pct-used (if (pos? total) (/ (double new-used) total) 0.0)
                       threshold (acct/check-thresholds pct-used (or crossed-thresholds #{}))
                       new-crossed (if threshold
                                     (conj (or crossed-thresholds #{}) (:pct threshold))
                                     crossed-thresholds)]
                   (cond-> (assoc budget :total total
                                  :used new-used
                                  :by-type (update by-type resource-type (fnil + 0) amount)
                                  :cost-by-type (update (:cost-by-type budget) resource-type (fnil + 0) cost)
                                  :crossed-thresholds new-crossed
                                  ::just-crossed threshold)
                     unpriced? (assoc :unpriced? true)
                     ;; the same, per model: a chat may call more than one (a
                     ;; summary's model beside the agent's), and what it spent
                     ;; is each one's (`dvergr.agent.spend/of-budget`)
                     model (update-in [:by-model model]
                                      (fn [m]
                                        (cond-> (-> m
                                                    (update :used (fnil + 0) cost)
                                                    (update-in [:by-type resource-type] (fnil + 0) amount))
                                          unpriced? (assoc :unpriced? true))))))))
        threshold-info (::just-crossed new-state)
        ;; model spend on the one ledger: a Run with a microdollar wallet pays
        ;; from it, and has no more budget when it is empty
        exhausted? (if settled?
                     (and (pos? cost) (resource/spend-exhausted?))
                     (:exhausted? (resource/charge-spend! cost)))
        _ (when exhausted?
            ;; the budget ends at what was used: `:used` stays the spend
            ;; (receipts and reports read it), the total comes down to it
            (swap! (selected chat-ctx :budget-signal) (fn [b] (assoc b :total (min (:total b) (:used b))))))]

    ;; Return cost info
    (cond-> {:cost-microdollars cost}
      threshold-info (assoc :threshold-crossed? true
                            :threshold-level (:level threshold-info)
                            :threshold-message (:message threshold-info)))))

(defn- record-usages!
  "Record `usages` through the ledger's one writer (`acct/record-usages!`)."
  [chat-ctx usages]
  (when-let [conn (:db-conn chat-ctx)]
    (acct/record-usages! conn (:chat-id chat-ctx) usages)))

(defn account-usage!
  "Account resource usage in the chat with cost calculation.

   Args:
     chat-ctx      - ChatContext
     resource-type - :input-tokens :output-tokens :web-search :tool-invoke etc.
     amount        - Amount in natural units
     opts          - {:model :provider :tool} for cost calculation

   Returns:
     {:cost-microdollars N :threshold-crossed? bool :threshold-level kw}"
  [chat-ctx resource-type amount & {:as opts}]
  (let [result (count-usage! chat-ctx resource-type amount opts)]
    (record-usages! chat-ctx [(assoc (dissoc opts :settled?) :resource resource-type :amount amount)])
    result))

(defn- priced-parts [model priced {:keys [prompt-tokens parts]}]
  (let [included (set parts)
        usages (for [part [:cache-read :cache-write :cache-write-1h :other-models :input :output]
                     :let [{:keys [tokens microdollars]} (get-in priced [:components part])]
                     :when (or (pos? (or tokens 0)) (contains? included part))]
                 [part {:resource (pricing/component-resource-types part) :amount (or tokens 0)
                        :model model :prompt-tokens prompt-tokens
                        :cost (when (:priced? priced) microdollars)}])]
    (vec usages)))

(defn- count-parts! [chat-ctx usages settled?]
  (into {}
        (map (fn [[part {:keys [resource amount] :as usage}]]
               [part (count-usage! chat-ctx resource amount (assoc usage :settled? settled?))]))
        usages))

(defn- account-parts! [chat-ctx usages settled?]
  (record-usages! chat-ctx (map second usages))
  (count-parts! chat-ctx usages settled?))

(defn account-priced-usage!
  "Account one answer's usage, priced once (`dvergr.model.pricing/priced-usage`,
   carried on the response as `:priced`), part by part at the price each
   carries: nothing is priced again here. `opts`: `:settled?` (its settlement
   paid it), `:prompt-tokens`, `:parts` (which parts to account even at zero,
   default those with tokens). They are recorded together. Returns `{part result}`."
  [chat-ctx model priced opts]
  (account-parts! chat-ctx (priced-parts model priced opts) (:settled? opts)))

(defn account-tokens!
  "Account token usage in the chat.

   Args:
     chat-ctx - ChatContext
     type - :input-tokens or :output-tokens
     amount - Token count
     opts - {:model model-id} for cost calculation; `:settled?` when the
            answer's settlement paid it (`:usage-settled`)"
  ([chat-ctx type amount]
   (account-tokens! chat-ctx type amount {}))
  ([chat-ctx type amount {:keys [model prompt-tokens settled?] :as opts}]
   (apply account-usage! chat-ctx type amount :model model :prompt-tokens prompt-tokens
          :settled? settled?
          (when (contains? opts :cost) [:cost (:cost opts)]))))

(defn mark-usage-incomplete!
  "Missing dimensions stay missing even if later steps report those tokens."
  [chat-ctx usage]
  (let [missing (remove #(contains? usage %) [:input-tokens :output-tokens])]
    (when (seq missing)
      (swap! (selected chat-ctx :budget-signal) update :unreported-types (fnil into #{}) missing))))

(defn- answer-parts! [chat-ctx model {:keys [usage] :as response}]
  (mark-usage-incomplete! chat-ctx (when-not (provider/incomplete-usage? response) usage))
  ;; what a subscription's answer is worth at list price is known per answer
  ;; only: a price band goes by one request, not by the budget's sum
  (when-let [worth (some->> (:list-price-of (registry/get-model model))
                            (#(pricing/priced-usage % usage)) :microdollars)]
    (swap! (selected chat-ctx :budget-signal) update-in [:by-model model :list-microdollars] (fnil + 0) worth))
  ;; the answer's one price (`dvergr.model.pricing`): carried from its
  ;; settlement, else priced once here; cached input (inside :input-tokens)
  ;; and the writes kept an hour at their own rates; an unpriced model's
  ;; usage is recorded without a price
  (priced-parts
   model (or (:priced response) (pricing/priced-usage model usage))
   {:prompt-tokens (:input-tokens usage)
    :parts (cond-> [] (:input-tokens usage) (conj :input) (:output-tokens usage) (conj :output))}))

(defn account-answer!
  "Account one model answer's usage in `chat-ctx` under `model`. A governed
   call's settlement already paid it (`:usage-settled`): recorded and
   counted, not charged again. Returns `{part result}`
   (`account-priced-usage!`)."
  [chat-ctx model response]
  (account-parts! chat-ctx (answer-parts! chat-ctx model response) (:usage-settled response)))

(defn- message-entity [chat-ctx message]
  (let [opts (assoc message :chat-id (:chat-id chat-ctx))]
    (if-let [conn (:db-conn chat-ctx)]
      (schema/create-message-entity! conn opts)
      (schema/create-message-entity opts))))

(defn- append! [chat-ctx visible fresh]
  (swap! (selected chat-ctx :messages-signal) into visible)
  ;; Room contexts delegate durability to the bus. Private chats retry the
  ;; same entities together, without generating new IDs on a lost ack.
  (when-let [conn (:db-conn chat-ctx)]
    (when (and (seq fresh) (not (false? (:durable? chat-ctx))))
      (persist/private-messages! conn fresh))))

(defn- append-event!
  "Co-publish private messages with their evidence. On failure keep the
   original independent policies for evidence and message delivery. A room
   fold leaves message publication to the bus."
  [chat-ctx make-messages evidence submit!]
  (let [conn (:db-conn chat-ctx)
        messages (try
                   (mapv #(message-entity chat-ctx %) (make-messages))
                   (catch Throwable t
                     ;; A serialization error cannot erase usage or leave
                     ;; a completed tool marked as running.
                     (when evidence (submit! conn evidence))
                     (throw t)))
        durable? (and conn (not (false? (:durable? chat-ctx))))
        combined? (and durable? evidence (seq messages)
                       (persist/try-with-messages! conn evidence messages))]
    (when (and evidence (not combined?)) (submit! conn evidence))
    (when (seq messages)
      (append! chat-ctx messages (when-not combined? messages)))))

(defn record-answer!
  "Record one model response and the messages it produced. Only a settled
   response can count usage before writing it: no wallet debit remains."
  [chat-ctx model response make-messages]
  (let [parts (answer-parts! chat-ctx model response)
        paid? (:usage-settled response)
        tx (when (and paid? (:db-conn chat-ctx) (not (false? (:durable? chat-ctx))))
             (:tx (acct/prepare-usages (:chat-id chat-ctx) (map second parts))))]
    (append-event! chat-ctx
                   #(make-messages (if tx
                                     (count-parts! chat-ctx parts true)
                                     (account-parts! chat-ctx parts paid?)))
                   tx #(dh/transact %1 [%2]))))

(defn add-tool-results!
  "Publish a complete result group with the last call's completion, if any."
  [chat-ctx messages completion submit!]
  (append-event! chat-ctx (constantly messages) completion submit!))

(defn add-initial-messages!
  "Start a private exchange in one signal update and one transaction.
   Earlier messages of a follow-up are visible to the model but belong to
   the previous Run. Only the new instructions and task are persisted."
  [chat-ctx system before user]
  (let [system (message-entity chat-ctx system)
        user (message-entity chat-ctx user)
        fresh [system user]]
    (append! chat-ctx (if (seq before) (conj (into [system] before) user) fresh) fresh)))

(defn add-message!
  "Add a message to the chat.

   :tokens is message metadata, not a billable usage event. Account actual
   provider usage separately with account-tokens!, including model pricing.

   Args:
     chat-ctx - ChatContext
     message - Map with :role, :content, :tokens, etc."
  [chat-ctx message]
  (let [entity (message-entity chat-ctx message)
        fresh [entity]]
    (append! chat-ctx fresh fresh)
    entity))

(defn add-system-note!
  "Inject a system note the agent reads on its NEXT turn — the single seam for
   out-of-band, model-directed feedback: budget alerts, embedder reply notes,
   and correction nudges (code-in-prose, repeated-tool-call), with a
   language-drift guard to come. It is an `:system` message; naming it gives
   these one home and one place to evolve (dedup, or a queue drained at turn
   start). `:important?` marks it protected from compaction pruning."
  [chat-ctx content & {:keys [important?]}]
  (add-message! chat-ctx (cond-> {:role :system :content content}
                           important? (assoc :important? true))))

(defn replace-messages!
  "Replace all messages in the chat context.
   For restoring a complete history. Use compare-and-set-messages! for edits.

   Args:
     chat-ctx - ChatContext
     new-messages - Complete replacement message vector"
  [chat-ctx new-messages]
  (reset! (selected chat-ctx :messages-signal) (vec new-messages)))

(defn compare-and-set-messages!
  "Commit an edit only if the selected history is still the snapshot read."
  [chat-ctx snapshot edited]
  (compare-and-set! (selected chat-ctx :messages-signal) snapshot edited))

(defn set-status!
  "Set chat status.

   Args:
     chat-ctx - ChatContext
     status - :active :paused :completed :cancelled :budget-exceeded"
  [chat-ctx status]
  (reset! (selected chat-ctx :status-signal) status)

  ;; Persist status change
  (when-let [conn (:db-conn chat-ctx)]
    (dh/transact conn [{:db/id [:chat/id (:chat-id chat-ctx)]
                        :chat/status status
                        :chat/updated-at (java.util.Date.)}])))

;; ============================================================================
;; Budget Checking
;; ============================================================================

(defn budget-remaining
  "Get remaining budget for chat in microdollars."
  [chat-ctx]
  (let [{:keys [total used]} (get-budget chat-ctx)]
    (- total used)))

(defn budget-remaining-dollars
  "Get remaining budget for chat in dollars (for display)."
  [chat-ctx]
  (/ (budget-remaining chat-ctx) (double acct/MICRODOLLARS-PER-DOLLAR)))

(defn budget-exceeded?
  "Check if budget is exceeded."
  [chat-ctx]
  (<= (budget-remaining chat-ctx) 0))

(defn format-budget-status
  "Format budget status for display."
  [chat-ctx]
  (let [{:keys [total used]} (get-budget chat-ctx)
        status (acct/budget-status total used)]
    (acct/format-budget status)))

(defn check-budget!
  "Check budget and update status if exceeded.
   Returns true if budget is OK, false if exceeded."
  [chat-ctx]
  (if (budget-exceeded? chat-ctx)
    (do
      (set-status! chat-ctx :budget-exceeded)
      false)
    true))

;; ============================================================================
;; Chat Context Creation
;; ============================================================================

(defn create-chat-context
  "Create a new root chat context.

   Args:
     opts - Map with:
       :title - Chat title
       :budget-dollars - Budget in dollars (default $1.00)
       :budget - Legacy: budget in microdollars
       :db-conn - Datahike connection to use (the room path passes the room's
                  own store); without it a local DB is created
       :db-path - Path for that local DB (default in-memory)
       :with-sci? - Register a fresh SCI interpreter in the world (default true)
       :sci-component - Instead, the registry key of an interpreter the world
                        already holds (a Run in a workspace: the actor's
                        session, copied at the Run world's birth)

   There is no shared chat DB to fall back to: without :db-conn the chat-ctx
   gets a database of its own.

   `:execution-context` (required) is the world the chat's signals live
   in: the room's, so the room (not the chat-ctx) is the unit of work
   isolation: when a room is forked via
   `d/fork-room :isolation :ctx`, yggdrasil's registered systems
   (Geschichte workspace, Datahike branches) live on the fork's ctx. The
   ChatContext retains its interpreter's registry key; callers resolve the
   interpreter of a world through `sci-context-in`."
  [{:keys [chat-id title budget-dollars budget db-path with-sci?
           db-conn execution-context sci-component]
    :or {budget-dollars 1.0
         with-sci? true}}]
  (let [chat-id (or chat-id (random-uuid))

        ;; Convert budget to microdollars (numéraire)
        budget-microdollars (or budget
                                (long (* budget-dollars acct/MICRODOLLARS-PER-DOLLAR)))

        spindel-ctx (or execution-context
                        (throw (ex-info "A chat context needs its world (:execution-context)"
                                        {:type ::world-required})))

        ;; Datahike connection — priority: explicit :db-conn > a local ephemeral DB.
        ;; RF5 S4.3: there is no shared chat-db to auto-resolve. The room path passes
        ;; :db-conn = the room's OWN per-room store (where the cost ledger lives);
        ;; room-less callers (sidecar/tests) get the local DB below.
        db-conn (cond
                  db-conn
                  ;; Use explicitly provided connection (e.g. per-room DB)
                  (do
                    (log/debug :chat-ctx/explicit-db-conn "Using explicitly provided Datahike connection")
                    (schema/ensure-full-schema! db-conn)
                    db-conn)

                  :else
                  ;; Create local connection. Konserve requires :id on
                  ;; every store config — derive it from chat-id for
                  ;; both backends so the file path/memory pool is
                  ;; stable across rebuilds.
                  (let [db-cfg (if db-path
                                 {:store {:backend :file :path db-path :id chat-id}}
                                 {:store {:backend :memory :id chat-id}})]
                    (schema/create-chat-db! db-cfg)))

        ;; Check whether the chat row already exists (true after a
        ;; restart when an upstream caller passes a deterministic
        ;; chat-id). Drives both budget restoration and skipping the
        ;; idempotent re-transact below.
        existing-chat (try
                        (dh/q '[:find (pull ?c [:chat/budget-total]) .
                                :in $ ?cid
                                :where [?c :chat/id ?cid]]
                              @db-conn chat-id)
                        (catch Exception _ nil))

        ;; Reconstruct used + per-type usage from the LEDGER SUM — the
        ;; ledger is the source of truth; :chat/budget-used is a derived
        ;; rollup (record-usage! keeps it in sync in the same transact,
        ;; but the sum is the authoritative restore).
        [restored-used restored-by-type]
        (if existing-chat
          (try
            (let [cost-q (dh/q '[:find (sum ?c) .
                                 :in $ ?cid
                                 :where
                                 [?l :ledger/context ?ctx]
                                 [?ctx :chat/id ?cid]
                                 [?l :ledger/cost-microdollars ?c]]
                               @db-conn chat-id)
                  by-type (dh/q '[:find ?rsrc (sum ?amt)
                                  :in $ ?cid
                                  :where
                                  [?l :ledger/context ?ctx]
                                  [?ctx :chat/id ?cid]
                                  [?l :ledger/resource ?rsrc]
                                  [?l :ledger/amount ?amt]]
                                @db-conn chat-id)]
              [(or cost-q 0)
               (into {} (map (fn [[t amt]] [t amt])) by-type)])
            (catch Exception _ [0 {}]))
          [0 {}])

        initial-budget
        (if existing-chat
          {:total (or (:chat/budget-total existing-chat) budget-microdollars)
           :used  restored-used
           :by-type restored-by-type
           :crossed-thresholds #{}}
          {:total budget-microdollars
           :used 0
           :by-type {}
           :crossed-thresholds #{}})

        ;; Signals of the owning world.
        [messages-signal budget-signal status-signal]
        [(spindel/signal spindel-ctx [])
         (spindel/signal spindel-ctx initial-budget)
         (spindel/signal spindel-ctx :active)]

        ;; Create chat entity in datahike — only when fresh; on restore
        ;; we don't want :chat/budget-total / :chat/budget-used clobbered.
        _ (when-not existing-chat
            (dh/transact db-conn
                         [(schema/create-chat-entity
                           {:id chat-id
                            :title (or title "Untitled Chat")
                            :budget budget-microdollars})]))

        ;; Allocate the process-local interpreter only after every fallible
        ;; durable/signal initialization step. Once registered, no operation
        ;; below can strand the component without returning its ChatContext.
        sci-component (cond
                        sci-component
                        (if (sandbox/sci-context-in spindel-ctx sci-component)
                          sci-component
                          (throw (ex-info "The world holds no interpreter of this key"
                                          {:type ::no-interpreter})))
                        with-sci? (sandbox/register-interpreter! spindel-ctx))]

    (->ChatContext
     chat-id
     (or title "Untitled Chat")
     spindel-ctx
     messages-signal
     budget-signal
     status-signal
     db-conn
     sci-component)))

;; ============================================================================
;; Chat Lifecycle
;; ============================================================================

(defn release-sci-in!
  "Release `chat-ctx`'s SCI realization from one execution world.

   This is idempotent and does not close the chat's durable connection. Forked
   room caches use it when a child world is discarded."
  [chat-ctx execution-context]
  (do
    (if (contains? chat-ctx :extension-owners)
      (doseq [{owner-context :execution-context :as owner}
              (reverse (:extension-owners chat-ctx))
              :when (identical? execution-context owner-context)]
        (release-extension-owner! owner))
      (when-let [ids (seq (:sandbox-extensions chat-ctx))]
        (extensions/release! (sci-context-in chat-ctx execution-context) ids)))
    (sandbox/release-agent-resources! execution-context (:capability-id chat-ctx))
  ;; A failed resource callback must retain the selected heap, together with
  ;; its exact extension chain, in the caller's existing cleanup lease.
    (sandbox/release-interpreter! execution-context (:sci-component chat-ctx))))

(defn close-chat!
  "Close chat and release resources."
  [chat-ctx]
  (do
    (release-sci-in! chat-ctx (:spindel-ctx chat-ctx))
    ;; Close datahike connection
    (when-let [conn (:db-conn chat-ctx)]
      (dh/release conn)))

  :closed)

(defn load-messages
  "Load persisted messages for `chat-id` from datahike, ordered by
   creation time. Break ties by transaction, with the system prompt first
   within the opening pair. Returns a vector of entity maps in the same
   shape `add-message!` writes — empty vector if the chat row is
   absent or the connection is nil.

   Used to re-hydrate a freshly-created ChatContext from durable state
   after a daemon restart."
  [db-conn chat-id]
  (if (nil? db-conn)
    []
    (try
      (let [db @db-conn
            results (dh/q '[:find ?m ?tx
                            :in $ ?cid
                            :where
                            [?c :chat/id ?cid]
                            [?m :message/chat ?c]
                            [?m :message/created-at _ ?tx]]
                          db chat-id)]
        (->> results
             (map (fn [[eid tx]] [(dh/pull db '[*] eid) tx]))
             (sort-by (fn [[msg tx]]
                        [(:message/created-at msg) tx
                         (if (= :system (:message/role msg)) 0 1) (:db/id msg)]))
             (mapv first)))
      (catch Exception e
        (log/warn :chat-ctx/load-messages-error "Failed to load persisted messages" {:chat-id chat-id :error (.getMessage e)})
        []))))

(comment
  ;; Example usage:

  ;; Create a root chat with $1.00 budget
  (def chat (create-chat-context
             {:title "Implement JWT Auth"
              :budget-dollars 1.0}))

  ;; Check initial state
  (get-messages chat)  ; => []
  (get-budget chat)    ; => {:total 1000000 :used 0 :by-type {} :crossed-thresholds #{}}
  (get-status chat)    ; => :active

  ;; Check budget in dollars
  (budget-remaining-dollars chat)  ; => 1.0
  (format-budget-status chat)      ; => "Budget Status:\n  Total: $1.0000\n..."

  ;; Account token usage with cost tracking
  (account-usage! chat :input-tokens 1000
                  :model "claude-sonnet-4-5")
  ;; => {:cost-microdollars 3000}  ; $0.003

  ;; Add a user message
  (add-message! chat
                {:role :user
                 :content "Please implement JWT authentication."
                 :tokens 10})

  ;; Check budget
  (get-budget chat)             ; => {:total 1000000 :used 3000 :by-type {...}}
  (budget-remaining-dollars chat)  ; => 0.997

  ;; Bounded child work is a Run in a canonical world. Observe its result
  ;; through dvergr.agent instead of creating a second ChatContext hierarchy.

  ;; Cleanup
  (close-chat! chat))
