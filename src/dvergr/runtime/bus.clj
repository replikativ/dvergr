(ns dvergr.runtime.bus
  "A room's message log as an indexed history, with routing views.

   `post!` makes a message durable when the bus carries a durability hook
   (rooms with a store: durability BEFORE visibility, group commit), then
   appends it to the session history. Log order = append order = post order.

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

   Readers never block producers. By topic namespace, `tick` reads only the newest
   message (`latest`), `source` and `telemetry` read vectors of the newest 8
   and 32 (`take-latest`); everything else reads every message. Override
   with `(subscribe! bus topic {:policy …})`.

   The bus retains the full session history and admitted ids. Readers pull
   from an immutable snapshot shared with the owning world. Only the wakeup
   is coalesced, never the history.

   A body must never call `post!` (it blocks on the store and the commit
   lock): use `dvergr.discourse/post`, which runs it through `spindel/blocking`."
  (:require [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.host :as host]
            [replikativ.logging :as log]))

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
           [;; the owning world
            world
            ;; Host history and its last snapshot in the world. The two
            ;; share the same persistent vector, including across a fork.
            journal
            snapshot
            ;; entries the log starts with, before live events (a `:none` fork's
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
            durable-id-snapshot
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
            ;; id -> the outstanding commit promise or :committed (M6).
            ;; Never retain completed promises with the session history.
            ids
            ;; the relay to the peer bus, nil without one: atom of {:pos p
            ;; :target bus :tag m}, `:pos` the position after the last message
            ;; it handed over, so a relay restarted after its room's runtime was
            ;; stopped (a refused fork merge, F5) resumes there
            relay])

(defn- in-bus-world
  "Call `f` with the bus's world bound for host-created positions (a body
   creates them in its own run)."
  [bus f]
  (spindel/with-world (:world bus) (f)))

(defn- window
  "The last n matches since offset, in order. Stop scanning at the nth
   match so a latest reader need not copy a skipped prefix."
  [entries offset pred n]
  (loop [i (dec (count entries)) found ()]
    (if (or (< i offset) (= n (count found)))
      (vec found)
      (let [m (nth entries i)]
        (recur (dec i) (if (pred m) (conj found m) found))))))

(defn- cursor [bus offset pred n one?]
  (let [{:keys [world journal snapshot]} bus]
    (in-bus-world
     bus
     #(spindel/aseq [i offset]
                    (loop [i i]
                      ;; Read the gate before checking the log. A concurrent
                      ;; commit either shows up here or settles this gate.
                      ;; An inherited cursor may only read its fork's cut.
                      (let [{:keys [changed] :as cut} @snapshot
                            {:keys [entries closed?]} (if (identical? world (spindel/processing-world))
                                                        @journal cut)
                            end (count entries)]
                        (cond
                          (< i end)
                          (if pred
                            (let [xs (window entries i pred n)]
                              (if (seq xs)
                                [(if one? (peek xs) xs) end]
                                (recur end)))
                            [(nth entries i) (inc i)])
                          closed? nil
                          :else (do (spindel/await changed) (recur i)))))))))

(defn start-position
  "Read from the first session event, skipping inherited history."
  [bus]
  (cursor bus (count (:history bus)) nil nil nil))

(defn- end-offset [bus] (count (:entries @(:journal bus))))

(defn tail-position
  "A position at the bus's tail: a reader there sees every message appended
   after it."
  [bus]
  (cursor bus (end-offset bus) nil nil nil))

(declare post!)

(defn- relay-fault! [relay msg error]
  (let [fault {:message-id (:id msg) :tag (:tag @relay) :error (ex-message error)}]
    (swap! relay assoc :state :failed :fault fault)
    (log/warn ::relay-failed nil fault)
    (when-let [[_ callback] (:on-fault @relay)]
      (try (callback fault)
           (catch Exception e
             (log/warn ::relay-fault-callback-failed {:error (ex-message e)}))))))

