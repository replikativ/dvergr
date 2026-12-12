(ns dvergr.runtime.bus-test
  "Tests for dvergr.runtime.bus — the room log underneath discourse.
   No LLM, no participants — exercises just the routing views."
  (:require [clojure.test :refer [deftest is testing]]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]))

;; ============================================================================
;; Helpers
;; ============================================================================

(defn new-bus
  "A bus in a world of its own."
  ([] (new-bus {}))
  ([opts] (bus/create-bus (assoc opts :ctx (rctx/world)))))

(defn drain-into!
  "Start a task in the bus's world that reads `(:position sub)` into `acc`
   (atom of vector), extracting items with `pick`. Returns the task."
  [bus sub acc pick]
  (spindel/with-world (:world bus)
    (spindel/task
     (loop [p (:position sub)]
       (when-let [[m nx] (spindel/await p)]
         (swap! acc conj (pick m))
         (recur nx))))))

(defn end-readers!
  "End the session log and join `readers` (tasks from `drain-into!`): once
   this returns, every reader has read everything it ever will, so what it
   collected is final (no sleeping to check for absence)."
  [bus readers]
  (bus/close! bus)
  (doseq [t readers]
    (assert (true? (spindel/await-joined t 3000 false)) "reader did not reach the end"))
  nil)

(defn wait-until
  "Busy-wait until `pred` is true or timeout-ms elapses. Returns true if
   pred became true, false on timeout. Coarse-grained — for tests only."
  [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (pred)                                       true
        (> (System/currentTimeMillis) deadline)      false
        :else (do (Thread/sleep 10) (recur))))))

;; ============================================================================
;; Routing
;; ============================================================================

