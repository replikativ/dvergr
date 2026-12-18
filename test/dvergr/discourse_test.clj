(ns dvergr.discourse-test
  "Tests for dvergr.discourse — the substrate, algebra, fork, patterns,
   and theory-of-mind primitives. No LLM calls; all participants are
   scripted/echo with optional latency/chaos wrappers."
  (:require [clojure.test :refer [deftest is testing]]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.discourse :as d]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.room.registry :as rreg]))

;; ============================================================================
;; Test fixtures — wrappers for chaos / latency testing.
;; These live in test/ rather than src/ because they're test scaffolding,
;; not production substrate. Re-introduce in src/ if production use cases
;; surface.
;; ============================================================================

(defn with-latency
  "Decorate participant: on-message awaits `base-ms` + uniform jitter before
   delegating. Non-blocking — uses `spindel/sleep`."
  [p {:keys [base-ms jitter-ms] :as opts :or {jitter-ms 0}}]
  (let [orig-handler (:on-message p)
        orig-factory (:factory p)]
    (-> p
        (assoc :on-message
               (fn [pp msg]
                 (spindel/task
                  (let [delay (+ base-ms (long (rand jitter-ms)))]
                    (spindel/sleep delay)
                    (spindel/await (orig-handler pp msg))))))
        (assoc :factory
               (when orig-factory
                 (fn [new-ctx] (with-latency (orig-factory new-ctx) opts)))))))

(defn flaky
  "Decorate participant: with probability `error-rate` reply with
   '[ERROR: simulated]'; with probability `timeout-rate` sleep 30s before
   replying '[TIMEOUT]'; otherwise delegate."
  [p {:keys [error-rate timeout-rate] :as opts
      :or {error-rate 0.1 timeout-rate 0.0}}]
  (let [orig-handler (:on-message p)
        orig-factory (:factory p)]
    (-> p
        (assoc :on-message
               (fn [pp msg]
                 (spindel/task
                  (let [r (rand)]
                    (cond
                      (< r error-rate)
                      {:to (:from msg) :content "[ERROR: simulated]"}

                      (< r (+ error-rate timeout-rate))
                      (do (spindel/sleep 30000)
                          {:to (:from msg) :content "[TIMEOUT]"})

                      :else
                      (spindel/await (orig-handler pp msg)))))))
        (assoc :factory
               (when orig-factory
                 (fn [new-ctx] (flaky (orig-factory new-ctx) opts)))))))

;; ============================================================================
;; Test helpers
;; ============================================================================

