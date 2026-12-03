(ns dvergr.clients.client
  "The dvergr REPL programming model — one Clojure surface over a running (or
   booted-lite) daemon, on the spindel/discourse algebra.

   Mental model:
     - A `Room` is the one handle. It carries its own world, so there is nothing
       to bind — you never write `(binding …)`, and forking just works because a
       fork's Room carries the fork's world.
     - `(room :id)` and `(spawn …)` hand you a Room; every other fn takes one.
     - `(invoke op args)` reaches ANY operation in the `dvergr.ops` spec by name —
       the same call-path the web / MCP / Telegram / TUI use, so the REPL is
       symmetric with them for free.

   Usage from any nREPL session:

     (require '[dvergr.clients.client :as c])
     (c/start!)                                   ; boot-lite or attach
     (def app (c/room :boardroom))                ; id → Room (explicit)
     (c/post! app :repl :var \"status?\")           ; post: room from to text
     (c/history app)                              ; read the reply

     (def f (c/submit-task! app \"add a /health route, commit\"))  ; fork + goal → fork Room
     (deref (c/quiet f) 120000 :busy)             ; let the coder work
     (c/diff f)                                    ; review the worktree diff
     (c/merge! f)                                  ; land it   (or (c/discard! f))

   `(c/spawn …)` covers the embed-one-agent-as-a-value case (no pre-existing
   daemon needed — `start!` boots a lite one)."
  (:require [dvergr.runtime.threads :as threads]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.control :as control]
            [clojure.java.shell]
            [dvergr.audio.record :as rec]
            [dvergr.actors :as actors]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.discourse :as d]
            [dvergr.discourse.personas :as personas]
            [dvergr.agent.run :as run]
            [dvergr.agent.observation :as observation]
            [dvergr.room.registry :as rreg]
            [dvergr.ops :as ops]
            [dvergr.orchestration.skills :as skills]
            [dvergr.orchestration.tasks :as tasks]
            [dvergr.system.db :as sdb]
            [dvergr.audio.stt :as stt]
            [dvergr.rooms.messages :as messages]
            [dvergr.substrate.geschichte :as geschichte]))

;; ============================================================================
;; Daemon attach
;; ============================================================================

(defn- current-daemon! []
  (or @daemon/current-daemon
      (throw (ex-info "No daemon running — `(c/start!)` or launch `clj -M:cli`."
                      {:cause :daemon-not-running}))))

(defn- with-daemon
  "Call `(f daemon)` with the attached daemon (throws when none runs). Rooms
   are worlds of their own: nothing is bound."
  [f]
  (f (current-daemon!)))

;; ============================================================================
;; Lifecycle — boot-lite-or-attach
;; ============================================================================

;; the control plane of a lite daemon `start!` booted (nil when attached)
(defonce ^:private !lite (atom nil))

(defn start!
  "Ensure a daemon is attached. If one is running (`clj -M:cli` sets
   current-daemon), no-op (attach). Otherwise boot a lightweight daemon — its
   control plane (control world, peer bus, rooms tree) — and register it as
   current-daemon so every `c/*` fn drives it. Idempotent. Returns :attached |
   :booted-lite."
  [& _]
  (locking daemon/lifecycle-lock
    (if @daemon/current-daemon
      :attached
      (let [control (control/create!)]
        (reset! !lite control)
        (reset! daemon/current-daemon {:control control :status (atom :running) :config {}})
        :booted-lite))))

(defn stop!
  "Tear down a lite daemon booted by `start!` (no-op when attached to a real
   one): the daemon's teardown (`daemon/release-rooms!`: every registered
   room closed, the ledgers of its stores drained, the stores released),
   then the control plane. Returns :stopped, or {:status :stuck :rooms …}
   when rooms or ledgers did not stop in time: everything stays, and a
   later stop resumes."
  []
  (locking daemon/lifecycle-lock
    (if-let [control @!lite]
      ;; the daemon's teardown: a stuck one keeps everything a later stop
      ;; resumes (the rooms, the stores, the control plane, this client)
      (if-let [stuck (daemon/release-rooms! {})]
        {:status :stuck :rooms stuck}
        (do (try (messages/clear-all!) (catch Throwable _))
            (if-not (control/stop! control)
              ;; the control world still runs: the home stays claimed
              {:status :stuck :control :running}
              (do (reset! !lite nil)
                  (daemon/release-home!)
                  (reset! daemon/current-daemon nil)
                  :stopped))))
      :attached-noop)))

