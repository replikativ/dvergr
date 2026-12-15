(ns dvergr.discourse.llm-budget-test
  "What happens when an agent runs out of money.

   There were NO budget tests, which is how the following shipped: the turn loop
   blocked on a CountDownLatch for `grace-ms` (60s) waiting for a manager
   directive — from inside the participant spin, i.e. on spindel's DRAIN thread,
   under the [:engine/draining?] CAS. Every room in a process shares one
   execution context, so ONE agent exhausting its budget froze the entire
   server's event loop for a full minute. Nothing ever called `directive!`, so
   the latch was never counted down: it was not an occasional stall, it was
   every time.

   And when the stopwatch expired, the loop 'soft-continued' into a wrap-up turn
   — an extra LLM call, charged AFTER the ceiling was hit, chosen by nobody.

   These tests pin the two properties that autopsy demands:
     1. exhaustion ENDS the turn — promptly, holding nothing;
     2. exhaustion spends NOTHING further — no wrap-up turn."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.agent.room-context :as rc]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.agent.process :as proc]
            [dvergr.agent.run :as run]
            [dvergr.agent.turn :as turn]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.model.providers :as providers]
            [dvergr.discourse.attention :as attention]
            [dvergr.room.store.memory :as memory]
            [dvergr.chat.accounting :as acct]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.context :as cc]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.registry :as registry]))

(defn- spendthrift-turn-fn
  "A turn-fn that burns `per-turn` dollars and always wants ANOTHER turn.

   It debits the budget signal directly rather than going through
   `account-usage!`, whose cost comes from the model pricing table — a mock
   model prices at zero, and a test that cannot spend cannot test a ceiling.

   Counts its invocations: an agent that respects its ceiling must stop calling
   this the moment the money is gone. `seen-ctx` captures the chat-ctx so a test
   can play the human who raises the budget."
  [calls per-turn seen-ctx]
  (fn [chat-ctx _opts]
    (swap! calls inc)
    (reset! seen-ctx chat-ctx)
    (spindel/with-world (:spindel-ctx chat-ctx)
      (swap! (:budget-signal chat-ctx) update :used
             + (long (* per-turn acct/MICRODOLLARS-PER-DOLLAR))))
    (cc/add-message! chat-ctx {:role :assistant :content "still working…"})
    :continue))

(defn- ask-and-wait
  "Ask the agent and wait for the participant's turn loop to settle.
   Returns [reply elapsed-ms]. A reply of ::timeout means the loop is STUCK —
   which, before the fix, is exactly what a budget-exhausted agent did."
  [room agent-id wait-ms]
  (let [start (System/nanoTime)
        reply (spindel/with-world (:ctx room)
                (spindel/value (d/ask room agent-id {:content "go"}) wait-ms ::timeout))]
    (is (not= ::timeout reply) "the turn completed")
    [reply (/ (- (System/nanoTime) start) 1e6)]))

