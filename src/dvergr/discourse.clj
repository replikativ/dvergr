(ns dvergr.discourse
  "Multi-agent linguistic FRP for dvergr — continuous-time participants
   exchanging messages in forkable rooms.

   Entry points:

   Substrate (records + delivery):
     make-room, participant, scripted, echo, join, leave, post!, post-batch!, close-room!

   Algebra (combinators returning Spins):
     ask, fan-out, race, quorum, pipeline

   Fork (`:none` probes in the parent's world; `:ctx` forks settled through
   Dvergr's retained store decisions):
     fork-room, merge-room, discard (transfer/partition: port step 5c-3)

   Patterns (decomposing to the algebra):
     iterative-refinement, debate, moderate, align-on

   Theory of mind (fork + ask + discard):
     simulate-reply, imagine-conversation

   Reply obligations (how a handler that owns a lifecycle, e.g. an LLM turn's
   Run, learns how its turn ended, through wrappers it does not know):
     reply-obligation!, carry-obligation, withhold-reply!, release-obligation!

   For inference over Spindel worlds, see Foerster and doc/room-cookbook.md."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.rooms.history :as history]
            [dvergr.rooms.world :as world]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox.interpreters :as interpreters]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as host-scope]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.runtime.peer-bus :as peer-bus]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.runtime.room-scope :as room-scope]
            [dvergr.agent.run :as agent-run]
            [dvergr.sandbox.work :as sandbox-work]
            [dvergr.room.store :as rstore]
            [dvergr.room.registry :as rreg]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.forks :as forks]
            [dvergr.system.rooms :as srooms]
            [replikativ.logging :as log]
            [dvergr.resource.recovery :as recovery]
            [dvergr.substrate.load :as load]))

;; ============================================================================
;; Records
;; ============================================================================

(defrecord Message
  ;; `in-reply-to` is the immediate conversational parent. `thread-root-id` is
  ;; the stable root of the topic projection inside the Room. Keeping both is
  ;; what lets clients render either a reply tree or a flat thread without
  ;; recursively loading parents.
           [id from to content ts in-reply-to thread-root-id metadata])

(defrecord Participant
  ;; on-message :: (fn [participant envelope] -> handle of ReplySpec | nil)
  ;;   a computation (`spindel/spin`) or task (`spindel/task`), awaited by the
  ;;   participant's task. envelope is a Message from the participant's inbox.
  ;;   Periodic / scheduled work is delivered the same way — as a Message
  ;;   posted by `dvergr.scheduler` (the engine has no special wake/driver
  ;;   concept).
  ;; inbox      :: the head position of the participant's inbox: one view of the
  ;;               room log filtered by the union of `topics`, so a message that
  ;;               matches several topics is in it once (set at join)
  ;; topics     :: atom of #{topic}: [:to id], [:to nil] and the topics added
  ;;               with `subscribe!` ([:type tag] ...)
  ;; cursor     :: atom of the inbox position after the message the running
  ;;               handler was started for: where an active handler reads ahead
  ;;               from (`inbox-cursor`)
  ;; arbitration :: atom of {message-id → ::consumed | {k v}}: what an active
  ;;               handler decided about messages it read ahead of the
  ;;               participant (`consume!`, `defer!`). An unconsumed message
  ;;               stays at its position; the participant applies the mark
  ;;               when it reaches the message.
  ;; active     :: atom of nil | handle | ::participant-closed; the handler
  ;;               currently awaited by the participant task
  ;; obligations :: atom of {:pending {token → callbacks} :closed? bool}; reply
  ;;               obligations of the running handler, settled exactly once
  ;;               (see `reply-obligation!`); closed while the participant has
  ;;               left
  ;; process    :: the participant's task in the room's world
           [id inbox topics cursor arbitration active obligations on-message
            factory process])

(defrecord Room
  ;; id            : keyword — stable identity (e.g. :daemon, :boardroom)
  ;; slug          : string  — human-facing alias (= (name id) by default).
  ;;                           For forks, slug is "<parent>/fork-<short>".
  ;; title         : string  — display title.
  ;; parent-id     : keyword/nil — parent Room's :id (nesting + forks).
  ;; participants  : atom of {id → Participant}
  ;; bus           : dvergr.runtime.bus.Bus — the routing substrate
  ;; ctx           : the room's world (dvergr.runtime.ctx/world)
  ;; forked-at-len : index into bus's log at fork time (nil/0 for root rooms)
  ;; store         : nil or PRoomStore for durability. When non-nil, the
  ;;                 bus persists every message-shaped event inside
  ;;                 post! — durability BEFORE visibility (the bus's
  ;;                 :durable-append! hook, wired in make-room).
  ;; meta          : atom of arbitrary metadata (:telegram-chat-id,
  ;;                 :type :internal | :telegram-mirror, etc.)
  ;; fork-handle   : nil, or the `:ctx` fork's settlement record: the retained
  ;;                 `dvergr.rooms.settlement` scope whose
  ;;                 world is `ctx`. Durable identity is exposed through
  ;;                 `fork-descriptor`; the live settlement capability is
  ;;                 deliberately never persisted.
  ;; scope         : who closes the room (`dvergr.runtime.room-scope`): nil —
  ;;                 the room owns its world (a top-level room, a `:ctx` fork
  ;;                 room) and its close releases it; an Owner — a `:none`
  ;;                 fork's owner in its parent's world
  ;; runtime       : atom of the room's runtime owner (F9): the fork-local
  ;;                 owner task every task of the room runs under (the
  ;;                 `scope` Owner of a `:none` fork). A `:ctx` fork whose
  ;;                 merge was refused gets a new one (F5 restart).
           [id slug title parent-id participants bus ctx forked-at-len store meta fork-handle
            incarnation scope runtime run-traces])

;; A Room's bus + participants reference back to the Room, so the default record
;; printer recurses forever and StackOverflows at the REPL (e.g. when `(d/room …)`
;; or an env map holding a Room is auto-printed). Print a compact, acyclic summary
;; — same treatment spindel gives ExecutionContext.
(defmethod print-method Room [^Room r ^java.io.Writer w]
  (.write w (str "#Room{:id " (pr-str (:id r))
                 ", :participants " (count @(:participants r))
                 (when (:parent-id r) (str ", :parent " (pr-str (:parent-id r))))
                 (when (:store r) ", :store true")
                 "}")))

;; A handle implements IDeref, so the default record printer would wait on
;; the participant process. Print a compact summary instead.
(defmethod print-method Participant [^Participant p ^java.io.Writer w]
  (.write w (str "#Participant{:id " (pr-str (:id p))
                 ", :subscriptions " (count (some-> p :topics deref))
                 (when (:process p) ", :process true")
                 "}")))

(defn message
  "Construct a Message. Auto-fills id, timestamp, and thread root.

   A top-level message is its own thread root. The legacy arities accepting only
   an `in-reply-to` UUID conservatively treat that parent as the root; callers
   constructing nested replies should use `reply` or the explicit six-argument
   arity so the ancestor root is preserved."
  ([from to content] (message from to content nil nil nil))
  ([from to content in-reply-to]
   (message from to content in-reply-to in-reply-to nil))
  ([from to content in-reply-to metadata]
   (message from to content in-reply-to in-reply-to metadata))
  ([from to content in-reply-to thread-root-id metadata]
   (let [id (random-uuid)]
     (->Message id from to content (System/currentTimeMillis)
                in-reply-to (or thread-root-id id) metadata))))

(defn with-recipients
  "Address one immutable Message to several participant keywords. Post ONCE:
   the bus routes the same durable envelope to each selected inbox, not the
   broadcast inbox. Retries retain the ordinary message-id deduplication.
   Recipients form a set, not an ordering or separate messages."
  [msg actor-ids]
  (let [msg (-> msg (assoc :to nil)
                (assoc-in [:metadata :dvergr/recipients] (set actor-ids)))]
    (bus/recipients msg)
    msg))

(defn thread-root-id
  "Return the stable topical root of `msg`, tolerating legacy envelopes.

   New Message values always carry `:thread-root-id`. The fallbacks keep old
   persisted/imported envelopes readable while their stores are migrated."
  [msg]
  (or (:thread-root-id msg) (:in-reply-to msg) (:id msg)))

(defn same-thread?
  "True when two message envelopes belong to the same Room thread."
  [a b]
  (let [aroot (thread-root-id a)
        broot (thread-root-id b)]
    (and (some? aroot) (= aroot broot))))

(defn reply
  "Construct a reply to `parent`, preserving its root and immediate parent id."
  ([from to content parent] (reply from to content parent nil))
  ([from to content parent metadata]
   (message from to content (:id parent) (thread-root-id parent) metadata)))

;; ============================================================================
;; Delivery — backed by dvergr.runtime.bus
;; ============================================================================

(declare conversation-id)

