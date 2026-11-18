(ns dvergr.discourse
  "Multi-agent linguistic FRP for dvergr — continuous-time participants
   exchanging messages in forkable rooms.

   Eleven primitives:

   Substrate (records + delivery):
     room, participant, scripted, echo, join, leave, post!, post-batch!

   Algebra (combinators returning Spins):
     ask, fan-out, race, quorum, pipeline

   Fork (canonical Spindel authority, optionally partitioned into a tree):
     fork-room, merge-room, discard, transfer-fork!, partition-transferred-fork!

   Patterns (decomposing to the algebra):
     iterative-refinement, debate, moderate, align-on

   Theory of mind (fork + ask + discard):
     simulate-reply, imagine-conversation

   Reply obligations (how a handler that owns a lifecycle, e.g. an LLM turn's
   Run, learns how its turn ended, through wrappers it does not know):
     reply-obligation!, carry-obligation, withhold-reply!, release-obligation!

   Inference (orthogonal — Open Q #11): use spindel's inference primitives
   (`choose`, `observe`, `sample`) inside any participant or room-evolution
   spin; select an inference kernel via `kernel-infer` from
   `org.replikativ.foerster.core`. No discourse-specific
   inference primitive is needed."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [org.replikativ.spindel.engine.core :as ec]
            [org.replikativ.spindel.engine.impl.delayed :as delayed]
            [org.replikativ.spindel.v2.core :as v2]
            [org.replikativ.spindel.v2.combinators :as vc]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [org.replikativ.spindel.yggdrasil.construction :as construction]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.host :as host]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.runtime.peer-bus :as peer-bus]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.runtime.room-scope :as room-scope]
            [dvergr.agent.run :as agent-run]
            [dvergr.sandbox.work :as sandbox-work]
            [dvergr.room.store :as rstore]
            [dvergr.room.store.datahike :as store-dh]
            [dvergr.room.registry :as rreg]
            [dvergr.system.rooms :as srooms]
            [taoensso.telemere :as tel]))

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
  ;; on-message :: (fn [participant envelope] -> v2 handle of ReplySpec | nil)
  ;;   a computation (`v2/spin`) or task (`v2/task`), awaited by the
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
  ;; ctx           : the room's v2 world (dvergr.runtime.ctx/world)
  ;; forked-at-len : index into bus's log at fork time (nil/0 for root rooms)
  ;; store         : nil or PRoomStore for durability. When non-nil, the
  ;;                 bus persists every message-shaped event inside
  ;;                 post! — durability BEFORE visibility (the bus's
  ;;                 :durable-append! hook, wired in make-room).
  ;; meta          : atom of arbitrary metadata (:telegram-chat-id,
  ;;                 :type :internal | :telegram-mirror, etc.)
  ;; fork-handle   : nil or atom containing the process-local canonical
  ;;                 spindel.yggdrasil/ForkHandle for an isolated fork. Durable
  ;;                 identity is exposed through fork-descriptor; the live
  ;;                 settlement capability is deliberately never persisted.
  ;; scope         : who owns what the room runs (`dvergr.runtime.room-scope`):
  ;;                 nil — the root scope of the room's own world (closed by
  ;;                 releasing the world); an Owner — a `:none` fork's room
  ;;                 task in its parent's world
           [id slug title parent-id participants bus ctx forked-at-len store meta fork-handle
            incarnation scope])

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

;; A v2 handle implements IDeref, so the default record printer would wait on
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

(defn- route-and-log!
  "Admit msg to the room's bus (group commit). Once committed it is on the
   room's log, where every matching :to / :type view reads it.

   `Message` records carry no :type — they default to :user/message so
   capability subscriptions on `[:type :user/message]` route them. Plain
   maps pass through unchanged so callers can tag freely."
  [room msg]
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
                                  store (conversation-id room) parent-id)))]
                  (if root
                    (assoc msg :thread-root-id root)
                    msg))
                (assoc msg :thread-root-id (:id msg)))
              msg)
        msg' (if (and (instance? Message msg) (nil? (:type msg)))
               (assoc msg :type :user/message)
               msg)]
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