(defn- forward! [relay target tag msg next]
  (try
    (post! target (merge tag msg))
    ;; Include the target's queued wakeup in the handoff.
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
   waiting at the tail, `:forwarding` means a handoff is in progress,
   `:stopped` means the relay's task joined, and `:failed` carries its last
   `:fault` until restarted. Subscriber positions
   are independent of this health. A completed world reports `:closed`."
  [bus]
  (let [closed? (or (:closed? @(:journal bus)) (spindel/complete? (:world bus)))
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
  "Construct a Bus: a session log in the world `:ctx`.

   Options:
     :ctx             — the owning world (required)
     :durable-append! — optional (fn [msg]); called by post! BEFORE the
                        message becomes visible anywhere. Rooms pass a
                        store append here (idempotent by :id at the
                        store layer). A throw fails the post loudly.
     :durable-append-batch! — optional (fn [msgs]) → statuses (group commit)
     :durable-id-snapshot — (fn [msgs]) → ID predicate over the pre-write store.
                        Required to recover lost batch acknowledgements as
                        inserts. Without evidence, duplicates stay duplicates.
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
  [{:keys [ctx durable-append! durable-append-batch! durable-id-snapshot history relay-to relay-tag spawn]}]
  (assert ctx ":ctx (the owning world) is required")
  (let [history (vec history)
        journal (atom {:entries history})
        snapshot (spindel/with-world ctx
                   (spindel/atom {:entries history :changed (spindel/deferred ctx)}))
        b (->Bus ctx journal snapshot history durable-append! durable-append-batch! durable-id-snapshot
                 (atom []) (java.util.concurrent.locks.ReentrantLock.) (atom [])
                 (java.util.concurrent.atomic.AtomicBoolean. false)
                 (atom (zipmap (keep :id history) (repeat :committed)))
                 (when relay-to
                   (atom {:target relay-to :tag (or relay-tag {})
                          :state :stopped :forwarded 0})))]
    (when relay-to
      (swap! (:relay b) assoc :pos (start-position b))
      (start-relay! b (or spawn (fn [f] (in-bus-world b f)))))
    b))

;; ============================================================================
;; Posting
;; ============================================================================

(defn- stamp [msg]
  (recipients msg)
  (cond-> msg
    (and (map? msg) (nil? (:id msg))) (assoc :id (random-uuid))))

(defn- ensure-open! [{:keys [world journal]}]
  (when (or (:closed? @journal) (spindel/released? world) (spindel/sealed? world))
    (throw (ex-info "Room log closed" {:type ::closed}))))

(defn- reserve!
  "Claim a new id or return the earlier claim. A retry during a durable
   write shares its outcome, including failure."
  [bus msg claim]
  (when-let [id (when (map? msg) (:id msg))]
    (let [[before _] (swap-vals! (:ids bus) #(if (contains? % id) % (assoc % id claim)))]
      (get before id))))

(defn- committed! [bus msg]
  (when-let [id (when (map? msg) (:id msg))]
    (swap! (:ids bus) assoc id :committed)))

(defn- forget-id!
  "A post that failed leaves no id behind: a retry under the same id is
   admitted."
  [bus msg]
  (when-let [id (when (map? msg) (:id msg))]
    (swap! (:ids bus) dissoc id))
  nil)

(defn- durable-statuses
  "Persist `msgs` in order: one write through `durable-append-batch!` when the
   bus has it; one status per message (nil without a durability hook). A
   failed batch is retried message by message, so one bad message fails
   only itself. A message the batch failed is retried only when no later one
   of the batch was written: retried after a later message, it would be
   durable after it, out of post order; it fails instead.

   A lost acknowledgement can hide a committed prefix. Under the room's
   single writer, only IDs absent from the pre-write snapshot can be
   attributed to this batch. An empty live log says nothing about history."
  [bus msgs]
  (let [one (fn [m] (try (if-let [append! (:durable-append! bus)]
                           (append! m)
                           ;; a bus with only the batch hook writes one
                           ;; message as a batch of one, never skipping it
                           (when-let [batch! (:durable-append-batch! bus)]
                             (let [statuses (batch! [m])]
                               (if (= 1 (count statuses)) (first statuses) :failed))))
                         (catch Throwable t t)))
        failed? (fn [s] (or (= :failed s) (false? s) (instance? Throwable s)))]
    (if-let [batch! (and (next msgs) (:durable-append-batch! bus))]
      (let [prior (when-let [snapshot (:durable-id-snapshot bus)] (snapshot msgs))
            reported (try (vec (batch! msgs)) (catch Throwable _ nil))
            statuses (if (= (count reported) (count msgs))
                       reported
                       (vec (repeat (count msgs) :failed)))
            ;; On an ambiguous batch, recover *all* attributable inserts
            ;; before computing the retry boundary. A transient or historical
            ;; duplicate cannot make an earlier retry out of order.
            after (when (and prior (some failed? statuses))
                    (try ((:durable-id-snapshot bus) msgs) (catch Exception _ nil)))
            statuses (if after
                       (mapv (fn [m s]
                               (if (failed? s)
                                 (try (if (after (:id m))
                                        (if (prior (:id m)) :duplicate ::written)
                                        s)
                                      (catch Exception _ s))
                                 s))
                             msgs statuses)
                       statuses)
            last-written (reduce-kv (fn [acc i s]
                                      (if (or (failed? s) (nil? s) (= :duplicate s)) acc i))
                                    -1 statuses)]
        (mapv (fn [i msg s]
                (if (and (failed? s) (> i last-written))
                  (let [result (one msg)]
                    (if (and (= :duplicate result) prior)
                      (try (if (prior (:id msg)) :duplicate ::written)
                           (catch Exception e e))
                      result))
                  ;; A reported duplicate may belong to a concurrent writer.
                  s))
              (range) msgs statuses))
      (mapv one msgs))))

(defn- refresh! [{:keys [world journal snapshot]}]
  ;; Run in the owning world. Clear the scheduled bit as we take the
  ;; snapshot: later commits schedule another turn. No reader holds a lock.
  (let [[{:keys [scheduled? entries closed?]} _] (swap-vals! journal dissoc :scheduled?)]
    (when scheduled?
      (let [changed (:changed @snapshot)]
        (reset! snapshot {:entries entries :closed? closed?
                          :changed (when-not closed? (spindel/deferred world))})
        (spindel/deliver! changed true)))))

(defn- wake! [{:keys [world journal] :as bus}]
  ;; A host handoff can throw after enqueue. Only the first refresh
  ;; observing the scheduled bit does work, so retrying the wakeup once
  ;; is safe even for an already parked reader. Never retry the write.
  (loop [retry? true]
    (when-let [error (try (spindel/send-world! world #(refresh! bus))
                          (catch Exception e e))]
      (if (and retry? (not (spindel/released? world)) (not (spindel/sealed? world)))
        (recur false)
        (do (swap! journal dissoc :scheduled?)
            (log/warn ::wakeup-failed {:error error}))))))

(defn- update-log! [{:keys [journal] :as bus} f]
  (let [[before _] (swap-vals! journal
                               (fn [s]
                                 (when (:closed? s)
                                   (throw (ex-info "Room log closed" {:type ::closed})))
                                 (assoc (f s) :scheduled? true)))]
    (when-not (:scheduled? before) (wake! bus))))

(defn- publish!
  "Append to the log before scheduling a wakeup, without waiting for a
   reader or the world's gate under the commit lock."
  [bus msg]
  (update-log! bus #(update % :entries conj msg)))

(defn close!
  "End readers after the last entry. Call after quiescing producers."
  [bus]
  (update-log! bus #(assoc % :closed? true)))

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
          ;; A subvec alone would retain every old batch and its promises.
          (swap! (:pending bus) #(into [] (subvec % (count batch))))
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
                  :else
                  (let [outcome (if (= :duplicate status)
                                  :duplicate
                                  (try (publish! bus msg) :published
                                       (catch Throwable t t)))]
                    (committed! bus msg)
                    (deliver done outcome)))))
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
                           (log/error ::commit-failed {:error (ex-message t)})))
                    (.set scheduled false)
                    ;; a post admitted after the commit found nothing pending,
                    ;; but before the flag was cleared, saw it set: take it
                    (when (and (seq @(:pending bus)) (.compareAndSet scheduled false true))
                      (recur)))))))
  nil)

