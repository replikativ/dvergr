(ns dvergr.discourse.llm-test
  "Tests for dvergr.discourse.llm — the LLM-backed participant constructor.
   Uses a mock run-turn-fn to simulate LLM responses; no real API calls."
  (:require [clojure.test :refer [deftest is testing]]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.discourse :as d]
            [dvergr.discourse.attention :as attention]
            [dvergr.discourse.llm :as llm]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as cc]
            [dvergr.chat.outcome :as turn-outcome]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.provider :as model-provider]
            [dvergr.model.providers :as model-providers]
            [dvergr.model.registry :as model-registry]
            [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.agent.run :as run]
            [dvergr.agent.room-context :as room-context]
            [dvergr.room.store :as store]
            [dvergr.room.store.memory :as memory]
            [datahike.api :as dh]
            [dvergr.sandbox.interpreters :as interpreters]))

;; ============================================================================
;; Mock turn-fn — scripts the LLM responses
;; ============================================================================

(defn make-mock-turn-fn
  "Test helper. `script-atom` holds any sequential of [result text] pairs:
   - [:continue text]   adds the assistant message, returns :continue
                        (the agent's loop will call us again)
   - [:complete text]   adds the assistant message, returns :complete
                        (the agent's loop exits)
   - [:error nil]       returns :error
   When the script is exhausted, returns :complete to terminate cleanly."
  [script-atom]
  (fn [chat-ctx _opts]
    (let [script @script-atom]
      (if (empty? script)
        :complete
        (let [[result text] (first script)]
          (swap! script-atom rest)
          (when text
            (cc/add-message! chat-ctx {:role :assistant :content text}))
          result)))))

;; ============================================================================
;; Test helpers
;; ============================================================================

(def ^:private wait-ms
  "How long a test waits for something that must happen: a turn starting, a
   reply, a Run settling. Generous, because the first llm-agent turn of a cold
   JVM pays one-time system-DB and sandbox initialization; a passing test
   never waits it out, since every wait ends as soon as its condition holds."
  30000)

(def ^:private quiet-ms
  "How long a test watches for something that must NOT happen (a stale reply)
   after the event that would have caused it has settled."
  1000)

(defn- test-room
  "A Room in a world of its own, registered under a fresh id (rooms are
   registered JVM-wide by id); its slug is `id`'s name."
  ([id] (test-room id {}))
  ([id opts]
   (d/make-room (merge {:slug (name id) :ctx (runtime-ctx/world)}
                       opts
                       {:id (keyword (str (name id) "-" (random-uuid)))}))))

(defn- test-room-opts
  "`d/make-room` opts for a test Room: a world of its own, a fresh id."
  [opts]
  (test-room (:id opts) (dissoc opts :id)))

(defn- ask-promise
  "Start `(spin-fn room)` (a handle made in the room's world) and return a
   promise of its value."
  [room spin-fn]
  (let [p (promise)]
    (spindel/with-world (:ctx room)
      (spindel/value-async (spin-fn room) (fn [v _err?] (deliver p v))))
    p))

(defn- await-spin
  ([room spin-fn] (await-spin room spin-fn wait-ms))
  ([room spin-fn wait-ms]
   (deref (ask-promise room spin-fn) wait-ms ::timeout)))

(defn- await-condition [pred wait-ms]
  (let [deadline (+ (System/currentTimeMillis) wait-ms)]
    (loop []
      (cond
        (pred) true
        (>= (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 5) (recur))))))

(deftest default-attention-policy-is-structured-and-thread-aware
  (let [root (d/message :human :agent "root")
        same (d/reply :human :agent "correction" root)
        other (d/message :human :agent "another topic")
        same-decision (llm/default-attention-policy
                       {:active-message root :incoming-message same})
        other-decision (llm/default-attention-policy
                        {:active-message root :incoming-message other})]
    (is (= :restart (:control same-decision)))
    (is (= :steer (attention/legacy-action same-decision)))
    (is (= :enqueue (:activation other-decision)))
    (is (= :queue (attention/legacy-action other-decision)))))

(defn- fail-output-store [delegate actor]
  (reify store/PRoomStore
    (-store-room! [_ room-id metadata]
      (store/-store-room! delegate room-id metadata))
    (-load-room [_ id-or-slug]
      (store/-load-room delegate id-or-slug))
    (-delete-room! [_ room-id]
      (store/-delete-room! delegate room-id))
    (-list-rooms [_]
      (store/-list-rooms delegate))
    (-store-message! [_ room-id message]
      (if (= actor (:from message))
        (throw (ex-info "scripted output persistence failure" {:message message}))
        (store/-store-message! delegate room-id message)))
    (-message-thread-root [_ room-id message-id]
      (store/-message-thread-root delegate room-id message-id))
    (-list-messages [_ room-id opts]
      (store/-list-messages delegate room-id opts))
    (-store-run! [_ room-id run]
      (store/-store-run! delegate room-id run))
    (-load-run [_ room-id run-id]
      (store/-load-run delegate room-id run-id))
    (-list-runs [_ room-id opts]
      (store/-list-runs delegate room-id opts))
    store/PAttentionStore
    (-store-attention! [_ room-id fact]
      (store/-store-attention! delegate room-id fact))
    (-list-attention [_ room-id opts]
      (store/-list-attention delegate room-id opts))))

;; ============================================================================
;; Tests
;; ============================================================================

(deftest isolated-room-fork-reuses-the-forked-working-interpreter
  (testing "participant cloning selects the inherited SCI world without registering another"
    (let [parent (test-room :llm-world-parent)
          parent-db (random-uuid)
          fork* (atom nil)]
      (try
        (spindel/with-world (:ctx parent)
          (d/join parent
                  (llm/llm-agent
                   {:id :researcher
                    :spec {:provider :mock :model "mock"}
                    :run-turn-fn (make-mock-turn-fn (atom []))})))
        (is (empty? (interpreters/in-world (:ctx parent)))
            "a joined room participant does not eagerly allocate a room-less fallback")
        (let [working (room-context/ensure-ctx!
                       parent :researcher {:budget-dollars 1.0})
              parent-sci (cc/sci-context-in working (:ctx parent))]
          (is (= 1 (count (interpreters/in-world (:ctx parent)))))
          (is (= [:parent]
                 (:value (sandbox/eval-code
                          parent-sci
                          (format
                           "(def evidence (atom [:parent]))
                            (defn captured-room [] (dvergr.agent/room-id))
                            (def captured-room-fn dvergr.agent/room-id)
                            (def captured-env-get env/get)
                            (def captured-env-set env/set)
                            (env/set \"WORLD\" \"parent\")
                            (def captured-db-exists? datahike.api/database-exists?)
                            (def captured-db-create! datahike.api/create-database)
                            (def captured-db-connect! datahike.api/connect)
                            (def captured-work-serial spindel.work/serial)
                            (def parent-db {:store {:backend :mem :id %s}
                                            :schema-flexibility :read})
                            (captured-db-create! parent-db)
                            (datahike.api/transact (captured-db-connect! parent-db)
                              [{:marker/id :parent}])
                            @evidence"
                           (pr-str parent-db))
                          :execution-context (:ctx parent)))))
          (let [fork (d/fork-room parent {:isolation :ctx})]
            (reset! fork* fork)
            (let [child-working (room-context/lookup (:id fork) :researcher)
                  child-sci (cc/sci-context-in child-working (:ctx fork))]
              (is (not (identical? working child-working)))
              (is (= (:sci-component working) (:sci-component child-working)))
              (is (identical? (:ctx fork) (:spindel-ctx child-working)))
              (is (not (identical? (:db-conn working) (:db-conn child-working)))
                  "child persistence never retains the raw parent connection")
              (is (= 1 (count (interpreters/in-world (:ctx fork))))
                  "the participant factory did not allocate a second interpreter")
              (is (= (:id parent)
                     (:value (sandbox/eval-code
                              parent-sci "(dvergr.agent/room-id)"
                              :execution-context (:ctx parent)))))
              (is (= (:id fork)
                     (:value (sandbox/eval-code
                              child-sci "(dvergr.agent/room-id)"
                              :execution-context (:ctx fork))))
                  "fresh calls resolve the child Room")
              (is (= [(:id fork) (:id fork)]
                     (:value (sandbox/eval-code
                              child-sci
                              "[(captured-room) (captured-room-fn)]"
                              :execution-context (:ctx fork))))
                  "pre-fork helpers and first-class capabilities resolve through the child world")
              (is (= true
                     (:value (sandbox/eval-code
                              child-sci
                              "(let [controller
                                     (captured-work-serial
                                      (fn [value] (spindel.work/task value)))]
                                 (spindel.work/close! controller)
                                 true)"
                              :execution-context (:ctx fork))))
                  "retained FRP constructors allocate against the child Room incarnation")
              (is (= ["parent" "parent"]
                     (:value (sandbox/eval-code
                              child-sci
                              "[(env/get \"WORLD\") (captured-env-get \"WORLD\")]"
                              :execution-context (:ctx fork))))
                  "environment data is inherited through the child world binding")
              (is (= :ok
                     (:value (sandbox/eval-code
                              child-sci
                              "(captured-env-set \"WORLD\" \"child\")"
                              :execution-context (:ctx fork)))))
              (is (= ["child" "child"]
                     (:value (sandbox/eval-code
                              child-sci
                              "[(env/get \"WORLD\") (captured-env-get \"WORLD\")]"
                              :execution-context (:ctx fork)))))
              (is (= ["parent" "parent"]
                     (:value (sandbox/eval-code
                              parent-sci
                              "[(env/get \"WORLD\") (captured-env-get \"WORLD\")]"
                              :execution-context (:ctx parent))))
                  "a retained child mutation does not escape into the parent")
              (is (= [false false]
                     (:value (sandbox/eval-code
                              child-sci
                              "[(datahike.api/database-exists? parent-db)
                                (captured-db-exists? parent-db)]"
                              :execution-context (:ctx fork))))
                  "live ephemeral database handles are disposable across a fork")
              (is (= true
                     (:value (sandbox/eval-code
                              child-sci
                              "(captured-db-create! parent-db)
                               (datahike.api/transact (captured-db-connect! parent-db)
                                 [{:marker/id :child}])
                               (captured-db-exists? parent-db)"
                              :execution-context (:ctx fork)))))
              (is (= [:child]
                     (:value (sandbox/eval-code
                              child-sci
                              "(datahike.api/q
                                 '[:find [?v ...] :where [_ :marker/id ?v]]
                                 @(captured-db-connect! parent-db))"
                              :execution-context (:ctx fork))))
                  "the inherited logical config maps to child-owned physical storage")
              (is (= [:parent]
                     (:value (sandbox/eval-code
                              parent-sci
                              "(datahike.api/q
                                 '[:find [?v ...] :where [_ :marker/id ?v]]
                                 @(captured-db-connect! parent-db))"
                              :execution-context (:ctx parent))))
                  "same-config child writes cannot reach the parent's physical database")
              (is (= [:parent :child]
                     (:value (sandbox/eval-code
                              child-sci
                              "(swap! evidence conj :child)"
                              :execution-context (:ctx fork)))))
              (is (= [:parent]
                     (:value (sandbox/eval-code
                              parent-sci "@evidence"
                              :execution-context (:ctx parent)))))
              (let [binding (runtime-ctx/sandbox-binding
                             (:ctx fork) (:capability-id child-working))
                    physical-config (-> binding :ephemeral-databases vals first :config)]
                (is (dh/database-exists? physical-config))
                (room-context/drop-ctx! (:id fork) :researcher)
                (is (not (dh/database-exists? physical-config))
                    "dropping a world deletes its process-global scratch database"))
              ;; the child's interpreter is released with its working context
              ;; (Spindel: the registry has no entry, no exception)
              (is (nil? (cc/sci-context-in child-working (:ctx fork))))
              (is (some? (cc/sci-context-in working (:ctx parent))) "the parent's stays"))))
        (finally
          (when-let [fork @fork*]
            (d/discard fork))
          (d/close-room! parent))))))

