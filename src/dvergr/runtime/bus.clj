(ns dvergr.runtime.bus
  "A room's message log as one spindel v2 stream, with routing views.

   `post!` makes a message durable when the bus carries a durability hook
   (rooms with a store: durability BEFORE visibility, group commit), then
   appends it to the bus's stream. Log order = append order = post order.

   Readers hold positions. A position is a value: `(spindel/await p)` in a body,
   or `(spindel/value p)` on the host, returns `[msg next-position]` (nil at the
   end). Reading consumes nothing, so every reader sees every message it
   reaches, once, in log order; there is no pump, no fan-out topology and no
   redelivery.

   `subscribe!` returns a position on a filtered view starting at the tail:

     [:to   <participant-id>]  — messages addressed to the participant: `:to`
                                 it, or naming it among the multicast
                                 recipients (`:metadata {:dvergr/recipients}`)
     [:to   nil]               — broadcast: `:to nil` and no recipients
     [:type <tag>]             — messages whose `:type` is `tag`

   Reader policies replace the old buffers (no producer ever blocks): by the
   tag namespace of a `[:type …]` topic, `tick` reads only the newest
   message (`latest`), `source` and `telemetry` read vectors of the newest 8
   and 32 (`take-latest`); everything else reads every message. Override
   with `(subscribe! bus topic {:policy …})`.

   The bus keeps a position at the stream's start, so `log` returns the full
   history.

   A body must never call `post!` (it blocks on the store and the commit
   lock): use `dvergr.discourse/post`, which runs it through `spindel/blocking`."
  (:require [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.seq :as spindel-seq]
            [taoensso.telemere :as tel]))

;; ============================================================================
;; Routing
;; ============================================================================

