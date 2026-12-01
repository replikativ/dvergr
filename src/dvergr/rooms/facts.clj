(ns dvergr.rooms.facts
  "One change feed per room: a signal bumped after every durable change its
   store records (a message, a Run, a tool call, an Attempt, a Scorecard, a
   ledger entry, a merge's collapse).

   The store is the room's boundary to the outside world, so this is a signal:
   views of the room's facts are computations that `track` it and re-read the
   store — progress, the Run tree, a dashboard — and consumers outside the
   room's world (MCP resource notifications, the simmis relay) hear of it
   through `watch!`, a host `observe!`. The feed says only that something
   changed; what changed is always read from the facts, so a view is a
   function of the store and never of the events.

   Like the room message signal (`dvergr.rooms.messages`) it lives in the
   room's world: created when the room registers, gone when the room closes.
   The store's listener (host code, on the committing thread) bumps it with
   `send-world!`."
  (:require [dvergr.room.registry :as rreg]
            [dvergr.room.store :as store]
            [dvergr.runtime.room-scope :as room-scope]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.incremental.interval :as iv]
            [taoensso.telemere :as tel]
            [dvergr.discourse :as discourse]))

;; room-id -> {:incarnation uuid :signal handle :store store :key listener-key
;;             :watchers {key watcher-task}}
;; One record per Room incarnation (a replacement gets its own), dropped when
;; the incarnation's scope ends (`room-scope/on-end!`) or the room unregisters.
(defonce ^:private feeds (atom {}))

(defn- feed-key [room] [::facts (:id room) (:incarnation room)])

(defn- stop-watcher!
  "Cancel a watcher's task (K1); a closed room's world has joined it."
  [task]
  (try (spindel/cancel-task! task) (catch Throwable _ nil)))

(defn- stop-feed!
  "Stop a feed record: its watchers and its store listener."
  [{:keys [store key watchers]}]
  (doseq [[_ w] watchers] (stop-watcher! w))
  (try (store/-unlisten! store key) (catch Throwable _ nil))
  nil)

(defn- drop-feed!
  "Stop and remove `room-id`'s record when it is still `incarnation`."
  [room-id incarnation]
  (let [[old _] (swap-vals! feeds #(if (= incarnation (:incarnation (get % room-id))) (dissoc % room-id) %))
        record (get old room-id)]
    (when (= incarnation (:incarnation record)) (stop-feed! record)))
  nil)

(defn facts-signal
  "Get-or-create `room`'s change signal, `{:version n}`: `n` grows with every
   durable change of its store. nil for a room without a store that reports
   changes."
  [room]
  (let [id (:id room) incarnation (:incarnation room)
        current (get @feeds id)]
    (if (= incarnation (:incarnation current))
      (:signal current)
      (let [st (:store room)]
        (when (satisfies? store/PFactFeed st)
          (let [w (:ctx room)
                signal (spindel/signal w {:version 0})
                k (feed-key room)
                [old _] (swap-vals! feeds (fn [m]
                                            (if (= incarnation (:incarnation (get m id)))
                                              m
                                              (assoc m id {:incarnation incarnation :signal signal :store st
                                                           :key k :watchers {}}))))
                existing (get old id)]
            (if (= incarnation (:incarnation existing))
              (:signal existing)
              (do (when existing (stop-feed! existing))   ; a replaced incarnation's
                  (room-scope/on-end! w (:scope room) #(drop-feed! id incarnation))
                  (store/-listen! st k
                                  (fn []
                                    (try
                                      (spindel/send-world! w #(swap! signal update :version inc))
                                      (catch Throwable t
                                        (tel/log! {:level :warn :id ::bump-failed
                                                   :data {:room id :error (ex-message t)}}
                                                  "Room facts signal could not be bumped")))))
                  signal))))))))

(defn view
  "A computation of `(f room)` in the room's world, re-run after every
   durable change of `room`: a view of its facts (for example
   `(view room experiment/progress)`). `f` reads the store, off the world.
   Track or await it from a body of the room's world, or read it from the
   host with `spindel/value` / `spindel/observe!`."
  [room f]
  (when-let [signal (facts-signal room)]
    (binding [spindel/*world* (:ctx room)]
      (spindel/spin
       (spindel/track signal)
       (host/blocking (f room))))))

(defn- next-version
  "A computation of `signal`'s version once it is past `seen` (it re-runs on
   every bump until then)."
  [signal seen never]
  (spindel/spin
   (let [version (:version (iv/get-new (spindel/track signal)))]
     (if (> version seen) version (spindel/await never)))))

(defn watch!
  "Call `(f)` after durable changes of `room`, at most every `min-interval-ms`
   (a change inside the interval is reported at its end, so the last one is
   never lost). For consumers outside the room's world: MCP notifications,
   relays. The watcher is a task in the room's scope (O1): `(f)` is its host
   work, `unwatch!` with `key` cancels it, and the room's close joins it.
   Watching again under a `key` that is still watched starts a second watcher
   and leaves the first running (only the new one can be unwatched): unwatch
   first. Host only."
  [room key f & {:keys [min-interval-ms] :or {min-interval-ms 250}}]
  (when-let [signal (facts-signal room)]
    (let [w (:ctx room)
          ;; changes after the watch starts are reported, not the current state
          subscribed (:version (spindel/value signal))
          never (spindel/deferred w)
          task (room-scope/spawn!
                w (some-> (:runtime room) deref)
                #(spindel/task
                  (loop [seen subscribed]
                    (let [version (spindel/await (next-version signal seen never))]
                      (try (host/blocking (f))
                           (catch Throwable t
                             (when (spindel/cancelled? t) (throw t))
                             (tel/log! {:level :warn :id ::watcher-failed
                                        :data {:room (:id room) :error (ex-message t)}}
                                       "Room facts watcher failed")))
                      (spindel/sleep min-interval-ms)
                      (recur version)))))]
      (swap! feeds #(if (= (:incarnation room) (get-in % [(:id room) :incarnation]))
                      (assoc-in % [(:id room) :watchers key] task)
                      %))
      ;; part of the room's runtime: a rebuilt runtime (a fork whose merge
      ;; was refused) watches again
      (discourse/add-runtime-restart!
       room [::watch key] #(watch! % key f :min-interval-ms min-interval-ms))
      key)))

(defn unwatch!
  "Stop the watcher `key` of `room-id`."
  [room-id key]
  (when-let [room (rreg/lookup room-id)]
    (discourse/remove-runtime-restart! room [::watch key]))
  (when-let [w (get-in @feeds [room-id :watchers key])]
    (stop-watcher! w)
    (swap! feeds update-in [room-id :watchers] dissoc key))
  nil)

(defn drop-room!
  "Stop `room-id`'s feed: its store listener and every watcher."
  [room-id]
  (when-let [record (get @feeds room-id)]
    (drop-feed! room-id (:incarnation record)))
  nil)

(rreg/add-register-hook! ::facts
                         (fn [room] (try (facts-signal room) (catch Throwable _ nil))))
(rreg/add-unregister-hook! ::facts drop-room!)