(deftest single-turn-replies
  (testing "Agent replies after a single :complete turn"
    (let [r (test-room :t)
          script (atom [[:complete "Hello, I'm ready to help."]])]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent
                   {:id :researcher
                    :spec {:provider :mock :model "mock"
                           :system-prompt "You are a helpful assistant."}
                    :run-turn-fn (make-mock-turn-fn script)})))
      (let [reply (await-spin r #(d/ask % :researcher
                                        {:content "Tell me something"}))]
        (is (= "Hello, I'm ready to help." (:content reply)))
        (is (= :researcher (:from reply)))
        (is (empty? @script) "script fully consumed")))))

(deftest agent-turn-persists-and-correlates-one-run
  (testing "one inbound trigger owns all model rounds, activity, and final output"
    (let [st (memory/make)
          r (test-room-opts {:id :run-correlated :store st})
          calls (atom 0)
          turn-fn (fn [chat-ctx _opts]
                    (if (= 1 (swap! calls inc))
                      (do
                        (cc/add-message! chat-ctx
                                         {:role :assistant
                                          :content "checking"
                                          :tool-uses [{:tool-use/id "t1"
                                                       :tool-use/name "search"
                                                       :tool-use/input {:q "x"}}]})
                        :continue)
                      (do
                        (cc/add-message! chat-ctx {:role :assistant :content "done"})
                        :complete)))]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :researcher
                                  :spec {:provider :mock :model "mock"}
                                  :run-turn-fn turn-fn})))
      (try
        (let [reply (await-spin r #(d/ask % :researcher {:content "go"}))
              second-reply (await-spin r #(d/ask % :researcher {:content "again"}))
              runs (run/runs r)
              stored (d/messages r {:limit 20})
              activities (filterv #(= :_activity (:to %)) stored)
              activity (first activities)
              run-row (first (filter #(= (:in-reply-to reply) (:run/trigger %)) runs))
              run-id (:run/id run-row)]
          (is (= 3 @calls))
          (is (= 2 (count runs)))
          (is (= :completed (:run/status run-row)))
          (is (= (:in-reply-to reply) (:run/trigger run-row)))
          (is (= run-id (get-in reply [:metadata :run-id])))
          (is (not= run-id (get-in second-reply [:metadata :run-id])))
          (is (= run-id (get-in activity [:metadata :run-id])))
          (is (= 1 (count activities))
              "a new run does not replay historical tool activity")
          (is (= (:thread-root-id reply) (:thread-root-id activity))
              "tool activity projects into the trigger's dedicated thread")
          (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms)))
        (finally
          (d/close-room! r))))))

(deftest targeted-cancel-does-not-cancel-the-next-run
  (testing "a Run-local cancellation token expires with that Run"
    (let [st (memory/make)
          r (test-room-opts {:id :run-cancel-reuse :store st})
          first-started (promise)
          calls (atom 0)
          turn-fn
          (fn [chat-ctx {:keys [cancel?]}]
            (if (= 1 (swap! calls inc))
              (do
                (deliver first-started true)
                (loop []
                  (when-not (cancel?)
                    (Thread/sleep 5)
                    (recur)))
                :complete)
              (do
                (cc/add-message! chat-ctx {:role :assistant :content "second completed"})
                :complete)))]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :worker
                                  :spec {:provider :mock :model "mock"}
                                  :run-turn-fn turn-fn})))
      (try
        (d/post! r (d/message :alice :worker "cancel this run"))
        ;; Creating the first room-bound interpreter can compile SCI/Spindel
        ;; namespaces. Leave enough wall-clock headroom for contended CI hosts;
        ;; the cancellation assertions below still test the semantic deadline.
        (is (= true (deref first-started wait-ms ::timeout)))
        (let [run-id (:run/id (first (run/active-runs (:id r))))]
          (is (uuid? run-id))
          (is (run/cancel-run! run-id))
          (is (await-condition
               #(= :cancelled (:run/status (run/run r run-id)))
               wait-ms)))
        (let [reply (await-spin r #(d/ask % :worker {:content "next run"}))]
          (is (= "second completed" (:content reply)))
          ;; the Run ends once its reply is durable: after the reply
          (is (await-condition
               #(= :completed (:run/status (run/run r (get-in reply [:metadata :run-id]))))
               wait-ms))
          (is (= #{:cancelled :completed}
                 (set (map :run/status (run/runs r)))))
          (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms)))
        (finally
          (d/close-room! r))))))

(deftest run-finish-is-observed-after-durable-output
  (testing "a finished event is a safe frontier for querying correlated output"
    (let [st (memory/make)
          r (test-room-opts {:id :run-output-frontier :store st})
          observed (promise)
          watch-key (random-uuid)
          turn-fn (fn [chat-ctx _opts]
                    (cc/add-message! chat-ctx {:role :assistant :content "durable output"})
                    :complete)]
      (try
        (run/watch-runs!
         watch-key
         (fn [{:keys [type run]}]
           (when (and (= :run/finished type)
                      (= (:id r) (:run/room run)))
             (deliver observed
                      (boolean
                       (some #(and (= (:run/id run) (get-in % [:metadata :run-id]))
                                   (= :worker (:from %)))
                             (d/messages r {:limit 20})))))))
        (spindel/with-world (:ctx r)
          (d/join r (llm/llm-agent {:id :worker
                                    :spec {:provider :mock :model "mock"}
                                    :run-turn-fn turn-fn})))
        (let [reply (await-spin r #(d/ask % :worker {:content "go"}))]
          (is (= "durable output" (:content reply)))
          (is (= true (deref observed wait-ms ::timeout))))
        (finally
          (run/unwatch-runs! watch-key)
          (d/close-room! r))))))

(deftest reply-emission-failure-fails-the-run
  (testing "completion is not recorded when the correlated output cannot persist"
    (let [base (memory/make)
          st (fail-output-store base :worker)
          r (test-room-opts {:id :run-output-failure :store st})
          turn-fn (fn [chat-ctx _opts]
                    (cc/add-message! chat-ctx {:role :assistant :content "lost output"})
                    :complete)]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :worker
                                  :spec {:provider :mock :model "mock"}
                                  :run-turn-fn turn-fn})))
      (try
        (d/post! r (d/message :alice :worker "go"))
        (is (await-condition #(= :failed (:run/status (first (run/runs r)))) wait-ms))
        (let [failed (first (run/runs r))]
          (is (= :reply-emission-failed (:run/reason failed)))
          (is (empty? (filter #(= (:run/id failed) (get-in % [:metadata :run-id]))
                              (d/messages r {:limit 20}))))
          (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms)))
        (finally
          (d/close-room! r))))))

(declare block-until-cancelled-step)

(deftest a-silent-reply-completes-its-run
  (testing "[SKIP] posts nothing, completes the Run and lets the Room close"
    (let [st (memory/make)
          r (test-room-opts {:id :run-silent-reply :store st})
          turn-fn (fn [chat-ctx _opts]
                    (cc/add-message! chat-ctx {:role :assistant :content "[SKIP]"})
                    :complete)]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :worker
                                  :spec {:provider :mock :model "mock"}
                                  :run-turn-fn turn-fn})))
      (try
        (d/post! r (d/message :alice :worker "anything to add?"))
        (is (await-condition #(= :completed (:run/status (first (run/runs r)))) wait-ms))
        (let [completed (first (run/runs r))]
          (is (= :silent (:run/reason completed)))
          (is (empty? (filter #(= :worker (:from %)) (d/messages r {:limit 20})))
              "a silent reply is not posted")
          (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms)))
        (is (nil? (d/close-room! r)) "teardown finds no live Run to wait for")
        (finally
          (d/close-room! r))))))