;; ============================================================================
;; Rooms — the handle
;; ============================================================================

(defn rooms
  "All Rooms in the registry (persistent + forks) — a vector of Room values."
  []
  (with-daemon (fn [_] (vec (rreg/list-rooms)))))

(defn room
  "Look up a Room by id (keyword) or slug (string). → Room | nil. The ONE explicit
   id→Room step; every other fn takes the Room."
  [id-or-slug]
  (with-daemon (fn [_] (rreg/lookup (if (string? id-or-slug) (keyword id-or-slug) id-or-slug)))))

(defn active-runs
  "Live Run snapshots. With a Room handle, restrict to that Room."
  ([] (run/active-runs))
  ([room] (run/active-runs (:id room))))

(defn runs
  "Recent durable Runs for a Room, newest first."
  ([room] (run/runs room))
  ([room opts] (run/runs room opts)))

(defn inspect-runs
  "Inspect a Room execution tree. With `scope-run-id`, restrict the projection
   to that Run and its structural descendants; nil is the Room-operator view."
  ([room] (observation/snapshot room nil))
  ([room scope-run-id] (observation/snapshot room scope-run-id))
  ([room scope-run-id opts] (observation/snapshot room scope-run-id opts)))

(defn cancel-run!
  "Cooperatively cancel one live Run by UUID."
  [run-id]
  (run/cancel-run! run-id))

(defn spawn
  "Create a room with one agent joined; return the Room. The agent is room-safe by
   default (self-filter etc.). opts (all optional): :id, :persona (default
   `personas/coder`), :tools, :model, :provider, :system-prompt, :budget (dollars),
   :register? (add to the registry so the web/TUI see it)."
  [{:keys [id persona register?] :or {persona personas/coder} :as opts}]
  (with-daemon (fn [_]
                 (let [id    (or id (keyword (str "agent-" (subs (str (random-uuid)) 0 8))))
                       room  (d/room id (rctx/world))
                       agent (persona (-> (dissoc opts :persona :register?)
                                          (assoc :id id :ctx (:ctx room))))]
                   (d/join room agent)
                   (when register? (rreg/register! room))
                   room))))

(defn register!
  "Put `room` in the registry so the web/TUI/other REPL sessions can reach it by
   id. Returns the Room. (Orthogonal to spawn — spawn :register? true is the same.)"
  [room]
  (with-daemon (fn [_] (rreg/register! room))))

;; ============================================================================
;; Messages — one explicit verb
;; ============================================================================

(defn post!
  "Post a message into `room` (a Room). `to` = nil broadcasts to everyone; an id
   addresses that participant. `from` is provenance (`:repl` for you; routing
   ignores it). Returns the posted Message. The agent's reply is async — read it
   with `history`/`watch`."
  [room from to text]
  (let [m (d/message from to text nil {:role :user})]
    (d/post! room m)
    m))

(defn voice!
  "Voice input from the terminal/REPL: record the microphone until you
   press Enter, transcribe (dvergr.audio.stt), and post the 🎤-prefixed
   transcript into `room` addressed like a normal user message. Returns
   the posted Message, or nil when nothing was recognized.

   Recording uses pw-record (PipeWire) or arecord (ALSA), whichever
   exists. Usage: (c/voice! room)"
  [room & {:keys [from] :or {from :repl}}]
  (if-let [handle (rec/start!)]
    (do
      (println "🎤 recording — press Enter to stop…")
      (read-line)
      (let [bytes (rec/stop! handle)
            text  (when bytes
                    (stt/transcribe
                     {:bytes bytes :mime "audio/wav"}))]
        (if text
          (do (println (str "→ 🎤 " text))
              (post! room from (d/room-target room) (str "🎤 " text)))
          (do (println "voice!: no speech recognized") nil))))
    (println "voice!: no recorder found (need pw-record or arecord)")))

;; ============================================================================
;; Reads / control (all take a Room)
;; ============================================================================