(defn enqueue-all!
  "Admit the posts together, in order. A committed id is acknowledged
   immediately. A pending duplicate shares the original commit promise."
  [bus msgs]
  (ensure-open! bus)
  (let [msgs (mapv stamp msgs)
        pending (:pending bus)]
    ;; Make the promise available to the committer before a concurrent
    ;; retry can call await-post! on it. Never hold this lock over I/O.
    (locking pending
      (let [[fresh dones]
            (reduce (fn [[fresh dones] msg]
                      (let [done (promise)
                            prior (reserve! bus msg done)]
                        (cond
                          (= :committed prior) [fresh (conj dones (deliver done :duplicate))]
                          prior [fresh (conj dones prior)]
                          :else [(conj fresh [msg done]) (conj dones done)])))
                    [[] []] msgs)]
        (swap! pending into fresh)
        dones))))

(defn enqueue!
  "Admit one post and return its commit promise for await-post!."
  [bus msg]
  (first (enqueue-all! bus [msg])))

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

(defn pending-id?
  "Whether an admitted id still has an outstanding commit promise."
  [bus id]
  (let [claim (get @(:ids bus) id)]
    (and (some? claim) (not= :committed claim))))

(defn start-post!
  "Start the committer for an enqueued post even if nobody waits."
  [bus done]
  (when-not (realized? done) (schedule-commit! bus)))