(deftest test-routing-by-to
  (testing "direct :to routing delivers only to addressee"
    (let [b      (new-bus)
          alice  (atom [])
          bob    (atom [])
          s-a    (bus/subscribe! b [:to :alice])
          s-b    (bus/subscribe! b [:to :bob])]
      (drain-into! b s-a alice :n)
      (drain-into! b s-b bob   :n)
      (bus/post! b {:to :alice :type :user/message :n 1})
      (bus/post! b {:to :bob   :type :user/message :n 2})
      (bus/post! b {:to :alice :type :user/message :n 3})
      (is (wait-until #(= 2 (count @alice)) 500))
      (is (wait-until #(= 1 (count @bob))   500))
      (is (= [1 3] @alice))
      (is (= [2]   @bob)))))

(deftest test-routing-by-type
  (testing ":type routing delivers to subscribers regardless of recipient"
    (let [b           (new-bus)
          directives  (atom [])
          escalations (atom [])
          s-d (bus/subscribe! b [:type :directive/wrap-up])
          s-e (bus/subscribe! b [:type :escalation/budget])]
      (drain-into! b s-d directives :to)
      (drain-into! b s-e escalations :to)
      (bus/post! b {:to :alice  :type :directive/wrap-up})
      (bus/post! b {:to :bob    :type :escalation/budget})
      (bus/post! b {:to :carol  :type :directive/wrap-up})
      (bus/post! b {:to :dave   :type :user/message})
      (is (wait-until #(= 2 (count @directives)) 500))
      (is (wait-until #(= 1 (count @escalations)) 500))
      (is (= [:alice :carol] @directives))
      (is (= [:bob]          @escalations)))))

(deftest test-both-dimensions
  (testing "a single message reaches both a :to and a :type subscriber"
    (let [b   (new-bus)
          to-recv (atom [])
          ty-recv (atom [])
          s-to (bus/subscribe! b [:to :alice])
          s-ty (bus/subscribe! b [:type :directive/raise-budget])]
      (drain-into! b s-to to-recv :tag)
      (drain-into! b s-ty ty-recv :tag)
      (bus/post! b {:to :alice
                    :type :directive/raise-budget
                    :tag :A})
      (is (wait-until #(and (= 1 (count @to-recv))
                            (= 1 (count @ty-recv))) 500))
      (is (= [:A] @to-recv))
      (is (= [:A] @ty-recv)))))

;; ============================================================================
;; Multiple subscribers to the same topic
;; ============================================================================

(deftest test-broadcast-within-topic
  (testing "multiple subscribers to the same topic each receive every message"
    (let [b   (new-bus)
          a   (atom [])
          c   (atom [])
          s-a (bus/subscribe! b [:type :user/message])
          s-c (bus/subscribe! b [:type :user/message])]
      (drain-into! b s-a a :n)
      (drain-into! b s-c c :n)
      (bus/post! b {:type :user/message :to :a :n 1})
      (bus/post! b {:type :user/message :to :b :n 2})
      (bus/post! b {:type :user/message :to :c :n 3})
      (is (wait-until #(= 3 (count @a)) 500))
      (is (wait-until #(= 3 (count @c)) 500))
      (is (= [1 2 3] @a))
      (is (= [1 2 3] @c)))))

;; ============================================================================
;; Reader policy (replaces the old buffers: no producer ever blocks)
;; ============================================================================

(deftest test-default-policies
  (testing "subscribe! resolves the reader policy per tag namespace"
    (let [b (new-bus)
          policy #(:policy (bus/subscribe! b %))]
      (is (= :all (policy [:to :alice])))
      (is (= :all (policy [:type :user/message])))
      (is (= :all (policy [:type :directive/wrap-up])))
      (is (= :all (policy [:type :escalation/budget])))
      (is (= :all (policy [:type :partial/token])))
      (is (= :latest (policy [:type :tick])))
      (is (= [:take-latest 8] (policy [:type :source/sensor])))
      (is (= [:take-latest 32] (policy [:type :telemetry/turn]))))))

(deftest test-latest-policy-reads-the-newest
  (testing "a :latest reader that falls behind sees only the newest message"
    (let [b (new-bus)
          s (bus/subscribe! b [:type :tick])]
      (dotimes [i 5] (bus/post! b {:type :tick :n i}))
      (let [[m _] (spindel/value (:position s) 2000 ::timeout)]
        (is (= 4 (:n m)))))))

(deftest test-policy-override
  (testing "the opts form lets caller override the policy"
    (let [b (new-bus)
          s (bus/subscribe! b [:type :user/message] {:policy [:take-latest 2]})]
      (is (= [:take-latest 2] (:policy s)))
      (dotimes [i 5] (bus/post! b {:type :user/message :n i}))
      (let [[batch _] (spindel/value (:position s) 2000 ::timeout)]
        (is (= [3 4] (mapv :n batch)))))))

;; ============================================================================
;; FIFO order through the bus
;; ============================================================================

(deftest test-fifo-through-bus
  (testing "burst-posted messages arrive in :n order through the bus"
    (let [b   (new-bus)
          got (atom [])
          n   20
          sub (bus/subscribe! b [:to :alice])]
      (drain-into! b sub got :n)
      (dotimes [i n]
        (bus/post! b {:to :alice :type :user/message :n i}))
      (is (wait-until #(= n (count @got)) 1000))
      (is (= (vec (range n)) @got)))))

;; ============================================================================
;; Unsubscribe
;; ============================================================================

(deftest test-reader-stops-by-cancelling
  (testing "a reader stops by cancelling its task: nothing more arrives"
    (let [b   (new-bus)
          got (atom [])
          sub (bus/subscribe! b [:to :alice])
          t   (drain-into! b sub got :n)]
      (bus/post! b {:to :alice :type :user/message :n 1})
      (bus/post! b {:to :alice :type :user/message :n 2})
      (is (wait-until #(= 2 (count @got)) 500))
      (spindel/cancel-task! t)
      (bus/post! b {:to :alice :type :user/message :n 3})
      (bus/post! b {:to :alice :type :user/message :n 4})
      ;; Give time for any errant deliveries.
      (Thread/sleep 200)
      (is (= [1 2] @got)))))

(deftest test-relay-tags-underneath
  (testing "a bus relays every message to its target, the tag underneath"
    (let [target (new-bus)
          b (new-bus {:relay-to target :relay-tag {:dvergr/origin :room-a
                                                   :dvergr/scope :room
                                                   :n :tag-loses}})]
      (bus/post! b {:type :test/ping :n 1})
      (bus/post! b {:type :test/ping :n 2})
      (is (wait-until #(= 2 (count (bus/log target))) 2000))
      (is (= [[:room-a :room 1] [:room-a :room 2]]
             (mapv (juxt :dvergr/origin :dvergr/scope :n) (bus/log target)))
          "in post order, tagged, the original's fields win"))))

;; ============================================================================
;; Log
;; ============================================================================

(deftest test-log-captures-every-message
  (testing "every posted message lands in (bus/log bus)"
    (let [b (new-bus)]
      (bus/post! b {:to :a :type :user/message :n 1})
      (bus/post! b {:to :b :type :directive/wrap-up})
      (bus/post! b {:to :c :type :user/message :n 3})
      (is (wait-until #(= 3 (count (bus/log b))) 500))
      (is (= [1 nil 3] (mapv :n (bus/log b)))))))

;; M6, Q3: an id is admitted once, with or without a store

(deftest test-a-storeless-bus-appends-an-id-once
  (let [b (new-bus)
        m {:id (random-uuid) :to :x :content "once"}]
    (bus/post! b m)
    (bus/post! b (assoc m :content "again"))
    (is (= ["once"] (mapv :content (bus/log b))) "the duplicate is acknowledged, not appended")))

(deftest test-a-durable-bus-admits-an-id-once-message-shaped-or-not
  (let [writes (atom [])
        b (new-bus {:durable-append! (fn [m] (swap! writes conj (:id m)) :inserted)})
        event {:id (random-uuid) :type :escalation/budget}]
    (bus/post! b event)
    (bus/post! b event)
    (is (= [(:id event)] (mapv :id (bus/log b))))
    (is (= [(:id event)] @writes) "the duplicate never reaches the store")))

(deftest test-history-ids-are-on-the-log
  (let [m {:id (random-uuid) :to :x :content "imported"}
        b (bus/create-bus {:ctx (rctx/world) :history [m]})]
    (bus/post! b m)
    (bus/append-log! b [{:id (random-uuid) :content "absorbed"}])
    (bus/post! b (assoc (second (bus/log b)) :content "re-posted"))
    (is (= ["imported" "absorbed"] (mapv :content (bus/log b))))))

(deftest test-a-failed-post-leaves-its-id-free
  (let [fail? (atom true)
        b (new-bus {:durable-append! (fn [_] (if @fail? :failed :inserted))})
        m {:id (random-uuid) :to :x :content "retried"}]
    (is (thrown? Exception (bus/post! b m)))
    (reset! fail? false)
    (bus/post! b m)
    (is (= ["retried"] (mapv :content (bus/log b))) "the retry under the same id is admitted")))

(deftest bus-health-distinguishes-held-consumers-from-a-relay-fault
  (let [fail? (atom true)
        fault (promise)
        target (new-bus {:durable-append! (fn [_]
                                            (when @fail?
                                              (throw (ex-info "target unavailable" {}))))})
        first-at-target (:position (bus/subscribe! target [:to :reader]))
        source (new-bus {:relay-to target})
        withdraw! (bus/on-relay-fault! source #(deliver fault %))
        sub (bus/subscribe! source [:to :reader])
        gate (spindel/with-world (:world source) (spindel/deferred))
        reader (spindel/with-world (:world source)
                 (spindel/task (spindel/await gate) (spindel/await (:position sub))))
        message {:id (random-uuid) :to :reader :type :user/message}]
    (try
      (is (= :idle (get-in (bus/health source) [:relay :state])))
      (bus/post! source message)
      (is (= (:id message) (:message-id (deref fault 5000 ::timeout))))
      (is (= :failed (get-in (bus/health source) [:relay :state])))
      (is (= :open (:state (bus/health source))))
      (reset! fail? false)
      (bus/restart-relay! source (fn [f] (spindel/with-world (:world source) (f))))
      (let [[relayed next] (spindel/value first-at-target 5000 nil)
            marker (assoc message :id (random-uuid))]
        (is (= message relayed))
        (bus/post! source marker)
        (is (= marker (first (spindel/value next 5000 nil))))
        (is (nil? (get-in (bus/health source) [:relay :fault]))))
      (spindel/deliver! gate true)
      (is (= message (first (spindel/value reader 5000 nil))))
      (spindel/release-world! (:world source))
      (is (true? (spindel/await-complete (:world source) 5000 false)))
      (is (= :closed (get-in (bus/health source) [:relay :state])))
      (is (pos? (get-in (bus/health source) [:relay :forwarded])))
      (is (= :closed (:state (bus/health source))))
      (finally
        (withdraw!)
        (spindel/release-world! (:world source))
        (spindel/release-world! (:world target))))))

(deftest accepted-room-messages-remain-visible
  (doseq [durable? [false true]]
    (testing (if durable? "with a persistence hook" "in memory")
      (let [w (rctx/world)
            saved (atom [])
            b (bus/create-bus (cond-> {:ctx w}
                                durable? (assoc :durable-append! #(swap! saved conj %))))
            messages (mapv (fn [i] {:id (random-uuid) :n i}) (range 65))]
        (try
          (bus/post-many! b messages)
          (when durable? (is (= messages @saved)))
          (is (= 65 (count (bus/log b))))
          (is (= (mapv :n messages) (mapv :n (bus/log b))))
          (bus/post! b (last messages))
          (is (= 65 (count (bus/log b))))
          (finally (spindel/release-world! w)))))))

(deftest slow-readers-catch-up-after-a-cross-world-burst
  (let [b (new-bus)
        other (rctx/world)
        all (bus/subscribe! b [:type :event])
        latest (bus/subscribe! b [:type :event] {:policy :latest})
        last-three (bus/subscribe! b [:type :event] {:policy [:take-latest 3]})
        got (atom [])]
    (try
      (spindel/host-call! other
                          #(dotimes [i 96]
                             (bus/post! b {:type :event :n i})))
      (bus/append-log! b (repeat 65 {:type :event :n :history}))
      (is (= 95 (:n (first (spindel/value (:position latest) 3000 nil)))))
      (is (= [93 94 95] (mapv :n (first (spindel/value (:position last-three) 3000 nil)))))
      (let [late (bus/subscribe! b [:type :event])
            reader (drain-into! b all got :n)]
        (bus/post! b {:type :event :n 96})
        (end-readers! b [reader])
        (is (= 96 (:n (first (spindel/value (:position late) 3000 nil)))))
        (is (= (vec (range 97)) @got))
        (is (= 162 (count (bus/log b)))))
      (finally
        (spindel/release-world! other)
        (spindel/release-world! (:world b))))))

(deftest a-failed-wakeup-does-not-repeat-the-write
  (let [saved (atom [])
        b (new-bus {:durable-append! #(swap! saved conj %)})
        start (bus/tail-position b)
        m {:id (random-uuid) :n 1}
        n {:id (random-uuid) :n 2}]
    (try
      (with-redefs [spindel/send-world! (fn [_ _] (throw (ex-info "lost wakeup" {})))]
        (bus/post! b m))
      (is (= [m] (bus/log b)))
      (bus/post! b m)
      (let [[seen more] (spindel/value start 3000 nil)]
        (is (= m seen))
        (bus/post! b n)
        (is (= n (first (spindel/value more 3000 nil)))))
      (is (= [m n] @saved))
      (finally (spindel/release-world! (:world b))))))

(deftest an-inherited-reader-stays-at-the-fork-cut
  (let [b (new-bus)
        parent (:world b)
        start (bus/tail-position b)]
    (try
      (bus/post! b {:n 1})
      (spindel/host-call! parent (constantly nil))
      (let [child (rctx/fork-world! parent)]
        (try
          (bus/post! b {:n 2})
          (bus/close! b)
          (let [[m more] (spindel/value (spindel/in-world child start) 3000 nil)]
            (is (= 1 (:n m)))
            (is (= ::waiting (spindel/value (spindel/in-world child more) 100 ::waiting))))
          (is (= 2 (:n (first (spindel/value (second (spindel/value start)) 3000 nil)))))
          (finally (spindel/release-world! child))))
      (finally (spindel/release-world! parent)))))

(deftest a-parked-reader-recovers-from-a-rejected-handoff
  (let [w (rctx/world)
        saved (atom [])
        b (bus/create-bus {:ctx w :durable-append! #(swap! saved conj %)})
        seen (promise)
        withdraw (spindel/value-async (bus/tail-position b) #(deliver seen [%1 %2]))
        handoff spindel/send-world!
        first? (atom true)
        msg {:id (random-uuid)}]
    (try
      (spindel/host-call! w (constantly nil))
      (with-redefs [spindel/send-world!
                    (fn [world f]
                      (if (compare-and-set! first? true false)
                        (throw (ex-info "handoff failed" {}))
                        (handoff world f)))]
        (bus/post! b msg))
      (is (false? @first?))
      (is (= msg (ffirst (deref seen 3000 nil))))
      (is (= [msg] @saved))
      (finally (withdraw) (spindel/release-world! w)))))

(deftest transcript-seed-and-live-position-share-a-commit-boundary
  (let [entered (promise)
        release (promise)
        stored (atom [])
        b (new-bus {:durable-append! (fn [m]
                                       (swap! stored conj m)
                                       (deliver entered true)
                                       (deref release 5000 nil)
                                       :inserted)})
        write (future (bus/post! b {:n 1}))]
    (try
      (is (true? (deref entered 3000 false)))
      (let [read-started (promise)
            seed (future
                   (deliver read-started true)
                   (bus/position-with! b #(mapv :n @stored)))]
        (is (true? (deref read-started 3000 false)))
        (deliver release true)
        (is (nil? (deref write 3000 ::timeout)))
        (let [[p prior] (deref seed 3000 nil)]
          (is (= [1] prior))
          (bus/post! b {:n 2})
          (is (= 2 (:n (first (spindel/value p 3000 nil)))))))
      (finally (deliver release true) (spindel/release-world! (:world b))))))