(deftest a-silent-turn-at-a-budget-boundary-still-waits
  (let [r (test-room :silent-budget {:store (memory/make)})
        calls (atom 0)
        turn (fn [chat _]
               (swap! calls inc)
               (spindel/with-world (:spindel-ctx chat)
                 (swap! (:budget-signal chat) #(assoc % :used (:total %))))
               (cc/add-message! chat {:role :assistant :content "[SKIP]"})
               :continue)]
    (try
      (d/join r (llm/llm-agent {:id :worker :spec {:provider :mock :model "mock"}
                                :run-turn-fn turn}))
      (d/post! r (d/message :alice :worker "go"))
      (is (await-condition #(some? (:run/reason (first (run/runs r)))) wait-ms))
      (is (= [:waiting :budget-exhausted]
             ((juxt :run/status :run/reason) (first (run/runs r)))))
      (is (= 1 @calls))
      (is (not-any? #(= "[SKIP]" (:content %)) (d/log r)))
      (finally (d/close-room! r {:deadline-ms wait-ms})))))

(deftest a-reply-withheld-by-a-wrapper-completes-its-run
  (testing "any wrapper that drops the reply settles the Run, not only silence"
    (let [st (memory/make)
          r (test-room-opts {:id :run-withheld-reply :store st})
          turn-fn (fn [chat-ctx _opts]
                    (cc/add-message! chat-ctx {:role :assistant :content "a real answer"})
                    :complete)
          agent (llm/llm-agent {:id :worker
                                :spec {:provider :mock :model "mock"}
                                :run-turn-fn turn-fn})
          inner (:on-message agent)
          dropping (assoc agent :on-message
                          (fn [p msg] (spindel/task (do (spindel/await (inner p msg)) nil))))]
      (spindel/with-world (:ctx r)
        (d/join r dropping))
      (try
        (d/post! r (d/message :alice :worker "go"))
        (is (await-condition #(= :completed (:run/status (first (run/runs r)))) wait-ms))
        (is (= :withheld (:run/reason (first (run/runs r)))))
        (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms))
        (finally
          (d/close-room! r))))))

(deftest leaving-mid-turn-finishes-the-run
  (testing "a participant that leaves while its turn runs cancels and finishes its Run"
    (let [st (memory/make)
          r (test-room-opts {:id :run-leave-mid-turn :store st})
          entered (promise)
          turn-fn (block-until-cancelled-step entered wait-ms)]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :worker
                                  :spec {:provider :mock :model "mock"}
                                  :run-turn-fn turn-fn})))
      (try
        (d/post! r (d/message :alice :worker "go"))
        (is (= true (deref entered wait-ms ::timeout)))
        (d/leave r :worker)
        (is (await-condition #(= :cancelled (:run/status (first (run/runs r)))) wait-ms))
        (is (= :participant-left (:run/reason (first (run/runs r))))
            (str (:run/error (first (run/runs r)))))
        (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms))
        (is (nil? (d/close-room! r)))
        (finally
          (d/close-room! r))))))

(deftest an-abandoned-turn-keeps-its-run-until-its-call-returns
  (testing "leaving cancels the Run, which stays live until the in-flight call returns"
    (let [st (memory/make)
          r (test-room-opts {:id :run-leave-in-flight :store st})
          entered (promise)
          gate (promise)
          turn-fn (fn [_chat-ctx _opts]
                    (deliver entered true)
                    ;; a call that does not poll :cancel? and ignores the
                    ;; interrupt cancelling the turn's task sends it (K1):
                    ;; it returns once the gate is delivered, never on its
                    ;; own (the escape only ends a test that stopped)
                    (let [escape (+ (System/currentTimeMillis) 300000)]
                      (loop []
                        (when-not (true? (try (deref gate 1000 nil) (catch InterruptedException _ nil)))
                          (when (> (System/currentTimeMillis) escape)
                            (throw (ex-info "the blocked call was never released" {})))
                          (recur))))
                    :complete)]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :worker
                                  :spec {:provider :mock :model "mock"}
                                  :run-turn-fn turn-fn})))
      (try
        (d/post! r (d/message :alice :worker "go"))
        (is (= true (deref entered wait-ms ::timeout)))
        ;; leave joins the participant with the host work it ran (K3): it
        ;; returns once the call has, so the live Run is observed meanwhile
        (let [leaving (future (d/leave r :worker))]
          (is (await-condition #(= [:cancelling] (mapv :run/status (run/active-runs (:id r))))
                               wait-ms)
              "the Run is cancelled but its call still runs")
          (is (not (realized? leaving)) "leave waits for the call")
          (deliver gate true)
          (is (nil? (deref leaving wait-ms ::timeout))))
        (is (await-condition #(= :cancelled (:run/status (first (run/runs r)))) wait-ms))
        (is (= :participant-left (:run/reason (first (run/runs r)))))
        (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms))
        (finally
          (deliver gate true)
          (d/close-room! r))))))

(deftest a-reply-whose-obligation-the-participant-abandoned-is-not-posted
  (testing "leaving while the joined turn's reply is on its way: the abandonment wins the obligation and the reply is not posted"
    (let [r (test-room-opts {:id :run-leave-reply-in-flight :store (memory/make)})
          turn-fn (fn [chat-ctx _opts]
                    (cc/add-message! chat-ctx {:role :assistant :content "an answer after leaving"})
                    :complete)
          claim! @#'d/claim-obligation!
          paused (promise)
          gate (promise)]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :worker :spec {:provider :mock :model "mock"} :run-turn-fn turn-fn})))
      ;; the turn has joined and handed its reply over; the participant's
      ;; emission is held just before it claims the reply's obligation, and
      ;; the interrupt of the participant's cancellation does not cut it
      ;; short (host work an interrupt does not reach, K4)
      (with-redefs [d/claim-obligation! (fn [p token]
                                          (deliver paused true)
                                          (let [escape (+ (System/currentTimeMillis) wait-ms)]
                                            (loop []
                                              (when-not (or (true? (try (deref gate 100 nil)
                                                                        (catch InterruptedException _ nil)))
                                                            (> (System/currentTimeMillis) escape))
                                                (recur))))
                                          (claim! p token))]
        (try
          (d/post! r (d/message :alice :worker "go"))
          (is (= true (deref paused wait-ms ::timeout)))
          (let [leaving (future (d/leave r :worker))]
            (is (await-condition #(= :cancelled (:run/status (first (run/runs r)))) wait-ms)
                "the abandonment settled the Run while the reply waits")
            (deliver gate true)
            (is (nil? (deref leaving wait-ms ::timeout))))
          (is (= :participant-left (:run/reason (first (run/runs r)))))
          (is (not-any? #(= "an answer after leaving" (:content %)) (d/messages r {:limit 20}))
              "no reply is posted for an abandoned obligation")
          (finally
            (deliver gate true)
            (d/close-room! r)))))))

(defn- refuse-terminal-writes [delegate n]
  (let [refused (atom 0)]
    (reify store/PRoomStore
      (-store-room! [_ room-id metadata] (store/-store-room! delegate room-id metadata))
      (-load-room [_ id-or-slug] (store/-load-room delegate id-or-slug))
      (-delete-room! [_ room-id] (store/-delete-room! delegate room-id))
      (-list-rooms [_] (store/-list-rooms delegate))
      (-store-message! [_ room-id message] (store/-store-message! delegate room-id message))
      (-message-thread-root [_ room-id message-id]
        (store/-message-thread-root delegate room-id message-id))
      (-list-messages [_ room-id opts] (store/-list-messages delegate room-id opts))
      (-store-run! [_ room-id run]
        (when-not (and (contains? store/terminal-run-statuses (:run/status run))
                       (<= (swap! refused inc) n))
          (store/-store-run! delegate room-id run)))
      (-load-run [_ room-id run-id] (store/-load-run delegate room-id run-id))
      (-list-runs [_ room-id opts] (store/-list-runs delegate room-id opts))
      store/PAttentionStore
      (-store-attention! [_ room-id fact] (store/-store-attention! delegate room-id fact))
      (-list-attention [_ room-id opts] (store/-list-attention delegate room-id opts)))))

(deftest a-refused-terminal-write-of-a-silent-turn-is-retried
  (testing "the Run stays live while its finish is refused, then completes"
    (let [st (refuse-terminal-writes (memory/make) 2)
          r (test-room-opts {:id :run-silent-retry :store st})
          turn-fn (fn [chat-ctx _opts]
                    (cc/add-message! chat-ctx {:role :assistant :content "[SKIP]"})
                    :complete)]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :worker
                                  :spec {:provider :mock :model "mock"}
                                  :run-turn-fn turn-fn})))
      (try
        (d/post! r (d/message :alice :worker "anything?"))
        (is (await-condition #(= :completed (:run/status (first (run/runs r)))) wait-ms))
        (is (= :silent (:run/reason (first (run/runs r)))))
        (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms))
        (finally
          (d/close-room! r))))))

