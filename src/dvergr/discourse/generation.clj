(ns dvergr.discourse.generation
  "GenerationHandle — the F-side primitive that bridges any participant's
   `decide` step into spindel's reactive layer.

   A `GenerationHandle` exposes the deciding process as a small reactive
   subsystem rather than a single return value:

     :token-source  — position of partial-output deltas (or nil)
     :tool-calls    — mailbox/aseq of tool-call requests + results (or nil)
     :done          — deferred resolving to the final result (or error map)
     :cancel!       — 0-arg fn to abort the generation early

   The G-coalgebra side (participant's spin-race body) awaits :done while
   racing it against budget-threshold, cancel-signal, and inbox-interrupt
   arms. Adapters wrap different F-side shapes:

     sync-handle      — F runs inline in the spin body (scripted)
     future-handle    — F is host work of an owned task (blocking LLM call)
     external-handle  — F is fed in by external post! (human-in-loop)
     streaming-handle — F streams deltas via gen-aseq (real SSE pump)

   The bialgebra distributive law `λ : F G ⇒ G F` is named here: each
   adapter is a particular λ that fits its F-side. Swap adapters to
   change F's shape without touching the agent's G-side spin."
  (:require [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as host-scope]
            [org.replikativ.spindel.core :as spindel]
            [taoensso.telemere :as tel]))

;; ============================================================================
;; Record
;; ============================================================================

(defrecord GenerationHandle
           [;; position of partial output deltas; nil if non-streaming.
            token-source
   ;; Mailbox / aseq of tool-call requests + results; nil if no tool use.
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
    (binding [spindel/*world* w]
      (spindel/task
       (spindel/deliver! done
                         (try (f)
                              (catch Throwable t
                                (tel/log! {:level :error :id ::sync-handle-error
                                           :data {:err (.getMessage t)}})
                                {::error (.getMessage t)})))))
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
        t (binding [spindel/*world* w]
            (spindel/task
             (try
               ;; a provider stream or subprocess registers its close with
               ;; host-scope/on-cancel! (K4) and its stall bound with
               ;; host-scope/watch-stream! (K5)
               (spindel/deliver! done (host/stall-bounded (f)))
               (catch Throwable t
                 (when-not (spindel/cancelled? t)
                   (tel/log! {:level :warn :id ::future-handle-error
                              :data {:err (.getMessage t)}})
                   (spindel/deliver! done {::error (.getMessage t)}))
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
        t (binding [spindel/*world* w]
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
                   (tel/log! {:level :warn :id ::streaming-handle-error
                              :data {:err (.getMessage t)}})
                   (spindel/deliver! done {::error (.getMessage t)}))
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
    (binding [spindel/*world* w]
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
  "Try `primary`; if its :done resolves with an error, run `recover-fn`
   to construct a second handle and use its :done."
  [w primary recover-fn]
  (let [done (spindel/deferred w)]
    (binding [spindel/*world* w]
      (spindel/task
       (let [v (spindel/await (:done primary))]
         (if (error-result? v)
           (let [secondary (recover-fn v)]
             (spindel/deliver! done (spindel/await (:done secondary))))
           (spindel/deliver! done v)))))
    (->GenerationHandle nil nil done
                        (fn [] ((:cancel! primary))))))
