(ns dvergr.discourse.generation
  "GenerationHandle bridges a participant's decision to a Spindel task.

   The LLM listener awaits :done alongside the next position in its inbox.
   It can act on a directive or new message while the provider runs.

   Each adapter supplies a deferred :done and a zero-argument :cancel!
   function. A handle can also expose :token-source, a stream position
   for partial output, and :tool-calls for tool activity.

     sync-handle      — run a short function inside a task
     future-handle    — run blocking host work owned by a task
     external-handle  — let the caller deliver a deferred
     streaming-handle — fold a stream of deltas into a final result."
  (:require [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log]))

;; ============================================================================
;; Record
;; ============================================================================

(defrecord GenerationHandle
           [;; position of partial output deltas; nil if non-streaming.
            token-source
   ;; Tool-call requests and results; nil if no tool use.
            tool-calls
   ;; Spindel deferred (in the handle's world) — delivered with the final
   ;; result or error map. Await it in a body, `spindel/value` it on the host.
            done
   ;; (fn [] -> nil) — best-effort abort. May be no-op for sync adapters.
            cancel!])

(defn error-result?
  "True if a handle's :done delivered an error rather than a normal result."
  [v]
  (and (map? v) (contains? v ::error)))

(defn error-result
  "The error result for exception `t`: `::error` its message, `::class` its
   class name and `::data` its ex-data."
  [t]
  (cond-> {::error (.getMessage ^Throwable t) ::class (.getName (class t))}
    (seq (ex-data t)) (assoc ::data (ex-data t))))

;; ============================================================================
;; Adapters
;; ============================================================================

(defn sync-handle
  "Run `f` synchronously inside a task in world `w`. Result is delivered to
   :done. No streaming; :token-source and :tool-calls are nil. :cancel! is a
   no-op (cannot interrupt a synchronous body).

   Use for scripted bots, mocks, fast non-blocking generation."
  [w f]
  (let [done (spindel/deferred w)]
    (spindel/with-world w
      (spindel/task
       (spindel/deliver! done
                         (try (f)
                              (catch Throwable t
                                (log/error ::sync-handle-error "Generation failed" {:error t})
                                (error-result t))))))
    (->GenerationHandle nil nil done (constantly nil))))

(defn future-handle
  "Run `f` as host work (`dvergr.runtime.host/stall-bounded`, an `await-op`)
   of a task: from a body the task is the caller's child, from the host it is
   created in world `w`'s root scope. Either way it is owned (O1): cancelling
   its owner cancels it. Result is bridged into :done. :cancel! cancels the
   task (K1): its host work is interrupted, the task joins once that work has
   exited (K3), and :done receives an error result. A provider stream `f`
   reads that stalls (`host-scope/watch-stream!`) cancels the work the same way
   (K5) and :done receives the stall error.

   This is the current llm-agent shape: the blocking LLM call kept off the
   world so the participant stays reactive."
  [w f]
  (let [done (spindel/deferred w)
        t (spindel/with-world w
            (spindel/task
             (try
               ;; a provider stream or subprocess registers its close with
               ;; host-scope/on-cancel! (K4) and its stall bound with
               ;; host-scope/watch-stream! (K5)
               (spindel/deliver! done (host/stall-bounded (f)))
               (catch Throwable t
                 (when-not (spindel/cancelled? t)
                   (log/warn ::future-handle-error "Generation failed" {:error t})
                   (spindel/deliver! done (error-result t)))
                 (throw t)))))]
    ;; a cancelled call (also one cancelled before it started) delivers an
    ;; error once it has joined
    (host/after-join! t #(try (spindel/deliver! done {::error "cancelled"}) (catch Throwable _ nil)))
    (->GenerationHandle nil nil done
                        (fn [] (try (spindel/cancel-task! t) (catch Throwable _ nil)) nil))))

(defn external-handle
  "F is fed in by external post! to `done-deferred`. Use when the
   decider is out-of-band — a human typing into the UI which posts back,
   a slow async LLM that emits via callback, an oracle bot in another
   process.

   Caller is responsible for `(spindel/deliver! done-deferred result)`.
   :cancel! is provided by the caller."
  [done-deferred {:keys [cancel! token-source tool-calls]
                  :or {cancel! (constantly nil)}}]
  (->GenerationHandle token-source tool-calls done-deferred cancel!))

(defn streaming-handle
  "F streams deltas from the position `token-source` (in world `w`).
   Result is the accumulator the streaming task builds; delivered to :done
   when the source ends. :cancel! cancels the task (K1): :done receives
   `{::cancelled true}`.

   `accumulate-fn` is (fn [acc delta] -> new-acc); `acc0` is the initial
   accumulator."
  [w token-source accumulate-fn acc0]
  (let [done (spindel/deferred w)
        t (spindel/with-world w
            (spindel/task
             (try
               (spindel/deliver!
                done
                (loop [p token-source acc acc0]
                  (if-let [[delta nx] (spindel/await p)]
                    (recur nx (accumulate-fn acc delta))
                    acc)))
               (catch Throwable t
                 (when-not (spindel/cancelled? t)
                   (log/warn ::streaming-handle-error "Generation failed" {:error t})
                   (spindel/deliver! done (error-result t)))
                 (throw t)))))]
    (host/after-join! t #(try (spindel/deliver! done {::cancelled true}) (catch Throwable _ nil)))
    (->GenerationHandle token-source nil done
                        (fn [] (try (spindel/cancel-task! t) (catch Throwable _ nil)) nil))))

;; ============================================================================
;; Combinators
;; ============================================================================

(defn race-handles
  "Combine N handles into one whose :done resolves with the first arrival.
   The losing handles are cancelled.

   :cancel! cancels all underlying handles."
  [w & handles]
  (let [done (spindel/deferred w)]
    (spindel/with-world w
      (spindel/task
       (let [tagged (vec (map-indexed (fn [i h] (spindel/spin [i (spindel/await (:done h))])) handles))
             [winner v] (spindel/await-any tagged)]
         (spindel/deliver! done v)
         (doseq [[i loser] (map-indexed vector handles)
                 :when (not= i winner)]
           ((:cancel! loser))))))
    (->GenerationHandle nil nil done
                        (fn [] (doseq [h handles] ((:cancel! h)))))))

(defn fallback-handle
  "Try primary, then recover once on an error result. Cancellation stops the
   active handle and settles :done with a cancellation error. A failure to
   construct the recovery handle also settles :done with an error."
  [w primary recover-fn]
  (let [done (spindel/deferred w)
        stop (spindel/deferred w)
        cancelled (Object.)]
    (spindel/with-world w
      (spindel/task
       ;; Choose the active handle in the same task that advances recovery.
       ;; Cancelling a primary can itself produce an error result, so the
       ;; cancellation request must win before we call its cancel function.
       (spindel/deliver!
        done
        (try
          (loop [h primary recover recover-fn]
            (let [v (spindel/await-any [stop (:done h)])]
              (cond
                (identical? v cancelled) (do ((:cancel! h)) {::error "cancelled"})
                (and recover (error-result? v)) (recur (recover v) nil)
                :else v)))
          (catch Throwable t
            (if (spindel/cancelled? t) (throw t) (error-result t)))))))
    (->GenerationHandle nil nil done
                        (fn [] (spindel/deliver! stop cancelled) nil))))