(defn recipients
  "The routing keys of one immutable envelope. Explicit multicast uses
   :metadata {:dvergr/recipients #{actor ...}} with :to nil; it is NOT broadcast.
   Validate before durability, so a bad address cannot reach the log."
  [msg]
  (if (and (map? (:metadata msg)) (contains? (:metadata msg) :dvergr/recipients))
    (let [targets (get-in msg [:metadata :dvergr/recipients])]
      (when-not (and (nil? (:to msg)) (set? targets) (seq targets)
                     (every? keyword? targets))
        (throw (ex-info "Multicast requires :to nil and distinct keyword recipients"
                        {:type ::invalid-recipients})))
      (sort-by str targets))
    [(:to msg)]))

(defn history?
  "True for a log entry absorbed as history (`append-log!`): on record, never
   delivered to live readers."
  [msg]
  (boolean (::history (meta msg))))

(defn topic-matches?
  "Whether `msg` belongs to `topic` ([:to id] / [:type tag])."
  [[dim value :as topic] msg]
  (case dim
    :to (let [targets (get-in msg [:metadata :dvergr/recipients])]
          (if (nil? value)
            (and (nil? (:to msg)) (nil? targets))
            (or (= value (:to msg)) (contains? targets value))))
    :type (= value (:type msg))
    (throw (ex-info "Unknown topic dimension"
                    {:topic topic :supported #{:to :type}}))))

(defn- default-policy
  "The reader policy of `topic`: by the tag namespace of a [:type …] topic."
  [[dim value]]
  (if (and (= :type dim) (keyword? value))
    (case (or (namespace value) (name value))
      "tick" :latest
      "source" [:take-latest 8]
      "telemetry" [:take-latest 32]
      :all)
    :all))

;; ============================================================================
;; Bus
;; ============================================================================

(defrecord Bus
           [;; the owning v2 world
            world
            ;; the log: a v2 stream in `world`
            stream
            ;; a position at the stream's start: `log` reads the history from it
            root
            ;; entries the log starts with, before the stream (a `:none` fork's
            ;; copy of its parent's log at the fork point: on record, never
            ;; delivered)
            history
            ;; optional (fn [msg]) called by post! BEFORE the message becomes
            ;; visible — the durability-first hook (rooms pass a store append).
            ;; A throw here fails the post loudly; nothing is half-delivered.
            durable-append!
            ;; optional (fn [msgs]) → one status per message: several posts in one
            ;; durable write (group commit, see `post!`)
            durable-append-batch!
            ;; group commit: posts admitted but not yet durable and on the log, in
            ;; post order, and the lock one committer at a time holds
            pending
            ^java.util.concurrent.locks.ReentrantLock commit-lock
            ;; the batch being committed (taken from `pending`, not yet published):
            ;; with `pending`, every post admitted but not yet on the log
            committing
            ;; whether a commit task for this bus is scheduled on the committer
            ;; (`schedule-commit!`)
            ^java.util.concurrent.atomic.AtomicBoolean commit-scheduled
            ;; the ids admitted to this bus: on the log (history included),
            ;; pending or being committed. A post whose id is here is a
            ;; duplicate (M6), with or without a store
            ids
            ;; memo of the walk from `root`: {:pos p :entries [...]}, starting
            ;; with `history`
            log-cache
            ;; the relay to the peer bus, nil without one: atom of {:pos p
            ;; :target bus :tag m}, `:pos` the position after the last message
            ;; it handed over, so a relay restarted after its room's runtime was
            ;; stopped (a refused fork merge, F5) resumes there
            relay])

(defn- in-bus-world
  "Call `f` with the bus's world bound for host-created positions (a body
   creates them in its own run)."
  [bus f]
  (binding [spindel/*world* (:world bus)] (f)))

(defn tail-position
  "A position at the bus's tail: a reader there sees every message appended
   after it."
  [bus]
  (spindel/position (:stream bus)))

(declare post!)

(defn- relay-fault! [relay msg error]
  (let [fault {:message-id (:id msg) :tag (:tag @relay) :error (ex-message error)}]
    (swap! relay assoc :state :failed :fault fault)
    (tel/log! {:level :warn :id ::relay-failed :data fault})
    (when-let [[_ callback] (:on-fault @relay)]
      (try (callback fault)
           (catch Exception e
             (tel/log! {:level :warn :id ::relay-fault-callback-failed
                        :data {:error (ex-message e)}}))))))

(defn- forward! [relay target tag msg next]
  (try
    (post! target (merge tag msg))
    ;; Include the target's queued stream append in the handoff.
    (spindel/host-call! (:world target) (constantly nil))
    (swap! relay #(-> % (assoc :pos next :state :idle) (update :forwarded inc)))
    true
    (catch InterruptedException e (throw e))
    (catch Exception e
      (relay-fault! relay msg e)
      false)))

(defn- start-relay! [bus spawn]
  (let [relay (:relay bus)
        generation (Object.)
        [previous _] (swap-vals! relay
                                 #(if (#{:stopped :failed} (:state %))
                                    (-> % (assoc :state :idle :generation generation) (dissoc :fault))
                                    %))]
    (when (#{:stopped :failed} (:state previous))
      (let [{start :pos target :target tag :tag} previous
            task (try
                   (spawn
                    #(spindel/task
                      (loop [position start]
                        (when-let [[msg next] (spindel/await position)]
                          (if (history? msg)
                            (do (swap! relay assoc :pos next) (recur next))
                            (do
                              (swap! relay assoc :state :forwarding)
                              (when (host/blocking (forward! relay target tag msg next))
                                (recur next))))))))
                   (catch Throwable t
                     (swap! relay assoc :state :stopped)
                     (throw t)))]
        (spindel/on-joined task
                           #(swap! relay (fn [state]
                                           (if (and (identical? generation (:generation state))
                                                    (not= :failed (:state state)))
                                             (assoc state :state :stopped)
                                             state))))))))

(defn restart-relay!
  "Resume a failed or stopped room relay from its last acknowledged
   position. `spawn` creates the task in the owning room scope, as for
   `create-bus`. An already running relay is left in place. Host only."
  [bus spawn]
  (when (and (:relay bus) (not (spindel/complete? (:world bus))))
    (start-relay! bus spawn))
  nil)

(defn on-relay-fault!
  "Install the callback for this bus's relay, or return nil if it has none.
   Calls `f` on the relay's host worker with the same fault data as `health`.
   Returns a zero-argument withdrawal for this exact callback registration."
  [bus f]
  (when-let [relay (:relay bus)]
    (let [token (Object.)]
      (swap! relay assoc :on-fault [token f])
      #(swap! relay (fn [state]
                      (if (identical? token (first (:on-fault state)))
                        (dissoc state :on-fault)
                        state))))))

(defn health
  "Snapshot of the bus and its relay, without demanding any subscriber.
   `:pending-posts` counts posts awaiting or undergoing durable commit.
   Relay `:forwarded` counts acknowledged live messages. `:idle` means
   waiting at the stream, `:forwarding` means a handoff is in progress,
   `:stopped` means the relay's task joined, and `:failed` carries its last
   `:fault` until restarted. Subscriber positions
   are independent of this health. A completed world reports `:closed`."
  [bus]
  (let [closed? (spindel/complete? (:world bus))
        {:keys [state forwarded fault]} (some-> (:relay bus) deref)
        pending @(:pending bus)
        committing @(:committing bus)]
    {:state (if closed? :closed :open)
     :pending-posts (count (into (set (map second pending)) (map second committing)))
     :relay (when state
              (cond-> {:state (if closed? :closed state) :forwarded forwarded}
                (and fault (not closed?)) (assoc :fault fault)))}))

(defn relay-target
  "The destination captured when this bus was created, if it relays."
  [bus]
  (some-> (:relay bus) deref :target))

(defn create-bus
  "Construct a Bus: a stream in the world `:ctx`.

   Options:
     :ctx             — the owning world (required)
     :durable-append! — optional (fn [msg]); called by post! BEFORE the
                        message becomes visible anywhere. Rooms pass a
                        store append here (idempotent by :id at the
                        store layer). A throw fails the post loudly.
     :durable-append-batch! — optional (fn [msgs]) → statuses (group commit)
     :history         — entries the log starts with, never delivered (a
                        `:none` fork's copy of its parent's log)
     :relay-to        — another Bus to mirror every message into
                        (typically the daemon-wide peer-bus), with
                        `:relay-tag` merged *underneath* (the original's
                        fields win)
     :relay-tag       — e.g. `{:dvergr/origin <room-id> :dvergr/scope :room}`
     :spawn           — (fn [f]) runs `f`, which creates the relay task, in
                        the owning room's scope (`dvergr.runtime.room-scope`);
                        default: the root scope of `:ctx`"
  [{:keys [ctx durable-append! durable-append-batch! history relay-to relay-tag spawn]}]
  (assert ctx ":ctx (the owning world) is required")
  (let [s (spindel/stream ctx)
        root (spindel/position s)
        history (vec history)
        b (->Bus ctx s root history durable-append! durable-append-batch!
                 (atom []) (java.util.concurrent.locks.ReentrantLock.) (atom [])
                 (java.util.concurrent.atomic.AtomicBoolean. false)
                 (atom (into #{} (keep :id) history))
                 (atom {:pos root :entries history})
                 (when relay-to
                   (atom {:pos root :target relay-to :tag (or relay-tag {})
                          :state :stopped :forwarded 0})))]
    (when relay-to
      (start-relay! b (or spawn (fn [f] (in-bus-world b f)))))
    b))

;; ============================================================================
;; Posting
;; ============================================================================

(defn- stamp [msg]
  (recipients msg)
  (cond-> msg
    (and (map? msg) (nil? (:id msg))) (assoc :id (random-uuid))))

(defn- admit-id!
  "Admit `msg`'s id (M6): true when it is new to the bus, false when the id
   is already on the log, pending or being committed (a duplicate: it is
   acknowledged and not appended again). A message without an id (not a
   map) is always admitted."
  [bus msg]
  (if-let [id (when (map? msg) (:id msg))]
    (let [[before _] (swap-vals! (:ids bus) conj id)]
      (not (contains? before id)))
    true))

(defn- forget-id!
  "A post that failed leaves no id behind: a retry under the same id is
   admitted."
  [bus msg]
  (when-let [id (when (map? msg) (:id msg))]
    (swap! (:ids bus) disj id))
  nil)

(defn- durable-statuses
  "Persist `msgs` in order: one write through `durable-append-batch!` when the
   bus has it; one status per message (nil without a durability hook). A
   failed batch is retried message by message, so one bad message fails
   only itself. A message the batch failed is retried only when no later one
   of the batch was written: retried after a later message, it would be
   durable after it, out of post order; it fails instead.

   A batch that threw may have written some of its messages before it threw:
   their retry reads them back as `:duplicate`. Admission keeps an id from
   being admitted twice in this process, so such a duplicate was written by
   this batch: its status is `::written` (published like an insert)."
  [bus msgs]
  (let [one (fn [m] (try (if-let [append! (:durable-append! bus)]
                           (append! m)
                           ;; a bus with only the batch hook writes one
                           ;; message as a batch of one, never skipping it
                           (when-let [batch! (:durable-append-batch! bus)]
                             (first (batch! [m]))))
                         (catch Throwable t t)))
        failed? (fn [s] (or (= :failed s) (false? s) (instance? Throwable s)))]
    (if-let [batch! (and (next msgs) (:durable-append-batch! bus))]
      (let [statuses (try (vec (batch! msgs)) (catch Throwable _ nil))]
        (if (and statuses (= (count statuses) (count msgs)))
          ;; keep what the batch wrote: retrying a written message would read
          ;; it back as a duplicate and never publish it
          (let [last-written (reduce-kv (fn [acc i s] (if (failed? s) acc i)) -1 statuses)]
            (into [] (map-indexed (fn [i [m s]] (if (and (failed? s) (> i last-written)) (one m) s)))
                  (map vector msgs statuses)))
          ;; the batch threw: nothing of it is known written, and what it did
          ;; write comes back as a duplicate
          (mapv #(let [s (one %)] (if (= :duplicate s) ::written s)) msgs)))
      (mapv one msgs))))

(defn- publish!
  "Make one message visible: append it to the stream, a host item of the
   bus's world (run at once when the world is free or this thread is
   processing it, else queued in order; a later host read of the world sees
   it). Never waits for the world, so a committer holding the commit lock
   cannot deadlock with a slice. From a body or callback of another world it
   is sent (`send-world!`)."
  [bus msg]
  (let [w (:world bus) s (:stream bus)
        current (spindel/processing-world)]
    (if (and current (not (identical? current w)))
      (spindel/send-world! w #(spindel/append! s msg))
      (spindel/append! s msg))
    nil))

(defn- commit-pending!
  "Commit and publish every admitted post, in order, as one durable write;
   one committer at a time (a later batch waits for the earlier one, so
   batches publish in post order). Runs only on the committer
   (`schedule-commit!`), never on a poster's thread: a poster that is
   cancelled (its thread interrupted) cannot interrupt a commit that also
   carries other posters' messages."
  [bus]
  (let [^java.util.concurrent.locks.ReentrantLock lock (:commit-lock bus)]
    (.lock lock)
    (try
      ;; Recorded as being committed BEFORE it leaves `pending`, and cleared
      ;; only after it is published: an admitted message is always in
      ;; `pending`, `committing` or the log (`admitted`, then the log, finds it).
      ;; Only the committer, under this lock, removes from `pending`.
      (let [batch @(:pending bus)]
        (when (seq batch)
          (reset! (:committing bus) batch)
          (swap! (:pending bus) #(subvec % (count batch)))
          (try
            (let [msgs (mapv first batch)
                  statuses (durable-statuses bus msgs)
                  fail! (fn [msg done error] (forget-id! bus msg) (deliver done error))]
              (doseq [[[msg done] status] (map vector batch statuses)]
                (cond
                  (instance? Throwable status) (fail! msg done status)
                  (or (= :failed status) (false? status))
                  (fail! msg done (ex-info "Durable bus append failed"
                                           {:type :bus/durable-append-failed
                                            :message-id (:id msg)}))
                  ;; Durable before this process admitted it (the id is in
                  ;; the store from an earlier run): acknowledged, not
                  ;; appended again (M6).
                  (= :duplicate status) (deliver done :duplicate)
                  :else (deliver done (try (publish! bus msg) :published
                                           (catch Throwable t t))))))
            (finally
              (reset! (:committing bus) [])
              ;; every poster of the batch is answered, whatever failed above
              (doseq [[msg done] batch]
                (when (deliver done (ex-info "Bus commit failed"
                                             {:type :bus/commit-failed :message-id (:id msg)}))
                  (forget-id! bus msg)))))))
      (finally (.unlock lock)))))

;; The committer: commits run on threads of their own, never on a poster's.
;; Nothing cancels or interrupts them; each commit task ends when its bus has
;; nothing pending.
(defonce ^:private ^java.util.concurrent.ExecutorService committer
  (java.util.concurrent.Executors/newThreadPerTaskExecutor
   (-> (Thread/ofVirtual) (.name "dvergr-bus-commit-" 0) (.factory))))

(defn- schedule-commit!
  "Make sure a commit task runs for `bus` until nothing is pending: at most
   one per bus (the commit lock orders batches anyway)."
  [bus]
  (let [^java.util.concurrent.atomic.AtomicBoolean scheduled (:commit-scheduled bus)]
    (when (.compareAndSet scheduled false true)
      (.execute committer
                ^Runnable
                (fn []
                  (loop []
                    (try (commit-pending! bus)
                         (catch Throwable t
                           (tel/log! {:level :error :id ::commit-failed
                                      :data {:error (ex-message t)}})))
                    (.set scheduled false)
                    ;; a post admitted after the commit found nothing pending,
                    ;; but before the flag was cleared, saw it set: take it
                    (when (and (seq @(:pending bus)) (.compareAndSet scheduled false true))
                      (recur)))))))
  nil)

(defn enqueue!
  "Admit `msg` (stamped with an :id) for the next group commit and return the
   promise its outcome is delivered to. Admission order is post order. A
   duplicate id (M6) is acknowledged at once (`:duplicate`). The caller
   completes it with `await-post!`."
  [bus msg]
  (let [done (promise)
        msg (stamp msg)]
    (if (admit-id! bus msg)
      (swap! (:pending bus) conj [msg done])
      (deliver done :duplicate))
    done))

(defn enqueue-all!
  "Admit `msgs` for the next group commit as one step (no committer can take
   part of them before the rest are admitted); their promises, in order. A
   duplicate id is acknowledged at once, as for `enqueue!`."
  [bus msgs]
  (let [entries (mapv (fn [m] [(stamp m) (promise)]) msgs)
        admitted (filterv (fn [[m done]]
                            (or (admit-id! bus m)
                                (do (deliver done :duplicate) false)))
                          entries)]
    (swap! (:pending bus) into admitted)
    (mapv second entries)))

(defn admitted
  "The message with `id` among the posts admitted but not yet on the log
   (queued or being committed), or nil. Read this BEFORE the log: a message
   leaves these only after it is on the log."
  [bus id]
  ;; `pending` before `committing`: the committer records a batch as being
  ;; committed before it leaves `pending`, so read in this order no moment
  ;; misses it (the opposite order could read `committing` before the batch
  ;; arrived and `pending` after it left).
  (let [pending @(:pending bus)
        committing @(:committing bus)]
    (some (fn [[m _]] (when (= id (:id m)) m))
          (concat committing pending))))

(defn await-post!
  "Wait until the post behind `done` is durable and on the log: throws when
   its durable append failed. The commit runs on the committer; an
   interrupted wait (a cancelled poster) stops waiting, while the commit
   goes on for every poster of the batch."
  [bus done]
  (when-not (realized? done) (schedule-commit! bus))
  (let [outcome @done]
    (when (instance? Throwable outcome) (throw outcome))
    nil))

(defn quiesce!
  "Return once every post admitted so far is durable and on the log (or
   failed): what a caller holding the Room's admission lock needs to see a
   Room with no post in flight."
  [bus]
  ;; `pending` before `committing`, as in `admitted`
  (let [pending @(:pending bus)
        committing @(:committing bus)
        dones (map second (concat committing pending))]
    (when (seq dones)
      (schedule-commit! bus)
      (doseq [done dones] (deref done))))
  nil)

(defn post!
  "Post `msg` to the bus. Host only (a body uses `dvergr.discourse/post`).
   Returns nil once `msg` is durable (for a bus with a durability hook) and
   on the log.

   Every message is stamped with an `:id` (random-uuid) if it lacks one: every
   reader sees the same envelope with the same id. A post whose id the bus
   has already admitted is a duplicate (M6): it returns at once and is not
   appended again, with or without a store.

   Durability FIRST: for a room with a store the message is persisted before
   it is visible anywhere — a store failure fails the post loudly and nothing
   is half-delivered. Concurrent posts share one durable write (group
   commit): each is admitted in post order, one committer persists everything
   admitted in one write and appends it in that order."
  [bus msg]
  (host/refuse-in-body! "bus/post!" {})
  (if (or (:durable-append! bus) (:durable-append-batch! bus))
    (await-post! bus (enqueue! bus msg))
    ;; Nothing to make durable: on the log at once, without the commit lock.
    (let [msg (stamp msg)]
      (when (admit-id! bus msg)
        (try (publish! bus msg)
             (catch Throwable t (forget-id! bus msg) (throw t))))
      nil)))

(defn post-many!
  "Post a sequence of messages in order."
  [bus msgs]
  (doseq [m msgs] (post! bus m))
  nil)

(defn append-log!
  "Append entries to the bus's log as HISTORY (merge-as-history: the parent
   absorbs a fork's exchange into its record without re-firing live
   readers). Entries are marked via metadata (invisible to log readers); no
   view, relay or fold delivers them. Their ids count as on the log (M6). The
   carry for a branchless (`:isolation :none`) fork on merge; fork
   settlement proper is port step 5."
  [bus entries]
  (doseq [e entries]
    (when-let [id (when (map? e) (:id e))] (swap! (:ids bus) conj id))
    (publish! bus (if (instance? clojure.lang.IObj e)
                    (vary-meta e assoc ::history true)
                    e)))
  nil)

;; ============================================================================
;; Reading
;; ============================================================================

(defrecord Subscription [bus topic position policy])

;; A Bus holds its world (a large array); print compact summaries.
(defmethod print-method Bus [^Bus b ^java.io.Writer w]
  (.write w (str "#Bus{:log " (count (:entries @(:log-cache b))) "}")))

(defmethod print-method Subscription [^Subscription s ^java.io.Writer w]
  (.write w (str "#Subscription{:topic " (pr-str (:topic s)) "}")))

(defn filtered
  "A view of `position`: the live messages (not history) for which
   `(pred msg)` is truthy. Created in the running body, else in the bus's
   world."
  [bus position pred]
  (in-bus-world bus #(spindel-seq/afilter (fn [m] (and (map? m) (not (history? m)) (pred m))) position)))

(defn- newest-view
  "A view of the raw stream `position`: each read waits for a message
   matching `pred`, then takes every matching message already appended,
   keeping the newest `n` (a sliding window: a reader that falls behind skips
   the older ones). Yields the vector, or with `one?` its newest message."
  [bus position pred n one?]
  (let [pred (fn [m] (and (map? m) (not (history? m)) (pred m)))
        keep-n (fn [acc] (if (> (count acc) n) (subvec acc (- (count acc) n)) acc))
        out (fn [acc] (if one? (peek acc) acc))]
    (in-bus-world
     bus
     #(spindel/aseq [p position]
                    (when p
                      (loop [p p]
                        (when-let [[v nx] (spindel/await p)]
                          (if (pred v)
                            (loop [acc [v] nx nx]
                              (if (spindel/ready? nx)
                                (if-let [[v' nx'] (spindel/await nx)]
                                  (recur (if (pred v') (keep-n (conj acc v')) acc) nx')
                                  [(out acc) nil])
                                [(out acc) nx]))
                            (recur nx)))))))))

(defn subscribe!
  "Subscribe to `topic` from the tail. Returns a `Subscription` whose
   `:position` is the head of the filtered view (`[msg next]` per await).
   Opts: `:policy` — `:all`, `:latest` or `[:take-latest n]` (default by the
   topic's tag namespace, see the ns doc).

   Reading consumes nothing and there is nothing to unsubscribe: a reader
   stops by not reading on (cancel its task)."
  ([bus topic] (subscribe! bus topic nil))
  ([bus topic {:keys [policy]}]
   (topic-matches? topic {})            ; validates the topic
   (let [policy (or policy (default-policy topic))
         pred #(topic-matches? topic %)
         start (tail-position bus)
         view (cond
                (= :all policy) (filtered bus start pred)
                (= :latest policy) (newest-view bus start pred 1 true)
                (and (vector? policy) (= :take-latest (first policy)) (pos-int? (second policy)))
                (newest-view bus start pred (second policy) false)
                :else (throw (ex-info "Unknown reader policy" {:policy policy})))]
     (tel/log! {:level :debug :id ::subscribe :data {:topic topic}})
     (->Subscription bus topic view policy))))

(defn position-with!
  "`[position (f)]` with no post published in between: a position at the tail
   and what `f` reads (e.g. the store), so a reader that starts at the
   position and seeds from `(f)` sees every message once. Holds the commit
   lock: a durable message is on the log when the lock is free. Meant for a
   bus with a durability hook (its history is in the store); a bus without
   one has no history outside the log."
  [bus f]
  (let [^java.util.concurrent.locks.ReentrantLock lock (:commit-lock bus)]
    (.lock lock)
    (try [(tail-position bus) (f)]
         (finally (.unlock lock)))))

(defn log
  "The bus's full message log (vector), history included. Host only. Once
   the bus's world is released, the log read last (a room's close reads it
   before the release) stays readable: a closed fork room is reviewed by it
   (F11)."
  [bus]
  (let [cache (:log-cache bus)]
    (locking cache
      (let [{:keys [pos entries]} @cache]
        (loop [p pos acc (transient entries)]
          (let [r (try (when (spindel/ready? p) (spindel/value p))
                       (catch clojure.lang.ExceptionInfo e
                         (if (:spindel/released (ex-data e)) nil (throw e))))]
            (if r
              (recur (nth r 1) (conj! acc (nth r 0)))
              (let [entries (persistent! acc)]
                (reset! cache {:pos p :entries entries})
                entries))))))))