(defn- route-message
  "Resolve a message before claiming its id. Existing parents take precedence
   over an unverified retry in this batch.

   `Message` records carry no :type — they default to :user/message so
   capability subscriptions on `[:type :user/message]` route them. Plain
   maps pass through unchanged so callers can tag freely."
  [room msg earlier]
  (let [;; Thread membership is authoritative at the Room boundary. Clients need
        ;; only name the immediate parent; if it is available in the live log or
        ;; durable store, derive its ancestor root and override any stale/client-
        ;; supplied value. Out-of-order import may retain an explicit root until
        ;; the parent arrives.
        msg (if (instance? Message msg)
              (if-let [parent-id (:in-reply-to msg)]
                (let [live-parent (or ;; admitted first, then the log: a message
                                      ;; leaves the admitted ones only once on the log
                                   (bus/admitted (:bus room) parent-id)
                                   (some #(when (= parent-id (:id %)) %)
                                         (rseq (vec (bus/log (:bus room))))))
                      root (or (some-> live-parent thread-root-id)
                               (when-let [store (:store room)]
                                 (rstore/-message-thread-root
                                  store (conversation-id room) parent-id))
                               (some-> (get earlier parent-id) thread-root-id))]
                  (if root
                    (assoc msg :thread-root-id root)
                    msg))
                (assoc msg :thread-root-id (:id msg)))
              msg)
        msg' (if (and (instance? Message msg) (nil? (:type msg)))
               (assoc msg :type :user/message)
               msg)]
    msg'))

(defn- route-and-log! [room msg]
  (let [msg' (route-message room msg nil)]
    ;; admitted here, in post order; durable and published by the caller's
    ;; `bus/await-post!` outside the Room's lock (group commit)
    [msg' (bus/enqueue! (:bus room) msg')]))

(declare ensure-room-work-admitted! ensure-reply-admitted!)

(defmacro with-room-lock
  "Hold `room`'s lock with no post in flight: the posts admitted before are
   first durable and published (or failed). Posts are admitted under this
   lock but written outside it (group commit, `post!`); every other holder
   waits for them, so it sees the Room as when a post's write was inside
   the lock. The committer never takes this lock, so the wait cannot
   deadlock."
  [room & body]
  `(let [room# ~room]
     (locking (:meta room#)
       (some-> (:bus room#) bus/quiesce!)
       ~@body)))

(defn pending-post?
  "Is this message id still being committed? Check before reading the
   durable message when a host needs to distinguish a retry from a new
   command. This check alone does not reserve the id."
  [room id]
  (bus/pending-id? (:bus room) id))

(defn admit-post!
  "Order a post under the Room lock and start its durable write. Deref the
   result outside the caller's admission lock to await publication or throw
   the write error. Abandoning the result does not cancel an admitted post.
   As with post!, the returned message describes the submitted request,
   not proof that a retried id originally carried the same content."
  [room msg]
  (when (spindel/in-run?)
    (throw (ex-info "post! blocks: inside a body use dvergr.discourse/post"
                    {:type ::post-in-body :room (:id room)})))
  (let [[msg' done] (locking (:meta room)
                      (ensure-room-work-admitted! room :post msg)
                      (route-and-log! room msg))
        bus (:bus room)]
    (bus/start-post! bus done)
    (reify
      clojure.lang.IPending
      (isRealized [_] (realized? done))
      clojure.lang.IDeref
      (deref [_]
        (when (spindel/in-run?)
          (throw (ex-info "Await a posted message outside the body" {:type ::post-in-body})))
        (bus/await-post! done)
        msg'))))

(defn post!
  "Route a Message into the room. Returns once durable (for a Room with
   a store) and published. Concurrent posters can share one commit."
  [room msg]
  @(admit-post! room msg))

(defmacro post
  "`post!` from a body (a task or computation): the post blocks (the Room's
   lock, the store write, group commit), so it runs off the world through
   `spindel/blocking`. Must be lexical inside the body. Returns the posted
   message."
  [room msg]
  `(host/blocking (post! ~room ~msg)))

(defn participant-ids
  "The currently joined addresses, including reserved participants.
   A snapshot for inspection. Joining still decides address conflicts."
  [room]
  (set (some-> room :participants deref keys)))

(defn room-target
  "The canonical addressing target for user input into `room`, derived from
   its participants: the single agent participant (reserved `:_…` ids dropped)
   when there is exactly one, else `nil` (broadcast — a multi-agent room, or
   none).

   This is the ONE addressing rule every frontend (REPL, MCP, medium
   adapters) routes through, so a room behaves identically regardless of how it
   was entered. A DM — or a fork of one — has a single agent and addresses it
   (`[:to <agent>]`); a group room broadcasts (`[:to nil]`). Deriving the target
   from the room (not from UI state) is what prevents the echo-loop class where
   broadcast input feeds an agent that is also subscribed to `[:to nil]`."
  [room]
  (let [agents (->> (participant-ids room)
                    (remove #(str/starts-with? (name %) "_")))]
    (when (= 1 (count agents)) (first agents))))

(defn post-batch!
  "Route msgs into the room in order, through the room's admission as
   `post!` (M10): the fence, the thread root, the `:type` stamp, durability
   and the append. Routing errors reject the entire input before admission.
   Once admitted each message has its own durable outcome. Returns the posted
   messages after all have settled, or throws the first error."
  [room msgs]
  (when (spindel/in-run?)
    (throw (ex-info "post-batch! blocks: inside a body use dvergr.discourse/post"
                    {:type ::post-in-body :room (:id room)})))
  (let [bus (:bus room)
        [routed dones]
        (locking (:meta room)
          (ensure-room-work-admitted! room :post-batch)
          ;; No prefix may escape to an already running committer while routing.
          (let [[rows _] (reduce (fn [[rows earlier] msg]
                                   (let [row (route-message room msg earlier)
                                         id (:id row)]
                                     [(conj rows row)
                                      (if (or (nil? id) (contains? earlier id))
                                        earlier
                                        (assoc earlier id row))]))
                                 [[] {}] msgs)]
            [rows (bus/enqueue-all! bus rows)]))
        errors (vec (keep (fn [done] (try (bus/await-post! bus done) nil (catch Throwable t t)))
                          dones))]
    (when-let [e (first errors)] (throw e))
    routed))

(defn log
  "Return the room's full message log (vector). Mirrors `bus/log`. Host
   only."
  [room]
  (bus/log (:bus room)))

;; ============================================================================
;; Construction
;; ============================================================================

(defn runtime-owner
  "The room's runtime owner (`dvergr.runtime.room-scope`, F9): the
   fork-local task every task the room runs is a child of."
  [room]
  (some-> (:runtime room) deref))

(defn spawn-in!
  "Run `f` — a function that creates a task (`spindel/task`) and returns its
   handle — in `room`'s runtime (`dvergr.runtime.room-scope`): everything a
   room runs is started through here, a fork-local child of the room's
   runtime owner, so a fork of the room's world never runs it (F9) and
   closing the room joins it. Host only."
  [room f]
  (room-scope/spawn! (:ctx room) (runtime-owner room) f))

(defn owned-task
  "Run `f` — a function that creates a task and returns its handle — as a
   child of the caller's run inside a body, or in `room`'s runtime on the
   host (`spawn-in!`). Work dvergr starts is never a root task of a room's
   world: every fork of that world (a Run world, a `:ctx` fork) would
   inherit it and run it again (F9)."
  [room f]
  (if (spindel/in-run?) (f) (spawn-in! room f)))

(defn- append-message! [store conversation-id msg]
  (when (rstore/message-shape? msg)
    (rstore/-store-message! store conversation-id msg)))

(defn- append-messages! [store conversation-id msgs]
  ;; The bus expects one result per position, including transient events.
  ;; Repeated message IDs can have different statuses in the same batch.
  (let [messages (filterv rstore/message-shape? msgs)
        statuses (rstore/store-messages! store conversation-id messages)]
    ;; Keep each reported status. An unreported write is a failure, never
    ;; a transient event or a reason to forget a known duplicate (M6).
    (loop [remaining (seq msgs) pending statuses out []]
      (cond
        (nil? remaining) out
        (rstore/message-shape? (first remaining))
        (recur (next remaining) (next pending) (conj out (or (first pending) :failed)))
        :else (recur (next remaining) pending (conj out nil))))))

(defn- bus-with-peer-relay
  "A fork starts with inherited history. Only new posts enter the durable
   hooks and peer relay. A context fork records messages privately until
   merge imports them into the parent as history."
  [ctx room-id scope owner & [{:keys [store conversation-id history]}]]
  (let [peer (peer-bus/current)]
    (bus/create-bus
     (cond-> {:ctx ctx :spawn #(room-scope/spawn! ctx owner %)}
       store (assoc :durable-append! (partial append-message! store conversation-id))
       (and store (= :room scope))
       (assoc :durable-append-batch! (partial append-messages! store conversation-id)
              :durable-id-snapshot (partial rstore/message-id-snapshot store conversation-id))
       (seq history) (assoc :history history)
       peer (assoc :relay-to  peer
                   :relay-tag {:dvergr/origin room-id
                               :dvergr/scope  scope})))))

;; The registry of rooms is keyed by id. World ownership must also cover
;; construction, before a room is published, and outlive raw unregistration.
;; World arrays compare by identity; the ids held here never retain a world.
(defonce ^:private ^java.util.WeakHashMap world-owners (java.util.WeakHashMap.))

(defn- claim-room-world! [world room-id]
  (locking world-owners
    (when-let [owner (.get world-owners world)]
      (throw (ex-info "A Room already owns this world"
                      {:type ::world-already-owned :owner owner :room-id room-id})))
    (.put world-owners world room-id)))

(defn- build-room! [{:keys [id slug title parent-id ctx store meta world-spec]} owner]
  (let [slug  (or slug (name id))
        title (or title slug)
        b     (bus-with-peer-relay ctx id :room owner
                                   {:store store :conversation-id (or (:conversation-id meta) id)})
        room  (->Room id slug title parent-id (atom {}) b ctx 0 store
                      (atom (or meta {})) nil (or (:incarnation world-spec) (random-uuid)) nil
                      (atom owner) (atom nil))]
    (if world-spec
      (let [h (if-let [held (world/host ctx)]
                (world/retry-admission! held room world-spec)
                (systems/admit! room world-spec))]
        (when-not (world/active? h)
          (throw (ex-info "World recovery must finish before room admission"
                          {:type ::reconciliation-required :room/id id :host h}))))
      (agent-run/open-room-admission! id ctx))
    ;; Persist metadata on creation so the store has it for re-hydration.
    (when store
      (rstore/-store-room! store id (cond-> {:id id :slug slug :title title}
                                      parent-id (assoc :parent-id parent-id)
                                      (seq meta) (assoc :meta meta))))
    ;; Auto-register so every Room is discoverable via the registry.
    (rreg/register! room)
    room))

(defn make-room
  "Create a Room from an opts map. The unified Room constructor.

   Opts:
     :id        — keyword identity (required)
     :slug      — string slug (default: (name id))
     :title     — display title (default: slug)
     :parent-id — parent room id keyword (default: nil)
     :ctx       — the room's world (required): a world from
                  `dvergr.runtime.ctx/world`, or a fork of one. Exactly one
                  Room owns it. Use a :none fork for a child sharing its world.
     :world-spec — durable world admission and provider inventory
     :store     — optional PRoomStore for durability. When provided,
                  every Message posted on the room's bus is appended
                  to the store inside `post!`; consumers reading via
                  `room/messages` get the persisted log instead of
                  the in-memory bus log.
     :meta      — arbitrary metadata map (telegram-chat-id, room
                  type, etc.). Stored on the Room and persisted to
                  the store on creation."
  [{:keys [id ctx store] :as opts}]
  (assert id ":id is required")
  (assert ctx ":ctx (the room's world) is required")
  (let [owner (volatile! nil)]
    (when (and (systems/versioned? ctx) (not (:world-spec opts)))
      (throw (ex-info "A sealed world requires its durable room identity"
                      {:type ::world-already-owned :room-id id})))
    (claim-room-world! ctx id)
    (try
      (when (and store (nil? (:world-spec opts)))
        (recovery/ensure-ledger-recovered! {:id id :store store}))
      (vreset! owner (room-scope/start! ctx))
      (build-room! opts @owner)
      (catch Throwable error
        (try
          (when-let [task (:task @owner)]
            (spindel/cancel-task! task)
            (spindel/await-joined task))
          (locking world-owners (.remove world-owners ctx))
          (catch Throwable cleanup-error (.addSuppressed error cleanup-error)))
        (throw error)))))

(defn room
  "Backwards-compatible Room constructor. Prefer `make-room` for new
   callers. `w` is the room's world. The room has no store, no parent-id,
   and an empty meta — purely ephemeral."
  [id w]
  (make-room {:id id :ctx w}))

(defn participant
  "Construct a Participant.

   :id          — keyword identifier (unique per room)
   :on-message  — (fn [p envelope] -> handle of ReplySpec | nil): a
                  `spindel/spin` or `spindel/task` whose value is the reply.
                  envelope is a Message; ReplySpec is {:to id :content str} or
                  nil for no reply. Scheduled work arrives as a Message too
                  (posted by `dvergr.scheduler`) — there is no special driver
                  envelope. The handler runs in the room's world, inside the
                  participant's task; a blocking call in it goes through
                  `spindel/blocking` (a post through `post`).
   :factory     — (fn [new-ctx] -> Participant); enables fork-room cloning
   :ctx         — ignored (the participant runs in the world of the room it
                  joins). The inbox is created at `join`."
  [{:keys [id on-message factory]}]
  (->Participant id nil (atom #{}) (atom nil) (atom {}) (atom nil) (atom {:pending {}})
                 on-message factory nil))

;; ============================================================================
;; Built-in participant helpers
;; ============================================================================

(defn scripted
  "Reply-to-sender scripted participant. `contents` is a vector of strings;
   each incoming message gets the next content as reply, addressed back to
   whoever sent it. When exhausted, emits nothing."
  ([id contents] (scripted id contents nil))
  ([id contents ctx]
   (let [remaining (atom (vec contents))]
     (participant
      {:id id :ctx ctx
       :on-message (fn [_p msg]
                     (spindel/task
                      (when-let [next-content (first @remaining)]
                        (swap! remaining subvec 1)
                        {:to (:from msg) :content next-content})))
       :factory (fn [new-ctx] (scripted id (vec @remaining) new-ctx))}))))

(defn echo
  "Participant that replies to sender with 'echo: <content>'."
  ([id] (echo id nil))
  ([id ctx]
   (participant
    {:id id :ctx ctx
     :on-message (fn [_p msg]
                   (spindel/task
                    {:to (:from msg) :content (str "echo: " (:content msg))}))
     :factory (fn [new-ctx] (echo id new-ctx))})))

;; ============================================================================
;; Participant lifecycle in a room
;; ============================================================================

(def ^:private obligation-key ::reply-obligation)

(defn- run-callback! [p id f & args]
  (try (apply f args)
       (catch Throwable t
         (log/error id "reply obligation callback failed" {:participant (:id p) :error (.getMessage t)}))))

(defn- drop-obligation! [p callbacks reason error]
  (when-let [on-dropped (:on-dropped callbacks)]
    (run-callback! p ::reply-dropped-callback-error on-dropped reason error)))

(defn- register-obligation!
  "Register obligation `token` with `callbacks` on `p`, in one swap:
   `{:accepted? true :token t}` when it is pending now, `{:accepted? false
   :token t}` when the participant has left (closed registration: the caller
   settles it at once). A participant without obligations accepts nothing
   and settles nothing: `{:accepted? true :token t}`."
  [p token callbacks]
  (if-let [obligations (:obligations p)]
    (let [[before _] (swap-vals! obligations
                                 (fn [state]
                                   (if (:closed? state)
                                     state
                                     (assoc-in state [:pending token] callbacks))))]
      {:accepted? (not (:closed? before)) :token token})
    {:accepted? true :token token}))

(defn reply-obligation!
  "Register a reply obligation for the handler `p` is running and return its
   token. The participant settles the obligation exactly once, by calling one
   of `callbacks`:

   - `:on-emitted` `(fn [message])` after a reply carrying the token (see
     `carry-obligation`) is durably posted to the Room;
   - `:on-failed` `(fn [error])` when posting that reply fails;
   - `:on-dropped` `(fn [reason error])` when no carrying reply reaches the
     Room: `:withheld` (a wrapper dropped it), a wrapper's own reason given
     to `withhold-reply!` (e.g. `:silent`), `:handler-failed` (the handler
     threw; `error` is the cause) or `:abandoned` (the participant left
     before the handler ended).

   A handler that ends its work without handing a reply over takes the
   obligation back with `release-obligation!`. This is how a handler that owns
   a lifecycle (an LLM turn owns a Run) learns how its turn ended even when the
   reply passes through wrappers it does not know."
  [p callbacks]
  (let [token (Object.)]
    (when-not (:accepted? (register-obligation! p token callbacks))
      ;; Registered after the participant left: nothing will settle it
      ;; later, so it is settled now.
      (drop-obligation! p callbacks :abandoned nil))
    token))

(defn carry-obligation
  "Mark `reply-spec` as the reply that settles obligation `token`. The token is
   control data and never enters the Message."
  [reply-spec token]
  (assoc reply-spec obligation-key token))

(defn- claim-obligation!
  "Remove obligation `token` from `p`, in one swap: `{:accepted? true :token t
   :callbacks cs}` when this call settles it, `{:accepted? false :token t}`
   when it was settled before."
  [p token]
  (let [callbacks (when-let [obligations (when token (:obligations p))]
                    (let [[before _] (swap-vals! obligations update :pending dissoc token)]
                      (get-in before [:pending token])))]
    (cond-> {:accepted? (some? callbacks) :token token}
      callbacks (assoc :callbacks callbacks))))

(defn release-obligation!
  "Take obligation `token` back from `p`: true when the caller now settles the
   lifecycle itself, false when the participant settled it already (it left)."
  [p token]
  (:accepted? (claim-obligation! p token)))

(defn withhold-reply!
  "Settle the obligation `reply-spec` carries as dropped for `reason`. A wrapper
   that decides not to emit a reply calls this, so its reason reaches the
   lifecycle owner; a wrapper that omits it is still settled, as `:withheld`."
  [p reply-spec reason]
  (when-let [callbacks (:callbacks (claim-obligation! p (get reply-spec obligation-key)))]
    (drop-obligation! p callbacks reason nil))
  nil)

(defn- settle-obligations!
  "Settle every obligation `p` still holds as dropped for `reason`, claimed in
   one swap. With `close?` (the participant leaves) obligations registered
   later are settled as `:abandoned` when they are registered. Returns the
   tokens it settled."
  ([p reason error] (settle-obligations! p reason error false))
  ([p reason error close?]
   (when-let [obligations (:obligations p)]
     (let [[before _] (swap-vals! obligations
                                  (fn [state]
                                    (cond-> (assoc state :pending {})
                                      close? (assoc :closed? true))))]
       (doseq [callbacks (vals (:pending before))]
         (drop-obligation! p callbacks reason error))
       (vec (keys (:pending before)))))))

(defn spin-cancellation?
  "True when `t` is (or is caused by) the engine stopping a run: a task
   cancelled by its owner (K1: a participant that left, a cancelled Run, a
   closing room) or work refused because its world was released."
  [t]
  (loop [error t]
    (when error
      (or (spindel/cancelled? error)
          (= ::spindel/released (:type (ex-data error)))
          (recur (ex-cause error))))))

(defn- emit-reply!
  "Route a reply-spec from `p` into `room`, preserving the triggering Message's
   immediate-parent and thread-root identities. Non-message events start a new
   thread if they produce conversational output.

   A reply carrying an obligation whose obligation was settled before it
   (the participant left: `settle-obligations!`) is not posted: claiming the
   obligation is the one serialization point, so either the reply or the
   abandonment holds it, never both."
  [room p reply-spec parent-message]
  (when reply-spec
    (let [token (get reply-spec obligation-key)
          {:keys [accepted? callbacks]} (claim-obligation! p token)]
      (if (and token (:obligations p) (not accepted?))
        (log/debug ::reply-after-settled-obligation "A reply whose obligation was already settled is not posted" {:participant (:id p)})
        (let [emitted
              (try
                (let [[emitted done]
                      ;; admitted under the Room's lock, so a holder that waited
                      ;; for the posts in flight sees none appear
                      (locking (:meta room)
                        (ensure-reply-admitted! room)
                        (route-and-log!
                         room
                         (if parent-message
                           (reply (:id p) (:to reply-spec) (:content reply-spec)
                                  parent-message (:metadata reply-spec))
                           (message (:id p) (:to reply-spec) (:content reply-spec)
                                    nil (:metadata reply-spec)))))]
                  (bus/await-post! (:bus room) done)
                  emitted)
                (catch Throwable t
                  (when-let [on-failed (:on-failed callbacks)]
                    (run-callback! p ::reply-failure-callback-error on-failed t))
                  (throw t)))]
          (when-let [on-emitted (:on-emitted callbacks)]
            ;; The reply is already durable. A failing callback is not an emission
            ;; failure; the lifecycle owner retained its retryable active
            ;; projection when its terminal write failed.
            (run-callback! p ::reply-emitted-callback-error on-emitted emitted))
          emitted)))))

;; ----------------------------------------------------------------------------
;; Reading ahead of the participant (an active handler, e.g. the LLM arbiter)
;;
;; A handler that must see what arrives while it runs reads the participant's
;; inbox from `inbox-cursor` with its own position. What it handles itself it
;; marks `consume!`d; what belongs to a later execution it leaves where it is
;; (optionally `defer!`ring it with data for that execution). The participant
;; resumes after the handler at the cursor, so the unconsumed messages keep
;; their order relative to everything else, and skips the consumed ones.

(defn inbox-cursor
  "The inbox position after the message the running handler of `p` was
   started for."
  [p]
  @(:cursor p))

(defn inbox-mark
  "What an earlier reader decided about inbox message `msg`: `::consumed`, a
   map (data for its execution, see `defer!`) or nil."
  [p msg]
  (get @(:arbitration p) (:id msg)))

(defn consume!
  "Mark inbox message `msg`, read ahead by `p`'s active handler, as handled:
   the participant skips it."
  [p msg]
  (when-let [id (:id msg)]
    (swap! (:arbitration p) assoc id ::consumed))
  nil)

(defn defer!
  "Leave inbox message `msg` to a later execution of `p`, which receives it
   with `data` merged in."
  [p msg data]
  (when-let [id (:id msg)]
    (swap! (:arbitration p) assoc id data))
  nil)

(defn- take-mark!
  "Remove and return the mark of `msg`."
  [p msg]
  (when-let [id (:id msg)]
    (let [[before _] (swap-vals! (:arbitration p) dissoc id)]
      (get before id))))

(defn- cancel-task!
  "Cancel task `h` (a no-op when it has ended)."
  [h]
  (when h
    (try (spindel/cancel-task! h)
         (catch Throwable t
           (log/warn ::cancel-failed {:error (ex-message t)}))))
  nil)

(defn- plain-data?
  "True for EDN a message or store can carry: no functions, handles or
   records."
  [x]
  (cond
    (or (nil? x) (string? x) (keyword? x) (symbol? x) (number? x)
        (boolean? x) (uuid? x) (inst? x)) true
    (record? x) false
    (map? x) (every? (fn [[k v]] (and (plain-data? k) (plain-data? v))) x)
    (coll? x) (every? plain-data? x)
    :else false))

(defn failure-data
  "The data of a handler failure `t` of participant `participant-id` on
   input `msg`: its message, exception class and the plain entries of its
   ex-data."
  [participant-id msg t]
  (cond-> {:kind :handler
           :participant participant-id
           :input (:id msg)
           :message (or (ex-message t) (.getName (class t)))
           :class (.getName (class t))}
    (ex-data t) (assoc :data (into {} (filter (fn [[k v]] (and (plain-data? k) (plain-data? v))))
                                   (ex-data t)))))

(defn handler-failure
  "The reply spec that answers Message `msg` when participant
   `participant-id`'s handler failed on it with `t`: addressed to the
   sender, in reply to `msg`, with `:metadata {:failure data}`
   (`failure-data`)."
  [participant-id msg t]
  (let [data (failure-data participant-id msg t)]
    {:to (:from msg)
     :content (str "Handling message " (:id msg) " failed: " (:message data))
     :metadata {:failure data}}))

(defn handler-failure?
  "True when message `msg` reports a handler failure (`handler-failure`)."
  [msg]
  (= :handler (get-in msg [:metadata :failure :kind])))

(defn- handler-failure-exception
  "The error an ask fails with when its reply reports a handler failure."
  [reply]
  (let [failure (get-in reply [:metadata :failure])]
    (ex-info (str "Participant " (:participant failure) " failed: " (:message failure))
             (assoc failure :type ::handler-failed :reply (:id reply)))))

(defn- fail-asker!
  "Fail the ask (if any) waiting for `p`'s answer to `env` with `error`."
  [room p env error]
  (let [asker (get @(:participants room) (:from env))]
    (when (and (:failure asker) (= (:request-id asker) (:id env)) (= (:id p) (:to env)))
      (spindel/deliver! (:failure asker) error))))

(defn- participant-task
  "The participant's task in the room's world: read the inbox, run on-message,
   emit the reply.

   The inbox is one view of the room log filtered by the union of the
   participant's topics, so every message is delivered to it at most once,
   in log order. A handler that read ahead (`consume!`, `defer!`) leaves
   marks that apply here.

   A handler that fails, also by throwing from on-message itself before it
   returns its task, is logged with the message, its sender and the error,
   fails the ask waiting for it, and the participant handles its next
   message."
  [p room]
  (spindel/task
   (loop [pos (:inbox p)]
     (when-let [[env nx] (spindel/await pos)]
       (let [mark (take-mark! p env)]
         (if (= ::consumed mark)
           (recur nx)
           (let [env (if (map? mark) (merge env mark) env)
                 parent-message (when (instance? Message env) env)
                 _ (reset! (:cursor p) nx)
                 started (try {:handler ((:on-message p) p env)}
                              (catch Throwable t {:error t}))
                 handler (:handler started)
                 ;; `leave` swaps this atom to ::participant-closed before
                 ;; teardown. CAS prevents a concurrently entering handler from
                 ;; escaping the participant's lifecycle boundary.
                 handler-owned? (and handler (compare-and-set! (:active p) nil handler))
                 outcome
                 (cond
                   (:error started) started
                   handler-owned?
                   (try
                     {:reply (spindel/await handler)}
                     (catch Throwable t
                       {:error t})
                     (finally
                       (compare-and-set! (:active p) handler nil)))
                   :else {})
                 reply-spec (:reply outcome)
                 error (:error outcome)]
             (when error
               (log/log (if (spin-cancellation? error) :debug :error) ::on-message-error
                        "Participant handler failed; the participant continues"
                        {:participant (:id p) :message-id (:id env) :from (:from env)
                         :data (ex-data error) :error error})
               (when-not (spin-cancellation? error)
                 (fail-asker! room p env error)))
             (when reply-spec
               (try (host/blocking (emit-reply! room p reply-spec parent-message))
                    (catch Throwable t
                      (log/error ::emit-reply-error "participant emit-reply error"
                                 {:participant (:id p) :message-id (:id env) :data (ex-data t) :error t}))))
             ;; Every way this handler ended settles what it still owes: a reply
             ;; that a wrapper dropped, or a handler that threw before handing
             ;; its reply over. The callbacks are host work (durable Run writes).
             (let [reason (cond
                            (nil? error) :withheld
                            (spin-cancellation? error) :abandoned
                            :else :handler-failed)]
               (when (seq (:pending @(:obligations p)))
                 (host/blocking (settle-obligations! p reason error))))
             (recur nx))))))))

(defn conversation-id
  "The root conversation of this room. A private fork buffers its suffix
   until an accepted merge imports it into its parent's history."
  [room]
  (rstore/conversation-id room))

(def ^:private fork-transfer-state-key :dvergr/fork-transfer-state)

(defn- run-listener-callback!
  "Run listener callback `f` on `msg` unless the listener is closing; host
   side (a blocking worker). Returns once the callback has physically exited."
  [room lifecycle f msg]
  (let [done (promise)
        claimed?
        (loop []
          (let [state @lifecycle]
            (if (= :open (:status state))
              (if (compare-and-set! lifecycle state {:status :active :done done})
                true
                (recur))
              false)))]
    (when claimed?
      (try
        (when (map? msg) (f msg))
        (catch Throwable t
          (log/error :room/listener-failed {:room (:id room) :error (.getMessage t)}))
        (finally
          (swap! lifecycle
                 (fn [state]
                   {:status (if (= :closing (:status state))
                              :closed
                              :open)}))
          (deliver done true))))
    nil))

(defn- install-room-listener!
  [room f]
  (let [sub (bus/subscribe! (:bus room) [:type :user/message])
        lifecycle (atom {:status :open})
        ;; a task in the room's world reads the room log; each callback runs
        ;; off the world (it may block: a channel egress, a store write)
        listener (spawn-in!
                  room
                  #(spindel/task
                    (loop [pos (:position sub)]
                      (when-let [[msg nx] (spindel/await pos)]
                        (host/blocking (run-listener-callback! room lifecycle f msg))
                        (recur nx)))))
        _ (spindel/demand! listener
                           {:on-error
                            (fn [error]
                              (when-not (spin-cancellation? error)
                                (log/error ::room-listener-error "Room listener process failed" {:room (:id room)
                                                                                                 :error (ex-message error)})))})
        owned (or (:dvergr/owned-listeners @(:meta room)) (atom #{}))
        entry {:subscription sub :task listener :lifecycle lifecycle :callback f}]
    (swap! owned conj entry)
    (swap! (:meta room) assoc :dvergr/owned-listeners owned)
    listener))

(defn on-each-message
  "Spawn a listener that calls `(f msg)` for EVERY conversational message posted
   to `room` (every `[:type :user/message]` on the bus), in order — the whole
   room stream, not a `:to`-addressed subset. Use for mirrors/relays that must
   reflect the entire room (a channel egress that shows what a rich UI shows).
   Errors in `f` are logged, never swallowed, and don't stop the listener."
  [room f]
  (host/refuse-in-body! "on-each-message" {:room-id (:id room)})
  (with-room-lock room
    (ensure-room-work-admitted! room :on-each-message)
    (install-room-listener! room f)))

(declare fork-handle fork-status)

(defn- begin-room-quiescence!
  [room operation]
  (let [token (random-uuid)]
    (agent-run/fence-room-admission!
     room
     (fn [admitted active]
       (with-room-lock room
         (swap! (:meta room)
                (fn [metadata]
                  (if-let [state (get metadata fork-transfer-state-key)]
                    (if (and (= :close operation)
                             (= :close (:operation state))
                             (= :recovery-required (:state state)))
                      ;; Preserve the original lifecycle token: a failed
                      ;; close is resumed, not fenced again.
                      (update metadata fork-transfer-state-key assoc
                              :state :tearing-down :operation :close)
                      (throw (ex-info "Room is already fenced for lifecycle work"
                                      {:type ::room-lifecycle-in-progress
                                       :fork/id (:id room)
                                       :operation operation
                                       :fork/transfer-state state})))
                    (assoc metadata fork-transfer-state-key
                           {:state :tearing-down
                            :token token
                            :operation operation
                            :admitted-run-ids admitted
                            :admitted-trigger-ids (into #{} (keep :run/trigger) active)})))))))))

(defn- drain-room-listeners!
  "Stop Room-owned listeners and wait for active callbacks to physically exit.
   Returns their callbacks so a recoverable transfer failure can reinstall them."
  ([room operation] (drain-room-listeners! room operation nil))
  ([room operation on-fenced!]
   (begin-room-quiescence! room operation)
   (when on-fenced!
     (on-fenced! (get-in @(:meta room) [fork-transfer-state-key :token])))
   (if-let [owned (:dvergr/owned-listeners @(:meta room))]
     (let [entries (vec @owned)]
       (doseq [{:keys [task lifecycle]} entries]
         (let [state (swap! lifecycle
                            (fn [state]
                              (case (:status state)
                                :open {:status :closed}
                                :active (assoc state :status :closing)
                                state)))]
           (cancel-task! task)
           (when-let [done (:done state)]
             (when (= ::timeout (deref done 5000 ::timeout))
               (swap! (:meta room) update fork-transfer-state-key
                      assoc
                      :state :recovery-required
                      :operation operation
                      :error "listener callback drain timed out")
               (throw (ex-info "Timed out waiting for a Room listener callback"
                               {:type ::listener-drain-timeout
                                :room-id (:id room)}))))))
       (reset! owned #{})
       (mapv :callback entries))
     [])))

(defn- seal-room-quiescence!
  "Retire the causal-post handoff after every admitted Run has acknowledged
   cancellation. No Room write may cross this boundary into settlement."
  [room operation]
  (with-room-lock room
    (let [state (get @(:meta room) fork-transfer-state-key)]
      (when (= :tearing-down (:state state))
        (swap! (:meta room) update fork-transfer-state-key
               assoc :state :settling :operation operation))))
  nil)

(defn- restore-room-listeners!
  [room callbacks]
  (with-room-lock room
    (doseq [f callbacks]
      (install-room-listener! room f))))

(defn- recover-room-quiescence!
  [room callbacks work-fence error]
  (let [handle (fork-handle room)
        token (get-in @(:meta room) [fork-transfer-state-key :token])]
    (if (or (nil? handle) (= :open (fork-status room)))
      (let [restore-error (try
                            (restore-room-listeners! room callbacks)
                            nil
                            (catch Throwable listener-error listener-error))]
        (if restore-error
          (do
            (swap! (:meta room) update fork-transfer-state-key
                   assoc :state :recovery-required :error (ex-message restore-error))
            (throw (ex-info "Room listener restoration failed; recovery is required"
                            {:type ::fork-transfer-recovery-required
                             :fork/id (:id room)
                             :operation :teardown
                             :error (ex-message error)
                             :restore-error (ex-message restore-error)}
                            restore-error)))
          (let [recovered?
                (agent-run/recover-room-admission!
                 room
                 (fn []
                   (with-room-lock room
                     (when (and (= token (get-in @(:meta room)
                                                 [fork-transfer-state-key :token]))
                                (or (nil? work-fence)
                                    (sandbox-work/recover-room-work! room work-fence)))
                       (swap! (:meta room) dissoc fork-transfer-state-key)
                       true))))]
            (if recovered?
              (throw error)
              (throw (ex-info "Room lifecycle changed during recovery"
                              {:type ::fork-transfer-recovery-required
                               :fork/id (:id room)
                               :operation :teardown
                               :error (ex-message error)}
                              error))))))
      (do
        (swap! (:meta room) update fork-transfer-state-key
               assoc :state :recovery-required :error (ex-message error))
        (throw error)))))

(defn- mark-room-recovery-if-owned!
  "Mark a failed lifecycle operation without overwriting a newer contender's
   fence. A nil or stale token owns no lifecycle state."
  [room token operation error]
  (when token
    (with-room-lock room
      (when (= token (get-in @(:meta room)
                             [fork-transfer-state-key :token]))
        (swap! (:meta room) update fork-transfer-state-key
               assoc
               :state :recovery-required
               :operation operation
               :error (ex-message error)))))
  nil)

(defn messages
  "Return a Room's message history.

   When the Room is persistent (has a :store), reads from the store —
   surviving daemon restarts. For ephemeral rooms, returns the bus's
   in-memory log filtered to message-shaped events.

   Opts:
     :limit  — cap result size (default 100)
     :since  — only messages after this java.util.Date
     :thread-root-id — restrict to one topical projection inside the Room"
  ([room] (messages room {}))
  ([room {:keys [limit since] :as opts}]
   (if-let [store (:store room)]
     (rstore/-list-messages store (conversation-id room) (merge {:limit (or limit 100)} opts))
     (let [filtered (->> (bus/log (:bus room))
                         (filter rstore/message-shape?)
                         (filter (if since
                                   #(when-let [t (:ts %)]
                                      (> (.getTime ^java.util.Date (java.util.Date. ^long t))
                                         (.getTime ^java.util.Date since)))
                                   identity))
                         (filter (if-let [root (:thread-root-id opts)]
                                   #(= root (thread-root-id %))
                                   identity)))]
       (vec (take-last (or limit 100) filtered))))))

(defn metadata-update!
  "Update the Room's :meta atom AND mirror the change to the store
   if persistent. The :meta atom holds open-ended room metadata
   (telegram-chat-id, type, etc.); use this whenever it changes so
   restarts hydrate the same values."
  [room update-fn & args]
  (let [new-meta (swap! (:meta room)
                        (fn [current]
                          (let [updated (apply update-fn (dissoc current preparation/leases-key) args)]
                            (if (contains? current preparation/leases-key)
                              (assoc updated preparation/leases-key (get current preparation/leases-key))
                              (dissoc updated preparation/leases-key)))))]
    (when-let [store (:store room)]
      (rstore/-store-room! store (:id room)
                           {:slug (:slug room)
                            :title (:title room)
                            :parent-id (:parent-id room)
                            :meta (dissoc new-meta preparation/leases-key)}))
    (dissoc new-meta preparation/leases-key)))

(defn- ensure-room-work-admitted!
  [room operation & [payload]]
  (when-let [state (get @(:meta room) fork-transfer-state-key)]
    (let [run-id (some-> payload :metadata :run-id)
          admitted-trigger? (and (= :post operation)
                                 (= :tearing-down (:state state))
                                 (or (contains? (:admitted-trigger-ids state) (:id payload))
                                     (contains? (:admitted-run-ids state) run-id)))]
      (when-not admitted-trigger?
        (throw (ex-info "Room is fenced for fork authority transfer"
                        {:type ::fork-transfer-in-progress
                         :fork/id (:id room)
                         :operation operation
                         :fork/transfer-state state}))))))

(defn- ensure-reply-admitted!
  "A participant's reply to a message it was handed (spec Q11): admitted
   while the room is open or tearing down for a close or a transfer (the
   handler was admitted before the fence), refused once the room's close is
   stuck or done, or the room is settling or awaiting recovery."
  [room]
  (when-let [state (get @(:meta room) fork-transfer-state-key)]
    (when-not (and (= :tearing-down (:state state)) (not (:replies-refused? state)))
      (throw (ex-info "Room no longer admits replies"
                      {:type ::reply-refused
                       :room-id (:id room)
                       :state (:state state)})))))

(defn- supervised-participant
  "A host resource spans the entire inbox loop. Arm cleanup before the
   first input. Cancellation wakes the wait without interrupting cleanup. The participant
   cannot physically join until close! returns."
  [room p open!]
  (spindel/task
   (let [ready (spindel/deferred (:ctx room))
         stopped (promise)
         _lifetime (spindel/task
                    (host/uninterrupted
                     (spindel/on-cancel! #(deliver stopped true))
                     (let [close! (try (open!)
                                       (catch Throwable t
                                         (spindel/deliver! ready t)
                                         (throw t)))]
                       (try (spindel/deliver! ready true)
                            @stopped
                            (finally (close!))))))]
     (try
       (let [started (spindel/await ready)]
         (when (instance? Throwable started) (throw started))
         (spindel/await (participant-task p room)))
       (finally (deliver stopped true))))))

(defn join
  "Register participant in room, open its inbox on the room log and start its
   task. Returns the participant with :inbox and :process set.

   The inbox holds two topics from the start:
     [:to (:id p)] — directly-addressed messages (and multicasts naming it)
     [:to nil]     — broadcast messages (no specific recipient)
   An explicit `with-recipients` selection routes only to those direct
   inboxes, not the broadcast inbox. No message reaches a participant twice:
   the inbox is one view filtered by the union of its topics. The chat-room
   semantic — \"every participant sees every broadcast post; targeted posts
   only the addressed one\" — falls out naturally."
  [room p]
  ;; host only: from a body the participant would be the caller's child (H2)
  (host/refuse-in-body! "join" {:room-id (:id room) :participant (:id p)})
  (with-room-lock room
    (ensure-room-work-admitted! room :join)
    (when (and (::open! p) (:participant/incarnation p))
      (throw (ex-info "Install a fresh supervised participant with its own grants" {:id (:id p)})))
    (let [;; Every join owns fresh lifecycle handles, even when callers reuse
          ;; the exact Participant value. A delayed leave must never close a
          ;; replacement incarnation's handler, inbox, or obligations.
          topics (atom #{[:to (:id p)] [:to nil]})
          b (:bus room)
          inbox (bus/filtered b (bus/tail-position b)
                              (fn [m] (some #(bus/topic-matches? % m) @topics)))
          p' (assoc p
                    :active (atom nil)
                    :obligations (atom {:pending {}})
                    :topics topics
                    :cursor (atom nil)
                    :arbitration (atom {})
                    :inbox inbox
                    :participant/incarnation (random-uuid)
                    ;; The participant carries the room it is JOINED to, so a
                    ;; handler operates on its actual room — not one baked
                    ;; into a closure. Critical for fork clones: the same
                    ;; on-message, joined to a fork, must rehydrate/account
                    ;; against the FORK, not the parent it was built for.
                    :room room)
          proc (spawn-in! room #(if-let [open! (::open! p')]
                                  (supervised-participant room p' open!)
                                  (participant-task p' room)))]
      (spindel/demand! proc
                       {:on-error
                        (fn [error]
                          (when-not (spin-cancellation? error)
                            (log/error ::participant-process-error "participant process failed"
                                       {:participant (:id p') :data (ex-data error) :error error})))})
      (let [p'' (assoc p' :process proc)]
        (swap! (:participants room) assoc (:id p) p'')
        p''))))

;; ============================================================================
;; Dynamic subscriptions — let participants listen to extra tagged channels
;; ============================================================================

(defn subscribe!
  "Add `topic` to joined participant `p`'s inbox, e.g. an auditor watching
   `[:type :escalation/budget]` regardless of recipient. The inbox applies it
   to the messages it has not read yet. Returns the topic. Idempotent.

   A message matching several of the participant's topics is still delivered
   once. Reader policies (latest-only topics) do not apply to an inbox: a
   participant handles every message it receives."
  ([room p topic]
   (subscribe! room p topic nil))
  ([room p topic _opts]
   (with-room-lock room
     (ensure-room-work-admitted! room :subscribe)
     (bus/topic-matches? topic {})        ; validates the topic
     (swap! (:topics p) conj topic)
     topic)))

(defn unsubscribe!
  "Remove `topic` from participant `p`'s inbox."
  [_room p topic]
  (swap! (:topics p) disj topic)
  nil)

(defn- cancel-participant!
  "Remove participant `participant-id` from the room's routing table, cancel
   its task and close its inbox, without waiting. Returns the participant
   (nil when it is not joined, or is another incarnation)."
  [room participant-id expected-incarnation]
  (when-let [p (locking (:meta room)
                 (let [current (get @(:participants room) participant-id)]
                   (when (or (nil? expected-incarnation)
                             (= expected-incarnation (:participant/incarnation current)))
                     current)))]
    ;; Close the handler slot first. A concurrent participant slice can install
    ;; a handler only via CAS from nil, so no new handler escapes this boundary.
    (locking (:meta room)
      (when-let [active (:active p)]
        (reset! active ::participant-closed)))
    (preparation/cancel-participant! room p)
    ;; The cancelled handler cannot settle what it owes; the participant does,
    ;; before it cancels the handler: the work of a Run the handler owns ends
    ;; the Run once it has joined, and without the obligation's outcome
    ;; recorded by then the Run would read as `:abandoned`.
    (settle-obligations! p :abandoned nil true)
    (cancel-task! (:process p))
    (some-> (:topics p) (reset! #{}))
    (some-> (:arbitration p) (reset! {}))
    (swap! (:participants room)
           #(if (and (= (:participant/incarnation p)
                        (:participant/incarnation (get % participant-id)))
                     (identical? (:active p) (:active (get % participant-id))))
              (dissoc % participant-id) %))
    p))

(defn leave
  "Remove participant from room's routing table, cancel its task and close
   its inbox, then join the task: leave returns once the participant, its
   handler and the host work they ran (`blocking`) have exited (K3). The
   task's cancellation cancels the handler it awaits (a task it owns, or a
   computation only it demands); a completion racing in after leave runs
   nothing after its await point. Calling leave repeatedly is safe. Host
   only."
  ([room participant-id] (leave room participant-id nil))
  ([room participant-id expected-incarnation]
   (host/refuse-in-body! "leave" {:room-id (:id room) :participant participant-id})
   (when-let [proc (:process (cancel-participant! room participant-id expected-incarnation))]
     (spindel/await-joined proc))
   nil))

(defn- leave-all!
  "Cancel and remove every participant currently registered in `room`,
   without waiting: the room's close joins them with its world (or owner)."
  [room]
  (doseq [participant-id (keys @(:participants room))]
    (cancel-participant! room participant-id nil))
  nil)

(defn- drain-room-runs!
  "Request cancellation of every live Run owned by `room` and wait up to five
   seconds for their executors to release their execution leases. The lifecycle
   watch is installed before cancellation so the final transition cannot race
   the wait. This covers LLM turns and directly interpreted agent programs."
  [room]
  (let [room-id (:id room)
        admitted (agent-run/close-room-admission! room)
        stopped (promise)
        watch-key (Object.)]
    (try
      (agent-run/watch-runs!
       watch-key
       (fn [_]
         (let [live-ids (into #{} (map :run/id) (agent-run/active-runs room-id))]
           (when (empty? (set/intersection admitted live-ids))
             (deliver stopped true)))))
      (doseq [run-id admitted]
        (agent-run/cancel-room-run! room-id run-id))
      (when (seq admitted)
        (deref stopped 5000 ::timeout))
      (let [live-ids (into #{} (map :run/id) (agent-run/active-runs room-id))
            remaining (set/intersection admitted live-ids)]
        (when (seq remaining)
          (throw (ex-info "Room teardown timed out waiting for live Runs"
                          {:type ::run-drain-timeout
                           :room-id room-id
                           :run-ids remaining}))))
      (finally
        (agent-run/unwatch-runs! watch-key)))))

(def default-close-deadline-ms
  "How long `close-room!` waits for everything a room ran to be joined."
  30000)

(defn- close-owner!
  "Close a `:none` fork's owner: cancel it and join everything it ran. Throws
   when that is not joined in time (fork construction and settlement)."
  [owner]
  (when-not (room-scope/close! owner default-close-deadline-ms)
    (throw (ex-info "A fork's work was not joined in time"
                    {:type ::fork-owner-not-joined}))))

(defn- world-owner?
  "Whether `room` owns its world: not a `:none` fork (it runs under an owner
   in its parent's world). A `:ctx` fork room owns its world, the layer
   fork's: its close releases and joins it like any room's."
  [room]
  (nil? (:scope room)))

(defn room-closed?
  "Whether this Room's runtime close completed: everything it ran was
   joined. A closed room has left the registry, except a `:ctx` fork that
   is not settled (F11): it stays registered, reviewable, until its
   settlement (merge, discard) removes it, which is the later frontier."
  [room]
  (= :closed (get-in @(:meta room) [fork-transfer-state-key :state])))

(defn- mark-closed! [room]
  (swap! (:meta room) assoc fork-transfer-state-key {:state :closed :operation :close})
  nil)

(defn- begin-room-close!
  "Fence `room` for close and return its lifecycle state (with the Runs
   admitted before the fence). A close that was stuck or failed resumes on
   its original fence: admission stays closed and is not fenced again (the
   room's world may already be released)."
  [room]
  (let [state (get @(:meta room) fork-transfer-state-key)]
    (if (and (= :close (:operation state)) (#{:stuck :recovery-required} (:state state)))
      (do (swap! (:meta room) update fork-transfer-state-key assoc :state :tearing-down)
          state)
      (do (begin-room-quiescence! room :close)
          (get @(:meta room) fork-transfer-state-key)))))

(defn- forks-in-world
  "The registered `:none` forks below `room` (forks of it and of its forks):
   they run in `room`'s world, so they close with it."
  [room]
  (let [below? (fn below? [r seen]
                 (when-let [pid (:parent-id r)]
                   (or (= pid (:id room))
                       (when-not (contains? seen pid)
                         (some-> (rreg/lookup pid) (below? (conj seen pid)))))))]
    (filterv #(and (:scope %) (identical? (:ctx %) (:ctx room)) (below? % #{}))
             (rreg/list-rooms))))

(declare ctx-forks-of fork-handle fork-status unsettled-fork? fork-settled! resume-settlement-closes!
         resume-settlement-close! pending-closes settlement-report track-settlement-close!
         close-fork-world!)

(defn- cancel-room!
  "Request cancellation before joining the Room's host and runtime work."
  [room admitted-runs]
  ;; the admitted Runs first: a turn the close stops reads :cancel-requested,
  ;; not :participant-left from its agent's leave below
  (doseq [run-id admitted-runs]
    (try (agent-run/cancel-room-run! (:id room) run-id)
         (catch Throwable t
           (log/warn ::run-cancel-failed {:room (:id room) :run run-id :error (ex-message t)}))))
  (leave-all! room)
  (preparation/cancel-room! room)
  nil)

(defn- cancel-room-scope! [room]
  (cond
    (:scope room) (cancel-task! (:task (:scope room)))
    ;; what a closed fork is reviewed by (its workspace selection) stays
    ;; readable after the release (F11)
    (world-owner? room) (do (when-let [f (:fork-handle room)] (settlement/freeze! f))
                            (systems/retain-world-state! (:ctx room))
                            ;; and its message log (a store-less room's history)
                            (try (bus/log (:bus room)) (catch Throwable _ nil))
                            (interpreters/release-room-world! (:ctx room))))
  nil)

(defn- open-obligations
  "What `room` still runs: its world or owner when not joined (`scope-joined?`,
   the result of the owner's bounded close; a zero-timeout join snapshot races
   its own registration on a no-inline thread), host operations that have not
   exited, admitted Runs still live. Empty when everything is joined."
  [room admitted-runs scope-joined?]
  (let [scope-open? (cond (:scope room) (not scope-joined?)
                          (world-owner? room) (not (spindel/complete? (:ctx room)))
                          :else false)
        leases (preparation/open-leases room)
        live (into #{} (map :run/id) (agent-run/active-runs (:id room)))
        runs (set/intersection (set admitted-runs) live)]
    (cond-> {}
      (some :fork-construction? leases) (assoc :unpublished-fork true)
      scope-open? (assoc :world (if (:scope room) :fork-owner-running :running))
      (seq leases) (assoc :host-operations
                          (mapv #(select-keys % [:id :kind :agent-id]) leases))
      (seq runs) (assoc :runs runs))))

(defn- join-room-runs!
  "Wait for these exact admitted Runs to release their execution leases."
  [room admitted remaining]
  (if (empty? admitted)
    true
    (let [ended (promise)
          key (Object.)]
      (agent-run/watch-runs!
       key (fn [_] (when-not (some #(contains? admitted (:run/id %))
                                   (agent-run/active-runs (:id room)))
                     (deliver ended true))))
      (try (deref ended (remaining) false)
           (finally (agent-run/unwatch-runs! key))))))

(defn- join-room!
  "Wait until everything `room` ran is joined, or `deadline-ns` (System/
   nanoTime) passes. The world (or the fork's owner) is joined by the engine:
   every run retired, offloaded host work physically exited. Host operations
   and Runs are joined against the same deadline. Returns nil when all is
   joined, else what is still open."
  [room admitted-runs deadline-ns]
  (let [remaining #(max 0 (quot (- deadline-ns (System/nanoTime)) 1000000))
        admitted (set admitted-runs)
        ;; Releasing the parent world cascades discard through every layer
        ;; fork, including unpublished children with unacknowledged cleanup.
        constructions #(filter :fork-construction? (preparation/open-leases room))
        _ (doseq [lease (constructions)]
            (try ((:join! lease) (remaining)) (catch Exception _ nil)))
        ;; Isolated Runs own settlement of their work forks. Let that finish
        ;; before releasing the parent can start the layer's own discard.
        isolated (when (world-owner? room)
                   (into #{} (keep (fn [run]
                                     (when (and (= :ctx (:run/isolation run))
                                                (contains? admitted (:run/id run)))
                                       (:run/id run))))
                         (agent-run/active-runs (:id room))))
        blocked? (or (seq (constructions))
                     (not (join-room-runs! room isolated remaining)))
        _ (when-not blocked? (cancel-room-scope! room))
        scope-joined? (cond
                        blocked? false
                        (:scope room) (room-scope/close! (:scope room) (remaining))
                        (world-owner? room) (spindel/await-complete (:ctx room) (remaining) false))]
    (when-not blocked? (preparation/join-room! room (remaining)))
    (join-room-runs! room admitted remaining)
    (not-empty (open-obligations room admitted scope-joined?))))

(defn- run-world?
  "Whether `room` is the world of a Run (`dvergr.agent.world/open!`)."
  [room]
  (boolean (:run-world? @(:meta room))))

(defn- join-run-world-finish! [room remaining]
  (if-let [id (:run-id @(:meta room))]
    (agent-run/join-world-finish! id (:id room) (remaining))
    true))

(defn- join-run-world-runs!
  "Ask the Runs whose worlds are `forks` to stop and wait, until `(remaining)`
   ms have passed, for each to end: a Run settles its world itself, after its
   cleanups, so its world is closed by it, not under it. Returns
   `{fork-id run-id}` of those still live."
  [forks remaining]
  (let [run-of (into {} (keep (fn [fork] (when-let [id (:run-id @(:meta fork))] [(:id fork) id]))) forks)
        ids (set (vals run-of))
        live #(let [l (into #{} (comp (map :run/id) (filter ids)) (agent-run/active-runs))]
                (into {} (filter (fn [[_ id]] (contains? l id))) run-of))]
    (doseq [id ids]
      (try (agent-run/cancel-run! id) (catch Throwable _ nil)))
    (if (empty? (live))
      {}
      (let [ended (promise)
            key (Object.)]
        (agent-run/watch-runs! key (fn [_] (when (empty? (live)) (deliver ended true))))
        (try (deref ended (remaining) false)
             (finally (agent-run/unwatch-runs! key)))
        (live)))))

(declare fork-world-ancestry)

(def ^:dynamic ^:private *run-world-users* [])

(defn ^:no-doc with-run-world-use!
  "Record the host thread that must return before a Run can hand off its world."
  [control-room work-room f]
  (binding [*run-world-users*
            (conj *run-world-users* [control-room work-room (Thread/currentThread)])]
    (f)))

(defn- assert-not-run-world-user! [room]
  (doseq [[control-room work-room thread] *run-world-users*
          :when (and (identical? thread (Thread/currentThread))
                     (or (identical? room control-room)
                         (and (world-owner? room)
                              (some #(identical? % (:ctx room)) (fork-world-ancestry work-room)))))]
    (throw (ex-info "A Run cannot drain its own world while using it"
                    {:type ::run-world-self-drain
                     :room-id (:id room)
                     :run-id (:run-id @(:meta work-room))}))))

(defn ^:no-doc with-settlement-record-use!
  "Keep the exact Run record Room alive through a synchronous settlement and
   its compensation. A terminal retry stays owned by the pending close."
  [record-room fork f]
  (if (:store record-room)
    (preparation/with-settlement-record! record-room (:incarnation fork) (fn [_] (f)))
    (f)))

(defn- join-settlement-record-users! [room remaining]
  (let [users #(filterv :settlement-record (preparation/open-leases room))]
    (doseq [lease (users)]
      (try ((:join! lease) (remaining)) (catch Throwable _ nil)))
    (mapv :settlement-record (users))))

(defn- open-child-settlements [room remaining]
  (when (and (world-owner? room) (nil? (fork-handle room)) (spindel/complete? (:ctx room)))
    ;; Engine completion starts the parent-ended cascade. A child hook may
    ;; still use the root's stores. Return a portable, per-child close report.
    (into {}
          (map (fn [[id {:keys [meta last-error hook-error] :as status}]]
                 [(get meta :room-id id)
                  (cond-> (select-keys status [:fork/id :status :cleanup :hook-status :pending-children])
                    (or hook-error last-error) (assoc :error (ex-message (or hook-error last-error))))]))
          (settlement/dispose-children! (:ctx room) :parent-ended (remaining)))))

(declare close-room!)

(defn- close-for-shutdown! [room deadline-ms]
  (try
    (close-room! room {:deadline-ms deadline-ms})
    (catch clojure.lang.ExceptionInfo error
      (if (#{::room-lifecycle-in-progress ::rreg/lifecycle-in-progress} (:type (ex-data error)))
        {:status :stuck :room-id (:id room) :open {:settling true}}
        (throw error)))))

(defn close-room!
  "Close `room`: everything it ran stops and is joined, then it leaves the
   registry.

   Close fences the room (no post, join or Run is admitted), cancels what it
   runs — participants leave, host operations are interrupted, admitted Runs
   are cancelled, and its scope closes: a top-level room releases its world,
   a `:none` fork cancels its owner (`dvergr.runtime.room-scope`) — and joins
   all of it against one deadline (`:deadline-ms`, default
   `default-close-deadline-ms`). The `:none` forks running in the room's
   world close with it, and so do the runtimes of its `:ctx` forks (L2/F11:
   they stay unsettled and reviewable; the end of the room's world discards
   them); a fork whose close is stuck is closed again after the room's join,
   and when still stuck it is reported under `:open :forks` and keeps the
   room open. Nothing the room ran outlives the close.

   A Run's world (a `:ctx` fork made by `dvergr.agent.world/open!`) is its
   Run's to end: the Run settles it after its cleanups, which may read it (an
   Evaluator's capture). So the close does not close it first: once the room
   has stopped its own work it stops the Runs whose worlds fork the room and
   joins them, and only then closes the Run worlds they left open (a refused
   merge reopens one for review) and ends the room's world. A Run still live
   at the deadline keeps its world open and the room stuck (`:open
   :run-worlds {fork-id run-id}`), and a later close resumes.

   Closing a `:ctx` fork room ends its runtime only (F11): its world is
   released and joined, its settlement stays open and it stays registered
   (D3), reviewable and addressable by merge and discard, which unregister
   it.

   Returns nil when the room closed. When the deadline passes first (host
   work that ignores interruption), returns `{:status :stuck :room-id …
   :open …}` with what is still open; the room stays registered and fenced,
   its world reachable, and a later `close-room!` resumes the join.

   Reserves the exact registered incarnation first: a stale handle cannot
   fence its replacement. If the registry removal committed but its
   acknowledgement was lost, a retry reserves the empty slot and only records
   the close. No-op on a closed room."
  ([room] (close-room! room {}))
  ([room {:keys [deadline-ms] :or {deadline-ms default-close-deadline-ms}}]
   (when (and room (or (contains? @pending-closes (:incarnation room)) (not (room-closed? room))))
     (assert-not-run-world-user! room)
     (preparation/assert-not-host-owner! room)
     (when (spindel/in-run?)
       (throw (ex-info "close-room! joins: call it from the host"
                       {:type ::close-in-body :room-id (:id room)})))
     (if (identical? room (:fork (get @pending-closes (:incarnation room))))
       ;; settled, its settlement's close left work open: closing it is
       ;; resuming that close
       (when-let [open (resume-settlement-close! (:incarnation room) deadline-ms)]
         {:status :stuck :room-id (:id room) :open open})
       (let [removed? (true? (get-in @(:meta room) [fork-transfer-state-key :registry-removed?]))]
         (rreg/with-close-reservation!
           room (if removed? :removed :registered)
           (fn [{unregister! :unregister! removal-committed? :removed?}]
             (if removed?
             ;; everything was joined before the removal
               (mark-closed! room)
               (let [deadline (+ (System/nanoTime) (* 1000000 (long deadline-ms)))
                     token* (volatile! nil)]
                 (try
                   (let [{:keys [token admitted-run-ids]} (begin-room-close! room)
                         _ (vreset! token* token)
                       ;; the admitted Runs are asked to stop first: a Run
                       ;; whose world is one of the `:ctx` forks closed below
                       ;; reads :cancel-requested, not :abandoned (step 4)
                         _ (doseq [run-id admitted-run-ids]
                             (try (agent-run/cancel-room-run! (:id room) run-id)
                                  (catch Throwable _ nil)))
                         remaining #(max 0 (quot (- deadline (System/nanoTime)) 1000000))
                       ;; the forks in the room's world close first; a stuck
                       ;; one is closed again once the room's world joined
                         stuck-forks (into [] (filter #(= :stuck (:status (close-room! % {:deadline-ms (remaining)}))))
                                           (forks-in-world room))
                       ;; L2/F11: the runtimes of its `:ctx` forks end too;
                       ;; they stay unsettled and reviewable, and the end of
                       ;; this room's world discards them (the layer's
                       ;; parent-ended rule)
                       ;; one settling right now is reported like a stuck one
                         stuck-forks (into stuck-forks
                                           (filter #(= :stuck (:status (close-for-shutdown! % (remaining)))))
                                         ;; a Run world is its Run's to end (below)
                                           (remove run-world? (ctx-forks-of room)))
                       ;; Ending an ancestor world would cascade through the
                       ;; still-live substrate of an unpublished descendant.
                         held (into {} (keep (fn [fork]
                                               (let [open (get-in @(:meta fork) [fork-transfer-state-key :open])]
                                                 (when (:unpublished-fork open) [(:id fork) open]))))
                                    stuck-forks)
                         _ (doseq [lease (preparation/open-leases room)]
                             (when-let [retry! (:retry-cleanup! lease)] (retry!)))
                         _ (cancel-room! room admitted-run-ids)
                       ;; A Run world settles itself: its Run ends it after
                       ;; its cleanups (an Evaluator's capture reads it
                       ;; there). Its Run is stopped and joined (once the room
                       ;; has stopped what it might wait on) before the end of
                       ;; this room's world would discard it; a Run world
                       ;; whose Run is still live keeps the room open
                         live-run-worlds (join-run-world-runs! (filterv run-world? (ctx-forks-of room)) remaining)
                       ;; a Run world its ended Run left open (a refused
                       ;; merge reopens it for review) closes like any fork
                         stuck-forks (into stuck-forks
                                           (filter #(= :stuck (:status (close-for-shutdown! % (remaining)))))
                                           (remove #(contains? live-run-worlds (:id %))
                                                   (filterv run-world? (ctx-forks-of room))))
                         held (into held (map (fn [[fork-id run-id]] [fork-id {:run run-id}])) live-run-worlds)
                       ;; forks settled before whose close left work open:
                       ;; their worlds are released only once it exited, so
                       ;; this room's world is not ended under them
                         record-users (join-settlement-record-users! room remaining)
                         settling (resume-settlement-closes! room (remaining))
                         open (cond (seq live-run-worlds) {:run-worlds live-run-worlds}
                                    (seq held) {:unpublished-fork true}
                                    (seq settling) {:settlement-closes settling}
                                    (seq record-users) {:settlement-record-users record-users}
                                    (not (join-run-world-finish! room remaining))
                                    {:owning-run (:run-id @(:meta room))}
                                    :else (join-room! room admitted-run-ids deadline))
                       ;; still stuck: reported, and they stay registered
                         open-forks (into held (keep (fn [fork]
                                                       (let [r (close-for-shutdown! fork (remaining))]
                                                         (when (= :stuck (:status r)) [(:id fork) (:open r)]))))
                                          (remove #(contains? held (:id %)) stuck-forks))
                         children (open-child-settlements room remaining)
                         open (cond-> open
                                (seq open-forks) (assoc :forks open-forks)
                                (seq children) (update :settlement-closes merge children))]
                     (cond
                       open
                       (do (swap! (:meta room) update fork-transfer-state-key assoc
                                  :state :stuck :open open
                                ;; sticky: a resumed close admits no reply (Q11)
                                  :replies-refused? true)
                           (log/warn ::close-stuck "Room close missed its deadline; the room stays reachable" {:room (:id room) :open open})
                           {:status :stuck :room-id (:id room) :open open})

                     ;; F11/D3: a closed `:ctx` fork that is not settled
                     ;; stays registered and addressable (review, merge,
                     ;; discard); its settlement unregisters it
                       (unsettled-fork? room)
                       (do (interpreters/finish-room-cleanup! room)
                           (mark-closed! room))

                       :else
                       (do (when (world-owner? room)
                             (interpreters/finish-room-cleanup! room))
                           (try (unregister!)
                                (finally
                                  (when (removal-committed?)
                                    (swap! (:meta room) update fork-transfer-state-key assoc
                                           :registry-removed? true))))
                           (mark-closed! room))))
                   (catch Throwable error
                     (mark-room-recovery-if-owned! room @token* :close error)
                     (throw error))))))))))))

(defn close-registered-rooms!
  "Host shutdown: close every registered Room against one deadline
   (`:deadline-ms`, default `default-close-deadline-ms`). Every room is first
   asked to stop (a close with no wait), then each one not yet closed is joined
   with the time left. Ingress must already be stopped. Returns
   `{:closed [room-id …] :stuck {room-id open}}`; a stuck room stays
   registered and reachable for a later close."
  ([] (close-registered-rooms! {}))
  ([{:keys [deadline-ms] :or {deadline-ms default-close-deadline-ms}}]
   (let [deadline (+ (System/nanoTime) (* 1000000 (long deadline-ms)))
         ;; Run worlds last: the close of the room each forks stops and
         ;; joins its Run, which settles it after its cleanups (an
         ;; Evaluator's capture reads it there); one closed first would be
         ;; released under them
         rooms (let [all (rreg/list-rooms)]
                 (into (vec (remove run-world? all)) (filter run-world?) all))]
     (doseq [room rooms
             :when (not (run-world? room))]
       (when-not (room-closed? room)
         (close-for-shutdown! room 0)))
     (let [result
           (reduce (fn [acc room]
                     (let [live-run (when (and (run-world? room) (not (room-closed? room)))
                                      (let [id (:run-id @(:meta room))]
                                        (when (some #(= id (:run/id %)) (agent-run/active-runs)) id)))
                           result (cond
                                    ;; its Run outlived its parent's close: not closed under it
                                    live-run {:status :stuck :open {:run live-run}}
                                    (room-closed? room) nil
                                    :else (close-for-shutdown! room (max 0 (quot (- deadline (System/nanoTime)) 1000000))))]
                       (if (= :stuck (:status result))
                         (assoc-in acc [:stuck (:id room)] (:open result))
                         (update acc :closed conj (:id room)))))
                   {:closed [] :stuck {}}
                   rooms)
           ;; Ingress has stopped, but admitted work may have registered another
           ;; room while joining, including a replacement with the same id.
           late (into #{} (comp (remove room-closed?) (map :id)
                                (remove #(contains? (:stuck result) %)))
                      (rreg/list-rooms))]
       (if (seq late)
         {:closed (filterv #(not (contains? late %)) (:closed result))
          :stuck (merge (:stuck result) (zipmap late (repeat {:registered-during-shutdown true})))}
         result)))))

;; ============================================================================
;; Drivers — §5.5 (multi-channel event sources alongside the inbox)
;;
;; The inbox channel is intrinsic to every participant. Additional drivers
;; are attached via these helpers; the participant-spin races them. Note
;; these set fields directly and do NOT wrap :factory — by design, a fork
;; of the participant (e.g. via fork-room for ToM probes) starts WITHOUT
;; drivers. External event subscriptions and tick cadences belong to the
;; original participant's lifecycle; the fork is hypothetical.
;; ============================================================================

;; NOTE: with-cadence / with-sources (the engine's self-tick / source drivers)
;; were removed — periodic + external work now arrives as ordinary Messages
;; posted by `dvergr.scheduler` (and channels), so the engine has no special
;; wake/driver concept and no `:tick`/`:source` envelopes.

;; ============================================================================
;; Combinators — the asymmetric algebra
;;
;; ask uses a stub asker {:id :inbox-sub} (not a full Participant) — no task
;; is started, so there is no per-ask leak. The asker is registered just long
;; enough for the reply to be routed, then dissoc'd.
;; ============================================================================

(defn- register-asker!
  "Host side of `ask`: a position on [:to asker-id] at the log's tail, and the
   stub registered under the Room's lock (transfer either sees it or fences
   the ask first)."
  [room request failure]
  (with-room-lock room
    (ensure-room-work-admitted! room :ask)
    (let [asker-id (:from request)
          sub (bus/subscribe! (:bus room) [:to asker-id])]
      (swap! (:participants room) assoc asker-id
             {:id asker-id :inbox-sub sub :request-id (:id request) :failure failure})
      sub)))

(defn ask
  "Send a message to target-id and await their reply. Returns a computation
   (`spindel/spin`) of the reply Message. The asker reads a position on
   [:to asker-id] taken before the message is posted, so the reply cannot be
   missed. When the target's handler fails on the request the ask fails with
   the handler's error (for instance :dvergr.runtime.preparation/cleanup-failed
   before model execution); a reply reporting a handler failure
   (`handler-failure?`) fails it with ex-data `:type ::handler-failed` and the
   failure's data.

   `msg-spec` is `{:content str & opts}` where `:metadata` (optional) is
   attached to the dispatched Message — used by agent handlers that pull
   per-session state (chat-ctx, source provenance) from the envelope."
  [room target-id msg-spec]
  (spindel/spin
   (let [asker-id (keyword (str "ask-" (random-uuid)))
         request (message asker-id target-id (:content msg-spec) nil (:metadata msg-spec))
         failure (spindel/deferred (spindel/current-world))
         asker-sub (host/blocking (register-asker! room request failure))]
     ;; try/finally so the stub is reclaimed on BOTH a normal reply AND
     ;; cancellation (a race loser, a timeout): cancellation unwinds the run
     ;; suspended at the await through the finally.
     (try
       (post room request)
       (let [result (spindel/await-any [(:position asker-sub) failure])]
         (cond
           (instance? Throwable result) (throw result)
           (handler-failure? (first result)) (throw (handler-failure-exception (first result)))
           :else (first result)))
       (finally
         (swap! (:participants room) dissoc asker-id))))))

(defn fan-out
  "Parallel ask to all targets; await all replies. Returns a computation of
   the vector of replies."
  [room targets msg-spec]
  (spindel/spin
   (spindel/await-all (mapv #(ask room % msg-spec) targets))))

(defn race
  "Send to all targets; return the first reply. The losers lose the race's
   demand, so their asks are cancelled."
  [room targets msg-spec]
  (spindel/spin
   (spindel/await-any (mapv #(ask room % msg-spec) targets))))

(defn quorum
  "Send to all targets; return the first n replies (in arrival order). The
   asks still pending then are cancelled."
  [room targets msg-spec n]
  (spindel/spin
   (loop [pending (into {} (map (fn [target]
                                  [target (spindel/spin [target (spindel/await (ask room target msg-spec))])]))
                        targets)
          replies []]
     (if (or (>= (count replies) n) (empty? pending))
       replies
       (let [[target reply] (spindel/await-any (vec (vals pending)))]
         (recur (dissoc pending target) (conj replies reply)))))))

(defn pipeline
  "Chain ask through targets: each reply becomes the next's content."
  [room targets msg-spec]
  (spindel/spin
   (loop [remaining       targets
          current-content (:content msg-spec)
          last-reply      nil]
     (if (empty? remaining)
       last-reply
       (let [reply (spindel/await (ask room (first remaining)
                                       {:content current-content}))]
         (recur (rest remaining) (:content reply) reply))))))

;; ============================================================================
;; Forking — the substrate primitive enabling speculation
;; ============================================================================
;;
;; Two kinds (spec F1):
;;
;; `:none` — a message-only probe in its parent's world under an owner task
;; of its own there (D1); merge appends its log to the parent's, discard
;; drops it. Its settlement claim is a host record in its meta.
;;
;; `:ctx` — a host fork of the parent's world, owned by the parent's root
;; scope. Spindel captures immutable store versions. The private workspace
;; owns no connection to the control store. Dvergr owns settlement, review,
;; publication and cleanup. The fork has its own runtime owner (F9).

;; F6a: the durable fork rows, wallets and store grants of `:ctx` forks are
;; `dvergr.system.forks`.

(defn ^:no-doc fork-row
  "The durable row of fork `fork-id` (F6a), or nil."
  [fork-id]
  (sdb/fork-row fork-id))

;; ---------------------------------------------------------------------------
;; The settlement record

(def ^:private none-claim-key
  "A `:none` fork's settlement claim in its meta: {:op :merged|:discarded
   :parent id :status :settling|:settled}."
  ::none-settlement)

(defn fork-handle
  "The layer `Fork` of a `:ctx` fork room (its settlement record and world),
   or nil. Process-local: it holds settlement authority and is never stored
   durably."
  [room]
  (:fork-handle room))

(defn fork-status
  "The layer settlement status of a `:ctx` fork room (`:open`, `:settling`,
   `:incomplete`, `:merged`, `:discarded`, `:transferred`, `:partitioned`),
   or nil for a room that is not one."
  [room]
  (some-> (fork-handle room) settlement/status :status))

(defn- unsettled-fork?
  "Whether `room` is a `:ctx` fork whose settlement is not terminal."
  [room]
  (contains? #{:open :settling :incomplete :transferred :partitioned} (fork-status room)))

(defn settlement-descriptor
  "The plain-data descriptor of a layer settlement record `f` (a `:ctx`
   fork's `Fork`, or a leaf of its partition), pinned (D1; simmis persists
   it as EDN):

   - `:fork/id`, `:fork/settlement-id` — the record's id (a leaf's is
     deterministic: `dvergr.rooms.settlement/leaf-id` of its root
     and its leaf key); the same uuid twice, the second the name simmis keys
     components by
   - `:fork/root-id` — a leaf's partitioned root, else nil
   - `:fork/leaf` — a leaf's caller-chosen key, else nil
   - `:fork/systems` — `{sid meta}` of the systems the record settles
   - `:fork/status` — `:open` `:settling` `:incomplete` `:merged`
     `:discarded` `:transferred` `:partitioned`
   - `:fork/owner` — the owner a transfer named, else nil
   - `:fork/room-id`, `:fork/parent-id` — the fork room and its parent room
   - `:fork/hook-status` — `:pending` `:failed` `:completed`, or nil
   - `:fork/locators` — each system's physical identity, base and version
   - `:fork/decision` — the durable canonical publication id, if any"
  [f]
  (let [d (settlement/describe f)
        metas (systems/metas (:world f))
        scope (or (:systems d) (keys metas))]
    {:fork/id (:fork/id d)
     :fork/settlement-id (:fork/id d)
     :fork/root-id (:partition-of d)
     :fork/leaf (:leaf d)
     :fork/systems (select-keys metas scope)
     :fork/status (:status d)
     :fork/owner (:owner d)
     :fork/room-id (get-in d [:meta :room-id])
     :fork/parent-id (get-in d [:meta :parent-id])
     :fork/hook-status (:hook-status d)
     :fork/locators (:locators d)
     :fork/decision (get-in d [:plan :decision])}))

(defn fork-descriptor
  "The pinned plain-data descriptor (`settlement-descriptor`) of a `:ctx`
   fork room's settlement record, or nil for a room that is not one."
  [room]
  (some-> (fork-handle room) settlement-descriptor))

(defn- settlement-of
  "The settlement an operation names: {:op :merged :parent id} or {:op
   :discarded}."
  [fork operation]
  (case operation
    (:merge :merged) {:op :merged :parent (:parent-id fork)}
    (:discard :discarded) {:op :discarded}
    nil))

(defn settlement
  "How `fork` was settled: {:op :merged :parent id} or {:op :discarded}, or
   nil while it is not. A `:ctx` fork's is its layer record's terminal
   status."
  [fork]
  (if-let [f (fork-handle fork)]
    (settlement-of fork (:status (settlement/status f)))
    (let [c (get @(:meta fork) none-claim-key)]
      (when (= :settled (:status c)) (dissoc c :status)))))

(defn settlement-claim
  "The settlement an attempt holds on `fork` (in progress, left
   `:incomplete`, or completed), or nil."
  [fork]
  (if-let [f (fork-handle fork)]
    (let [{:keys [status operation]} (settlement/status f)]
      (case status
        (:settling :incomplete) (settlement-of fork operation)
        (:merged :discarded) (settlement-of fork status)
        nil))
    (some-> (get @(:meta fork) none-claim-key) (dissoc :status))))

(defn- claim-none!
  "Claim a `:none` fork's settlement as `settlement`. Returns nil when this
   attempt holds it, else the claim that does."
  [fork settlement]
  (let [[old _] (swap-vals! (:meta fork)
                            #(if (get % none-claim-key)
                               %
                               (assoc % none-claim-key (assoc settlement :status :settling))))]
    (some-> (get old none-claim-key) (dissoc :status))))

(defn- end-none!
  "End the `:none` fork's claim: settled, or given back after a failure."
  [fork completed?]
  (swap! (:meta fork) #(if completed?
                         (assoc-in % [none-claim-key :status] :settled)
                         (dissoc % none-claim-key)))
  nil)

(defn- ctx-forks-of
  "The registered `:ctx` forks of `room` whose runtime has not been closed."
  [room]
  (filterv #(and (fork-handle %) (= (:id room) (:parent-id %)) (not (room-closed? %)))
           (rreg/list-rooms)))

(defn unsettled-forks
  "The registered `:ctx` forks of `room` whose settlement is not terminal,
   closed ones included (F11: they stay reviewable until settled)."
  [room]
  (filterv #(and (= (:id room) (:parent-id %)) (unsettled-fork? %)) (rreg/list-rooms)))

(defn stop-forks!
  "Daemon stop (F11): every registered `:ctx` fork that is not settled has
   its settlement record abandoned to boot cleanup
   (`dvergr.rooms.settlement/abandon!`; its branches and stores stay, its
   durable row stays non-terminal, F6a), then its runtime closed and its
   wallet's remainder returned (B2). The records are abandoned first, the
   outermost fork of each tree only (the layer takes its forks with it):
   closing a fork's world is the end of its own forks' parent, which would
   start discarding them. Returns `{:abandoned [id …] :not-abandoned [id …]
   :stuck {id open} :held {id run-id}}`; `:not-abandoned` names forks whose
   record was not open, transferred or incomplete when the stop came, or
   that a settlement took before the layer could abandon them.

   A Run's world is its Run's to end (`close-room!`): the Runs of the Run
   worlds are stopped and joined first, so each settles its world after its
   cleanups. A fork tree holding a Run world whose Run is still live is left
   untouched, its forks neither abandoned nor closed, and reported under
   `:held` (`{fork-id run-id}`): the stop is not done, a later one resumes.
   One deadline (`:deadline-ms`) covers the joins and every fork's close."
  ([] (stop-forks! {}))
  ([{:keys [deadline-ms] :or {deadline-ms default-close-deadline-ms}}]
   (let [deadline (+ (System/nanoTime) (* 1000000 (long deadline-ms)))
         ;; A Run world is its Run's to end (close-room!): its Run is stopped
         ;; and joined first, so it settles its world after its cleanups
         ;; (an Evaluator's capture), before the world's record is abandoned
         ;; or its runtime closed. A tree holding a Run world whose Run is
         ;; still live is left as it is (stuck), for a later stop.
         live (join-run-world-runs! (filterv #(and (run-world? %) (not (room-closed? %))) (rreg/list-rooms))
                                    #(max 0 (quot (- deadline (System/nanoTime)) 1000000)))
         unsettled (filterv unsettled-fork? (rreg/list-rooms))
         by-id (into {} (map (juxt :id identity)) unsettled)
         root-of (fn root-of [f] (if-let [p (get by-id (:parent-id f))] (root-of p) f))
         held-roots (into #{} (keep #(some-> (get by-id %) root-of :id)) (keys live))
         forks (filterv #(not (contains? held-roots (:id (root-of %)))) unsettled)
         abandoned (into {}
                         (keep (fn [f]
                                 (when (identical? f (root-of f))
                                   [(:id f) (and (contains? #{:open :transferred :incomplete} (fork-status f))
                                                 (settlement/abandon! (fork-handle f)))])))
                         forks)]
     (reduce
      (fn [acc fork]
        (let [r (close-for-shutdown! fork (max 0 (quot (- deadline (System/nanoTime)) 1000000)))
              acc (if (get abandoned (:id (root-of fork)))
                    (update acc :abandoned conj (:id fork))
                    (update acc :not-abandoned conj (:id fork)))]
          (if (= :stuck (:status r))
            (assoc-in acc [:stuck (:id fork)] (:open r))
            (do
                  ;; its wallet's close is only asked for here: the daemon's
                  ;; drain (`dvergr.resource.lifecycle/drain!`) waits for all
                  ;; of them at once
              (try (forks/return! (:id (fork-handle fork)))
                   (catch Throwable t
                     (log/warn ::fork-wallet-not-returned "A fork's wallet could not be closed at stop; boot recovery seals it" {:room (:id fork) :error (ex-message t)})))
                  ;; its record left the process (boot cleanup owns it now):
                  ;; the closed fork room leaves the registry with its daemon
              (when (get abandoned (:id (root-of fork)))
                (rreg/unregister! (:id fork)))
              acc))))
      {:abandoned [] :not-abandoned [] :stuck {} :held live}
          ;; children before their parents
      (sort-by #(- (count (str (:slug %)))) forks)))))

(defn- post-event! [room event]
  ;; A settlement callback can finish after its daemon's plane has stopped.
  (try (peer-bus/post! (bus/relay-target (:bus room)) event)
       (catch Throwable t
         (log/error ::fork-event-failed {:type (:type event) :room (:dvergr/origin event) :error t}))))

(defn- fork-settled!
  "A `:ctx` fork's settlement completed: it leaves the registry and the fork
   topology, is recorded closed, and `event` is posted."
  [fork event]
  (try (rreg/untrack-fork! (:id fork) (:id (fork-handle fork)))
       (catch Throwable t
         (log/warn ::untrack-fork-failed {:room (:id fork) :error (ex-message t)})))
  (when (identical? fork (rreg/lookup (:id fork)))
    (rreg/unregister! (:id fork)))
  ;; settled: nothing reviews its closed state any more
  (systems/forget-world-state! (:ctx fork))
  (mark-closed! fork)
  (post-event! fork event))

(defn- assert-settlement-close-joined! [fork]
  (let [open (:open (get @pending-closes (:incarnation fork)))
        cleanup (:cleanup (settlement/status (fork-handle fork)))]
    (when (or open (#{:pending :failed} cleanup))
      (throw (ex-info "Fork settlement close requires recovery"
                      {:type ::settlement-close-pending :fork/id (:id fork)
                       :open open :cleanup cleanup})))))

(defn- project-parent-ended-run! [fork reason]
  (when-let [{:keys [id room-id incarnation]} (:dvergr/recorded-run @(:meta fork))]
    (let [record (rreg/lookup room-id)
          project! #(agent-run/update-durable-settlement! record id :discarded reason)]
      (when-not (and record (= incarnation (:incarnation record)))
        (throw (ex-info "The Run's original record room is unavailable"
                        {:type ::settlement-record-unavailable :run/id id :room-id room-id
                         :incarnation incarnation})))
      (if (or (and (world-owner? record)
                   (some #(identical? (:ctx record) %) (rest (fork-world-ancestry fork))))
              (identical? record (:record-room (get @pending-closes (:incarnation fork)))))
        ;; The ancestor obligation or a previously admitted receipt retains it.
        (project!)
        (with-settlement-record-use!
          record fork
          (fn []
            ;; A failed write hands custody from this lease to the recovery
            ;; receipt before the lease exits and the record room can close.
            (track-settlement-close! fork :discard record)
            (project!)))))))

(defn- settlement-hooks!
  "What a settled fork owes beyond the layer (`dvergr.system.forks/settled!`):
   on a merge into a durable room the grants of the adopted child-only
   stores are committed (F8); the wallet's remainder returns (B2). The
   discarded child-only stores were deleted by their `:cleanup` (the layer
   runs it before this hook). A fork the layer discarded by itself (its
   parent's world ended, its parent's discard cascaded) records its Run's
   status here; an explicit merge or discard records it with its caller's
   reason (`dvergr.rooms.forks`). The fork row's terminal status is the
   layer's journal."
  [operation fork payload]
  (let [into-fork? (when-let [parent (rreg/lookup (:parent-id fork))]
                     (some? (fork-handle parent)))]
    (forks/settled! operation (:id (fork-handle fork)) payload into-fork?))
  (when (and (= :discard operation) (#{:parent-ended :parent-discarded} (:reason payload)))
    (project-parent-ended-run! fork (:reason payload))))

(defn- fork-discarded!
  "The layer's `:on-discard` of a `:ctx` fork room."
  ([fork published? payload]
   (fork-discarded! fork published? payload nil))
  ([fork published? payload {:keys [record-room mark-pending! after-discard!]}]
   (try
     (when record-room (track-settlement-close! fork :discard record-room))
     (when mark-pending! (mark-pending!))
     (assert-settlement-close-joined! fork)
     (settlement-hooks! :discard fork payload)
     (when (and published?
                (or (identical? fork (rreg/lookup (:id fork)))
                    (not (room-closed? fork))))
       (fork-settled! fork {:type :dvergr/fork-discarded
                            :dvergr/origin (:id fork)
                            :reason (:reason payload)}))
     (when after-discard! (after-discard!))
     (swap! pending-closes dissoc (:incarnation fork))
     (catch Throwable t
       (when published? (track-settlement-close! fork :discard))
       (throw t)))))

;; ---------------------------------------------------------------------------
;; Runtime of a `:ctx` fork room: stop (F5) and restart

;; incarnation -> {key (fn [room])}: how each part of a room's runtime that
;; was started in it (a message projection, a facts watcher, …) is started
;; again after the runtime was stopped and its merge refused
(defonce ^:private runtime-restarts (atom {}))

(defn add-runtime-restart!
  "Register `(f room)` as how the runtime part `key` of `room` starts again
   when the room's runtime is rebuilt (F5's restart after a refused merge):
   every part a room's runtime runs, beyond its participants, listeners and
   bus relay, registers itself when it starts. Dropped with the room's
   incarnation. Host only."
  [room key f]
  (let [inc-id (:incarnation room)
        [old _] (swap-vals! runtime-restarts assoc-in [inc-id key] f)]
    (when-not (contains? old inc-id)
      (room-scope/on-end! (:ctx room) (:scope room) #(swap! runtime-restarts dissoc inc-id))))
  nil)

(defn remove-runtime-restart!
  "Withdraw the runtime part `key` of `room` (it was stopped on purpose)."
  [room key]
  (swap! runtime-restarts update (:incarnation room) dissoc key)
  nil)

(defn- stop-fork-runtime!
  "F5's stop: fence admission, cancel the fork's listeners, participants,
   host operations and admitted Runs, cancel its runtime owner and join all
   of it against one deadline. The world is not released (its state and
   chat context survive). Records what `restart-fork-runtime!` restores; a
   repeated stop (after a stuck one) cancels and joins again. Returns nil,
   or {:status :stuck :open …}."
  [fork operation deadline-ms]
  (let [deadline (+ (System/nanoTime) (* 1000000 (long deadline-ms)))
        remaining #(max 0 (quot (- deadline (System/nanoTime)) 1000000))]
    (when-not (::stopped @(:meta fork))
      (let [participants (vec (keep (fn [[id p]] (when-let [fac (:factory p)] [id fac]))
                                    @(:participants fork)))
            listeners (drain-room-listeners! fork operation)
            work-fence (try (sandbox-work/close-room-work! fork)
                            (catch Throwable error
                              (swap! (:meta fork) assoc ::stopped
                                     {:participants participants :listeners listeners
                                      :work-fence (:fence (ex-data error))})
                              (throw error)))]
        (swap! (:meta fork) assoc ::stopped
               {:participants participants :listeners listeners :work-fence work-fence})))
    (let [admitted (get-in @(:meta fork) [fork-transfer-state-key :admitted-run-ids])
          owner (runtime-owner fork)]
      (doseq [run-id admitted]
        (try (agent-run/cancel-room-run! (:id fork) run-id)
             (catch Throwable t
               (log/warn ::run-cancel-failed {:room (:id fork) :run run-id :error (ex-message t)}))))
      (leave-all! fork)
      (preparation/cancel-room! fork)
      (let [;; the bounded close's own result: a zero-timeout join snapshot
            ;; races its registration on a no-inline thread
            owner-joined? (if owner (room-scope/close! owner (remaining)) true)
            _ (preparation/join-room! fork (remaining))
            live (into #{} (map :run/id) (agent-run/active-runs (:id fork)))
            runs (set/intersection (set admitted) live)
            open (cond-> {}
                   (not owner-joined?) (assoc :world :runtime-running)
                   (seq (preparation/open-leases fork))
                   (assoc :host-operations (mapv #(select-keys % [:id :kind :agent-id])
                                                 (preparation/open-leases fork)))
                   (seq runs) (assoc :runs runs))]
        (if (seq open)
          {:status :stuck :open open}
          (do (seal-room-quiescence! fork operation) nil))))))

(defn- restart-fork-runtime!
  "F5's restart after a refused merge (the world was unsealed): the runtime
   is rebuilt as construction builds it: a new runtime owner, the bus's
   relay resumed, admission reopened, the listeners reinstalled, the
   participants rejoined from their factories, and every other part
   started in the fork (projections, facts watchers, …:
   `add-runtime-restart!`) started again. One-shot work it ran (admitted
   Runs, background asks) was cancelled by the stop and stays ended."
  [fork]
  (let [{:keys [participants listeners work-fence]} (::stopped @(:meta fork))
        w (:ctx fork)
        owner (room-scope/start! w)
        token (get-in @(:meta fork) [fork-transfer-state-key :token])]
    (reset! (:runtime fork) owner)
    (bus/restart-relay! (:bus fork) #(room-scope/spawn! w owner %))
    (when-not (agent-run/recover-room-admission!
               fork
               (fn []
                 (with-room-lock fork
                   (when (and (= token (get-in @(:meta fork) [fork-transfer-state-key :token]))
                              (or (nil? work-fence) (sandbox-work/recover-room-work! fork work-fence)))
                     (swap! (:meta fork) #(dissoc % fork-transfer-state-key ::stopped))
                     true))))
      (throw (ex-info "The fork's lifecycle changed while it was restarted"
                      {:type ::fork-restart-failed :fork/id (:id fork)})))
    (restore-room-listeners! fork listeners)
    (doseq [[_ fac] participants]
      (join fork (fac w)))
    ;; every other part of the runtime started in the fork (its projections,
    ;; facts watchers, …) starts again as it registered
    (doseq [[k f] (get @runtime-restarts (:incarnation fork))]
      (try (f fork)
           (catch Throwable t
             (log/error ::runtime-part-not-restarted "A part of a fork's runtime could not be started again" {:room (:id fork) :part k :error (ex-message t)}))))
    nil))

;; fork id -> the `:ctx` fork whose settlement's close left work open: its
;; host operations or admitted Runs had not exited, so its world was not
;; released (its stores are not cleaned under them). The settlement's
;; decision stands; this is the close's recovery owner
;; (`resume-settlement-closes!`): a later close of the fork's parent, the
;; daemon's stop.
(defonce ^:private pending-closes (atom {}))

(defn- track-settlement-close!
  ([fork operation] (track-settlement-close! fork operation nil))
  ([fork operation record-room]
   (swap! pending-closes update (:incarnation fork)
          #(cond-> (or % {:fork fork :operation operation :lock (Object.)})
             record-room (assoc :record-room record-room)))))

(defn- close-fork-world!
  "Close a `:ctx` fork room's runtime as its settlement's close: fence it
   unless a stop already did, cancel what it runs, join its host operations
   and admitted Runs, and only then release its world and join it, all
   against `deadline-ms`. A host operation or Run still running at the
   deadline keeps the world unreleased: the layer then defers the stores'
   cleanup to the world's completion, which comes only once this close is
   resumed (`resume-settlement-closes!`), so nothing is cleaned under live
   work. It stays registered: its settlement unregisters it. Returns nil, or
   what is still open."
  [fork operation deadline-ms]
  (let [deadline (+ (System/nanoTime) (* 1000000 (long deadline-ms)))
        remaining #(max 0 (quot (- deadline (System/nanoTime)) 1000000))]
    (let [open
          (try
            (when-not (get @(:meta fork) fork-transfer-state-key)
              (begin-room-quiescence! fork operation))
            (let [admitted (set (get-in @(:meta fork) [fork-transfer-state-key :admitted-run-ids]))
                  _ (cancel-room! fork admitted)
                  leases (preparation/join-room! fork (remaining))
                  runs-joined? (join-room-runs! fork admitted remaining)
                  owner-joined? (join-run-world-finish! fork remaining)]
              (or (when (or (seq leases) (not runs-joined?) (not owner-joined?))
                    (cond-> (open-obligations fork admitted false)
                      (not owner-joined?) (assoc :owning-run (:run-id @(:meta fork)))))
                  (join-room! fork admitted deadline)))
            (catch Throwable t
              {:close-error (ex-message t)}))]
      (if open
        (swap! pending-closes update (:incarnation fork)
               #(assoc (or % {:fork fork :operation operation :lock (Object.)}) :open open))
        (swap! pending-closes
               #(if (contains? % (:incarnation fork)) (assoc-in % [(:incarnation fork) :open] nil) %)))
      open)))

(defn- drain-fork-runs! [fork timeout-ms]
  (when-not (room-closed? fork)
    (when-not (get @(:meta fork) fork-transfer-state-key)
      (begin-room-quiescence! fork :discard))
    (let [admitted (set (get-in @(:meta fork) [fork-transfer-state-key :admitted-run-ids]))
          deadline (+ (System/nanoTime) (* 1000000 (long (or timeout-ms default-close-deadline-ms))))
          remaining #(max 0 (quot (- deadline (System/nanoTime)) 1000000))]
      (when (seq admitted)
        (cancel-room! fork admitted)
        (when-not (join-room-runs! fork admitted remaining)
          (open-obligations fork admitted false))))))

(defn- before-fork-store-cleanup! [fork operation]
  ;; The adapter invokes this for explicit and parent-ended settlements,
  ;; including one whose world completed before settlement started.
  (when-not (or (room-closed? fork) (::settlement-runtime-closed? @(:meta fork)))
    (when-let [open (close-fork-world! fork operation default-close-deadline-ms)]
      (throw (ex-info "Fork runtime is still closing" {:open open})))
    (try
      (interpreters/finish-room-cleanup! fork)
      (swap! (:meta fork) assoc ::settlement-runtime-closed? true)
      (catch Throwable t
        (track-settlement-close! fork operation)
        (throw (ex-info "Fork interpreter cleanup is incomplete"
                        {::runtime-open {:interpreter-cleanup (ex-message t)}} t)))))
  nil)

(defn- resume-settlement-close!
  "Retry the outstanding runtime close and layer cleanup of a fork incarnation."
  [incarnation deadline-ms]
  (when-let [{:keys [fork operation lock]} (get @pending-closes incarnation)]
    (locking lock
      (when-let [{:keys [open]} (get @pending-closes incarnation)]
        (let [f (fork-handle fork)]
          (if (= :settling (:status (settlement/status f)))
            {:settling true}
            (or (when open (close-fork-world! fork operation deadline-ms))
                (let [error (try (settlement/retry! f) nil
                                 (catch Exception e (ex-message e)))
                      report (settlement-report fork)]
                  (if (:complete? report)
                    (do (swap! pending-closes dissoc incarnation) nil)
                    {:settlement report :error error})))))))))

(defn resume-settlement-closes!
  "HOST: resume the closes that settlements left open
   (`close-fork-world!`): of forks owned by the parent or Run record Room.
   Pass a Room for its exact incarnation, its id, or nil for every fork,
   each against `deadline-ms`. A close that completes releases the
   fork's world, and the layer then runs the cleanup it deferred. Returns
   `{fork-id open}` of those still open (empty when none)."
  [owner deadline-ms]
  (into {}
        (keep (fn [[incarnation {:keys [fork record-room]}]]
                (when (cond
                        (nil? owner) true
                        (map? owner) (or (identical? owner record-room)
                                         (identical? (:ctx owner) (systems/parent-world (:ctx fork))))
                        :else (or (= owner (:parent-id fork)) (= owner (:id record-room))))
                  (when-let [open (resume-settlement-close! incarnation deadline-ms)]
                    [(:id fork) open]))))
        @pending-closes))

(defn settlement-report
  "What the settlement of `:ctx` fork `fork` acknowledged, from its layer
   record: `:decision` (the record's status: `:open`, `:merged`,
   `:discarded`, `:incomplete`, ...), `:runtime` (`:closed`, or what its
   close left open: `{:open ...}`), `:cleanup` of its stores (`:done`,
   `:pending` until its world completes, `:failed`) and `:hook` (the
   settlement hook: `:completed`, `:failed`, `:pending`). `:complete?` when
   the layer acknowledged settlement and runtime close finished. Outstanding
   direct child obligations appear under `:pending-children`. Nil for a fork
   without a layer record."
  [fork]
  (when-let [f (fork-handle fork)]
    (let [{:keys [status cleanup hook-status close-report last-error hook-error pending-children acknowledged?]} (settlement/status f)
          pending (get @pending-closes (:incarnation fork))
          runtime (cond
                    (:open pending) {:open (:open pending)}
                    (and (= :failed cleanup) (::runtime-open (ex-data last-error)))
                    {:open (::runtime-open (ex-data last-error))}
                    (and close-report (nil? pending) (not (spindel/complete? (:ctx fork))))
                    {:open close-report}
                    (not (spindel/complete? (:ctx fork))) {:open {:world :running}}
                    (and (#{:settling :merged :discarded} status)
                         (not (room-closed? fork))
                         (not (::settlement-runtime-closed? @(:meta fork))))
                    {:open {:interpreter-cleanup :pending}}
                    :else :closed)]
      (cond-> {:decision status
               :runtime runtime
               :cleanup cleanup
               :hook hook-status
               :complete? (and (true? acknowledged?) (= :closed runtime))}
        (seq pending-children) (assoc :pending-children pending-children)
        (= ::settlement-record-unavailable (:type (ex-data hook-error)))
        (assoc :hook-error (ex-data hook-error))))))

(defn- fork-new-entries
  "What a fork's bus logged after the fork point (host data, read before
   its world is released)."
  [fork]
  (let [forked-at (or (:forked-at-len fork) 0)
        fork-log (log fork)]
    (when (> (count fork-log) forked-at) (subvec fork-log forked-at))))

;; ---------------------------------------------------------------------------
;; Construction

(defn- clone-participants!
  "Join `child` with a clone of each of `parent`'s participants that has a
   factory. In a `:ctx` fork (`sci?`) a participant with an SCI working
   context gets its working context projected into the child first
   (`room-context/fork-ctx!`), onto the interpreter forked for it at the
   fork's birth (`ctx-fork-room!`)."
  [parent child sci?]
  (let [working? (when sci? (load/resolve! 'dvergr.agent.room-context/working-context?))
        fork-ctx! (when sci? (load/resolve! 'dvergr.agent.room-context/fork-ctx!))]
    (doseq [[id p] @(:participants parent)]
      (when-let [fac (:factory p)]
        (when (and working? (working? parent id))
          (fork-ctx! parent child id))
        (join child (fac (:ctx child)))))))

(def ^:dynamic *after-fork-copies*
  "Test seam (port step 6d slice 1): called with the parent room between the
   fork's copy item and its world fork, to pin the interim window."
  nil)

(defn- host-call-uninterruptibly
  "`(f)` in a host item of world `w`, waiting for it without giving it up: an
   interrupt during the wait is re-asserted after the item's outcome (the
   item may already be running; its result must not lose its owner). A
   submission that throws otherwise leaves the item unstarted or marks it
   abandoned, so it does nothing."
  [w f]
  (let [p (promise)
        state (java.util.concurrent.atomic.AtomicReference. :pending)
        g (fn []
            (when (.compareAndSet state :pending :running)
              (deliver p (try [:ok (f)] (catch Throwable t [:error t])))))
        interrupted? (volatile! false)]
    (try (spindel/host-call! w g)
         (catch InterruptedException _ (vreset! interrupted? true))
         (catch Throwable t
           (when (.compareAndSet state :pending :abandoned) (throw t))))
    (let [r (loop []
              (let [r (try (deref p) (catch InterruptedException _ (vreset! interrupted? true) ::again))]
                (if (= ::again r) (recur) r)))]
      (when @interrupted? (.interrupt (Thread/currentThread)))
      (if (= :ok (first r)) (second r) (throw (second r))))))

(defn- rollback-fork-construction!
  [{:keys [parent child state published? owner]}]
  (when-not @published?
    (let [child @child
          phase! (fn [phase f]
                   (when-not (contains? (:done @state) phase)
                     (f)
                     (swap! state update :done conj phase)))]
      (phase! :runs #(when child (drain-room-runs! child)))
      (phase! :participants #(when child (leave-all! child)))
      (phase! :preparation #(when child (preparation/drain-room! child)))
      (phase! :owner #(when-let [owner (some-> owner deref)]
                        (close-owner! owner)))
      (phase! :projections
              #(when child
                 ((load/resolve! 'dvergr.agent.room-context/drop-unpublished-room!) parent child)))
      (phase! :registry
              #(when child
                 (when (rreg/lookup (:id child))
                   (throw (ex-info "Constructor rollback refuses a published Room"
                                   {:type ::published-construction :room-id (:id child)})))))))
  nil)

(defn- discard-unpublished-fork! [fork]
  (let [{:keys [status operation cleanup hook-status] :as current} (settlement/status fork)
        result (cond
                 (= :open status) (settlement/settle! fork :discard {})
                 (and (= :incomplete status) (= :discard operation)) (settlement/retry! fork)
                 (and (= :discarded status) (or (= :failed cleanup) (= :failed hook-status)))
                 (settlement/retry! fork)
                 :else current)]
    (when-not (and (= :discarded (:status result)) (= :done (:cleanup result))
                   (not (#{:failed :pending} (:hook-status result))))
      (throw (ex-info "Unpublished fork discard is unconfirmed"
                      {:fork/id (:id fork) :settlement result})))))

(defn- fork-world-ancestry [room]
  (take-while some? (iterate systems/parent-world (:ctx room))))

(defn- assert-no-ancestor-discard! [room]
  ;; Our construction lease is already visible. Either the claim's drain
  ;; sees it, or this check sees the claim before any resource is acquired.
  (doseq [world (fork-world-ancestry room)
          :let [owner (locking world-owners (.get world-owners world))
                f (some-> owner rreg/lookup fork-handle)]
          :when f]
    (let [{:keys [operation status]} (settlement/status f)]
      (when (and (= :discard operation) (#{:settling :discarded :incomplete} status))
        (throw (ex-info "Ancestor discard holds world admission"
                        {:type ::ancestor-discard :room-id (:id room)
                         :ancestor-id owner}))))))

(defn ^:no-doc spawn-run-in!
  "Start the Run's task after its world-finish witness is visible. A
   concurrent discard either sees that witness or prevents the task from
   entering a world it is about to tear down."
  [room f]
  (assert-no-ancestor-discard! room)
  (spawn-in! room f))

(defonce ^:private deferred-store-users (atom {}))

(defn ^:no-doc with-deferred-store-use!
  "Keep an evaluation's fork stores available until its scorer exits.
   Deferred stores can be read after the Run's runtime has closed. Publish
   the same exit witness that evaluation custody waits on before checking
   for a discard claim, so a concurrent discard either sees the witness or
   prevents the scorer from entering."
  [fork exited f]
  (let [incarnation (:incarnation fork)]
    (try
      (when fork
        (with-room-lock fork
          (let [{:keys [settlement-policy settlement-released? settlement-claim]} @(:meta fork)]
            (when-not (and (identical? fork (rreg/lookup (:id fork)))
                           (= :deferred settlement-policy)
                           (not settlement-released?)
                           (nil? settlement-claim)
                           (nil? (get @deferred-store-users incarnation)))
              (throw (ex-info "Deferred fork stores are no longer available to the scorer"
                              {:type ::deferred-store-use-refused :fork/id (:id fork)})))
            (swap! deferred-store-users assoc incarnation exited)))
        (assert-no-ancestor-discard! fork)
        (when-not (= :open (fork-status fork))
          (throw (ex-info "Deferred fork is already settling"
                          {:type ::deferred-store-use-refused :fork/id (:id fork)}))))
      (f)
      (finally
        (deliver exited true)
        (when fork
          (swap! deferred-store-users
                 #(if (identical? exited (get % incarnation)) (dissoc % incarnation) %)))))))

(def ^:dynamic ^:private *discard-claim* nil)

(defn- journal-room-fork! [descriptor]
  ;; :claimed is after the layer checks authority and before its first
  ;; descendant discard. Throwing here returns the claim for a later retry.
  (when (and (= :claimed (:event descriptor)) (= :merge (:operation descriptor)))
    (let [owner (rreg/lookup (get-in descriptor [:meta :room-id]))
          finish (::run-world-finish owner)]
      (when (and finish (= (:fork/id descriptor) (:id (fork-handle owner))) (not (realized? finish)))
        (throw (ex-info "Run still owns the fork workspace; retry after cleanup"
                        {:type ::run-world-busy :fork/id (:id owner) :landed? false})))))
  (when (and (= :claimed (:event descriptor)) (= :discard (:operation descriptor)))
    (when-let [owner (rreg/lookup (get-in descriptor [:meta :room-id]))]
      (when (= (:fork/id descriptor) (:id (fork-handle owner)))
        (assert-not-run-world-user! owner)
        (let [deadline (+ (System/nanoTime) (* 1000000 (long default-close-deadline-ms)))
              remaining #(max 0 (quot (- deadline (System/nanoTime)) 1000000))]
          (doseq [room (rreg/list-rooms)
                  :when (some #(identical? % (:ctx owner)) (fork-world-ancestry room))]
            (preparation/drain-fork-constructions! room)
            ;; The layer's own close cannot join Dvergr HOST leases. During
            ;; this claim new leases refuse under the same Room monitor that
            ;; join-room! uses to inspect the admitted ones.
            (when-not (identical? room owner)
              (preparation/assert-not-host-owner! room)
              (when-let [leases (seq (preparation/join-room! room (remaining)))]
                (throw (ex-info "Discard timed out waiting for descendant HOST access"
                                {:type ::descendant-host-access
                                 :room-id (:id room)
                                 :host-operations (mapv :id leases)}))))
            ;; The layer's default descendant close cannot see Dvergr's
            ;; host finish. Check every owner before any cascading close
            ;; and leave the claim retryable if a Run still needs its stores.
            (when-not (join-run-world-finish! room remaining)
              (throw (ex-info "Discard timed out waiting for a Run to finish using its world"
                              {:type ::run-drain-timeout
                               :room-id (:id room)
                               :run-ids #{(:run-id @(:meta room))}})))
            (when-let [exited (get @deferred-store-users (:incarnation room))]
              (when-not (deref exited (remaining) false)
                (throw (ex-info "Discard timed out waiting for a scorer to exit"
                                {:type ::scorer-drain-timeout :room-id (:id room)})))))))))
  (forks/journal! descriptor)
  (when (and *discard-claim*
             (= :claimed (:event descriptor))
             (= :discard (:operation descriptor))
             (= (:fork/id descriptor) (:fork-id *discard-claim*)))
    ((:claim! *discard-claim*))))

(defn- construct-ctx-fork!
  "A `:ctx` fork of `room` (spec F1, note §3.1):
   1. admission under the parent's lock, released before the child's
      participants start;
   2. the layer fork of the parent's world (`:bases` from `fork-opts`),
      owned by the parent's root scope, journaled (F6a: 5c-2 makes the row
      durable);
   3. nothing for F9: the parent's runtime is fork-local and retired in the
      child at its first gate entry;
   4–6. the fork Room on the child world: a bus of its own whose log starts
      with the parent's, durable to the messages store resolved in the child
      (which branches it);
   7. its own runtime owner, participants cloned from their factories (not
      SCI ones: step 6);
   8. registered with its topology edge, then `:dvergr/fork-created`.
   A failure before publication discards the fork."
  [room {:keys [clone-participants? fork-opts plan birth dvergr/run-world-finish] :or {clone-participants? true}}
   lease {:keys [token forked child owner published?]}]
  (let [short-uuid (subs (str (random-uuid)) 0 8)
        new-slug (str (:slug room) "/fork-" short-uuid)
        new-id (rstore/slug->room-id new-slug)
        ;; port step 6d slice 1. The child's token, minted now: its SCI batch
        ;; (heap copies, share pointers) is registered under it in a host item
        ;; of the parent BEFORE the world fork, and the fork's `:init-state`
        ;; gives the child that token and its boundary from its first slice,
        ;; so inherited code never runs on the parent's heap. Interim until
        ;; the layer's affine plan (slice 2) puts both cuts in one item: parent
        ;; slices between the copy item and the world fork are in the child's
        ;; world state but not in its heap (the heap is behind the world).
        sci-plan (with-room-lock room
                   (ensure-room-work-admitted! room :fork-room)
                   (preparation/assert-quiescent! room true)
                   ((load/resolve! 'dvergr.agent.room-context/fork-plan)
                    room (cond (or (= :empty plan) (map? plan)) plan clone-participants? :copy :else :share-only)))
        _ (host-call-uninterruptibly (:ctx room) #(interpreters/fork-batch! (:ctx room) sci-plan token))
        _ (when *after-fork-copies* (*after-fork-copies* room))
        ;; until the child is stamped and attached, any failure drops the
        ;; batch and, once the world fork exists, discards it: the world fork
        ;; and the parent's log under the room lock, then the stamp (it reads
        ;; the child's state in a host item of the child and throws when the
        ;; child was released meanwhile) and the attach
        [fork parent-log]
        (with-room-lock room
          (ensure-room-work-admitted! room :fork-room)
          (preparation/assert-quiescent! room true)
          (let [fork (settlement/open! room
                                       (cond-> {:inherit! systems/inherit!
                                                :run-world? (uuid? (:dvergr/run-id birth))
                                                :provider-of systems/provider
                                                :metas systems/metas
                                                :meta {:room-id new-id :parent-id (:id room)
                                                       :origin-slug (or (:origin-slug @(:meta room)) (:slug room))}
                                                :journal journal-room-fork!
                                                :before-children (fn [deadline-ms]
                                                                   (when @published?
                                                                     (drain-fork-runs! @child deadline-ms)))
                                                :before-cleanup (fn [{:keys [operation]}]
                                                                  (when @published?
                                                                    (before-fork-store-cleanup! @child operation)))
                                                :on-discard (fn [payload]
                                                              (when-let [r @child] (fork-discarded! r @published? payload)))
                                                :init-state (rctx/birth-init token birth)}
                                         fork-opts (merge (select-keys fork-opts [:bases :review-basis :continuation]))))]
            (vreset! forked fork)
            [fork (log room)]))
        child-world (rctx/stamp-born! (:world fork))]
    (interpreters/attach-batch! token child-world)
    (let [conv-id (conversation-id room)
          origin-slug (or (:origin-slug @(:meta room)) (:slug room))
          ;; A child logs privately. Durable Run and ledger evidence stays on
          ;; the control room. Only an approved merge imports its new messages.
          fork-store nil
          _ (claim-room-world! child-world new-id)
          runtime-owner (room-scope/start! child-world)
          _ (vreset! owner runtime-owner)
          child-bus (bus-with-peer-relay child-world new-id :fork runtime-owner
                                         {:history parent-log :store fork-store :conversation-id conv-id})
          new-room (->Room new-id new-slug
                           (str (:title room) " · fork " short-uuid)
                           (:id room)
                           (atom {})
                           child-bus
                           child-world
                           (count parent-log)
                           fork-store
                           (atom (assoc (dissoc @(:meta room) :dvergr/owned-listeners
                                                preparation/leases-key fork-transfer-state-key
                                                none-claim-key ::stopped :dvergr/recorded-run)
                                        :forked-from (:id room)
                                        ;; the durable room whose grants govern
                                        ;; every fork below it
                                        :origin-slug origin-slug
                                        :conversation-id conv-id))
                           fork
                           (random-uuid)
                           nil
                           (atom runtime-owner) (atom nil))
          ;; Process-local and unique to this child. Publish the handoff with
          ;; the Room, including the interval before its Run is admitted.
          new-room (cond-> new-room run-world-finish (assoc ::run-world-finish run-world-finish))]
      (vreset! child new-room)
      ;; B2: a granted fork's wallet is funded before anything runs in it;
      ;; a refused grant discards the fresh fork (below)
      (when-let [resources (not-empty (:grant fork-opts))]
        (forks/grant! (or (rreg/lookup (rstore/slug->room-id origin-slug))
                          (throw (ex-info "A fork's grant needs its durable room's ledger"
                                          {:type ::no-ledger :origin-slug origin-slug})))
                      (:id fork) (:ctx room) child-world resources))
      (agent-run/initialize-unpublished-room-admission! new-id child-world)
      (when clone-participants?
        (clone-participants! room new-room true))
      (preparation/with-host-current!
        lease #(with-room-lock new-room
                 (interpreters/claim-room-cleanup! child-world)
                 (rreg/register-fork! new-room (:id room) (:id fork))
                 (vreset! published? true)))
      (post-event! new-room
                   {:type :dvergr/fork-created
                    :dvergr/origin new-id
                    :dvergr/parent (:id room)
                    :isolation :ctx
                    :fork/id (:id fork)})
      new-room)))

(defn- ctx-fork-room! [room opts]
  (host/refuse-in-body! "fork-room" {:room-id (:id room)})
  (when (spindel/processing-world)
    (throw (ex-info "A Room fork is constructed off every world's gate" {:type ::gate-held})))
  (preparation/with-fork-construction!
    room
    (fn [lease]
      (assert-no-ancestor-discard! room)
      (let [token (random-uuid)
            acquisition {:parent room :child (volatile! nil) :owner (volatile! nil)
                         :published? (volatile! false) :state (atom {:done #{}})
                         :token token :forked (volatile! nil)}
            rollback! (fn [a]
                        (rollback-fork-construction! a)
                        (when-let [fork @(:forked a)]
                          (discard-unpublished-fork! fork)
                          ;; Publication may have claimed the completion
                          ;; watcher before registration was refused.
                          (interpreters/release-world-entries! (:world fork)))
                        (interpreters/drop-batch! token))]
        (try (construct-ctx-fork! room opts lease acquisition)
             (catch Throwable error
               (when-not @(:published? acquisition)
                 (try (rollback! acquisition)
                      (catch Throwable cleanup-error
                        (preparation/retain-host-cleanup! lease {token acquisition} rollback!)
                        (.addSuppressed error cleanup-error))))
               (throw error)))))))

(defn- fork-room-locked
  "A `:none` fork of `room`: it shares the parent's world. Participants are
   re-created via their `:factory` and joined into the fork's own
   `:participants` map, running under an owner task of the fork's in the
   parent's world (fork-local, like every room runtime) — so mailboxes,
   deferreds and signals remain coherent across the fork boundary. This is
   what makes `simulate-reply` and `imagine-conversation` compose with the
   rest of the algebra: the parent's work can await the fork's `ask`."
  ([room opts] (fork-room-locked room opts nil))
  ([room {:keys [clone-participants?] :or {clone-participants? true}} acquisition]
   (with-room-lock room
     (ensure-room-work-admitted! room :fork-room)
     (preparation/assert-quiescent! room)
     (let [short-uuid (subs (str (random-uuid)) 0 8)
           new-slug   (str (:slug room) "/fork-" short-uuid)
           ;; Use the canonical slug→id encoding so id ↔ slug stay in
           ;; lock-step across the entire system (registry, store,
           ;; peer-bus events).
           new-id     (rstore/slug->room-id new-slug)
           parent-log (log room)
           room*      (volatile! nil)
           owner*     (volatile! nil)
           _ (when acquisition
               (vreset! (:key acquisition) new-id)
               (when-not (:external-owner? acquisition)
                 (vreset! (:lease acquisition)
                          (preparation/retain-room-cleanup!
                           room {new-id acquisition} rollback-fork-construction!))))]
       (try
         (let [child-ctx (:ctx room)
               ;; the fork's owner in its parent's world (D1): closing it
               ;; joins exactly its work
               owner     (room-scope/start! child-ctx)
               _         (vreset! owner* owner)
               _         (when acquisition (vreset! (:owner acquisition) owner))
               ;; The fork's log starts with the parent's (on record, never
               ;; delivered): log-based consumers see a continuous record.
               ;; Forks have their OWN log, so live messages do not leak
               ;; between parent and fork.
               child-bus (bus-with-peer-relay child-ctx new-id :fork owner {:history parent-log})
               new-room  (->Room new-id new-slug
                                 (str (:title room) " · fork " short-uuid)
                                 (:id room)
                                 (atom {})
                                 child-bus
                                 child-ctx
                                 (count parent-log)
                                 nil
                                 ;; a fork's own settlement is not its child's
                                 (atom (assoc (dissoc @(:meta room) :dvergr/owned-listeners
                                                      preparation/leases-key fork-transfer-state-key
                                                      none-claim-key ::stopped)
                                              :forked-from (:id room)
                                              ;; the durable room whose grants
                                              ;; govern every fork below it
                                              :origin-slug (or (:origin-slug @(:meta room))
                                                               (:slug room))
                                              :conversation-id (conversation-id room)))
                                 nil
                                 (random-uuid)
                                 owner
                                 (atom owner) (atom nil))
               ;; The child is not registered or otherwise visible yet.
               _ (vreset! room* new-room)
               _ (when acquisition (vreset! (:child acquisition) new-room))
               _ (agent-run/initialize-unpublished-room-admission! new-id child-ctx)]
           ;; Initialize participants before publishing the Room: an external
           ;; registry reader cannot send work into a partially constructed
           ;; child.
           (when clone-participants?
             (clone-participants! room new-room false))
           ;; Publication and its control event share the child's lifecycle
           ;; monitor.
           (with-room-lock new-room
             (rreg/register! new-room)
             (when acquisition
               ;; The complete receiver now owns the child. Even if the receipt
               ;; transfer reports an error, rollback must not destroy it.
               (reset! (:published? acquisition) true)
               (when-not (:external-owner? acquisition)
                 (preparation/transfer-room-cleanup-entry!
                  @(:lease acquisition) new-id acquisition)))
             ;; observability only: never turns construction into rollback
             (post-event! new-room
                          {:type          :dvergr/fork-created
                           :dvergr/origin new-id
                           :dvergr/parent (:id room)
                           :isolation     :none}))
           new-room)
         (catch Throwable error
           (if acquisition
             ;; The outer HOST wrapper releases the parent monitor before
             ;; joining this exact retained rollback chain.
             (throw error)
             (do
               (when-let [constructed @room*]
                 (try (leave-all! constructed)
                      (catch Throwable cleanup-error
                        (.addSuppressed error cleanup-error)))
                 (try
                   (when-let [drop-room!
                              (load/resolve! 'dvergr.agent.room-context/drop-room!)]
                     (drop-room! new-id))
                   (catch Throwable cleanup-error
                     (.addSuppressed error cleanup-error)))
                 (when (rreg/lookup new-id)
                   (rreg/unregister! new-id)))
               (when-let [owner @owner*]
                 (try (close-owner! owner)
                      (catch Throwable cleanup-error
                        (.addSuppressed error cleanup-error))))
               (throw error)))))))))

(defn fork-room
  "Fork a Room (host only). `:isolation` `:none` (default) or `:ctx` (see
   above); `:clone-participants?` (default true) clones the participants
   that have a factory; `:fork-opts {:bases …}` passes recorded store bases
   to a `:ctx` fork. A failed construction is rolled back: a `:none` fork's
   through the exact cleanup chain it retained in the parent Room, a `:ctx`
   fork's by discarding it."
  ([room] (fork-room room {}))
  ([room opts]
   (cond
     (= :ctx (:isolation opts))
     (ctx-fork-room! room opts)

     (not (get opts :clone-participants? true))
     (fork-room-locked room opts)

     :else
     (let [acquisition {:parent room :child (volatile! nil) :owner (volatile! nil)
                        :key (volatile! nil) :lease (volatile! nil)
                        :published? (atom false) :state (atom {:done #{}})}
           outcome (try {:value (fork-room-locked room opts acquisition)}
                        (catch Throwable error {:error error}))
           cleanup-error (when-let [lease @(:lease acquisition)]
                           (try ((:join! lease) 5000) nil
                                (catch Throwable error error)))]
       (if-let [error (or (:error outcome) cleanup-error)]
         (do (when (and cleanup-error (not (identical? error cleanup-error)))
               (.addSuppressed ^Throwable error cleanup-error))
             (throw error))
         (:value outcome))))))

(declare discard-outcome discard-deferred)

(defn ^:no-doc fork-room-owned!
  "Run-world construction (port step 5d) with its cleanup retained by the
   caller: `retain!` receives an idempotent HOST disposal that discards the
   fork once it was published (a failed construction discards itself)."
  [room opts retain!]
  (let [child* (volatile! nil)
        dispose! (fn []
                   (when-let [child @child*]
                     (when-not (= :discarded (:op (settlement child)))
                       (let [result (if (= :deferred (:settlement-policy @(:meta child)))
                                      (do (discard-deferred child) {:outcome :discarded})
                                      (discard-outcome child))]
                         (when-not (= :discarded (:outcome result))
                           (throw (ex-info "Construction disposal has no discard acknowledgement"
                                           {:outcome result})))))))]
    (retain! dispose!)
    (let [child (fork-room room opts)]
      (vreset! child* child)
      child)))

(def ^:dynamic ^:private *deferred-settlement-authority* nil)

(defn- assert-settlement-released! [fork operation]
  (with-room-lock fork
    (let [meta @(:meta fork)
          live (rreg/lookup (:id fork))]
      (when (and (= :deferred (:settlement-policy meta))
                 (= fork live)
                 (not (:settlement-released? meta))
                 (not= (:id fork) *deferred-settlement-authority*))
        (throw (ex-info "Deferred Run world must be released before settlement"
                        {:type ::settlement-deferred
                         :operation operation
                         :fork/id (:id fork)
                         :run/id (:run-id meta)}))))))

;; ---------------------------------------------------------------------------
;; Transfer and partition (F3; simmis proposals): the adoption API is
;; `dvergr.rooms.forks` (D1) over the layer's `transfer!`/`partition!`.

(defn ^:no-doc adoption-settled!
  "What a settled leaf or transferred record of `fork` owes beyond the layer
   (`dvergr.system.forks/settled!`: grants, wallet), for the adoption API."
  [fork operation payload root-id]
  (let [into-fork? (when-let [parent (rreg/lookup (:parent-id fork))]
                     (some? (fork-handle parent)))]
    (forks/settled! operation root-id payload into-fork?)))

(defn ^:no-doc release-fork-room!
  "An adopted fork whose every record settled leaves the registry and the
   fork topology (`dvergr.rooms.forks/release-adoption!`)."
  [fork]
  (fork-settled! fork {:type :dvergr/fork-released :dvergr/origin (:id fork)}))

;; ---------------------------------------------------------------------------
;; Binding a room's world

(defmacro with-room
  "Evaluate `body` under `spindel/with-world` of the room's world (D2): the
   entry-point binding for host code that creates tasks or positions in it.
   `room` may be a Room (its `:ctx`, its world, is used) or a world.

       (with-room room
         (join room agent)
         (post! room (message :you :agent \"hi\")))

   Room operations take the room explicitly and need no binding; this is for
   blocks that create tasks, computations or positions in the room's
   world."
  [room & body]
  `(let [r# ~room]
     (spindel/with-world (or (:ctx r#) r#)
       ~@body)))

;; ---------------------------------------------------------------------------
;; Settlement

(defn- refusal-message [fork settlement in-progress?]
  (str "Fork " (:id fork) (if in-progress? " is being " " was already ") (name (:op settlement))))

(defn- already-settled-ex [fork settlement in-progress?]
  (ex-info (refusal-message fork settlement in-progress?)
           {:type ::already-settled :fork/id (:id fork)
            :settlement settlement :in-progress? in-progress?}))

(defn- layer-type [e] (:type (ex-data e)))

(defn- held-by
  "The settlement holding or having settled the `:ctx` fork, for a layer
   claim refusal: [settlement in-progress?], or nil."
  [fork e]
  (case (layer-type e)
    ::settlement/settling [(or (settlement-claim fork) {:op :settling}) true]
    ::settlement/settled [(settlement fork) false]
    nil))

(defn- merge-failure
  "A dvergr exception for a layer merge failure `e` of `fork` (P4: callers
   never match the layer's types): a lost claim is `::already-settled`; a
   refusal before any store changed rethrows its cause (the precheck's,
   a guard's, the store's), or `::merge-refused`; a failure after some
   stores landed is `::merge-incomplete`."
  [fork e]
  (if-let [[s in-progress?] (held-by fork e)]
    (already-settled-ex fork s in-progress?)
    (case (layer-type e)
      (::already-settled ::run-world-busy ::merge-recovery-required) e
      (::settlement/not-owner ::settlement/partitioned)
      (ex-info (str "Fork " (:id fork) " was adopted: its owner settles it")
               {:type ::adopted :fork/id (:id fork) :reason (layer-type e)} e)
      ::settlement/refused
      (let [cause (ex-cause e)
            reason (if (= ::settlement/conflicts (layer-type cause)) :parent-moved (:reason (ex-data e)))]
        (if (and cause (not (contains? #{::settlement/conflicts ::settlement/guard-refused ::settlement/precheck-refused}
                                       (layer-type cause))))
          cause
          (ex-info (str "Merge of fork " (:id fork) " refused: " (name reason)
                        (when-let [cs (seq (:conflicts (ex-data e)))]
                          (str " (" (count cs) " conflict(s))")))
                   {:type ::merge-refused :fork/id (:id fork) :landed? false
                    :reason reason :conflicts (:conflicts (ex-data e))}
                   e)))
      ::settlement/incomplete
      (ex-info (str "Merge of fork " (:id fork) " is incomplete: some stores landed; recover it")
               {:type ::merge-incomplete :fork/id (:id fork) :landed? true :done (:done (ex-data e))}
               e)
      (ex-info (str "Merge of fork " (:id fork) " refused: " (ex-message e))
               {:type ::merge-refused :fork/id (:id fork) :landed? false :reason (layer-type e)}
               e))))

(defn- discard-none!
  "Discard a `:none` fork: drain and close its owner, then it leaves the
   registry."
  [fork]
  (if-let [held (claim-none! fork {:op :discarded})]
    {:outcome :lost :settlement held :in-progress? (nil? (settlement fork))}
    (try
      (let [callbacks (drain-room-listeners! fork :discard)
            work-fence-token* (volatile! nil)]
        (try
          (preparation/drain-room! fork)
          (try
            (vreset! work-fence-token* (sandbox-work/close-room-work! fork))
            (catch Throwable error
              (vreset! work-fence-token* (:fence (ex-data error)))
              (throw error)))
          (drain-room-runs! fork)
          (seal-room-quiescence! fork :discard)
          (leave-all! fork)
          (some-> (:scope fork) close-owner!)
          (rreg/unregister! (:id fork))
          (post-event! fork {:type :dvergr/fork-discarded :dvergr/origin (:id fork)})
          (catch Throwable error
            (recover-room-quiescence! fork callbacks @work-fence-token* error))))
      (end-none! fork true)
      {:outcome :discarded}
      (catch Throwable error
        (end-none! fork false)
        (throw error)))))

(defn- discard-ctx!
  "Discard a `:ctx` fork through the layer: its forks first, then the close
   of its runtime (unless closed), the cleanup of its branches, and its
   `:on-discard` (it leaves the registry)."
  [fork {:keys [claim!] :as opts}]
  (let [f (fork-handle fork)]
    (try
      (binding [*discard-claim* (when claim! {:fork-id (:id f) :claim! claim!})]
        (settlement/settle! f :discard {:close #(close-fork-world! fork :discard default-close-deadline-ms)
                                        :deadline-ms default-close-deadline-ms
                                        :on-discard #(fork-discarded! fork true % opts)}))
      (let [report (settlement-report fork)]
        (if (:complete? report)
          (swap! pending-closes dissoc (:incarnation fork))
          (do
            (track-settlement-close! fork :discard (:record-room opts))
            (log/warn ::discard-teardown-incomplete "A fork was discarded, but its teardown is not finished" {:fork (:id fork) :report (dissoc report :complete?)})))
        {:outcome :discarded :settlement report})
      (catch clojure.lang.ExceptionInfo e
        (when (= :incomplete (fork-status fork))
          (track-settlement-close! fork :discard (:record-room opts)))
        (if-let [[s in-progress?] (held-by fork e)]
          {:outcome :lost :settlement s :in-progress? in-progress?}
          (if (#{::settlement/not-owner ::settlement/partitioned} (layer-type e))
            (throw (ex-info (str "Fork " (:id fork) " was adopted: its owner settles it")
                            {:type ::adopted :fork/id (:id fork)} e))
            (throw (if (and (= ::settlement/refused (layer-type e)) (ex-cause e))
                     (ex-cause e) e))))))))

(defn discard
  "Discard a fork: a `:ctx` fork through its layer settlement (its forks,
   its runtime's close, its branched stores deleted), a `:none` fork by
   closing its owner. Either leaves the registry and emits
   `:dvergr/fork-discarded`. Idempotent."
  [fork]
  (discard-outcome fork)
  fork)

(defn- discard-outcome* [fork opts]
  (assert-not-run-world-user! fork)
  (assert-settlement-released! fork :discard)
  (cond
    (fork-handle fork) (discard-ctx! fork opts)

    (rreg/lookup (:id fork)) (discard-none! fork)

    :else
    (let [done (settlement fork)
          held (settlement-claim fork)]
      (cond (= {:op :discarded} done) {:outcome :discarded}
            (or done held) {:outcome :lost :settlement (or done held) :in-progress? (nil? done)}
            :else {:outcome :gone}))))

(defn discard-outcome
  "`discard` `fork`, returning what happened, decided when the attempt
   claimed the fork: {:outcome :discarded :settlement report} (this call or
   an earlier discard settled it; for a `:ctx` fork `report` is
   `settlement-report`: whether its runtime closed, its stores were cleaned
   and its hook ran, `:complete?` when all did), {:outcome :lost :settlement s :in-progress? b} (a merge holds
   or settled it; this call did nothing), or {:outcome :gone} (a `:none`
   fork that left the registry without a recorded settlement).
   For a `:ctx` fork `:claim!` runs only when the layer wins the discard
   claim, before any cleanup. `:after-discard!` runs in the settlement
   hook, including any retry."
  ([fork] (discard-outcome* fork nil))
  ([fork opts] (discard-outcome* fork opts)))

(defn discard-deferred
  "Consume the host-owned discard side of a deferred Run world.

   This is the narrow substrate capability used by evaluation cancellation and
   failed certification. Ordinary `discard`, merge, and transfer remain gated."
  ([fork]
   (discard-deferred fork (constantly true) (constantly nil)))
  ([fork claim!]
   (discard-deferred fork claim! (constantly nil)))
  ([fork claim! abort!]
   (discard-deferred fork claim! abort! nil))
  ([fork claim! abort! opts]
   (assert-not-run-world-user! fork)
   (let [claimed? (volatile! false)]
     (try
       (with-room-lock fork
         (let [meta @(:meta fork)
               live (rreg/lookup (:id fork))]
           (when-not (and (identical? fork live)
                          (= :deferred (:settlement-policy meta))
                          (not (:settlement-released? meta))
                          (nil? (:settlement-claim meta)))
             (throw (ex-info "Deferred discard authority is no longer current"
                             {:type ::stale-deferred-settlement
                              :fork/id (:id fork)
                              :run/id (:run-id meta)})))
           ;; Keep the live fork fenced if the durable preparation commits
           ;; but its caller receives an exception rather than its acknowledgment.
           (swap! (:meta fork) assoc :settlement-claim :discard)
           (vreset! claimed? true)
           (when-not (claim!)
             (throw (ex-info "Deferred discard lost its settlement race"
                             {:type ::deferred-settlement-aborted
                              :fork/id (:id fork)})))))
       (binding [*deferred-settlement-authority* (:id fork)]
         (let [result (discard-outcome fork opts)]
           (when-not (= :discarded (:outcome result))
             (throw (ex-info "Deferred discard did not claim the fork"
                             {:type ::deferred-settlement-aborted :fork/id (:id fork)})))))
       (catch Throwable error
         (if (or (not @claimed?) (#{:incomplete :discarded} (fork-status fork)))
           (throw error)
           (let [abort-error (try (abort!) nil
                                  (catch Throwable abort-error abort-error))]
             (if abort-error
               (swap! (:meta fork) assoc :settlement-claim :discard-recovery)
               (swap! (:meta fork) dissoc :settlement-claim))
             (throw (if abort-error
                      (ex-info "Deferred discard requires durable abort recovery"
                               {:type ::deferred-discard-recovery-required
                                :fork/id (:id fork)
                                :abort-error (ex-message abort-error)}
                               error)
                      error))))))
     fork)))

(defn- merge-none!
  "Merge a `:none` fork: its log after the fork point is appended to the
   parent's (merge-as-history), then its owner closes and it leaves the
   registry."
  [parent fork]
  (when-let [held (claim-none! fork {:op :merged :parent (:id parent)})]
    (throw (already-settled-ex fork held (nil? (settlement fork)))))
  (try
    (let [callbacks (drain-room-listeners! fork :merge)
          work-fence-token* (volatile! nil)]
      (try
        (preparation/drain-room! fork)
        (try
          (vreset! work-fence-token* (sandbox-work/close-room-work! fork))
          (catch Throwable error
            (vreset! work-fence-token* (:fence (ex-data error)))
            (throw error)))
        (drain-room-runs! fork)
        (seal-room-quiescence! fork :merge)
        (when-let [entries (seq (fork-new-entries fork))]
          (bus/append-log! (:bus parent) (vec entries)))
        (try ((load/resolve! 'dvergr.rooms.messages/refresh!) parent)
             (catch Throwable _ nil))
        (leave-all! fork)
        (some-> (:scope fork) close-owner!)
        (rreg/unregister! (:id fork))
        (post-event! fork {:type :dvergr/fork-merged :dvergr/origin (:id fork) :dvergr/parent (:id parent)})
        (catch Throwable error
          (recover-room-quiescence! fork callbacks @work-fence-token* error))))
    (end-none! fork true)
    parent
    (catch Throwable error
      (end-none! fork false)
      (throw error))))

(defn- fork-merged!
  "Acknowledge a committed merge, retaining any failed hook for retry."
  [parent fork payload entries {:keys [record-room mark-pending! after-merge!]}]
  (try
    (when record-room (track-settlement-close! fork :merge record-room))
    (when mark-pending! (mark-pending!))
    (assert-settlement-close-joined! fork)
    (when (and (nil? (:store fork)) (seq entries) (not (::merge-log-joined? @(:meta fork))))
      ;; Preserve a partial append if an attempt threw before finishing.
      (let [on-log (into #{} (keep :id) (log parent))]
        (bus/append-log! (:bus parent) (remove #(contains? on-log (:id %)) entries))
        (swap! (:meta fork) assoc ::merge-log-joined? true)))
    (try ((load/resolve! 'dvergr.rooms.messages/refresh!) parent)
         (catch Throwable _ nil))
    (settlement-hooks! :merge fork payload)
    (when (or (identical? fork (rreg/lookup (:id fork))) (not (room-closed? fork)))
      (fork-settled! fork {:type :dvergr/fork-merged
                           :dvergr/origin (:id fork)
                           :dvergr/parent (:id parent)}))
    (when after-merge! (after-merge!))
    (catch Throwable t
      (track-settlement-close! fork :merge)
      (throw t))))

(defn- merge-ctx!
  [parent fork {:keys [force? precheck guard workspace-lock deadline-ms] :as opts}]
  (when (:store fork)
    (throw (ex-info "Private workspaces cannot settle a control store"
                    {:type :dvergr.room.evidence/evidence-in-settlement})))
  (let [f (fork-handle fork)
        d (or deadline-ms default-close-deadline-ms)
        origin-slug (or (:origin-slug @(:meta fork)) (:slug parent))
        entries (volatile! nil)
        run (fn []
              (settlement/settle!
               f :merge
               {:stop #(when-not (room-closed? fork) (stop-fork-runtime! fork :merge d))
                :restart #(when (and (::stopped @(:meta fork))
                                     (not (spindel/released? (:ctx fork))))
                            (restart-fork-runtime! fork))
                ;; on the stopped fork: the caller's (the workspace commit, a
                ;; pinned review state), then the grants of the durable room
                ;; the fork descends from against the fork's changes
                :precheck (fn [_]
                            (when precheck (precheck))
                            (geschichte/assert-publication-basis! f :head)
                            (srooms/assert-merge-permitted! origin-slug f)
                            (vreset! entries (fork-new-entries fork)))
                :history (fn []
                           (when (and (:store parent) (:host f) (not (:authorize (:host f))))
                             (history/capture parent (:id f) @entries)))
                :history-receipt forks/history-receipt
                ;; F8: rechecked at the substrate frontier, before each
                ;; store's durable merge
                :guard (fn [sid meta]
                         (when guard (guard sid meta))
                         (srooms/assert-system-merge-permitted! origin-slug f sid)
                         (geschichte/assert-publication-basis! f sid :head)
                         true)
                :force? (boolean force?)
                :deadline-ms d
                :close #(close-fork-world! fork :merge d)
                :on-merge #(fork-merged! parent fork % @entries opts)}))]
    (try
      (let [report (settlement-report fork)]
        (cond
          (and (= :merged (:decision report)) (not (:complete? report)))
          (do (track-settlement-close! fork :merge)
              (resume-settlement-close! (:incarnation fork) d))

          (= :merged (:decision report))
          (throw (already-settled-ex fork (settlement fork) false))

          workspace-lock (locking workspace-lock (run))
          :else (run)))
      (let [report (settlement-report fork)]
        (when-not (:complete? report)
          (track-settlement-close! fork :merge)
          (throw (ex-info "Merge committed; teardown requires recovery"
                          {:type ::merge-recovery-required :fork/id (:id fork)
                           :landed? true :settlement report}))))
      (swap! pending-closes dissoc (:incarnation fork))
      parent
      (catch clojure.lang.ExceptionInfo e
        (when (= ::settlement/incomplete (layer-type e))
          (track-settlement-close! fork :merge))
        (let [ex (merge-failure fork e)]
          (when-not (#{::already-settled ::run-world-busy} (:type (ex-data ex)))
            (if (and (= ::merge-refused (:type (ex-data ex))) (= :parent-moved (:reason (ex-data ex))))
              (log/info :dvergr/parent-moved "The parent changed before publication" {:fork (:id fork) :parent (:id parent)})
              (log/error :dvergr/merge-failed "merge-room: the fork's settlement failed" {:fork (:id fork) :parent (:id parent) :error (ex-message ex)}))
            (post-event! fork
                         {:type :dvergr/merge-failed :dvergr/origin (:id fork)
                          :dvergr/parent (:id parent) :error (ex-message ex)}))
          (throw ex))))))

(defn merge-room
  "Merge `fork` into `parent`, its immediate parent (F4). Returns `parent`.

   A `:none` fork's log after the fork point is appended to the parent's.

   A `:ctx` fork settles through its layer record (F5): the fork is
   stopped without releasing it (admission fenced, its runtime owner, host
   operations and admitted Runs cancelled and joined), the precheck runs on
   the stopped fork (first every branched Datahike store's merge base,
   compare the exact reviewed entries, including on a forced merge, then `:precheck`,
   a thunk: e.g. the workspace commit and a pinned review state; then the
   grants of the durable room it descends from), each branched or child-only store merges in plan order (repo,
   book, datahike stores) after its guard (`:guard`, `(fn [sid meta])`,
   then the current grants: F8's recheck at the substrate frontier), and
   the fork's world is closed. A refusal before any store changed restarts
   the fork's runtime (it stays open and live); one after a store landed
   leaves it `:incomplete` (`::merge-incomplete`). A committed merge whose
   teardown still needs work throws `::merge-recovery-required` with a
   settlement report. Retrying resumes the same teardown. A changed parent
   requires a fresh review, including when `:force?` was supplied. `:workspace-lock` is held through the whole
   settlement (the parent workspace's). A conflict refuses
   (`::merge-refused`, with `:conflicts`).

   A Run still using its fork refuses an external merge with `::run-world-busy`
   before sealing or publishing, including for a forced merge. Retry after cleanup.

   Two settlements of one fork: the one that claims it settles it; the other
   is refused (`::already-settled`, `:in-progress?`)."
  ([parent fork] (merge-room parent fork {}))
  ([parent fork {:keys [merge-opts] :as opts}]
   (assert-settlement-released! fork :merge)
   ;; a fork merges into its own parent only
   (when-let [origin (some-> fork :meta deref :forked-from)]
     (when (not= origin (:id parent))
       (throw (ex-info (str "Fork " (:id fork) " was forked from " origin
                            ", not " (:id parent) "; it merges into its own parent only")
                       {:type ::not-the-parent :fork/id (:id fork)
                        :forked-from origin :parent (:id parent)}))))
   (if-let [handle (fork-handle fork)]
     (do
       (when-not (and (identical? (:ctx parent) (:parent-world handle))
                      (= (:incarnation parent) (get-in handle [:parent :incarnation])))
         (throw (ex-info "The fork belongs to a different parent incarnation"
                         {:type ::not-the-parent :fork/id (:id fork)})))
       (merge-ctx! parent fork (cond-> opts (:force merge-opts) (assoc :force? true))))
     (merge-none! parent fork))))

;; ============================================================================
;; PR-style merge review
;; ============================================================================

(defn reconcile-merge!
  "Confirm an interrupted root publication on its original fork. The
   callback must prove separate business and wallet settlement from the
   journal record and per-store observations. Never replays publication."
  [fork confirm!]
  (let [handle (fork-handle fork)]
    (when-not handle
      (throw (ex-info "A retained room fork is required" {:type ::not-a-fork})))
    (settlement/reconcile-merge! handle nil confirm!)
    (let [report (settlement-report fork)]
      (if (:complete? report)
        (swap! pending-closes dissoc (:incarnation fork))
        (track-settlement-close! fork :merge))
      report)))

(defn propose-merge!
  "Agent-side: signal that the fork-room's work is ready for the
   manager's review. Posts two things:

   1. A chat message on the fork's bus with `:dvergr/proposal`
      metadata carrying a diff summary (commits + changed files +
      `git diff --stat`). Participants subscribed to the fork can
      ask follow-up questions in the usual way.

   2. A `:dvergr/merge-proposed` event on the peer-bus so dashboards
      and oversight agents see the proposal without joining the
      fork's bus.

   Options:
     :from     participant id posting the proposal (default: :worker)
     :note     human-readable rationale to attach to the message
               (default: empty)

   Returns the proposal payload."
  [fork & {:keys [from note] :or {from :worker note ""}}]
  (let [diff      (when (fork-handle fork)
                    (geschichte/diff-since-fork (:ctx fork)))
        proposal  (cond-> {:fork-id (:id fork)
                           :note    note}
                    diff (assoc :diff diff))
        msg       {:type            :proposal/merge
                   :from            from
                   :body            (str "Ready for review."
                                         (when (seq note) (str " " note)))
                   :dvergr/proposal proposal}]
    (post! fork msg)
    (peer-bus/post! (bus/relay-target (:bus fork))
                    {:type          :dvergr/merge-proposed
                     :dvergr/origin (:id fork)
                     :proposal      proposal})
    proposal))

(defn pending-proposals
  "Scan a room's log for `:dvergr/proposal`-tagged messages that
   haven't been followed by a merge or discard. Useful for a
   pending-review badge and for agents that want to enumerate open
   review threads.

   Returns a vector of proposal payloads in log order."
  [room]
  (->> (log room)
       (keep :dvergr/proposal)
       vec))

;; ============================================================================
;; Patterns — decomposing to the algebra
;; ============================================================================

(defn iterative-refinement
  "Producer drafts; critic reviews; loop until `accept?` fires on a critique
   or max-iter rounds elapse.

   Returns Spin yielding
     {:result :accepted     :iterations n :draft m :review m} or
     {:result ::max-iter    :iterations n :last m}"
  [room producer-id critic-id initial-msg
   {:keys [accept? max-iter] :or {max-iter 5}}]
  (spindel/spin
   (loop [i 0
          current initial-msg]
     (if (>= i max-iter)
       {:result ::max-iter :iterations i :last current}
       (let [draft  (spindel/await (ask room producer-id current))
             review (spindel/await (ask room critic-id
                                        {:content (:content draft)}))]
         (if (accept? review)
           {:result :accepted :iterations i :draft draft :review review}
           (recur (inc i)
                  {:content (str "Refine. Last: " (:content draft)
                                 " | Feedback: " (:content review))})))))))

(defn debate
  "Round-robin between targets for N rounds. Each round, all targets reply
   to the concatenated previous-round content. Returns Spin yielding a
   vector of round-vectors of replies."
  [room targets
   {:keys [rounds initial-content] :or {rounds 2 initial-content ""}}]
  (spindel/spin
   (loop [round   0
          content initial-content
          history []]
     (if (>= round rounds)
       history
       (let [replies (spindel/await (fan-out room targets {:content content}))
             next-content (str/join " | " (map :content replies))]
         (recur (inc round) next-content (conj history replies)))))))

(defn moderate
  "Moderator-driven turn-taking. `pick-fn :: history → next-speaker-id | nil`.
   Returns nil to stop. Each picked speaker replies to the last message
   in history. Returns Spin yielding history."
  [room initial-msg
   {:keys [pick-fn max-rounds] :or {max-rounds 10}}]
  (spindel/spin
   (loop [round 0
          history [initial-msg]]
     (if (>= round max-rounds)
       history
       (if-let [next-id (pick-fn history)]
         (let [reply (spindel/await (ask room next-id
                                         {:content (:content (peek history))}))]
           (recur (inc round) (conj history reply)))
         history)))))

(defn align-on
  "Habermas-Machine pattern (§8.3). Mediator drafts a statement; all
   participants critique; mediator re-drafts incorporating critiques. Loop
   until every critique satisfies `accept?` (consensus) or max-rounds.

   accept? :: Message → bool      (a critique counts as accepting)
   Returns Spin yielding
     {:result :converged   :draft str :rounds n :final-critiques [Message]} or
     {:result ::max-rounds :draft str :rounds n}"
  [room mediator-id participants topic
   {:keys [accept? max-rounds] :or {max-rounds 5}}]
  (spindel/spin
   (loop [round 0
          draft topic]
     (if (>= round max-rounds)
       {:result ::max-rounds :draft draft :rounds round}
       (let [critiques   (spindel/await (fan-out room participants
                                                 {:content draft}))
             all-accept? (every? accept? critiques)]
         (if all-accept?
           {:result :converged :draft draft :rounds round
            :final-critiques critiques}
           (let [feedback (str/join "\n"
                                    (map #(str "- " (name (:from %))
                                               ": " (:content %))
                                         critiques))
                 refined  (spindel/await
                           (ask room mediator-id
                                {:content (str "Draft: " draft
                                               "\nCritiques:\n" feedback)}))]
             (recur (inc round) (:content refined)))))))))

;; ============================================================================
;; Theory of Mind — fork + ask + discard
;; ============================================================================

(defn- speculative-extent [room f]
  ;; A computation of `(f fork)`: the fork's construction (participant
  ;; cloning) and `f`'s host waits block, so they are host work of the
  ;; computation's run (the offload effect, K4). Cancelling it (a lost race,
  ;; withdrawn demand) interrupts the work, whose `finally` discards the fork.
  (spindel/spin
   (host/blocking
    (let [fork (fork-room room)]
      (try (spindel/with-world (:ctx fork) (f fork))
           (finally
             (let [result (discard-outcome fork)]
               (when-not (= :discarded (:outcome result))
                 (throw (ex-info "Speculative fork discard was not acknowledged"
                                 {:type ::speculative-discard-unconfirmed
                                  :room-id (:id fork) :settlement result}))))))))))

(defn simulate-reply
  "Fork the room, ask `other-id` a hypothetical message, capture their reply,
   discard the fork. The hypothetical messages stay out of the parent
   transcript. This uses a :none fork, so the execution context is shared.
   Model calls and external effects can still occur. Callers can share
   the computation. See doc/programming-model.md.
   A failed discard keeps the child registered for explicit retry. Use an
   experiment to record a durable evaluation."
  [room other-id hypothetical-msg]
  (speculative-extent
   room
   (fn [fork]
     ;; A host wait on a host worker, never inside a body. Interrupting the
     ;; worker withdraws the wait, which cancels the ask.
     (spindel/value (ask fork other-id hypothetical-msg)))))

(defn imagine-conversation
  "Fork, run a workflow function (Room → handle) in the fork, capture the
   imagined log, discard. Returns a shared computation of
   {:outcome any :imagined-log [Message]}. A failed discard keeps the child
   registered for explicit retry."
  [room workflow-fn]
  (speculative-extent
   room
   (fn [fork]
     {:outcome (spindel/value (workflow-fn fork)) :imagined-log (log fork)})))