(deftest multi-turn-loop-continues-until-complete
  (testing "Agent loops :continue → :continue → :complete; reply is the last"
    (let [r (test-room :t)
          script (atom [[:continue "Step 1: thinking..."]
                        [:continue "Step 2: refining..."]
                        [:complete "Final answer."]])]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent
                   {:id :worker
                    :spec {:provider :mock :model "mock"}
                    :budget {:dollars 10.0}
                    :run-turn-fn (make-mock-turn-fn script)})))
      (let [reply (await-spin r #(d/ask % :worker {:content "go"}))]
        (is (= "Final answer." (:content reply)))
        (is (empty? @script) "all three turns ran")))))

;; The old max-turns-hits-budget test is gone — :max-turns is no longer
;; a hard cap. Budget-checkpoint via dvergr.agent.process is the new
;; termination path (escalates to manager when :dollars is exhausted;
;; soft-wraps on grace-timeout). End-to-end coverage of that flow lives
;; in the REPL smoke test for now; a unit test would need a mock
;; chat-ctx whose budget signal can be flipped to exhausted on demand.

(deftest controlled-stop-fails-the-run-without-posting-a-placeholder-and-can-answer-again
  (let [r (test-room-opts {:id :controlled-stop-participant :store (memory/make)})
        calls (atom 0)
        stopped (promise)
        key (random-uuid)
        turn-fn (fn [ctx _]
                  (if (= 1 (swap! calls inc))
                    (do (cc/add-message! ctx {:role :assistant :content "Tool calls: [fixture]"})
                        turn-outcome/repeated-tool-call)
                    (do (cc/add-message! ctx {:role :assistant :content "recovered answer"}) :complete)))]
    (try
      (run/watch-runs! key (fn [{:keys [type run]}]
                             (when (and (= :run/finished type) (= (:id r) (:run/room run)))
                               (deliver stopped run))))
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :worker :spec {:provider :mock :model "mock"} :run-turn-fn turn-fn})))
      (d/post! r (d/message :human :worker "first request"))
      (let [record (deref stopped wait-ms ::timeout)]
        (is (= :failed (:run/status record)))
        (is (= :repeated-tool-call (:run/reason record)))
        (is (not-any? #(= "Tool calls: [fixture]" (:content %)) (d/messages r)))
        (is (some #(and (= :_activity (:to %))
                        (re-find #"repeated identical tool calls" (str (:content %)))) (d/messages r))))
      (is (= "recovered answer" (:content (await-spin r #(d/ask % :worker {:content "try a different task"})))))
      (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms))
      (finally (run/unwatch-runs! key) (d/close-room! r)))))

(deftest cancellation-before-controlled-stop-finalization-keeps-cancel-reason
  (let [r (test-room-opts {:id :cancel-controlled-stop :store (memory/make)})
        stopped (promise) key (random-uuid) stopping (atom nil)
        release d/release-obligation!
        turn-fn (fn [_ {:keys [run-id]}]
                  (reset! stopping run-id)
                  turn-outcome/repeated-tool-call)]
    (try
      (run/watch-runs! key (fn [{:keys [type run]}]
                             (when (and (= :run/finished type) (= (:id r) (:run/room run)))
                               (deliver stopped run))))
      (with-redefs [d/release-obligation!
                    (fn [& args]
                      ;; The stop has been observed, and the participant has
                      ;; reached its existing finalization boundary. Request
                      ;; actual cancellation before that boundary samples it.
                      (when-let [id @stopping]
                        (reset! stopping nil)
                        (run/cancel-run! id))
                      (apply release args))]
        (spindel/with-world (:ctx r)
          (d/join r (llm/llm-agent {:id :worker :spec {:provider :mock :model "mock"} :run-turn-fn turn-fn})))
        (d/post! r (d/message :human :worker "cancel at finalization"))
        (let [record (deref stopped wait-ms ::timeout)]
          (is (= :cancelled (:run/status record)))
          (is (= :cancel-requested (:run/reason record)))
          (is (= :cancel-requested (:run/reason (run/run r (:run/id record)))))
          (is (empty? (run/active-runs (:id r))))))
      (finally (run/unwatch-runs! key) (d/close-room! r)))))

(deftest failed-exchanges-never-publish-intermediate-work
  (doseq [result [:error nil :unknown {:dvergr.discourse.generation/error nil}
                  (assoc turn-outcome/context-limit :extra true)]]
    (testing (pr-str result)
      (let [r (test-room :failed-exchange {:store (memory/make)})
            script (atom [[:continue "partial work"] [result nil] [:complete "recovered"]])
            finished (promise)
            key (random-uuid)]
        (try
          (run/watch-runs! key (fn [{:keys [type run]}]
                                 (when (and (= :run/finished type) (= (:id r) (:run/room run)))
                                   (deliver finished run))))
          (spindel/with-world (:ctx r)
            (d/join r (llm/llm-agent {:id :worker :spec {:provider :mock :model "mock"}
                                      :run-turn-fn (make-mock-turn-fn script)})))
          (d/post! r (d/message :human :worker "first"))
          (let [record (deref finished wait-ms ::timeout)]
            (is (= :failed (:run/status record)))
            (is (= :error (:run/reason record)))
            (is (not-any? #(= "partial work" (:content %)) (d/messages r)))
            (is (some #(and (= :_activity (:to %))
                            (re-find #"turn failed" (str (:content %)))) (d/messages r))))
          (is (= "recovered" (:content (await-spin r #(d/ask % :worker {:content "again"})))))
          (finally (run/unwatch-runs! key) (d/close-room! r)))))))

(deftest silent-failure-does-not-repost-stale-reply
  (testing "a turn that ends with NO error tag and NO new assistant message
            (e.g. provider resolution failed before any generation) must NOT
            re-post the seeded prior reply — #38, the 'repeating' bug"
    (let [r (test-room :t)
          ;; ask 1 answers normally; ask 2's turn completes SILENTLY (no
          ;; message added, no error tag) — the shape a missing provider makes.
          script (atom [[:complete "First answer."]
                        [:complete nil]])]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent
                   {:id :quiet
                    :spec {:provider :mock :model "mock"}
                    :run-turn-fn (make-mock-turn-fn script)})))
      (let [first-reply (await-spin r #(d/ask % :quiet {:content "go"}))]
        (is (= "First answer." (:content first-reply))))
      (let [second-reply (await-spin r #(d/ask % :quiet {:content "again"}) 1500)]
        (is (= ::timeout second-reply)
            (str "the stale prior reply must not be re-posted; got: "
                 (pr-str (:content second-reply))))
        (is (empty? @script) "both script entries consumed")))))

(deftest agent-composes-with-iterative-refinement
  (testing "Two llm-agents (coder + reviewer) drive iterative-refinement"
    (let [r (test-room :t)
          coder-script    (atom [[:complete "draft v1"]
                                 [:complete "draft v2 with fix"]])
          reviewer-script (atom [[:complete "needs work"]
                                 [:complete "lgtm"]])]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent
                   {:id :coder
                    :spec {:provider :mock :model "mock"}
                    :run-turn-fn (make-mock-turn-fn coder-script)}))
        (d/join r (llm/llm-agent
                   {:id :reviewer
                    :spec {:provider :mock :model "mock"}
                    :run-turn-fn (make-mock-turn-fn reviewer-script)})))
      (let [result (await-spin r
                               #(d/iterative-refinement % :coder :reviewer
                                                        {:content "build login"}
                                                        {:accept? (fn [m] (re-find #"(?i)lgtm" (:content m)))
                                                         :max-iter 4})
                               15000)]
        (is (= :accepted (:result result)))
        (is (= "draft v2 with fix" (:content (:draft result))))
        (is (= "lgtm" (:content (:review result))))))))

(deftest agent-composes-with-simulate-reply
  (testing "Theory-of-mind probe on an llm-agent leaves parent state intact"
    (let [r (test-room :t)
          script (atom [[:complete "Hi from the agent"]])]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent
                   {:id :a
                    :spec {:provider :mock :model "mock"}
                    :run-turn-fn (make-mock-turn-fn script)})))
      ;; Probe via fork — script has only one entry. The probe runs in a
      ;; fork; the fork's agent has its OWN script via the factory. But the
      ;; factory in llm-agent re-creates with the SAME `run-turn-fn`, which
      ;; closes over the SAME script atom. So both parent and fork share
      ;; the script — meaning the fork's probe DOES consume the entry.
      ;; This is a documented v1 limitation: the mock script is shared by
      ;; reference; in production each llm-agent has its own (server-side)
      ;; LLM state, so this isn't an issue.
      (let [imagined (await-spin r
                                 #(d/simulate-reply % :a {:content "what if?"}))]
        ;; The fork's agent has its own chat-ctx but shared script atom.
        ;; The reply is "Hi from the agent" — what we expect from the script.
        (is (= "Hi from the agent" (:content imagined)))))))

;; ============================================================================
;; Steerable turn — the ONE-control-plane arbiter
;; ============================================================================
;; A gated step blocks "in the LLM call" polling :cancel? — mirroring the real
;; SSE poll in model.chat (the sleep simulates a slow provider stream, it is
;; the semantics under test, not a coordination patch). `entered` tells the
;; test the call is genuinely in flight before it posts control messages.

(defn- make-queued-turn-fn
  "Each element of `steps-atom` is (fn [chat-ctx opts] -> result), consumed
   one per LLM call. Exhausted → :complete. `calls-log` records the admitted
   model policy each call saw."
  [steps-atom calls-log]
  (fn [chat-ctx opts]
    (swap! calls-log conj
           (select-keys opts [:provider :model :spec :tool-ctx]))
    (let [step (first @steps-atom)]
      (swap! steps-atom rest)
      (if step (step chat-ctx opts) :complete))))

(defn- block-until-cancelled-step
  "Simulates an in-flight streaming call: delivers `entered` on entry, then
   polls :cancel? like the SSE loop. Returns :cancelled when preempted (as
   run-agent-turn! does), :complete if `escape-ms` elapses (test safety net)."
  [entered escape-ms]
  (fn [_chat-ctx {:keys [cancel?]}]
    (deliver entered true)
    (let [t0 (System/currentTimeMillis)]
      (loop []
        (cond
          (and cancel? (cancel?)) :cancelled
          (> (- (System/currentTimeMillis) t0) escape-ms) :complete
          :else (do (Thread/sleep 5) (recur)))))))

(defn- gated-reply-step
  "Blocks until `gate` is delivered (still honoring :cancel?), then adds the
   assistant reply and completes."
  [gate text]
  (fn [chat-ctx {:keys [cancel?]}]
    (loop []
      (cond
        (and cancel? (cancel?)) :cancelled
        (realized? gate) (do (cc/add-message! chat-ctx {:role :assistant :content text})
                             :complete)
        :else (do (Thread/sleep 5) (recur))))))

(defn- reply-step [text]
  (fn [chat-ctx _] (cc/add-message! chat-ctx {:role :assistant :content text}) :complete))

(deftest same-thread-message-steers-mid-turn
  (testing "same-thread content arriving DURING a turn cancels the in-flight call,
            folds in, and the next call answers — nothing lost, nothing stale"
    (let [r        (test-room :steer-room)
          entered  (promise)
          steps    (atom [(block-until-cancelled-step entered wait-ms)
                          (reply-step "steered answer")])
          calls    (atom [])]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :steer-worker
                                  :spec {:provider :mock :model "mock"}
                                  :budget {:dollars 10.0}
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      ;; ask drives the triggering message and awaits the FINAL reply
      (let [reply-f (future (await-spin r #(d/ask % :steer-worker {:content "go"}) wait-ms))]
        (is (true? (deref entered wait-ms ::timeout)) "call 1 in flight")
        ;; Reply inside the active topic: this is steering, not a new job.
        (let [trigger (some #(when (= "go" (:content %)) %) (d/log r))]
          (is trigger "the triggering message is visible in the room log")
          (d/post! r (d/reply :tester :steer-worker
                              "actually, do B instead" trigger)))
        (let [reply @reply-f]
          (is (= "steered answer" (:content reply)))
          (is (= 2 (count @calls)) "call 1 cancelled, call 2 answered"))))))

(deftest different-thread-messages-queue-globally-fifo
  (testing "multiple topics do not cancel the active execution or reorder at hand-back"
    (let [r       (test-room :thread-queue-room)
          entered (promise)
          gate    (promise)
          steps   (atom [(fn [chat-ctx opts]
                           (deliver entered true)
                           ((gated-reply-step gate "first answer") chat-ctx opts))
                         (reply-step "second answer")
                         (reply-step "third answer")
                         (reply-step "fourth answer")])
          calls   (atom [])]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :thread-worker
                                  :spec {:provider :mock :model "mock"}
                                  :budget {:dollars 10.0}
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      (let [first-reply-f
            (future (await-spin r #(d/ask % :thread-worker {:content "topic A"}) wait-ms))]
        (is (true? (deref entered wait-ms ::timeout)) "topic A call is in flight")
        ;; Top-level Messages self-root, so each is a distinct thread.
        (d/post! r (d/message :tester :thread-worker "topic B"))
        (d/post! r (d/message :tester :thread-worker "topic C"))
        (Thread/sleep 150)
        (is (= 1 (count @calls)) "other topics did not preempt topic A")
        (deliver gate true)
        ;; Arrive at the completion/hand-back boundary. Even if this reaches the
        ;; live mailbox before the outer participant resumes, it is newer than B
        ;; and C and therefore must run after both.
        (d/post! r (d/message :tester :thread-worker "topic D"))
        (is (= "first answer" (:content @first-reply-f)))
        (await-condition #(<= 4 (count (filter (fn [m] (= :thread-worker (:from m))) (d/log r))))
                         wait-ms)
        (is (= 4 (count @calls)) "all queued topics start after topic A")
        (let [responses (filter #(= :thread-worker (:from %)) (d/log r))]
          (is (= ["first answer" "second answer" "third answer" "fourth answer"]
                 (mapv :content responses))))))))

(deftest attention-policy-can-queue-same-thread-peer-chatter
  (testing "thread membership does not permanently imply interruption"
    (let [st      (memory/make)
          r       (test-room-opts {:id :peer-attention-room :store st})
          entered (promise)
          gate    (promise)
          steps   (atom [(fn [chat-ctx opts]
                           (deliver entered true)
                           ((gated-reply-step gate "primary answer") chat-ctx opts))
                         (reply-step "peer follow-up answer")])
          calls   (atom [])
          policy  (fn [{:keys [active-message incoming-message] :as context}]
                    (if (and (d/same-thread? active-message incoming-message)
                             (= :peer (:from incoming-message)))
                      (attention/enqueue :test/peer-chatter)
                      (llm/default-attention-policy context)))]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :policy-worker
                                  :spec {:provider :mock :model "mock"}
                                  :budget {:dollars 10.0}
                                  :attention-policy policy
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      (let [reply-f (future (await-spin r #(d/ask % :policy-worker {:content "root"}) wait-ms))]
        (is (true? (deref entered wait-ms ::timeout)) "root call is in flight")
        (let [trigger (some #(when (= "root" (:content %)) %) (d/log r))]
          (d/post! r (d/reply :peer :policy-worker "peer note" trigger)))
        (Thread/sleep 150)
        (is (= 1 (count @calls)) "peer note did not preempt the root call")
        (deliver gate true)
        (is (= "primary answer" (:content @reply-f)))
        (await-condition #(<= 2 (count @calls)) wait-ms)
        (is (= 2 (count @calls)) "peer note became a later execution")
        (let [applied (some #(when (and (= :applied (:attention/status %))
                                        (= :test/peer-chatter
                                           (:attention/reason %)))
                               %)
                            (store/-list-attention st (:id r)
                                                   {:participant :policy-worker}))
              successor (run/run r (:attention/result-run-id applied))]
          (is (uuid? (:attention/result-run-id applied)))
          (is (= "peer note"
                 (:content (some #(when (= (:run/trigger successor) (:id %)) %)
                                 (d/messages r {:limit 30}))))
              "applied enqueue names the exact successor Run"))))))

(deftest attention-policy-cancel-is-run-local-and-future-work-recovers
  (let [r (test-room-opts {:id :policy-cancel-room :store (memory/make)})
        entered (promise)
        steps (atom [(block-until-cancelled-step entered wait-ms)
                     (reply-step "recovered answer")])
        calls (atom [])
        policy (fn [_]
                 (attention/decision {:memory :remember
                                      :control :cancel
                                      :at :now
                                      :reason :test/authorized-cancel}))]
    (try
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :policy-cancel-worker
                                  :spec {:provider :mock :model "mock"}
                                  :budget {:dollars 10.0}
                                  :attention-policy policy
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      (let [first-reply (ask-promise r #(d/ask % :policy-cancel-worker {:content "start"}))]
        (is (true? (deref entered wait-ms ::timeout)))
        (let [trigger (some #(when (= "start" (:content %)) %) (d/log r))]
          (d/post! r (d/reply :reviewer :policy-cancel-worker "stop this run" trigger)))
        (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms))
        (is (= ::timeout (deref first-reply quiet-ms ::timeout))
            "policy cancellation emits no stale reply")
        (is (= :cancelled (:run/status (first (run/runs r)))))
        (is (= "recovered answer"
               (:content (await-spin r #(d/ask % :policy-cancel-worker
                                               {:content "new work"}) wait-ms)))
            "attention cancellation does not poison later executions"))
      (finally
        (d/close-room! r)))))

(deftest attention-policy-suspend-includes-memory-at-safe-boundary
  (let [r (test-room-opts {:id :policy-suspend-room :store (memory/make)})
        entered (promise)
        observed (atom nil)
        inspect-memory
        (fn [chat-ctx _]
          (let [messages (cc/get-messages chat-ctx)
                _ (reset! observed messages)
                included? (some #(re-find #"remember before waiting"
                                          (or (:content %) (:message/content %) ""))
                                messages)]
            (cc/add-message! chat-ctx {:role :assistant
                                       :content (if included? "included" "missing")})
            :complete))
        steps (atom [(block-until-cancelled-step entered wait-ms) inspect-memory])
        calls (atom [])
        policy (fn [_]
                 (attention/decision {:memory :include
                                      :control :suspend
                                      :at :next-safe-boundary
                                      :reason :test/wait}))]
    (try
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :policy-suspend-worker
                                  :spec {:provider :mock :model "mock"}
                                  :budget {:dollars 10.0}
                                  :attention-policy policy
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      (let [first-reply (ask-promise r #(d/ask % :policy-suspend-worker {:content "start"}))]
        (is (true? (deref entered wait-ms ::timeout)))
        (let [trigger (some #(when (= "start" (:content %)) %) (d/log r))]
          (d/post! r (d/reply :reviewer :policy-suspend-worker
                              "remember before waiting" trigger)))
        (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms))
        (is (= ::timeout (deref first-reply quiet-ms ::timeout)))
        (is (= :waiting (:run/status (first (run/runs r)))))
        (is (= :attention-suspended (:run/reason (first (run/runs r)))))
        (is (= "included"
               (:content (await-spin r #(d/ask % :policy-suspend-worker
                                               {:content "resume"}) wait-ms)))
            (pr-str @observed)))
      (finally
        (d/close-room! r)))))

(deftest non-preempting-include-is-admitted-between-provider-rounds
  (let [r (test-room-opts {:id :policy-include-boundary :store (memory/make)})
        entered (promise)
        gate (promise)
        observed (atom nil)
        steps (atom [(fn [_chat-ctx _]
                       (deliver entered true)
                       @gate
                       :continue)
                     (fn [chat-ctx _]
                       (reset! observed (cc/get-messages chat-ctx))
                       (cc/add-message! chat-ctx {:role :assistant :content "done"})
                       :complete)])
        calls (atom [])
        policy (fn [_]
                 (attention/decision {:memory :include
                                      :control :continue
                                      :at :next-safe-boundary
                                      :reason :test/include-next-round}))]
    (try
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :include-worker
                                  :spec {:provider :mock :model "mock"}
                                  :budget {:dollars 10.0}
                                  :attention-policy policy
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      (let [reply-f (future (await-spin r #(d/ask % :include-worker {:content "start"})
                                        wait-ms))]
        (is (true? (deref entered wait-ms ::timeout)))
        (let [trigger (some #(when (= "start" (:content %)) %) (d/log r))]
          (d/post! r (d/reply :reviewer :include-worker "use this next" trigger)))
        (is (await-condition
             #(some (fn [fact]
                      (= :test/include-next-round (:attention/reason fact)))
                    (store/-list-attention (:store r) (:id r)
                                           {:participant :include-worker}))
             wait-ms))
        (deliver gate true)
        (is (= "done" (:content @reply-f)))
        (is (some #(re-find #"use this next"
                            (or (:content %) (:message/content %) ""))
                  @observed)
            "include is visible to the very next provider round"))
      (finally
        (d/close-room! r)))))

(deftest unsupported-attention-remains-deferred-without-becoming-a-new-run
  (let [st (memory/make)
        r (test-room-opts {:id :policy-deferred :store st})
        entered (promise)
        gate (promise)
        calls (atom [])
        steps (atom [(fn [chat-ctx _]
                       (deliver entered true)
                       @gate
                       (cc/add-message! chat-ctx {:role :assistant :content "first"})
                       :complete)])
        policy (fn [_]
                 (attention/decision {:memory :include
                                      :control :integrate
                                      :at :after-tool
                                      :reason :test/provider-boundary}))]
    (try
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :deferred-worker
                                  :spec {:provider :mock :model "mock"}
                                  :attention-policy policy
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      (let [reply-f (future (await-spin r #(d/ask % :deferred-worker {:content "start"})
                                        wait-ms))]
        (is (true? (deref entered wait-ms ::timeout)))
        (let [trigger (some #(when (= "start" (:content %)) %) (d/log r))]
          (d/post! r (d/reply :reviewer :deferred-worker "after the tool" trigger)))
        (is (await-condition
             #(some (fn [fact] (= :deferred (:attention/status fact)))
                    (store/-list-attention st (:id r)
                                           {:participant :deferred-worker}))
             wait-ms))
        (deliver gate true)
        (is (= "first" (:content @reply-f)))
        (Thread/sleep 150)
        (is (= 1 (count @calls)) "deferred input is not silently degraded to enqueue")
        (is (= 1 (count (run/runs r))))
        (is (some #(= :deferred (:attention/status %))
                  (store/-list-attention st (:id r)
                                         {:participant :deferred-worker})))
        (room-context/drop-ctx! (:id r) :deferred-worker)
        (let [restored (room-context/ensure-ctx!
                        r :deferred-worker {:budget-dollars 1.0})]
          (is (not-any? #(re-find #"after the tool"
                                  (or (:content %) (:message/content %) ""))
                        (cc/get-messages restored))
              "a deferred include remains unapplied after reconstruction")))
      (finally
        (d/close-room! r)))))

(deftest include-now-updates-working-memory-before-provider-settles
  (let [st (memory/make)
        r (test-room-opts {:id :policy-include-now :store st})
        entered (promise)
        gate (promise)
        steps (atom [(fn [chat-ctx _]
                       (deliver entered true)
                       @gate
                       (cc/add-message! chat-ctx {:role :assistant :content "done"})
                       :complete)])
        calls (atom [])
        policy (fn [_]
                 (attention/decision {:memory :include
                                      :control :continue
                                      :at :now
                                      :reason :test/include-now}))]
    (try
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :now-worker
                                  :spec {:provider :mock :model "mock"}
                                  :attention-policy policy
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      (let [reply-f (future (await-spin r #(d/ask % :now-worker {:content "start"})
                                        wait-ms))]
        (is (true? (deref entered wait-ms ::timeout)))
        (let [trigger (some #(when (= "start" (:content %)) %) (d/log r))]
          (d/post! r (d/reply :reviewer :now-worker "visible immediately" trigger)))
        (is (await-condition
             #(some (fn [fact]
                      (and (= :applied (:attention/status fact))
                           (= :test/include-now (:attention/reason fact))))
                    (store/-list-attention st (:id r) {:participant :now-worker}))
             wait-ms))
        (is (some #(re-find #"visible immediately"
                            (or (:content %) (:message/content %) ""))
                  (cc/get-messages (room-context/lookup (:id r) :now-worker)))
            "now admission precedes provider settlement")
        (deliver gate true)
        (is (= "done" (:content @reply-f))))
      (finally
        (d/close-room! r)))))

(deftest preempting-include-now-precedes-cancel-settlement
  (let [st (memory/make)
        r (test-room-opts {:id :policy-restart-now :store st})
        entered (promise)
        cancel-seen (promise)
        settle (promise)
        calls (atom 0)
        turn-fn
        (fn [chat-ctx {:keys [cancel?]}]
          (if (= 1 (swap! calls inc))
            (do
              (deliver entered true)
              (loop []
                (if (and cancel? (cancel?))
                  (do (deliver cancel-seen true)
                      @settle
                      :cancelled)
                  (do (Thread/sleep 5) (recur)))))
            (do (cc/add-message! chat-ctx {:role :assistant :content "restarted"})
                :complete)))
        policy (fn [_]
                 (attention/decision {:memory :include
                                      :control :restart
                                      :at :now
                                      :reason :test/restart-now}))]
    (try
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :restart-now-worker
                                  :spec {:provider :mock :model "mock"}
                                  :attention-policy policy
                                  :run-turn-fn turn-fn})))
      (let [reply-f (future (await-spin r #(d/ask % :restart-now-worker
                                                  {:content "start"}) wait-ms))]
        (is (true? (deref entered wait-ms ::timeout)))
        (let [trigger (some #(when (= "start" (:content %)) %) (d/log r))]
          (d/post! r (d/reply :reviewer :restart-now-worker
                              "admit before settle" trigger)))
        (is (true? (deref cancel-seen wait-ms ::timeout)))
        (is (some #(re-find #"admit before settle"
                            (or (:content %) (:message/content %) ""))
                  (cc/get-messages
                   (room-context/lookup (:id r) :restart-now-worker))))
        (deliver settle true)
        (is (= "restarted" (:content @reply-f))))
      (finally
        (deliver settle true)
        (d/close-room! r)))))

(deftest quiescent-include-waits-until-run-exit
  (let [st (memory/make)
        r (test-room-opts {:id :policy-include-quiescent :store st})
        entered (promise)
        gate (promise)
        before-quiescence (atom nil)
        after-quiescence (atom nil)
        contains-note? (fn [messages]
                         (some #(re-find #"only at quiescence"
                                         (or (:content %) (:message/content %) ""))
                               messages))
        steps (atom [(fn [_ _]
                       (deliver entered true)
                       @gate
                       :continue)
                     (fn [chat-ctx _]
                       (reset! before-quiescence (cc/get-messages chat-ctx))
                       (cc/add-message! chat-ctx {:role :assistant :content "first done"})
                       :complete)
                     (fn [chat-ctx _]
                       (reset! after-quiescence (cc/get-messages chat-ctx))
                       (cc/add-message! chat-ctx {:role :assistant :content "second done"})
                       :complete)])
        calls (atom [])
        policy (fn [_]
                 (attention/decision {:memory :include
                                      :control :continue
                                      :at :quiescent
                                      :reason :test/include-quiescent}))]
    (try
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :quiescent-worker
                                  :spec {:provider :mock :model "mock"}
                                  :attention-policy policy
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      (let [reply-f (future (await-spin r #(d/ask % :quiescent-worker
                                                  {:content "start"}) wait-ms))]
        (is (true? (deref entered wait-ms ::timeout)))
        (let [trigger (some #(when (= "start" (:content %)) %) (d/log r))]
          (d/post! r (d/reply :reviewer :quiescent-worker
                              "only at quiescence" trigger)))
        (is (await-condition
             #(some (fn [fact]
                      (= :test/include-quiescent (:attention/reason fact)))
                    (store/-list-attention st (:id r)
                                           {:participant :quiescent-worker}))
             wait-ms))
        (deliver gate true)
        (is (= "first done" (:content @reply-f)))
        (is (not (contains-note? @before-quiescence))
            "provider continuation is earlier than quiescence")
        (is (= "second done"
               (:content (await-spin r #(d/ask % :quiescent-worker
                                               {:content "next run"}) wait-ms))))
        (is (contains-note? @after-quiescence)))
      (finally
        (d/close-room! r)))))

(deftest cancel-directive-mid-turn
  (testing ":directive/cancel PREEMPTS a running turn (it used to queue behind it)"
    (let [r       (test-room :cancel-room)
          entered (promise)
          steps   (atom [(block-until-cancelled-step entered wait-ms)])
          calls   (atom [])]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :cancel-worker
                                  :spec {:provider :mock :model "mock"}
                                  :budget {:dollars 10.0}
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      (let [reply-p (ask-promise r #(d/ask % :cancel-worker {:content "go"}))]
        (is (true? (deref entered wait-ms ::timeout)) "call in flight")
        (d/post! r {:to :cancel-worker :type :directive/cancel})
        (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms))
        (let [reply (deref reply-p quiet-ms ::timeout)]
          ;; turn ended without a reply: ask times out (no stale answer posted)
          (is (= ::timeout reply))
          (is (= 1 (count @calls)) "no second call after cancel"))))))

(defn- probes [r]
  (filterv #(and (= :worker (:from %)) (= :probe/memory-response (:type %))) (d/log r)))

(deftest controls-are-applied-once-across-the-turn-boundary
  (let [r (test-room :control-room {:store (memory/make)})
        gate (promise)
        entered (promise)
        calls (atom 0)
        send! (fn [type payload]
                (d/post! r {:from :observer :to :worker :type type :payload payload}))
        probe! (fn [n]
                 (send! :probe/memory nil)
                 (is (await-condition #(>= (count (probes r)) n) wait-ms))
                 (last (probes r)))
        notes (fn [reply]
                (filterv #{"before" "during"}
                         (map #(or (:message/content %) (:content %))
                              (get-in reply [:payload :messages]))))]
    (try
      (d/join r (llm/llm-agent
                 {:id :worker :spec {:provider :mock :model "mock"}
                  :budget {:dollars 1.0}
                  :run-turn-fn (fn [chat opts]
                                 (swap! calls inc)
                                 (deliver entered chat)
                                 ((gated-reply-step gate "done") chat opts))}))
      (send! :probe/memory-response {:messages []})
      (send! :directive/system-message {:content "before"})
      (is (= ["before"] (notes (probe! 1))))
      (is (empty? (run/runs r)))
      (let [answer (ask-promise r #(d/ask % :worker {:content "go"}))
            chat (deref entered wait-ms nil)]
        (is (some? chat))
        (send! :probe/memory-response {:messages []})
        (send! :directive/raise-budget {:dollars 2.0})
        (send! :directive/system-message {:content "during"})
        (d/post! r {:type :probe/memory :to :worker})
        (is (= ["before" "during"] (notes (probe! 2))))
        (is (= 3000000 (:total (cc/get-budget chat))))
        (is (not (realized? answer)))
        (deliver gate true)
        (is (= "done" (:content (deref answer wait-ms nil))))
        ;; The idle probe is a barrier after the participant passed every mark.
        (is (= ["before" "during"] (notes (probe! 3))))
        (is (= 3000000 (:total (cc/get-budget chat))))
        (is (= [[:worker :observer] [:worker :observer] [:worker :observer]]
               (mapv (juxt :from :to) (probes r))))
        (is (= 1 @calls (count (run/runs r)))))
      (finally
        (deliver gate true)
        (d/close-room! r {:deadline-ms wait-ms})))))

(deftest cancellation-never-publishes-an-intermediate-round
  (let [r (test-room :cancel-partial {:store (memory/make)})
        entered (promise)
        steps (atom [(fn [chat _]
                       (cc/add-message! chat {:role :assistant :content "partial"})
                       :continue)
                     (block-until-cancelled-step entered wait-ms)
                     (reply-step "next")])]
    (try
      (d/join r (llm/llm-agent {:id :worker :spec {:provider :mock :model "mock"}
                                :run-turn-fn (make-queued-turn-fn steps (atom []))}))
      (d/post! r (d/message :tester :worker "go"))
      (is (true? (deref entered wait-ms false)))
      (d/post! r {:to :worker :type :directive/cancel})
      (is (await-condition #(empty? (run/active-runs (:id r))) wait-ms))
      (is (= [:cancelled] (mapv :run/status (run/runs r))))
      (is (= "next" (:content (await-spin r #(d/ask % :worker {:content "again"})))))
      (is (not-any? #(and (= :worker (:from %)) (= "partial" (:content %))) (d/log r)))
      (finally (d/close-room! r {:deadline-ms wait-ms})))))

(deftest switch-model-mid-turn-restarts-call
  (testing ":directive/switch-model cancels the in-flight call and restarts it
            under the swapped spec"
    (let [r       (test-room :switch-room)
          entered (promise)
          steps   (atom [(block-until-cancelled-step entered wait-ms)
                         (reply-step "answer from new model")])
          calls   (atom [])]
      (spindel/with-world (:ctx r)
        (d/join r (llm/llm-agent {:id :switch-worker
                                  :spec {:provider :mock :model "mock-1"}
                                  :budget {:dollars 10.0}
                                  :run-turn-fn (make-queued-turn-fn steps calls)})))
      (let [reply-f (future (await-spin r #(d/ask % :switch-worker {:content "go"}) wait-ms))]
        (is (true? (deref entered wait-ms ::timeout)))
        (d/post! r {:to :switch-worker :type :directive/switch-model :payload {:model "mock-2"}})
        (let [reply @reply-f]
          (is (= "answer from new model" (:content reply)))
          (is (= 2 (count @calls)))
          (is (= "mock-2" (get-in (second @calls) [:spec :model]))
              "restarted call carries the swapped model in its spec")
          (is (= {:provider :mock :model "mock-2"}
                 (select-keys (second @calls) [:provider :model]))
              "the real turn options, not only the diagnostic spec, switch")
          (is (= {:provider :mock :model "mock-2"}
                 (get-in (second @calls) [:tool-ctx :model-policy]))
              "delegation inherits the admitted provider and model")
          (is (= :mock (:provider (second @calls)))
              "omitting provider from the directive preserves the current one"))))))

(deftest idle-switch-drives-the-default-turn-options
  (testing "the shipped run-turn bridge receives the switched provider and model"
    (let [r (test-room :default-switch-room)
          calls (atom [])]
      (try
        (with-redefs [chat-agent/run-agent-turn!
                      (fn [chat-ctx opts]
                        (swap! calls conj opts)
                        (cc/add-message! chat-ctx
                                         {:role :assistant :content "switched"})
                        :complete)]
          (spindel/with-world (:ctx r)
            (d/join r (llm/llm-agent
                       {:id :switch-worker
                        :spec {:provider :old-provider :model "old-model"}})))
          (d/post! r {:to :switch-worker
                      :type :directive/switch-model
                      :payload {:provider :new-provider :model "new-model"}})
          (is (= "switched"
                 (:content
                  (await-spin r #(d/ask % :switch-worker {:content "go"})
                              10000))))
          (is (= {:provider :new-provider :model "new-model"}
                 (select-keys (first @calls) [:provider :model])))
          (is (= {:provider :new-provider :model "new-model"}
                 (get-in (first @calls) [:tool-ctx :model-policy]))))
        (finally
          (d/close-room! r))))))

(deftest omitted-provider-is-completed-from-the-model-registry
  (let [r (test-room :provider-inference-room)
        calls (atom [])]
    (try
      (with-redefs [chat-agent/run-agent-turn!
                    (fn [chat-ctx opts]
                      (swap! calls conj opts)
                      (cc/add-message! chat-ctx
                                       {:role :assistant :content "inferred"})
                      :complete)]
        (spindel/with-world (:ctx r)
          (d/join r (llm/llm-agent
                     {:id :inferred-worker
                      :spec {:model "gpt-5.6-sol"}})))
        (is (= "inferred"
               (:content
                (await-spin r #(d/ask % :inferred-worker {:content "go"})
                            10000))))
        (is (= :openai (:provider (first @calls))))
        (is (= {:provider :openai :model "gpt-5.6-sol"}
               (get-in (first @calls) [:tool-ctx :model-policy]))))
      (finally
        (d/close-room! r)))))

(defn- with-isolated-model-registry [f]
  ;; Lazy loading updates these together; restoring only model definitions can
  ;; leave a true loaded flag attached to an earlier, cold registry.
  (with-redefs-fn {#'model-registry/registry (atom @model-registry/registry)
                   #'model-registry/aliases (atom @model-registry/aliases)
                   #'model-registry/defaults (atom @model-registry/defaults)
                   #'model-registry/models-loaded? (atom @@#'model-registry/models-loaded?)
                   #'model-providers/providers (atom @model-providers/providers)}
    f))

(deftest inferred-provider-reaches-the-default-formatter
  (with-isolated-model-registry
    (fn []
      (let [r (test-room :provider-formatter-room)
            model-id "formatter-inference-test-model"
            formatted (atom [])
            calls (atom [])
            formatter (reify model-provider/MessageFormatter
                        (format-messages [_ messages model]
                          (swap! formatted conj {:messages messages :model model})
                          messages))]
        (try
          (model-registry/register-model!
           {:id model-id :provider :inferred-test-provider})
          (model-providers/register! :inferred-test-provider formatter)
          (with-redefs [model-chat/chat
                        (fn [messages opts]
                          (swap! calls conj {:messages messages :opts opts})
                          {:content "formatted"
                           :tool-calls []
                           :usage {:input-tokens 1 :output-tokens 1}
                           :stop-reason :end-turn})]
            (spindel/with-world (:ctx r)
              (d/join r (llm/llm-agent
                         {:id :formatter-worker
                          :spec {:model model-id}
                          :tools {}})))
            (is (= "formatted"
                   (:content
                    (await-spin r #(d/ask % :formatter-worker {:content "go"})
                                10000))))
            (is (= model-id (:model (first @formatted))))
            (is (= {:provider :inferred-test-provider :model model-id}
                   (select-keys (:opts (first @calls)) [:provider :model]))))
          (finally
            (d/close-room! r)))))))

(deftest isolated-formatter-scope-preserves-a-cold-model-registry
  (with-redefs-fn {#'model-registry/registry (atom model-registry/default-models)
                   #'model-registry/aliases (atom {})
                   #'model-registry/defaults (atom {})
                   #'model-registry/models-loaded? (atom false)
                   #'model-providers/providers (atom {})}
    #(let [fireworks-model "accounts/fireworks/models/kimi-k2p5"]
       (with-isolated-model-registry
         (fn []
           (model-registry/ensure-models-loaded!)
           (is (true? @@#'model-registry/models-loaded?))
           (is (some? (model-registry/get-model fireworks-model)))))
       (is (false? @@#'model-registry/models-loaded?)
           "The outer lazy-load flag is restored with its model registry")
       (is (= model-registry/default-models @model-registry/registry))
       (is (empty? @model-registry/aliases))
       (is (empty? @model-registry/defaults))
       (model-registry/ensure-models-loaded!)
       (is (some? (model-registry/get-model fireworks-model))
           "Lazy model loading still works after the isolated scope"))))

(deftest fork-snapshots-the-latest-switched-spec
  (let [parent (test-room :switched-fork-parent)
        fork* (atom nil)
        calls (atom [])
        turn-fn (fn [chat-ctx opts]
                  (swap! calls conj
                         {:ctx (spindel/current-world)
                          :provider (:provider opts)
                          :model (:model opts)
                          :model-policy (get-in opts [:tool-ctx :model-policy])})
                  (cc/add-message! chat-ctx {:role :assistant :content "ok"})
                  :complete)]
    (try
      (spindel/with-world (:ctx parent)
        (d/join parent
                (llm/llm-agent {:id :fork-worker
                                :spec {:provider :mock :model "mock-1"}
                                :run-turn-fn turn-fn})))
      ;; The ask follows the directive in the participant's FIFO, so completion
      ;; is also an acknowledgement that the parent applied the switch.
      (d/post! parent {:to :fork-worker
                       :type :directive/switch-model
                       :payload {:model "mock-2"}})
      (is (= "ok" (:content
                   (await-spin parent
                               #(d/ask % :fork-worker {:content "parent"})
                               10000))))
      (let [fork (d/fork-room parent {:isolation :ctx})]
        (reset! fork* fork)
        (is (= "ok" (:content
                     (await-spin fork
                                 #(d/ask % :fork-worker {:content "child"})
                                 10000))))
        (d/post! parent {:to :fork-worker
                         :type :directive/switch-model
                         :payload {:model "mock-3"}})
        (is (= "ok" (:content
                     (await-spin parent
                                 #(d/ask % :fork-worker {:content "parent again"})
                                 10000))))
        (is (= "ok" (:content
                     (await-spin fork
                                 #(d/ask % :fork-worker {:content "child again"})
                                 10000))))
        (is (= ["mock-2" "mock-2" "mock-3" "mock-2"]
               (mapv :model @calls))
            "the child snapshots the latest parent spec and then diverges")
        (is (identical? (:ctx parent) (:ctx (first @calls))))
        (is (identical? (:ctx fork) (:ctx (second @calls)))
            "the cloned participant executes in the fork's context")
        (is (every? #(= {:provider :mock :model (:model %)}
                        (:model-policy %))
                    @calls)))
      (finally
        (when-let [fork @fork*]
          (d/discard fork))
        (d/close-room! parent)))))

(deftest a-fork-clone-keeps-the-reply-hook-and-room-safety
  (testing "the fork factory rebuilds the agent with its :on-reply and :room-safe?"
    (let [r (test-room :llm-factory-options)
          hook (fn [content] {:content content :notes []})
          captured (atom [])
          orig llm/llm-agent]
      (try
        (spindel/with-world (:ctx r)
          (let [bare (llm/llm-agent {:id :bare :spec {:provider :mock :model "mock"}
                                     :room-safe? false :on-reply hook
                                     :run-turn-fn (make-mock-turn-fn (atom []))})
                safe (llm/llm-agent {:id :safe :spec {:provider :mock :model "mock"}
                                     :on-reply hook
                                     :run-turn-fn (make-mock-turn-fn (atom []))})]
            (with-redefs [llm/llm-agent (fn [opts] (swap! captured conj opts) (orig opts))]
              ((:factory bare) (:ctx r))
              ((:factory safe) (:ctx r)))))
        (let [[bare-clone safe-clone] @captured]
          (is (identical? hook (:on-reply bare-clone)))
          (is (false? (:room-safe? bare-clone)) "a bare agent's clone stays bare")
          (is (identical? hook (:on-reply safe-clone)))
          (is (false? (:room-safe? safe-clone))
              "a room-safe agent's clone is built bare: its wrappers re-wrap it through the factory, once"))
        (finally (d/close-room! r))))))

(deftest a-fork-clone-behaves-like-its-original
  (testing "a room-safe agent's clone strips a leaked annotation; a bare agent's clone does not"
    (doseq [[safe? expected] [[true "hi"] [false "[bob · 10:00] hi"]]]
      (let [r (test-room (keyword (str "llm-clone-" safe?)))]
        (try
          (spindel/with-world (:ctx r)
            (let [p (llm/llm-agent {:id :cl :spec {:provider :mock :model "mock"}
                                    :room-safe? safe?
                                    :run-turn-fn (make-mock-turn-fn (atom [[:complete "[bob · 10:00] hi"]]))})]
              (d/join r ((:factory p) (:ctx r)))))
          (is (= expected (:content (await-spin r #(d/ask % :cl {:content "go"}) 10000)))
              (str "room-safe? " safe?))
          (finally (d/close-room! r)))))))

(deftest context-limit-reaches-room-in-both-strategies
  (doseq [strategy [:race-with-turn :sync-before-turn]]
    (let [room (test-room-opts {:id strategy :store (memory/make)})
          stopped (promise)
          key (random-uuid)
          calls (atom 0)]
      (try
        (run/watch-runs! key (fn [{:keys [type run]}]
                               (when (and (= :run/finished type) (= (:id room) (:run/room run)))
                                 (deliver stopped run))))
        (with-redefs [chat-agent/turn-window (constantly 1)
                      model-chat/chat (fn [& _] (swap! calls inc) (throw (ex-info "unexpected call" {})))]
          (spindel/with-world (:ctx room)
            (d/join room (llm/llm-agent {:id :worker :spec {:provider :mock :model "mock"}
                                         :compaction {:auto? true :strategy strategy}})))
          (d/post! room (d/message :human :worker "a task larger than one token"))
          (let [record (deref stopped wait-ms ::timeout)]
            (is (= :failed (:run/status record)))
            (is (= :context-limit (:run/reason record)))
            (is (zero? @calls))))
        (finally (run/unwatch-runs! key) (d/close-room! room))))))

(deftest listener-session-failures-do-not-publish-or-repeat-cleanup
  (doseq [phase [:open :close]]
    (let [r (test-room :session-failure {:store (memory/make)})
          trigger (d/message :human :worker "go")
          calls (atom [])
          finished (promise)
          open! (fn [{:keys [chat-ctx]}]
                  (swap! calls conj :open)
                  (when (= phase :open) (throw (ex-info "open failed" {})))
                  {:exchange! (fn [_]
                                (swap! calls conj :exchange)
                                (cc/add-message! chat-ctx {:role :assistant :content "do not publish"})
                                :complete)
                   :close! (fn [] (swap! calls conj :close) (throw (ex-info "close failed" {})))})]
      (try
        (run/watch-runs! (:id trigger)
                         (fn [{:keys [type run]}]
                           (when (and (= :run/finished type) (= (:id trigger) (:run/trigger run)))
                             (deliver finished run))))
        (spindel/with-world (:ctx r)
          (d/join r (llm/llm-agent {:id :worker :spec {:provider :mock :model "mock"}
                                    :open-turn! open!})))
        (d/post! r trigger)
        (let [record (deref finished wait-ms nil)]
          (is (= :failed (:run/status record)))
          (is (= (if (= :open phase) :error :cleanup-error) (:run/reason record)))
          (is (= (if (= :open phase) [:open] [:open :exchange :close]) @calls))
          (is (not-any? #(= "do not publish" (:content %)) (d/messages r))))
        (finally
          (run/unwatch-runs! (:id trigger))
          (d/close-room! r))))))

(deftest a-failure-reply-is-admitted-without-a-turn
  (testing "a handler failure answering the agent enters its context and starts no turn"
    (let [r (test-room-opts {:id :failure-reply :store (memory/make)})
          turns (atom 0)]
      (try
        (spindel/with-world (:ctx r)
          (d/join r (llm/llm-agent
                     {:id :writer
                      :spec {:provider :mock :model "mock" :system-prompt "You write."}
                      :run-turn-fn (fn [chat-ctx _]
                                     (swap! turns inc)
                                     (cc/add-message! chat-ctx {:role :assistant :content "done"})
                                     :complete)})))
        (let [sent (d/message :writer :program "please check" nil {:role :assistant})
              failure (merge (d/reply :program :writer "" sent)
                             (select-keys (d/handler-failure :program sent (ex-info "Operation denied" {:op :x}))
                                          [:content :metadata]))]
          (d/post! r sent)
          (d/post! r failure)
          (is (await-condition
               #(some (fn [m] (= :handler-failure (:attention/reason m)))
                      (store/-list-attention (:store r) (d/conversation-id r) {:participant :writer}))
               wait-ms)
              "the failure is admitted as an included fact")
          (Thread/sleep quiet-ms)
          (is (zero? @turns) "no turn answers the failure")
          (is (= 2 (count (d/messages r))) "and nothing was posted"))
        (finally (d/close-room! r))))))
