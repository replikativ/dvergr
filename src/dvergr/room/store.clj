(ns dvergr.room.store
  "PRoomStore — pluggable durability for a Room.

   Every Room (`dvergr.discourse.Room`) optionally carries a
   `:store`. When non-nil, the Room's bus persists every
   message-shaped event to the store via `-store-message!` inside
   `post!` (its `:durable-append!` hook), before the message is
   visible anywhere; a store failure fails the post. Consumers of Rooms never call
   the store directly — they post via `discourse/post!` and read via
   `room/messages` (which routes to the store when present, the bus
   log otherwise).

   The store also persists room *metadata* (title, parent, agent-ids,
   etc.); the daemon re-hydrates the registry from the system-db
   (`dvergr.rooms/hydrate-registry!`), not from here.

   Two impls ship:
     - dvergr.room.store.memory     — atom-backed; used by tests
     - dvergr.room.store.datahike   — the room's own messages store
                                       (`:chat/*` / `:message/*` /
                                       `:room/*` schema); a `:ctx`
                                       fork gets a branched one"
  (:require [clojure.edn :as edn]
            [clojure.string :as str]))

(defn room-connection
  "Borrow the Datahike connection of this Room's own message store, or nil
   when the store has none. Resolves a lazy store. For trusted hosts adding
   their own facts or pinning a read, within the Room lifetime. The caller
   must not release it. Use the Room APIs for Dvergr writes."
  [room]
  (some-> room :store :conn))

(defn validate-run-query!
  "Direct-child pagination is a separate mode from recursive/status queries."
  [{:keys [parent-run-id root-run-id status actor offset limit]}]
  (when (or (and parent-run-id
                 (or (not (uuid? parent-run-id)) root-run-id status actor
                     (and limit (not (and (integer? limit) (pos? limit) (<= limit 1000))))))
            (and (some? offset)
                 (not (and parent-run-id (integer? offset) (<= 0 offset 1000000)))))
    (throw (ex-info "Invalid direct-child Run query" {:type :room-store/invalid-run-query}))))