(defn post!
  "Route a Message into the room. Safe to call from any thread. Returns once
   the message is durable (for a Room with a store) and published.

   The Room's lock covers only admission (the fence check and the place in
   the Room's order); the durable write happens outside it, so concurrent
   posts share one commit (group commit, `bus/post!`). Every other holder of
   the Room's lock first waits for the admitted posts (`with-room-lock`), so
   it still sees no post in flight."
  [room msg]
  (when (v2/active-run)
    (throw (ex-info "post! blocks: inside a body use dvergr.discourse/post"
                    {:type ::post-in-body :room (:id room)})))
  (let [[msg' done] (locking (:meta room)
                      (ensure-room-work-admitted! room :post msg)
                      (route-and-log! room msg))]
    (bus/await-post! (:bus room) done)
    msg'))

(defmacro post
  "`post!` from a v2 body (a task or computation): the post blocks (the Room's
   lock, the store write, group commit), so it runs off the world through
   `v2/blocking`. Must be lexical inside the body. Returns the posted
   message."
  [room msg]
  `(host/blocking (post! ~room ~msg)))

(defn room-target
  "The canonical addressing target for user input into `room`, derived from
   its participants: the single agent participant (reserved `:_…` ids dropped)
   when there is exactly one, else `nil` (broadcast — a multi-agent room, or
   none).

   This is the ONE addressing rule every frontend (TUI, web, REPL, medium
   adapters) routes through, so a room behaves identically regardless of how it
   was entered. A DM — or a fork of one — has a single agent and addresses it
   (`[:to <agent>]`); a group room broadcasts (`[:to nil]`). Deriving the target
   from the room (not from UI state) is what prevents the echo-loop class where
   broadcast input feeds an agent that is also subscribed to `[:to nil]`."
  [room]
  (let [agents (->> (some-> room :participants deref keys)
                    (remove #(str/starts-with? (name %) "_")))]
    (when (= 1 (count agents)) (first agents))))

(defn post-batch!
  "Route msgs into the room in order, through the room's admission as
   `post!` (M10): the fence, the thread root, the `:type` stamp, durability
   and the append. Admitted together under the Room's lock, so they share a
   group commit. Returns the posted messages."
  [room msgs]
  (when (v2/active-run)
    (throw (ex-info "post-batch! blocks: inside a body use dvergr.discourse/post"
                    {:type ::post-in-body :room (:id room)})))
  (let [routed (locking (:meta room)
                 (ensure-room-work-admitted! room :post-batch)
                 ;; one by one: a message replying to an earlier one of the
                 ;; batch finds it admitted and takes its thread root
                 (mapv #(route-and-log! room %) msgs))
        ;; every message is seen through before the first error is thrown,
        ;; so none is left admitted with no one to commit it
        errors (vec (keep (fn [[_ done]] (try (bus/await-post! (:bus room) done) nil (catch Throwable t t)))
                          routed))]
    (when-let [e (first errors)] (throw e))
    (mapv first routed)))

(defn log
  "Return the room's full message log (vector). Mirrors `bus/log`. Host
   only."
  [room]
  (bus/log (:bus room)))

;; ============================================================================
;; Construction
;; ============================================================================

(defn spawn-in!
  "Run `f` — a function that creates a task (`v2/task`) and returns its
   handle — in `room`'s scope (`dvergr.runtime.room-scope`): everything a
   room runs is started through here, so closing the room joins it. Host
   only."
  [room f]
  (room-scope/spawn! (:ctx room) (:scope room) f))

(defn- bus-with-peer-relay
  "Build a bus that mirrors every message to the daemon-wide peer-bus
   (when one is registered). Falls back to a plain bus if not — keeps
   tests / library use happy without daemon bootstrap. `:history` is the
   log a `:none` fork starts with (its parent's, at the fork point).
   `owner` is the room's scope (nil: the world's root scope)."
  [ctx room-id scope owner & [{:keys [durable-append! durable-append-batch! history]}]]
  (let [peer (peer-bus/current)]
    (bus/create-bus
     (cond-> {:ctx ctx :spawn #(room-scope/spawn! ctx owner %)}
       durable-append! (assoc :durable-append! durable-append!)
       durable-append-batch! (assoc :durable-append-batch! durable-append-batch!)
       (seq history) (assoc :history history)
       peer (assoc :relay-to  peer
                   :relay-tag {:dvergr/origin room-id
                               :dvergr/scope  scope})))))

(defn make-room
  "Create a Room from an opts map. The unified Room constructor.

   Opts:
     :id        — keyword identity (required)
     :slug      — string slug (default: (name id))
     :title     — display title (default: slug)
     :parent-id — parent room id keyword (default: nil)
     :ctx       — the room's world (required): a v2 world from
                  `dvergr.runtime.ctx/world`, or a fork of one
     :store     — optional PRoomStore for durability. When provided,
                  every Message posted on the room's bus is appended
                  to the store inside `post!`; consumers reading via
                  `room/messages` get the persisted log instead of
                  the in-memory bus log.
     :meta      — arbitrary metadata map (telegram-chat-id, room
                  type, etc.). Stored on the Room and persisted to
                  the store on creation."
  [{:keys [id slug title parent-id ctx store meta]}]
  (assert id ":id is required")
  (assert ctx ":ctx (the room's world) is required")
  (let [slug  (or slug (name id))
        title (or title slug)
        ;; Durability-first (durable-cursor bus): the bus persists each
        ;; message-shaped event into the store INSIDE post!, before the
        ;; message becomes visible anywhere. A store failure fails the
        ;; post loudly — the inverse of the old persistence LISTENER,
        ;; which observed the ephemeral pipeline downstream and could
        ;; silently lose durability (or, if the pipeline lost the
        ;; message, lose it entirely). The conversation id is resolved
        ;; from :meta here (a fork persists under its chain root — same
        ;; rule as `conversation-id`, computed pre-construction).
        conv-id (or (:conversation-id meta) id)
        durable-append! (when store
                          (fn [msg]
                            (when (rstore/message-shape? msg)
                              (rstore/-store-message! store conv-id msg))))
        ;; several posts in one write; messages that are not message-shaped
        ;; take no durable write, as above
        durable-append-batch! (when store
                                (fn [msgs]
                                  ;; statuses by position: a repeated id is :inserted
                                  ;; once and :duplicate after
                                  (let [shaped (filterv rstore/message-shape? msgs)
                                        statuses (rstore/store-messages! store conv-id shaped)]
                                    (first (reduce (fn [[out [s & more :as ss]] m]
                                                     (if (rstore/message-shape? m)
                                                       [(conj out s) more]
                                                       [(conj out nil) ss]))
                                                   [[] statuses] msgs)))))
        b     (bus-with-peer-relay ctx id :room nil
                                   (when durable-append!
                                     {:durable-append! durable-append!
                                      :durable-append-batch! durable-append-batch!}))
        room  (->Room id slug title parent-id (atom {}) b ctx 0 store
                      (atom (or meta {})) nil (random-uuid) nil)]
    (agent-run/open-room-admission! id ctx)
    ;; Persist metadata on creation so the store has it for re-hydration.
    (when store
      (rstore/-store-room! store id (cond-> {:id id :slug slug :title title}
                                      parent-id (assoc :parent-id parent-id)
                                      (seq meta) (assoc :meta meta))))
    ;; Auto-register so every Room is discoverable via the registry.
    (rreg/register! room)
    room))

(defn room
  "Backwards-compatible Room constructor. Prefer `make-room` for new
   callers. `w` is the room's world. The room has no store, no parent-id,
   and an empty meta — purely ephemeral."
  [id w]
  (make-room {:id id :ctx w}))

(defn participant
  "Construct a Participant.

   :id          — keyword identifier (unique per room)
   :on-message  — (fn [p envelope] -> v2 handle of ReplySpec | nil): a
                  `v2/spin` or `v2/task` whose value is the reply.
                  envelope is a Message; ReplySpec is {:to id :content str} or
                  nil for no reply. Scheduled work arrives as a Message too
                  (posted by `dvergr.scheduler`) — there is no special driver
                  envelope. The handler runs in the room's world, inside the
                  participant's task; a blocking call in it goes through
                  `v2/blocking` (a post through `post`).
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
                     (v2/task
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
                   (v2/task
                    {:to (:from msg) :content (str "echo: " (:content msg))}))
     :factory (fn [new-ctx] (echo id new-ctx))})))

;; ============================================================================
;; Participant lifecycle in a room
;; ============================================================================

(def ^:private obligation-key ::reply-obligation)

(defn- run-callback! [p id f & args]
  (try (apply f args)
       (catch Throwable t
         (tel/log! {:level :error :id id
                    :data {:participant (:id p) :error (.getMessage t)}}
                   "reply obligation callback failed"))))

(defn- drop-obligation! [p callbacks reason error]
  (when-let [on-dropped (:on-dropped callbacks)]
    (run-callback! p ::reply-dropped-callback-error on-dropped reason error)))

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
    (when-let [obligations (:obligations p)]
      (let [[before _] (swap-vals! obligations
                                   (fn [state]
                                     (if (:closed? state)
                                       state
                                       (assoc-in state [:pending token] callbacks))))]
        ;; Registered after the participant left: nothing will settle it
        ;; later, so it is settled now.
        (when (:closed? before)
          (drop-obligation! p callbacks :abandoned nil))))
    token))

(defn carry-obligation
  "Mark `reply-spec` as the reply that settles obligation `token`. The token is
   control data and never enters the Message."
  [reply-spec token]
  (assoc reply-spec obligation-key token))

(defn- claim-obligation!
  "Remove obligation `token` from `p` and return its callbacks, or nil when it
   was settled before."
  [p token]
  (when-let [obligations (when token (:obligations p))]
    (let [[before _] (swap-vals! obligations update :pending dissoc token)]
      (get-in before [:pending token]))))

(defn release-obligation!
  "Take obligation `token` back from `p`: true when the caller now settles the
   lifecycle itself, false when the participant settled it already (it left)."
  [p token]
  (boolean (claim-obligation! p token)))

(defn withhold-reply!
  "Settle the obligation `reply-spec` carries as dropped for `reason`. A wrapper
   that decides not to emit a reply calls this, so its reason reaches the
   lifecycle owner; a wrapper that omits it is still settled, as `:withheld`."
  [p reply-spec reason]
  (when-let [callbacks (claim-obligation! p (get reply-spec obligation-key))]
    (drop-obligation! p callbacks reason nil))
  nil)

(defn- settle-obligations!
  "Settle every obligation `p` still holds as dropped for `reason`. With
   `close?` (the participant leaves) obligations registered later are settled
   as `:abandoned` when they are registered."
  ([p reason error] (settle-obligations! p reason error false))
  ([p reason error close?]
   (when-let [obligations (:obligations p)]
     (let [[before _] (swap-vals! obligations
                                  (fn [state]
                                    (cond-> (assoc state :pending {})
                                      close? (assoc :closed? true))))]
       (doseq [callbacks (vals (:pending before))]
         (drop-obligation! p callbacks reason error))))
   nil))

(defn spin-cancellation?
  "True when `t` is (or is caused by) the engine stopping a run: a task
   cancelled by its owner (K1: a participant that left, a cancelled Run, a
   closing room) or work refused because its world was released."
  [t]
  (loop [error t]
    (when error
      (or (v2/cancelled? error)
          (:spindel/released (ex-data error))
          (recur (ex-cause error))))))

(defn- emit-reply!
  "Route a reply-spec from `p` into `room`, preserving the triggering Message's
   immediate-parent and thread-root identities. Non-message events start a new
   thread if they produce conversational output."
  [room p reply-spec parent-message]
  (when reply-spec
    (let [callbacks (claim-obligation! p (get reply-spec obligation-key))
          emitted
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
      emitted)))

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

(defn release-mark!
  "Clear the mark of `msg` (a reader that handles a deferred message itself
   consumes or re-defers it instead)."
  [p msg]
  (when-let [id (:id msg)]
    (swap! (:arbitration p) dissoc id))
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
    (try (v2/cancel-task! h)
         (catch Throwable t
           (tel/log! {:level :warn :id ::cancel-failed :data {:error (ex-message t)}}))))
  nil)

(defn- participant-task
  "The participant's task in the room's world: read the inbox, run on-message,
   emit the reply.

   The inbox is one view of the room log filtered by the union of the
   participant's topics, so every message is delivered to it at most once,
   in log order. A handler that read ahead (`consume!`, `defer!`) leaves
   marks that apply here.

   Exceptions inside on-message are caught and logged so a single bad
   turn doesn't kill the participant."
  [p room]
  (v2/task
   (loop [pos (:inbox p)]
     (when-let [[env nx] (v2/await pos)]
       (let [mark (take-mark! p env)]
         (if (= ::consumed mark)
           (recur nx)
           (let [env (if (map? mark) (merge env mark) env)
                 parent-message (when (instance? Message env) env)
                 _ (reset! (:cursor p) nx)
                 handler ((:on-message p) p env)
                 ;; `leave` swaps this atom to ::participant-closed before
                 ;; teardown. CAS prevents a concurrently entering handler from
                 ;; escaping the participant's lifecycle boundary.
                 handler-owned? (and handler (compare-and-set! (:active p) nil handler))
                 outcome
                 (if handler-owned?
                   (try
                     {:reply (v2/await handler)}
                     (catch Throwable t
                       (tel/log! {:level (if (spin-cancellation? t) :debug :error) :id ::on-message-error
                                  :data {:participant (:id p) :error (.getMessage t)}}
                                 "participant on-message error — turn dropped, participant continues")
                       {:error t})
                     (finally
                       (compare-and-set! (:active p) handler nil)))
                   {})
                 reply-spec (:reply outcome)
                 error (:error outcome)]
             (when reply-spec
               (try (host/blocking (emit-reply! room p reply-spec parent-message))
                    (catch Throwable t
                      (tel/log! {:level :error :id ::emit-reply-error
                                 :data {:participant (:id p) :error (.getMessage t)}}
                                "participant emit-reply error"))))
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
  "The id of the CONVERSATION this room persists into. For a normal room that's
   its own `:id`. A fork BRANCHES a conversation rather than starting a new one,
   so a fork persists under the ROOT of its fork chain — stored in the room's
   meta as `:conversation-id`. Messages are thus one logical conversation that a
   fork's datahike branch isolates, and `merge-fork!` collapses natively
   (no out-of-band `append-log!`)."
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
          (tel/log! {:level :error :id :room/listener-failed
                     :data {:room (:id room) :error (.getMessage t)}}))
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
                  #(v2/task
                    (loop [pos (:position sub)]
                      (when-let [[msg nx] (v2/await pos)]
                        (host/blocking (run-listener-callback! room lifecycle f msg))
                        (recur nx)))))
        _ (vc/spawn! listener
                     {:on-error
                      (fn [error]
                        (when-not (spin-cancellation? error)
                          (tel/log! {:level :error :id ::room-listener-error
                                     :data {:room (:id room)
                                            :error (ex-message error)}}
                                    "Room listener process failed")))})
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

(declare fork-handle)

(defn- ended-terminal-settlement? [room metadata]
  (let [state (get metadata fork-transfer-state-key)
        held (::settlement-claim metadata)
        handle (fork-handle room)
        authority (when handle @(:authority handle))
        status (:status authority)]
    (and (= :recovery-required (:state state))
         (contains? #{:merge :discard} (:operation state))
         held (false? (:active? held))
         (= (:token handle) (:token authority))
         (contains? #{:merged :discarded} status)
         (= status (get-in held [:settlement :op])))))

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
                             (or (and (= :close (:operation state))
                                      (= :recovery-required (:state state)))
                                 (ended-terminal-settlement? room metadata)))
                      ;; Preserve the original lifecycle token. A terminal
                      ;; substrate plus an ended settlement attempt permits
                      ;; explicit host cleanup, NOT another merge/discard.
                      ;; claim-settlement! checks this same atom's :close fence,
                      ;; so its retry and this takeover cannot both win.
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
    (if (or (nil? handle) (ygg/open-fork? handle))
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
          proc (spawn-in! room #(participant-task p' room))]
      (vc/spawn! proc
                 {:on-error
                  (fn [error]
                    (when-not (spin-cancellation? error)
                      (tel/log! {:level :error :id ::participant-process-error
                                 :data {:participant (:id p')
                                        :error (ex-message error)}}
                                "participant process failed")))})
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
    (cancel-task! (:process p))
    ;; The cancelled handler cannot settle what it owes; the participant does.
    (settle-obligations! p :abandoned nil true)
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
     (v2/await-joined proc))
   nil))

(defn- leave-all!
  "Cancel and remove every participant currently registered in `room`,
   without waiting: the room's close joins them with its world (or owner)."
  [room]
  (doseq [participant-id (keys @(:participants room))]
    (cancel-participant! room participant-id nil))
  nil)

(defn- fork-room?
  "True for rooms produced by `fork-room`; nested non-fork rooms do not count."
  [room]
  (boolean (some-> room :meta deref :forked-from)))

(defn- release-fork-timers!
  "Cancel the timers a fork scheduled in its own execution context.

   A fork room's context is never closed (it shares its root's executor and
   running flag), so nothing else cancels them: a pending timeout or sleep
   would keep the whole fork context, and everything it holds, reachable from
   the timer queue until it fired. Only a room created as an isolated fork owns
   its context (`:fork-handle` is its ForkHandle's atom, kept after settlement);
   a forked context starts with no timer handles, so they are the fork's own. A
   `:none` fork, nested or not, shares another room's context and is left alone."
  [room]
  (when-let [c (:ctx room)]
    (when (and (fork-room? room) (:fork-handle room))
      (delayed/cancel-all-timers! c))))

(defn- room-home-ctx
  "Context holding `room`'s registry entry. Isolated forks register in parent."
  [room]
  (or (some-> room :ctx :parent-ctx) (:ctx room)))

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
   in its parent's world) and not a `:ctx` fork (its world is the fork
   handle's: port step 5)."
  [room]
  (and (nil? (:scope room)) (nil? (:fork-handle room))))

(defn room-closed?
  "Whether this Room's close completed: everything it ran was joined and it
   left the registry."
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

(defn- cancel-room!
  "Ask everything `room` runs to stop, without waiting: participants leave,
   host operations are interrupted, the Runs admitted before the fence are
   cancelled, and its scope is closed — its world released (a top-level room)
   or its owner cancelled (a `:none` fork). Idempotent."
  [room admitted-runs]
  ;; the admitted Runs first: a turn the close stops reads :cancel-requested,
  ;; not :participant-left from its agent's leave below
  (doseq [run-id admitted-runs]
    (try (agent-run/cancel-room-run! (:id room) run-id)
         (catch Throwable t
           (tel/log! {:level :warn :id ::run-cancel-failed
                      :data {:room (:id room) :run run-id :error (ex-message t)}}))))
  (leave-all! room)
  (preparation/cancel-room! room)
  (cond
    (:scope room) (cancel-task! (:task (:scope room)))
    (world-owner? room) (v2/release-world! (:ctx room)))
  nil)

(defn- open-obligations
  "What `room` still runs (a snapshot): its world or owner when not joined,
   host operations that have not exited, admitted Runs still live. Empty when
   everything is joined."
  [room admitted-runs]
  (let [scope-open? (cond (:scope room) (not (room-scope/joined? (:scope room)))
                          (world-owner? room) (not (v2/complete? (:ctx room)))
                          :else false)
        leases (preparation/open-leases room)
        live (into #{} (map :run/id) (agent-run/active-runs (:id room)))
        runs (set/intersection (set admitted-runs) live)]
    (cond-> {}
      scope-open? (assoc :world (if (:scope room) :fork-owner-running :running))
      (seq leases) (assoc :host-operations
                          (mapv #(select-keys % [:id :kind :agent-id]) leases))
      (seq runs) (assoc :runs runs))))

(defn- join-room!
  "Wait until everything `room` ran is joined, or `deadline-ns` (System/
   nanoTime) passes. The world (or the fork's owner) is joined by the engine:
   every run retired, offloaded host work physically exited. Host operations
   and Runs are joined against the same deadline. Returns nil when all is
   joined, else what is still open."
  [room admitted-runs deadline-ns]
  (let [remaining #(max 0 (quot (- deadline-ns (System/nanoTime)) 1000000))]
    (cond
      (:scope room) (room-scope/close! (:scope room) (remaining))
      (world-owner? room) (v2/await-complete (:ctx room) (remaining) false))
    (preparation/join-room! room (remaining))
    ;; the admitted Runs end once their work joined (R9): wait on the Run
    ;; lifecycle for the last of them, not a poll
    (let [admitted (set admitted-runs)
          ended (promise)
          key (Object.)]
      (when (seq admitted)
        (agent-run/watch-runs!
         key (fn [_] (when (empty? (set/intersection admitted (into #{} (map :run/id) (agent-run/active-runs (:id room)))))
                       (deliver ended true))))
        (try (deref ended (remaining) nil)
             (finally (agent-run/unwatch-runs! key)))))
    (not-empty (open-obligations room admitted-runs))))

(defn close-room!
  "Close `room`: everything it ran stops and is joined, then it leaves the
   registry.

   Close fences the room (no post, join or Run is admitted), cancels what it
   runs — participants leave, host operations are interrupted, admitted Runs
   are cancelled, and its scope closes: a top-level room releases its world,
   a `:none` fork cancels its owner (`dvergr.runtime.room-scope`) — and joins
   all of it against one deadline (`:deadline-ms`, default
   `default-close-deadline-ms`). The `:none` forks running in the room's
   world close with it; a fork whose close is stuck is closed again after
   the room's join, and when still stuck it is reported under `:open
   :forks` and keeps the room open. Nothing the room ran outlives the close.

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
   (when (and room (not (room-closed? room)))
     (preparation/assert-not-host-owner! room)
     (when (v2/active-run)
       (throw (ex-info "close-room! joins: call it from the host"
                       {:type ::close-in-body :room-id (:id room)})))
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
                       remaining #(max 0 (quot (- deadline (System/nanoTime)) 1000000))
                       ;; the forks in the room's world close first; a stuck
                       ;; one is closed again once the room's world joined
                       stuck-forks (into [] (filter #(= :stuck (:status (close-room! % {:deadline-ms (remaining)}))))
                                         (forks-in-world room))
                       _ (cancel-room! room admitted-run-ids)
                       open (join-room! room admitted-run-ids deadline)
                       ;; still stuck: reported, and they stay registered
                       open-forks (into {} (keep (fn [fork]
                                                   (let [r (close-room! fork {:deadline-ms (remaining)})]
                                                     (when (= :stuck (:status r)) [(:id fork) (:open r)]))))
                                        stuck-forks)
                       open (cond-> open (seq open-forks) (assoc :forks open-forks))]
                   (if open
                     (do (swap! (:meta room) update fork-transfer-state-key assoc
                                :state :stuck :open open
                                ;; sticky: a resumed close admits no reply (Q11)
                                :replies-refused? true)
                         (tel/log! {:level :warn :id ::close-stuck
                                    :data {:room (:id room) :open open}}
                                   "Room close missed its deadline; the room stays reachable")
                         {:status :stuck :room-id (:id room) :open open})
                     (do (try (unregister!)
                              (finally
                                (when (removal-committed?)
                                  (swap! (:meta room) update fork-transfer-state-key assoc
                                         :registry-removed? true))))
                         (mark-closed! room))))
                 (catch Throwable error
                   (mark-room-recovery-if-owned! room @token* :close error)
                   (throw error)))))))))))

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
         rooms (vec (rreg/list-rooms))]
     (doseq [room rooms]
       (when-not (room-closed? room)
         (close-room! room {:deadline-ms 0})))
     (reduce (fn [acc room]
               (let [result (when-not (room-closed? room)
                              (close-room! room {:deadline-ms (max 0 (quot (- deadline (System/nanoTime)) 1000000))}))]
                 (if (= :stuck (:status result))
                   (assoc-in acc [:stuck (:id room)] (:open result))
                   (update acc :closed conj (:id room)))))
             {:closed [] :stuck {}}
             rooms))))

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
  [room asker-id]
  (with-room-lock room
    (ensure-room-work-admitted! room :ask)
    (let [sub (bus/subscribe! (:bus room) [:to asker-id])]
      (swap! (:participants room) assoc asker-id
             {:id asker-id :inbox-sub sub})
      sub)))

(defn ask
  "Send a message to target-id and await their reply. Returns a computation
   (`v2/spin`) of the reply Message. The asker reads a position on
   [:to asker-id] taken before the message is posted, so the reply cannot be
   missed.

   `msg-spec` is `{:content str & opts}` where `:metadata` (optional) is
   attached to the dispatched Message — used by agent handlers that pull
   per-session state (chat-ctx, source provenance) from the envelope."
  [room target-id msg-spec]
  (v2/spin
   (let [asker-id (keyword (str "ask-" (random-uuid)))
         asker-sub (host/blocking (register-asker! room asker-id))]
     ;; try/finally so the stub is reclaimed on BOTH a normal reply AND
     ;; cancellation (a race loser, a timeout): cancellation unwinds the run
     ;; suspended at the await through the finally.
     (try
       (post room (message asker-id target-id (:content msg-spec) nil
                           (:metadata msg-spec)))
       ;; The first message on the asker's position.
       (let [[reply _] (v2/await (:position asker-sub))]
         reply)
       (finally
         (swap! (:participants room) dissoc asker-id))))))

(defn fan-out
  "Parallel ask to all targets; await all replies. Returns a computation of
   the vector of replies."
  [room targets msg-spec]
  (v2/spin
   (v2/await-all (mapv #(ask room % msg-spec) targets))))

(defn race
  "Send to all targets; return the first reply. The losers lose the race's
   demand, so their asks are cancelled."
  [room targets msg-spec]
  (v2/spin
   (v2/await-any (mapv #(ask room % msg-spec) targets))))

(defn quorum
  "Send to all targets; return the first n replies (in arrival order). The
   asks still pending then are cancelled."
  [room targets msg-spec n]
  (v2/spin
   (loop [pending (into {} (map (fn [target]
                                  [target (v2/spin [target (v2/await (ask room target msg-spec))])]))
                        targets)
          replies []]
     (if (or (>= (count replies) n) (empty? pending))
       replies
       (let [[target reply] (v2/await-any (vec (vals pending)))]
         (recur (dissoc pending target) (conj replies reply)))))))

(defn pipeline
  "Chain ask through targets: each reply becomes the next's content."
  [room targets msg-spec]
  (v2/spin
   (loop [remaining       targets
          current-content (:content msg-spec)
          last-reply      nil]
     (if (empty? remaining)
       last-reply
       (let [reply (v2/await (ask room (first remaining)
                                  {:content current-content}))]
         (recur (rest remaining) (:content reply) reply))))))

;; ============================================================================
;; Forking — the substrate primitive enabling speculation
;; ============================================================================

(defn- rollback-fork-construction!
  [{:keys [parent child handle recovery state published? owner]}]
  (when-not @published?
    (let [child @child handle @handle
          phase! (fn [phase f]
                   (when-not (contains? (:done @state) phase)
                     (f)
                     (swap! state update :done conj phase)))]
      (phase! :partial-construction
              #(when-let [owner @recovery] (construction/dispose! owner {:sync? true})))
      (phase! :runs #(when child (drain-room-runs! child)))
      (phase! :participants #(when child (leave-all! child)))
      (phase! :preparation #(when child (preparation/drain-room! child)))
      (phase! :timers #(when child (release-fork-timers! child)))
      (phase! :owner #(when-let [owner (some-> owner deref)]
                        (close-owner! owner)))
      (phase! :projections
              #(when child
                 ((requiring-resolve 'dvergr.agent.room-context/drop-unpublished-room!) parent child)))
      (phase! :registry
              #(when child
                 (binding [ec/*execution-context* (:ctx parent)]
                   (when (rreg/lookup (:id child))
                     (throw (ex-info "Constructor rollback refuses a published Room"
                                     {:type ::published-construction :room-id (:id child)}))))))
      ;; Capture before any native disposal, and retain across ambiguous ACKs.
      (phase! :pending-grants
              #(swap! state assoc :pending-grants
                      (when handle
                        (binding [ec/*execution-context* (:child-ctx handle)]
                          (ec/get-state [:dvergr/pending-grants])))))
      (phase! :discard
              #(when handle
                 (let [disposition (ygg/fork-disposition handle)]
                   (case (:status disposition)
                     :open (ygg/discard-fork! handle)
                     :discarded nil
                     (throw (ex-info "Constructor rollback needs native settlement recovery"
                                     {:type ::construction-settlement-pending
                                      :fork/descriptor (ygg/fork-descriptor handle)}))))))
      (phase! :grants
              #(doseq [{:keys [scope] :as grant} (:pending-grants @state)
                       :when (not (contains? (:dropped-grants @state) scope))]
                 (srooms/drop-fork-grant! grant)
                 (swap! state update :dropped-grants (fnil conj #{}) scope)))))
  nil)

(defn- fork-room-locked
  "Create a sibling room with cloned participants.

   Two isolation modes:

   `:none` (default) — share the parent's execution context. Participants
   are re-created via their `:factory` and joined into the fork's own
   `:participants` map, but they share the parent's spindel ec — so
   mailboxes, deferreds, and signal subscriptions remain coherent
   across the fork boundary. This is what makes `simulate-reply` and
   `imagine-conversation` compose with the rest of the algebra: the
   parent's spin can `await` the fork's `ask` because both speak the
   same ctx.

   `:ctx` — create the canonical `spindel.yggdrasil/ForkHandle`, which forks
   the execution context and automatically branches all registered yggdrasil
   systems (in a dvergr room: its Datahike stores and its Geschichte
   workspace; yggdrasil also has git, btrfs and ZFS adapters). The fork
   becomes substrate-isolated: an agent's writes to its chat-ctx
   datahike, KB writes, file edits, etc. happen on branched copies
   and are only visible inside the fork until `merge-room` merges them back via
   that handle (or `discard` deletes the branches).

   Use `:ctx` when the fork must hold real side effects in isolation
   (proposals, speculative coding-agent work). Use `:none` (default)
   for message-only ToM probes where nothing in the fork commits.

   `:clone-participants?` defaults true for conversational forks. Internal Run
   worlds pass false: they need an isolated substrate, while any nested agent
   participation must be an explicit hire rather than an accidental clone of
   every participant in the parent Room.

   `:ctx` requires that subsequent operations on the fork (e.g.
   `(ask fork :agent …)` from outside the fork's body) bind
   `*execution-context*` to the fork's ctx — see `with-fork-ctx`."
  ([room opts] (fork-room-locked room opts nil))
  ([room {:keys [isolation clone-participants? fork-opts]
          :or {isolation :none clone-participants? true}} acquisition]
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
           room*       (volatile! nil)
           owner*      (volatile! nil)
           _ (when acquisition
               (vreset! (:key acquisition) new-id)
               (when-not (:external-owner? acquisition)
                 (vreset! (:lease acquisition)
                          (preparation/retain-room-cleanup!
                           room {new-id acquisition} rollback-fork-construction!))))
           fork-handle (when (= :ctx isolation)
                         (binding [ec/*execution-context* (:ctx room)]
                           (when-let [entered? (:native-entered? acquisition)] (reset! entered? true))
                           (let [handle (ygg/fork! (merge {:purpose :workroom
                                                           :owner new-id}
                                                          fork-opts))]
                             (when acquisition (vreset! (:handle acquisition) handle))
                             handle)))]
       (try
         (let [child-ctx  (case isolation
                            :none (:ctx room)
                            :ctx  (:child-ctx fork-handle))
         ;; Mark a `:ctx` fork TRANSIENT so create-room-db! defers the GLOBAL
         ;; system-db grant (reconciled on merge / dropped on discard) — a fork's
         ;; agent-created DB must not resurrect on restart (P2).
               _          (when (= :ctx isolation)
                            (binding [ec/*execution-context* child-ctx]
                              (ec/swap-state! [:dvergr/transient-fork?] (constantly true))))
         ;; `:isolation :ctx` forks BRANCH the parent's conversation. The fork
         ;; gets its OWN store wrapping the fork ctx's BRANCHED chat-db conn
         ;; (NOT the parent's fixed-conn store), and persists under the parent's
         ;; CONVERSATION id (root of the fork chain) — so a fork's messages are
         ;; the same logical conversation on a datahike branch, and
         ;; merge-fork! collapses them natively (no append-log!). It writes
         ;; no separate :chat entity.
               conv-id    (conversation-id room)
         ;; RF5: the fork's store wraps the PARENT room's OWN messages conn under
         ;; the fork ctx (branched), so fork messages ride the per-room store's
         ;; branch and merge-fork! collapses them natively. (RF5 S4.3: no
         ;; chat-db fallback — every room is provisioned with its own :msgs system.)
               fork-store (when (= :ctx isolation)
                            (some-> (binding [ec/*execution-context* child-ctx]
                                      (srooms/msgs-conn-for-slug (:slug room)))
                                    store-dh/make))
         ;; Durability-first for the fork too: fork-local messages persist
         ;; onto the BRANCH (under the root conversation id) inside post!,
         ;; before visibility — replacing the fork's persistence listener.
         ;; The fork's log starts with the parent's (on record, never
         ;; delivered): log-based consumers see a continuous record. Forks
         ;; have their OWN log, so live messages do not leak between parent
         ;; and fork. (A `:ctx` fork's world is step 5's: it inherits the
         ;; parent's stream by value there.)
               ;; a `:none` fork runs in its parent's world under a room
               ;; task of its own (D1): closing it joins exactly its work
               owner      (when (= :none isolation) (room-scope/start! child-ctx))
               _          (vreset! owner* owner)
               _          (when acquisition (vreset! (:owner acquisition) owner))
               child-bus  (bus-with-peer-relay child-ctx new-id :fork owner
                                               (cond-> {:history parent-log}
                                                 fork-store
                                                 (assoc :durable-append!
                                                        (fn [msg]
                                                          (when (rstore/message-shape? msg)
                                                            (rstore/-store-message! fork-store conv-id msg))))))
               new-room   (->Room new-id new-slug
                                  (str (:title room) " · fork " short-uuid)
                                  (:id room)
                                  (atom {})
                                  child-bus
                                  child-ctx
                                  (count parent-log)
                                  fork-store
                                  ;; a fork's own settlement is not its child's
                                  (atom (assoc (dissoc @(:meta room) :dvergr/owned-listeners
                                                       preparation/leases-key
                                                       ::settlement-claim ::settled)
                                               :forked-from (:id room)
                                               ;; the durable room whose grants
                                               ;; govern every fork below it
                                               :origin-slug (or (:origin-slug @(:meta room))
                                                                (:slug room))
                                               :conversation-id conv-id))
                                  (when fork-handle (atom fork-handle))
                                  (random-uuid)
                                  owner)
           ;; The child is not registered or otherwise visible yet. Initializing its
       ;; admission without the global lifecycle lock avoids parent-meta ->
       ;; lifecycle lock inversion during concurrent parent teardown.
               _ (vreset! room* new-room)
               _ (when acquisition (vreset! (:child acquisition) new-room))
               _ (agent-run/initialize-unpublished-room-admission! new-id child-ctx)]
     ;; (Fork-local persistence rides the bus's durable-append! hook now —
     ;; wired at child-bus construction above.)
     ;; Initialize participant/cache projections before publishing the Room.
     ;; Otherwise an external registry reader could send work into a partially
     ;; constructed child and win the inherited-context installation race.
           (when clone-participants?
             (doseq [[_id p] @(:participants room)]
               (when-let [fac (:factory p)]
             ;; Yggdrasil already forked every registered world component. If
             ;; this participant has a live room working context, install its
             ;; child projection before the factory runs so the clone selects
             ;; that inherited SCI heap instead of constructing a second one.
             ;; `requiring-resolve` avoids discourse <-> room-context cycles.
                 (when (= :ctx isolation)
                   (when-let [fork-working-ctx!
                              (requiring-resolve 'dvergr.agent.room-context/fork-ctx!)]
                     (fork-working-ctx! room new-room (:id p))))
                 (binding [ec/*execution-context* child-ctx]
                   (join new-room (fac child-ctx))))))
     ;; Register the fully initialized fork in the PARENT ctx — where the daemon
     ;; UI reads the registry. A `:ctx` fork's own child-ctx is invisible to the
     ;; parent (CoW), so registering there would hide the fork from the tree.
           ;; Publication and its control event share the child's lifecycle
           ;; monitor. A reader may discover the complete Room+topology pair,
           ;; but cannot begin settlement until the creation event is posted.
           (with-room-lock new-room
             (binding [ec/*execution-context* (:ctx room)]
               (if (= :ctx isolation)
                 (rreg/register-fork! new-room (:id room) (:fork-id fork-handle))
                 (rreg/register! new-room)))
             (when acquisition
               ;; The complete receiver now owns the child. Even if the receipt
               ;; transfer reports an error, rollback must not destroy it.
               (reset! (:published? acquisition) true)
               (when-not (:external-owner? acquisition)
                 (preparation/transfer-room-cleanup-entry!
                  @(:lease acquisition) new-id acquisition)))
     ;; Control-plane: announce the fork on the peer-bus so dashboards,
     ;; audit logs, and oversight agents see it without subscribing to
     ;; the fork's bus directly.
             (binding [ec/*execution-context* child-ctx]
               ;; Publication above is the authoritative commit point.  This
               ;; observability event must therefore never turn successful
               ;; construction into rollback after another thread has admitted
               ;; settlement of the published affine handle.
               (try
                 (peer-bus/post! {:type            :dvergr/fork-created
                                  :dvergr/origin   new-id
                                  :dvergr/parent   (:id room)
                                  :isolation       isolation
                                  :workspace-id    (when (= :ctx isolation)
                                                     (:id (geschichte/current-workspace)))})
                 (catch Throwable event-error
                   (tel/log! {:level :error :id ::fork-created-event-failed
                              :error event-error
                              :data {:room new-id :parent (:id room)}})))))
           new-room)
         (catch Throwable error
           (if acquisition
             ;; The outer HOST wrapper releases the parent monitor before
             ;; joining this exact retained rollback chain.
             (throw error)
             (do
           ;; Construction owns the affine handle until successful return. Any
           ;; failure before then must settle it and retract every process-local
           ;; projection; otherwise the caller has no capability with which to
           ;; recover the unreachable branch.
               (binding [ec/*execution-context* (:ctx room)]
                 (when-let [constructed @room*]
                   (try (leave-all! constructed)
                        (catch Throwable cleanup-error
                          (.addSuppressed error cleanup-error)))
                   (try
                     (when-let [drop-room!
                                (requiring-resolve 'dvergr.agent.room-context/drop-room!)]
                       (drop-room! new-id))
                     (catch Throwable cleanup-error
                       (.addSuppressed error cleanup-error)))
                   (when (rreg/lookup new-id)
                     (try
                       (when fork-handle
                         (rreg/untrack-fork! new-id (:fork-id fork-handle)))
                       (catch Throwable cleanup-error
                         (.addSuppressed error cleanup-error)))
                     (rreg/unregister! new-id))))
               (when-let [owner @owner*]
                 (try (close-owner! owner)
                      (catch Throwable cleanup-error
                        (.addSuppressed error cleanup-error))))
               (when fork-handle
                 (let [pending (try
                                 (binding [ec/*execution-context*
                                           (or (some-> @room* :ctx)
                                               (:child-ctx fork-handle))]
                                   (ec/get-state [:dvergr/pending-grants]))
                                 (catch Throwable cleanup-error
                                   (.addSuppressed error cleanup-error)
                                   nil))]
                   (try
                     (ygg/discard-fork! fork-handle)
                     (srooms/drop-fork-grants! pending)
                     (catch Throwable cleanup-error
                       (.addSuppressed error cleanup-error)))))
               (throw error)))))))))

(defn fork-room
  "Fork a Room. Participant cloning requires a HOST thread; reactive callers
   use `org.replikativ.spindel.v2.combinators/blocking` or an owned native worker.
   Failed cloning retains the exact rollback chain in the parent Room until
   child cleanup and native disposal acknowledge success. Run worlds with
   `:clone-participants? false` retain their existing synchronous path."
  ([room] (fork-room room {}))
  ([room opts]
   (if-not (get opts :clone-participants? true)
     (fork-room-locked room opts)
     (let [acquisition {:parent room :child (volatile! nil) :handle (volatile! nil) :owner (volatile! nil)
                        :recovery (volatile! nil) :key (volatile! nil) :lease (volatile! nil)
                        :published? (atom false) :state (atom {:done #{}})}
           outcome (try {:value (fork-room-locked room opts acquisition)}
                        (catch Throwable error
                          (when-let [owner (:construction/owner (ex-data error))]
                            (vreset! (:recovery acquisition) owner))
                          {:error error}))
           cleanup-error (when-let [lease @(:lease acquisition)]
                           (try ((:join! lease) 5000) nil
                                (catch Throwable error error)))]
       (if-let [error (or (:error outcome) cleanup-error)]
         (do (when (and cleanup-error (not (identical? error cleanup-error)))
               (.addSuppressed ^Throwable error cleanup-error))
             (throw error))
         (:value outcome))))))

(declare discard-outcome discard-deferred settlement)

(defn ^:no-doc fork-room-owned!
  "Synchronous Run construction with cleanup retained by the caller BEFORE
   native entry. retain! receives the original idempotent HOST disposal closure;
   it must retain it through constructor failure. No HOST join runs on a drain."
  [room opts retain!]
  (let [acquisition {:parent room :child (volatile! nil) :handle (volatile! nil) :owner (volatile! nil)
                     :recovery (volatile! nil) :key (volatile! nil) :lease (volatile! nil)
                     :published? (atom false) :state (atom {:done #{}})
                     :native-entered? (atom false) :external-owner? true}
        dispose! (fn []
                   (if @(:published? acquisition)
                     (let [child @(:child acquisition)]
                       (when-not child (throw (ex-info "Published construction has no original Room" {})))
                       (when-not (= :discarded (:op (settlement child)))
                         (if (= :deferred (:settlement-policy @(:meta child)))
                           (discard-deferred child)
                           (let [result (discard-outcome child)]
                             (when-not (= :discarded (:outcome result))
                               (throw (ex-info "Construction disposal has no discard acknowledgement" {:outcome result}))))))
                       (when-not (and (= :discarded (:op (settlement child)))
                                      (= :discarded (:status (ygg/fork-disposition @(:handle acquisition)))))
                         (throw (ex-info "Construction disposal is not acknowledged" {}))))
                     (do
                       (when (and @(:native-entered? acquisition)
                                  (nil? @(:handle acquisition)) (nil? @(:recovery acquisition)))
                         (throw (ex-info "Original native constructor has no cleanup acknowledgement"
                                         {:type ::construction-owner-unavailable})))
                       (rollback-fork-construction! acquisition))))]
    (retain! dispose!)
    (try (fork-room-locked room opts acquisition)
         (catch Throwable error
           (when-let [owner (:construction/owner (ex-data error))]
             (vreset! (:recovery acquisition) owner))
           (throw error)))))

(defn fork-handle
  "Return an isolated Room fork's process-local canonical ForkHandle, or nil.
   The handle owns settlement authority and must never be stored durably."
  [room]
  (some-> room :fork-handle deref))

(defn fork-descriptor
  "Return the portable world descriptor for an isolated Room fork, or nil."
  [room]
  (some-> (fork-handle room) ygg/fork-descriptor))

(declare fork-home-ctx)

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

(defn- fork-transfer-children [home fork-id]
  (rreg/structural-children fork-id))

(defn- assert-fork-quiescent! [fork home]
  (when-let [run-id (some-> fork :meta deref :run-id)]
    (when (some #(= run-id (:run/id %)) (agent-run/active-runs))
      (throw (ex-info "A Run world cannot transfer while its executor is live"
                      {:type ::fork-not-quiescent :fork/id (:id fork) :run/id run-id}))))
  (when (seq @(:participants fork))
    (throw (ex-info "Fork must be quiescent before authority transfer"
                    {:type ::fork-not-quiescent
                     :fork/id (:id fork)
                     :participants (vec (keys @(:participants fork)))})))
  (when-let [children (seq (fork-transfer-children home (:id fork)))]
    (throw (ex-info "Settle transferred child worlds before their parent"
                    {:type ::fork-has-open-children
                     :fork/id (:id fork)
                     :children (mapv :fork/id children)}))))

(defn- detach-transferred-room! [fork home owner]
  (swap! (:meta fork) assoc fork-transfer-state-key
         {:state :transferred :owner owner})
  (binding [ec/*execution-context* home]
    (rreg/mark-fork-transferred! (:id fork) owner)
    (rreg/unregister! (:id fork))))

(defn transfer-fork!
  "Transfer an isolated Room fork's settlement authority to a durable owner.

   `prepare!` is the durability boundary. It is called with the prospective
   portable descriptor (already naming `new-owner`) *before* live authority is
   transferred. It must durably record the owner/descriptor as a retained GC
   root, or throw. A preparation failure leaves the Room registered and its
   original ForkHandle open.

   On success the executor is quiesced, the original handle becomes stale, and
   the transient Room disappears from the registry so its Merge/Discard UI
   cannot compete with the adopter. The returned `:fork/handle` is the sole
   process-local settlement capability; callers must never persist it. The
   returned `:fork/descriptor` is data and is the canonical durable identity.

  `abort!` is required and is called with the preparation receipt if the live
   affine transfer fails. A failed compensation leaves the Room fenced in a
   visible recovery-required state. Once transfer succeeds the durable owner is
   authoritative; later projection/event failures never roll it back."
  [fork new-owner prepare-or-opts]
  (assert-settlement-released! fork :transfer)
  (let [{:keys [prepare! abort!]}
        (if (fn? prepare-or-opts)
          {:prepare! prepare-or-opts}
          prepare-or-opts)]
    (when-not (fn? prepare!)
      (throw (ex-info "Fork transfer requires a durable prepare! callback"
                      {:type ::durable-prepare-required
                       :fork/id (:id fork)})))
    (when-not (fn? abort!)
      (throw (ex-info "Fork transfer requires a durable abort! callback"
                      {:type ::durable-abort-required
                       :fork/id (:id fork)})))
    (when (nil? new-owner)
      (throw (ex-info "Fork transfer owner cannot be nil"
                      {:type ::invalid-fork-owner
                       :fork/id (:id fork)})))
    (let [home (fork-home-ctx fork)]
      (when-not (rreg/lookup (:id fork))
        (throw (ex-info "Fork is not live in its parent registry"
                        {:type ::fork-not-live
                         :fork/id (:id fork)})))
      (let [handle (or (fork-handle fork)
                       (throw (ex-info "Only an isolated context fork can transfer"
                                       {:type ::fork-not-isolated
                                        :fork/id (:id fork)})))]
        (when-not (ygg/open-fork? handle)
          (throw (ex-info "Fork no longer owns open settlement authority"
                          {:type ::fork-not-open
                           :fork/id (:id fork)
                           :fork/descriptor (ygg/fork-descriptor handle)})))
        (let [prepared? (volatile! false)
              receipt* (volatile! nil)
              listeners* (volatile! [])
              fence-token* (volatile! nil)
              work-fence-token* (volatile! nil)
              {:keys [adopted receipt descriptor]}
              (try
                ;; No worker may retain a capability into a substrate once
                ;; ownership moves. Listener drain atomically installs the Room
                ;; fence and closes Run admission at one lifecycle frontier.
                (vreset! listeners* (drain-room-listeners! fork :transfer #(vreset! fence-token* %)))
                (preparation/drain-room! fork)
                (try
                  (vreset! work-fence-token* (sandbox-work/close-room-work! fork))
                  (catch Throwable error
                    (vreset! work-fence-token* (:fence (ex-data error)))
                    (throw error)))
                (drain-room-runs! fork)
                ;; Once every admitted Run has physically stopped, retire its
                ;; causal-post allowance before durable preparation or authority
                ;; transfer can observe/move the branch.
                (seal-room-quiescence! fork :transfer)
                (assert-fork-quiescent! fork home)
                (let [parent (rreg/lookup (:parent-id fork))
                      parent-fork-id (some-> parent fork-handle ygg/fork-descriptor :fork/id)
                      portable-ancestry {:dvergr/room-id (:id fork)
                                         :dvergr/parent-room-id (:parent-id fork)
                                         :dvergr/parent-fork-id parent-fork-id}
                      prospective (merge (ygg/fork-descriptor handle)
                                         portable-ancestry
                                         {:fork/owner new-owner
                                          :fork/status :open})
                      receipt (prepare! prospective)]
                  (vreset! prepared? true)
                  (vreset! receipt* receipt)
                  ;; Defense in depth against code bypassing public APIs and
                  ;; mutating participant/topology state during preparation.
                  (assert-fork-quiescent! fork home)
                  (let [adopted (ygg/transfer-fork! handle new-owner)]
                    {:adopted adopted
                     :receipt receipt
                     :descriptor (merge (ygg/fork-descriptor adopted)
                                        portable-ancestry)}))
                (catch Throwable error
                  (let [abort-error (when @prepared?
                                      (try
                                        (abort! @receipt*)
                                        nil
                                        (catch Throwable compensation-error
                                          compensation-error)))]
                    (cond
                      (= ::listener-drain-timeout (:type (ex-data error)))
                      (do
                        (swap! (:meta fork) update fork-transfer-state-key
                               assoc
                               :state :recovery-required
                               :owner new-owner
                               :error (ex-message error))
                        (throw error))

                      abort-error
                      (do
                        (swap! (:meta fork) update fork-transfer-state-key
                               assoc
                               :state :recovery-required
                               :owner new-owner
                               :error (ex-message abort-error))
                        (throw (ex-info "Fork transfer compensation failed; recovery is required"
                                        {:type ::fork-transfer-recovery-required
                                         :fork/id (:id fork)
                                         :fork/owner new-owner
                                         :transfer-error (ex-message error)
                                         :abort-error (ex-message abort-error)}
                                        abort-error)))

                      (ygg/open-fork? handle)
                      (let [restore-error (try
                                            (restore-room-listeners! fork @listeners*)
                                            nil
                                            (catch Throwable listener-error
                                              listener-error))]
                        (if restore-error
                          (do
                            (swap! (:meta fork) update fork-transfer-state-key
                                   assoc
                                   :state :recovery-required
                                   :owner new-owner
                                   :error (ex-message restore-error))
                            (throw (ex-info "Fork listener restoration failed; recovery is required"
                                            {:type ::fork-transfer-recovery-required
                                             :fork/id (:id fork)
                                             :fork/owner new-owner
                                             :transfer-error (ex-message error)
                                             :restore-error (ex-message restore-error)}
                                            restore-error)))
                          (let [recovered?
                                (agent-run/recover-room-admission!
                                 fork
                                 (fn []
                                   (with-room-lock fork
                                     (when (and (= @fence-token*
                                                   (get-in @(:meta fork)
                                                           [fork-transfer-state-key :token]))
                                                (or (nil? @work-fence-token*)
                                                    (sandbox-work/recover-room-work!
                                                     fork @work-fence-token*)))
                                       (swap! (:meta fork) dissoc fork-transfer-state-key)
                                       true))))]
                            (if recovered?
                              (throw error)
                              (throw (ex-info "Fork lifecycle changed during transfer recovery"
                                              {:type ::fork-transfer-recovery-required
                                               :fork/id (:id fork)
                                               :fork/owner new-owner
                                               :transfer-error (ex-message error)}
                                              error))))))

                      :else
                      (do
                        ;; Another claimant owns the affine capability. Keep
                        ;; the stale Room inert and detach it from execution.
                        (detach-transferred-room! fork home :external-claimant)
                        (throw error))))))]
         ;; Keep the stale original handle on the detached Room object. Any
         ;; leaked reference fails affine authority checks instead of silently
         ;; becoming a store-less conversational fork.
          (detach-transferred-room! fork home new-owner)
          (swap! (:meta fork) assoc :fork-transferred-to new-owner)
          (binding [ec/*execution-context* home]
            (try
              (peer-bus/post! {:type :dvergr/fork-transferred
                               :dvergr/origin (:id fork)
                               :dvergr/parent (:parent-id fork)
                               :fork/id (:fork/id descriptor)
                               :fork/owner new-owner})
              (catch Throwable error
                (tel/log! {:level :warn
                           :id ::fork-transfer-event-failed
                           :data {:fork (:id fork)
                                  :owner new-owner
                                  :error (ex-message error)}}
                          "Fork authority transferred but its peer event failed"))))
          {:fork/handle adopted
           :fork/descriptor descriptor
           :fork/receipt receipt
           :fork/room-id (:id fork)
           :fork/parent-id (:parent-id fork)})))))

(defn- assert-transferred-node-identity!
  [{:fork/keys [handle descriptor room-id]}]
  (when-not (and (ygg/fork-handle? handle)
                 (= (:fork/id descriptor) (:fork-id handle)))
    (throw (ex-info "Transferred fork handle does not match its descriptor"
                    {:type ::transferred-fork-identity-mismatch
                     :fork/id room-id
                     :fork/descriptor-id (:fork/id descriptor)
                     :fork/handle-id (some-> handle :fork-id)})))
  (when-not (= room-id (:dvergr/room-id descriptor))
    (throw (ex-info "Transferred fork Room identity does not match its descriptor"
                    {:type ::transferred-fork-identity-mismatch
                     :fork/id room-id
                     :fork/descriptor-room-id (:dvergr/room-id descriptor)})))
  (let [authoritative (ygg/fork-descriptor handle)
        identity-keys [:fork/id :fork/settlement-id :fork/partition-of
                       :fork/world-systems :fork/systems]]
    (when-not (= (select-keys authoritative identity-keys)
                 (select-keys descriptor identity-keys))
      (throw (ex-info "Transferred fork descriptor does not name this settlement capability"
                      {:type ::transferred-fork-capability-mismatch
                       :fork/id room-id
                       :fork/descriptor (select-keys descriptor identity-keys)
                       :fork/authoritative (select-keys authoritative identity-keys)})))))

(defn partition-transferred-fork!
  "Consume a transferred world's aggregate authority into disjoint scopes.

   `transfer` is the value returned by `transfer-fork!` (or a partition node
   returned here). `partitions` has Spindel's exhaustive shape:

     [{:systems #{system-id ...} :owner owner-id :purpose optional-tag} ...]

   The optional lifecycle callbacks make the destructive authority transition
   honest at a durable boundary:

   - `prepare!` durably records the intended partition plan before Spindel
     consumes the aggregate handle and returns a receipt.
   - `abort!` compensates that preparation if partition validation/CAS fails.
   - `commit!` records the exact child descriptors after their settlement IDs
     exist. A commit failure cannot undo partitioning, so it is retained under
     `:fork/partition-commit` alongside every live child capability and receipt.

   With no callbacks, partitioning is intentionally ephemeral. If `prepare!`
   is supplied, `abort!` and `commit!` are required. The result is a persistent
   capability tree; callers may recursively partition a child node and replace
   that node in the tree. Never persist any `:fork/handle`."
  ([transfer partitions]
   (partition-transferred-fork! transfer partitions {}))
  ([{:fork/keys [handle descriptor room-id] :as transfer}
    partitions
    {:keys [prepare! abort! commit!]}]
   (assert-transferred-node-identity! transfer)
   (when (and (or abort! commit!) (not prepare!))
     (throw (ex-info "Partition lifecycle callbacks require prepare!"
                     {:type ::invalid-partition-lifecycle
                      :fork/id room-id})))
   (when (and prepare! (not (and (fn? prepare!) (fn? abort!) (fn? commit!))))
     (throw (ex-info "Durable partitioning requires prepare!, abort!, and commit! callbacks"
                     {:type ::invalid-partition-lifecycle
                      :fork/id room-id})))
   (locking (:authority handle)
     (let [plan {:fork/descriptor descriptor
                 :fork/partitions (vec partitions)}
           prepared? (volatile! false)
           receipt* (volatile! nil)
           handles
           (try
             (when prepare!
               (vreset! receipt* (prepare! plan))
               (vreset! prepared? true))
             (ygg/partition-fork! handle partitions)
             (catch Throwable error
               (when @prepared?
                 (try
                   (abort! @receipt*)
                   (catch Throwable abort-error
                     (throw (ex-info "Fork partition compensation failed; recovery is required"
                                     {:type ::fork-partition-recovery-required
                                      :fork/id room-id
                                      :fork/receipt @receipt*
                                      :partition-error (ex-message error)
                                      :abort-error (ex-message abort-error)}
                                     abort-error)))))
               (throw error)))
           ancestry (select-keys descriptor [:dvergr/room-id
                                             :dvergr/parent-room-id
                                             :dvergr/parent-fork-id])
           nodes (mapv (fn [part-handle]
                         {:fork/handle part-handle
                          :fork/descriptor (merge (ygg/fork-descriptor part-handle)
                                                  ancestry)
                          :fork/room-id room-id
                          :fork/parent-id (:fork/parent-id transfer)})
                       handles)
           result (assoc transfer
                         :fork/descriptor (merge (ygg/fork-descriptor handle) ancestry)
                         :fork/partitions nodes)
           commit-error (when commit!
                          (try
                            (commit! @receipt* (mapv :fork/descriptor nodes))
                            nil
                            (catch Throwable error error)))]
       (cond-> result
         commit!
         (assoc :fork/partition-commit
                (cond-> {:status (if commit-error :failed :committed)
                         :receipt @receipt*}
                  commit-error (assoc :error commit-error))))))))

(defn retry-partition-commit!
  "Retry the durable exact-descriptor commit after partitioning succeeded.

   Returns the same capability tree with a committed durability marker. No
   substrate authority changes during this operation."
  [{:fork/keys [partitions partition-commit] :as transfer} commit!]
  (when-not (= :failed (:status partition-commit))
    (throw (ex-info "Fork partition has no failed durable commit to retry"
                    {:type ::partition-commit-not-retryable
                     :fork/status (:status partition-commit)})))
  (commit! (:receipt partition-commit) (mapv :fork/descriptor partitions))
  (assoc transfer :fork/partition-commit
         {:status :committed :receipt (:receipt partition-commit)}))

(defn settle-transferred-fork!
  "Settle one transferred leaf through an optional durable governance boundary.

   `operation` is `:merge` or `:discard`. With lifecycle callbacks, `prepare!`
   durably claims the decision before substrate mutation, `commit!` runs as
   Spindel's exactly-once post-commit callback, and `abort!` compensates only a
   failed preflight that left the capability open. A post-mutation or durable
   commit failure is returned with the live terminal/incomplete capability and
   receipt; it is never disguised as an open review world.

   `retry-settlement-commit!` re-drives only the durable commit. The returned
   node must replace its predecessor in the capability tree before release."
  ([transfer operation]
   (settle-transferred-fork! transfer operation {}))
  ([{:fork/keys [handle descriptor room-id] :as transfer}
    operation
    {:keys [prepare! abort! commit!] :as lifecycle}]
   (assert-transferred-node-identity! transfer)
   (when-not (contains? #{:merge :discard} operation)
     (throw (ex-info "Unknown transferred fork settlement operation"
                     {:type ::invalid-transferred-settlement
                      :operation operation})))
   (when (seq (:fork/partitions transfer))
     (throw (ex-info "Settle partition leaves, not their aggregate handle"
                     {:type ::partition-aggregate-cannot-settle
                      :fork/id room-id})))
   (when (and (seq lifecycle)
              (not (and (fn? prepare!) (fn? abort!) (fn? commit!))))
     (throw (ex-info "Durable settlement requires prepare!, abort!, and commit! callbacks"
                     {:type ::invalid-settlement-lifecycle
                      :fork/id room-id})))
   ;; Durable intent and the Spindel CAS form one Dvergr-owned frontier. Raw
   ;; handle calls remain trusted-host internals and must not bypass this API.
   (locking (:authority handle)
     (when-not (ygg/open-fork? handle)
       (throw (ex-info "Transferred fork leaf is not open"
                       {:type ::transferred-fork-not-open
                        :fork/id room-id
                        :fork/status (:status (ygg/fork-disposition handle))})))
     (let [ancestry (select-keys descriptor [:dvergr/room-id
                                             :dvergr/parent-room-id
                                             :dvergr/parent-fork-id])
           plan {:fork/operation operation
                 :fork/descriptor (merge (ygg/fork-descriptor handle) ancestry)}
           receipt (when prepare! (prepare! plan))
           commit-value* (atom nil)
           commit-callback
           (when commit!
             (fn [_payload]
               (let [value {:fork/operation operation
                            :fork/descriptor (merge (ygg/fork-descriptor handle) ancestry)}]
                 (reset! commit-value* value)
                 (commit! receipt value))))]
       (try
         (let [result (case operation
                        :merge (ygg/merge-fork! handle {:on-merge commit-callback})
                        :discard (ygg/discard-fork! handle {:on-discard commit-callback}))]
           (cond-> (assoc transfer
                          :fork/descriptor (merge (ygg/fork-descriptor handle) ancestry)
                          :fork/result result)
             commit! (assoc :fork/settlement
                            {:status :committed
                             :operation operation
                             :receipt receipt
                             :commit-value @commit-value*})))
         (catch Throwable error
           (let [{:keys [status]} (ygg/fork-disposition handle)]
             (if (= :open status)
               (if abort!
                 (if-let [abort-error (try
                                        (abort! receipt)
                                        nil
                                        (catch Throwable abort-error abort-error))]
                   (assoc transfer
                          :fork/descriptor (merge (ygg/fork-descriptor handle) ancestry)
                          :fork/settlement
                          {:status :abort-failed
                           :operation operation
                           :receipt receipt
                           :error error
                           :abort-error abort-error})
                   (throw error))
                 (throw error))
               (assoc transfer
                      :fork/descriptor (merge (ygg/fork-descriptor handle) ancestry)
                      :fork/settlement
                      {:status (if (contains? #{:merged :discarded} status)
                                 :commit-failed
                                 :incomplete)
                       :operation operation
                       :receipt receipt
                       :commit-value @commit-value*
                       :error error})))))))))

(defn retry-settlement-commit!
  "Retry only the durable commit of a terminal transferred leaf."
  [{:fork/keys [settlement] :as transfer} commit!]
  (when-not (= :commit-failed (:status settlement))
    (throw (ex-info "Fork settlement has no failed durable commit to retry"
                    {:type ::settlement-commit-not-retryable
                     :fork/status (:status settlement)})))
  (commit! (:receipt settlement) (:commit-value settlement))
  (assoc transfer :fork/settlement
         (-> settlement
             (assoc :status :committed)
             (dissoc :error))))

(defn retry-settlement-abort!
  "Retry compensation after a preflight failure left authority open.

   A successful retry removes the failed intent marker and returns the original
   open capability, which may then receive a fresh governed decision."
  [{:fork/keys [settlement] :as transfer} abort!]
  (when-not (= :abort-failed (:status settlement))
    (throw (ex-info "Fork settlement has no failed compensation to retry"
                    {:type ::settlement-abort-not-retryable
                     :fork/status (:status settlement)})))
  (abort! (:receipt settlement))
  (dissoc transfer :fork/settlement))

(defn- assert-transferred-node-settled!
  [{:fork/keys [handle room-id partitions partition-commit settlement] :as node}
   seen
   durable-required?]
  (assert-transferred-node-identity! node)
  (when (contains? seen (:token handle))
    (throw (ex-info "Transferred fork capability occurs more than once in its tree"
                    {:type ::duplicate-transferred-fork-capability
                     :fork/id room-id
                     :fork/settlement-id (get-in node [:fork/descriptor
                                                       :fork/settlement-id])})))
  (when (and partition-commit (not= :committed (:status partition-commit)))
    (throw (ex-info "Transferred fork partition descriptors are not durably committed"
                    {:type ::partition-commit-incomplete
                     :fork/id room-id
                     :fork/status (:status partition-commit)})))
  (let [seen (conj seen (:token handle))
        {:keys [status token] :as disposition} @(:authority handle)
        current? (= token (:token handle))
        durable-children? (or durable-required? (some? partition-commit))]
    (cond
      (and current? (contains? #{:merged :discarded} status))
      (if (and (or durable-required? (some? settlement))
               (not= :committed (:status settlement)))
        (throw (ex-info "Transferred fork leaf settlement is not durably committed"
                        {:type ::settlement-commit-incomplete
                         :fork/id room-id
                         :fork/status (:status settlement)}))
        seen)

      (and current? (= :partitioned status))
      (let [_ (when (and durable-required? (nil? partition-commit))
                (throw (ex-info "Nested fork partition descriptors are not durably committed"
                                {:type ::partition-commit-incomplete
                                 :fork/id room-id
                                 :fork/status :missing})))
            expected (set (:partitions disposition))
            actual (set (map #(get-in % [:fork/descriptor :fork/settlement-id])
                             partitions))]
        (when-not (= expected actual)
          (throw (ex-info "Transferred fork partition tree is incomplete"
                          {:type ::transferred-fork-partitions-incomplete
                           :fork/id room-id
                           :expected expected
                           :actual actual})))
        (reduce (fn [seen part]
                  (assert-transferred-node-settled! part seen durable-children?))
                seen
                partitions))

      :else
      (throw (ex-info "Transferred fork has not settled with this authority"
                      {:type ::transferred-fork-not-settled
                       :fork/id room-id
                       :fork/status status
                       :fork/current-authority? current?})))))

(defn release-transferred-fork!
  "Release a transferred child's structural parent claim after settlement.

   Accepts the capability tree returned by `transfer-fork!` and optionally
   `partition-transferred-fork!`. Every leaf must have settled with its exact
   affine authority and every partition node must list all children before the
   structural ancestry claim is released."
  [{:fork/keys [handle room-id] :as transfer}]
  ;; Only the aggregate tree settles the whole world: a partition node's
  ;; siblings may still be open, and they share this node's context.
  (when (contains? (ygg/fork-descriptor handle) :fork/partition-of)
    (throw (ex-info "Release the transferred fork's aggregate tree, not a partition of it"
                    {:type ::partition-cannot-release
                     :fork/id room-id})))
  (assert-transferred-node-settled! transfer #{} false)
  (rreg/untrack-fork! room-id (:fork-id handle))
  ;; Every leaf of the whole tree has settled (partition leaves share this
  ;; context): its timers are released here, once, as `release-fork-timers!`
  ;; does for a fork settled in place.
  (delayed/cancel-all-timers! (:child-ctx handle))
  nil)

(defmacro with-fork-ctx
  "Execute `body` with the fork's execution context bound. Required for
   operations like `(ask fork :agent …)` initiated from OUTSIDE the
   fork's participant spins when the fork was created with
   `:isolation :ctx` — without this binding, the asker's mailbox would
   be created in the wrong ctx and the await would silently miss the
   reply. For `:isolation :none` (default), no-op-ish (the binding is
   the same ctx anyway)."
  [fork & body]
  `(binding [ec/*execution-context* (:ctx ~fork)]
     ~@body))

(defmacro with-room
  "Evaluate `body` with the room's execution context bound. Every room
   operation — `join`, `post!`, `subscribe!`, `ask`, `fork-room`, … — runs
   inside the room's spindel execution context (its `:ctx`); bind it once per
   top-level block instead of sprinkling `binding` on each call. `room` may be a
   Room (its `:ctx` is used) or a raw execution context.

       (with-room room
         (join room agent)
         (post! room (message :you :agent \"hi\")))

   (`dvergr.clients.client` binds the room's ctx for you — code on that surface
   doesn't need this; `with-fork-ctx` is the fork-specific sibling.)"
  [room & body]
  `(let [r# ~room]
     (binding [ec/*execution-context* (or (:ctx r#) r#)]
       ~@body)))

(defn- fork-home-ctx
  "The ctx where a fork's registry entry + control-plane events live — its
   PARENT ctx, matching `fork-room`'s registration (a `:ctx` fork's own
   child-ctx is invisible to the parent under CoW, so registry ops must run in
   the parent). For `:none` forks (no distinct parent ctx) this is the fork's
   own ctx."
  [fork]
  (room-home-ctx fork))

(defn- claim-settlement!
  "Claim the settlement of `fork` as `settlement` ({:op :merged :parent id} or
   {:op :discarded}) for one attempt. Returns the attempt's token when it
   holds the claim, else the claim that holds it. One attempt at a time, in
   both isolation modes: a claim is held until its attempt completes, or ends
   (failed after its own recovery ran). An ended attempt whose substrate did
   not settle gives the claim back; one whose substrate settled leaves it
   for a retry of the same settlement to take over."
  [fork settlement]
  (let [token (Object.)
        free? (fn [m]
                (let [held (::settlement-claim m)]
                  (and (not= :close (get-in m [fork-transfer-state-key :operation]))
                       (or (nil? held)
                           (and (= settlement (:settlement held)) (not (:active? held))
                                (not (::settled m)))))))
        [old _] (swap-vals! (:meta fork)
                            #(if (free? %)
                               (assoc % ::settlement-claim {:settlement settlement :token token :active? true})
                               %))]
    (if (free? old)
      token
      (or (::settlement-claim old)
          (throw (ex-info "Room is fenced for physical close"
                          {:type ::room-lifecycle-in-progress
                           :fork/id (:id fork) :operation :settlement
                           :fork/transfer-state (get old fork-transfer-state-key)}))))))

(defn- end-settlement!
  "End the attempt holding `token`: completed, or failed — then its claim is
   given back when the substrate did not settle (the handle is open, or there
   is none), else kept for a retry of the same settlement."
  [fork token completed?]
  (let [handle (fork-handle fork)
        unsettled? (or (nil? handle) (ygg/open-fork? handle))]
    (swap! (:meta fork)
           (fn [m]
             (let [held (::settlement-claim m)]
               (cond
                 (not (identical? token (:token held))) m
                 completed? (-> m
                                (assoc ::settled (:settlement held))
                                (assoc-in [::settlement-claim :active?] false))
                 unsettled? (dissoc m ::settlement-claim)
                 :else (assoc-in m [::settlement-claim :active?] false)))))))

(defn settlement
  "How `fork` was settled: {:op :merged :parent id} or {:op :discarded}, or
   nil while it is not. Recorded only once the merge or discard completed."
  [fork]
  (::settled @(:meta fork)))

(defn settlement-claim
  "The settlement an attempt holds on `fork` (in progress, or ended with its
   substrate settled), or nil."
  [fork]
  (:settlement (::settlement-claim @(:meta fork))))

(defn- with-settlement-claim
  "Run `settle` (which drains the fork's listeners and settles it) as the
   attempt holding `token`: completed when it returns; ended when it throws,
   after its own recovery ran."
  [fork token settle]
  (try
    (let [result (settle)]
      (end-settlement! fork token true)
      result)
    (catch Throwable error
      (end-settlement! fork token false)
      (throw error))))

(defn- lost-to
  "The outcome of an attempt that found the claim `held` on `fork`."
  [fork held]
  (let [done (settlement fork)]
    {:outcome :lost
     :settlement (or done (:settlement held))
     :in-progress? (nil? done)}))

(declare discard-outcome)

(defn discard
  "Discard a fork: deregister its participants, drop it from the
   registry, and if the fork's ctx was forked (`:isolation :ctx`), settle its
   canonical ForkHandle by discarding every branched Yggdrasil system.
   Participant processes and subscription pumps are cancelled in both
   isolation modes.

   Emits `:dvergr/fork-discarded` on the peer-bus. Idempotent — a second
   discard of the same fork is a no-op (the branched systems are deleted only
   once)."
  [fork]
  (discard-outcome fork)
  fork)

(defn discard-outcome
  "`discard` `fork`, returning what happened, decided when the attempt
   claimed the fork: {:outcome :discarded} (this call or an earlier discard
   settled it), {:outcome :lost :settlement s :in-progress? b} (a merge holds
   or settled it; this call did nothing), or {:outcome :gone} (it left the
   registry without a recorded settlement)."
  [fork]
  (assert-settlement-released! fork :discard)
  ;; Idempotence: once unregistered, the fork is a zombie — re-discarding would
  ;; double-delete the yggdrasil branch (which errors). Guard on registry.
  (if-not (rreg/lookup (:id fork))
    ;; a settlement unregisters the fork before it records its completion:
    ;; its claim says which one, even in between
    (let [done (settlement fork)
          held (::settlement-claim @(:meta fork))]
      (cond (= {:op :discarded} done) {:outcome :discarded}
            (or done held) (lost-to fork held)
            :else {:outcome :gone}))
    (let [claim (claim-settlement! fork {:op :discarded})]
      (if (map? claim)
        (lost-to fork claim)
        (do
          (with-settlement-claim
            fork claim
            (fn []
              (let [callbacks (drain-room-listeners! fork :discard)
                    work-fence-token* (volatile! nil)]
                (try
                  (preparation/drain-room! fork)
                  (try
                    (vreset! work-fence-token* (sandbox-work/close-room-work! fork))
                    (catch Throwable error
                      (vreset! work-fence-token* (:fence (ex-data error)))
                      (throw error)))
                  (drain-room-runs! fork)                ; stop work before removing its substrate
                  (seal-room-quiescence! fork :discard)
                  (when-let [handle (fork-handle fork)]
          ;; P2: settle the substrate first, then drop deferred grants explicitly.
          ;; If grant cleanup fails, retrying `discard` replays the cached settlement
          ;; and retries only this idempotent integration step.
                    (let [pending (binding [ec/*execution-context* (:ctx fork)]
                                    (ec/get-state [:dvergr/pending-grants]))]
                      (ygg/discard-fork! handle)
                      (srooms/drop-fork-grants! pending)))
                  (leave-all! fork)
                  (release-fork-timers! fork)
                  (some-> (:scope fork) close-owner!)
                  (binding [ec/*execution-context* (fork-home-ctx fork)]
                    (rreg/untrack-fork! (:id fork) (some-> fork fork-handle :fork-id))
                    (rreg/unregister! (:id fork))
                    (peer-bus/post! {:type :dvergr/fork-discarded
                                     :dvergr/origin (:id fork)}))
                  (catch Throwable error
                    (recover-room-quiescence! fork callbacks @work-fence-token* error))))))
          {:outcome :discarded})))))

(defn discard-deferred
  "Consume the host-owned discard side of a deferred Run world.

   This is the narrow substrate capability used by evaluation cancellation and
   failed certification. Ordinary `discard`, merge, and transfer remain gated."
  ([fork]
   (discard-deferred fork (constantly true) (constantly nil)))
  ([fork claim!]
   (discard-deferred fork claim! (constantly nil)))
  ([fork claim! abort!]
   (with-room-lock fork
     (let [meta @(:meta fork)
           live (rreg/lookup (:id fork))]
       (when-not (and (= fork live)
                      (= :deferred (:settlement-policy meta))
                      (not (:settlement-released? meta))
                      (nil? (:settlement-claim meta)))
         (throw (ex-info "Deferred discard authority is no longer current"
                         {:type ::stale-deferred-settlement
                          :fork/id (:id fork)
                          :run/id (:run-id meta)})))
       (when-not (claim!)
         (throw (ex-info "Deferred discard lost its settlement race"
                         {:type ::deferred-settlement-aborted
                          :fork/id (:id fork)})))
       (swap! (:meta fork) assoc :settlement-claim :discard)
       (try
         (binding [*deferred-settlement-authority* (:id fork)]
           (discard fork))
         (catch Throwable error
           ;; Abort while the same affine lock is still held. If its durable
           ;; compensation fails, retain a closed recovery claim rather than
           ;; opening a race or holding this lock through an unbounded retry.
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
                      error)))))))
   fork))

(defn merge-room
  "Merge fork into parent.

   1. Append the fork's new log entries (those added after the fork
      point) to the parent's log.
   2. If the fork's ctx was forked (`:isolation :ctx`), settle its canonical
      ForkHandle by merging all branched Yggdrasil systems into the parent —
      each system by its own merge semantics (datahike branches collapse;
      the Geschichte workspace merges through its yggdrasil adapter).
   3. Deregister the fork's participants.

   Concurrent sibling forks UNION (identity-keyed datahike merge); a genuine
   field clash (same entity+attr changed differently on both sides) is a 3-way
   CONFLICT that `merge-fork!` refuses by default. Pass `{:merge-opts
   {:force true}}` (the agent reconciler does, after resolving) to force past it.
   (See `dvergr.rooms.forks/reconcile-merge!`.)

   `:guard`, a function of the substrate merge (a thunk), runs it inside the
   merge, once the fork's work is closed and drained: a check that must hold
   at the moment of merging (`forks/merge!`'s `:expect-state`) throws there,
   and the fork is left as it was."
  ([parent fork] (merge-room parent fork {}))
  ([parent fork {:keys [merge-opts guard]}]
   (assert-settlement-released! fork :merge)
   ;; the substrate merge lands in the context the fork was forked from,
   ;; whatever `parent` names: a fork merges into its own parent only
   (when-let [origin (some-> fork :meta deref :forked-from)]
     (when (not= origin (:id parent))
       (throw (ex-info (str "Fork " (:id fork) " was forked from " origin
                            ", not " (:id parent) "; it merges into its own parent only")
                       {:type ::not-the-parent :fork/id (:id fork)
                        :forked-from origin :parent (:id parent)}))))
   ;; a merge writes the parent's systems: only those the grants of the
   ;; durable room the fork descends from (recorded on the fork when it was
   ;; made, not taken from the caller) permit it to write, checked now (a
   ;; grant may have been downgraded or detached since the fork wrote),
   ;; before the fork is claimed
   (when (fork-handle fork)
     (srooms/assert-merge-permitted! (or (some-> fork :meta deref :origin-slug) (:slug parent))
                                     (:ctx fork)))
   (let [claim (claim-settlement! fork {:op :merged :parent (:id parent)})]
     (when (map? claim)
       (let [{:keys [settlement in-progress?]} (lost-to fork claim)]
         (throw (ex-info (str "Fork " (:id fork) (if in-progress? " is being " " was already ")
                              (name (:op settlement)))
                         {:type ::already-settled :fork/id (:id fork)
                          :settlement settlement :in-progress? in-progress?}))))
     (with-settlement-claim
       fork claim
       (fn []
         (let [callbacks (drain-room-listeners! fork :merge)
               work-fence-token* (volatile! nil)]
           (try
             (preparation/drain-room! fork)
             (try
               (vreset! work-fence-token* (sandbox-work/close-room-work! fork))
               (catch Throwable error
                 (vreset! work-fence-token* (:fence (ex-data error)))
                 (throw error)))
             (drain-room-runs! fork)                 ; stop work before merging its substrate
             (seal-room-quiescence! fork :merge)
   ;; (1) SUBSTRATE merge — branched yggdrasil systems (CRDTs, datahike, git) fold
   ;; back whenever the ctx was forked (`:isolation :ctx`), INDEPENDENT of any
   ;; conversation store. These are orthogonal: a room can carry shared CRDTs with
   ;; no message store (a subagent whose deliverable is CRDT edits + a summary), or
   ;; a message store with no extra systems. A `:store` fork's datahike *message*
   ;; branch also collapses here (bringing its messages into the parent's
   ;; conversation under the shared :chat/id); its deferred data-DB grants commit on
   ;; accept via :on-merge (store forks only).
             ((or guard (fn [substrate!] (substrate!)))
              (fn []
                (when-let [handle (fork-handle fork)]
                  ;; Early preflight precedes quiescence. A worker or guard
                  ;; may have changed the world or its grants since then;
                  ;; inspect again at the actual substrate write frontier.
                  (srooms/assert-merge-permitted!
                   (or (some-> fork :meta deref :origin-slug) (:slug parent))
                   (:ctx fork))
                  (try
                    (let [pending (when (:store fork)
                                    (binding [ec/*execution-context* (:ctx fork)]
                                      (ec/get-state [:dvergr/pending-grants])))]
                      (ygg/merge-fork! handle (or merge-opts {}))
         ;; Grant integration is deliberately outside substrate settlement. A
         ;; failure leaves the handle truthfully :merged and a retry replays the
         ;; cached merge before retrying this idempotent commit.
                      (when (:store fork)
                        (srooms/commit-fork-grants! pending)))
                    (catch Throwable e
                      (tel/log! {:level :error :id :dvergr/merge-failed
                                 :data {:fork (:id fork) :parent (:id parent) :error (str e)}}
                                "merge-room: affine yggdrasil settlement failed")
                      (binding [ec/*execution-context* (fork-home-ctx fork)]
                        (peer-bus/post! {:type :dvergr/merge-failed :dvergr/origin (:id fork)
                                         :dvergr/parent (:id parent) :error (str e)}))
                      (throw e))))))
   ;; (2) CONVERSATION merge — for STORE-LESS forks (`:isolation :none`, or a `:ctx`
   ;; fork without a message store), absorb the fork's post-fork bus entries into the
   ;; parent's log (merge-as-history; no re-firing of live handlers, separate buses).
   ;; A `:store` fork's messages already arrived via the datahike collapse in (1).
             (when-not (:store fork)
               (let [forked-at   (or (:forked-at-len fork) 0)
                     fork-log    (log fork)
                     new-entries (when (> (count fork-log) forked-at) (subvec fork-log forked-at))]
                 (when (seq new-entries)
                   (bus/append-log! (:bus parent) new-entries))))
  ;; Surface the merged conversation: re-seed the parent's shared message signal
  ;; (no-op if the parent has no signal) so every frontend re-renders — the merge
  ;; is a datahike collapse / log append, not a bus post.
             (try ((requiring-resolve 'dvergr.rooms.messages/refresh!) parent)
                  (catch Throwable _ nil))
             (leave-all! fork)
             (release-fork-timers! fork)
             (some-> (:scope fork) close-owner!)
             (binding [ec/*execution-context* (fork-home-ctx fork)]
               (rreg/untrack-fork! (:id fork) (some-> fork fork-handle :fork-id))
               (rreg/unregister! (:id fork))
               (peer-bus/post! {:type            :dvergr/fork-merged
                                :dvergr/origin   (:id fork)
                                :dvergr/parent   (:id parent)}))
             parent
             (catch Throwable error
               (recover-room-quiescence! fork callbacks @work-fence-token* error)))))))))

;; ============================================================================
;; PR-style merge review
;; ============================================================================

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
    (binding [ec/*execution-context* (:ctx fork)]
      (peer-bus/post! {:type            :dvergr/merge-proposed
                       :dvergr/origin   (:id fork)
                       :proposal        proposal}))
    proposal))

(defn pending-proposals
  "Scan a room's log for `:dvergr/proposal`-tagged messages that
   haven't been followed by a merge or discard. Useful for the TUI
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
  (v2/spin
   (loop [i 0
          current initial-msg]
     (if (>= i max-iter)
       {:result ::max-iter :iterations i :last current}
       (let [draft  (v2/await (ask room producer-id current))
             review (v2/await (ask room critic-id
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
  (v2/spin
   (loop [round   0
          content initial-content
          history []]
     (if (>= round rounds)
       history
       (let [replies (v2/await (fan-out room targets {:content content}))
             next-content (str/join " | " (map :content replies))]
         (recur (inc round) next-content (conj history replies)))))))

(defn moderate
  "Moderator-driven turn-taking. `pick-fn :: history → next-speaker-id | nil`.
   Returns nil to stop. Each picked speaker replies to the last message
   in history. Returns Spin yielding history."
  [room initial-msg
   {:keys [pick-fn max-rounds] :or {max-rounds 10}}]
  (v2/spin
   (loop [round 0
          history [initial-msg]]
     (if (>= round max-rounds)
       history
       (if-let [next-id (pick-fn history)]
         (let [reply (v2/await (ask room next-id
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
  (v2/spin
   (loop [round 0
          draft topic]
     (if (>= round max-rounds)
       {:result ::max-rounds :draft draft :rounds round}
       (let [critiques   (v2/await (fan-out room participants
                                            {:content draft}))
             all-accept? (every? accept? critiques)]
         (if all-accept?
           {:result :converged :draft draft :rounds round
            :final-critiques critiques}
           (let [feedback (str/join "\n"
                                    (map #(str "- " (name (:from %))
                                               ": " (:content %))
                                         critiques))
                 refined  (v2/await
                           (ask room mediator-id
                                {:content (str "Draft: " draft
                                               "\nCritiques:\n" feedback)}))]
             (recur (inc round) (:content refined)))))))))

;; ============================================================================
;; Theory of Mind — fork + ask + discard
;; ============================================================================

(defn- speculative-extent [room f]
  ;; A computation of `(f fork)` on a host worker: the fork's construction
  ;; (participant cloning) and `f`'s host waits block, so they run off the
  ;; world (`v2/blocking`). Each evaluation owns its native extent.
  (v2/spin
   (host/blocking
    ;; Resolve only on the native bridge: program depends on discourse.
    ((requiring-resolve 'dvergr.agent.program/on-worker!)
     room nil
     (fn []
       (let [fork (fork-room room)]
         (try (binding [v2/*world* (:ctx fork)] (f fork))
              (finally (discard fork)))))))))

(defn simulate-reply
  "Fork the room, ask `other-id` a hypothetical message, capture their reply,
   discard the fork. Parent room untouched. The operational ToM primitive
   (see doc/programming-model.md).

   Cheap: O(1) fork + one LLM call. Composes with every other combinator —
   e.g. inside an iterative-refinement step a participant can simulate the
   critic's response before committing."
  [room other-id hypothetical-msg]
  (speculative-extent
   room
   (fn [fork]
     ;; A host wait on a host worker, never inside a body. Interrupting the
     ;; worker withdraws the wait, which cancels the ask.
     (v2/value (ask fork other-id hypothetical-msg)))))

(defn imagine-conversation
  "Fork, run a workflow function (Room → v2 handle) in the fork, capture the
   imagined log, discard. Returns a computation of
     {:outcome any :imagined-log [Message]}."
  [room workflow-fn]
  (speculative-extent
   room
   (fn [fork]
     {:outcome (v2/value (workflow-fn fork)) :imagined-log (log fork)})))