(defn history
  "The room's message history (store-backed) as `[{:from :role :content} …]`."
  ([room] (history room 50))
  ([room n]
   (->> (d/messages room {:limit n})
        (mapv (fn [m] {:from (:from m) :role (:role m) :content (:content m)})))))

(defn watch
  "The last `n` messages off the live bus log (poll-friendly)."
  ([room] (watch room 20))
  ([room n] (->> (d/log room) (take-last n) vec)))

(defn close!
  "Stop the room's agent(s) and close the room: everything it ran is joined
   (`dvergr.discourse/close-room!`). Returns :closed, or the stuck report when
   the close missed its deadline."
  [room]
  (or (d/close-room! room) :closed))

;; ============================================================================
;; Forks — the self-modifying flow
;; ============================================================================

(defn fork
  "Fork `room` into a Geschichte workspace branch + Datahike branches (CoW).
   Returns the fork Room."
  ([room] (fork room {:isolation :ctx}))
  ([room opts] (d/fork-room room opts)))

(defn diff
  "The workspace diff this fork has accumulated over its parent — {:branch :parent-branch
   :commits :stat}."
  [fork]
  (geschichte/diff-since-fork (:ctx fork)))

(defn merge!
  "Merge the fork into its parent (derived from the fork's :parent-id) — land it."
  [fork]
  (with-daemon (fn [_]
                 (let [parent (rreg/lookup (:parent-id fork))]
                   (d/merge-room parent fork)
                   :merged))))

(defn discard!
  "Drop the fork and its branches without merging."
  [fork]
  (with-daemon (fn [_]
                 (let [{:keys [outcome settlement in-progress?]}
                       (d/discard-outcome fork)]
                   (when (and (= :lost outcome)
                              (or in-progress? (not= :discarded (:op settlement))))
                     (throw (ex-info (str "Fork " (:id fork) (if in-progress? " is being " " was ")
                                          (name (:op settlement)))
                                     {:type ::discard-refused :settlement settlement})))
                   (when (and (= :discarded outcome) settlement (not (:complete? settlement)))
                     (throw (ex-info (str "Discard of " (:id fork) " requires teardown recovery")
                                     {:type ::discard-recovery-required
                                      :fork/id (:id fork)
                                      :settlement settlement})))
                   :discarded))))

(defn- promise-watching-log
  "A Java promise delivered the first time `(pred snapshot entry)` is truthy for an
   append to `log-atom`. Auto-removes its watch on delivery. @-able at the REPL."
  [log-atom pred]
  (let [p (promise), wid (random-uuid)
        try! (fn [snap e] (when-not (realized? p) (when-let [v (pred snap e)] (deliver p v))))]
    ;; The bus log atom holds {:entries [...] :cursor n} (durable-cursor
    ;; bus) — watch the :entries vector.
    (add-watch log-atom wid
               (fn [_ _ old new]
                 (let [o (:entries old) n (:entries new)]
                   (try! n (when (> (count n) (count o)) (peek n))))))
    (doseq [e (:entries @log-atom) :while (not (realized? p))]
      (try! (:entries @log-atom) e))
    (threads/future (try @p (finally (remove-watch log-atom wid))))
    p))