(defn- room
  "A Room in a world of its own. Rooms are registered JVM-wide by id: each
   test room gets a fresh id (its slug is `id`'s name)."
  [id]
  (d/make-room {:id (keyword (str (name id) "-" (random-uuid)))
                :slug (name id)
                :ctx (rctx/world)}))

(defn- await-spin
  "Host read of `(spin-fn room)` (a handle made in `room`'s world), up to
   wait-ms. Returns its value or ::timeout."
  ([room spin-fn] (await-spin room spin-fn 2000))
  ([room spin-fn wait-ms]
   (spindel/with-world (:ctx room)
     (spindel/value (spin-fn room) wait-ms ::timeout))))

(defn- cancelled-task?
  "True when task `h` ended cancelled (or its world was released)."
  [h]
  (let [e (try (spindel/value h 2000 ::timeout) nil (catch Throwable t t))]
    (boolean (or (spindel/cancelled? e) (= ::spindel/released (:type (ex-data e)))))))

(defn- error? [m] (re-find #"^\[ERROR" (:content m)))

;; ============================================================================
;; Substrate — Step 1
;; ============================================================================

(deftest message-thread-topology
  (testing "top-level messages self-root and nested replies preserve the root"
    (let [root  (d/message :alice :bot "proposal")
          child (d/reply :bot :alice "question" root)
          leaf  (d/reply :alice :bot "answer" child)
          other (d/message :alice :bot "another topic")
          room  (room :thread-projection)]
      (is (= (:id root) (:thread-root-id root)))
      (is (= (:id root) (:in-reply-to child)))
      (is (= (:id child) (:in-reply-to leaf)))
      (is (= (:id root) (:thread-root-id child) (:thread-root-id leaf)))
      (is (d/same-thread? root leaf))
      (is (not (d/same-thread? root other)))
      (doseq [m [root child leaf other]] (d/post! room m))
      (is (= ["proposal" "question" "answer"]
             (mapv :content (d/messages room {:thread-root-id (:id root)})))))))

(deftest room-derives-authoritative-root-from-immediate-parent
  (testing "a thin client names only the parent; Room derives the ancestor root"
    (let [room   (room :authoritative-thread-root)
          root   (d/message :alice :bot "root")
          child  (d/reply :bot :alice "child" root)
          ;; The legacy constructor cannot know the ancestor and provisionally
          ;; uses `child` as root. post! must correct it from room history.
          nested (d/message :alice :bot "nested" (:id child))]
      (is (= (:id child) (:thread-root-id nested)))
      (doseq [m [root child nested]] (d/post! room m))
      (let [posted-nested (last (d/log room))]
        (is (= (:id child) (:in-reply-to posted-nested)))
        (is (= (:id root) (:thread-root-id posted-nested)))))))

(deftest a-handler-reading-ahead-leaves-unconsumed-messages-in-place
  (testing "an active handler reads the inbox ahead of the participant: what it
            consumes is skipped, what it leaves stays at its position (in log
            order, with the data it deferred it with)"
    (let [room (room :read-ahead-order)
          seen (atom [])
          entered (promise)
          release (spindel/deferred (:ctx room))
          participant
          (d/participant
           {:id :worker
            :on-message (fn [p msg]
                          (spindel/task
                           (if (= "hold handler" (:content msg))
                             (do (deliver entered true)
                                 (spindel/await release)
                                 ;; read the two messages that arrived meanwhile
                                 (let [[a nx] (spindel/await (d/inbox-cursor p))
                                       [b _] (spindel/await nx)]
                                   (d/defer! p a {::deferred true})
                                   (d/consume! p b)))
                             (swap! seen conj [(:content msg) (::deferred msg)]))
                           nil))})]
      (try
        (d/join room participant)
        (d/post! room (d/message :user :worker "hold handler"))
        (is (= true (deref entered 2000 ::timeout)))
        (d/post! room (d/message :user :worker "older A"))
        (d/post! room (d/message :user :worker "older B"))
        (d/post! room (d/message :user :worker "newer live"))
        (spindel/deliver! release true)
        ;; the inbox is read in log order: once a later sentinel is handled,
        ;; everything before it was (no sleeping to check for absence)
        (d/post! room (d/message :user :worker "sentinel"))
        (let [deadline (+ (System/currentTimeMillis) 2000)]
          (while (and (< (System/currentTimeMillis) deadline)
                      (not (some #{["sentinel" nil]} @seen)))
            (Thread/sleep 5)))
        (is (= [["older A" true] ["newer live" nil] ["sentinel" nil]] @seen)
            "B was consumed by the handler; A kept its place before the newer message")
        (finally
          (d/close-room! room))))))

(deftest single-echo-bot-cycle
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/echo :bot)))
    (let [pos (bus/tail-position (:bus r))]
      (d/post! r (d/message :driver :bot "hello"))
      (d/post! r (d/message :driver :bot "sentinel"))
      ;; the bot handles its inbox in order: its reply to the sentinel comes
      ;; after everything it did for "hello"
      (loop [p pos]
        (let [[m nx] (spindel/value p 2000 nil)]
          (when (and m (not= "echo: sentinel" (:content m))) (recur nx)))))
    (let [log (d/log r)
          echo (some #(when (= "echo: hello" (:content %)) %) log)]
      (is (= {"hello" 1 "sentinel" 1 "echo: hello" 1 "echo: sentinel" 1} (frequencies (map :content log)))
          "echo bot bounces once per message")
      (is (= "hello"        (:content (first log))))
      (is (= :driver (:from (first log))))
      (is (= :bot (:from echo)))
      (is (= (:id (first log)) (:in-reply-to echo))))))

(defn- await-settled [settled n]
  (let [deadline (+ (System/currentTimeMillis) 3000)]
    (loop []
      (if (or (>= (count @settled) n) (> (System/currentTimeMillis) deadline))
        @settled
        (do (Thread/sleep 5) (recur))))))

(deftest every-handler-end-settles-its-reply-obligation
  (testing "emitted, dropped by a wrapper, thrown, released: each settles once"
    (let [r (room :obligations)
          settled (atom [])
          callbacks (fn [label]
                      {:on-emitted (fn [m] (swap! settled conj [label :emitted (:content m)]))
                       :on-failed (fn [e] (swap! settled conj [label :failed (ex-message e)]))
                       :on-dropped (fn [reason e]
                                     (swap! settled conj [label :dropped reason (some-> e ex-message)]))})
          bot (d/participant
               {:id :bot
                :on-message
                (fn [p msg]
                  (spindel/task
                   (let [token (d/reply-obligation! p (callbacks (:content msg)))]
                     (case (:content msg)
                       "reply" (d/carry-obligation {:to (:from msg) :content "answer"} token)
                       "silent" (d/carry-obligation {:to (:from msg) :content "[SKIP]"} token)
                       "throw" (throw (ex-info "handler broke" {}))
                       "release" (do (d/release-obligation! p token) nil)))))})
          dropping (update bot :on-message
                           (fn [inner]
                             (fn [p msg]
                               (spindel/task
                                (let [reply (spindel/await (inner p msg))]
                                  (if (= "[SKIP]" (:content reply))
                                    (d/withhold-reply! p reply :silent)
                                    reply))))))]
      (try
        (spindel/with-world (:ctx r)
          (d/join r dropping))
        (doseq [content ["reply" "silent" "throw" "release"]]
          (d/post! r (d/message :driver :bot content)))
        (is (= [["reply" :emitted "answer"]
                ["silent" :dropped :silent nil]
                ["throw" :dropped :handler-failed "handler broke"]]
               (await-settled settled 3)))
        (Thread/sleep 50)
        (is (= 3 (count @settled)) "a released obligation is not settled again")
        (finally
          (d/close-room! r))))))

(deftest an-obligation-registered-after-leave-is-settled-at-once
  (let [r (room :late-obligation)
        settled (atom [])
        bot (d/echo :bot)]
    (try
      (let [joined (spindel/with-world (:ctx r) (d/join r bot))]
        (d/leave r :bot)
        (d/reply-obligation! joined {:on-dropped (fn [reason _] (swap! settled conj reason))})
        (is (= [:abandoned] @settled) "a handler still running after leave cannot leak it"))
      (finally
        (d/close-room! r)))))

(deftest capability-and-broadcast-overlap-delivers-once
  (testing "a message matching SEVERAL of a participant's subscriptions is
            delivered ONCE — a broadcast (`:to nil`) carrying a subscribed
            `:type` matches both the default `[:to nil]` inbox and the
            `[:type …]` capability sub, but on-message must run once (dedup by id
            in participant-spin), not once per matching subscription."
    (let [r    (room :dedup)
          seen (atom [])]
      (spindel/with-world (:ctx r)
        (let [aud (d/join r (d/participant
                             {:id         :auditor
                              :on-message (fn [_p m]
                                            (spindel/task (swap! seen conj (:type m)) nil))}))]
          ;; the extra capability subscription, in ADDITION to the default inbox
          (d/subscribe! r aud [:type :escalation/budget])))
      ;; a broadcast tagged event: matches [:to nil] AND [:type :escalation/budget]
      (d/post! r {:type :escalation/budget :from :worker})
      (Thread/sleep 200)
      (is (= 1 (count @seen))
          "the overlapping-subscription message is delivered exactly once")
      (is (= [:escalation/budget] @seen)))))

(deftest leave-releases-the-whole-participant-lifecycle
  (testing "process, active handler and inbox"
    (let [room         (room :participant-lifecycle)
          entered      (promise)
          after-await  (atom 0)
          gate         (spindel/deferred (:ctx room))
          joined       (d/join
                        room
                        (d/participant
                         {:id :worker
                          :on-message
                          (fn [_ _]
                            (spindel/task
                             (deliver entered true)
                             (spindel/await gate)
                             (swap! after-await inc)))}))]
      (try
        (is (re-find #"#Participant\{:id :worker" (pr-str joined))
            "a joined participant is safe to inspect at the REPL")
        (d/post! room (d/message :human :worker "wait"))
        (is (= true (deref entered 2000 ::timeout)))
        (let [active @(:active joined)]
          (is (spindel/handle? active) "the handler is suspended in the participant")
          (d/leave room :worker)
          ;; A completion racing in after leave must not revive the cancelled
          ;; handler or run anything after its await point.
          (spindel/deliver! gate :late)
          (Thread/sleep 50)
          (is (zero? @after-await))
          (is (not (contains? @(:participants room) :worker)))
          (is (empty? @(:topics joined)) "the inbox reads no topic")
          (is (not (identical? active @(:active joined))))
          (is (cancelled-task? (:process joined)) "the process is cancelled")
          ;; leave joined it (exact_room_close_test checks leave waits); in the live
          ;; room a fresh join read is decided by a queued item, so it is bounded
          (is (true? (spindel/await-joined (:process joined) 1000 false)) "the process is joined")
          (is (cancelled-task? active) "so is the handler it owned")
          (is (nil? (d/leave room :worker)) "leave is idempotent"))
        (finally
          (d/close-room! room))))))

(deftest close-room-respects-fork-runtime-ownership
  (testing "closing a shared-world fork cannot stop its parent"
    (let [parent       (room :close-ownership)
          parent-agent (d/join parent (d/echo :echo))
          fork         (d/fork-room parent {:isolation :none})
          fork-agent   (get @(:participants fork) :echo)]
      (d/close-room! fork)
      (is (some? (rreg/lookup (:id parent))))
      (is (nil? (rreg/lookup (:id fork))))
      (is (empty? @(:participants fork)))
      (is (cancelled-task? (:process fork-agent)) "the fork's participant stopped")
      (is (= ::running (spindel/value (:process parent-agent) 50 ::running))
          "the parent's participant still runs")
      (is (= "echo: still here"
             (:content (await-spin parent #(d/ask % :echo {:content "still here"}))))
          "the parent's world is not released")

      (d/close-room! parent)
      (is (empty? @(:participants parent)))
      (is (nil? (rreg/lookup (:id parent))))
      (is (cancelled-task? (:process parent-agent)))
      (is (true? (spindel/await-complete (:ctx parent) 2000 ::timeout))
          "closing the root room releases its world")
      (is (nil? (d/close-room! parent)) "close is idempotent"))))

(deftest concurrent-close-contender-does-not-corrupt-owner-fence
  (let [room (room :concurrent-close-fence)
        entered (promise)
        release (promise)]
    (try
      ;; the callback holds the owner's close until `release`, ignoring the
      ;; close's interrupt (an interruptible wait would end the close at once
      ;; and race the contender)
      (d/on-each-message room
                         (fn [_]
                           (deliver entered true)
                           (loop []
                             (when-not (try (deref release) true
                                            (catch InterruptedException _ false))
                               (recur)))))
      (d/post! room (d/message :human nil "hold close drain"))
      (is (= true (deref entered 2000 ::timeout)))
      (let [owner (future (d/close-room! room))
            deadline (+ (System/currentTimeMillis) 2000)
            owner-fence
            (loop []
              (let [state (:dvergr/fork-transfer-state @(:meta room))]
                (cond
                  (= :tearing-down (:state state)) state
                  (< (System/currentTimeMillis) deadline)
                  (do (Thread/yield) (recur))
                  :else ::timeout)))]
        (is (map? owner-fence))
        (let [contender-error
              (try
                (d/close-room! room)
                nil
                (catch clojure.lang.ExceptionInfo error error))]
          (is (= ::rreg/lifecycle-in-progress
                 (:type (ex-data contender-error)))
              "the exact registry slot refuses the contender before teardown")
          (is (= owner-fence
                 (:dvergr/fork-transfer-state @(:meta room)))
              "a losing close preserves the owner's token and causal allowlist"))
        (deliver release true)
        (is (nil? (deref owner 5000 ::timeout)))
        (is (= :closed
               (get-in @(:meta room)
                       [:dvergr/fork-transfer-state :state]))))
      (finally
        (deliver release true)
        (d/close-room! room)))))

(deftest forked-participant-operates-on-its-joined-room
  (testing "a participant cloned into a fork sees the FORK as its room
            (discourse/join sets :room on the participant), not the parent it
            was built for — the bug behind forked-chat replies leaking into the
            parent + the fork view stalling"
    (let [seen (atom [])
          mk   (fn mk []
                 (d/participant
                  {:id :a
                   :on-message (fn [p _env]
                                 (spindel/task (swap! seen conj (some-> (:room p) :slug)) nil))
                   :factory (fn [_ctx] (mk))}))
          parent (room :par)]
      (spindel/with-world (:ctx parent)
        (d/join parent (mk))
        (let [fork (d/fork-room parent {:isolation :none})]
          (d/post! parent (d/message :u :a "to-parent"))
          (d/post! fork   (d/message :u :a "to-fork"))
          (Thread/sleep 200)
          (is (some #{"par"} @seen) "the parent's participant sees the parent room")
          (is (some #{(:slug fork)} @seen)
              "the clone joined to the fork sees the FORK room, not the parent"))))))

(deftest scripted-replies-to-sender
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/scripted :s ["one" "two" "three"])))
    ;; Ask three times; each gets the next scripted content.
    (let [m1 (await-spin r #(d/ask % :s {:content "a"}))
          m2 (await-spin r #(d/ask % :s {:content "b"}))
          m3 (await-spin r #(d/ask % :s {:content "c"}))]
      (is (= "one"   (:content m1)))
      (is (= "two"   (:content m2)))
      (is (= "three" (:content m3))))))

;; ============================================================================
;; Algebra — Step 2
;; ============================================================================

(deftest ask-roundtrip
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/echo :bot)))
    (let [reply (await-spin r #(d/ask % :bot {:content "ping"}))]
      (is (= "echo: ping" (:content reply)))
      (is (= :bot (:from reply))))))

(deftest ask-does-not-leak-stub
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/echo :bot)))
    (await-spin r #(d/ask % :bot {:content "ping"}))
    ;; the stub goes in the ask's finally, before its value is delivered
    (is (= #{:bot} (set (keys @(:participants r))))
        "asker stub removed after reply")))

(deftest fan-out-collects-all-replies
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/echo :a))
      (d/join r (d/echo :b))
      (d/join r (d/echo :c)))
    (let [replies (await-spin r #(d/fan-out % [:a :b :c] {:content "hi"}))]
      (is (= 3 (count replies)))
      (is (= #{:a :b :c} (set (map :from replies))))
      (is (every? #(= "echo: hi" (:content %)) replies)))))

(deftest race-returns-fastest
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (with-latency (d/echo :fast)    {:base-ms 30}))
      (d/join r (with-latency (d/echo :slow)    {:base-ms 200}))
      (d/join r (with-latency (d/echo :slowest) {:base-ms 400})))
    (let [winner (await-spin r #(d/race % [:fast :slow :slowest] {:content "go"}))]
      (is (= :fast (:from winner))))))

(deftest quorum-returns-first-n
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (with-latency (d/echo :fast)    {:base-ms 30}))
      (d/join r (with-latency (d/echo :medium)  {:base-ms 100}))
      (d/join r (with-latency (d/echo :slowest) {:base-ms 500})))
    (let [first-two (await-spin r
                                #(d/quorum % [:fast :medium :slowest] {:content "vote"} 2))]
      (is (= 2 (count first-two)))
      (is (= #{:fast :medium} (set (map :from first-two)))))))

(deftest pipeline-threads-content
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/echo :a))
      (d/join r (d/echo :b))
      (d/join r (d/echo :c)))
    (let [final (await-spin r #(d/pipeline % [:a :b :c] {:content "x"}))]
      (is (= :c (:from final)))
      (is (= "echo: echo: echo: x" (:content final))))))

(deftest flaky-injects-errors
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (flaky (d/echo :bot) {:error-rate 0.5})))
    (let [n 30
          replies (await-spin r
                              (fn [room]
                                (let [asks (mapv #(d/ask room :bot {:content (str "m-" %)})
                                                 (range n))]
                                  (spindel/spin (spindel/await-all asks)))))]
      (is (= n (count replies)))
      (let [errs (count (filter error? replies))]
        ;; Binomial(30, 0.5) — ~15 ± 5, allow wide band for CI stability
        (is (<= 5 errs 25) (str "expected ~15 errors, got " errs))))))

;; ============================================================================
;; Fork — Step 3
;; ============================================================================

(deftest fork-isolation
  (testing "fork-room produces an independent room; parent unaffected"
    (let [parent (room :parent)]
      (spindel/with-world (:ctx parent)
        (d/join parent (d/scripted :s ["one" "two" "three"])))
      (let [fork (d/fork-room parent)]
        ;; Ask the fork's :s; consumes the fork's first reply.
        (let [r1 (await-spin fork #(d/ask % :s {:content "a"}))]
          (is (= "one" (:content r1))))
        ;; Parent's :s should be untouched: still has all three replies.
        (let [r2 (await-spin parent #(d/ask % :s {:content "a"}))]
          (is (= "one" (:content r2))))
        (d/discard fork)))))

(deftest merge-room-flows-new-entries
  (let [parent (room :parent)]
    (spindel/with-world (:ctx parent)
      (d/join parent (d/scripted :s ["hi"])))
    (let [fork (d/fork-room parent)
          _    (await-spin fork #(d/ask % :s {:content "go"}))
          before-merge (count (d/log parent))]
      (is (= 0 before-merge) "parent log untouched before merge")
      (d/merge-room parent fork)
      (is (= 2 (count (d/log parent)))
          "fork's new entries (ask + reply) flowed into parent"))))

(deftest discard-stops-context
  (let [parent (room :parent)
        fork   (d/fork-room parent)]
    (is (= fork (d/discard fork)) "discard returns the fork handle (context torn down)")))

(deftest discard-is-idempotent
  (testing "a second discard of the same fork is a harmless no-op"
    (let [parent (room :parent-idem)
          fork   (d/fork-room parent)]
      (d/discard fork)
      (is (= fork (d/discard fork)) "re-discard returns the fork without throwing"))))

;; ============================================================================
;; Patterns — Step 4
;; ============================================================================

(deftest iterative-refinement-converges
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/scripted :coder    ["draft-1" "draft-2" "draft-3"]))
      (d/join r (d/scripted :reviewer ["needs work" "needs more" "lgtm"])))
    (let [result (await-spin r
                             #(d/iterative-refinement % :coder :reviewer
                                                      {:content "build login"}
                                                      {:accept? (fn [m] (re-find #"(?i)lgtm" (:content m)))
                                                       :max-iter 5}))]
      (is (= :accepted (:result result)))
      (is (= 2 (:iterations result)))
      (is (= "draft-3" (:content (:draft result))))
      (is (= "lgtm"    (:content (:review result)))))))

(deftest debate-rounds-history
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/scripted :pro ["in-favor-R1"  "in-favor-R2"]))
      (d/join r (d/scripted :con ["against-R1"   "against-R2"]))
      (d/join r (d/scripted :n   ["unclear-R1"   "unclear-R2"])))
    (let [history (await-spin r
                              #(d/debate % [:pro :con :n]
                                         {:rounds 2 :initial-content "AI regulation"}))]
      (is (= 2 (count history)))
      (is (= 3 (count (first history))))
      (is (= #{:pro :con :n} (set (map :from (first history)))))
      (is (every? #(re-find #"R1$" (:content %)) (first history)))
      (is (every? #(re-find #"R2$" (:content %)) (second history))))))

(deftest moderate-pick-fn-drives-turn-taking
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/scripted :a ["A1" "A2"]))
      (d/join r (d/scripted :b ["B1" "B2"]))
      (d/join r (d/scripted :c ["C1" "C2"])))
    (let [pick   (fn [history]
                   (let [order [:a :b :c]
                         i (dec (count history))]
                     (when (< i 6) (nth order (mod i 3)))))
          history (await-spin r
                              #(d/moderate % {:content "?"}
                                           {:pick-fn pick :max-rounds 10}))]
      (is (= 7 (count history)) "1 initial + 6 picked")
      (is (= [nil :a :b :c :a :b :c] (mapv :from history)))
      (is (= ["?" "A1" "B1" "C1" "A2" "B2" "C2"]
             (mapv :content history))))))

(deftest align-on-converges-when-all-accept
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/scripted :mediator ["v2" "v3" "v4-final"]))
      (d/join r (d/scripted :p1 ["needs work" "better" "agree"]))
      (d/join r (d/scripted :p2 ["unclear"    "better" "agree"])))
    (let [result (await-spin r
                             #(d/align-on % :mediator [:p1 :p2] "initial"
                                          {:accept? (fn [m] (re-find #"agree"
                                                                     (:content m)))
                                           :max-rounds 5}))]
      (is (= :converged (:result result)))
      (is (= 2 (:rounds result)))
      (is (every? #(re-find #"agree" (:content %))
                  (:final-critiques result))))))

;; ============================================================================
;; Theory of Mind — the killer primitive
;; ============================================================================

(deftest simulate-reply-leaves-parent-untouched
  (testing "Three ToM probes don't consume parent's scripted state"
    (let [r (room :t)]
      (spindel/with-world (:ctx r)
        (d/join r (d/scripted :alice ["first" "second" "third"])))
      ;; Simulate three times — each fork sees alice's :first reply.
      (dotimes [_ 3]
        (let [imagined (await-spin r
                                   #(d/simulate-reply % :alice {:content "what if?"}))]
          (is (= "first" (:content imagined))
              "every simulation sees alice's CURRENT first reply")))
      ;; Parent log unchanged through all three simulations.
      (is (zero? (count (d/log r)))
          "no entries written to parent room")
      ;; Now actually ask alice in the parent: still has 'first' available.
      (let [real-reply (await-spin r #(d/ask % :alice {:content "real"}))]
        (is (= "first" (:content real-reply))
            "alice's script remained intact through ToM probes")))))

(deftest imagine-conversation-captures-fork-log
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/scripted :alice ["A1" "A2"])))
    (let [{:keys [outcome imagined-log]}
          (await-spin r
                      #(d/imagine-conversation %
                                               (fn [fork-room]
                                                 (d/ask fork-room :alice {:content "go"}))))]
      (is (= "A1" (:content outcome)))
      (is (= 2 (count imagined-log)) "ask + reply in fork log")
      (is (zero? (count (d/log r))) "parent log untouched"))))

;; ============================================================================
;; Algebraic laws (selected; property-based variants are future work)
;; ============================================================================

(deftest pipeline-singleton-is-ask
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/echo :bot)))
    (let [via-pipeline (await-spin r #(d/pipeline % [:bot] {:content "hi"}))
          via-ask      (await-spin r #(d/ask      % :bot   {:content "hi"}))]
      (is (= (:content via-pipeline) (:content via-ask))))))

(deftest fan-out-singleton-wraps-ask
  (let [r (room :t)]
    (spindel/with-world (:ctx r)
      (d/join r (d/echo :bot)))
    (let [via-fanout (await-spin r #(d/fan-out % [:bot] {:content "hi"}))
          via-ask    (await-spin r #(d/ask     % :bot   {:content "hi"}))]
      (is (= 1 (count via-fanout)))
      (is (= (:content (first via-fanout)) (:content via-ask))))))

;; ============================================================================
;; Handler failures answer their caller
;; ============================================================================

(defn- throwing [id]
  (d/participant {:id id :on-message (fn [_ _] (spindel/task (throw (ex-info "handler bug" {:id id}))))}))

(defn- failure-of
  "What `(spin-fn room)` failed with, within 5 s: its ex-data, ::timeout,
   or ::no-failure."
  [r spin-fn]
  (try (let [v (await-spin r spin-fn 5000)]
         (if (= ::timeout v) ::timeout ::no-failure))
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest ask-fails-when-the-target-handler-throws
  (let [r (room :t)]
    (try
      (spindel/with-world (:ctx r)
        (d/join r (throwing :bad))
        (d/join r (throwing :worse))
        (d/join r (d/echo :good)))
      (testing "ask fails promptly with the handler's error"
        (is (= {:id :bad} (failure-of r #(d/ask % :bad {:content "q"})))))
      (testing "fan-out fails with it"
        (is (= {:id :bad} (failure-of r #(d/fan-out % [:good :bad] {:content "q"})))))
      (testing "race fails when every target fails"
        (is (map? (failure-of r #(d/race % [:bad :worse] {:content "q"})))))
      (testing "quorum fails instead of waiting for a reply that never comes"
        (is (map? (failure-of r #(d/quorum % [:good :bad] {:content "q"} 2)))))
      (testing "pipeline fails at the failing stage"
        (is (= {:id :bad} (failure-of r #(d/pipeline % [:good :bad] {:content "q"})))))
      (testing "the participants survive and the asker stubs are gone"
        (is (= "echo: again" (:content (await-spin r #(d/ask % :good {:content "again"})))))
        (is (= #{:bad :worse :good} (set (keys @(:participants r))))))
      (finally (d/close-room! r)))))

(deftest synchronous-on-message-throw-keeps-the-participant-alive
  (let [r (room :t)
        calls (atom 0)]
    (try
      (spindel/with-world (:ctx r)
        (d/join r (d/participant
                   {:id :sync-bad
                    :on-message (fn [_ msg]
                                  (swap! calls inc)
                                  (when (= "boom" (:content msg))
                                    (throw (ex-info "sync bug" {:sync true})))
                                  (spindel/task {:to (:from msg) :content "ok"}))})))
      (is (= {:sync true} (failure-of r #(d/ask % :sync-bad {:content "boom"}))))
      (is (= "ok" (:content (await-spin r #(d/ask % :sync-bad {:content "again"})))))
      (is (= 2 @calls))
      (finally (d/close-room! r)))))
