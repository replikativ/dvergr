(ns dvergr.orchestration.daemon
  "Persistent agent runtime daemon.

   The daemon is the long-running process that holds the control plane (its
   control world with the peer bus and the rooms tree), the rooms (each an
   independent world), and channel connections. It's the 'main' of dvergr
   when running as a service.

   Responsibilities:
   1. Bootstrap: the control plane, then every room in a world of its own
   2. Agent lifecycle: Create, start, stop agents; maintain registry
   3. Channel management: Connect Telegram bot, wire on-message to dispatch
   4. Message dispatch: Route incoming messages to appropriate agents
   5. Shutdown: Orderly cleanup of agents, channels, peer

   Usage:
     (def d (start! {:telegram {:token (System/getenv \"TELEGRAM_BOT_TOKEN\")}
                     :agents {:var {:provider :fireworks
                                    :model \"accounts/fireworks/models/minimax-m3\"
                                    :system-prompt \"You are a helpful assistant.\"}}}))

     (list-agents d)
     (stop! d)"
  (:require [dvergr.substrate.config :as config]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.substrate.paths :as paths]
            [dvergr.principal :as principal]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.agent.turn :as turn]
            [dvergr.agent.prompt :as prompt]
            [dvergr.agent.room-context :as room-context]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.sandbox.extensions :as extensions]
            [dvergr.agent.persona :as persona]
            [dvergr.room.store :as rstore]
            [dvergr.channels.core :as channels]
            [dvergr.channels.telegram :as tg]
            [dvergr.actors :as actors]
            [dvergr.orchestration.stats :as stats]
            [dvergr.agent.ops :as ops]
            [dvergr.model.registry :as registry]
            [dvergr.model.api.claude-code :as cc]
            [dvergr.model.providers :as providers]
            [dvergr.discourse.commands :as commands]
            [dvergr.channels.telegram-send :as tg-send]
            [dvergr.chat.context :as chat-ctx]
            [dvergr.tools :as tools]
            [dvergr.system.forks :as forks]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.system.rooms :as srooms]
            [dvergr.system.db :as sdb]
            [dvergr.system.home :as home]
            [dvergr.system.mail :as mail]
            [dvergr.drive.blobs :as blobs]
            [dvergr.drive.integration :as drive-integration]
            [dvergr.rooms.subsystems :as subsystems]
            [dvergr.rooms.messages :as messages]
            [dvergr.substrate.geschichte :as geschichte]
            ;; dvergr.web.server lives in src-clients/ and is loaded
            ;; opt-in via the :cli/:tui aliases. Use `web-server-fn`
            ;; below to resolve it lazily so the core daemon can boot
            ;; without the web layer on the classpath.
            [dvergr.scheduler.core :as scheduler]
            [dvergr.security.allowlist :as allowlist]
            [dvergr.rooms :as rooms]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.registry :as rreg]
            [dvergr.runtime.control :as control]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.rooms.tree :as rooms-tree]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.discourse.definitions :as defs]
            ;; Intakes now live as sandbox SOURCE (resources/sandbox stdlib (cloned from ../dvergr-sandbox)/intake/*),
            ;; loaded via the workspace :load-fn — no native intake requires here.
            ;; dvergr.intake.mail (optional) is guard-required in start! below.
            [dvergr.tools.llm-call]
            [datahike.api :as dh]
            [clojure.string :as str]
            [clojure.set]
            [clojure.java.io :as io]
            [taoensso.telemere :as tel]
            [dvergr.agent.experiment.runner :as experiment-runner]
            [dvergr.agent.review :as review]
            [dvergr.agent.tool-commands :as tool-commands]
            [dvergr.audio.stt :as stt]
            [dvergr.mcp.http :as http]
            [dvergr.mcp.server :as server]
            [dvergr.scheduler.tools]
            [dvergr.intake :as intake]
            [dvergr.substrate.load :as load]))

;; ============================================================================
;; Daemon State
;; ============================================================================

(defrecord Daemon
           [config          ;; Original config map
            control         ;; the daemon's control plane (dvergr.runtime.control):
                            ;; its control world, the peer bus, the rooms tree
            discourse-room  ;; ROOT room — every agent is a participant here, so presence ==
                   ;; membership (an agent is "online" by being joined). Also the
                   ;; venue for daemon-injected system notices (`:from :_system`).
            telegram-ch     ;; Connected Telegram channel (or nil)
            http-server     ;; HTTP server state (or nil)
            status])        ;; Atom<:starting/:running/:stopping/:stopped>

;; Global daemon atom for REPL access: @current-daemon, (stop! @current-daemon)
(defonce current-daemon (atom nil))

;; The root discourse room of a `start!` in progress (nil once it completed):
;; what `abort-start!` closes when the start threw.
(defonce ^:private starting-room (atom nil))

;; Tool-activity id + the room-turn registry moved to `dvergr.agent.turn` — a
;; lower layer shared with `discourse.llm/llm-agent` (no daemon↔discourse.llm
;; cycle, and ONE registry so Esc-cancel sees persona turns too). Re-export the
;; public handles the TUI/web call as `daemon/…`.
(def ^:private activity-id     turn/activity-id)
(def room-turn-running?        turn/room-turn-running?)
(def cancel-room-turn!         turn/cancel-room-turn!)
(def active-runs               turn/active-runs)
(def watch-runs!               turn/watch-runs!)
(def unwatch-runs!             turn/unwatch-runs!)
(def cancel-run!               turn/cancel-run!)

;; ============================================================================
;; Safety
;; ============================================================================

;; Tools the default set (`safe-tools`, for an agent with no :tools and no tag
;; that picks a set) leaves out. An agent's explicit :tools, or a tag's set,
;; decide instead: the :secretary set (`chat-tools`) includes `shell`.
;;
;; shell         — the agent's muschel shell session (Clojure builtins over the
;;                 workspace; native binaries only from a configured allowlist)
;; run_tests     — clojure.test over the sandbox session's namespaces; agents
;;                 can do the same through clojure_eval
;; telegram_*    — the bot must not self-reference its own channel;
;;                 outbound messages go through the room's channel mirror
(def ^:private excluded-from-daemon
  #{"shell" "run_tests"
    "telegram_send" "telegram_poll" "telegram_updates" "telegram_chat_info"})

(defn safe-tools
  "Return tool map with dangerous tools removed. Called at agent creation time
   so the registry is fully populated."
  []
  (into {} (remove (fn [[k _]] (excluded-from-daemon k))) @tools/registry))

;; ============================================================================
;; Agent Profiles
;; ============================================================================

(defn- load-agent-prompt
  "Persona prompt for `profile-name` — the actor row's stored prompt if set,
   else the agent definition's body (built-in `resources/agents/<name>.md`
   unless a scope overrides it). nil if neither.
   (Resolution lives in `dvergr.agent.persona`.)"
  [profile-name]
  (persona/resolve-prompt profile-name))

;; ============================================================================
;; Skills System — implementation lives in dvergr.orchestration.skills.
;; ============================================================================

;; Prompt assembly (discourse-preamble, tool-use-guideline, planning-mode-guideline,
;; and skills injection) moved to `dvergr.agent.prompt` — the ONE assembler shared
;; with personas. The standard turn path below calls `prompt/assemble-system-prompt`
;; and appends `prompt/planning-mode-guideline` per turn when the room is in /plan.

;; ============================================================================
;; Tool Sets
;; ============================================================================

(defn- chat-tools
  "Return tool map for chat mode: SCI-first. `clojure_eval` is the ONE universal
   capability — the shell (`dvergr.shell/run`), the `dvergr.intake.*` sources
   (web search/fetch, HN, YouTube, …), `llm/*`, the room's KB (`dvergr.room/kb-*`),
   `scheduler/*`, `dvergr.agents/*` are all just functions in the sandbox, not
   separate tools.
   Composing Clojure beats a one-shot tool: the agent can chain and transform
   results in the same eval, keeping state in its REPL.

   So we deliberately DROPPED the redundant data wrappers (web_fetch,
   youtube_transcript, tweet_lookup, llm_call) — each is a
   single Clojure call away. We KEEP a few first-class tools: `shell` (a direct
   door to the same muschel session `bash/run` uses — some models reach for a
   shell tool before the REPL) and `knowledge_search`/`knowledge_add` (the
   recall-then-save loop is the secretary's core, and the daemon nudges
   `knowledge_add` by name)."
  []
  (select-keys @tools/registry
               ["clojure_eval"
                "shell"
                "knowledge_search" "knowledge_add"]))

(defn- huginn-tools
  "Return tool map for Huginn (code-first intake monitor).
   Huginn uses clojure_eval + intake SCI namespaces for research
   (`dvergr.intake.web-search/search`, `dvergr.intake.web-fetch/fetch-page`,
   `dvergr.intake.hn/search-stories`, … from the room's sandbox repo),
   knowledge tools for storage, llm_call for summarization, and
   mail tools for inbox."
  []
  (select-keys @tools/registry
               ["clojure_eval"
                "knowledge_search" "knowledge_add"
                "llm_call"
                "mail_sync" "mail_inbox" "mail_read" "mail_search"]))

;; ============================================================================
;; Shared Helpers
;; ============================================================================

(defn- resolve-tools-fn
  "Pick the tool set based on agent tags."
  [agent-config]
  (let [tags (set (or (:tags agent-config) #{}))]
    (cond
      (contains? tags :secretary) chat-tools
      (contains? tags :intake)    huginn-tools
      :else                       safe-tools)))

;; ============================================================================
;; Agent Creation
;;
;; (RF5/harness cleanup) The legacy `:_system` → system-receiver → response-sink
;; egress is gone: agent replies reach every surface by living on the room bus —
;; thin channels (Telegram) relay via `dvergr.adapters.core/mirror-room!`, rich
;; surfaces (TUI/web) render by observing room state. `:_system` survives only as
;; the `:from` of daemon-injected system notices (see `actors.transport`).
;; ============================================================================

;; Defined just below (online-agent view); create-agent! upserts the actor
;; row via daemon-sys-conn before the helpers' own definitions.
(declare daemon-sys-conn)

(defn resolve-system-prompt
  "Effective system prompt for an agent config: an explicit :system-prompt
   wins; otherwise the profile markdown (resources/agents/<profile|id>.md)
   via load-agent-prompt. nil if neither yields one."
  [agent-config]
  (or (:system-prompt agent-config)
      (load-agent-prompt (or (:profile agent-config) (:id agent-config)))))

(defn resolve-safe-config
  "Apply security defaults to a raw agent-config; explicit values override.
   Resolves :id, :tools, :sandbox and :system-prompt (→ profile markdown unless given).
   :tools is the agent's own (a set of tool names, a `dvergr.tools` profile
   keyword or a tool map, normalized to a tool map; `#{}` is no tools); without
   it, the agent's tags choose (`resolve-tools-fn`: chat, huginn or safe tools).
   Shared by create-agent! and the medium adapter's on-demand room joins."
  [agent-config]
  (let [agent-id (or (:id agent-config) (keyword (gensym "agent-")))]
    (merge {:isolation                  :sci
            :budget-dollars             0.25
            :budget-checkpoint-grace-ms 60000}
           agent-config
           {:id agent-id
            ;; The agent's own tools when it names them (an empty set is no
            ;; tools); else the set its tags choose.
            :tools (if (some? (:tools agent-config))
                     (tools/normalize-tools (:tools agent-config))
                     ((resolve-tools-fn agent-config)))}
           ;; sandbox extensions by name (`dvergr.sandbox.extensions`), as an
           ;; AgentDef's :sandbox; an unknown one fails the agent's creation
           (when (some? (:sandbox agent-config))
             {:sandbox (extensions/checked-ids (:sandbox agent-config))})
           (when-let [sp (resolve-system-prompt (assoc agent-config :id agent-id))]
             {:system-prompt sp}))))

(defn- build-room-participant
  "Build the enriched Participant for `safe-config`, first joined to
   `target-room`. A daemon agent is just a generic `dvergr.discourse.llm/llm-agent`
   — the SAME turn handler personas run on — wrapped in the daemon's standard
   enrichments. There is no daemon-specific turn handler and no agent-'type':

     - the tool set is the safe-config's :tools (the agent's own, else the one
       its tags choose: chat / huginn / safe), resolved once;
     - the system prompt is assembled once here (preamble + profile + skills +
       tool-use guideline + sandbox pointer) — the ONE assembler personas use;
     - llm-agent owns the per-[room,agent] working ctx (room-context fold),
       budget-checkpoint, /plan + /model handling, 🔧 activity, Esc-cancel, and
       the fork factory; the enrichment wrappers re-thread through that factory,
       so a fork clones the whole stack.

   Periodic / 'intake' work is NOT a type either: a scheduled `dvergr.scheduler`
   entry simply posts a task Message into the room, which this same agent handles
   as an ordinary turn (huginn prompt + intake tools make it an intake agent —
   plain config, no engine knowledge)."
  [daemon safe-config target-room]
  (let [base-prompt   (or (:system-prompt safe-config)
                          (load-agent-prompt (or (:profile safe-config)
                                                 (:id safe-config)))
                          ;; No profile file and no explicit :system-prompt → still
                          ;; establish IDENTITY, so the agent knows who it is. An
                          ;; anonymous "helpful assistant" sitting in a room full of
                          ;; another agent's messages adopts that agent's persona
                          ;; (the bug where a fresh `scribe` thought it was `var`).
                          (str "You are " (name (:id safe-config))
                               ", an AI agent in a shared dvergr workspace."
                               (when-let [d (not-empty (str/trim (str (:description safe-config))))]
                                 (str " " d))))
        tools-map     (if (some? (:tools safe-config))
                        (tools/normalize-tools (:tools safe-config))
                        ((resolve-tools-fn safe-config)))
        system-prompt (prompt/assemble-system-prompt base-prompt {:tools tools-map})]
    ;; Room-safety (self-filter / silence / plain-reply) is the DEFAULT in
    ;; llm-agent now, so a daemon agent is just a plain llm-agent.
    ;; When an agent pins NEITHER provider nor model, fall back to the env-aware
    ;; default (providers/default-spec) — best AVAILABLE registered provider by
    ;; preference (anthropic→fireworks→openai→codex-subscription→claude-code)
    ;; + its default model — so
    ;; a fresh install works with WHICHEVER provider key is set, not only Fireworks.
    ;; The :fireworks/minimax literals remain only as a last resort when no provider
    ;; is registered at all (the agent then fails at call time; boot already warns).
    (let [ds (when-not (or (:provider safe-config) (:model safe-config))
               (providers/default-spec))]
      (llm/llm-agent
       {:id      (:id safe-config)
        :spec    {:provider      (or (:provider safe-config) (:provider ds) :fireworks)
                  :model         (or (:model safe-config) (:model ds)
                                     "accounts/fireworks/models/minimax-m3")
                  :system-prompt system-prompt
                  :isolation     (or (:isolation safe-config) :sci)}
        :tools   tools-map
        :sandbox (:sandbox safe-config)
        :budget  {:dollars (or (:budget-dollars safe-config) 0.25)}}))))

(defn join-agent-to-room!
  "Join the agent described by `safe-config` into `room` as a room-bound
   Participant (idempotent — no-op if already a member). Binds the room's
   ctx. Used by create-agent! for startup rooms and by the medium adapter
   to attach the routed agent to a per-chat Room on demand. Returns the room."
  [daemon safe-config room]
  (when-not (contains? @(:participants room) (:id safe-config))
    (d/join room (build-room-participant daemon safe-config room)))
  room)

(defn create-agent!
  "Build a discourse Participant for this agent, apply the enrichment
   chain + drivers, and join it into the daemon's discourse room.

   Security defaults applied unless explicitly overridden:
     :isolation                 - :sci (sandboxed Clojure eval)
     :tools                     - the agent's :tools; without them, the set its
                                  tags choose (`resolve-tools-fn`; untagged:
                                  safe-tools, which excludes shell, run_tests,
                                  telegram_*)
     :budget-dollars            - 0.25 per task
     (budget exhaustion no longer has a grace window: the turn ENDS, the
      process is marked :awaiting-decision, and nothing further is spent —
      see dvergr.agent.process/budget-exhausted!)

   To grant extra power, pass explicit overrides in agent-config:
     :isolation :native       — full JVM (trusted agents only, never Telegram)
     :tools @tools/registry — unrestricted (trusted agents only)

   Returns the registered Participant."
  [daemon agent-config]
  (let [room            (:discourse-room daemon)
        safe-config     (resolve-safe-config agent-config)
        agent-id        (:id safe-config)
        room-slugs      (:rooms safe-config)]
    ;; Presence == room membership, so an agent needs a root room to be brought
    ;; online. Refuse loudly rather than write a half-created agent (durable row
    ;; with no presence — invisible in the roster). An embedded system must
    ;; carry a :discourse-room (a full daemon always does).
    (when-not room
      (throw (ex-info "Cannot create agent: the system has no root room (:discourse-room) to bring it online. Start a full daemon, or pass :discourse-room when embedding the web/system."
                      {:agent-id agent-id})))
    (let [;; Base Participant joined to the daemon's root room (for
          ;; Telegram dispatch, system events, ad-hoc messaging).
          participant (build-room-participant daemon safe-config room)]
      (do (d/join room participant)
      ;; ALSO join into:
      ;;   (a) the global room — every agent should be reachable here
      ;;       so the user can chat with anyone in one shared transcript
      ;;   (b) each :rooms slug from the agent's config (extra project rooms, etc.)
      ;; Deduplicate so an agent doesn't join the same room twice if
      ;; their config already lists the global slug.
          (let [global-slug (or (:global-room-slug (:config daemon)) "boardroom")
                all-slugs   (distinct (cons global-slug (map str room-slugs)))]
            (doseq [slug all-slugs]
              (let [room-id (keyword (str slug))]
                (if-let [pr-room (rreg/lookup room-id)]
                  (join-agent-to-room! daemon safe-config pr-room)
                  (tel/log! {:level :warn :id :daemon/agent-room-not-found
                             :data {:agent-id agent-id :slug slug}})))))
      ;; Ensure a durable actor row exists for this agent (idempotent) — this is
      ;; the SINGLE materialization point for every hosted agent (config-declared,
      ;; file-autostarted, or runtime-created), so the actors ⋈ membership view
      ;; sees them all.
      ;; Use the RAW agent-config, not safe-config: safe-config's :tools
      ;; has been resolved to a tool-def map (with fns), which isn't
      ;; EDN-round-trippable for the actor :config field.
          (when-let [conn (daemon-sys-conn)]
            (actors/ensure-agent! conn agent-id agent-config)))
    ;; Identity = the actor row (above); presence = room membership (the
    ;; d/join calls above). No separate runtime registry.
      participant)))

(defn provision-agent!
  "The UI 'add agent' path. Writes the durable actor row + persona file (via
   `dvergr.agent.ops/create-agent!`) AND brings the agent ONLINE (builds its
   participant and joins the global room) so it appears in the tree and is
   chattable right away — otherwise a newly-created row exists only on the web
   roster but is invisible in the room/agent tree (presence == room membership).
   `fields` is the ops/create-agent! field map (:id required). Returns the
   agent view, or nil if the id already exists / no chat DB."
  [daemon fields]
  (let [view (ops/create-agent! fields)]
    (when view
      (create-agent! daemon (-> (select-keys fields [:provider :model :tags :tools
                                                     :description :budget-dollars :rooms])
                                (assoc :id (:id view)))))
    view))

(defn stop-agent!
  "Leave the participant from every room it joined, dropping its presence
   (presence == room membership). The participant's spin and any driver
   pumps are cancelled and its subscriptions closed (`d/leave`). The
   durable actor row is left intact (use actors/dismiss! to retire it)."
  [daemon agent-id]
  (do (doseq [room (rreg/list-rooms)]
        (when-let [participant (get @(:participants room) agent-id)]
          (d/leave room agent-id (:participant/incarnation participant))
          (preparation/drain-participant! room participant)
        ;; Drop the agent's cached working ctx for this room (unsubscribe its
        ;; bus fold). It re-seeds from the store next time the agent rejoins.
          (room-context/drop-ctx! room agent-id {:if-absent? true})))
      :stopped))

;; ============================================================================
;; Online-agent view — actors ⋈ room membership (replaces registry reads)
;;
;; Presence is room membership (see dvergr.actors). The agents the daemon
;; is hosting = `actors/online-actors` (room members projected through
;; their durable actor rows). These thin daemon helpers exist only so the
;; chat-conn / discourse-root needn't be re-derived at every call site.
;; ============================================================================

;; RF5 S3/S4: actor identity + the room registry live in the global, un-forked
;; system-db — there is no per-room chat-db. Resolves without a bound ctx.
(defn- daemon-sys-conn [] (sdb/get-conn))

(defn agent-join-config
  "The raw config used to join `agent-id` into a room — **actor-row-first** so
   that edits made through the agent-management UI (which write the durable
   actor row, see `dvergr.agent.ops`) take effect on the next room join without
   a daemon restart. Reads the actor row's :config (provider/model/tools/sandbox/rooms/
   budget/description) and merges in :id + :name + :tags; falls back to the
   boot-time `daemon :config` when no row exists yet. nil if unknown to both.
   Callers pass the result through `resolve-safe-config`."
  [daemon agent-id]
  (if-let [actor (when-let [conn (daemon-sys-conn)]
                   (actors/lookup conn agent-id))]
    (let [boot (get-in daemon [:config :agents agent-id])]
      (cond-> (assoc (or (:config actor) {}) :id agent-id)
        (:name actor)        (assoc :name (:name actor))
        (seq (:skills actor)) (assoc :tags (:skills actor))
          ;; a row written before agents had :sandbox keeps the declared one
        (and (not (contains? (:config actor) :sandbox)) (contains? boot :sandbox))
        (assoc :sandbox (:sandbox boot))))
    (when-let [cfg (get-in daemon [:config :agents agent-id])]
      (assoc cfg :id agent-id))))

;; ============================================================================
;; Medium adapter — Telegram (D/E/F step 3b-1)
;;
;; A Telegram conversation is a per-chat discourse Room (the venue). Inbound
;; messages are posted into that Room AS the sender's user-actor; the routed
;; agent (joined to the Room) rehydrates its context from the Room log and
;; replies `:to` the user-actor, which routes through the Bus to that user's
;; egress Participant → sent back out. This is the Participant-on-Bus model:
;; no `:_system`, no response-sinks for the interactive path.
;; ============================================================================

(defn- ensure-dm-room!
  "Find-or-create the per-chat discourse Room for a Telegram chat-id (the
   venue) and ensure `agent-id` (a configured agent) is joined. Returns the
   live discourse Room, or nil if there's no chat DB conn."
  [daemon chat-id agent-id]
  (let [slug    (str "tg-" chat-id)
        room-id (rstore/slug->room-id slug)
        room    (or (rreg/lookup room-id)
                    (do (rooms/create-room!
                         {:title            (str "Telegram " chat-id)
                          :slug             slug
                          :type             :telegram-mirror
                          :telegram-chat-id chat-id})
                        (rreg/lookup room-id)))]
    (when (and room agent-id)
      (when-let [cfg (agent-join-config daemon agent-id)]
        (join-agent-to-room! daemon (resolve-safe-config cfg) room)))
    room))

(defn- fmt-tool-use
  "One line of tool detail — '🔧 name  <input>' (input stripped of :db/id noise,
   truncated). Rich enough to be worth expanding."
  [tu]
  (let [nm  (or (:tool-use/name tu) (:name tu))
        inp (not-empty (dissoc (or (:tool-use/input tu) (:input tu) {}) :db/id))
        s   (when inp (let [p (pr-str inp)] (subs p 0 (min 220 (count p)))))]
    (str "🔧 " nm (when s (str "  " s)))))

(defn- turn-tool-lines
  "Tool-call detail lines for the just-finished turn in a Telegram chat's room —
   the `:tool-uses` on the trailing messages after the last user message (tool
   activity lives on the `:_activity` lane, not the reply, so we gather it at
   send time for the collapsed detail block). Best-effort."
  [daemon chat-id]
  (try
    (when-let [room (rreg/lookup (rstore/slug->room-id (str "tg-" chat-id)))]
      (->> (d/messages room {:limit 40})
           reverse
           (take-while #(not= :user (:role %)))
           (mapcat :tool-uses)
           (remove nil?)
           (map fmt-tool-use)
           (remove str/blank?)
           distinct
           vec))
    (catch Throwable _ nil)))

(defn- telegram-caps
  "The daemon-side capabilities the Telegram adapter needs, as a `caps` map
   (`dvergr.channels.telegram/make-daemon-adapter`). Built here because the
   telegram ns must not depend on the daemon."
  [daemon token default-agent-id tool-exec?]
  {:token         token
   :default-agent default-agent-id
   ;; The daemon value, so the Telegram handler can build the host ctx for the
   ;; unified slash-command registry (dvergr.discourse.commands) — passed as
   ;; data, so telegram.clj still doesn't statically depend on the daemon ns.
   :daemon        daemon
   ;; Whether EXECUTING tool commands (/clojure_eval <agent> …) are allowed from
   ;; Telegram — opt-in via config `:telegram {:tool-commands? true}` (default
   ;; off, since Telegram is a remote surface even with the bot allowlist).
   :tool-exec?    (boolean tool-exec?)
   ;; Reply + a COLLAPSED expandable blockquote of the turn's tool activity, so
   ;; Telegram reflects the internal turn without polluting the channel.
   :send-fn       (fn [chat-id text]
                    (tg-send/send-response! token chat-id text
                                            (tg-send/tool-activity-html (turn-tool-lines daemon chat-id))))
   ;; Native "typing…" cue while the agent works.
   :typing-fn     (fn [chat-id] (tg/send-chat-action! token chat-id "typing"))
   ;; Voice notes: keep the audio content-addressed (for later playback /
   ;; re-processing) and transcribe via dvergr.audio.stt (same backend as the
   ;; web mic + REPL voice!). Returns {:text :attachment} so the transcript flows
   ;; as a 🎤 message with the audio blob referenced; nil when no speech.
   :transcribe-fn (fn [{:keys [bytes mime]}]
                    (let [blob (blobs/store! bytes (or mime "audio/ogg"))]
                      (when-let [t (stt/transcribe
                                    {:bytes bytes :mime mime})]
                        {:text t :attachment {:blob-id (:blob/id blob)
                                              :mime (or mime "audio/ogg")}})))
   ;; Documents / photos: land them in the room's drive under /drive/telegram/ so
   ;; agents read them with plain ls/cat + the media fns. Only resolving the
   ;; chat's Room is Telegram-specific; storage is the shared drive-integration
   ;; helper (web uploads, other channels use the same).
   :store-file-fn (fn [{:keys [chat-id photo?] :as upload}]
                    (when-let [room (ensure-dm-room! daemon chat-id default-agent-id)]
                      (drive-integration/store-upload!
                       room "telegram"
                       (assoc upload :source (if photo? :photo :telegram)))))
   ;; Label each outbound message with its sender — through one bot every
   ;; actor's reply looks the same. Actor display name (:actor/name) if set,
   ;; else the id.
   :speaker-name  (fn [actor-id]
                    (or (when-let [conn (daemon-sys-conn)]
                          (some-> (actors/lookup conn (if (keyword? actor-id)
                                                        actor-id
                                                        (keyword (str actor-id))))
                                  :name))
                        (some-> actor-id name)))
   :ensure-room   (fn [chat-id agent-id] (ensure-dm-room! daemon chat-id agent-id))
   :ensure-actor  (fn [user-info]
                    (when-let [conn (daemon-sys-conn)]
                      (:id (actors/ensure-external-actor!
                            conn :telegram (:id user-info)
                            :name (or (:first_name user-info)
                                      (:username user-info))))))})

(defn ensure-agent-room!
  "Find-or-create the per-agent DM Room for a local (TUI/web) chat with
   `agent-id` and ensure the agent is joined. Returns the live Room, or nil
   if there's no chat DB conn.

   This is the in-process analogue of `ensure-dm-room!`: the venue is the
   agent itself (slug `dm-<agent>`), the transcript is persistent so the
   agent rehydrates its context from the room log, and a rich frontend
   renders by observing the room bus (no egress Participant). `:slug` names
   another room (a principal's own DM with the agent, `agent_open`)."
  ([daemon agent-id] (ensure-agent-room! daemon agent-id nil))
  ([daemon agent-id {:keys [slug]}]
   (let [slug    (or slug (str "dm-" (name agent-id)))
         room-id (rstore/slug->room-id slug)
         room    (or (rreg/lookup room-id)
                     (do (rooms/create-room!
                          {:title (str "Chat with " (name agent-id))
                           :slug  slug
                           :type  :dm})
                         (rreg/lookup room-id)))]
     (when (and room agent-id)
       (when-let [cfg (agent-join-config daemon agent-id)]
         (join-agent-to-room! daemon (resolve-safe-config cfg) room)))
     room)))

;; ============================================================================
;; Daemon Lifecycle
;; ============================================================================

;; ---------------------------------------------------------------------------
;; Storage GC — periodic datahike index reclamation: a task in the daemon's
;; control world (periodic host work, spec-v2 O1a) whose sweeps are host work
;; off the world (a sweep blocking-derefs datahike's async writer). Config:
;;   :gc {:enabled? true :interval-ms <ms, default 6h> :retention-days <n, default nil = keep all>}
;; OFF unless `:enabled? true` (`srooms/enable-storage-gc!`: datahike's
;; gc-storage fails open, datahike#1117).
;; retention-days nil ⇒ keep ALL history, reclaim only orphan (fork/branch) garbage;
;; set it to collapse the system DB's old history. Room stores are collected for
;; orphan garbage only and keep all history either way (`srooms/gc-stores!`; history
;; collapse vs retained Run-checkpoint snapshots is port step 7, D11).
;; ---------------------------------------------------------------------------
(defonce ^:private gc-task (atom nil)) ; the GC loop's task, or nil

(defn- retention-cutoff
  "The instant `:retention-days` of the `:gc` config reach back to, or nil
   when none is set."
  [{:keys [retention-days]}]
  (when retention-days
    (java.util.Date. (- (System/currentTimeMillis) (* (long retention-days) 24 60 60 1000)))))

(defn- run-gc-sweep! [gc-cfg]
  (let [remove-before (retention-cutoff gc-cfg)
        ;; the retention also expires the checkpoints of stopped Runs
        opts (cond-> {} remove-before (assoc :remove-before remove-before :release-before remove-before))]
    (try (let [r (srooms/gc-stores! opts)]
           (tel/log! {:id :rooms/gc-sweep :data r} "Storage GC sweep complete"))
         (catch Throwable e
           (tel/log! {:level :warn :id :rooms/gc-failed :data {:error (.getMessage e)}}
                     "Storage GC sweep failed")))))

(defn- start-gc-loop!
  "The storage GC loop: a boot sweep, then one every `interval-ms`, as a task
   in `control`'s world. A sweep is host work a cancel does not interrupt
   (`host/uninterrupted`: an interrupt inside store I/O can be swallowed, or
   close a channel under the store); the stop waits for it."
  [control {:keys [interval-ms] :or {interval-ms 21600000} :as gc-cfg}]
  (reset! gc-task
          (binding [spindel/*world* (:world control)]
            (spindel/task
             (host/uninterrupted (run-gc-sweep! gc-cfg)) ; boot sweep
             (loop []
               (spindel/sleep interval-ms)
               (host/uninterrupted (run-gc-sweep! gc-cfg))
               (recur))))))

(def ^:private gc-join-ms
  "How long one stop waits for a storage GC sweep in flight (K6)."
  60000)

(defn- stop-gc-loop!
  "Stop the GC loop: cancel its task and join it, waiting (`gc-join-ms` at
   most, a step of the daemon's stop, K6) for a sweep in flight: the stores
   it sweeps are released next, and a daemon that stops right after it
   started (an experiment's home, `runner/open-home!`) would pull them from
   under its boot sweep. True once joined (or when nothing ran); a sweep
   that did not end in time stays owned here, and the next stop joins it
   again."
  []
  (if-let [h @gc-task]
    (do (try (spindel/cancel-task! h) (catch Throwable _ nil))
        (if (true? (spindel/await-joined h gc-join-ms false))
          (do (compare-and-set! gc-task h nil) true)
          (do (tel/log! {:level :warn :id :rooms/gc-not-joined}
                        "A storage GC sweep did not end in time; it stays owned for the next stop")
              false)))
    true))

(defn- control-stopped?
  "Whether `control` (nil: none was created) has stopped: its world released
   and complete (`control/stop!`)."
  [control]
  (or (nil? control) (true? (control/stop! control))))

(defn- join-ingress!
  "Join the ingress workers that use the stores (the GC loop, the mail
   sync): nil when they ended, else what still runs (`{:gc :running}`,
   `{:mail :running}`). Repeatable: a worker that did not end stays owned
   until a later call joins it."
  []
  (not-empty (cond-> {}
               (not (stop-gc-loop!)) (assoc :gc :running)
               (not (try (mail/stop-sync!) (catch Throwable _ false))) (assoc :mail :running))))

(defn check-telegram-owners!
  "Refuse `:telegram {:owners …}` entries that are not numeric Telegram user
   ids: an owner acts as the operator, and a username can be changed and
   taken by someone else."
  [tg-config]
  (when-let [bad (seq (remove integer? (:owners tg-config)))]
    (throw (ex-info (str ":telegram :owners takes numeric Telegram user ids only (a username "
                         "can be changed and reused): " (pr-str bad))
                    {:type ::invalid-config :owners (vec bad)}))))

(defn- start-mcp!
  "Start the MCP server on the daemon's loopback TCP port when `mcp-config` is
   given (`{:port 17888 :bind \"127.0.0.1\" :profile \"offload\" :toolsets …}`),
   and over Streamable HTTP when it has `:http` (`dvergr.mcp.http`).
   Clients reach it through the stdio relay `bin/dvergr-mcp`. A port already
   in use is logged, not fatal."
  [daemon mcp-config]
  (if-not mcp-config
    daemon
    (let [start-fn server/start!
          ;; the owner's credential, before any listener: clients read it
          _ (principal/local-token)
          {:keys [port bind profile toolsets] :or {port 17888 bind "127.0.0.1"}} mcp-config]
      (cond-> (try
                (assoc daemon :mcp-server (start-fn :tcp? (boolean (:tcp mcp-config)) :port port :bind bind
                                                    :profile profile :toolsets toolsets
                                                    :authenticate (principal/authenticator (:config daemon))))
                (catch java.net.BindException e
                  (tel/log! {:level :warn :id :daemon/mcp-bind-failed
                             :data {:port port :error (.getMessage e)}}
                            "MCP server bind failed; continuing without MCP")
                  daemon))
        ;; `:http {:port 17889 :bind "127.0.0.1" :allowed-origins #{…}}`: MCP over
        ;; Streamable HTTP too, with a bearer token in <state>/mcp/http-token
        (:http mcp-config)
        (as-> d
              (let [{hport :port hbind :bind origins :allowed-origins
                     :or {hport 17889 hbind "127.0.0.1"}} (:http mcp-config)]
                (try
                  (let [h (http/start!
                           {:port hport :bind hbind :allowed-origins origins
                            :profile profile :toolsets toolsets
                            :authenticate (principal/authenticator (:config daemon))})]
                    (tel/log! {:level :info :id :daemon/mcp-http :data {:port (:port h) :bind hbind}}
                              "MCP over HTTP")
                    (assoc d :mcp-http h))
                  (catch java.net.BindException e
                    (tel/log! {:level :warn :id :daemon/mcp-http-bind-failed
                               :data {:port hport :error (.getMessage e)}}
                              "MCP HTTP bind failed; continuing without it")
                    d))))))))

(defn- configure-claude-code!
  "Run the Claude Code CLI (subscription models, `claude-code-*`) isolated, as
   the experiment runner does: an empty config directory under the state root
   and a long-lived `claude setup-token` token, so the account email the CLI
   injects into every prompt with the interactive login never reaches a model,
   a transcript or a record; plus the harness note. The token file is
   `:claude-code {:token-file …}`, else DVERGR_CLAUDE_TOKEN_FILE, else
   ~/.dvergr/secrets/claude-oauth-token; `:cli` pins the executable. Without a
   token the CLI keeps the interactive login, and a warning says so."
  [{:keys [token-file cli]}]
  (let [f (io/file (or token-file (System/getenv "DVERGR_CLAUDE_TOKEN_FILE")
                       (str (System/getProperty "user.home") "/.dvergr/secrets/claude-oauth-token")))]
    (if (.isFile f)
      (do (cc/configure! (cond-> {:env (cc/token-env (paths/path "claude-config") (slurp f))
                                  :system-note experiment-runner/host-context-note}
                           cli (assoc :cli cli)))
          (tel/log! {:level :info :id :daemon/claude-code-isolated :data {:token-file (.getPath f)}}
                    "Claude Code runs isolated on its setup token"))
      (tel/log! {:level :warn :id :daemon/claude-code-not-isolated}
                "No Claude Code setup token: claude-code-* models use the interactive login, whose account details the CLI adds to every prompt"))))

(defn report-interrupted-fork!
  "Boot (F6a): tell the parent room of a fork whose settlement a crash
   interrupted which of its stores landed."
  [parent-room-id {:keys [landed operation] :as report}]
  (when-let [room (dvergr.room.registry/lookup parent-room-id)]
    (d/post! room (d/message :dvergr nil
                             (str "A fork's " (name (or operation :settlement)) " was interrupted by a restart; "
                                  (if (seq landed)
                                    (str "these stores had landed: " (clojure.string/join ", " landed))
                                    "no store had landed")
                                  ". The fork was cleaned up.")
                             nil {:dvergr/fork-interrupted report}))))

(def lifecycle-lock
  "The process monitor that serializes a daemon's start and stop (and the
   lite client's): a stop's release of the home and a start's claim of it
   never interleave."
  (Object.))

(declare boot!)

(defn start!
  "Start the daemon with the given configuration (`boot!`), serialized with
   every start and stop of this process (`lifecycle-lock`). Returns the
   Daemon record."
  [config]
  (locking lifecycle-lock
    (when (or @current-daemon (control/current))
      (throw (ex-info "A daemon control plane is already running in this process"
                      {:type ::control/already-running})))
    (boot! config)))

(defn- boot!
  "Start the daemon with the given configuration.

   Config map:
     :telegram {:token \"BOT_TOKEN\"}
     :agents   {:var {:provider :fireworks
                       :model \"...\"
                       :system-prompt \"...\"
                       :tags #{:secretary}
                       :description \"Default greeting agent\"}}
     :default-agent :var  ;; which agent handles new sessions
     :claude-code {:token-file \"…\" :cli \"…\"}  ;; see `configure-claude-code!`
     :headless? true  ;; only the `:agents` given: no durable, autostart or
                      ;; room-member agents are brought online (an
                      ;; experiment's home, `runner/open-home!`)

   Returns Daemon record."
  [config]
  (tel/log! {:id :daemon/starting} "Starting dvergr daemon")
  ;; Optional mail intake: register its tool only if clojure-mail is on the
  ;; classpath (it isn't for a library consumer that didn't add the mail deps).
  (try (apply load/require! intake/mail-libs)
       (catch Throwable _
         (tel/log! {:level :info :id :daemon/mail-intake-unavailable}
                   "mail intake unavailable (clojure-mail not on classpath)")))
  ;; Load the model registry from models.edn (the configured Fireworks set +
  ;; pricing/defaults). Without this the registry holds only the built-in
  ;; Anthropic defaults, so cost tracking and the model dropdowns are wrong.
  (registry/ensure-models-loaded!)
  (configure-claude-code! (:claude-code config))

  ;; Before any store of the home opens: a copied home is refused, a moved one
  ;; adopted (dvergr.system.home).
  (home/claim!)
  ;; A moved home's registry still names the old home's stores: point it here.
  (sdb/rehome-scopes!)

  ;; Create the execution context and the daemon-wide discourse room.
  ;; RF5 (Option B): the daemon root does NOT register the legacy `.dvergr/workspace`
  ;; git system. Its agents run in ROOMS, each of which carries its OWN per-room repo
  ;; (RF5 S2); a root workspace-git was a pre-RF5 vestige that bled into every room
  ;; composite (forked + collided on the shared worktrees-dir). Room-less sandboxes
  ;; (sidecar/REPL) fall back to the `.dvergr/workspace` directory directly
  ;; (workspace-root), so we just keep that dir present.
  (geschichte/ensure-repository! (paths/workspace-store))
  (let [;; the daemon's control plane: its own world with the peer bus and
        ;; the rooms tree (no root execution context: rooms are worlds of
        ;; their own)
        control        (control/create!)
        discourse-room (doto (d/room :daemon (rctx/world))
                         ;; until the start completes, `abort-start!` closes it
                         (->> (reset! starting-room)))
        status-a       (atom :starting)
        daemon         (->Daemon config control discourse-room
                                 nil nil status-a)]
    ;; Name the root discourse-room in the host registry so the SCI sandbox
    ;; (and any other consumer) can reach it without a Daemon handle.
    (rreg/set-discourse-root! discourse-room)

    ;; Install the allowlist policy from config on EVERY start — users and strict
    ;; flag, empty list included — so a restart never keeps a previous start's
    ;; state (it lives in process-global atoms). Runtime changes go through
    ;; allowlist/add-user! etc.
    (allowlist/configure! {:users     (:allowed-users config)
                           :strict?   (:strict-allowlist? config)
                           :telegram? (some? (:telegram config))})

    ;; Initialize stats + persistent-room registry from the shared
    ;; datahike connection. The legacy dvergr.rooms.bus is gone —
    ;; agents subscribe to rooms by being Participants in their
    ;; discourse Rooms.
    (do

        ;; Derive the agent-scoped tool commands (/clojure_eval <agent> …,
        ;; /shell, /knowledge_search) into the unified slash-command registry,
        ;; now that the tool registry is populated. Idempotent.
      (tool-commands/register!)

        ;; (Config-declared agents are materialized into the durable :actor/*
        ;; table lazily by the create-agent! loop below — its ensure-agent! call
        ;; writes the row — so no separate bootstrap pre-write is needed.)

        ;; Build discourse.Room instances for every persistent room in
        ;; Datahike and register them. From here on, the discourse
        ;; layer is the canonical "which rooms exist" surface;
        ;; rooms/* and the Datahike entities back it.
        ;;
        ;; FIRST recreate each room's OWN execution context (RF5 S2) + register
        ;; its systems into it — the composite + room-ctx map are in-memory, so a
        ;; restart must rebuild them. hydrate-registry! then builds each Room ON
        ;; its room-ctx, so this MUST run before it.
      (srooms/hydrate-rooms!)
      ;; every hydrated Room's ledger recovers (once per ledger per process)
      ;; before any Room admits work again (design v4 §7)
      (rooms/recover-ledgers!)
      (rooms/hydrate-registry!)
      (rooms-tree/refresh!)
      (doseq [room (dvergr.room.registry/list-rooms :where #(some? (:store %)))]
        (review/recover-interrupted! room))

        ;; F6a: fork rows a crash or a stop left non-terminal: report
        ;; interrupted settlements to their parent rooms, delete exactly their
        ;; branches and stores (their wallets the ledger recovery sealed).
        ;; Before the orphan GC.
      (try
        (let [cleaned (forks/cleanup-fork-rows! {:report! report-interrupted-fork!})]
          (when (seq cleaned)
            (tel/log! {:id :rooms/fork-rows-cleaned :data {:forks cleaned}}
                      (str "Cleaned " (count cleaned) " fork(s) left by the last run"))))
        (catch Throwable e
          (tel/log! {:level :warn :id :rooms/fork-rows-cleanup-failed :data {:error (.getMessage e)}}
                    "Fork row cleanup failed")))
        ;; Run checkpoint pins no checkpoint names (port step 7, §4.4):
        ;; after the fork rows, before any collection. With a configured
        ;; `:gc :retention-days` the stopped Runs' checkpoints older than it
        ;; are released first, whether or not storage collection is enabled
      (try
        (let [cutoff (when (map? (:gc config)) (retention-cutoff (:gc config)))
              {:keys [deleted released]} (checkpoint/sweep-pins! (cond-> {} cutoff (assoc :release-before cutoff)))]
          (when (or (seq deleted) (seq released))
            (tel/log! {:id :rooms/checkpoint-pins-swept :data {:deleted deleted :released released}}
                      (str "Released " (count released) " expired Run checkpoint(s), deleted "
                           (count deleted) " unneeded pin(s)"))))
        (catch Throwable e
          (tel/log! {:level :warn :id :rooms/checkpoint-pin-sweep-failed :data {:error (.getMessage e)}}
                    "Run checkpoint pin sweep failed")))
        ;; P3: GC abandoned fork worktrees/branches. Fork rooms are in-memory only,
        ;; so any fork branch on disk now is an orphan from a prior run — prune it.
      (try
        (let [n (srooms/gc-orphan-fork-branches!)]
          (when (pos? n)
            (tel/log! {:id :rooms/fork-gc :data {:pruned n}}
                      (str "Pruned " n " orphan fork branch(es) on boot"))))
        (catch Throwable e
          (tel/log! {:level :warn :id :rooms/fork-gc-failed :data {:error (.getMessage e)}}
                    "Orphan-fork GC failed")))

        ;; Storage GC loop (datahike index reclamation) on a dedicated thread —
        ;; boot sweep + periodic. Prevents the unbounded `.dvergr` growth that
        ;; took the old monolithic store to tens of GB.
        ;; `:gc false`: none (an experiment's home: its stores live as long
        ;; as the experiment, as they did before homes)
        ;; `:gc {:enabled? true}` only: datahike's gc-storage can delete a whole
        ;; store when its mark is incomplete (datahike#1117)
      (if (and (map? (:gc config)) (:enabled? (:gc config)))
        (do (srooms/enable-storage-gc! true)
            (start-gc-loop! control (:gc config)))
        (do (srooms/enable-storage-gc! false)
            (tel/log! {:id :rooms/gc-off} "Storage GC is off (enable with :gc {:enabled? true})")))

        ;; Auto-create THE global room — the single default channel
        ;; every registered agent auto-joins. Slug is configurable via
        ;; :global-room-slug in config (default "boardroom"). All
        ;; user-created rooms are sub-rooms of this one unless they
        ;; opt out by setting their own :parent-id.
      (let [global-slug (or (:global-room-slug config) "boardroom")
            global-title (or (:global-room-title config) "Boardroom")]
        (when-not (rooms/get-room-by-slug global-slug)
          (rooms/create-room!
           {:title global-title
            :slug  global-slug
            :type  :internal})
          (tel/log! {:id :daemon/global-room-created
                     :data {:slug global-slug}}
                    "Created global room")))

        ;; Optional additional rooms from config (:bootstrap-rooms).
        ;; Each entry: {:slug "..." :title "..." :parent-slug "..."}.
        ;; Parent defaults to the global room via create-room!.
      (doseq [{:keys [slug title parent-slug]} (:bootstrap-rooms config)]
        (when-not (rooms/get-room-by-slug slug)
          (rooms/create-room!
           (cond-> {:title title
                    :slug  slug
                    :type  :internal}
             parent-slug (assoc :parent-id parent-slug)))
          (tel/log! {:id :daemon/bootstrap-room-created :data {:slug slug}}
                    "Created bootstrap room")))

;; (RF5: the calendar folded into the per-room scheduler — `scheduler/*`
        ;; schedules ARE the calendar (`:once` at `:schedule/next-fire` = an event),
        ;; rendered via `dvergr.room/schedules`; the room scheduler spin fires them.
        ;; The standalone calendar subsystem + dispatcher + iCal sync are gone.)
      nil)

    ;; Create configured agents (after bus init so room sources can subscribe)
    (doseq [[agent-id agent-config] (:agents config)]
      (tel/log! {:id :daemon/create-agent :data {:agent-id agent-id}} "Creating agent")
      (create-agent! daemon (assoc agent-config :id agent-id)))

    ;; Host durable agents created at RUNTIME (via the agent-management UI /
    ;; provision-agent!) that aren't in config — otherwise their presence (room
    ;; membership) would be lost on every restart even though the actor row
    ;; persists. Build each one's config from its row (actor-row-first), skip
    ;; retired and already-configured ids.
    (when-let [conn (when-not (:headless? config) (daemon-sys-conn))]
      (doseq [a (actors/list-actors conn :kind :agent)
              :let [aid (:id a)]
              :when (and (not (get-in config [:agents aid]))
                         (not= :retired (:status a)))]
        (when-let [cfg (agent-join-config daemon aid)]
          (tel/log! {:id :daemon/host-durable-agent :data {:agent-id aid}}
                    "Hosting durable runtime-created agent")
          (create-agent! daemon cfg))))

    ;; File-driven autostart agents: any `agents/*.md` flagged `autostart: true`
    ;; (and `vetted: true`) that isn't already config-declared or a durable row.
    ;; Dropping a vetted autostart agent file boots it — config `:agents` is now
    ;; optional sugar, not the only path. `rooms: ["*"]` expands to every room.
    ;; Idempotent: the first boot writes the actor row, so subsequent boots host
    ;; it via the durable-rows loop above instead.
    (let [conn      (daemon-sys-conn)
          all-slugs (mapv :slug (rreg/list-rooms))
          durable?  (fn [aid] (when conn
                                (some-> (actors/lookup conn aid)
                                        :status (not= :retired))))]
      (doseq [[aid cfg] (when-not (:headless? config) (defs/autostart-agents))
              :when (and (not (get-in config [:agents aid]))
                         (not (durable? aid)))]
        (let [cfg (cond-> cfg
                    (some #{"*"} (:rooms cfg))
                    (assoc :rooms (vec (remove #{"*"} (concat (:rooms cfg) all-slugs)))))]
          (tel/log! {:id :daemon/autostart-agent :data {:agent-id aid :rooms (:rooms cfg)}}
                    "Autostarting file-defined agent")
          (create-agent! daemon cfg))))

    ;; Restore ROOM-side membership. An agent added to a UI-created room is
    ;; stored in that room's durable `:room/agent-ids`, but the loops above only
    ;; re-join AGENT-side membership (each agent's config `:rooms`). Nothing
    ;; re-reads `:room/agent-ids`, so a UI-created room shows "0 agents" after a
    ;; restart even though the membership persisted. Now that every agent is
    ;; online, re-join each room's durable members — `join-agent-to-room!` is
    ;; idempotent, so this composes with the config/:rooms joins. (dvergr #12)
    (doseq [{:room/keys [slug agent-ids]} (when-not (:headless? config) (sdb/all-rooms))
            :when (seq agent-ids)
            :let  [room (rreg/lookup (rstore/slug->room-id slug))]
            :when room
            aid   agent-ids
            :let  [cfg (agent-join-config daemon aid)]
            :when cfg]
      (join-agent-to-room! daemon (resolve-safe-config cfg) room))

    ;; Boardroom-mirror sink: DROPPED (D/E/F 3b-1). Agent replies now live in
    ;; the room where the conversation happened; an agent that should post to
    ;; boardroom is a participant there and replies into it directly. DM
    ;; replies stay in their per-chat room (not mirrored to the shared room).
    ;;
    ;; Conversation search-index sink: RE-HOMED to `index-reply!` in the agent
    ;; handler's `->reply` — every reply, from any frontend, indexed at the
    ;; source, with no `:_system` dependency.

    ;; Connect Telegram if configured
    (let [daemon-with-tg
          (if-let [tg-config (:telegram config)]
            (do
              (check-telegram-owners! tg-config)
              (tel/log! {:id :daemon/telegram-connecting} "Connecting Telegram bot")
              (let [token   (:token tg-config)
                    default-agent-id (or (:default-agent config) :var)
                    ;; Telegram medium adapter (dvergr.channels.telegram) —
                    ;; inbound posts into per-chat Rooms as the sender's
                    ;; user-actor; outbound via the room mirror (below).
                    ;; The daemon-side capabilities are injected as `caps`.
                    caps    (telegram-caps daemon token default-agent-id
                                           (:tool-commands? tg-config))
                    adapter (tg/make-daemon-adapter caps)
                    tg-ch (tg/make-telegram
                           {:token token
                            :poll? true})
                    connected (channels/connect!
                               tg-ch
                               :on-message (fn [msg]
                                             (try
                                               (tg/handle-inbound! adapter msg caps)
                                               (catch Exception e
                                                 (tel/log! {:level :error :id :daemon/dispatch-error
                                                            :data {:error (.getMessage e)}} "Dispatch error")))))]
                ;; Egress is the adapter's `mirror-room!` (set up per tg-room by
                ;; `adapters/inbound!`): every agent reply on a Telegram room's bus
                ;; relays back to the venue. No response-sink, no `:_system` drain.
                (tel/log! {:id :daemon/telegram-connected :data {:channel-id (:id connected)}} "Telegram connected")
                (assoc daemon :telegram-ch connected)))
            daemon)]

      ;; Start HTTP server if configured AND if dvergr.web.server is on
      ;; the classpath (it lives in src-clients/, loaded via the
      ;; :cli/:tui aliases). Library users not using those aliases
      ;; just don't get a web UI — same as `:http` being absent.
      (let [daemon-with-http
            (if-let [http-config (:http config)]
              (let [port (or (:port http-config) 17880)
                    ip   (or (:ip http-config) "127.0.0.1")
                    start-fn (try (load/resolve! 'dvergr.web.server/start!)
                                  (catch Throwable _ nil))
                    server-state-var
                    (when start-fn
                      (try (load/resolve! 'dvergr.web.server/server-state)
                           (catch Throwable _ nil)))]
                (cond
                  (nil? start-fn)
                  (do (tel/log! {:level :info :id :daemon/web-server-skipped}
                                "dvergr.web.server not on classpath — running headless (add the :web alias, e.g. -M:local:web, for the dashboard)")
                      daemon-with-tg)
                  :else
                  (try
                    (start-fn daemon-with-tg :port port :ip ip
                              :allowed-hosts (:allowed-hosts http-config)
                              :allowed-origins (:allowed-origins http-config))
                    ;; the token stays out of the log: it is in <home>/local-token
                    (tel/log! {:level :info :id :daemon/web-login
                               :data {:url (str "http://" ip ":" port "/?token=<" (paths/path "local-token") ">")}}
                              "Web dashboard: open its URL with ?token= the content of the local-token file")
                    (assoc daemon-with-tg :http-server @@server-state-var)
                    (catch java.net.BindException e
                      (tel/log! {:level :warn
                                 :id    :daemon/web-server-bind-failed
                                 :data  {:port port :error (.getMessage e)}}
                                "Web server bind failed; continuing without web UI")
                      daemon-with-tg)
                    (catch Exception e
                      (tel/log! {:level :warn
                                 :id    :daemon/web-server-start-failed
                                 :data  {:port port :error (.getMessage e)}}
                                "Web server start failed; continuing without web UI")
                      daemon-with-tg))))
              daemon-with-tg)]

        ;; RF5: schedules are per-room (rows in each room's store) and fire via
        ;; the room's reactive scheduler spin (dvergr.rooms.scheduler), started
        ;; on the room-register hook + rebuilt by hydrate. No global schema
        ;; install or restore pass — the clock heartbeat below drives them all.

        ;; Bring up per-room subsystems in one call (the same entrypoint a custom
        ;; host uses): the /drive mount + blob store, and the single reactive
        ;; clock heartbeat that drives all time-based reactivity (per-room
        ;; schedulers, RF5). Room subsystems self-attach on register via hooks
        ;; armed by loading dvergr.rooms.subsystems.
        (try
          (subsystems/start-room-subsystems! config)
          (catch Exception e
            (tel/log! {:level :warn :id :daemon/subsystems-start-failed
                       :data {:error (.getMessage e)}} "Room subsystems failed to start")))

        ;; Optional mail: attach the configured mailbox to its room + start the
        ;; daemon-side READ-ONLY IMAP pull (local-only; fork/merge never touches the
        ;; server). Config: :mail {:account :datahike-contact :room "slug" :sync-interval-ms N}.
        (when-let [{:keys [account room sync-interval-ms]
                    :or {account :datahike-contact sync-interval-ms 600000}} (:mail config)]
          (try
            (if-let [r (rreg/lookup (rstore/slug->room-id room))]
              (mail/start-integration! {:account-id account :room-ctx (:ctx r)
                                        :interval-ms sync-interval-ms})
              (tel/log! {:level :warn :id :mail/room-not-found :data {:room room}}
                        "Mail room not found; mailbox not attached"))
            (catch Throwable e
              (tel/log! {:level :warn :id :mail/integration-failed :data {:error (.getMessage e)}}
                        "Mail integration failed to start"))))

        (let [daemon-final (start-mcp! daemon-with-http (:mcp config))]
          (reset! status-a :running)
          (reset! starting-room nil)
          (tel/log! {:id :daemon/started :data {:agent-count (count (:agents config))}} "Daemon started")
          (reset! current-daemon daemon-final))))))

(defn- release-rooms-after-forks!
  "`release-rooms!` once the forks stopped: the rooms (with what is left of
   the deadline), then the ledgers and the stores."
  [opts remaining-ms]
  (let [deadline (+ (System/nanoTime) (* 1000000 (long remaining-ms)))
        {:keys [stuck]} (d/close-registered-rooms! {:deadline-ms remaining-ms})
        ;; settled forks whose close left work open, of rooms no longer
        ;; registered: their stores are not released under that work
        settling (when (empty? stuck)
                   (d/resume-settlement-closes! nil (max 0 (quot (- deadline (System/nanoTime)) 1000000))))]
    (cond
      (seq stuck)
      (do (tel/log! {:level :warn :id :daemon/rooms-stuck :data {:rooms stuck}}
                    "Rooms did not stop in time: they stay registered and reachable; stop again to resume")
          stuck)

      (seq settling)
      (do (tel/log! {:level :warn :id :daemon/settlement-closes-open :data {:forks settling}}
                    "Settled forks' work did not stop in time: their stores stay; stop again to resume")
          {:settlement-closes settling})

      :else
      (do (room-context/clear-all!)
          ;; the wallets' closes drain (to the deadline) on the ledgers of
          ;; the stores released here; a ledger with a live writer, or a
          ;; thread that did not exit, keeps its stores (and the home), as a
          ;; stuck Room does; otherwise no close worker or resolver is left
          ;; to touch a released store, and what is unsealed is boot's
          (if-let [stuck (lifecycle/drain! (into (lifecycle/stopping-ledgers) (rooms/released-ledgers))
                                           (:deadline-ms opts d/default-close-deadline-ms))]
            (do (tel/log! {:level :warn :id :daemon/ledgers-stopping :data {:ledgers stuck}}
                          "Ledgers did not stop: their stores stay; stop again to resume")
                {:ledgers stuck})
            (do (srooms/release-room-stores!)
                nil))))))

(defn- release-forks-and-rooms! [opts remaining]
  ;; F11: fork runtimes close, their wallets return and their settlement
  ;; records are left to boot cleanup (F6a), before their parents close
  (let [{:keys [not-abandoned held]} (d/stop-forks! {:deadline-ms (remaining)})]
    (when (seq not-abandoned)
      (tel/log! {:level :warn :id :daemon/forks-not-abandoned :data {:forks not-abandoned}}
                "The layer cannot abandon forks at stop: their parents' end discards them"))
    (if (seq held)
      ;; a Run still lives in a fork tree, which was neither abandoned nor
      ;; closed: closing the rooms now would end its parent and discard
      ;; forks never abandoned to boot cleanup
      (do (tel/log! {:level :warn :id :daemon/run-worlds-held :data {:run-worlds held}}
                    "Runs did not stop in time: their fork trees stay; stop again to resume")
          {:run-worlds held})
      (release-rooms-after-forks! opts (remaining)))))

(defn release-rooms!
  "The teardown of a daemon's stop and of the lite client's (spec L7): join
   dashboard stats refreshes, close every registered Room, then drain the
   ledgers of the Room stores this process holds (`rooms/released-ledgers`,
   including those from an earlier stuck stop) and release those stores.
   Returns nil once released.
   Otherwise everything a later call needs to resume stays (the room
   contexts, the stores, the discourse root and the control world) and it
   returns what is stuck: `{:stats :running}` for a live refresh, the Rooms
   that missed the deadline, `{:ledgers {ledger why}}` (`lifecycle/drain!`),
   or `{:run-worlds {fork-id run-id}}` for a Run still active in a fork
   (`discourse/stop-forks!` preserves its fork tree). Stats refreshes,
   forks and Rooms share one deadline (`:deadline-ms`)."
  [opts]
  ;; one deadline through room close; the ledgers' drain has its own
  (let [deadline (+ (System/nanoTime) (* 1000000 (long (:deadline-ms opts d/default-close-deadline-ms))))
        remaining #(max 0 (quot (- deadline (System/nanoTime)) 1000000))
        result (stats/with-refreshes-drained! remaining #(release-forks-and-rooms! opts remaining))]
    (if (= ::stats/running result)
      (do (tel/log! {:level :warn :id :daemon/stats-running}
                    "Stats refreshes did not stop in time; stop again to resume")
          {:stats :running})
      result)))

(defn- stop-ingress!
  [daemon]
  (reset! (:status daemon) :stopping)
  (srooms/enable-storage-gc! false)

  ;; Participants are not ingress: the rooms' close cancels and joins them
  ;; against the shutdown deadline (a `leave` here would join without one).

  ;; Stop HTTP server (only if dvergr.web.server is on the classpath)
  (when (:http-server daemon)
    (when-let [stop-fn (try (load/resolve! 'dvergr.web.server/stop!)
                            (catch Throwable _ nil))]
      (stop-fn)))

  (when-let [stop (get-in daemon [:mcp-http :stop])]
    (try (stop) (catch Throwable _ nil)))
  (when (:mcp-server daemon)
    (try (server/stop!) (catch Throwable _ nil)))

  ;; the GC loop and the mail sync are joined by the stop (`join-ingress!`)

  ;; Disconnect Telegram
  (when-let [tg-ch (:telegram-ch daemon)]
    (tel/log! {:id :daemon/telegram-disconnecting} "Disconnecting Telegram")
    (channels/disconnect! (:id tg-ch)))
  nil)

(defn release-home!
  "Give up the home after its stores were released: the system DB's cached
   connection first (the next `sdb/get-conn` claims the home again), then
   the home's lock, so no writable connection of this process outlives it."
  []
  (sdb/reset-conn!)
  (home-lock/release!))

(defn stop!
  "Orderly shutdown of the daemon (spec L7).

   1. Stop ingress: the GC loop, agents, HTTP, MCP, mail, channels
   2. Join stats refreshes, then close and join every Room with the time left
   3. Clear the host slots (root discourse room) and stop the control plane

   Returns `:stopped`, including on a retry after the same daemon stopped.
   Only the current daemon can tear down process-wide resources. If work
   outlives a stop, it returns `{:status :stuck …}` and a later
   `stop!` resumes (ingress is already stopped): `:ingress` when a GC sweep
   or a mail sync still runs (nothing is released under it); `:rooms` when
   a stats refresh or room teardown misses the deadline (open Rooms stay
   registered and reachable, and the daemon keeps their contexts and stores,
   the root discourse room and the control world); `:control` when the
   control world did not complete (the home stays claimed). Opts:
   `:deadline-ms` for stats and room joins
   (default `d/default-close-deadline-ms`)."
  ([daemon] (stop! daemon {}))
  ([daemon opts]
   (locking lifecycle-lock
     (cond
       (and daemon (identical? daemon @current-daemon))
       (do
         (tel/log! {:id :daemon/stopping} "Stopping daemon")
         (when-not (= :stuck @(:status daemon))
           (stop-ingress! daemon))
         (let [stuck! (fn [what] (reset! (:status daemon) :stuck) (assoc what :status :stuck))]
           (if-let [ingress (join-ingress!)]
             (stuck! {:ingress ingress})
             (if-let [stuck (release-rooms! opts)]
               (stuck! {:rooms stuck})
               (do
                 (when (::lite? daemon)
                   (try (messages/clear-all!) (catch Throwable _)))
                 (rreg/set-discourse-root! nil)
                 (if-not (control-stopped? (:control daemon))
                   (do (tel/log! {:level :warn :id :daemon/control-not-complete}
                                 "The control world did not complete: the home stays; stop again to resume")
                       (stuck! {:control :running}))
                   (do
                     (release-home!)
                     (reset! (:status daemon) :stopped)
                     (reset! current-daemon nil)
                     (tel/log! {:id :daemon/stopped} "Daemon stopped")
                     :stopped)))))))

       (= :stopped (some-> daemon :status deref))
       :stopped

       :else
       (throw (ex-info "Daemon shutdown requires the current daemon"
                       {:type ::stale-daemon}))))))

(defn abort-start!
  "Undo what a `start!` that threw had begun, with no daemon to `stop!`: the
   GC loop, every registered room (closed), the room worlds' stores, the root
   discourse room slot and the control plane. For a host that retries in the
   same process (`runner/open-home!`). Returns `:aborted`, or `{:status
   :stuck …}` as `stop!` does (`:ingress`, `:rooms`, `:control`): nothing is
   released under live work, and a later `abort-start!` resumes. A published
   daemon must be stopped with its handle. Opts: `:deadline-ms` as for `stop!`."
  ([] (abort-start! {}))
  ([opts]
   (locking lifecycle-lock
     (when @current-daemon
       (throw (ex-info "A published daemon must be stopped with stop!"
                       {:type ::control/already-running})))
     (srooms/enable-storage-gc! false)
     (if-let [ingress (join-ingress!)]
       {:status :stuck :ingress ingress}
       (if-let [stuck (release-rooms! opts)]
         {:status :stuck :rooms stuck}
         (do (rreg/set-discourse-root! nil)
             (reset! starting-room nil)
             (if-not (control-stopped? (control/current))
               {:status :stuck :control :running}
               (do (release-home!)
                   (reset! current-daemon nil)
                   :aborted))))))))

;; ============================================================================
;; Inspection
(defn start-from-config!
  "Start daemon using config.local.edn (or DVERGR_CONFIG env var path).
   Convenience wrapper around start! for REPL and production use. Re-reads the
   config file on every call, so a restart picks up an edited file (e.g. a
   revoked Telegram user).

   (def d (start-from-config!))
   (daemon-status d)"
  ([] (start-from-config! nil))
  ([overrides]
   (config/load-config)
   (start! (merge (config/daemon-config) overrides))))

;; ============================================================================

(defn list-agents
  "List all agents managed by the daemon (presence: the host registry)."
  [_daemon]
  (actors/online-actors))

(defn daemon-status
  "Get daemon status summary."
  [daemon]
  {:status @(:status daemon)
   :agents (count (actors/online-actors))
   :telegram-connected? (some? (:telegram-ch daemon))
   :http-running? (if-let [f (try (load/resolve! 'dvergr.web.server/running?)
                                  (catch Throwable _ nil))]
                    (f) false)
   :http-port     (when-let [f (try (load/resolve! 'dvergr.web.server/server-port)
                                    (catch Throwable _ nil))]
                    (f))
   :schedules (count (scheduler/list-all-schedules))})

(comment
  ;; Example usage:

  ;; Start daemon with Telegram bot
  (def d (start! {:telegram {:token (System/getenv "TELEGRAM_BOT_TOKEN")}
                  :agents {:var {:provider :fireworks
                                 :model "accounts/fireworks/models/minimax-m3"
                                 :system-prompt "You are a helpful assistant. Answer questions clearly and concisely."
                                 :tags #{:secretary}
                                 :description "Default agent for new conversations"}}}))

  ;; Check status
  (daemon-status d)
  (list-agents d)
  (list-sessions d)

  ;; Stop
  (stop! d))
