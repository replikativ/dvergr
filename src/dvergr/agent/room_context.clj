(ns dvergr.agent.room-context
  "Per-[room, agent] working ChatContext (design \"D\").

   Instead of rebuilding a fresh chat-ctx every execution, each (room, agent)
   pair gets one long-lived provider working context. The shared Room log stays
   the durable source of facts; explicit attention decisions project which of
   those facts enter this participant's model input.

   ## Consistency model

   - The active discourse interpreter is the sole live admission point. There
     is deliberately no eager bus fold: observing a Room fact must not make an
     `:ignore` or `:remember` decision indistinguishable from `:include`.
   - Attention decisions are typed durable Room activity facts. On recovery,
     Run triggers, the agent's own outputs, and explicit `:include` decisions
     rebuild provider input; `:remember` remains Room awareness without being
     sent to the model.
   - Dedup is by message `:id` through a synchronized set, so a trigger already
     present in the seed and its live admission cannot appear twice."
  (:require [dvergr.sandbox.interpreters :as interpreters]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.actors :as actors]
            [sci.core :as sci]
            [dvergr.discourse :as d]
            [dvergr.agent.run :as run]
            [dvergr.agent.turn :as turn]
            [dvergr.chat.context :as chat-ctx]
            [dvergr.chat.schema :as schema]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.room.registry :as rreg]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.room.store :as rstore]
            [dvergr.sandbox.extensions :as extensions]
            [dvergr.chat.accounting :as acct]
            [dvergr.system.db :as sdb]
            [dvergr.system.rooms :as srooms]
            [replikativ.logging :as log]
            [dvergr.sandbox.ns.data :as ns-data]))

;; [room-id agent-id] → {:chat-ctx ChatContext :seen java.util.Set
;;                       :execution-ctx ExecutionContext :sandbox-opts map}
(defonce ^:private room-agent-ctxs (atom {}))

(defn working-context?
  "Whether `agent-id` has an SCI working context in `room`: an SCI
   participant, which a `:ctx` fork projects (`fork-ctx!`) into the
   interpreter forked for it at the fork's birth (`fork-plan`, copied by
   `discourse/ctx-fork-room!`)."
  [room agent-id]
  (contains? @room-agent-ctxs [(:id room) agent-id]))

(defn fork-plan
  "The interpreter plan of a managed fork of `parent-room` (port step 6d
   slice 1), taken under the parent's room lock: `mode` `:copy` pins each
   working context's heap (its lineage key and exact revision) for an
   `sci/fork` in the copy item and passes opted-in shares; `:share-only`
   passes shares only (a conversational fork without participant cloning);
   `:empty` passes nothing (Run and attempt worlds: an SCI boundary with no
   ancestor entries); `{:copy #{key …}}` pins exactly those interpreters of
   the parent world and passes nothing else (a Run in a workspace: the
   actor's session, `dvergr.agent.workspace`), refusing a key the parent
   has no heap of."
  [parent-room mode]
  (let [w (:ctx parent-room)]
    (cond
      (= :empty mode) {:pins [] :shares []}
      (map? mode)
      {:pins (vec (for [key (sort-by str (:copy mode))]
                    [key (or (interpreters/entry-rev key w)
                             (throw (ex-info "The world has no interpreter of this key to copy"
                                             {:type ::no-interpreter-to-copy :room-id (:id parent-room)})))]))
       :shares []}
      :else
      {:pins (if (= :copy mode)
               (vec (for [[[room-id _] {:keys [chat-ctx]}] @room-agent-ctxs
                          :when (= room-id (:id parent-room))
                          :let [key (:sci-component chat-ctx)
                                rev (when key (interpreters/entry-rev key w))]
                          :when rev]
                      [key rev]))
               [])
       :shares (interpreters/share-plan w)})))

(defn room-system-id
  "The system-db room UUID for `room`, or — for a FORK — its nearest provisioned
   ancestor's. A fork isn't a system-db room; it shares its parent's yggdrasil
   systems (branched under the fork ctx), so the parent's UUID is what the system
   resolvers (`room-kb-conn` / `room-kbs` / `room-msgs`) key on, and `ygg/system`
   under the fork's bound ctx then hands back the BRANCHED conn. Walks `:parent-id`
   up the fork chain (bounded)."
  [room]
  (loop [r room, guard 0]
    (when (and r (< guard 8))
      (or (some-> (sdb/room-by-slug (:slug r)) :room/id)
          (recur (some-> (:parent-id r) rreg/lookup) (inc guard))))))

(defn stable-chat-id
  "Deterministic chat-id for a (room, agent) pair, so the same conversation
   reuses one chat row across turns and restarts (budget restore + coherent
   writes) instead of a throwaway uuid each turn."
  [room-id agent-id]
  (java.util.UUID/nameUUIDFromBytes
   (.getBytes (str "dvergr-room-ctx|" room-id "|" agent-id))))

