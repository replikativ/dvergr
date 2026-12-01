(ns dvergr.discourse.preparation-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.room-context :as room-context]
            [dvergr.agent.run :as run]
            [dvergr.chat.context :as chat-context]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.sandbox.work :as sandbox-work]
            [dvergr.room.store.memory :as memory]
            [dvergr.room.registry :as registry]
            [dvergr.substrate.load :as load]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.sandbox.interpreters :as interpreters]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util.concurrent CountDownLatch]))

(defn- wait-for-release! [^CountDownLatch gate]
  ;; Model a host loader which cannot promise immediate interruption. A Future
  ;; cancellation acknowledgement must not be mistaken for physical completion.
  (loop []
    (when-not (try (.await gate) true
                   (catch InterruptedException _ false))
      (recur))))

(defn- ask! [room actor text timeout-ms]
  (binding [spindel/*world* (:ctx room)]
    (spindel/value (d/ask room actor {:content text}) timeout-ms ::timeout)))

(deftest namespace-preparation-does-not-own-the-engine-drain
  (let [room (d/make-room {:id :preparation-progress :ctx (ctx/world) :store (memory/make)})
        entered (promise)
        gate (CountDownLatch. 1)
        require! load/require!
        calls (atom 0)]
    (try
      (with-redefs [load/require!
                    (fn [symbol]
                      (when (= 'dvergr.intake.bash symbol)
                        (deliver entered {:ctx spindel/*world* :in-run? (boolean (spindel/active-run))})
                        (wait-for-release! gate))
                      (require! symbol))]
        (d/join room (d/echo :sibling (:ctx room)))
        (d/join room
                (llm/llm-agent {:id :agent :tools #{}
                                :spec {:provider :test :model "fixture"}
                                :run-turn-fn (fn [ctx _]
                                               (swap! calls inc)
                                               (chat-context/add-message!
                                                ctx {:role :assistant :content "ready"})
                                               :complete)}))
        (d/post! room (d/message :human :agent "prepare"))
        (let [worker (deref entered 30000 ::timeout)]
          (is (not= ::timeout worker))
          (is (identical? (:ctx room) (:ctx worker)))
          (is (false? (:in-run? worker)) "native setup never runs inside an engine run")
          (is (not= ::timeout (ask! room :sibling "progress" 3000))
              "same-room routing and a sibling reactive handler progress while the loader is blocked")
          (is (zero? @calls))
          (is (= ::preparation/not-quiescent
                 (try (d/fork-room room {:clone-participants? false}) nil
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
              "a partially installed world is never snapshotted"))
        (.countDown gate)
        (let [answer (ask! room :agent "continue" 30000)]
          (is (not= ::timeout answer))))
      (finally
        (.countDown gate)
        (d/close-room! room)))))

(deftest departed-participant-retains-preparation-until-physical-cleanup
  (let [room (d/make-room {:id :preparation-cancel :ctx (ctx/world) :store (memory/make)})
        entered (promise)
        gate (CountDownLatch. 1)
        release-observed (promise)
        loader-exited (promise)
        left-routing (promise)
        left (atom nil)
        require! load/require!
        release! chat-context/release-sci-in!
        model-calls (atom 0)
        baseline (count (interpreters/in-world (:ctx room)))]
    (try
      (with-redefs [load/require!
                    (fn [symbol]
                      (when (= 'dvergr.intake.bash symbol)
                        (deliver entered true)
                        (try (wait-for-release! gate) (finally (deliver loader-exited true))))
                      (require! symbol))
                    chat-context/release-sci-in!
                    (fn [ctx execution-ctx]
                      (deliver release-observed
                               (realized? loader-exited))
                      (release! ctx execution-ctx))]
        (d/join room
                (llm/llm-agent {:id :agent :tools #{}
                                :spec {:provider :test :model "fixture"}
                                :run-turn-fn (fn [_ _] (swap! model-calls inc) :complete)}))
        (d/post! room (d/message :human :agent "prepare"))
        (is (= true (deref entered 30000 ::timeout)))
        (add-watch (:participants room) ::departed
                   (fn [_ _ _ ps] (when-not (contains? ps :agent) (deliver left-routing true))))
        (reset! left (future (d/leave room :agent)))
        (is (true? (deref left-routing 5000 false)))
        (is (not (realized? @left)))
        (is (nil? (get @(:participants room) :agent)))
        (is (nil? (room-context/lookup (:id room) :agent)))
        (is (not (realized? release-observed))
            "abandonment cannot release an interpreter a live loader still holds")
        (is (= (inc baseline)
               (count (interpreters/in-world (:ctx room)))))
        (is (seq (get @(:meta room) preparation/leases-key))
            "leaving routing does not drop physical resource ownership")
        (is (= :stuck (:status (d/close-room! room {:deadline-ms 100}))))
        (is (identical? room (registry/lookup (:id room))))
        (.countDown gate)
        (is (nil? (deref @left 5000 ::timeout)))
        (is (true? (deref release-observed 5000 false))
            "SCI release follows physical exit from the loader")
        (is (empty? (filter #(= :agent (:from %)) (d/messages room))))
        (is (nil? (d/close-room! room)))
        (is (zero? @model-calls))
        (is (nil? (room-context/lookup (:id room) :agent)))
        (is (empty? (run/active-runs (:id room))))
        (is (empty? (preparation/open-leases room))))
      (finally
        (.countDown gate)
        (remove-watch (:participants room) ::departed)
        (when @left (deref @left 5000 nil))
        (d/close-room! room)))))

(deftest failed-preparation-cleanup-cannot-advance-to-model-execution
  (let [room (d/room :preparation-cleanup-failure (ctx/world))
        model-calls (atom 0)
        fail? (atom true)
        stage! room-context/stage-ctx!]
    (try
      (d/join room (llm/llm-agent {:id :agent :spec {:provider :test :model "fixture"}
                                   :run-turn-fn (fn [_ _] (swap! model-calls inc) :complete)}))
      (with-redefs [room-context/stage-ctx!
                    (fn [target agent opts lease own!]
                      (own! #(when @fail? (throw (ex-info "injected cleanup failure" {}))))
                      (stage! target agent opts lease own!))]
        (doseq [text ["prepare" "retry before recovery"]]
          (is (= ::preparation/cleanup-failed
                 (try (ask! room :agent text 30000)
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          (is (zero? @model-calls)))
        (let [[lease :as leases] (preparation/open-leases room)]
          (is (= 1 (count leases)))
          (is (false? ((:finished? lease))))
          (is (= ::preparation/cleanup-failed
                 (try ((:join! lease) 100) nil
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))
      (finally (reset! fail? false) (d/close-room! room)))))

(deftest delayed-leave-never-removes-a-replacement-participant
  (let [room (d/room :preparation-leave-generation (ctx/world))
        original (d/join room (d/echo :agent (:ctx room)))
        entered (promise)
        gate (CountDownLatch. 1)
        cancel preparation/cancel-participant!]
    (try
      (with-redefs-fn
        {#'preparation/cancel-participant!
         (fn [target participant]
           (when (identical? (:active participant) (:active original))
             (deliver entered true)
             (.await gate))
           (cancel target participant))}
        (fn []
          (let [left (future (d/leave room :agent (:participant/incarnation original)))]
            (is (= true (deref entered 3000 ::timeout)))
            (let [replacement (d/join room original)]
              (doseq [field [:active :topics :cursor :arbitration :obligations]]
                (is (not (identical? (field original) (field replacement)))))
              (.countDown gate)
              (is (nil? (deref left 3000 ::timeout)))
              (is (= (:participant/incarnation replacement)
                     (:participant/incarnation (get @(:participants room) :agent))))
              (d/leave room :agent (:participant/incarnation original))
              (is (identical? (:active replacement)
                              (:active (get @(:participants room) :agent))))))))
      (finally
        (.countDown gate)
        (d/close-room! room)))))

(deftest failed-close-drain-is-retained-and-exclusively-retryable
  (let [room (d/room :preparation-close-recovery (ctx/world))
        calls (atom 0)
        retry-entered (promise)
        gate (CountDownLatch. 1)
        drain preparation/drain-room!
        retrying (atom nil)]
    (try
      (with-redefs [preparation/drain-room!
                    (fn [target]
                      (case (swap! calls inc)
                        1 (throw (ex-info "injected unconfirmed physical drain" {}))
                        2 (do (deliver retry-entered true) (.await gate) (drain target))
                        (drain target)))]
        (is (thrown? clojure.lang.ExceptionInfo (d/close-room! room)))
        (let [token (get-in @(:meta room) [:dvergr/fork-transfer-state :token])]
          (is (= :recovery-required (get-in @(:meta room) [:dvergr/fork-transfer-state :state])))
          (is (identical? room (registry/lookup (:id room))))
          (reset! retrying (future (d/close-room! room)))
          (is (= true (deref retry-entered 3000 ::timeout)))
          (is (= token (get-in @(:meta room) [:dvergr/fork-transfer-state :token])))
          (is (= ::registry/lifecycle-in-progress
                 (try (d/close-room! room) nil
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          (is (= :tearing-down (get-in @(:meta room) [:dvergr/fork-transfer-state :state])))
          (.countDown gate)
          (is (nil? (deref @retrying 3000 ::timeout)))))
      (finally
        (.countDown gate)
        (when @retrying (deref @retrying 3000 nil))
        (d/close-room! room)))))

(defn- close-fixture-rooms! [ids & [opts]]
  (let [list-rooms registry/list-rooms]
    (with-redefs [registry/list-rooms
                  (fn [& {:keys [where]}]
                    (list-rooms :where #(and (contains? ids (:id %))
                                             (or (nil? where) (where %)))))]
      (d/close-registered-rooms! (or opts {})))))

(deftest shared-root-shutdown-waits-for-pre-cache-preparation
  (let [parent (d/room :shutdown-parent (ctx/world))
        child (d/fork-room parent {:isolation :none :clone-participants? false})
        entered (promise)
        interrupted (promise)
        gate (CountDownLatch. 1)
        model-calls (atom 0)
        stage! room-context/stage-ctx!]
    (try
      (d/join child (llm/llm-agent {:id :agent :spec {:provider :test :model "fixture"}
                                    :run-turn-fn (fn [_ _] (swap! model-calls inc) :complete)}))
      (with-redefs [room-context/stage-ctx!
                    (fn [& args]
                      (deliver entered true)
                      (try (.await gate)
                           (catch InterruptedException _
                             (deliver interrupted true)
                             (wait-for-release! gate)))
                      (apply stage! args))]
        (d/post! child (d/message :human :agent "prepare"))
        (is (true? (deref entered 30000 false)))
        (is (nil? (room-context/lookup (:id child) :agent)))
        (is (identical? (:ctx parent) (:ctx child)))
        (let [result (close-fixture-rooms! #{(:id parent) (:id child)} {:deadline-ms 200})]
          (is (contains? (:stuck result) (:id parent)))
          (is (contains? (:stuck result) (:id child)))
          (is (true? (deref interrupted 5000 false)))
          (is (identical? child (registry/lookup (:id child))))
          (is (identical? parent (registry/lookup (:id parent)))))
        (.countDown gate)
        (is (empty? (:stuck (close-fixture-rooms! #{(:id parent) (:id child)} {:deadline-ms 5000}))))
        (is (every? #(nil? (registry/lookup (:id %))) [parent child]))
        (is (spindel/complete? (:ctx parent)))
        (is (zero? @model-calls)))
      (finally (.countDown gate) (d/close-room! child) (d/close-room! parent)))))

(deftest shutdown-refuses-an-unexpected-late-room-before-releasing-contexts
  (let [room (d/room :shutdown-original (ctx/world))
        late (atom nil)
        close! d/close-room!]
    (try
      (with-redefs [d/close-room!
                    (fn [target opts]
                      (let [result (close! target opts)]
                        (when (and (identical? room target) (d/room-closed? room) (nil? @late))
                          (reset! late (d/room :shutdown-late (ctx/world))))
                        result))]
        (let [result (close-fixture-rooms! #{:shutdown-original :shutdown-late})]
          (is (= [:shutdown-original] (:closed result)))
          (is (= {:shutdown-late {:registered-during-shutdown true}} (:stuck result)))))
      (is (identical? @late (registry/lookup :shutdown-late)))
      (d/join @late (d/echo :agent (:ctx @late)))
      (is (= "echo: alive" (:content (ask! @late :agent "alive" 3000))))
      (is (= {:closed [:shutdown-late] :stuck {}} (close-fixture-rooms! #{:shutdown-original :shutdown-late})))
      (finally
        (when @late (d/close-room! @late))
        (d/close-room! room)))))

(deftest shutdown-retry-preserves-physical-acknowledgements
  (let [ids [:shutdown-first :shutdown-second]
        rooms (mapv #(d/room % (ctx/world)) ids)
        shutdown! #(close-fixture-rooms! (set ids))
        completed (atom #{})
        close! d/close-room!
        first-closed (atom nil)]
    (try
      (doseq [room rooms]
        (spindel/on-complete (:ctx room) #(swap! completed conj (:id room))))
      (with-redefs [d/close-room!
                    (fn [room opts]
                      (when (and @first-closed (not (identical? room @first-closed)))
                        (throw (ex-info "injected shutdown interruption" {})))
                      ;; Complete the first room before injecting the failure.
                      (let [result (close! room (assoc opts :deadline-ms 5000))]
                        (reset! first-closed room)
                        result))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"shutdown interruption"
                              (shutdown!))))
      (let [closed @first-closed
            pending (some registry/lookup ids)]
        (is (some? pending))
        (is (spindel/complete? (:ctx closed)))
        (is (d/room-closed? closed))
        (is (nil? (registry/lookup (:id closed))))
        (d/join pending (d/echo :agent (:ctx pending)))
        (is (= "echo: still open" (:content (ask! pending :agent "still open" 5000))))
        (is (= {:closed [(:id pending)] :stuck {}} (shutdown!)))
        (is (every? #(spindel/complete? (:ctx %)) rooms))
        (is (= (set (map :id rooms)) @completed)))
      (finally (doseq [room rooms] (close! room))))))

(deftest room-cache-cleanup-retains-failed-entries-until-explicit-close-retry
  (doseq [failed-agent [:first :second]]
    (let [room (d/room (keyword (str "cache-cleanup-retry-" (random-uuid))) (ctx/world))
          first-ctx (room-context/ensure-ctx! room :first {:sandbox #{}})
          second-ctx (room-context/ensure-ctx! room :second {:sandbox #{}})
          failed-ctx (if (= :first failed-agent) first-ctx second-ctx)
          failed-capability (:capability-id failed-ctx)
          other-capability (:capability-id (if (= :first failed-agent) second-ctx first-ctx))
          fail? (atom true)
          released (atom [])
          complete (promise)
          release! chat-context/release-sci-in!]
      (spindel/on-complete (:ctx room) #(deliver complete true))
      (try
        (with-redefs [chat-context/release-sci-in!
                      (fn [cctx execution-ctx]
                        (swap! released conj (:capability-id cctx))
                        (when (and @fail? (= failed-capability (:capability-id cctx)))
                          (throw (ex-info "injected cache release failure" {})))
                        (release! cctx execution-ctx))]
          (is (thrown? clojure.lang.ExceptionInfo (d/close-room! room)))
          (is (= {failed-capability 1 other-capability 1} (frequencies @released))
              "a failed entry does not skip releasing other detached entries")
          (is (true? (deref complete 5000 false)) "native cleanup stays reachable after its world completes")
          (is (nil? (room-context/lookup (:id room) :first)))
          (is (nil? (room-context/lookup (:id room) :second)))
          (let [leases (vals (get @(:meta room) preparation/leases-key))
                retained (mapcat #(vals @(:resource %)) leases)]
            (is (= [:room-cleanup] (mapv :kind leases)))
            (is (= 1 (count retained)))
            (is (identical? failed-ctx (:chat-ctx (first retained)))
                "the exact failed owner survives after cache detachment"))
          (is (identical? room (registry/lookup (:id room))))
          (is (false? (d/room-closed? room)))
          (reset! fail? false)
          (d/close-room! room)
          (is (= {failed-capability 2 other-capability 1} (frequencies @released))
              "only failed owners are retried")
          (is (nil? (registry/lookup (:id room))))
          (is (empty? (get @(:meta room) preparation/leases-key)))
          (is (= :closed (get-in @(:meta room) [:dvergr/fork-transfer-state :state]))))
        (finally
          (reset! fail? false)
          (d/close-room! room))))))

(deftest raw-room-replacement-requires-its-old-cache-owner-to-close-first
  (let [root (ctx/world)
        room (d/make-room {:id :replacement-cache-owner :ctx root})
        original (room-context/ensure-ctx! room :agent {:sandbox #{}})
        replacement (assoc room :incarnation (random-uuid)
                           :meta (atom {}) :participants (atom {}))
        releases (atom [])
        release! chat-context/release-sci-in!]
    (try
      (with-redefs [chat-context/release-sci-in!
                    (fn [cctx execution-ctx]
                      (swap! releases conj cctx)
                      (release! cctx execution-ctx))]
        (is (= ::sandbox-work/room-incarnation-conflict
               (try (registry/register! replacement)
                    nil
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
        (is (identical? room (registry/lookup (:id room))))
        (is (identical? original (room-context/ensure-ctx! room :agent {:sandbox #{}})))
        (is (empty? @releases))
        (d/close-room! room)
        (is (= 1 (count @releases)))
        (is (identical? original (first @releases)))
        (let [new-room (d/room (:id room) (ctx/world))]
          (try
            (let [fresh (room-context/ensure-ctx! new-room :agent {:sandbox #{}})]
              (is (not (identical? original fresh)))
              (is (not= (:capability-id original) (:capability-id fresh)))
              (d/close-room! new-room)
              (is (= [original fresh] @releases)))
            (finally (d/close-room! new-room)))))
      (finally (d/close-room! room)))))

(defn- record-discard [discard! finished]
  (fn [child]
    (try (let [result (discard! child)]
           (deliver finished (:outcome result))
           result)
         (catch Throwable error
           (deliver finished error)
           (throw error)))))

(deftest distinct-fork-world-close-preserves-its-parent
  (let [room (d/room :root-owner (ctx/world))
        child (d/fork-room room {:isolation :ctx :clone-participants? false})]
    (try
      (is (not (identical? (:ctx room) (:ctx child))))
      (is (nil? (d/close-room! child)))
      (is (spindel/complete? (:ctx child)))
      (is (identical? child (registry/lookup (:id child))) "an unsettled fork remains reviewable")
      (is (identical? room (registry/lookup (:id room))))
      (d/join room (d/echo :agent (:ctx room)))
      (is (= "echo: alive" (:content (ask! room :agent "alive" 5000))))
      (d/discard child)
      (is (nil? (registry/lookup (:id child))))
      (is (nil? (d/close-room! room)))
      (is (spindel/complete? (:ctx room)))
      (finally
        (when (registry/lookup (:id child)) (d/discard child))
        (d/close-room! room)))))

(deftest top-level-room-constructors-exclusively-claim-their-world
  (let [world (ctx/world)
        ready (CountDownLatch. 2)
        start (CountDownLatch. 1)
        contenders (mapv (fn [id]
                           (future
                             (.countDown ready)
                             (.await start)
                             (try {:room (d/room id world)}
                                  (catch clojure.lang.ExceptionInfo e {:error (ex-data e)}))))
                         [:owner-a :owner-b])]
    (try
      (is (.await ready 5 java.util.concurrent.TimeUnit/SECONDS))
      (.countDown start)
      (let [outcomes (mapv #(deref % 5000 {}) contenders)
            owners (keep :room outcomes)
            [room] owners
            [error] (keep :error outcomes)]
        (is (= 1 (count owners)))
        (is (= ::d/world-already-owned (:type error)))
        (is (= (:id room) (:owner error)))
        (is (nil? (registry/lookup (:room-id error))))
        (d/join room (d/echo :agent world))
        (let [child (d/fork-room room {:isolation :none :clone-participants? false})]
          (is (identical? world (:ctx child)))
          (d/close-room! child))
        (is (= "echo: still open" (:content (ask! room :agent "still open" 5000))))
        (let [child (d/fork-room room {:isolation :ctx :clone-participants? false})]
          (try
            (is (not (identical? world (:ctx child))))
            (is (= ::d/world-already-owned
                   (try (d/room :third-owner (:ctx child)) nil
                        (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
            (finally (d/discard child)))))
      (finally
        (.countDown start)
        (doseq [result contenders]
          (when-let [room (:room (deref result 5000 {}))] (d/close-room! room)))
        (spindel/release-world! world)))))

(deftest failed-room-construction-releases-the-unpublished-world-claim
  (let [world (ctx/world)
        register! registry/register!]
    (try
      (with-redefs [registry/register!
                    (fn [room]
                      (if (= :refused (:id room))
                        (throw (ex-info "fixture refused publication" {}))
                        (register! room)))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused publication"
                              (d/room :refused world)))
        (is (nil? (registry/lookup :refused)))
        (let [room (d/room :retry world)]
          (try
            (d/join room (d/echo :agent world))
            (is (= "echo: retry" (:content (ask! room :agent "retry" 5000))))
            (finally (d/close-room! room)))))
      (finally (spindel/release-world! world)))))

(defn- fork-recorder [fork! child finalizing]
  (fn
    ([room] ((fork-recorder fork! child finalizing) room {}))
    ([room opts]
     (let [fork (fork! room opts)]
       (reset! child fork)
       (add-watch (:meta fork) ::extent-finalizing
                  (fn [_ _ _ state]
                    (when (= :discard (get-in state [:dvergr/fork-transfer-state :operation]))
                      (deliver finalizing true))))
       fork))))

(deftest cancelled-speculation-before-owned-admission-never-creates-a-fork
  (let [room (d/room :cancelled-before-speculation (ctx/world))
        entered (promise)
        exited (promise)
        gate (CountDownLatch. 1)
        fork-calls (atom 0)
        fork! d/fork-room]
    (try
      (with-redefs [d/fork-room
                    (fn [& args]
                      (deliver entered true)
                      (try
                        (.await gate)
                        (swap! fork-calls inc)
                        (apply fork! args)
                        (finally (deliver exited true))))]
        (binding [spindel/*world* (:ctx room)]
          (let [work (d/simulate-reply room :unused {:content "must not start"})
                waiter (spindel/task (spindel/await work))]
            (is (true? (deref entered 5000 false)))
            (spindel/cancel-task! waiter)
            (is (true? (deref exited 5000 false)))
            (is (zero? @fork-calls))
            (is (identical? room (registry/lookup (:id room))))
            (is (empty? (registry/children (:id room))))
            (is (empty? (run/active-runs (:id room)))))))
      (finally (.countDown gate) (d/close-room! room)))))

(defn- check-concurrent-speculative-extents! [shared-task?]
  (let [expected-extents (if shared-task? 1 2)
        room (d/room :shared-speculative-extent (ctx/world))
        entered (promise)
        second-entered (promise)
        second-awaiting (promise)
        attached (promise)
        gate (CountDownLatch. 1)
        extent-exited (CountDownLatch. expected-extents)
        forks (atom [])
        bodies (atom 0)
        discards (atom [])
        fork! d/fork-room
        discard! d/discard-outcome
        record-fork! (fn [target opts]
                       (let [fork (fork! target opts)]
                         (swap! forks conj (:id fork))
                         fork))]
    (try
      (with-redefs [d/fork-room
                    (fn
                      ([target] (record-fork! target {}))
                      ([target opts] (record-fork! target opts)))
                    d/discard-outcome (fn [fork]
                                        (let [result (discard! fork)]
                                          (swap! discards conj (:id fork))
                                          (.countDown extent-exited)
                                          result))]
        (let [new-task #(d/imagine-conversation
                         room
                         (fn [_]
                           (when (= 2 (swap! bodies inc))
                             (deliver second-entered true))
                           (deliver entered true)
                           (.await gate)
                           (spindel/task :shared)))
              world (:ctx room)]
          (binding [spindel/*world* world]
            (let [task (new-task)
                  second-task (if shared-task? task (new-task))
                  first-waiter (spindel/task (spindel/await task))]
              (is (true? (deref entered 30000 false)))
              (let [second-waiter (spindel/task
                                   (deliver second-awaiting true)
                                   (spindel/await second-task))]
                (is (true? (deref second-awaiting 3000 false)))
                (spindel/value (spindel/task (deliver attached true)))
                (is (realized? attached))
                (if shared-task?
                  (do (is (= 1 @bodies)) (is (= 1 (count @forks))))
                  (do (is (true? (deref second-entered 30000 false)))
                      (is (= 2 @bodies))
                      (is (= 2 (count (set @forks))))))
                (.countDown gate)
                (let [a (spindel/value first-waiter 30000 ::timeout)
                      b (spindel/value second-waiter 30000 ::timeout)]
                  (is (= :shared (:outcome a)))
                  (is (= a b))))))
          (is (.await extent-exited 30 java.util.concurrent.TimeUnit/SECONDS))
          (is (= expected-extents (count @forks)))
          (is (= expected-extents @bodies))
          (is (= (frequencies @forks) (frequencies @discards)))
          (is (every? #{1} (vals (frequencies @discards))))
          (is (every? #(nil? (registry/lookup %)) @forks))
          (is (empty? (d/log room)))
          (is (empty? (run/active-runs (:id room))))))
      (finally
        (.countDown gate)
        (d/close-room! room)))))

(deftest concurrent-speculation-awaiters-share-one-native-extent
  (check-concurrent-speculative-extents! true))

(deftest independent-speculations-clean-every-overlapping-native-extent
  (check-concurrent-speculative-extents! false))

(deftest cancelled-speculation-retains-its-fork-through-physical-child-cleanup
  (let [room (d/make-room {:id :cancelled-speculative-extent :ctx (ctx/world) :store (memory/make)})
        entered (promise)
        finalizing (promise)
        finished (promise)
        outer (promise)
        child (atom nil)
        gate (CountDownLatch. 1)
        require! load/require!
        fork! d/fork-room
        discard! (record-discard d/discard-outcome finished)]
    (try
      (with-redefs [load/require!
                    (fn [symbol]
                      (when (= 'dvergr.intake.bash symbol)
                        (deliver entered true)
                        (wait-for-release! gate))
                      (require! symbol))
                    d/fork-room (fork-recorder fork! child finalizing)
                    d/discard-outcome
                    (fn [fork]
                      (deliver outer {:thread (Thread/currentThread) :in-run? (boolean (spindel/active-run))})
                      (discard! fork))]
        (d/join room (llm/llm-agent {:id :agent :tools #{}
                                     :spec {:provider :test :model "fixture"}
                                     :run-turn-fn (fn [_ _] :complete)}))
        (let [waiter (binding [spindel/*world* (:ctx room)]
                       (spindel/task (spindel/await (d/simulate-reply room :agent {:content "hypothetical"}))))]
          (is (= true (deref entered 30000 ::timeout)))
          (is (identical? @child (registry/lookup (:id @child))))
          (spindel/cancel-task! waiter)
          (is (= true (deref finalizing 3000 ::timeout)))
          (let [{:keys [thread in-run?]} (deref outer 3000 ::timeout)]
            (is (false? in-run?) "only a native host waiter can be interrupted")
            (.interrupt ^Thread thread)
            (.interrupt ^Thread thread))
          (is (not= :discarded (deref finished 0 nil)) "interruption cannot acknowledge a live fork")
          (is (identical? @child (registry/lookup (:id @child))))
          (is (seq (preparation/open-leases @child)))
          (binding [spindel/*world* (:ctx room)]
            (is (= :alive (spindel/value (spindel/task :alive) 3000 ::timeout))))
          (.countDown gate)
          (let [result (deref finished 30000 ::timeout)]
            (if (instance? Throwable result)
              (is (= {:outcome :discarded} (d/discard-outcome @child)))
              (is (= :discarded result))))
          (is (empty? (run/active-runs (:id room))))
          (is (nil? (registry/lookup (:id @child))))))
      (finally
        (.countDown gate)
        (when @child (remove-watch (:meta @child) ::extent-finalizing))
        (when @child
          (doseq [lease (vals (get @(:meta @child) preparation/leases-key))]
            ((:join! lease) 30000))
          (d/discard @child))
        (d/close-room! room)))))

(deftest failed-speculative-discard-retains-canonical-shared-context-owners
  (let [room (d/make-room {:id :failed-speculative-discard :ctx (ctx/world) :store (memory/make)})
        entered (promise)
        finalizing (promise)
        finished (promise)
        outcome (promise)
        child (atom nil)
        gate (CountDownLatch. 1)
        require! load/require!
        fork! d/fork-room
        discard! (record-discard d/discard-outcome finished)]
    (try
      (with-redefs [load/require!
                    (fn [symbol]
                      (when (= 'dvergr.intake.bash symbol)
                        (deliver entered true)
                        (wait-for-release! gate))
                      (require! symbol))
                    d/fork-room (fork-recorder fork! child finalizing)
                    d/discard-outcome discard!]
        (d/join room (llm/llm-agent {:id :agent :tools #{}
                                     :spec {:provider :test :model "fixture"}
                                     :run-turn-fn (fn [_ _] :complete)}))
        (binding [spindel/*world* (:ctx room)]
          (let [task (d/imagine-conversation
                      room
                      (fn [fork]
                        (d/post! fork (d/message :human :agent "prepare"))
                      ;; This workflow constructor now runs at the native host
                      ;; boundary, not on the engine. Fail only after the child
                      ;; actually owns a noninterruptible preparation worker.
                        (when-not (= true (deref entered 30000 ::timeout))
                          (throw (ex-info "child did not enter setup" {})))
                        (spindel/task (throw (ex-info "synthetic workflow failure" {})))))]
            (future
              (try (deliver outcome {:value (spindel/value task)})
                   (catch Throwable error (deliver outcome {:error error}))))
            (is (= true (deref finalizing 30000 ::timeout)))
          ;; Do not lift the gate: exercise the actual existing five-second
          ;; physical drain deadline, rather than injecting a fake early error.
            (is (= ::preparation/drain-failed (:type (ex-data (deref finished 15000 nil)))))
            (is (instance? Throwable (:error (deref outcome 3000 ::timeout))))
            (is (identical? (:ctx room) (:ctx @child)))
            (is (false? (d/room-closed? room)))
            (is (identical? room (registry/lookup (:id room))))
            (is (identical? @child (registry/lookup (:id @child))))
            (is (= :alive (spindel/value (spindel/task :alive) 3000 ::timeout)))
            (let [leases (vals (get @(:meta @child) preparation/leases-key))]
              (is (seq leases))
              (.countDown gate)
              (doseq [lease leases] ((:join! lease) 30000)))
            (d/discard @child)
            (is (nil? (registry/lookup (:id @child))))
            (d/close-room! room)
            (is (= :closed (get-in @(:meta room) [:dvergr/fork-transfer-state :state]))))))
      (finally
        (.countDown gate)
        (when @child (remove-watch (:meta @child) ::extent-finalizing))
        (when-not (= :closed (get-in @(:meta room) [:dvergr/fork-transfer-state :state]))
          (when @child
            (doseq [lease (vals (get @(:meta @child) preparation/leases-key))]
              ((:join! lease) 30000))
            (d/discard @child))
          (d/close-room! room))))))
