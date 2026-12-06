(ns dvergr.chat.schema
  "The Datahike schema of a room's stores and of the system-db, with helpers.

   Despite the name it covers more than chats: chats and messages, tool calls,
   knowledge, tasks, Runs, Attempts, Scorecards, attention facts, the ledger,
   budgets, pricing, rooms, actors and assignments (`full-schema` is the
   union). A room's messages store holds its conversation; messages become
   durable as `post!` appends them (`dvergr.room.store`), and a chat-ctx's
   messages signal is a projection of that log."
  (:require [datahike.api :as d]
            [taoensso.telemere :as tel]
            [dvergr.kb.schema :as kb]
            [dvergr.io.acquisition :as acquisition]
            [dvergr.artifact :as artifact]
            [dvergr.cbor :as cbor]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.chat.tool-schema.datahike :as tool-schema-store]
            [dvergr.substrate.load :as load]))

;; ============================================================================
;; Chat Schema
;; ============================================================================

(def chat-schema
  "Schema for chat threads (group chats with agents)."
  [;; Identity
   {:db/ident :chat/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one
    :db/doc "Unique identifier for chat"}

   {:db/ident :chat/title
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Display title of chat"}

   {:db/ident :chat/description
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Optional description of chat purpose/task"}

   ;; Participants
   {:db/ident :chat/admin
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc "Admin participant who can stop/pause/merge this chat"}

   {:db/ident :chat/participants
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/doc "All participants in this chat"}

   ;; Budget (for accounting)
   {:db/ident :chat/budget-total
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Total token budget allocated to this chat"}

   {:db/ident :chat/budget-used
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Tokens consumed so far"}

   ;; Status
   {:db/ident :chat/status
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Chat status: :active :paused :completed :cancelled :budget-exceeded"}

   ;; Timestamps
   {:db/ident :chat/created-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc "When the chat was created"}

   {:db/ident :chat/updated-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc "Last activity timestamp"}

   ;; Summary (for parent propagation)
   {:db/ident :chat/summary
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "AI-generated summary of chat (created on completion)"}])

;; ============================================================================
;; Message Schema
;; ============================================================================

(def message-schema
  "Schema for messages within chats."
  [;; Identity
   {:db/ident :message/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one
    :db/doc "Unique identifier for message"}

   {:db/ident :message/chat
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc "Reference to chat this message belongs to"}

   {:db/ident :message/role
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Message role: :user :assistant :system :tool-result"}

   ;; Discourse envelope identity. Actor ids are keywords throughout dvergr;
   ;; keeping them as values (rather than refs into the system DB) is what lets
   ;; per-room stores remain independent and later join through distributed
   ;; index space.
   {:db/ident :message/from
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Canonical actor id that authored the message"}

   {:db/ident :message/to
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Canonical addressed actor id; absent means room broadcast"}

   ;; Content
   {:db/ident :message/content
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Message content (text or structured content as EDN)"}

   ;; Interleaved-thinking trace (reasoning_content). Stored so it can be fed
   ;; back to reasoning models (MiniMax-M2 / Kimi / DeepSeek-R1) next turn —
   ;; they degrade when prior-round thinking state isn't preserved.
   {:db/ident :message/reasoning
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Model reasoning/thinking trace for this assistant message"}

   ;; Threading
   {:db/ident :message/reply-to
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc "Optional reference to message this is a reply to"}

   {:db/ident :message/in-reply-to
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Stable parent message id from the discourse envelope. Unlike the
             legacy ref, this survives out-of-order import and replay."}

   {:db/ident :message/thread-root-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Stable root message id for the thread projection inside a room.
             Top-level messages self-root; replies preserve their ancestor root."}

   {:db/ident :message/run-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Run that causally produced this output or activity message"}

   ;; Structured envelope metadata. These are ordinary datoms on the message:
   ;; clients can query/sync them independently and never need to parse an
   ;; opaque EDN string. Actor ids remain keyword values for the same reason as
   ;; :message/from/:message/to: room stores do not depend on system-db refs.
   {:db/ident :message/recipients
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/many}
   {:db/ident :message/audience
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/many
    :db/doc "Canonical actor ids intended to observe or act on this message"}

   {:db/ident :message/mention-handles
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/many
    :db/doc "Presentation handles explicitly mentioned in the message"}

   {:db/ident :message/metadata-kind
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/context-from
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Logical initiator carried by delegated/background work"}

   {:db/ident :message/source
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Subsystem that originated the message, such as :scheduler"}

   {:db/ident :message/schedule-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Schedule whose firing produced this message"}

   {:db/ident :message/plain?
    :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one
    :db/doc "Read as sent, without the room's [author · HH:mm] prefix (an evaluation world's simulated user)"}

   ;; Attachments may name an object through Datahike's GC-aware store-ref, or
   ;; carry a foreign CAS id (the current dvergr drive uses SHA-256 strings in a
   ;; separately configured blob store). A message uses at most one form.
   {:db/ident :message/attachment-store-ref
    :db/valueType :db.type/store-ref
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/attachment-blob-id
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/attachment-node-id
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/attachment-mime
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/attachment-name
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/attachment-size
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/provenance-mode
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/provenance-source
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   ;; One primary semantic object named by the speech act. This remains generic:
   ;; an application can render a Proposal, task, artifact or approval without
   ;; making Dvergr own any of those domain models.
   {:db/ident :message/object-kind
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Application object kind named by this message"}

   {:db/ident :message/object-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Stable application object identity named by this message"}

   ;; Background-task notification envelope.
   {:db/ident :message/notification-type
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/notification-agent
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/notification-task
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/notification-elapsed
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   ;; Mentions/References
   {:db/ident :message/mentions
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/doc "References to mentioned entities (participants, knowledge articles)"}

   ;; Accounting
   {:db/ident :message/tokens
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Token count for this message (for budget tracking)"}

   ;; Compaction
   {:db/ident :message/important?
    :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one
    :db/doc "If true, never compact this message (key decisions, approvals)"}

   {:db/ident :message/summary
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "AI-generated summary (filled during compaction)"}

   {:db/ident :message/compacted?
    :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one
    :db/doc "If true, this message has been compacted (content replaced with summary)"}

   {:db/ident :message/compacted-message-ids
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/many
    :db/doc "Exact original message identities covered by this compaction summary"}

   ;; Tool uses (for assistant messages)
   {:db/ident :message/tool-uses
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/isComponent true
    :db/doc "Tool use requests in this message (references tool-use entities)"}

   {:db/ident :message/activities
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/isComponent true
    :db/doc "Compact semantic work observations projected into this message"}

   ;; Tool result reference (for tool-result messages)
   {:db/ident :message/tool-use-id
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "References the tool_use_id this result responds to (for tool-result role)"}

   ;; Turn tracking (for UI grouping)
   {:db/ident :message/turn-number
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Which agent turn this message belongs to (1-based). Enables UI grouping."}

   ;; Timestamps
   {:db/ident :message/created-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc "When the message was sent"}

   {:db/ident :message/edited-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc "When the message was last edited (nil if never)"}

   ;; Durable order
   {:db/ident :message/seq
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "The message's place in its chat: 1 + the chat's greatest, assigned inside the transaction that adds it (`with-message-seq`), so a chat's messages have a total order that no clock tie or restart breaks. Messages written before it have none (`dvergr.chat.context/load-messages` orders them first, by creation time, then entity id)."}])

;; ============================================================================
;; Tool Call Schema
;; ============================================================================

(def argument-limits
  "The bounds of a tool call's recorded argument, for writing it
   (`dvergr.chat.agent`) and reading it (`dvergr.agent.trajectory`) alike:
   its encoding (`:tool-call/argument`) at most `:max-bytes` bytes and its
   text (`:tool-call/input`) at most as many characters (each attribute
   declares it, `:db/maxLength`, whatever a store's default cap), nested at
   most `:max-depth` deep, at most `:max-items` values. An argument beyond
   them is recorded without either."
  {:max-bytes (* 1024 1024) :max-depth 64 :max-items 1000000})

(def tool-call-schema
  "Schema for tool calls within messages.
   Note: Uses :tool-use/ prefix for component entities in messages."
  [;; Semantic activity components embedded in canonical room messages.
   {:db/ident :activity/id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Semantic observation id; not an upsert identity because the entity is owned by one message"}
   {:db/ident :activity/run-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true}
   {:db/ident :activity/kind
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :activity/verb
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :activity/status
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :activity/tool-name
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident :activity/tool-use-id
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident :activity/outcome
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident :activity/critical?
    :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one}
   {:db/ident :activity/at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}

   ;; Tool call tracking (for analytics)
   {:db/ident :tool-call/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one
    :db/doc "Unique identifier for tool call"}

   {:db/ident :tool-call/message
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc "Reference to message containing this tool call"}

   {:db/ident :tool-call/name
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Tool name (e.g., 'read_file', 'clojure_eval')"}

   {:db/ident :tool-call/input
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/maxLength (:max-bytes argument-limits)
    :db/doc "Tool input as EDN text, for reading, absent when it does not print within `argument-limits`; a record's exact input is :tool-call/argument"}

   {:db/ident :tool-call/argument
    :db/valueType :db.type/bytes
    :db/cardinality :db.cardinality/one
    :db/maxLength (:max-bytes argument-limits)
    :db/doc "The argument the call was dispatched with, in its boring (CBOR, archival profile) encoding; absent when it has none within `argument-limits`"}

   {:db/ident :tool-call/exact?
    :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one
    :db/doc "Whether :tool-call/argument decodes to exactly the argument the call was dispatched with (`dvergr.cbor/exactly=`: of the same kinds, metadata and float bits, not only `=`), checked when it was written"}

   {:db/ident :tool-call/result
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Tool result as EDN string"}

   {:db/ident :tool-call/duration-ms
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Execution duration in milliseconds"}

   {:db/ident :tool-call/error?
    :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one
    :db/doc "True if tool call resulted in error"}

   {:db/ident :tool-call/status
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Execution lifecycle: :pending :running :completed :error :skipped"}

   {:db/ident :tool-call/authorization-decision
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Admission outcome, normally :authorized or :denied"}

   {:db/ident :tool-call/authorization-source
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/many
    :db/doc "Independent policy gates contributing to the decision"}

   {:db/ident :tool-call/authorization-subject-type
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :tool-call/authorization-subject-id
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident :tool-call/authorization-action
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :tool-call/authorization-resource-type
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :tool-call/authorization-resource-id
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident :tool-call/authorization-grant-id
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Optional stable EACL/capability/resource grant identifier"}

   {:db/ident :tool-call/tool-use-id
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Links to the tool-use/id in the assistant message (for joining)"}

   {:db/ident :tool-call/message-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "The assistant message whose tool use this call executes (its :message/id); with :tool-call/position, the exact occurrence a trajectory joins the call's input to"}

   {:db/ident :tool-call/position
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "The index of the call among its message's tool uses"}

   {:db/ident :tool-call/run-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Run that performed this tool call"}

   {:db/ident :tool-call/result-message
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc "Reference to the tool-result message"}

   {:db/ident :tool-call/started-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc "When execution started"}

   {:db/ident :tool-call/ended-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc "When execution ended; absent while the call is :running"}

   ;; Tool use components (embedded in message/tool-uses)
   {:db/ident :tool-use/id
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Tool use ID from LLM response"}

   {:db/ident :tool-use/name
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Tool name requested"}

   {:db/ident :tool-use/input
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/isComponent true
    :db/doc "Tool input as structured entity (schema auto-generated from tool definition)"}

   {:db/ident :tool-use/position
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "The tool use's index among its message's tool uses, as its call record's :tool-call/position: the occurrence both name, even when a provider repeats a tool-use id in one message"}])

;; ============================================================================
;; Accounting Schema (for budget tracking)
;; ============================================================================

;; ============================================================================
;; Task Schema (for agent task tracking)
;; ============================================================================

;; ============================================================================
;; Knowledge Schema (for wiki-link entities)
;; ============================================================================

(def knowledge-schema
  "Schema for knowledge entities extracted from conversations — the `:entity/*`
   datahike columns. GENERATED from `dvergr.kb.schema/kb-schema` (the katzen ACSet
   schema), which is the single source of truth for the KB's columns and types.
   The generated value is byte-equivalent to the former hand-written list, so
   existing knowledge bases are unaffected (it's a code reorg, not a migration).

   Entities are identified by title and accumulate context over time; links
   between entities form a knowledge graph."
  (kb/knowledge-datahike-schema))

;; ============================================================================
;; Task Schema (for agent task tracking)
;; ============================================================================

(def task-schema
  "Schema for tasks that agents can create and manage."
  [{:db/ident :task/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one
    :db/doc "Unique identifier for task"}

   {:db/ident :task/title
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Task title/summary"}

   {:db/ident :task/description
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Detailed task description"}

   {:db/ident :task/status
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Task status: :pending :in-progress :completed :blocked"}

   {:db/ident :task/priority
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Task priority: :low :medium :high :critical"}

   {:db/ident :task/created-by
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Name of agent/user who created this task"}

   {:db/ident :task/assigned-to
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Name of agent/user assigned to this task"}

   {:db/ident :task/created-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc "When the task was created"}

   {:db/ident :task/completed-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc "When the task was completed"}

   {:db/ident :task/tags
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/many
    :db/doc "Tags for categorizing tasks"}])

;; ============================================================================
;; Run Schema
;; ============================================================================

(def run-schema
  "Durable lifecycle for one causally bounded program execution in a room."
  [{:db/ident :run/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident :run/chat
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Room-store chat entity that owns the run"}

   {:db/ident :run/kind
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :run/room
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Runtime Room identity; may name a fork of :run/chat"}

   {:db/ident :run/actor
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :run/trigger
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Precise message that caused the run; its thread is canonical"}

   {:db/ident :run/parent
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Explicit structural parent that spawned/contains this run"}

   {:db/ident :run/caused-by
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/many
    :db/index true
    :db/doc "Runs whose resolved results this run explicitly observed; unlike :run/parent, this is a causal dependency and may have many values"}

   {:db/ident :run/family-return-ack
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Sealed native structural family; all owned admissions, children and publication/release edges returned"}

   {:db/ident :run/job-core-cleanup-ack
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Versioned acknowledgement of this Job's configured core cleanup boundary"}

   {:db/ident :run/job-adapter-cleanup-ack
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Versioned acknowledgement of this Job's configured adapter cleanup boundary"}

   {:db/ident :run/job-offer
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Exact host invocation reference content identity for this child Job"}

   {:db/ident :run/job-experiment
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Exact admitted experiment content identity"}

   {:db/ident :run/job-scorecard
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Exact immutable Scorecard selected by this Job terminal acknowledgement"}

   {:db/ident :run/job-result-state
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Closed native Job result receipt state: available, incomplete or unavailable"}

   {:db/ident :run/roster
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Logical immutable Roster identity, when supplied"}

   {:db/ident :run/agent-version
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Exact AgentDef version resolved for this execution"}

   {:db/ident :run/program-kind
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Interpreter kind selected from the AgentDef program"}

   {:db/ident :run/interpreter-version
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Version of Dvergr's interpreter contract"}

   {:db/ident :run/agent-def-hash
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Content address of the exact portable AgentDef value"}

   {:db/ident :run/chat-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Durable ChatContext trace identity owned by this Run"}

   {:db/ident :run/world
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Runtime identity of the isolated work plane"}

   {:db/ident :run/isolation
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Isolation mechanism used by the work plane"}

   {:db/ident :run/settlement-policy
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Requested post-execution policy: automatic, review, or discard"}

   {:db/ident :run/settlement-status
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Work-plane outcome, independent from execution status"}

   {:db/ident :run/settlement-reason
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :run/checkpoint
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "The Run checkpoint this row holds, EDN (dvergr.agent.checkpoint): what resuming it continues from. On at most one row per checkpoint id"}

   {:db/ident :run/conversation-ref
    :db/valueType :db.type/store-ref
    :db/cardinality :db.cardinality/one
    :db/doc "GC-tracked exact working conversation of :run/checkpoint; moves with it"}

   {:db/ident :run/conversation-text-refs
    :db/valueType :db.type/store-ref
    :db/cardinality :db.cardinality/many
    :db/doc "GC-tracked exact UTF-8 texts the :run/conversation-ref envelope (v2) references: exactly its :texts. Replaced by each checkpoint write, moved by a resume's claim, retracted on release; never written by a plain Run write"}

   {:db/ident :run/resumed-by
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "On a resumed Run: the Run that continues it from its checkpoint. Set once by the claim, never retracted"}

   {:db/ident :run/resumes
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "On a resumed Run's successor: the Run it continues (its :run/resumed-by). Immutable"}

   {:db/ident :run/search
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "The search this Run was a member of, EDN: its id and policy, the Run's weight and the decision on its world (dvergr.agent.search, doc/design/runs-as-worlds.md)"}

   {:db/ident :run/role
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "The part a Run plays for its parent (:candidate, :judge, :member, ...); spend is summed by it over a subtree (dvergr.agent.budget)"}

   {:db/ident :run/status
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :run/created-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident :run/started-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :run/updated-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident :run/ended-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident :run/reason
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :run/error
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}])

;; ============================================================================
;; Verified Attempt Schema
;; ============================================================================

(def attempt-schema
  "Immutable typed index for one trusted evaluation certification.

   Exact EnvironmentDef, AgentDef, receipt, and evidence values live in the
   content-addressed payload. Runs, messages, and checks remain typed joins so
   benchmark and UI queries never need to scan opaque payloads."
  [{:db/ident :evaluation.writer/token
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "One-use process-local capability attached to a trusted evaluation projection transaction"}

   {:db/ident :attempt/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt/chat
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/run
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/unique :db.unique/value
    :db/doc "Terminal root Run; exactly one trusted Attempt per Run"}

   {:db/ident :attempt/content-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/unique :db.unique/value
    :db/doc "Exact trusted AttemptReceipt content identity"}

   {:db/ident :attempt/payload-blob
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Immutable CAS reference for exact EnvironmentDef, AgentDef, receipt, and evidence"}

   {:db/ident :attempt/payload-ref
    :db/valueType :db.type/store-ref
    :db/cardinality :db.cardinality/one
    :db/doc "GC-tracked immutable exact Attempt payload"}

   {:db/ident :attempt/artifact-refs
    :db/valueType :db.type/store-ref
    :db/cardinality :db.cardinality/many
    :db/doc "GC-tracked immutable artifacts the Attempt's payload names (its effect log), written with it"}

   {:db/ident :attempt/payload-codec
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt/environment-id
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/environment-version
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt/environment-content-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/verifier-id
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/verifier-version
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt/provider
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/model
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/status
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/started-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/elapsed-ms
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt/certified-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/reward
    :db/valueType :db.type/double
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/agent-def-hash
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/program-kind
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/interpreter-version
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt/prompt-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt/inputs-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "What the Attempt's candidate was presented with beyond its AgentDef and EnvironmentDef (system prompt, tools, resolved model), as a content id; a resume keeps the Attempt only while its cell would get the same"}

   {:db/ident :attempt/model-resolution
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt/model-steps
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt/evidence-content-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt/evidence-runs
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/index true}

   {:db/ident :attempt/evidence-messages
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/index true}

   {:db/ident :attempt/settlement-intent
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt/microdollars
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "What the Attempt's model calls cost, in microdollars (0 when unpriced)"}

   {:db/ident :attempt/spend-priced?
    :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one
    :db/doc "Whether the exact receipt records a complete measured bill; false is not a zero-cost claim"}

   {:db/ident :attempt/usage-reported?
    :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one
    :db/doc "Whether both input and output token counts were reported, including explicit zeros"}

   {:db/ident :attempt/notional-priced?
    :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one
    :db/doc "Whether list-price cost is recorded completely, independently of billed cost"}

   {:db/ident :attempt/notional-microdollars
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "What the Attempt's tokens are worth at list price, in microdollars, when a subscription model made them (dvergr.agent.spend)"}

   {:db/ident :attempt/experiment-content-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "The ExperimentDef this Attempt is a cell of, when it is one"}

   {:db/ident :attempt/experiment-candidate
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "The experiment candidate this Attempt ran, when it is a cell"}

   {:db/ident :attempt/checks
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/isComponent true}

   {:db/ident :attempt.check/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident :attempt.check/key
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attempt.check/passed?
    :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one
    :db/index true}])

;; ============================================================================
;; Certified Experiment Scorecard Schema
;; ============================================================================

(def experiment-key-schema
  "The opaque id of each ExperimentDef run in a Room
   (`dvergr.room.store/-experiment-key!`): created once, inside a
   transaction, so concurrent first runs share it."
  [{:db/ident :experiment-key/scope
    :db/valueType :db.type/string
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one
    :db/doc "The Room's chat id and the ExperimentDef's content id: one key per Room and definition"}
   {:db/ident :experiment-key/chat
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc "The Room's chat"}
   {:db/ident :experiment-key/content-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "The ExperimentDef's content id"}
   {:db/ident :experiment-key/key
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Its opaque id in this Room: random, independent of the definition"}])

(def scorecard-schema
  "Immutable typed index for one complete certified Experiment scorecard.

   The canonical ExperimentDef, entries, and summaries live in the immutable
   payload. Typed Attempt joins and candidate summaries make provenance and
   leaderboard queries available without scanning that payload."
  [{:db/ident :scorecard/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident :scorecard/chat
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :scorecard/payload-blob
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident :scorecard/payload-codec
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :scorecard/payload-ref
    :db/valueType :db.type/store-ref
    :db/cardinality :db.cardinality/one}

   {:db/ident :scorecard/experiment-id
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :scorecard/experiment-version
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident :scorecard/experiment-content-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :scorecard/dataset-id
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :scorecard/dataset-version
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident :scorecard/dataset-content-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :scorecard/stored-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :scorecard/attempts
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/index true}

   {:db/ident :scorecard/summaries
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/isComponent true}

   {:db/ident :scorecard.summary/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident :scorecard.summary/candidate-id
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :scorecard.summary/candidate-content-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :scorecard.summary/attempt-count
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident :scorecard.summary/passed-count
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident :scorecard.summary/reward-sum
    :db/valueType :db.type/double
    :db/cardinality :db.cardinality/one}

   {:db/ident :scorecard.summary/reward-mean
    :db/valueType :db.type/double
    :db/cardinality :db.cardinality/one
    :db/index true}])

;; ============================================================================
;; Attention Schema
;; ============================================================================

(def review-schema
  "Reviews of retained worlds (`dvergr.agent.review`): the decision on one
   world, with its checks and verdict as an exact EDN payload and a typed index
   for listing."
  [{:db/ident :review/id
    :db/valueType :db.type/uuid
    ;; an identity: a merge that replays a Review the parent already holds
    ;; (a fork inherits the room's Reviews) upserts it instead of colliding.
    ;; A different payload under a stored id is refused by the store (checked
    ;; before and after the write); ids are random, so only a bug writes one.
    ;; Rooms that installed it as :db.unique/value are updated on connect.
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident :review/chat
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :review/run-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :review/world
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident :review/decision
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :review/reviewed-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :review/payload-edn
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "The exact Review record, as EDN"}])

(def attention-schema
  "Durable participant-specific control/memory projections over Room messages."
  [{:db/ident :attention/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident :attention/chat
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attention/participant
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attention/message-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attention/decision-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Stable decision identified by an applied disposition fact"}

   {:db/ident :attention/run-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attention/result-run-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/index true
    :db/doc "Successor Run whose durable creation discharged an enqueue"}

   {:db/ident :attention/memory
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :attention/activation
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :attention/control
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :attention/at
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :attention/priority
    :db/valueType :db.type/double
    :db/cardinality :db.cardinality/one}

   {:db/ident :attention/status
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/index true}

   {:db/ident :attention/reason
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}

   {:db/ident :attention/metadata-edn
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Non-authoritative policy metadata; never interpreted as control"}

   {:db/ident :attention/created-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/index true}])

;; ============================================================================
;; Full Schema
;; ============================================================================

;; ============================================================================
;; Ledger Schema (detailed cost tracking with numéraire conversion)
;; ============================================================================

(def ledger-schema
  "Schema for detailed ledger entries with microdollar cost tracking.
   Microdollars (μ$) are the numéraire: 1 USD = 1,000,000 μ$"
  [{:db/ident :ledger/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one
    :db/doc "Unique identifier for ledger entry"}

   {:db/ident :ledger/context
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc "Reference to chat/context this entry belongs to"}

   {:db/ident :ledger/timestamp
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc "When this entry was recorded"}

   {:db/ident :ledger/resource
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Resource type: :token-input :token-output :web-search etc."}

   {:db/ident :ledger/amount
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Amount in natural units (tokens, calls, ms)"}

   {:db/ident :ledger/cost-microdollars
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Cost in microdollars (1 USD = 1,000,000)"}

   {:db/ident :ledger/model
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Model ID if LLM-related"}

   {:db/ident :ledger/provider
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Provider: :anthropic :fireworks :brave etc."}

   {:db/ident :ledger/tool
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Tool name if tool-related"}

   {:db/ident :ledger/metadata
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Additional metadata as EDN"}])

;; ============================================================================
;; Budget Schema (context-level budget tracking)
;; ============================================================================

(def budget-schema
  "Schema for budget tracking at context level.
   Uses microdollars as the unit of account."
  [{:db/ident :budget/context
    :db/valueType :db.type/ref
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one
    :db/doc "Reference to chat/context (one budget per context)"}

   {:db/ident :budget/total-microdollars
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Total budget allocated in microdollars"}

   {:db/ident :budget/used-microdollars
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Budget consumed so far in microdollars"}

   {:db/ident :budget/crossed-thresholds
    :db/valueType :db.type/double
    :db/cardinality :db.cardinality/many
    :db/doc "Set of threshold percentages already crossed (0.5, 0.75, 0.9, 0.95)"}])

;; ============================================================================
;; Pricing Schema (for DB-backed pricing - future use)
;; ============================================================================

(def pricing-schema
  "Schema for storing pricing in database.
   Enables dynamic price updates and historical cost recalculation."
  [{:db/ident :pricing/id
    :db/valueType :db.type/keyword
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one
    :db/doc "Pricing rule ID (e.g., :claude-sonnet-input)"}

   {:db/ident :pricing/resource
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Resource type this pricing applies to"}

   {:db/ident :pricing/model
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Model ID (for model-specific pricing)"}

   {:db/ident :pricing/microdollars-per-unit
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "Cost in microdollars per natural unit"}

   {:db/ident :pricing/effective-from
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc "When this pricing became effective"}])

;; ============================================================================
;; Room Schema (for persistent chat rooms)
;; ============================================================================

(def room-schema
  "Schema for rooms — persistent chat rooms mirroring Telegram groups or internal."
  [{:db/ident :room/type
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc ":telegram-mirror or :internal"}

   {:db/ident :room/telegram-chat-id
    :db/valueType :db.type/long
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident :room/slug
    :db/valueType :db.type/string
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one
    :db/doc "URL-friendly identifier for web routes"}

   {:db/ident :room/agent-ids
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/many}

   {:db/ident :message/source-user
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Display name of external sender"}

   {:db/ident :message/source-username
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident :message/source-user-id
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}

   ;; Room hierarchy
   {:db/ident :room/parent-id
    :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/doc "Parent room chat-id (nil = top-level, e.g., boardroom)"}

   {:db/ident :room/report-interval-ms
    :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc "How often to summarize to parent (0 = manual)"}

   ;; Message reactions (for voting/consensus)
   {:db/ident :message/reactions
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "EDN map of {emoji -> [agent-id ...]} reactions"}])

;; ============================================================================
;; Actor Schema (durable identity for agents, humans, external services)
;; ============================================================================

(def actor-schema
  "Persistent identity for participants in the system. Subsumes the
   in-memory registry: an actor row survives daemon restart.

   :actor/kind is one of:
     :agent     — LLM-driven participant (a discourse Participant at runtime)
     :human     — a user account (their tasks land in their inbox)
     :external  — an MCP endpoint (invocation = tools/call)
     :service   — built-in daemon-level service actor

   :actor/external-refs links an internal account to channel identities
   (Telegram-user-id, Slack id, email, etc.) as an EDN-encoded map."
  [{:db/ident :actor/id
    :db/valueType :db.type/keyword
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one
    :db/doc "Stable, globally-unique identity"}

   {:db/ident :actor/kind
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc ":agent | :human | :external | :service"}

   {:db/ident :actor/name
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Display name"}

   {:db/ident :actor/skills
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/many
    :db/doc "Skill tags this actor provides"}

   {:db/ident :actor/profile-ref
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Reference to a markdown profile (e.g. \"var.md\")"}

   {:db/ident :actor/system-prompt
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "The agent's persona / system prompt. Authoritative + value-semantic
             (forks with the actor row); the built-in resources/agents/<id>.md is
             a read-only fallback when this is unset."}

   {:db/ident :actor/status
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc ":online | :offline | :busy | :retired"}

   {:db/ident :actor/created-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident :actor/cost
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "EDN-encoded cost map (e.g. {:dollars-per-task 0.25})"}

   {:db/ident :actor/config
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "EDN-encoded kind-specific config (model, provider, MCP url...)"}

   {:db/ident :actor/external-refs
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "EDN-encoded map: {:telegram <id> :slack <id> :email <str>}"}

   {:db/ident :actor/skill-priorities
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "EDN-encoded map {skill-kw → int-priority}; overrides kind default"}])

;; ============================================================================
;; Room Assignment Schema (actor participation + dispatch policy)
;; ============================================================================

(def assignment-schema
  "A durable actor assignment to a room. Assignment is intentionally richer
   than presence: it records why an actor is in the room and when an inbound
   message should wake it. Runtime presence and run state are projections over
   this relation, not fields on it.

   `:assignment/config` is EDN so clients can add actor- or role-specific
   settings without creating a second application-owned assignment record."
  [{:db/ident :assignment/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident :assignment/room
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc "Assigned room, identified by :room/id"}

   {:db/ident :assignment/actor
    :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc "Assigned actor, identified by :actor/id"}

   {:db/ident :assignment/role
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc ":lead | :specialist | :reviewer | :observer"}

   {:db/ident :assignment/response-policy
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc ":always | :mention | :manual"}

   {:db/ident :assignment/config
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "EDN-encoded assignment-specific configuration"}

   {:db/ident :assignment/created-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident :assignment/updated-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}])

;; ============================================================================
;; Task Schema (skill dispatches to humans / externals)
;; ============================================================================

(def task-dispatch-schema
  "Tasks dispatched to actors via skills/dispatch!. Phase D introduces
   this for :human and :external actors (agents don't need a task row;
   they get the message in their inbox directly). Status flows:
     :pending → :accepted → :completed
                          → :ignored (timeout / declined)
   The :task/from-actor records who dispatched (nil if user-initiated)."
  [{:db/ident :task/id
    :db/valueType :db.type/uuid
    :db/unique :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident :task/actor-id
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Assignee — references :actor/id"}

   {:db/ident :task/from-actor
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Dispatcher — :actor/id, or omitted if user-initiated"}

   {:db/ident :task/room-id
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Discourse Room id where the task was posted"}

   {:db/ident :task/skill
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc "Skill that was dispatched"}

   {:db/ident :task/content
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident :task/status
    :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc ":pending | :accepted | :completed | :ignored"}

   {:db/ident :task/created-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident :task/completed-at
    :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident :task/result
    :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc "Free-form result text supplied when completed"}])

;; Forward declaration for use in create-chat-db!
(declare get-tool-registry)

;; ============================================================================
;; Full Schema
;; ============================================================================

(def full-schema
  "Complete chat schema for dvergr.

   RF5 S3: `:pricing/*` (truly-global, read-mostly config) has moved to
   `dvergr.system.db` and is no longer installed here. `:actor/*` is now
   OWNED by system-db too (S3a) but is kept in this vector until the S4
   full-schema split (several test fixtures install-schema! then write
   `:actor/*` to that conn). The formal `:proposal/*` family was removed
   (the datahike-backed proposal lifecycle was deleted — the live merge
   review rides bus messages via `discourse/propose-merge!`). `:room/*`/
   `:task/*` follow in their own S3/S4 slices."
  (let [attrs (concat chat-schema
                      message-schema
                      run-schema
                      acquisition/schema
                      attempt-schema
                      scorecard-schema
                      experiment-key-schema
                      attention-schema
                      review-schema
                      tool-call-schema
                      ledger-schema
                      budget-schema
                      knowledge-schema
                      task-schema
                      room-schema
                      actor-schema
                      assignment-schema
                      task-dispatch-schema)
        by-ident (group-by :db/ident attrs)]
    ;; A few task declarations overlap. Keep the last assertion of each field
    ;; so comparing against the installed schema uses the effective value.
    (mapv #(apply merge (by-ident %)) (distinct (map :db/ident attrs)))))

;; ============================================================================
;; Schema Installation
;; ============================================================================

(defn- schema-changes [db]
  (let [installed (d/schema db)]
    (filterv (fn [attr]
               (let [current (get installed (:db/ident attr))]
                 (not= attr (select-keys current (keys attr)))))
             full-schema)))

(defn install-schema!
  "Install missing or changed chat schema declarations into a connection."
  [conn]
  (when (seq (schema-changes @conn))
    ;; A fork or re-open already has the schema. For an upgrade, compute the
    ;; changes again on the writer's basis in case another writer installed it.
    (d/transact conn [[:db.fn/call schema-changes]])))

(defn create-chat-db!
  "Create a new datahike database for a chat with schema installed.

   Installs:
   - Core chat schema (messages, participants, etc.)
   - Tool input schemas (auto-generated from tool registry)
   - Web search schema (for search results and fetched pages)

   Args:
     cfg - Datahike config (e.g., {:store {:backend :mem :id \"chat-123\"}})"
  [cfg]
  (when-not (d/database-exists? cfg)
    (d/create-database cfg))
  (let [conn (d/connect cfg)]
    ;; Install core schema
    (install-schema! conn)
    ;; Install all tool schemas from registry
    (when-let [registry (get-tool-registry)]
      (tool-schema-store/install-all-tool-schemas! conn registry))
    conn))

(deftype ^:private ConnectionKey [^java.lang.ref.WeakReference reference ^int identity-hash]
  Object
  (hashCode [_] identity-hash)
  (equals [this other]
    (or (identical? this other)
        (and (instance? ConnectionKey other)
             (let [a (.get reference)
                   b (.get ^java.lang.ref.WeakReference (.-reference ^ConnectionKey other))]
               (and (some? a) (identical? a b)))))))

(defonce ^:private schema-cleaner (java.lang.ref.Cleaner/create))
(defonce ^:private ensured-conns (java.util.HashMap.))
(defonce ^:private ensured-dynamic-tool-schemas (java.util.HashMap.))

(defn- connection-key [conn]
  (ConnectionKey. (java.lang.ref.WeakReference. conn) (System/identityHashCode conn)))

(defn- clean-connection-key! [^java.util.Map cache key]
  (locking cache
    ;; A delayed callback cannot erase a replacement, even for the same conn.
    (when (identical? key (:key (.get cache key))) (.remove cache key))))

(defn- ensure-cached-schema! [^java.util.Map cache conn request ready? install]
  (try
    (loop []
      (let [probe (connection-key conn)
            [mode key entry same-request?]
            (locking cache
              (let [before (.get cache probe)]
                (cond
                  (ready? (:installed before)) [:ready]
                  (:pending before)
                  (let [pending (:pending before)]
                    (when (identical? (Thread/currentThread) (:owner pending))
                      (throw (ex-info "Schema ensure reentered its own installation"
                                      {:type ::reentrant-ensure :request request})))
                    [:wait nil pending (= request (:request pending))])
                  :else
                  (let [key (or (:key before) probe)
                        cleanable (or (:cleanable before)
                                      (.register schema-cleaner conn
                                                 ^Runnable #(clean-connection-key! cache key)))
                        entry {:key key :cleanable cleanable :installed (:installed before)
                               :pending {:owner (Thread/currentThread) :request request :done (promise)}}]
                    (.put cache key entry)
                    [:install key entry]))))]
        (case mode
          :ready nil
          :wait (let [[status error] @(:done entry)]
                  (if (and (= :error status) same-request?) (throw error) (recur)))
          :install
          (let [done (get-in entry [:pending :done])]
            (try
              (let [installed (install (:installed entry))]
                (locking cache
                  (.put cache key (-> entry (dissoc :pending) (assoc :installed installed))))
                (deliver done [:ok nil]))
              (catch Throwable error
                (let [removed? (locking cache
                                 (when (identical? entry (.get cache key))
                                   (if (nil? (:installed entry))
                                     (do (.remove cache key) true)
                                     (do (.put cache key (dissoc entry :pending)) false))))]
                  ;; Unregister an abandoned fresh key's action: repeated failed
                  ;; installs on a live conn must not accumulate Cleaner history.
                  (when removed? (.clean ^java.lang.ref.Cleaner$Cleanable (:cleanable entry)))
                  (deliver done [:error error])
                  (throw error))))))))
    (finally (java.lang.ref.Reference/reachabilityFence conn))))

(defn ensure-tool-use-schemas!
  "Ensure schemas for registered tools appearing in `tool-uses` exist on
   `conn`. Rooms install the registry known at provisioning time, but trusted
   hosts may register semantic tools later; their first durable use must remain
   transactable. Unknown tool calls still use the raw-EDN fallback schema."
  ([conn tool-uses]
   (ensure-tool-use-schemas! conn tool-uses (get-tool-registry)))
  ([conn tool-uses registry]
   (doseq [tool-name (into #{} (keep :tool-use/name) tool-uses)
           :let [tool (get registry tool-name)]
           :when tool]
     (let [fingerprint (select-keys tool [:name :parameters])]
       (ensure-cached-schema!
        ensured-dynamic-tool-schemas conn [tool-name fingerprint]
        #(= fingerprint (get % tool-name))
        (fn [installed]
          (tool-schema-store/install-tool-schema! conn tool)
          (assoc installed tool-name fingerprint)))))
   conn))

(defn ensure-full-schema!
  "Ensure the full schema is installed on `conn` — exactly once per process
   per connection. Inherited declarations are reused, and subsequent calls
   on the same connection are a cheap no-op.

   Installs (first call only):
   - Core chat schema
   - Tool input schemas (from tool registry)
   - Knowledge schema (for compaction note creation)

   Schema is a DB-provisioning concern: call this when a connection is
   created/registered (daemon startup, per-room DB). It is safe to call
   anywhere. The guard runs provisioning at most once on each connection."
  [conn]
  (ensure-cached-schema!
   ensured-conns conn ::full-schema boolean
   (fn [_]
     (install-schema! conn)
     (when-let [registry (get-tool-registry)]
       (tool-schema-store/install-all-tool-schemas! conn registry))
     true))
  conn)

;; ============================================================================
;; Helper Functions
;; ============================================================================

(defn create-chat-entity
  "Create a chat entity map for transacting.

   Args:
     opts - Map with :id, :title, :budget, etc."
  [{:keys [id title description budget]}]
  (cond-> {:chat/id (or id (random-uuid))
           :chat/title (or title "Untitled Chat")
           :chat/status :active
           :chat/budget-total (or budget 0)
           :chat/budget-used 0
           :chat/created-at (java.util.Date.)
           :chat/updated-at (java.util.Date.)}
    description (assoc :chat/description description)))

(defn- get-tool-registry-atom
  "Dynamically resolve the registry atom without introducing a schema/tools
   namespace cycle."
  []
  (try
    @(load/resolve! 'dvergr.tools/registry)
    (catch Exception _ nil)))

(defn- get-tool-registry
  "Dynamically get the tool registry to avoid circular deps.
   Returns the registry map (not the atom)."
  []
  (some-> (get-tool-registry-atom) deref))

(defn- serialize-tool-use
  "Serialize a tool-use for Datahike storage.

   Converts :tool-use/input map to a structured entity using the tool's
   JSON Schema definition. All inputs become entities - no EDN strings.

   DEGRADES (never throws): if the tool is unregistered (a model can hallucinate
   a tool name, e.g. the sandbox ns \"intake.hn\" vs the real tool \"clojure_eval\"), the input isn't a
   map, or schema conversion fails, the input is preserved as a raw-EDN fallback
   entity (`:tool-input.raw/*`) rather than dropped — so the durable record keeps
   the arguments (queryable later, and round-trippable on replay) and the write
   is always transactable. Persisting an agent's turn must not crash on a bad
   tool call — tool EXECUTION returns the \"unknown tool\" / validation error the
   model then recovers from."
  [registry tool-use]
  (let [tool-name (:tool-use/name tool-use)
        input     (:tool-use/input tool-use)
        tool-def  (get registry tool-name)
        entity    (when (and tool-def (map? input))
                    (try (tool-schema/tool-input->entity tool-def input)
                         (catch Throwable e
                           (tel/log! {:level :warn :id :schema/tool-input-unconvertible
                                      :data {:tool-name tool-name :error (.getMessage e)}}
                                     "tool input could not be structured — falling back to raw EDN")
                           nil)))]
    (cond
      entity
      (assoc tool-use :tool-use/input entity)

      ;; No structured entity, but there IS an input: preserve it verbatim as raw
      ;; EDN instead of dropping it. Always transactable (a string), and
      ;; reconstructable on replay (see agent/tool-use-input->args).
      (some? input)
      (do
        (when-not tool-def
          (tel/log! {:level :warn :id :schema/unregistered-tool-use
                     :data {:tool-name tool-name :available (keys registry)}}
                    (str "tool-use for unregistered tool '" tool-name
                         "' stored with raw-EDN input (likely a model hallucination)")))
        ;; its text within the argument's bounds, else none: printing an
        ;; input of any size or depth must not fail the turn
        (assoc tool-use :tool-use/input
               (tool-schema/raw-input->entity
                tool-name
                (when (cbor/within? input argument-limits)
                  (artifact/canonical-edn-within input (:max-bytes argument-limits))))))

      ;; No input at all — a legitimately arg-less call.
      :else
      (dissoc tool-use :tool-use/input))))

(defn- create-message-entity*
  "Create a message entity map for transacting.

   Args:
     opts - Map with :chat-id, :role, :content, :tokens, :tool-uses, etc.

   Tool-uses are stored as component entities with input serialized to EDN.
   The :message/tool-uses key references the tool-use entities."
  [registry {:keys [chat-id role content reasoning tokens important? compacted? compacted-message-ids reply-to-id tool-uses tool-use-id turn-number]}]
  (cond-> {:message/id (random-uuid)
           :message/chat [:chat/id chat-id]
           :message/role (or role :user)
           :message/content content
           :message/created-at (java.util.Date.)
           :message/compacted? false}
    (seq reasoning) (assoc :message/reasoning reasoning)
    tokens (assoc :message/tokens (long tokens))
    important? (assoc :message/important? true)
    compacted? (assoc :message/compacted? true)
    (seq compacted-message-ids) (assoc :message/compacted-message-ids (vec compacted-message-ids))
    reply-to-id (assoc :message/reply-to [:message/id reply-to-id])
    (seq tool-uses) (assoc :message/tool-uses
                           (mapv (partial serialize-tool-use registry) tool-uses))
    tool-use-id (assoc :message/tool-use-id tool-use-id)
    turn-number (assoc :message/turn-number (long turn-number))))

(defn- with-positions
  "`msg` with each of its tool uses' index among them
   (`:tool-use/position`), the occurrence its call record names too
   (`:tool-call/position`), when `db` has the attribute."
  [db msg]
  (if (and (seq (:message/tool-uses msg)) (contains? (d/schema db) :tool-use/position))
    (update msg :message/tool-uses
            #(into [] (map-indexed (fn [i tu] (assoc tu :tool-use/position (long i)))) %))
    msg))

(defn assign-message-seq
  "Transaction function, the one every first write of a message goes
   through (a Run chat's, `with-message-seq`; a room store's, single and
   batch): `msg` with `:message/seq` one past the greatest of its chat's
   messages in `db` (the writer's basis, so concurrent adds never share
   one), and its tool uses numbered in their order (`with-positions`). A
   message already in `db` (a retry of a write whose acknowledgement was
   lost) is left as it is: nothing is written, so it keeps its place and
   its components, whatever order a retry gives them. A database without
   the attribute gets `msg` as it is."
  [db msg]
  (cond
    (some->> (:message/id msg) (vector :message/id) (d/entity db))
    []

    (not (contains? (d/schema db) :message/seq))
    [(with-positions db msg)]

    :else
    (let [chat (some->> (:message/chat msg) (d/entity db) :db/id)
          top (when chat
                (d/q '[:find (max ?s) .
                       :in $ ?c
                       :where [?m :message/chat ?c] [?m :message/seq ?s]]
                     db chat))]
      [(assoc (with-positions db msg) :message/seq (inc (long (or top 0))))])))

(defn with-message-seq
  "The transaction data that adds message entity `msg` with its durable
   place in its chat and its tool uses' positions (`assign-message-seq`)."
  [msg]
  [[:db.fn/call assign-message-seq msg]])

(defn create-message-entity
  "Create a message entity using one coherent snapshot of the tool registry."
  [opts]
  (if-let [registry-atom (get-tool-registry-atom)]
    (locking registry-atom
      (create-message-entity* @registry-atom opts))
    (create-message-entity* {} opts)))

(defn create-message-entity!
  "Ensure and serialize a message's tool inputs from one registry revision."
  [conn opts]
  (if-let [registry-atom (get-tool-registry-atom)]
    (locking registry-atom
      (let [registry @registry-atom]
        (ensure-tool-use-schemas! conn (:tool-uses opts) registry)
        (create-message-entity* registry opts)))
    (create-message-entity* {} opts)))

;; ============================================================================
;; Tool Call Queries (for UI rendering)
;; ============================================================================

(defn close-orphaned-tool-calls!
  "Mark every tool call `conn` records as `:running` as `:error`: nothing runs
   when a room is opened at boot, so such a call's process stopped while it
   ran. Returns how many it closed."
  [conn]
  (let [ids (d/q '[:find [?id ...]
                   :where [?c :tool-call/status :running] [?c :tool-call/id ?id]]
                 (d/db conn))]
    (when (seq ids)
      (let [now (java.util.Date.)]
        (d/transact conn (mapv (fn [id]
                                 {:tool-call/id id
                                  :tool-call/status :error
                                  :tool-call/error? true
                                  :tool-call/result "{:type :error, :error \"the process stopped while this ran\"}"
                                  :tool-call/ended-at now})
                               ids))))
    (count ids)))

(defn get-tool-calls-for-message
  "Get tool-call analytics for a message's tool uses.
   Returns tool calls joined by tool-use-id.

   Useful for rendering tool call status, duration, and errors in the UI."
  [conn message-id]
  (let [db (d/db conn)
        ;; Get tool-use-ids from the message
        tool-use-ids (d/q '[:find [?tuid ...]
                            :in $ ?mid
                            :where
                            [?m :message/id ?mid]
                            [?m :message/tool-uses ?tu]
                            [?tu :tool-use/id ?tuid]]
                          db message-id)]
    (when (seq tool-use-ids)
      (vec (for [tuid tool-use-ids]
             (d/q '[:find (pull ?tc [:tool-call/name :tool-call/status
                                     :tool-call/authorization-decision
                                     :tool-call/authorization-source
                                     :tool-call/duration-ms :tool-call/error?
                                     :tool-call/started-at]) .
                    :in $ ?tuid
                    :where [?tc :tool-call/tool-use-id ?tuid]]
                  db tuid))))))

(defn get-turn-summary
  "Get a summary of tool calls grouped by turn number for a chat.
   Returns [{:turn N :tool-calls [{:name :status :duration-ms :error?}]}]

   Useful for rendering turn boundaries and collapsed tool call groups."
  [conn chat-id]
  (let [db (d/db conn)
        ;; Get all assistant messages with tool uses, grouped by turn
        messages (d/q '[:find [(pull ?m [:message/id :message/turn-number
                                         {:message/tool-uses [:tool-use/id :tool-use/name]}]) ...]
                        :in $ ?cid
                        :where
                        [?m :message/chat ?c]
                        [?c :chat/id ?cid]
                        [?m :message/role :assistant]
                        [?m :message/tool-uses _]]
                      db chat-id)]
    (->> messages
         (sort-by :message/turn-number)
         (mapv (fn [msg]
                 {:turn (:message/turn-number msg)
                  :message-id (:message/id msg)
                  :tool-calls (vec (for [tu (:message/tool-uses msg)
                                         :let [tc (d/q '[:find (pull ?tc [:tool-call/name :tool-call/status
                                                                          :tool-call/duration-ms :tool-call/error?]) .
                                                         :in $ ?tuid
                                                         :where [?tc :tool-call/tool-use-id ?tuid]]
                                                       db (:tool-use/id tu))]]
                                     (or tc {:tool-call/name (:tool-use/name tu)
                                             :tool-call/status :unknown})))})))))

;; ============================================================================
;; Knowledge Entity Helpers
;; ============================================================================

(defn create-entity
  "Create or update a knowledge entity from wiki-link data.

   If entity with title exists, updates contexts and mention count.
   Otherwise creates new entity.

   Args:
     conn - Datahike connection
     title - Entity title from [[Title]]
     contexts - Vector of context strings
     session-id - UUID of session that mentioned this"
  [conn title contexts session-id]
  (let [existing (d/q '[:find [?e ?mc]
                        :in $ ?t
                        :where
                        [?e :entity/title ?t]
                        [?e :entity/mention-count ?mc]]
                      @conn title)]
    (if existing
      ;; Update existing entity
      (let [[eid mention-count] existing]
        (d/transact conn [(cond-> {:db/id eid
                                   :entity/mention-count (inc mention-count)
                                   :entity/updated-at (java.util.Date.)}
                            (seq contexts) (update :entity/contexts
                                                   (fnil into [])
                                                   contexts)
                            session-id (update :entity/from-sessions
                                               (fnil conj [])
                                               session-id))]))
      ;; Create new entity
      (d/transact conn [{:entity/id (random-uuid)
                         :entity/title title
                         :entity/contexts (vec contexts)
                         :entity/from-sessions (if session-id [session-id] [])
                         :entity/mention-count 1
                         :entity/created-at (java.util.Date.)
                         :entity/updated-at (java.util.Date.)}]))))

(defn get-entity-by-title
  "Get entity by title, returns nil if not found."
  [conn title]
  (d/q '[:find (pull ?e [*]) .
         :in $ ?t
         :where [?e :entity/title ?t]]
       @conn title))

(defn list-entities
  "List all entities, optionally filtered.

   Options:
   - :limit - Max entities to return
   - :order-by - :mention-count, :updated-at, :title"
  [conn & {:keys [limit order-by]
           :or {limit 100
                order-by :mention-count}}]
  (let [entities (d/q '[:find [(pull ?e [*]) ...]
                        :where [?e :entity/id _]]
                      @conn)]
    (->> entities
         (sort-by (case order-by
                    :mention-count #(- (or (:entity/mention-count %) 0))
                    :updated-at #(- (.getTime (or (:entity/updated-at %) (java.util.Date. 0))))
                    :title :entity/title))
         (take limit))))

(defn list-entities-by-type
  "List entities filtered by type.

   Args:
   - conn  - Datahike connection
   - type  - Keyword type (:competitor, :client, :partner, :project, :technology)"
  [conn entity-type & {:keys [limit] :or {limit 100}}]
  (let [entities (d/q '[:find [(pull ?e [*]) ...]
                        :in $ ?type
                        :where [?e :entity/id _]
                        [?e :entity/type ?type]]
                      @conn entity-type)]
    (->> entities
         (sort-by #(- (or (:entity/mention-count %) 0)))
         (take limit))))

(defn link-entities
  "Create a link between two entities.

   Args:
     conn - Datahike connection
     from-title - Source entity title
     to-title - Target entity title"
  [conn from-title to-title]
  (let [from-id (d/q '[:find ?e .
                       :in $ ?t
                       :where [?e :entity/title ?t]]
                     @conn from-title)
        to-id (d/q '[:find ?e .
                     :in $ ?t
                     :where [?e :entity/title ?t]]
                   @conn to-title)]
    (when (and from-id to-id)
      (d/transact conn [[:db/add from-id :entity/links to-id]]))))

(comment
  ;; Example usage:

  ;; Create in-memory database
  (def cfg {:store {:backend :mem :id "test-chat"}})
  (def conn (create-chat-db! cfg))

  ;; Create a chat
  (def chat (create-chat-entity
             {:title "Implement authentication"
              :budget 10000}))
  (d/transact conn [chat])

  ;; Create a message
  (def msg (create-message-entity
            {:chat-id (:chat/id chat)
             :role :user
             :content "Please implement JWT authentication for the API."
             :tokens 15}))
  (d/transact conn [msg])

  ;; Query messages in chat
  (d/q '[:find [(pull ?m [*]) ...]
         :in $ ?cid
         :where
         [?m :message/chat ?c]
         [?c :chat/id ?cid]]
       @conn (:chat/id chat)))
