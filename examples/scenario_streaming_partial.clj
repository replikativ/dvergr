(ns scenario-streaming-partial
  "Streaming `:partial/token` scenario.

   One producer fires 50 tokens onto the room's log. Two readers follow
   the same `[:type :partial/token]` topic with DIFFERENT reader policies:

     audit reader — DEFAULT (`:all`, the :partial namespace policy): every token
     UI reader    — OVERRIDDEN to `:latest`: each read takes only the newest
                    token appended so far

   Tokens are discrete data — losing one loses information — so the
   default for `:partial` is lossless. A UI that only renders \"current
   accumulated state\" opts INTO lossy semantics with a per-subscription
   policy: its projection skips the tokens that arrived while it was busy
   rendering, but always catches up to the newest one. No producer ever
   blocks on a reader, and the producer is unaware of either policy.

   Both readers are room-owned: their tasks run in the room's runtime
   (`d/spawn-in!`), so closing the room stops and joins them.

   Run:
     clojure -M:examples -m scenario-streaming-partial"
  (:require [dvergr.discourse :as d]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]))

(defn spawn-token-producer!
  "Fire `n` `:partial/token` messages onto the room's log as fast as the room
   admits them, from a task the room owns. Returns the task."
  [room n]
  (d/spawn-in!
   room
   #(spindel/task
     (loop [i 0]
       (when (< i n)
         (d/post room {:type :partial/token
                       :from :producer
                       :payload {:i i :tok (str "tok-" i)}})
         (recur (inc i)))))))

(defn spawn-ui-consumer!
  "UI reader: the `:latest` policy, a deliberately lossy latest-value
   projection — each read yields only the newest token appended so far. It
   simulates a slow re-render by sleeping 5 ms per token (`spindel/sleep`
   suspends the task; it never blocks the room's world), so under a burst it
   observes a SAMPLE of the tokens, ending at the newest.

   The reader is a task the room owns: each await of its position yields
   `[msg next-position]` and it advances to the returned tail."
  [room got]
  (let [sub (bus/subscribe! (:bus room) [:type :partial/token] {:policy :latest})]
    (d/spawn-in!
     room
     #(spindel/task
       (loop [p (:position sub)]
         (when-let [[msg next-p] (spindel/await p)]
           (spindel/sleep 5)                 ; slow render
           (swap! got conj (get-in msg [:payload :i]))
           (recur next-p)))))))

(defn spawn-audit-consumer!
  "Audit reader: the :partial default (`:all`), the right policy for
   discrete tokens — every chunk is data and is observed losslessly, in
   order."
  [room got]
  (let [sub (bus/subscribe! (:bus room) [:type :partial/token])]
    (d/spawn-in!
     room
     #(spindel/task
       (loop [p (:position sub)]
         (when-let [[msg next-p] (spindel/await p)]
           (swap! got conj (get-in msg [:payload :i]))
           (recur next-p)))))))

(defn- wait-until [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 10) (recur))))))

(defn run
  "Run the scenario with `n` tokens in a room that owns a fresh world; the
   room is closed (its world released and joined, the readers with it)
   before this returns. Returns what each reader saw and the log size."
  ([] (run 50))
  ([n]
   (let [room      (d/make-room {:id :stream-demo :ctx (rctx/world)})
         ui-got    (atom [])
         audit-got (atom [])]
     (try
       ;; Readers subscribe at the log's tail: subscribe them before the
       ;; producer starts so they see its first token.
       (spawn-ui-consumer!    room ui-got)
       (spawn-audit-consumer! room audit-got)
       (spawn-token-producer! room n)
       ;; the audit reader sees every token; the UI reader's last read is the
       ;; newest token
       (wait-until #(and (= n (count @audit-got)) (= (dec n) (peek @ui-got))) 10000)
       {:audit @audit-got
        :ui @ui-got
        :log-size (count (d/log room))}
       (finally (d/close-room! room))))))

(defn -main
  [& _args]
  (let [n 50]
    (println "=== Streaming-partial scenario ===")
    (println "Producer firing" n ":partial/token messages...")
    (let [{:keys [audit ui log-size]} (run n)]
      (println)
      (println "Audit reader saw" (count audit) "tokens (expected" n ")")
      (println "  first 10:" (vec (take 10 audit)))
      (println "  last 5:  " (vec (take-last 5 audit)))
      (println)
      (println "UI reader saw" (count ui) "tokens (:latest policy,")
      (println "  i.e. lossy on purpose — the UI only wants the newest)")
      (println "  what UI got:" ui)
      (println)
      (println "Log size:" log-size "(all" n "tokens are in the log)")
      (println)
      (println "Same producer. Different policy per reader. No producer awareness.")))
  (shutdown-agents)
  (System/exit 0))
