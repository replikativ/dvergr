(ns scenario-manager-escalation
  "Compositional kernel scenario: budget escalation via tagged messages.

   Demonstrates that the agent (`alice`) escalates by POSTING A TAGGED
   MESSAGE, not by calling a named manager. The handler — `policy-bot` —
   is a separate reader of `[:type :escalation/budget]` that replies with a
   `:directive/raise-budget` *addressed back to alice*.

   alice's on-message has no awareness of who handles escalations. The
   policy-bot has no awareness of who escalates. They compose because
   the room is a tagged-message namespace.

   Run:
     clojure -M:examples -m scenario-manager-escalation

   What you should see:
     1. alice processes a user msg → spends 40 cents
     2. budget drops below the cost → escalates
     3. policy-bot raises budget by $1.00
     4. alice answers the retried question"
  (:require [dvergr.discourse :as d]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]))

;; ============================================================================
;; alice — a worker participant with a budget
;; ============================================================================

(defn make-alice
  [room budget-atom wrapping-up?]
  (d/participant
   {:id  :alice
    :on-message
    (fn [_p msg]
      (spindel/task
       (case (:type msg)

         ;; --- a regular user/agent message ---
         (:user/message :agent/message)
         (let [cost 40]                           ; cents
           (cond
             @wrapping-up?
             {:to (:from msg) :content "[wrapping up] short reply"}

             (< @budget-atom cost)
             (do
               (println "  alice: budget" @budget-atom "below cost" cost "— escalating")
               ;; a tagged message, addressed to no one in particular; the
               ;; post runs off the room's world (`d/post` in a body)
               (d/post room {:type :escalation/budget
                             :from :alice
                             :payload {:remaining @budget-atom
                                       :requested 100}
                             :metadata {:capability-required :budget-decision}})
               nil)

             :else
             (do
               (swap! budget-atom - cost)
               (println "  alice: replied to" (:from msg) "— spent" cost "remaining" @budget-atom)
               {:to (:from msg) :content (str "alice's reply (#" cost " spent)")})))

         ;; --- manager raised our budget ---
         :directive/raise-budget
         (let [amount (get-in msg [:payload :amount] 100)]
           (swap! budget-atom + amount)
           (println "  alice: received raise-budget +" amount "→" @budget-atom)
           nil)

         ;; --- manager told us to wrap up ---
         :directive/wrap-up
         (do
           (reset! wrapping-up? true)
           (println "  alice: received wrap-up; will keep replies short")
           nil)

         ;; unknown — ignore
         nil)))}))

;; ============================================================================
;; policy-bot — a bus-level reader of a capability tag
;; ============================================================================

(defn spawn-policy-bot!
  "Read the room's log on `[:type :escalation/budget]`: for each escalation,
   post back a `:directive/raise-budget` to the requester.

   Note: NOT a discourse Participant — it has no :to inbox of its own. It
   is a bus-level reader: a position on the filtered view, awaited in a task
   the room owns (`d/spawn-in!`, so closing the room stops and joins it).
   Each await yields `[msg next-position]`; the reader advances to the
   returned tail. This is the compositional kernel: the programming model
   lets us address handlers by capability without participant ceremony.
   Returns the reader's task."
  [room]
  (let [sub (bus/subscribe! (:bus room) [:type :escalation/budget])]
    (d/spawn-in!
     room
     #(spindel/task
       (loop [p (:position sub)]
         (when-let [[msg next-p] (spindel/await p)]
           (println "  policy-bot: saw escalation from" (:from msg)
                    "with payload" (:payload msg))
           ;; Decision: always raise the budget by $1.
           (d/post room {:to (:from msg)
                         :type :directive/raise-budget
                         :from :policy-bot
                         :payload {:amount 100}})
           (recur next-p)))))))

;; ============================================================================
;; main
;; ============================================================================

(defn- wait-until [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 10) (recur))))))

(defn- replies-to-user [room]
  (count (filter #(and (= :alice (:from %)) (= :user (:to %))) (d/log room))))

(defn run
  "Run the three rounds in a room that owns a fresh world; the room is
   closed (its world released and joined) before this returns. Returns the
   final budget and the room's log."
  []
  (let [room (d/make-room {:id :budget-demo :ctx (rctx/world)})
        budget (atom 50)        ; cents
        wrapping-up? (atom false)]
    (try
      (d/join room (make-alice room budget wrapping-up?))
      (spawn-policy-bot! room)
      (println "Initial: budget =" @budget)
      (println)

      ;; Round 1: enough budget — alice replies directly.
      (println "→ User asks alice question 1")
      (d/post! room (d/message :user :alice "what is 2 + 2?"))
      (wait-until #(= 1 (replies-to-user room)) 10000)

      ;; Round 2: budget is now too low — alice escalates; policy-bot raises.
      (println "→ User asks alice question 2")
      (d/post! room (d/message :user :alice "what is 5 * 7?"))
      (wait-until #(< 10 @budget) 10000)

      ;; Re-send because the first reply was suppressed by escalation.
      (println "→ User retries question 2 (now that budget was raised)")
      (d/post! room (d/message :user :alice "what is 5 * 7?"))
      (wait-until #(= 2 (replies-to-user room)) 10000)
      {:budget @budget
       :wrapping-up? @wrapping-up?
       :log (d/log room)}
      (finally (d/close-room! room)))))

(defn -main
  [& _args]
  (println "=== Manager-escalation scenario ===")
  (let [{:keys [budget wrapping-up? log]} (run)]
    (println)
    (println "=== Final state ===")
    (println "  alice's budget: " budget)
    (println "  wrapping up?    " wrapping-up?)
    (println "  log size:       " (count log))
    (println)
    (println "Log:")
    (doseq [m log]
      (println "  " (select-keys m [:from :to :type :content]))))
  (shutdown-agents)
  (System/exit 0))
