(ns scenario-auditor
  "Auditor scenario — a Participant subscribes to a capability tag in
   ADDITION to its [:to id] inbox via `d/subscribe!`.

   The auditor's own messages (addressed to :auditor) flow through the
   default inbox; escalations addressed to other agents flow through the
   extra [:type :escalation/budget] subscription. Both reach the same
   handler through its one inbox.

   Run:
     clojure -M:examples -m scenario-auditor"
  (:require [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]))

(defn make-auditor
  "A participant that logs every message it sees, distinguishing inbox
   (:to :auditor) messages from extra-subscription (:type :escalation/*)
   messages."
  [seen-atom]
  (d/participant
   {:id  :auditor
    :on-message
    (fn [_p msg]
      (spindel/task
       (swap! seen-atom conj {:type     (:type msg)
                              :from     (:from msg)
                              :to       (:to msg)
                              :as-inbox (= :auditor (:to msg))})
       nil))}))

(defn make-noisy-agent
  "Escalates on the task addressed to it — posts an :escalation/budget
   addressed to the :manager (no participant here). A message with no `:to`
   would be a broadcast, which every participant's inbox receives; addressed
   elsewhere, it reaches the auditor only through its tag subscription. The
   `(= id (:to msg))` guard keeps a worker from acting on anything but its own
   task. Inside the handler's task the post is `d/post`, which runs off the
   room's world."
  [id room]
  (d/participant
   {:id id
    :on-message
    (fn [_p msg]
      (spindel/task
       (when (= id (:to msg))
         (d/post room {:type :escalation/budget
                       :from id
                       :to :manager
                       :payload {:reason :running-low}}))
       nil))}))

(defn- wait-until [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 10) (recur))))))

(defn run
  "Run the scenario in a room that owns a fresh world; the room is closed
   (its world released and joined) before this returns. Returns what the
   auditor saw."
  []
  (let [room (d/make-room {:id :audit-demo :ctx (rctx/world)})
        seen (atom [])]
    (try
      (let [auditor (d/join room (make-auditor seen))]
        ;; Add the extra subscription — auditor now also receives
        ;; ALL :escalation/budget messages, not just those :to :auditor.
        (d/subscribe! room auditor [:type :escalation/budget])
        (d/join room (make-noisy-agent :worker-a room))
        (d/join room (make-noisy-agent :worker-b room)))
      (d/post! room (d/message :user :worker-a "do something"))
      (d/post! room (d/message :user :worker-b "do something else"))
      (d/post! room (d/message :user :auditor  "what have you seen?"))
      ;; two escalations and one inbox message
      (wait-until #(<= 3 (count @seen)) 10000)
      {:seen @seen
       :escalations (count (filter #(= :escalation/budget (:type %)) @seen))
       :inboxed (count (filter :as-inbox @seen))}
      (finally (d/close-room! room)))))

(defn -main
  [& _args]
  (println "=== Auditor scenario ===")
  (println "Posting messages to two workers; they each escalate once.")
  (let [{:keys [seen escalations inboxed]} (run)]
    (println)
    (println "Auditor saw" (count seen) "messages:")
    (doseq [s seen]
      (println "  " s))
    (println)
    (println "  escalations observed:" escalations
             "(NOT addressed to :auditor — came via subscribe!)")
    (println "  inbox messages observed:" inboxed
             "(addressed to :auditor)"))
  (shutdown-agents)
  (System/exit 0))