(defprotocol PRoomStore
  "Pluggable durability surface for Rooms. Implementations decide
   where data lives (Datahike, in-memory atom, KV store, etc.); the
   shape is the same.

   `room-id` is the Room's keyword id (its `:id` field). Implementations
   that need a UUID for their own storage layer compute one from the
   keyword (e.g. an alias lookup) — callers always pass the id."

  (-store-room! [this room-id metadata]
    "Persist room metadata. `metadata` is a map with at minimum
     :slug; may also carry :title :parent-id :agent-ids :telegram-chat-id
     :type :meta. Implementations are idempotent (re-storing updates).")

  (-load-room [this id-or-slug]
    "Look up a room by id (keyword) or slug (string). Returns the
     metadata map (same shape as -store-room! input) or nil.")

  (-delete-room! [this room-id]
    "Remove the room and all its messages from the store. Idempotent.")

  (-list-rooms [this]
    "Return every room metadata map known to the store, ordered by
     :updated-at descending (or any stable order). Used at daemon
     startup to re-hydrate the registry.")

  (-store-message! [this room-id message]
    "Persist a single Message. `message` is a discourse.Message record
     (with :id :from :to :content :ts :in-reply-to :thread-root-id :metadata) OR a
     map with the same keys. :from and non-nil :to are canonical keyword actor
     ids; :in-reply-to is the stable immediate-parent UUID,
     :thread-root-id is the stable topical-root UUID, and :metadata uses dvergr's
     typed durable vocabulary (role/source, audience/mentions, attachment,
     provenance, notification, tool-use and reasoning fields). Implementations
     replay these envelope fields losslessly and must be first-write-wins
     idempotent on :id — re-stores are no-ops. Unknown durable metadata is an
     error: extend the typed schema rather than adding an opaque encoding.
     Returns :inserted when this call won the immutable identity, :duplicate
     when the id already existed, and :failed when durability was unavailable.")

  (-message-thread-root [this room-id message-id]
    "Return one message's stable topical-root UUID inside `room-id`, or nil.
     This bounded lookup lets the authoritative Room derive and validate a
     reply's thread without trusting a client-supplied ancestor.")

  (-list-messages [this room-id {:keys [limit since thread-root-id run-ids message-ids]}]
    "Return messages in chronological order. :limit caps result size
     (default impl-specific); :since is an instant — only messages
     after that ts are returned; :thread-root-id restricts the result to one
     topical projection before the limit is applied. :run-ids and :message-ids
     select execution-correlated or exact envelope identities before limiting;
     they are combined as a union and support bounded Run-tree observation.
     Thread and execution projections are distinct query modes and cannot be
     combined.")

  (-store-run! [this room-id run]
    "Create or update a durable Run projection owned by `room-id`. Run identity,
     kind, room, actor, trigger, parent, and start timestamps are immutable by
     contract; lifecycle updates change status and terminal fields.")

  (-load-run [this room-id run-id]
    "Return one durable Run by UUID when it belongs to `room-id`, else nil.")

  (-list-runs [this room-id {:keys [limit status actor root-run-id]}]
    "Return recent Runs, newest first. Optional :status and :actor filters are
     applied before :limit. :root-run-id restricts to that structural Run and
     all descendants before limiting. Structural traversal cannot be combined
     with :status or :actor; callers should project the bounded subtree and
     filter it explicitly. :parent-run-id is a separate direct-child mode,
     with optional nonnegative :offset and bounded :limit. It sorts descending
     by started-at and string UUID and cannot combine with other filters."))

(defprotocol PRunCheckpointStore
  "Optional Run checkpoints (port step 7, `dvergr.agent.checkpoint`): one
   record per holding row, written by its producer at a turn gap, moved onto a
   resumed Run's successor by the claim. Each write is decided by one
   transaction against its own database value."
  (-record-run-checkpoint! [this room-id run-id expected-id record prepared]
    "Publish `prepared` (the captured conversation) and make `record` the
     checkpoint of running Run `run-id`, its producer, when the row's current
     checkpoint id is `expected-id` (nil for none) and the record's step is
     above the current one's. Returns the row's checkpoint facts, acknowledged
     by the transaction report only; throws `:checkpoint-refused` when the
     writer refused, `:checkpoint-unacknowledged` when the outcome is unknown.")
  (-load-run-checkpoint [this room-id run-id]
    "`{:record r :messages ms}` of the checkpoint Run `run-id` holds, validated
     (id, Room, conversation, and the producer: the holder or one of its
     `:run/resumes` ancestors), or nil when it holds none.")
  (-admit-resumed-run! [this room-id run predecessor-id checkpoint-id]
    "Admit `run`, the successor of stopped Run `predecessor-id`, and move
     checkpoint `checkpoint-id` from the predecessor onto it, in one
     transaction. Returns the admitted Run.")
  (-release-run-checkpoint! [this room-id run-id checkpoint-id]
    "Retract checkpoint `checkpoint-id` from the failed or cancelled Run
     `run-id` that holds it. Returns true.")
  (-checkpoint-inventory [this room-id]
    "Every checkpoint this Room's rows hold, read from one database value:
     `{:basis-t t :held {checkpoint-id {:run holder :status s :ended-at d}}}`."))

(defprotocol PMessageSnapshot
  "Capture a stable ID predicate before a group commit, without scanning history."
  (-message-id-snapshot [store room-id]))

(defn message-id-snapshot [store room-id msgs]
  (if (satisfies? PMessageSnapshot store)
    (-message-id-snapshot store room-id)
    ;; Other stores can use the bounded exact-ID projection.
    (into #{} (map :id) (-list-messages store room-id {:message-ids (mapv :id msgs)
                                                       :limit (count msgs)}))))

(defprotocol PMessageBatchStore
  "Several messages of one Room in one durable write, in order."
  (-store-messages! [store room-id msgs]
    "Persist `msgs` (in order) as one write. Returns one status per message,
     as `-store-message!` would: :inserted, :duplicate or :failed."))

(defn store-messages!
  "Persist `msgs` of `room-id` in order: one write where the store can, else
   one per message. One status per message."
  [store room-id msgs]
  (if (satisfies? PMessageBatchStore store)
    (vec (-store-messages! store room-id msgs))
    ;; a message that throws is answered with its error; the ones written
    ;; before it keep their status (retrying them would read them back as
    ;; duplicates and never publish them)
    (mapv #(try (-store-message! store room-id %) (catch Throwable t t)) msgs)))

(defprotocol PResourceStore
  "Conserved resource authority cohabiting with durable Room control state.

   This deliberately exposes semantic wallet/transfer operations rather than a
   raw database connection. SCI programs receive still narrower closures over
   these operations, so they cannot mint authority or bypass the governor."

  (-open-resource-wallet! [this spec]
    "Open or idempotently re-open a wallet from {:id :owner :name :purpose}.")

  (-install-resource-unit! [this spec]
    "Install or idempotently re-install one conserved resource coordinate.")

  (-allocate-resource-wallet! [this wallet-spec transfer-spec]
    "Atomically open a live Run's wallet or a fresh dispatch reservation and
     grant its initial conserved vector. A reservation refunds its payer.
     The wallet and grant must match on every submission, including replay.
     A committed grant remains replayable after its Run has finished.")

  (-resource-balance [this account]
    "Return the current conserved vector for a wallet/account ref.")

  (-transfer-resources! [this spec]
    "Commit a governed :mint/:grant/:consume/:return transfer spec.")

  (-mark! [this id]
    "Record durable marker `id` (a uuid) in the ledger once: `:marked`, or
     `:exists` when it was recorded before.")

  (-marked? [this id]
    "Is durable marker `id` recorded in the ledger?")

  (-resource-receipt [this transfer-id]
    "Return the durable transfer receipt, or nil."))

(defprotocol PDispatchNotes
  "What the ledger's transfers do not say about a settled model dispatch:
   which model it called, what it reported and how it ended. A note names its
   dispatch, so the transfers of its reservation wallet give its amounts
   (`dvergr.resource.statement`)."
  (-note-dispatch! [this note]
    "Record `note` (a map with `:dispatch` its uuid and `:payer` the uuid of
     the wallet that paid) once; a replay of the same dispatch changes
     nothing.")
  (-dispatch-notes [this payer]
    "The notes of the dispatches wallet uuid `payer` paid, in no order."))

(defprotocol PDispatchSettlement
  "A ledger that can publish one reservation's final transfers and its
   dispatch note together. The caller has already frozen the commands."
  (-settle-dispatch! [this transfers note]
    "Commit the consume and/or return and the note atomically. Replaying
     the same group changes nothing. Never acknowledge a partial match."))

(defprotocol PTopUps
  "Money paid into the ledger from outside (`dvergr.resource/pay-in!`): a
   mint that names who paid it in and why."
  (-top-up! [this spec]
    "Commit the top-up `spec` (`:id :destination :resources :who :why`): one
     `:mint` with its who and why, in one transaction. A replay of the same
     top-up changes nothing; returns the receipt.")
  (-top-ups [this]
    "The ledger's top-ups, oldest first: `{:id :who :why :at :account
     :resources}`."))

(defprotocol PFundingChain
  "Draws on demand into a closable wallet from the wallets of its funding
   chain (`dvergr.resource/allocate-run!` `:draw-from`). Implemented by a
   store whose ledger carries the seal predicate: a draw is returned to its
   source at the destination's seal (`dvergr.resource.seal`)."
  (-draw-resources! [this spec]
    "Commit a `:grant` transfer spec (`:id :source :destination :resources`)
     marked as a draw, in one transaction. Replay as
     `-transfer-resources!`; a replayed id that is not a draw is an
     idempotency conflict.")
  (-funding-chain [this wallet]
    "The funding chain recorded with wallet uuid `wallet` when it was opened
     (a vector of wallet uuids), or nil."))

(defprotocol PWalletSeal
  "The ledger's wallet seal (`dvergr.resource.seal`): the authority on
   whether a closable wallet ended. Implemented by a store whose ledger
   carries the seal predicate."
  (-seal-wallet! [this spec]
    "Seal `{:wallet :exit :destination}`: `{:status :committed|:duplicate
     :seal s}`, or `{:status :absent}` when the wallet's account never came
     to exist. Throws while the seal cannot commit (a child still open, a
     stale sample); the caller tries again.")
  (-wallet-seal [this wallet]
    "The seal of wallet uuid `wallet`, or nil.")
  (-ledger-id [this]
    "The identity of the ledger this store holds (one close worker each).")
  (-recover-ledger! [this opts]
    "The cold-start recovery of this ledger (`dvergr.resource.seal/recover!`,
     opts `:default-root :log-plan!`), under its recovery fence: its plan's
     summary."))

(defprotocol PResourceReadView
  "Optional immutable, eager resource-ledger snapshot for attribution.
   Its :accounts (by UUID, with kind/purpose/run-id/balance) and :transfers
   must describe the same point in time. Unsupported stores must not substitute
   several live reads and silently present them as a coherent snapshot."
  (-resource-read-view [this]))

(defprotocol PAttentionStore
  "Participant-specific attention projections over immutable Room messages.

   Attention is control/memory state, not speech, so it deliberately does not
   travel through PRoomStore's message log. Implementations colocate it with the
   Room authority and make first-write identity durable."

  (-store-attention! [this room-id fact]
    "Persist one validated attention fact. Returns the stored fact.")

  (-list-attention [this room-id opts]
    "List attention facts, optionally restricted by exact :id, :participant,
     and :limit. Exact identity lookup is never subject to the history limit."))

(defprotocol PAttemptStore
  "Durable query projection for trusted, verified evaluation Attempts.

   The Attempt is owned by the same Room store as its terminal Run. Exact
   open-ended values may live in an immutable artifact store, but certification
   is not durable until this typed index and all artifact references commit."

  (-store-attempt! [this room-id attempt] [this room-id attempt artifacts]
    "Persist one immutable certified Attempt. The root Run must be terminal in
     this Room. Repeating identical content is idempotent; reusing the Run
     identity for different content is an error. `artifacts` (prepared
     values, `dvergr.artifact/prepare-value`) are what the Attempt's payload
     names by content address (its effect log): they are written with it and
     referenced from it, so they stay as long as the Attempt does; a store
     that cannot keep them refuses the Attempt.")

  (-load-attempt [this room-id attempt-id]
    "Return one exact certified Attempt by UUID in `room-id`, else nil.")

  (-list-attempts [this room-id opts]
    "Return recent certified Attempts newest first. Optional exact filters are
     :environment-id, :environment-content-id, :provider, :model, and :status;
     :limit is applied after filtering."))

(defprotocol PBoundedAttemptStore
  "Optional exact managed-Attempt reads under byte and relation ceilings.
   This is a read capability, not authorization or artifact retention. Stores
   without it must refuse rather than fall back to an unbounded loader."
  (-load-attempt-bounded [this room-id attempt-id limits]
    "Read one exact certified Attempt, or nil when absent from this Room.
     Validate all supplied limits; only lower native ceilings are accepted."))

(defprotocol PReviewStore
  "Reviews of retained worlds (`dvergr.agent.review`): one immutable record per
   review, holding its checks, the reviewer's verdict and the decision."

  (-store-review! [this room-id review]
    "Persist one validated Review. Repeating identical content is idempotent;
     different content under the same id is an error.")

  (-load-review [this room-id review-id]
    "Return one Review by id in `room-id`, else nil.")

  (-list-reviews [this room-id opts]
    "Return Reviews newest first. Optional exact filters :decision and
     :run-id; :limit (default 100) after filtering."))

(defprotocol PFactFeed
  "Notification of durable change: every message, Run, tool call, Attempt,
   Scorecard or ledger entry a store records. The one change feed views of a
   room's facts (progress, the Run tree, dashboards) re-read on."
  (-listen! [this key f]
    "Call `(f)` after every durable change. `key` is idempotent.")
  (-unlisten! [this key]
    "Stop calling the listener registered under `key`."))

(defprotocol PScorecardStore
  "Durable immutable projection of completed certified Experiments.

   A Scorecard contains the exact ExperimentDef and full cell matrix, while its
   Attempt references must resolve to already-certified Attempts in the same
   Room. It is a query/index projection, not another execution lifecycle."

  (-store-scorecard! [this room-id scorecard]
    "Persist one canonical completed Scorecard. Repeating identical content is
     idempotent. Its content identity has one authoritative Room owner across
     the store; claiming it from another Room or with different content is an
     error.")

  (-load-scorecard [this room-id scorecard-id]
    "Return one exact Scorecard by content UUID in `room-id`, else nil.")

  (-list-scorecards [this room-id opts]
    "Return recently stored Scorecards newest first. Optional exact filters are
     :experiment-id, :experiment-content-id, :dataset-id,
     :dataset-content-id, :candidate-id, and :candidate-content-id; :limit is
     applied after filtering."))

(defprotocol PBoundedScorecardStore
  "Optional managed Scorecard read with explicit payload and computation caps.
   Unsupported stores must refuse; callers must not fall back to an unbounded read."
  (-load-scorecard-bounded [this room-id scorecard-id limits]
    "Return an exact certified Scorecard in one Room, or nil. Validate limits at
     this boundary too, and bound relations before child or payload reads."))

(defprotocol POperationStore
  "Operation ids (`dvergr.room.operation`): the control store's record of
   each operation a caller named by id, keyed by its room and id (an id
   names one operation of its room): `{:operation/id :operation/room
   :operation/admission :operation/kind :operation/args-hash
   :operation/status :operation/admitted-at :operation/authz}` with the
   optional `:operation/run`, `:operation/run-room`, `:operation/result`,
   `:operation/error` and `:operation/settled-at`. Admission and settlement
   are each decided by one write against the store's current value; a record
   is never removed."
  (-operation-scope [this]
    "What this store's records are kept in (its connection, its state):
     identical for every store over the same records, so that a process
     orders its callers of one operation also across two stores over one
     connection.")
  (-admit-operation! [this room-id record]
    "Record `record` (status `:admitted`, `:operation/room` `room-id`)
     unless room `room-id` has a record with its id: `{:admitted stored}`
     when the stored record carries `record`'s unique `:operation/admission`
     token (this call wrote it, also when its write was not acknowledged),
     else `{:existing stored}`.")
  (-load-operation [this room-id op-id]
    "The record of operation `op-id` of room `room-id`, or nil.")
  (-settle-operation! [this room-id op-id outcome]
    "Move operation `op-id` of room `room-id` from `:admitted` to
     `(:operation/status outcome)` (`:completed`, `:failed` or
     `:cancelled`), with its `:operation/result` or `:operation/error`. Only
     the first settlement is written. Returns the stored record."))

(def operation-statuses #{:admitted :completed :failed :cancelled})

;; =============================================================================
;; Helpers
;; =============================================================================

(def durable-run-statuses
  "Lifecycle states stored in a Room. `:cancelling` is deliberately live-only:
   durable cancellation is acknowledged by the terminal `:cancelled` state."
  #{:running :waiting :completed :failed :cancelled})

(def terminal-run-statuses #{:completed :failed :cancelled})

(def durable-attention-keys
  #{:attention/id :attention/participant :attention/message-id
    :attention/decision-id :attention/run-id :attention/memory :attention/activation
    :attention/control :attention/at :attention/priority
    :attention/status :attention/reason :attention/metadata
    :attention/result-run-id :attention/created-at})

(defn attention-id
  "Deterministic identity for one decision or disposition over a message."
  [room-id participant message-id run-id phase]
  (java.util.UUID/nameUUIDFromBytes
   (.getBytes (pr-str [:dvergr/attention room-id participant message-id run-id phase])
              java.nio.charset.StandardCharsets/UTF_8)))

(def attention-semantic-keys
  [:attention/participant :attention/message-id :attention/run-id
   :attention/memory :attention/activation :attention/control :attention/at
   :attention/priority :attention/reason :attention/metadata])

(defn validate-attention-disposition!
  "Require an applied fact to match one existing ready decision exactly."
  [decision applied]
  (when-not decision
    (throw (ex-info "Applied attention references a missing decision"
                    {:type :room-store/orphan-attention-disposition
                     :applied applied})))
  (when-not (= :ready (:attention/status decision))
    (throw (ex-info "Only a ready attention decision can be applied"
                    {:type :room-store/invalid-attention-disposition
                     :decision decision :applied applied})))
  (when-not (= (:attention/id decision) (:attention/decision-id applied))
    (throw (ex-info "Applied attention references the wrong decision"
                    {:type :room-store/invalid-attention-disposition
                     :decision decision :applied applied})))
  (when-not (= (select-keys decision attention-semantic-keys)
               (select-keys applied attention-semantic-keys))
    (throw (ex-info "Applied attention axes differ from its decision"
                    {:type :room-store/attention-disposition-mismatch
                     :decision decision :applied applied})))
  (if (= :enqueue (:attention/activation applied))
    (when-not (uuid? (:attention/result-run-id applied))
      (throw (ex-info "Applied enqueue attention requires a successor Run"
                      {:type :room-store/missing-attention-result-run
                       :decision decision :applied applied})))
    (when (:attention/result-run-id applied)
      (throw (ex-info "Only applied enqueue attention may reference a successor Run"
                      {:type :room-store/unexpected-attention-result-run
                       :decision decision :applied applied}))))
  applied)

(defn validate-attention-result-run!
  "Require enqueue acknowledgement to name the exact successor execution."
  [applied result-run]
  (when (= :enqueue (:attention/activation applied))
    (when-not result-run
      (throw (ex-info "Applied enqueue attention references a missing successor Run"
                      {:type :room-store/missing-attention-result-run
                       :applied applied})))
    (when-not (and (= (:attention/participant applied) (:run/actor result-run))
                   (= (:attention/message-id applied) (:run/trigger result-run)))
      (throw (ex-info "Applied enqueue attention references an unrelated successor Run"
                      {:type :room-store/invalid-attention-result-run
                       :applied applied :result-run result-run}))))
  applied)

(def review-decisions #{:pending :merged :escalated :discarded})

(defn validate-review!
  "Validate one Review record (`dvergr.agent.review`) and return it."
  [review]
  (let [bad (fn [msg] (throw (ex-info msg {:type :room-store/invalid-review :review review})))]
    (when-not (uuid? (:review/id review)) (bad ":review/id must be a UUID"))
    (when-not (contains? review-decisions (:review/decision review))
      (bad (str ":review/decision must be one of " review-decisions)))
    (when-not (string? (:review/world review)) (bad ":review/world must be a string"))
    (when (and (:review/run-id review) (not (uuid? (:review/run-id review))))
      (bad ":review/run-id must be a UUID"))
    (when-not (inst? (:review/reviewed-at review)) (bad ":review/reviewed-at must be an instant"))
    (when-not (vector? (:review/checks review)) (bad ":review/checks must be a vector"))
    (when-not (= review (edn/read-string (pr-str review)))
      (bad "A Review must be portable EDN"))
    review))

(defn validate-attention!
  "Validate one durable participant attention projection and return it."
  [fact]
  (when-let [unknown (seq (remove durable-attention-keys (keys fact)))]
    (throw (ex-info "Unknown durable attention keys"
                    {:type :room-store/unknown-attention-keys
                     :unknown (set unknown)})))
  (doseq [k [:attention/id :attention/message-id]
          :let [v (get fact k)]]
    (when-not (uuid? v)
      (throw (ex-info (str k " must be a UUID")
                      {:type :room-store/invalid-attention :key k :fact fact}))))
  (when-not (keyword? (:attention/participant fact))
    (throw (ex-info ":attention/participant must be a keyword"
                    {:type :room-store/invalid-attention :fact fact})))
  (when (and (:attention/run-id fact) (not (uuid? (:attention/run-id fact))))
    (throw (ex-info ":attention/run-id must be a UUID"
                    {:type :room-store/invalid-attention :fact fact})))
  (when (and (:attention/result-run-id fact)
             (not (uuid? (:attention/result-run-id fact))))
    (throw (ex-info ":attention/result-run-id must be a UUID"
                    {:type :room-store/invalid-attention :fact fact})))
  (when (and (:attention/decision-id fact)
             (not (uuid? (:attention/decision-id fact))))
    (throw (ex-info ":attention/decision-id must be a UUID"
                    {:type :room-store/invalid-attention :fact fact})))
  (when (and (= :applied (:attention/status fact))
             (not (uuid? (:attention/decision-id fact))))
    (throw (ex-info "Applied attention requires :attention/decision-id"
                    {:type :room-store/invalid-attention :fact fact})))
  (doseq [[k allowed] [[:attention/memory #{:ignore :remember :include}]
                       [:attention/activation #{:none :enqueue :wake}]
                       [:attention/control #{:continue :integrate :restart :suspend :cancel}]
                       [:attention/at #{:now :next-safe-boundary :before-model :token
                                        :before-tool :after-tool :after-model :quiescent}]
                       [:attention/status #{:ready :deferred :invalid :applied
                                            :baseline-complete}]]
          :let [v (get fact k)]
          :when (and (some? v) (not (contains? allowed v)))]
    (throw (ex-info (str "Invalid durable " k)
                    {:type :room-store/invalid-attention :key k :value v})))
  (when (and (some? (:attention/priority fact))
             (not (number? (:attention/priority fact))))
    (throw (ex-info ":attention/priority must be numeric"
                    {:type :room-store/invalid-attention :fact fact})))
  (when (and (:attention/reason fact)
             (not (keyword? (:attention/reason fact))))
    (throw (ex-info ":attention/reason must be a keyword"
                    {:type :room-store/invalid-attention :fact fact})))
  (when (and (:attention/metadata fact)
             (not (map? (:attention/metadata fact))))
    (throw (ex-info ":attention/metadata must be a map"
                    {:type :room-store/invalid-attention :fact fact})))
  (when-let [metadata (:attention/metadata fact)]
    (let [round-trip
          (try
            (edn/read-string (pr-str metadata))
            (catch Throwable error
              (throw (ex-info ":attention/metadata must be round-trippable EDN"
                              {:type :room-store/invalid-attention-metadata
                               :metadata metadata}
                              error))))]
      (when-not (= metadata round-trip)
        (throw (ex-info ":attention/metadata must round-trip without type loss"
                        {:type :room-store/invalid-attention-metadata
                         :metadata metadata :round-trip round-trip})))))
  (when-not (instance? java.util.Date (:attention/created-at fact))
    (throw (ex-info ":attention/created-at must be an instant"
                    {:type :room-store/invalid-attention :fact fact})))
  (cond-> fact
    (some? (:attention/priority fact))
    (update :attention/priority double)))

(defn unapplied-attention
  "Return ready decisions that have no append-only applied disposition.

   This is recovery/audit input, not an instruction to replay blindly: the
   owning interpreter must reconcile the durable Run and effect boundary before
   deciding whether retry is safe."
  [facts]
  (let [applied (into #{}
                      (keep #(when (= :applied (:attention/status %))
                               (:attention/decision-id %)))
                      facts)]
    (->> facts
         (filter #(= :ready (:attention/status %)))
         (remove #(contains? applied (:attention/id %)))
         vec)))

(def job-run-kinds #{:workflow :experiment})

(def job-cleanup-attributes
  {:core :run/job-core-cleanup-ack :adapter :run/job-adapter-cleanup-ack})

(defn job-cleanup-ack-id
  "Versioned native evidence identity, bound to the exact Job and stage."
  [run-id stage]
  (when-not (and (uuid? run-id) (contains? job-cleanup-attributes stage))
    (throw (ex-info "Invalid Job cleanup witness identity" {:type :room-store/invalid-job-cleanup-ack})))
  (java.util.UUID/nameUUIDFromBytes
   (.getBytes (str "dvergr.job/" (name stage) "-cleanup-v1/" run-id)
              java.nio.charset.StandardCharsets/UTF_8)))

(defn job-cleanup-acknowledged? [run stage]
  (boolean (and (uuid? (:run/id run)) (job-run-kinds (:run/kind run))
                (= (job-cleanup-ack-id (:run/id run) stage)
                   (get run (get job-cleanup-attributes stage))))))

(defn family-return-ack-id [run-id]
  (when-not (uuid? run-id)
    (throw (ex-info "Invalid family acknowledgement identity" {:type :room-store/invalid-family-ack})))
  (java.util.UUID/nameUUIDFromBytes
   (.getBytes (str "dvergr.run/family-return-v1/" run-id) java.nio.charset.StandardCharsets/UTF_8)))

(defn family-return-acknowledged? [run]
  (boolean (and (uuid? (:run/id run))
                (= (family-return-ack-id (:run/id run)) (:run/family-return-ack run)))))

(def native-run-ack-attributes
  (conj (set (vals job-cleanup-attributes)) :run/family-return-ack))

(def durable-run-keys
  #{:run/id :run/kind :run/room :run/actor :run/trigger :run/parent
    :run/caused-by
    :run/status :run/created-at :run/started-at :run/updated-at :run/ended-at
    :run/reason :run/error
    :run/world :run/isolation :run/settlement-policy
    :run/settlement-status :run/settlement-reason :run/settlement-error
    :run/job-core-cleanup-ack :run/job-adapter-cleanup-ack :run/family-return-ack
    :run/job-offer :run/job-experiment :run/job-scorecard :run/job-result-state
    :run/roster :run/agent-version :run/program-kind
    :run/interpreter-version :run/agent-def-hash :run/chat-id
    ;; the part the Run plays for its parent (dvergr.agent.budget)
    :run/role
    ;; what its hirer handed to it, as EDN (dvergr.agent.run/on-behalf-of)
    :run/access
    ;; resuming (dvergr.agent.checkpoint): the checkpoint the row holds, as
    ;; EDN, its conversation, the Run that continued from it, and on a
    ;; successor the Run it continues
    :run/checkpoint :run/conversation-ref :run/resumed-by :run/resumes
    ;; a search's record on each member (dvergr.agent.search), as EDN
    :run/search})

(def immutable-run-keys
  [:run/id :run/kind :run/room :run/actor :run/trigger :run/parent
   :run/created-at :run/started-at
   :run/world :run/isolation :run/settlement-policy
   :run/roster :run/agent-version :run/program-kind
   :run/interpreter-version :run/agent-def-hash :run/chat-id :run/role :run/access
   :run/job-offer :run/job-experiment :run/resumes])

(defn validate-run!
  "Validate the minimal durable Run contract and return `run`."
  [run]
  (when-let [unknown (seq (remove durable-run-keys (keys run)))]
    (throw (ex-info "Unknown durable Run keys"
                    {:type :room-store/unknown-run-keys
                     :unknown (set unknown)
                     :allowed durable-run-keys})))
  (let [descriptor? (or (contains? run :run/job-offer) (contains? run :run/job-experiment))
        result? (or (contains? run :run/job-scorecard) (contains? run :run/job-result-state))]
    (when (and descriptor?
               (not (and (= :experiment (:run/kind run)) (uuid? (:run/parent run))
                         (uuid? (:run/job-offer run)) (uuid? (:run/job-experiment run)))))
      (throw (ex-info "Invalid owned experiment observation descriptor" {:type :room-store/invalid-job-observation})))
    (when (and result?
               (not (and descriptor? (terminal-run-statuses (:run/status run))
                         (contains? #{:available :incomplete :unavailable} (:run/job-result-state run))
                         (case (:run/job-result-state run)
                           :available (and (= :completed (:run/status run)) (uuid? (:run/job-scorecard run)))
                           :incomplete (and (= :completed (:run/status run)) (not (contains? run :run/job-scorecard)))
                           :unavailable (and (not= :completed (:run/status run)) (not (contains? run :run/job-scorecard)))))))
      (throw (ex-info "Invalid owned experiment result receipt" {:type :room-store/invalid-job-result}))))
  (doseq [k [:run/id :run/trigger]]
    (when-not (uuid? (get run k))
      (throw (ex-info (str k " must be a UUID")
                      {:type :room-store/invalid-run :key k :run run}))))
  (when-not (keyword? (:run/room run))
    (throw (ex-info ":run/room must be a keyword"
                    {:type :room-store/invalid-run :key :run/room :run run})))
  (when-not (keyword? (:run/actor run))
    (throw (ex-info ":run/actor must be a keyword"
                    {:type :room-store/invalid-run :key :run/actor :run run})))
  (when-not (keyword? (:run/kind run))
    (throw (ex-info ":run/kind must be a keyword"
                    {:type :room-store/invalid-run :key :run/kind :run run})))
  (when-not (contains? durable-run-statuses (:run/status run))
    (throw (ex-info "Invalid durable run status"
                    {:type :room-store/invalid-run-status
                     :status (:run/status run) :run run})))
  (when (and (contains? run :run/family-return-ack) (not (family-return-acknowledged? run)))
    (throw (ex-info "Invalid native family return acknowledgement"
                    {:type :room-store/invalid-family-ack :run-id (:run/id run)})))
  (doseq [[stage attr] job-cleanup-attributes :when (contains? run attr)]
    (when-not (job-cleanup-acknowledged? run stage)
      (throw (ex-info "Invalid native Job cleanup acknowledgement"
                      {:type :room-store/invalid-job-cleanup-ack :run-id (:run/id run) :stage stage}))))
  (when (and (contains? run :run/job-adapter-cleanup-ack)
             (not (and (job-cleanup-acknowledged? run :core)
                       (terminal-run-statuses (:run/status run)))))
    (throw (ex-info "Adapter cleanup acknowledgement requires core cleanup and terminal outcome"
                    {:type :room-store/invalid-job-cleanup-order :run-id (:run/id run)})))
  (when (and (:run/parent run) (not (uuid? (:run/parent run))))
    (throw (ex-info ":run/parent must be a UUID"
                    {:type :room-store/invalid-run :key :run/parent :run run})))
  (when-not (and (set? (or (:run/caused-by run) #{}))
                 (every? uuid? (:run/caused-by run)))
    (throw (ex-info ":run/caused-by must be a set of Run UUIDs"
                    {:type :room-store/invalid-run
                     :key :run/caused-by
                     :run run})))
  (when (contains? (:run/caused-by run) (:run/id run))
    (throw (ex-info "A Run cannot causally depend on itself"
                    {:type :room-store/invalid-run
                     :key :run/caused-by
                     :run run})))
  (when (and (contains? run :run/search) (not (string? (:run/search run))))
    (throw (ex-info ":run/search must be an EDN string"
                    {:type :room-store/invalid-run :key :run/search :run-id (:run/id run)})))
  (when (and (contains? run :run/checkpoint) (not (string? (:run/checkpoint run))))
    (throw (ex-info ":run/checkpoint must be an EDN string"
                    {:type :room-store/invalid-run :key :run/checkpoint :run-id (:run/id run)})))
  (doseq [k [:run/resumed-by :run/resumes :run/conversation-ref]
          :when (and (contains? run k) (not (uuid? (get run k))))]
    (throw (ex-info (str k " must be a UUID")
                    {:type :room-store/invalid-run :key k :run-id (:run/id run)})))
  (when (and (:run/roster run) (not (keyword? (:run/roster run))))
    (throw (ex-info ":run/roster must be a keyword"
                    {:type :room-store/invalid-run :key :run/roster :run run})))
  (doseq [k [:run/agent-version :run/interpreter-version]
          :let [v (get run k)]
          :when (and (some? v) (not (and (integer? v) (pos? v))))]
    (throw (ex-info (str k " must be a positive integer")
                    {:type :room-store/invalid-run :key k :run run})))
  (when (and (:run/program-kind run) (not (keyword? (:run/program-kind run))))
    (throw (ex-info ":run/program-kind must be a keyword"
                    {:type :room-store/invalid-run :key :run/program-kind :run run})))
  (when (and (:run/agent-def-hash run) (not (uuid? (:run/agent-def-hash run))))
    (throw (ex-info ":run/agent-def-hash must be a UUID"
                    {:type :room-store/invalid-run :key :run/agent-def-hash :run run})))
  (when (and (:run/chat-id run) (not (uuid? (:run/chat-id run))))
    (throw (ex-info ":run/chat-id must be a UUID"
                    {:type :room-store/invalid-run :key :run/chat-id :run run})))
  (doseq [k [:run/world :run/isolation :run/settlement-policy
             :run/settlement-status :run/settlement-reason]
          :let [v (get run k)]
          :when (and (some? v) (not (keyword? v)))]
    (throw (ex-info (str k " must be a keyword")
                    {:type :room-store/invalid-run :key k :run run})))
  (doseq [k [:run/created-at :run/started-at :run/updated-at]
          :when (not (instance? java.util.Date (get run k)))]
    (throw (ex-info (str k " must be an instant")
                    {:type :room-store/invalid-run :key k :run run})))
  (when (and (contains? terminal-run-statuses (:run/status run))
             (not (instance? java.util.Date (:run/ended-at run))))
    (throw (ex-info "A terminal run requires :run/ended-at"
                    {:type :room-store/invalid-run :key :run/ended-at :run run})))
  (when (and (not (contains? terminal-run-statuses (:run/status run)))
             (some? (:run/ended-at run)))
    (throw (ex-info "A nonterminal run cannot have :run/ended-at"
                    {:type :room-store/invalid-run :key :run/ended-at :run run})))
  run)

(defn validate-run-update!
  "Reject an update that changes identity or removes durable causal evidence."
  [existing run]
  (doseq [attr native-run-ack-attributes]
    (when (or (and (nil? existing) (contains? run attr))
              (and (contains? existing attr) (not= (get existing attr) (get run attr))))
      (throw (ex-info "Native Job cleanup acknowledgements are append-only after admission"
                      {:type :room-store/immutable-job-cleanup-ack :run-id (:run/id run) :attribute attr}))))
  (when (and existing
             (not= (select-keys existing immutable-run-keys)
                   (select-keys run immutable-run-keys)))
    (throw (ex-info "Durable run identity fields are immutable"
                    {:type :room-store/immutable-run-update
                     :run-id (:run/id run)
                     :existing (select-keys existing immutable-run-keys)
                     :update (select-keys run immutable-run-keys)})))
  ;; set once, by a resume's claim (`-admit-resumed-run!`); a plain write
  ;; that omits it keeps it
  (when (and (contains? run :run/resumed-by)
             (not= (:run/resumed-by run) (:run/resumed-by existing)))
    (throw (ex-info "A Run's successor is recorded by its resume's claim only"
                    {:type :room-store/immutable-resumed-by :run-id (:run/id run)})))
  (when (and existing
             (not (every? (or (:run/caused-by run) #{})
                          (or (:run/caused-by existing) #{}))))
    (throw (ex-info "Durable Run causal inputs are append-only"
                    {:type :room-store/causes-not-append-only
                     :run-id (:run/id run)
                     :existing (:run/caused-by existing)
                     :update (:run/caused-by run)})))
  (when (and existing
             (contains? terminal-run-statuses (:run/status existing))
             (or (not= (:run/status existing) (:run/status run))
                 (not= (:run/ended-at existing) (:run/ended-at run))))
    (throw (ex-info "A terminal Run lifecycle is immutable"
                    {:type :room-store/terminal-run-update
                     :run-id (:run/id run)
                     :existing-status (:run/status existing)
                     :update-status (:run/status run)
                     :existing-ended-at (:run/ended-at existing)
                     :update-ended-at (:run/ended-at run)})))
  (when (and existing
             (or (contains? terminal-run-statuses (:run/status existing))
                 (contains? existing :run/job-result-state))
             (not= (select-keys existing [:run/job-scorecard :run/job-result-state])
                   (select-keys run [:run/job-scorecard :run/job-result-state])))
    (throw (ex-info "Job result receipts are immutable at terminal acknowledgement"
                    {:type :room-store/immutable-job-result :run-id (:run/id run)})))
  ;; a search record (dvergr.agent.search) is replaced, never dropped: an
  ;; update written from a live Run that never saw it keeps it, in both stores
  (cond-> run
    (and existing (:run/search existing) (not (contains? run :run/search)))
    (assoc :run/search (:run/search existing))))

(defn validate-run-causes!
  "Validate newly asserted causal edges through `load-cause`.

   The loader is scoped to the same durable Room namespace by each store. A
   causal input must already exist there and be terminal. Existing edges are
   not rechecked on replay, but `validate-run-update!` prevents their removal."
  [existing load-cause run]
  (doseq [cause-id (remove (or (:run/caused-by existing) #{})
                           (or (:run/caused-by run) #{}))]
    (let [cause (load-cause cause-id)]
      (when-not cause
        (throw (ex-info "Causal input Run is not durable in the same Room"
                        {:type :room-store/cause-not-durable
                         :run-id (:run/id run)
                         :cause-run/id cause-id})))
      (when-not (contains? terminal-run-statuses (:run/status cause))
        (throw (ex-info "Causal input Run has not resolved"
                        {:type :room-store/cause-not-resolved
                         :run-id (:run/id run)
                         :cause-run/id cause-id
                         :cause-run/status (:run/status cause)})))))
  run)

(def durable-message-metadata-keys
  "The top-level metadata keys that every PRoomStore implementation accepts.
   New durable extensions must add typed storage in persistent implementations
   before being added here."
  #{:role :source-user :source-username :source-user-id
    :audience :mentions :dvergr/recipients :attachment :provenance
    :object
    :tool-uses :activities :reasoning :kind :from :source :schedule-id :plain?
    :notification/type :notification/agent :notification/task
    :notification/elapsed :run-id :failure})

(def ^:private attachment-metadata-keys #{:blob-id :node-id :mime :name :size})
(def ^:private provenance-metadata-keys #{:mode :source})
(def ^:private object-metadata-keys #{:kind :id})
(def ^:private failure-metadata-keys #{:kind :participant :input :message :class :data})
(def ^:private activity-metadata-keys
  #{:activity/id :activity/run-id :activity/kind :activity/verb
    :activity/status :activity/tool-name :activity/tool-use-id
    :activity/outcome :activity/critical? :activity/at})

(defn- reject-unknown-metadata! [kind allowed value]
  (let [unknown (seq (remove allowed (keys (or value {}))))]
    (when unknown
      (throw (ex-info (str "Unknown durable message " kind " keys")
                      {:type :room-store/unknown-message-metadata
                       :kind kind
                       :unknown (set unknown)
                       :allowed allowed})))))

(defn- validate-activity! [activity]
  (when-not (map? activity)
    (throw (ex-info "Message activity must be a map"
                    {:type :room-store/invalid-message-metadata
                     :activity activity})))
  (reject-unknown-metadata! :activity activity-metadata-keys activity)
  (doseq [[key pred label] [[:activity/id uuid? "UUID"]
                            [:activity/kind keyword? "keyword"]
                            [:activity/verb keyword? "keyword"]
                            [:activity/run-id uuid? "UUID"]
                            [:activity/status keyword? "keyword"]
                            [:activity/tool-name string? "string"]
                            [:activity/tool-use-id string? "string"]
                            [:activity/outcome string? "string"]
                            [:activity/critical? boolean? "boolean"]
                            [:activity/at #(instance? java.util.Date %) "instant"]]]
    (when (and (contains? activity key) (not (pred (get activity key))))
      (throw (ex-info (str "Message " key " must be a " label)
                      {:type :room-store/invalid-message-metadata
                       :key key :activity activity}))))
  (when-not (and (uuid? (:activity/id activity))
                 (keyword? (:activity/kind activity))
                 (keyword? (:activity/verb activity)))
    (throw (ex-info "Message activity requires UUID :activity/id and keyword kind/verb"
                    {:type :room-store/invalid-message-metadata
                     :activity activity})))
  activity)

(defn validate-message-metadata!
  "Validate the typed durable message metadata vocabulary and return `metadata`.
   Kept at the protocol boundary so ephemeral and persistent stores reject the
   same accidental, unmodelled extensions."
  [metadata]
  (when metadata
    (when-not (map? metadata)
      (throw (ex-info "Durable message metadata must be a map"
                      {:type :room-store/invalid-message-metadata
                       :value metadata})))
    (reject-unknown-metadata! :metadata durable-message-metadata-keys metadata)
    (when (contains? metadata :dvergr/recipients)
      (let [targets (:dvergr/recipients metadata)]
        (when-not (and (set? targets) (seq targets) (every? keyword? targets))
          (throw (ex-info "Message multicast recipients must be a non-empty keyword set"
                          {:type :room-store/invalid-message-metadata})))))
    (when-let [attachment (:attachment metadata)]
      (when-not (map? attachment)
        (throw (ex-info "Message attachment metadata must be a map"
                        {:type :room-store/invalid-message-metadata
                         :attachment attachment})))
      (reject-unknown-metadata! :attachment attachment-metadata-keys attachment))
    (when-let [provenance (:provenance metadata)]
      (when-not (map? provenance)
        (throw (ex-info "Message provenance metadata must be a map"
                        {:type :room-store/invalid-message-metadata
                         :provenance provenance})))
      (reject-unknown-metadata! :provenance provenance-metadata-keys provenance))
    (when (contains? metadata :activities)
      (when-not (sequential? (:activities metadata))
        (throw (ex-info "Message :activities must be sequential"
                        {:type :room-store/invalid-message-metadata
                         :activities (:activities metadata)})))
      (run! validate-activity! (:activities metadata)))
    (when-let [message-run-id (:run-id metadata)]
      (doseq [activity (:activities metadata)]
        (when (and (:activity/run-id activity)
                   (not= message-run-id (:activity/run-id activity)))
          (throw (ex-info "Message activity Run must match its enclosing message"
                          {:type :room-store/invalid-message-metadata
                           :message-run-id message-run-id
                           :activity activity})))))
    (when (and (nil? (:run-id metadata))
               (some :activity/run-id (:activities metadata)))
      (throw (ex-info "Run-correlated activity requires an enclosing message Run"
                      {:type :room-store/invalid-message-metadata
                       :activities (:activities metadata)})))
    (when (contains? metadata :failure)
      (let [failure (:failure metadata)]
        (when-not (map? failure)
          (throw (ex-info "Message failure metadata must be a map"
                          {:type :room-store/invalid-message-metadata :failure failure})))
        (reject-unknown-metadata! :failure failure-metadata-keys failure)
        (when-not (and (keyword? (:kind failure))
                       (or (nil? (:participant failure)) (keyword? (:participant failure)))
                       (or (nil? (:input failure)) (uuid? (:input failure)))
                       (or (nil? (:message failure)) (string? (:message failure)))
                       (or (nil? (:class failure)) (string? (:class failure)))
                       (or (nil? (:data failure))
                           (and (map? (:data failure))
                                (try (= (:data failure) (edn/read-string (pr-str (:data failure))))
                                     (catch Exception _ false)))))
          (throw (ex-info "Message failure metadata: a :kind keyword, a keyword :participant, a UUID :input, string :message and :class, EDN :data"
                          {:type :room-store/invalid-message-metadata :failure failure})))))
    (when (contains? metadata :object)
      (let [object (:object metadata)]
        (when-not (map? object)
          (throw (ex-info "Message object reference must be a map"
                          {:type :room-store/invalid-message-metadata
                           :object object})))
        (reject-unknown-metadata! :object object-metadata-keys object)
        (when-not (keyword? (:kind object))
          (throw (ex-info "Message object :kind must be a keyword"
                          {:type :room-store/invalid-message-metadata
                           :object object})))
        (when-not (uuid? (:id object))
          (throw (ex-info "Message object :id must be a UUID"
                          {:type :room-store/invalid-message-metadata
                           :object object}))))))
  (when (and (:run-id metadata) (not (uuid? (:run-id metadata))))
    (throw (ex-info "Message :run-id metadata must be a UUID"
                    {:type :room-store/invalid-message-metadata
                     :run-id (:run-id metadata)})))
  metadata)

(defn normalize-message-thread
  "Return `msg` with a typed durable `:thread-root-id`.

   Top-level messages self-root. Legacy replies without an explicit root treat
   their immediate parent as the root; live nested replies preserve the actual
   root through `dvergr.discourse/reply`, while out-of-order importers should
   supply it explicitly. A top-level message claiming another root is invalid:
   joining a thread requires an immediate causal parent."
  [msg]
  (let [id     (:id msg)
        parent (:in-reply-to msg)
        root   (or (:thread-root-id msg) parent id)]
    (when-not (uuid? root)
      (throw (ex-info "Durable message thread root must be a UUID"
                      {:type :room-store/invalid-thread-root
                       :message-id id :thread-root-id root})))
    (when (and (nil? parent) (not= id root))
      (throw (ex-info "A top-level message must be its own thread root"
                      {:type :room-store/invalid-thread-root
                       :message-id id :thread-root-id root})))
    (assoc msg :thread-root-id root)))

(defn message-shape?
  "True if `msg` looks like a Message (has the required keys). Used by
   the Room's internal persistence listener to filter bus events:
   user/agent message envelopes get persisted, ticks and source events
   do not."
  [msg]
  (and (map? msg)
       (contains? msg :id)
       (contains? msg :content)
       ;; The bus tags Messages with :type :user/message; filter to
       ;; message-shaped events only.
       (or (= :user/message (:type msg))
           (= :agent/reply  (:type msg))
           (and (not (contains? msg :type))
                (instance? java.util.UUID (:id msg))))))

(defn infer-role
  "Global conversation role for a message — the single source of truth shared
   by the persisted store and the live `:room-messages` signal so both folds
   of the bus agree. An explicit `:role` (on the message or its `:metadata`)
   wins; otherwise a keyword `:from` (an agent/system actor id) is `:assistant`
   and a user/external post is `:user`. User input carries an explicit
   `:role :user`, so it is never misread as an agent reply."
  [m]
  (or (:role m)
      (:role (:metadata m))
      (cond
        (= (:from m) :_system) :assistant
        (keyword? (:from m))   :assistant
        :else                  :user)))

(defn slug->room-id
  "Canonical mapping slug → Room id (a keyword). The id is the slug
   with `/` re-encoded to `_fork_` so forks of `boardroom` slugged as
   `boardroom/fork-abc12345` get a valid keyword id."
  [slug]
  (when slug
    (keyword (str/replace slug "/" "_fork_"))))

(defn conversation-id
  "The id `room`'s durable records live under: its messages, Runs, wallets,
   Attempts and Scorecards. A fork branches its parent's conversation rather
   than starting one, so it stores under the root of its fork chain (the
   `:conversation-id` in its meta); the fork's own id names no chat entity,
   and what a fork records must survive its merge into the parent."
  [room]
  (or (some-> room :meta deref :conversation-id) (:id room)))

(defn room-id->slug
  "Inverse of slug->room-id."
  [room-id]
  (when room-id
    (str/replace (name room-id) "_fork_" "/")))