(defmacro ^:private with-spender [[room id calls seen-ctx] & body]
  `(let [~room (d/room ~id (ctx/world))
         ~calls (atom 0)
         ~seen-ctx (atom nil)]
     (try
       (spindel/with-world (:ctx ~room)
         (d/join ~room (llm/llm-agent
                        {:id :spender
                         :spec {:provider :mock :model "mock" :system-prompt "spend"}
                         :budget {:dollars 0.01}
                         :run-turn-fn (spendthrift-turn-fn ~calls 0.05 ~seen-ctx)})))
       ~@body
       (finally (d/close-room! ~room)))))

(deftest budget-exhaustion-ends-the-turn-promptly
  (testing "an agent out of budget STOPS — it does not park, and it does not
            hold the engine. Before the fix this blocked the drain thread for
            grace-ms (60s), freezing every room in the process."
    (with-spender [r :budget-t calls seen-ctx]
      (let [[_ elapsed] (ask-and-wait r :spender 10000)]
        (is (< elapsed 5000)
            (str "the turn loop must not hold anything while awaiting a human. "
                 "Took " elapsed "ms — a latch/stopwatch has crept back in."))))))

(deftest budget-exhaustion-spends-nothing-further
  (testing "no wrap-up turn: the ceiling is a ceiling. The old loop answered
            budget exhaustion with ANOTHER LLM call — unbudgeted, over the
            limit, and triggered by a timer rather than by a person."
    (with-spender [r :budget-t2 calls seen-ctx]
      (ask-and-wait r :spender 10000)
      ;; ONE turn ran, blew the ceiling, and the loop ended. A second call would
      ;; be the wrap-up turn — money spent past a limit nobody agreed to lift.
      (is (= 1 @calls)
          (str "expected exactly 1 turn (the one that exhausted the budget); "
               "got " @calls ". A wrap-up turn is spending past the ceiling.")))))

(deftest budget-is-resumable-by-raising-it
  (testing "resumption is an ORDINARY message, not a parked continuation:
            raise the budget, speak again, and the agent carries on. This is the
            whole design — the durable room log is the continuation, which is the
            only kind spindel can have (it has no durable conts)."
    (with-spender [r :budget-t3 calls seen-ctx]
      (ask-and-wait r :spender 10000)
      (is (= 1 @calls) "first ask: one turn, then the ceiling stops it")

      ;; the human raises the room's budget (simmis: room settings → raise-budget!)
      (let [chat-ctx @seen-ctx]
        (is (some? chat-ctx) "the agent ran, so we have its chat-ctx")
        (is (= 1 (rc/raise-budget! (:id r) 1.0))))

      ;; …and speaks. No latch was waiting; the message itself is the resume.
      (ask-and-wait r :spender 10000)
      (is (>= @calls 2)
          "after the budget was raised, an ordinary message must resume work"))))

;; ---------------------------------------------------------------------------
;; A summary made beside the turn (`:race-with-turn`) is spent from the budget

(def ^:private summarizer
  {:id "race-test-summarizer" :name "Race test summarizer" :provider :anthropic
   :capabilities #{:tools} :pricing {:input 1 :output 1}})

(defn- racing-run
  "Ask an agent with a $0.01 budget that compacts beside its turn
   (`:race-with-turn`), with `summarizer` at $1/M: its one summary of 20,000
   input tokens spends $0.02. `turn-fn` is the agent's turn (`:run-turn-fn`);
   `before` and `after` (optional) run before the summary is made and once it
   is accounted; `policy` is the agent's attention policy, `on-room` is given
   the Room before the ask, `redefs` more `with-redefs-fn` bindings. Returns
   `{:budget :exhausted :run :route}`: the chat's budget, the agents the turn loop
   said were out of money and the stored Run of the ask."
  [id turn-fn {:keys [before after policy on-room redefs auto? pause?] :or {auto? true}}]
  (let [room (d/make-room {:id id :ctx (ctx/world) :store (memory/make)})
        seen-ctx (atom nil)
        route (atom nil)
        exhausted (atom [])]
    (try
      (registry/ensure-models-loaded!)
      (registry/register-model! summarizer)
      (with-redefs-fn
        (merge {#'compaction/should-compact? (constantly true)
                #'compaction/maybe-compact!
                (fn [chat-ctx & {:keys [model provider context-window on-response]}]
                  (reset! route [model provider context-window])
                  (reset! seen-ctx chat-ctx)
                  (when before (before))
                  (compaction/summarize-messages [] {:model model :provider :anthropic
                                                     :on-response on-response})
                  (when after (after)))
                #'model-chat/chat (fn [_ _] {:content "summary" :stop-reason :end-turn
                                             :usage {:input-tokens 20000 :output-tokens 0}})
                #'proc/budget-exhausted! (fn [agent-id _] (swap! exhausted conj agent-id))}
               redefs)
        (fn []
          (spindel/with-world (:ctx room)
            (d/join room (llm/llm-agent
                          (cond-> {:id :racer
                                   :spec {:provider :mock :model "mock" :system-prompt "work"}
                                   :budget {:dollars 0.01}
                                   :compaction {:auto? auto? :strategy :race-with-turn :model (:id summarizer)}
                                   :run-turn-fn turn-fn}
                            policy (assoc :attention-policy policy)))))
          (when on-room (on-room room))
          (if pause?
            (let [finished (promise)
                  msg (d/message :human :racer "go")]
              (try
                (run/watch-runs! (:id msg)
                                 (fn [{:keys [type run]}]
                                   (when (and (= type :run/finished) (= (:id msg) (:run/trigger run)))
                                     (deliver finished true))))
                (d/post! room msg)
                (is (true? (deref finished 10000 false)))
                (finally (run/unwatch-runs! (:id msg)))))
            (ask-and-wait room :racer 10000))
          ;; the Run ends once its reply is posted
          (let [deadline (+ (System/currentTimeMillis) 10000)]
            (while (and (seq (run/active-runs (:id room))) (< (System/currentTimeMillis) deadline))
              (Thread/sleep 5)))))
      {:route @route :budget (some-> @seen-ctx cc/get-budget) :exhausted @exhausted
       :messages (d/messages room) :run (first (run/runs room))}
      (finally
        (d/close-room! room)
        (registry/unregister-model! (:id summarizer))))))

(deftest a-summary-made-beside-the-turn-is-spent-from-its-budget
  (testing "a summary landing while the turn runs ends the turn loop at its next check"
    (let [calls (atom 0)
          summarized (promise)
          threshold (atom nil)
          {:keys [budget exhausted route]}
          (racing-run :race-budget-1
                      (fn [chat-ctx _]
                        ;; the first turn wants another, once the summary is in
                        (let [n (swap! calls inc)]
                          (when (= 1 n) (deref summarized 5000 nil))
                          (cc/add-message! chat-ctx {:role :assistant :content "working"})
                          (if (= 1 n) :continue :complete)))
                      {:after #(deliver summarized true)
                       :redefs {#'registry/context-window (constantly 32100)
                                #'compaction/should-compact?
                                (fn [_ & {:keys [context-window]}]
                                  (reset! threshold context-window)
                                  true)}})]
      (is (< 0 @threshold 32100) "reserve request overhead before racing")
      (is (= [(:id summarizer) :anthropic @threshold] route))
      (is (= 20000 (:used budget)) "the summary's spend is the chat's")
      (is (= 20000 (get-in budget [:by-model (:id summarizer) :used])) "under its own model")
      (is (= 1 @calls) "no further turn once the summary spent what was left")
      (is (= [:racer] exhausted))))
  (testing "a summary charged while the turn drains its inclusions: no further paid call"
    ;; the turn's call is answered with money left; a message that arrived
    ;; during it is included at that boundary, and the summary's charge lands
    ;; while it is folded in, after the answer was checked
    (let [calls (atom 0)
          queued (promise)
          go (promise)
          charged (promise)
          classify @#'llm/classify-attention!
          append rc/append-inbound!
          {:keys [exhausted run]}
          (racing-run :race-budget-drain
                      (fn [chat-ctx _]
                        (let [n (swap! calls inc)]
                          (when (= 1 n) (deref queued 5000 nil))
                          (cc/add-message! chat-ctx {:role :assistant :content "working"})
                          (if (= 1 n) :continue :complete)))
                      {:before #(deref go 5000 nil)
                       :after #(deliver charged true)
                       :policy (fn [_] (attention/decision {:memory :include :control :continue
                                                            :at :next-safe-boundary :reason :test/include}))
                       :on-room (fn [room]
                                  (future
                                    (let [deadline (+ (System/currentTimeMillis) 5000)]
                                      (while (and (zero? @calls) (< (System/currentTimeMillis) deadline))
                                        (Thread/sleep 5)))
                                    (let [trigger (some #(when (= "go" (:content %)) %) (d/log room))]
                                      (spindel/with-world (:ctx room)
                                        (d/post! room (d/reply :reviewer :racer "remember this" trigger))))))
                       :redefs {#'llm/classify-attention!
                                (fn [& args] (let [r (apply classify args)] (deliver queued true) r))
                                #'rc/append-inbound!
                                (fn [& args]
                                  (when (some #{"remember this"} args)
                                    (deliver go true)
                                    (deref charged 5000 nil))
                                  (apply append args))}})]
      (is (realized? charged) "the summary was charged while the inclusion was folded in")
      (is (= 1 @calls) "no candidate call is admitted once the budget is spent")
      (is (= [:racer] exhausted))
      (is (= [:waiting :budget-exhausted] [(:run/status run) (:run/reason run)]))))
  (testing "a summary landing after the turn's last check ends it on its budget when joined"
    (let [turned (promise)
          {:keys [budget exhausted run]}
          (racing-run :race-budget-2
                      (fn [chat-ctx _]
                        (cc/add-message! chat-ctx {:role :assistant :content "done"})
                        (deliver turned true)
                        :complete)
                      ;; the summary is made once the turn has answered
                      {:before #(deref turned 5000 nil)})]
      (is (= 20000 (:used budget)))
      (is (= [:racer] exhausted) "the turn ends on its budget, as the room is told")
      (is (= [:waiting :budget-exhausted] [(:run/status run) (:run/reason run)])
          "its reply is posted, and the Run waits on its budget (doc/runs.md)"))))

(deftest a-spent-chat-launches-no-paid-call
  ;; a new message on a chat whose budget is spent: neither its summary nor
  ;; its candidate is called, whether it compacts beside the turn or before it
  (doseq [strategy [:race-with-turn :sync-before-turn]]
    (testing (name strategy)
      (let [room (d/make-room {:id (keyword "spent" (str (name strategy) "-" (random-uuid)))
                               :ctx (ctx/world) :store (memory/make)})
            calls (atom {})
            compactable? (atom false)]
        (try
          (registry/ensure-models-loaded!)
          (registry/register-model! summarizer)
          (with-redefs [providers/ensure-initialized! (constantly nil)
                        chat-agent/messages->api-format (fn [messages _ _] messages)
                        compaction/should-compact? (fn [& _] @compactable?)
                        compaction/maybe-compact!
                        (fn [_ & {:keys [model on-response]}]
                          (when @compactable?
                            (compaction/summarize-messages [] {:model model :provider :anthropic
                                                               :on-response on-response})))
                        ;; every call reports 20,000 input tokens: $0.02 at Haiku's
                        ;; price, past the $0.01 budget
                        model-chat/chat (fn [_ opts]
                                          (swap! calls update (:model opts) (fnil inc 0))
                                          {:content "an answer" :stop-reason :end-turn :tool-calls nil
                                           :usage {:input-tokens 20000 :output-tokens 0}})]
            (spindel/with-world (:ctx room)
              (d/join room (llm/llm-agent
                            {:id :spent
                             :spec {:provider :anthropic :model "claude-haiku-4-5" :system-prompt "work"}
                             :tools #{}
                             :budget {:dollars 0.01}
                             :compaction {:auto? true :strategy strategy :model (:id summarizer)}})))
            (ask-and-wait room :spent 10000)
            (is (= {"claude-haiku-4-5" 1} @calls) "the first message spends the budget")
            ;; its history now needs compacting, and its budget is spent
            (reset! compactable? true)
            (spindel/with-world (:ctx room)
              (d/post! room (d/message :human :spent "and now?")))
            (let [deadline (+ (System/currentTimeMillis) 10000)]
              (while (and (or (< (count (run/runs room)) 2) (seq (run/active-runs (:id room))))
                          (< (System/currentTimeMillis) deadline))
                (Thread/sleep 5)))
            (is (= {"claude-haiku-4-5" 1} @calls) "neither the summarizer nor the candidate is called")
            (is (some #(= [:waiting :budget-exhausted] [(:run/status %) (:run/reason %)])
                      (run/runs room))
                "the message's Run waits on its budget"))
          (finally
            (d/close-room! room)
            (registry/unregister-model! (:id summarizer))))))))

(deftest a-turn-on-a-spent-chat-launches-no-summary
  ;; `run-agent-turn!`'s own compaction, for every caller: its summary is a
  ;; paid call, not launched once the budget is spent
  (let [w (ctx/world)
        summaries (atom 0)]
    (try
      (spindel/with-world w
        (let [c (turn/new-working-ctx {:execution-ctx w :title "spent" :budget-dollars 0.01})]
          (swap! (:budget-signal c) update :used + 20000)
          (with-redefs [providers/ensure-initialized! (constantly nil)
                        chat-agent/messages->api-format (fn [messages _ _] messages)
                        compaction/maybe-compact! (fn [& _] (swap! summaries inc) nil)
                        model-chat/chat (fn [_ _] {:content "an answer" :stop-reason :end-turn :tool-calls nil
                                                   :usage {:input-tokens 10 :output-tokens 0}})]
            (cc/add-message! c {:role :user :content "go"})
            (chat-agent/run-agent-turn! c {:provider :anthropic :model "claude-haiku-4-5"
                                           :tools {} :auto-compact? true}))
          (is (zero? @summaries))))
      (finally (spindel/release-world! w)))))

(deftest racing-compaction-honors-disabled-policy
  (let [calls (atom 0)
        result (racing-run :race-disabled
                           (fn [chat _]
                             (swap! calls inc)
                             (cc/add-message! chat {:role :assistant :content "done"})
                             :complete)
                           {:auto? false})]
    (is (= 1 @calls))
    (is (nil? (:route result)))))

(deftest overflowing-candidate-cannot-race-its-own-summary
  (let [modes (atom [])
        result (racing-run :race-window
                           (fn [chat opts]
                             (swap! modes conj (:auto-compact? opts))
                             (cc/add-message! chat {:role :assistant :content "done"})
                             :complete)
                           {:redefs {#'registry/context-window (constantly 1)}})]
    (is (= [true] @modes))
    (is (nil? (:route result)))))

(deftest later-overflow-joins-and-rechecks-the-racing-summary
  (doseq [fits-after? [false true]]
    (let [overflow (promise)
          finished (promise)
          capacities (atom 0)
          modes (atom [])
          summaries (atom 0)
          result
          (racing-run
           :race-later-overflow
           (fn [chat opts]
             (swap! modes conj [(:auto-compact? opts) (realized? finished)])
             (if (zero? (:turn-number opts))
               :continue
               (do (cc/add-message! chat {:role :assistant :content "done"})
                   :complete)))
           {:redefs
            {#'chat-agent/racing-capacity
             (fn [& _]
               (case (swap! capacities inc)
                 1 500
                 2 (do (deliver overflow true) nil)
                 (when (and (realized? finished) fits-after?) 500)))
             #'compaction/maybe-compact!
             (fn [& _]
               (swap! summaries inc)
               (when (deref overflow 5000 nil) (deliver finished true)))}})]
      (is (= :completed (get-in result [:run :run/status])))
      (is (= 1 @summaries))
      (is (= 3 @capacities))
      (is (= [[false false] [(not fits-after?) true]] @modes)))))

(deftest a-late-summary-charge-cannot-publish-a-paused-exchange
  (let [paused (promise)
        {:keys [run messages exhausted]}
        (racing-run :paused-summary
                    (fn [chat _]
                      (cc/add-message! chat {:role :assistant :content "intermediate"})
                      (deliver paused true)
                      ::llm/paused)
                    {:pause? true :before #(deref paused 5000 nil)})]
    (is (= [:racer] exhausted))
    (is (= [:waiting :budget-exhausted] [(:run/status run) (:run/reason run)]))
    (is (not-any? #(= "intermediate" (:content %)) messages))))