(defn await-post!
  "Wait until the post behind `done` is durable and on the log: throws when
   its durable append failed. The commit runs on the committer; an
   interrupted wait (a cancelled poster) stops waiting, while the commit
   goes on for every poster of the batch. Omit bus only after start-post!."
  ([bus done]
   (start-post! bus done)
   (await-post! done))
  ([done]
   (let [outcome @done]
     (when (instance? Throwable outcome) (throw outcome))
     nil)))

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
   has committed is acknowledged at once (M6). Concurrent retries share
   the pending write and see its failure if it fails.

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
    (let [msg (stamp msg)
          prior (locking (:pending bus)
                  (ensure-open! bus)
                  (if-let [claim (reserve! bus msg :committed)]
                    claim
                    (try (publish! bus msg)
                         (catch Throwable t (forget-id! bus msg) (throw t)))))]
      (when (and prior (not= :committed prior))
        (await-post! bus prior))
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
   durable parent persists imported messages through its ordered committer.
   A retry shares pending posts and skips committed ids."
  [bus entries]
  (let [history (mapv #(if (instance? clojure.lang.IObj %)
                         (vary-meta % assoc ::history true)
                         %) entries)]
    (if (or (:durable-append! bus) (:durable-append-batch! bus))
      (doseq [done (enqueue-all! bus history)] (await-post! bus done))
      (post-many! bus history)))
  nil)

;; ============================================================================
;; Reading
;; ============================================================================

(defrecord Subscription [bus topic position policy])

;; A Bus holds its world (a large array); print compact summaries.
(defmethod print-method Bus [^Bus b ^java.io.Writer w]
  (.write w (str "#Bus{:log " (end-offset b) "}")))

(defmethod print-method Subscription [^Subscription s ^java.io.Writer w]
  (.write w (str "#Subscription{:topic " (pr-str (:topic s)) "}")))

(defn filtered
  "A view of `position`: the live messages (not history) for which
   `(pred msg)` is truthy. Created in the running body, else in the bus's
   world."
  [bus position pred]
  (in-bus-world bus #(spindel/filter (fn [m] (and (map? m) (not (history? m)) (pred m))) position)))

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
         pred #(and (map? %) (not (history? %)) (topic-matches? topic %))
         start (end-offset bus)
         view (cond
                (= :all policy) (filtered bus (cursor bus start nil nil nil) pred)
                (= :latest policy) (cursor bus start pred 1 true)
                (and (vector? policy) (= :take-latest (first policy)) (pos-int? (second policy)))
                (cursor bus start pred (second policy) false)
                :else (throw (ex-info "Unknown reader policy" {:policy policy})))]
     (log/debug ::subscribe {:topic topic})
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
  "Full session history, including inherited entries. Remains readable
   after the owning world is released."
  [bus]
  (:entries @(:journal bus)))