(defn done
  "A promise that resolves when the fork's agent signals completion — by default a
   message carrying `:dvergr/proposal` (propose-merge!). `@(c/done f)` or
   `(deref (c/done f) ms default)`."
  [fork & {:keys [pred] :or {pred #(some? (:dvergr/proposal %))}}]
  (promise-watching-log (:log (:bus fork)) (fn [_ e] (when (and e (pred e)) e))))

(defn quiet
  "A promise that resolves once the fork's bus has been idle for `:idle-ms`
   (default 10000) — the robust 'the agent stopped' signal when it doesn't emit a
   formal proposal (most don't; `diff` is the real check)."
  [fork & {:keys [idle-ms] :or {idle-ms 10000}}]
  (let [log-atom (:log (:bus fork))
        p (promise), last-at (atom (System/currentTimeMillis)), wid (random-uuid)]
    (add-watch log-atom wid (fn [_ _ _ _] (reset! last-at (System/currentTimeMillis))))
    (threads/future
      (try
        (loop []
          (when-not (realized? p)
            (let [idle (- (System/currentTimeMillis) @last-at)]
              (if (>= idle idle-ms)
                (deliver p (:entries @log-atom))
                (do (Thread/sleep (max 100 (- idle-ms idle))) (recur))))))
        (finally (remove-watch log-atom wid))))
    p))

(defn submit-task!
  "Fork `room` and post `goal` to the fork's agent. Returns the fork Room — review
   with `diff`, land with `merge!`, drop with `discard!`, await with `quiet`/`done`."
  [room goal & {:keys [from] :or {from :repl}}]
  (let [f (fork room)]
    (post! f from (d/room-target f) goal)
    f))

;; ============================================================================
;; The spec, verbatim — symmetric with web / MCP / Telegram / TUI
;; ============================================================================

(defn invoke
  "Run any `dvergr.ops` operation by name against the running daemon.
   e.g. (c/invoke :room/diff {:room :boardroom}). The exact call-path the other
   surfaces use — see `(c/ops)` for the catalogue."
  [op args]
  (ops/invoke (current-daemon!) principal/local-principal op (or args {})))

(defn ops
  "The op catalogue: `{op-key :doc}` for every operation in the spec, by name."
  []
  (into (sorted-map) (map (fn [[k v]] [k (:doc v)]) (ops/operations))))

;; ============================================================================
;; Durable identity — the roster (distinct from live agents)
;; ============================================================================

;; RF5 S3: actor identity is global — it lives in the system-db, not the
;; per-room chat-db `with-ctx` hands over. We keep the `with-ctx` wrapper for
;; the daemon-presence guard (the client is a daemon operator), but resolve the
;; conn from system-db.
(defn actors
  "Actors in the durable table. Filter kwargs: :kind :status :skill."
  [& kvs]
  (with-daemon (fn [_] (apply actors/list-actors (sdb/get-conn) kvs))))

(defn actor
  "Actor record by id, or nil."
  [id]
  (with-daemon (fn [_] (actors/lookup (sdb/get-conn) id))))

(defn register-actor!
  "Persist a durable actor row (identity in the roster — NOT a live agent; use
   `spawn` for that). opts {:id …, :kind :agent|:human, …}. Default :agent."
  [opts]
  (with-daemon (fn [_]
                 (if (= :human (:kind opts))
                   (actors/spawn-human! (sdb/get-conn) opts)
                   (actors/spawn-agent! (sdb/get-conn) opts)))))

(defn dismiss-actor!
  "Flag an actor as :retired."
  [id]
  (with-daemon (fn [_] (actors/dismiss! (sdb/get-conn) id))))

;; ============================================================================
;; Operating the daemon — system verbs (distinct from the room programming model)
;; ============================================================================

(defn daemon-info
  "Status summary of the running daemon."
  []
  (with-daemon (fn [daem]
                 {:status              @(:status daem)
                  :global-room         (or (:global-room-slug (:config daem)) "boardroom")})))

(defn dispatch
  "Pick an actor for `skill` and route `task` through its transport. See
   dvergr.orchestration.skills/dispatch!."
  [skill task & {:keys [room-id from-actor] :or {room-id :boardroom}}]
  ;; RF5 S3: actors AND the task ledger both live in the global system-db, so
  ;; dispatch! runs on ONE conn — the actor-pick and the task write are coherent
  ;; again (resolving the S3a split). The bound ctx is still needed for the
  ;; transport (it posts the task into the room).
  (with-daemon (fn [_]
                 (skills/dispatch! (sdb/get-conn) skill
                                   (cond-> {:task task :room-id room-id}
                                     from-actor (assoc :from-actor from-actor))))))

(defn list-tasks
  "Human task-ledger entries (filters: :actor-id, :status)."
  [& kvs]
  (apply tasks/list-tasks (sdb/get-conn) kvs))

(defn accept-task!   [task-id]        (tasks/accept!   (sdb/get-conn) task-id))
(defn complete-task! [task-id result] (tasks/complete! (sdb/get-conn) task-id result))
(defn ignore-task!   [task-id]        (tasks/ignore!   (sdb/get-conn) task-id))