(defn- conversational?
  "True for a message that belongs in an agent's working conversation —
   excludes tool-activity play-by-play and stray system notes."
  [m]
  (let [meta (:metadata m)]
    (and (string? (:content m)) (not= "" (:content m))
         (not= :_activity (:to m))
         (not (#{:tool :system} (or (:role m) (:role meta))))
         (not (= :activity (:kind meta))))))

(defn- append-signal-only!
  "Append a message to a chat-ctx's messages-signal WITHOUT writing datahike.
   Inbound conversational messages are already durable in the room store (the
   bus persistence listener wrote them); re-transacting them under the chat-id
   would be a redundant second write — and on the engine thread. So the seed +
   fold update only the in-memory projection; the room store stays the sole
   durable record of the conversation (consistency contract point 1)."
  [chat-ctx msg]
  (let [entity (schema/create-message-entity (assoc msg :chat-id (:chat-id chat-ctx)))]
    (spindel/with-world (:spindel-ctx chat-ctx)
      (swap! (:messages-signal chat-ctx) conj entity))))

(defn- with-system-prompt!
  "`chat-ctx`, opening with `prompt` when it has no system message: a
   context rebuilt by a caller without one (a code schedule) is seeded on the
   agent's next turn."
  [chat-ctx prompt]
  (when (and prompt
             (not-any? #(= :system (:message/role %)) (chat-ctx/get-messages chat-ctx)))
    (let [entity (schema/create-message-entity {:role :system :content prompt
                                                :chat-id (:chat-id chat-ctx)})]
      (chat-ctx/replace-messages! chat-ctx (into [entity] (chat-ctx/get-messages chat-ctx)))))
  chat-ctx)

(defn- fmt-clock
  "Epoch-millis or Date → \"HH:mm\", or nil."
  [ts]
  (when ts
    (try (.format (java.text.SimpleDateFormat. "HH:mm")
                  (if (instance? java.util.Date ts) ts (java.util.Date. (long ts))))
         (catch Throwable _ nil))))

(defn display-name
  "Display label for actor `from` in `room` — the actor's `:name`, else the id."
  [room from]
  (or (try (some-> (actors/lookup (sdb/get-conn) from) :name)
           (catch Throwable _ nil))
      (some-> from name)))

(defn- append-inbound-to!
  [chat-ctx seen msg-id role content author ts reasoning]
  (when (.add ^java.util.Set seen msg-id)
    (let [decorated (if (and author (not= :system role))
                      (str "[" author (when-let [t (fmt-clock ts)] (str " · " t)) "] " content)
                      content)]
      (append-signal-only! chat-ctx (cond-> {:role role :content decorated}
                                      (seq reasoning) (assoc :reasoning reasoning))))
    true))

(defn append-inbound!
  "Append one inbound conversational message to the (room, agent) ctx's signal.

   `room-or-id` should be the Room for lifecycle-safe admission during first
   hydration; the id form remains for callers that target an already-published
   cache entry.

   EXACTLY ONCE (deduped by `msg-id` via the entry's synchronized set). Used by
   the attention interpreter. Signal-only (the room store already holds it
   durably). Returns true if appended.

   `author` is the sender's display label (nil for the agent's own messages); when
   present the content is prefixed `[author · HH:mm]` so the agent knows WHO spoke
   and WHEN — essential in multi-party rooms where roles alone are ambiguous."
  ([room-or-id agent-id msg-id role content author ts]
   (append-inbound! room-or-id agent-id msg-id role content author ts nil))
  ([room-or-id agent-id msg-id role content author ts reasoning]
   (let [room? (map? room-or-id)
         room-id (if room? (:id room-or-id) room-or-id)
         k [room-id agent-id]
         room-meta (or (when room? (:meta room-or-id))
                       (:room-meta (get @room-agent-ctxs k)))]
     (when room-meta
       ;; Admission may race first hydration. Sharing the lifecycle fence makes
       ;; the append wait for the fully seeded cache publication instead of
       ;; observing an absent/partial entry and dropping a durable attention fact.
       (locking room-meta
         (spindel/with-world (if room?
                               (:ctx room-or-id)
                               (spindel/current-world))
           (when (or (not room?) (rreg/admitted-incarnation? room-or-id))
             (when-let [{:keys [chat-ctx seen]} (get @room-agent-ctxs k)]
               ;; `reasoning` (the agent's OWN prior <think> trace) rides along so
               ;; reasoning models keep it across a rehydrate — see create-message-entity
               ;; (:reasoning → :message/reasoning) + messages->api-format.
               (append-inbound-to! chat-ctx seen msg-id role content author ts reasoning)))))))))

(defn raise-budget!
  "Set the live budget :total on every cached agent ctx of `room-id` to
   `dollars`. The embedder calls this when its room-budget setting
   changes. An agent whose turn ended on its budget
   (`dvergr.agent.process/budget-exhausted!`) is not resumed by it: the
   next message starts a turn under the new total. Returns the number of
   ctxs updated."
  [room-id dollars]
  (let [micro (long (* (double dollars)
                       acct/MICRODOLLARS-PER-DOLLAR))]
    (reduce (fn [n [[rid _] {:keys [chat-ctx]}]]
              (if (and (= rid room-id) chat-ctx)
                (do (spindel/with-world (:spindel-ctx chat-ctx)
                      (swap! (:budget-signal chat-ctx) assoc :total micro))
                    (inc n))
                n))
            0
            @room-agent-ctxs)))

(defn- addressed-to?
  "True when message `m` is from or to `agent-id`, a broadcast (`:to nil`
   without recipients) or a multicast naming it."
  [agent-id m]
  (or (= agent-id (:from m))
      (= agent-id (:to m))
      (and (nil? (:to m))
           (let [recipients (get-in m [:metadata :dvergr/recipients])]
             (or (empty? recipients) (contains? (set recipients) agent-id))))))

(defn- hydration-messages!
  "Complete all fallible durable hydration before allocating live signals.

   The context holds the agent's own messages, its Run triggers and the
   messages an attention decision included. A room whose store records no
   attention keeps the messages addressed to the agent (`addressed-to?`).
   Neither admits a message addressed to another participant, such as
   another Run's `:_runs` trigger.

   An agent with Runs in the room but no attention fact predates attention
   support: it gets a one-time baseline, an include admission for each
   message in the window addressed to it. The baseline writes are
   deterministic and idempotent, so an interrupted attempt can retry. The
   returned messages are pure data ready to project into a newly constructed
   ChatContext without further store access."
  [room agent-id limit]
  (let [messages (d/messages room {:limit (or limit 100)})
        attention-store? (satisfies? rstore/PAttentionStore (:store room))
        conversation-id (d/conversation-id room)
        list-facts #(rstore/-list-attention (:store room) conversation-id
                                            {:participant agent-id :limit 1000})
        agent-runs (run/runs room {:actor agent-id :limit 1000})
        trigger-ids (into #{} (map :run/trigger) agent-runs)
        prior-facts (when attention-store? (list-facts))
        baseline-message-id
        (rstore/attention-id conversation-id agent-id nil nil
                             :legacy-baseline-message)
        baseline-marker-id
        (rstore/attention-id conversation-id agent-id baseline-message-id
                             nil :legacy-baseline-complete)
        ;; Upgrade cutover: a room from before attention support already has
        ;; this agent's Runs but no participant projection. Admit what was
        ;; addressed to the agent before any new policy decision can make the
        ;; projection non-empty.
        ;; Only baseline facts so far: an interrupted cutover completes.
        pre-attention? (and (seq agent-runs)
                            (every? #(= :migration/provider-baseline (:attention/reason %)) prior-facts)
                            (not-any? #(= baseline-marker-id (:attention/id %)) prior-facts))
        _ (when (and attention-store? pre-attention?)
            (doseq [m messages :when (and (conversational? m) (addressed-to? agent-id m))]
              (let [decision-id
                    (rstore/attention-id conversation-id agent-id (:id m) nil
                                         :legacy-baseline-decision)
                    common {:attention/participant agent-id
                            :attention/message-id (:id m)
                            :attention/memory :include
                            :attention/activation :none
                            :attention/control :continue
                            :attention/at :now
                            :attention/priority 0.0
                            :attention/reason :migration/provider-baseline
                            :attention/created-at
                            (java.util.Date. (long (or (:ts m)
                                                       (System/currentTimeMillis))))}]
                (rstore/-store-attention!
                 (:store room) conversation-id
                 (assoc common
                        :attention/id decision-id
                        :attention/status :ready))
                (rstore/-store-attention!
                 (:store room) conversation-id
                 (assoc common
                        :attention/id
                        (rstore/attention-id conversation-id agent-id (:id m) nil
                                             :legacy-baseline-applied)
                        :attention/decision-id decision-id
                        :attention/status :applied))))
            ;; Written last. If any prior write fails, the next hydration
            ;; retries every deterministic pair and completes the cutover.
            (rstore/-store-attention!
             (:store room) conversation-id
             {:attention/id baseline-marker-id
              :attention/participant agent-id
              :attention/message-id baseline-message-id
              :attention/status :baseline-complete
              :attention/reason :migration/provider-baseline
              :attention/created-at (java.util.Date.)}))
        attention-facts (if attention-store? (list-facts) [])
        ;; Admission is monotone: once a fact entered provider context (most
        ;; notably when queued work becomes a Run trigger), a later observation
        ;; cannot silently erase it. Deliberate forgetting is compaction policy.
        included-message-ids
        (into #{}
              (keep #(when (and (= :applied (:attention/status %))
                                (= :include (:attention/memory %)))
                       (:attention/message-id %)))
              attention-facts)]
    (into []
          (filter #(and (conversational? %)
                        (or (= agent-id (:from %))
                            (contains? included-message-ids (:id %))
                            (contains? trigger-ids (:id %))
                            (and (not attention-store?) (addressed-to? agent-id %)))))
          messages)))

(defn- retain-entry-cleanup! [room key entry cleanups release!]
  ;; Called under the Room monitor: retain the exact entry before detachment.
  (let [lease (preparation/retain-room-cleanup! room {key entry} release! (second key))]
    (swap! cleanups conj lease)
    lease))

(defn- release-entry! [{:keys [chat-ctx chat-ctx-ref execution-ctx]}]
  (when-let [cctx (or chat-ctx (some-> chat-ctx-ref deref))]
    (chat-ctx/release-sci-in! cctx (or execution-ctx (:spindel-ctx cctx)))))

(defn- drop-entry! [room agent-id cleanups]
  (let [key [(:id room) agent-id]]
    (when-let [entry (get @room-agent-ctxs key)]
      (retain-entry-cleanup! room key entry cleanups release-entry!)
      (swap! room-agent-ctxs dissoc key))))

(defn- with-extensions!
  "The cached working context of `k` for an agent naming the extensions
   `sandbox`, or nil when it must be rebuilt. A caller that names none (nil)
   takes the context as it is. More extensions are installed into it; fewer
   drop it, since an interpreter cannot give back what its code may already
   hold. Under the Room monitor."
  [room [_ agent-id :as k] {:keys [chat-ctx sandbox-opts execution-ctx] :as entry} sandbox cleanups]
  (when (false? (:projection-ready? entry))
    (throw (ex-info "Interpreter projection construction has not completed"
                    {:type ::incomplete-projection :room-id (:id room) :agent-id agent-id})))
  (let [have (set (:sandbox-extensions chat-ctx))
        want (set sandbox)]
    (cond
      (or (nil? sandbox) (= have want)) chat-ctx

      (every? want have)
      (let [cctx (assoc chat-ctx :sandbox-extensions want)
            plan (extensions/snapshot (remove have want))
            owner (chat-ctx/extension-owner execution-ctx
                                            (chat-ctx/sci-context-in cctx execution-ctx) plan)]
        ;; recorded before installing, so dropping the entry releases a
        ;; partial installation too (releasing what never installed is a
        ;; no-op)
        (swap! room-agent-ctxs assoc k
               (assoc entry :chat-ctx (update cctx :extension-owners (fnil conj [])
                                              owner)
                      :sandbox-opts (assoc sandbox-opts :sandbox-extensions want)))
        (try
          (chat-ctx/install-extension-owner! owner)
          (:chat-ctx (get @room-agent-ctxs k))
          (catch Throwable error
            (try (drop-entry! room agent-id cleanups)
                 (catch Throwable cleanup-error
                   (.addSuppressed error cleanup-error)))
            (throw error))))

      :else (do (drop-entry! room agent-id cleanups) nil))))

(defn- current-entry!
  "A cached interpreter belongs to its exact Room monitor and execution world.
   Never release a stale owner on behalf of a replacement incarnation."
  [room agent-id]
  (when-let [entry (get @room-agent-ctxs [(:id room) agent-id])]
    (when-not (and (identical? (:meta room) (:room-meta entry))
                   (identical? (:ctx room) (:execution-ctx entry)))
      (throw (ex-info "Cached context belongs to another Room incarnation; explicit old-owner cleanup is required"
                      {:type ::stale-context-owner :room-id (:id room) :agent-id agent-id})))
    entry))

(defn stage-ctx!
  "Construct an unpublished provider working context on an owned native worker.

   `lease` fences snapshots while construction allocates world components.
   `own-cleanup!` registers physical post-worker cleanup with that owner. The
   returned stage is usable only after `publish-staged!` accepts its exact
   captured cache entry. An unchanged sandbox reuses the existing interpreter."
  [room agent-id {:keys [system-prompt budget-dollars limit sandbox]} lease own-cleanup!]
  (spindel/with-world (:ctx room)
    (let [k [(:id room) agent-id]
          previous (preparation/with-current! lease #(current-entry! room agent-id))
          have (set (get-in previous [:chat-ctx :sandbox-extensions]))
          want (if (nil? sandbox) have (set sandbox))]
      (cond
        (and previous (= have want))
        {:key k :previous previous :entry previous :system-prompt system-prompt}

        (and previous (every? want have))
        (let [old-cctx (:chat-ctx previous)
              old-interpreter (chat-ctx/sci-context-in old-cctx (:ctx room))
              added (set (remove have want))
              plan (extensions/snapshot added)
              interpreter (sci/fork old-interpreter)
              owner (chat-ctx/extension-owner (:ctx room) interpreter plan)
              published? (atom false)
              cctx (-> old-cctx
                       (assoc :sandbox-extensions want)
                       (update :extension-owners (fnil conj []) owner))]
          (own-cleanup!
           (fn []
             (when-not @published?
               (chat-ctx/release-extension-owner! owner))))
          (chat-ctx/install-extension-owner! owner)
          {:key k :previous previous :entry (-> previous
                                                (assoc :chat-ctx cctx)
                                                (assoc-in [:sandbox-opts :sandbox-extensions] want))
           :system-prompt system-prompt :published? published?
           :expected-interpreter old-interpreter :interpreter interpreter})

        :else
        (let [room-id (:id room)
              room-uuid (room-system-id room)
              opts {:execution-ctx (:ctx room)
                    :chat-id (stable-chat-id room-id agent-id)
                    :title (str (name agent-id) "-" (name room-id))
                    :agent-id agent-id :budget-dollars budget-dollars
                    :db-conn (some-> room :store :conn)
                    :kb-conn (some->> room-uuid (srooms/room-kb-conn (:ctx room)))
                    :room-id room-uuid :room-runtime-id room-id
                    :room-incarnation (:incarnation room)
                    :allowed-domains (some-> (actors/lookup (sdb/get-conn) agent-id)
                                             :config :allowed-domains)
                    :durable? false :sandbox-extensions want}
              messages (hydration-messages! room agent-id limit)
              owned (atom nil)
              published? (atom false)]
          ;; Install cleanup before acquisition, including cancellation during
          ;; construction, including a partially bound context handed over by
          ;; turn/new-working-ctx before namespace installation begins.
          (own-cleanup!
           (fn []
             (if @published?
               (when-let [old-cctx (:chat-ctx previous)]
                 (chat-ctx/release-sci-in! old-cctx (:ctx room)))
               (when-let [cctx @owned]
                 (chat-ctx/release-sci-in! cctx (:ctx room))))))
          (let [cctx (turn/new-working-ctx (assoc opts :trace-conn (run-traces/ensure-connection! room (:chat-id opts))
                                                  :own-cleanup! (fn [cctx] (reset! owned cctx) true)))
                seen (java.util.Collections/synchronizedSet (java.util.HashSet.))]
            (when system-prompt
              (append-signal-only! cctx {:role :system :content system-prompt}))
            (doseq [m messages]
              (append-inbound-to! cctx seen (:id m)
                                  (or (:role m) (if (= agent-id (:from m)) :assistant :user))
                                  (:content m)
                                  (when-not (or (= agent-id (:from m)) (get-in m [:metadata :plain?]))
                                    (display-name room (:from m)))
                                  (:ts m)
                                  (when (= agent-id (:from m)) (:reasoning m))))
            {:key k :previous previous :published? published?
             :entry {:chat-ctx cctx :seen seen :execution-ctx (:ctx room)
                     :room-meta (:meta room)
                     :sandbox-opts (assoc opts :capability-id (:capability-id cctx))}}))))))

(defn publish-staged!
  "Short publication only; caller must hold its current preparation lease."
  [{:keys [key previous entry published? system-prompt expected-interpreter interpreter]}]
  (when-not (identical? previous (get @room-agent-ctxs key))
    (throw (ex-info "Working context changed during preparation"
                    {:type ::stale-context-preparation})))
  (when expected-interpreter
    ;; a staged fork of the interpreter (`stage-ctx!` added extensions)
    ;; replaces the registered one; the old one retires
    (interpreters/replace! expected-interpreter interpreter (:execution-ctx entry))
    ;; its background inference jobs move with it (cancelled on its release)
    (ns-data/adopt-foerster-session! expected-interpreter interpreter))
  (when published? (reset! published? true))
  (swap! room-agent-ctxs assoc key entry)
  (when system-prompt
    (with-system-prompt! (:chat-ctx entry) system-prompt))
  (:chat-ctx entry))

(defn- ensure-ctx-locked!
  "Get-or-create the long-lived working chat-ctx for `agent-id` in `room`.

   On first call, create the ctx with a stable chat-id and seed its durable
   attention projection from the Room store. Subsequent calls return the
   cached ctx; live facts enter only through explicit interpreter admission.
   `:sandbox` names the agent's sandbox extensions (`dvergr.sandbox.extensions`);
   a cached context built with others is extended or, for fewer, rebuilt.
   `:sandbox :participant` takes them from the agent's Participant in the
   room, read under the room monitor (none declared names none); for an
   agent that is not one, the context is taken as it is."
  [room agent-id {:keys [system-prompt budget-dollars limit sandbox]} cleanups]
  (let [room-id (:id room)
        k       [room-id agent-id]]
    ;; Room forking and unregister hold the same monitor. Cache reads belong
    ;; inside it too: a returned handle must remain live through this boundary.
    (d/with-room-lock room
      (spindel/with-world (:ctx room)
        (let [sandbox (if (= :participant sandbox)
                        ;; read here, not by the caller: a declaration read
                        ;; before waiting for the monitor may be stale
                        (when-let [p (get @(:participants room) agent-id)]
                          (or (:sandbox p) #{}))
                        sandbox)
              _ (when-not (rreg/admitted-incarnation? room)
                  (throw (ex-info "Working context requested for a closed Room incarnation"
                                  {:type ::closed-room
                                   :room-id room-id
                                   :room/incarnation (:incarnation room)})))
              _ (preparation/assert-agent-quiescent! room agent-id)]
          (or (when-let [entry (current-entry! room agent-id)]
                (some-> (with-extensions! room k entry sandbox cleanups)
                        (with-system-prompt! system-prompt)))
              (let [;; The room's system-db UUID — the key the system resolvers
                ;; (room-kb-conn / room-kbs / room-msgs) want; distinct from the
                ;; in-memory keyword `room-id`. Threads to the sandbox so `dvergr.room`
                ;; + the guarded `d/connect`/`list-databases` resolve THIS room's
                ;; fork-aware databases.
                    room-uuid (room-system-id room)
                    sandbox-opts
                    {:execution-ctx  (:ctx room)
                     :chat-id        (stable-chat-id room-id agent-id)
                     :title          (str (name agent-id) "-" (name room-id))
                     :agent-id       agent-id
                     :budget-dollars budget-dollars
                     ;; A storeless room owns its chat ledger. Only an actual
                     ;; room database is exposed as the agent's room capability.
                     :db-conn        (some-> room :store :conn)
                        ;; The agent's sandbox reaches its room's OWN knowledge base
                        ;; (fork-aware) through `dvergr.room/*kb*` — resolved here
                        ;; under the room's bound ctx (so a fork hands the branched
                        ;; KB). nil for room-less ctxs. The sandbox must NEVER touch
                        ;; system-db for knowledge; this is how the room KB gets in.
                     :kb-conn        (some->> room-uuid (srooms/room-kb-conn (:ctx room)))
                     :room-id        room-uuid
                       ;; Room registry identity is distinct from the system-db
                       ;; UUID above. SCI's agent-programming surface needs the
                       ;; former so a hired agent can recursively hire into this
                       ;; exact live Room, including an ephemeral fork.
                     :room-runtime-id room-id
                     :room-incarnation (:incarnation room)
                        ;; Per-agent network egress scope: an actor's optional
                        ;; `:config {:allowed-domains #{"https://…"}}` restricts the
                        ;; sandbox `http` primitive (nil/empty ⇒ open).
                     :allowed-domains (some-> (actors/lookup (sdb/get-conn) agent-id)
                                              :config :allowed-domains)
                        ;; The room store (`post!`'s durable append) is the single durable
                        ;; writer for this conversation; the agent's own turn messages
                        ;; stay signal-only (no redundant datahike write). Token
                     ;; accounting still persists.
                     :durable?       false
                     ;; the agent's sandbox extensions; a fork inherits them
                     ;; with these opts (`fork-ctx!`)
                     :sandbox-extensions sandbox}
                    messages (hydration-messages! room agent-id limit)
                    published? (atom false)
                    acquired (volatile! nil)
                    acquisition {:chat-ctx-ref acquired :execution-ctx (:ctx room)}
                    ;; Reserve capacity BEFORE the constructor can allocate a
                    ;; heap. Its callback only fills this retained anchor.
                    acquisition-lease
                    (retain-entry-cleanup!
                     room k acquisition cleanups
                     (fn [entry] (when-not @published? (release-entry! entry))))
                    cctx (turn/new-working-ctx
                          (assoc sandbox-opts :trace-conn (run-traces/ensure-connection! room (:chat-id sandbox-opts))
                                 :own-cleanup!
                                 (fn [cctx] (vreset! acquired cctx) true)))
                    bound-sandbox-opts (assoc sandbox-opts
                                              :capability-id (:capability-id cctx))
                    seen (java.util.Collections/synchronizedSet (java.util.HashSet.))
                    entry {:chat-ctx cctx
                           :seen seen
                           :execution-ctx (:ctx room)
                           :room-meta (:meta room)
                           :sandbox-opts bound-sandbox-opts}]
                (try
            ;; System prompt once, then seed the conversation from the store.
            ;; Signal-only: the prompt is regenerated each session, not durable.
                  (when system-prompt
                    (append-signal-only! cctx {:role :system :content system-prompt}))
                  ;; Durable hydration above completed before signal allocation.
                  ;; Project the staged pure messages into the fresh context.
                  (doseq [m messages]
                    (append-inbound-to! cctx seen (:id m)
                                        (or (:role m) (if (= agent-id (:from m)) :assistant :user))
                                        (:content m)
                                        ;; author nil for the agent's own history
                                        ;; and for a plain message (read as sent,
                                        ;; as live admission does)
                                        (when-not (or (= agent-id (:from m)) (get-in m [:metadata :plain?]))
                                          (display-name room (:from m)))
                                        (:ts m)
                                        ;; feed back only the agent's own reasoning
                                        (when (= agent-id (:from m)) (:reasoning m))))
                  (log/debug ::created {:room room-id :agent agent-id
                                        :seeded (count (chat-ctx/get-messages cctx))})
                  ;; Publication is the commit point. Before this swap, no
                  ;; concurrent fast path can observe partially hydrated state.
                  (swap! room-agent-ctxs assoc k entry)
                  (reset! published? true)
                  (preparation/transfer-room-cleanup-entry! acquisition-lease k acquisition)
                  cctx
                  (catch Throwable error
                    ;; The retained acquisition above owns cleanup after this
                    ;; constructor unwinds and the Room monitor is released.
                    (throw error))))))))))

(defn- finish-cleanups! [cleanups]
  (reduce (fn [errors lease]
            (try ((:join! lease) 5000)
                 errors
                 (catch Throwable error (conj errors error))))
          [] cleanups))

(defn ensure-ctx!
  "Get or create an agent's cached context. Cache decisions stay under the Room
   monitor; exact detached/unpublished entries release through existing cleanup
   leases after leaving it. Failed cleanup remains retained for a later drain."
  [room agent-id opts]
  (let [cleanups (atom [])
        outcome (try {:value (ensure-ctx-locked! room agent-id opts cleanups)}
                     (catch Throwable error {:error error}))
        failures (finish-cleanups! @cleanups)]
    (if-let [error (or (:error outcome) (first failures))]
      (do (doseq [failure failures :when (not (identical? error failure))]
            (.addSuppressed ^Throwable error failure))
          (throw error))
      (:value outcome))))

(defn fork-ctx!
  "Project an existing parent room/agent working context into `child-room`.

   Yggdrasil has already forked the Spindel world, including the ChatContext's
   signals and SCI component. The child facade replaces persistence and ambient
   capabilities without reconstructing the interpreter or replaying history;
   provider admission remains exclusively controlled by attention."
  [parent-room child-room agent-id]
  (d/with-room-lock child-room
    (let [parent-k [(:id parent-room) agent-id]
          child-k [(:id child-room) agent-id]]
      (when-let [{:keys [chat-ctx seen sandbox-opts]} (get @room-agent-ctxs parent-k)]
        (or (when-let [entry (get @room-agent-ctxs child-k)]
              (when (false? (:projection-ready? entry))
                (throw (ex-info "Interpreter projection construction has not completed"
                                {:type ::incomplete-projection :room-id (:id child-room)
                                 :agent-id agent-id})))
              (:chat-ctx entry))
            ;; the child world's own interpreter (copied at the `:ctx`
            ;; fork's birth, `discourse/ctx-fork-room!`)
            (when (chat-ctx/sci-context-in chat-ctx (:ctx child-room))
              (let [room-uuid (spindel/with-world (:ctx child-room)
                                (room-system-id child-room))
                    child-opts (assoc sandbox-opts
                                      :execution-ctx (:ctx child-room)
                                      :db-conn (some-> child-room :store :conn)
                                      :kb-conn (some->> room-uuid (srooms/room-kb-conn (:ctx child-room)))
                                      :room-id room-uuid
                                      :room-runtime-id (:id child-room)
                                      :room-incarnation (:incarnation child-room)
                                      :fork-projection? true
                                      :capability-id (:capability-id chat-ctx))
                    projected (chat-ctx/reset-extension-owners
                               (assoc chat-ctx
                                      :spindel-ctx (:ctx child-room)
                                      :db-conn (some-> child-room :store :conn))
                               (:ctx child-room) (extensions/snapshot (:sandbox-extensions chat-ctx)))
                    child-seen (java.util.Collections/synchronizedSet
                                (locking seen
                                  (java.util.HashSet. ^java.util.Collection seen)))
                    entry {:chat-ctx projected
                           :seen child-seen
                           :execution-ctx (:ctx child-room)
                           :room-meta (:meta child-room)
                           :projection-ready? false
                           :sandbox-opts child-opts}]
              ;; Retain the exact acquisition before fallible installation.
              ;; The child monitor excludes readers until publication or error.
                (swap! room-agent-ctxs assoc child-k entry)
                (turn/rebind-working-ctx! projected child-opts)
                (swap! room-agent-ctxs assoc child-k (assoc entry :projection-ready? true))
                projected)))))))

(defn drop-unpublished-room!
  "HOST constructor rollback only. Keep exact projections in the existing cache
   until release ACK. The parent receipt must retain the child and its substrate
   throughout this operation; this helper never disposes that substrate."
  [parent-room child-room]
  (let [unpublished! (fn []
                       (when (rreg/lookup (:id child-room))
                         (throw (ex-info "Constructor cleanup refuses a published Room"
                                         {:type ::published-construction :room-id (:id child-room)}))))
        entries (d/with-room-lock child-room
                  (unpublished!)
                  (let [entries (into {} (filter (fn [[[id _] _]] (= id (:id child-room))))
                                      @room-agent-ctxs)]
                    (doseq [[[_ agent-id] _] entries]
                      (current-entry! child-room agent-id))
                    entries))]
    (doseq [[key entry] entries]
      (locking entry
        (when (d/with-room-lock child-room
                (unpublished!)
                (identical? entry (get @room-agent-ctxs key)))
          (try
            (release-entry! entry)
            (catch Throwable error
              (throw (ex-info "Unpublished interpreter cleanup is pending"
                              {:type ::unpublished-cleanup-pending
                               :room-id (:id child-room) :agent-id (second key)} error))))
          (d/with-room-lock child-room
            (swap! room-agent-ctxs
                   #(if (identical? entry (get % key)) (dissoc % key) %))))))
    nil))

(defn drop-ctx!
  "Tear down a quiescent provider projection off-engine. Prefer the Room form
   so unpublished preparation is fenced too. :if-absent? protects a concurrent
   rejoin when a host stops an earlier participant incarnation."
  ([room-or-id agent-id] (drop-ctx! room-or-id agent-id {}))
  ([room-or-id agent-id {:keys [if-absent?]}]
   (let [explicit-room (when (map? room-or-id) room-or-id)
         room-id (if explicit-room (:id explicit-room) room-or-id)
         k [room-id agent-id]
         cached (get @room-agent-ctxs k)
         execution-ctx (or (:ctx explicit-room) (:execution-ctx cached) (spindel/current-world))
         room (or explicit-room
                  (when execution-ctx
                    (rreg/lookup room-id)))
         detach! (fn []
                   (when-not (and if-absent? room (contains? @(:participants room) agent-id))
                     (when room (preparation/assert-agent-quiescent! room agent-id))
                     (when-let [entry (get @room-agent-ctxs k)]
                       ;; Without the exact Room owner, keep the cache anchor.
                       ;; Detachment must never leave a failed release ownerless.
                       (when-not room
                         (throw (ex-info "Cached context has no Room cleanup owner"
                                         {:type ::missing-cleanup-owner :room-id room-id
                                          :agent-id agent-id})))
                       (when-not (and (rreg/admitted-incarnation? room)
                                      (nil? (:dvergr/fork-transfer-state @(:meta room))))
                         (throw (ex-info "Context retirement admission is closed"
                                         {:type ::preparation/admission-closed :room-id room-id})))
                       (current-entry! room agent-id)
                       (let [lease (preparation/retain-room-cleanup!
                                    room {k entry} release-entry! agent-id)]
                         (swap! room-agent-ctxs dissoc k)
                         lease))))
         lease (if-let [room-meta (or (:meta room) (:room-meta cached))]
                 (locking room-meta (detach!))
                 (detach!))]
     (when lease ((:join! lease) 5000)))
   nil))

(defn drop-room!
  "Drop all agent ctxs for a room (room delete / fork discard)."
  [room-id]
  (doseq [[rid aid] (keys @room-agent-ctxs)
          :when (= rid room-id)]
    (drop-ctx! rid aid))
  nil)

(defn- close-room-contexts!
  "Fence one registered Room incarnation against further context access.

   Runs as a pre-unregister hook while the Room is still authoritative. The
   shared monitor makes the closed marker and complete component teardown one
   lifecycle transition, so a stale caller cannot publish after cleanup."
  [room]
  (preparation/drain-room! room)
  (d/with-room-lock room
    (let [entries (into {} (filter (fn [[[rid _] _]] (= rid (:id room))))
                        @room-agent-ctxs)]
      (doseq [[[_ agent-id] _] entries]
        (current-entry! room agent-id))
      (preparation/retain-room-cleanup!
       room entries
       (fn [{:keys [chat-ctx execution-ctx]}]
         (chat-ctx/release-sci-in! chat-ctx execution-ctx)))
      (swap! room-agent-ctxs #(apply dissoc % (keys entries)))))
  ;; A failed release leaves its exact entry in the Room's receipt, not lost in
  ;; an already empty cache. The unregister reservation and Room fence remain;
  ;; an explicit lifecycle retry drains that same receipt before proceeding.
  (preparation/drain-room! room)
  nil)

(defn clear-all!
  "Drop every cached ctx (daemon stop — the cache is a defonce that survives a
   same-process restart, so a fresh start must not reuse stale projections)."
  []
  (doseq [[rid aid] (keys @room-agent-ctxs)]
    (drop-ctx! rid aid))
  nil)

(defn lookup
  "The cached chat-ctx for [room-id agent-id], or nil."
  [room-id agent-id]
  (:chat-ctx (get @room-agent-ctxs [room-id agent-id])))

;; Fence + tear down before registry removal. Keeping this in the lifecycle
;; transaction prevents stale scheduler/MCP callers from recreating a component
;; after a post-unregister key snapshot.
(rreg/add-pre-unregister-hook! ::close-room-contexts close-room-contexts!)
(interpreters/set-room-cleanup! close-room-contexts!)

;; A world's completion signals this owner (port step 6d slice 1): the
;; working contexts realized in that world clean their extensions and
;; scratch first, then its interpreter entries are released (retired
;; off-gate once no capture lease holds them).
(interpreters/set-cleanup-owner!
 (fn [w]
   (doseq [[_ {:keys [chat-ctx execution-ctx]}] @room-agent-ctxs
           :when (identical? w execution-ctx)]
     (try (chat-ctx/release-sci-in! chat-ctx w)
          (catch Throwable t
            (log/warn ::completion-cleanup-failed "A completed world's working-context cleanup failed" {:error (ex-message t)}))))
   (interpreters/release-world-entries! w)))
