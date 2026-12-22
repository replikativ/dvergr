(ns dvergr.runtime.clock
  "A room's clock: the wall-clock minute, as ticks on a stream in the room's
   world, appended by a sleep task in the room's scope.

   Time is the external-world boundary. Each room that needs it (the room
   scheduler, `dvergr.rooms.scheduler`) gets its own clock: no global clock
   pushes into rooms, and a room's clock ends with the room (its ticker is a
   task the room's close joins). A tick is the current instant truncated to
   the minute, appended on each minute boundary; a reader at a position sees
   every tick after it. Minute resolution is the right granularity for agent
   cron (\"every day at 09:00\", \"every 15 min\"): these fire LLM turns, not
   μs jobs."
  (:require [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]))

(def ^:private tick-ms 60000)

(defn wall-clock-room?
  [room]
  (let [metadata (some-> room :meta deref)]
    (not (or (contains? metadata :forked-from) (:run-world? metadata)))))

(defn minute-now
  "The current instant truncated to the minute (seconds/millis zeroed)."
  ^java.util.Date []
  (java.util.Date. (* tick-ms (quot (System/currentTimeMillis) tick-ms))))

(defn- ms-to-next-minute []
  (- tick-ms (mod (System/currentTimeMillis) tick-ms)))

;; ticks: the tick stream; start: a position before the first tick; ticker:
;; the sleep task appending them
(defrecord Clock [ticks start ticker])

(defmethod print-method Clock [_ ^java.io.Writer w]
  (.write w "#Clock{}"))

(defn start!
  "A clock in world `w`: a tick stream and a ticker task that sleeps to each
   minute boundary and appends the minute. `spawn` runs a task-creating
   function in the room's scope (`dvergr.discourse/spawn-in!`). Host only."
  [w spawn]
  (let [ticks (spindel/stream w)
        start (spindel/position ticks)
        ticker (spawn #(spindel/task
                        (loop []
                          (spindel/sleep (ms-to-next-minute))
                          (when (spindel/append! ticks (minute-now))
                            (recur)))))]
    (->Clock ticks start ticker)))

(defn set-now!
  "Append a tick for `d` (a `java.util.Date`) now, ahead of the ticker: tests
   and manual nudges drive the due-check to an arbitrary minute. Host only."
  [clock ^java.util.Date d]
  (host/refuse-in-body! "clock/set-now!" {})
  (let [ticks (:ticks clock)
        ;; A task ticker parks at capacity. A manual host nudge instead
        ;; reports refusal so its caller can decide whether to retry.
        status (if (spindel/processing-world)
                 (spindel/offer! ticks d)
                 (let [reply (promise)]
                   (spindel/on-receipt (spindel/submit! ticks d)
                                       (fn [result _] (deliver reply result)))
                   @reply))]
    (when (instance? Throwable status) (throw status))
    (when-not (= :accepted status)
      (throw (ex-info "Clock tick refused" {:type ::tick-refused :status status})))
    d))

(defn tick!
  "Append a tick for the current minute now. Host only."
  [clock]
  (set-now! clock (minute-now)))

(defn consume!
  "Consume ticks in order in a task created by the same room-scope `spawn`
   used to start the clock. Calls `(on-tick! instant)` off the engine gate
   as host work owned by this task. Returns the reader task. A handler
   exception ends the reader. Cancel and join it before releasing handler
   resources, or let the Room join its whole scope. Tick values may repeat."
  [clock spawn on-tick!]
  (let [start (:start clock)]
    (spawn #(spindel/task
             (loop [position start]
               (when-let [[now next] (spindel/await position)]
                 (host/blocking (on-tick! now))
                 (recur next)))))))
