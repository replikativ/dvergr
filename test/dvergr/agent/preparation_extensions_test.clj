(ns dvergr.agent.preparation-extensions-test
  (:require [clojure.test :refer [deftest is]]
            [sci.core :as sci]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.room.run-traces :as run-traces]
            [konserve.memory :as memory]
            [dvergr.agent.turn :as turn]
            [dvergr.agent.room-context :as room-context]
            [dvergr.actors :as actors]
            [dvergr.chat.context :as chat-context]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.runtime.preparation :as preparation]
            [dvergr.sandbox.interpreters :as interpreters]
            [dvergr.sandbox.extensions :as extensions]
            [dvergr.tools :as tools]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util.concurrent CountDownLatch]))

(defn- prepare! [room participant ids before-publish]
  (let [owner (promise)]
    (try
      (binding [spindel/*world* (:ctx room)]
        (spindel/value
         (#'llm/prepare-participant
          participant
          (fn [lease own-cleanup!]
            (deliver owner lease)
            (room-context/stage-ctx! room (:id participant)
                                     {:sandbox ids :budget-dollars 1.0} lease own-cleanup!))
          (fn [stage]
            (when before-publish (before-publish stage))
            (room-context/publish-staged! stage)))))
      (finally
        (when (realized? owner) ((:join! @owner) 5000))))))

(defn- owned-extension [resources id fail?]
  {:version 1
   :install (fn [interpreter execution-context]
              (let [key [id (:env interpreter)]
                    closed? (atom false)]
                (swap! resources assoc key {:closed? closed? :releases 0 :ctx execution-context})
                (sci/add-namespace! interpreter (symbol (name id))
                                    {'ping (fn [] (if @closed? :closed :alive))})
                (when (and fail? @fail?) (throw (ex-info "extension setup failed" {:type ::setup-failed})))))
   :release (fn [interpreter]
              (let [key [id (:env interpreter)]]
                (when-let [resource (get @resources key)]
                  (reset! (:closed? resource) true)
                  (swap! resources update-in [key :releases] inc))))})

(defn- with-fixture [f]
  (with-redefs-fn
    {#'extensions/registry (atom {})}
    (fn []
      (let [room (d/make-room {:ctx (ctx/world) :id (keyword (str "extension-preparation-" (random-uuid)))})
            resources (atom {})
            fail? (atom false)]
        (try
          (extensions/register! :test/owned-a (owned-extension resources :test/owned-a nil))
          (extensions/register! :test/owned-b (owned-extension resources :test/owned-b fail?))
          (let [participant (d/join room (d/participant {:id :agent :on-message (fn [_ _] (spindel/task nil))}))]
            (f room participant resources fail?))
          (finally (d/close-room! room)))))))

(deftest failed-cleanup-transfer-keeps-lexical-constructor-ownership
  (with-fixture
    (fn [room _ _ _]
      (let [world (:ctx room)
            conn (run-traces/ensure-connection! room)
            release! chat-context/release-sci-in!]
        (doseq [transfer [(fn [_] (throw (ex-info "transfer failed" {})))
                          (constantly nil)]]
          (let [releases (atom 0)
                before (interpreters/in-world world)]
            (with-redefs [chat-context/release-sci-in!
                          (fn [chat execution-world]
                            (swap! releases inc)
                            (release! chat execution-world))]
              (is (thrown? clojure.lang.ExceptionInfo
                           (turn/new-working-ctx {:execution-ctx world :db-conn conn
                                                  :own-cleanup! transfer})))
              (is (= 1 @releases))
              (is (= before (interpreters/in-world world))))))))))

(deftest expansion-retains-user-state-and-releases-original-and-added-envs
  (with-fixture
    (fn [room participant resources _]
      (let [original (prepare! room participant #{:test/owned-a} nil)
            interpreter (chat-context/sci-context original)]
        (sci/eval-string* interpreter "(def user-state (atom [:kept])) (def saved owned-a/ping)")
        (let [expanded (prepare! room participant #{:test/owned-a :test/owned-b} nil)
              selected (chat-context/sci-context expanded)]
          (is (= [:kept] (sci/eval-string* selected "@user-state")))
          (is (= :alive (sci/eval-string* selected "(saved)")))
          (is (= :alive (sci/eval-string* selected "(owned-b/ping)")))
          (is (= 2 (count @resources)))
          (is (every? #(zero? (:releases %)) (vals @resources)))
          (d/close-room! room)
          (is (every? #(= 1 (:releases %)) (vals @resources))))))))

(deftest first-expanded-turns-clojure-tool-uses-the-published-interpreter
  (with-fixture
    (fn [room participant _ _]
      (let [original (prepare! room participant #{:test/owned-a} nil)
            tool-result (promise)]
        (sci/eval-string* (chat-context/sci-context original) "(def user-state :kept)")
        (d/leave room :agent)
        (let [_expanded (d/join
                         room
                         (llm/llm-agent
                          {:id :agent :sandbox #{:test/owned-a :test/owned-b}
                           :tools #{:clojure_eval} :spec {:provider :test :model "fixture"}
                           :run-turn-fn
                           (fn [ctx opts]
                             (deliver tool-result
                                      (tools/execute "clojure_eval"
                                                     {:code "[user-state (owned-a/ping) (owned-b/ping)]"}
                                                     (:tool-ctx opts)))
                             (chat-context/add-message! ctx {:role :assistant :content "checked"})
                             :complete)}))]
          (d/post! room (d/message :human :agent "check"))
          (is (= [:kept :alive :alive]
                 (get-in (deref tool-result 10000 ::timeout) [:metadata :value]))))))))

(deftest failed-and-stale-expansions-release-only-staged-additions
  (doseq [failure [:installation :publication]]
    (with-fixture
      (fn [room participant resources fail?]
        (let [original (prepare! room participant #{:test/owned-a} nil)
              interpreter (chat-context/sci-context original)]
          (sci/eval-string* interpreter "(def user-state :retained)")
          (reset! fail? (= failure :installation))
          (is (thrown? clojure.lang.ExceptionInfo
                       (prepare!
                        room participant #{:test/owned-a :test/owned-b}
                        (when (= failure :publication)
                          (fn [_]
                            (interpreters/replace! interpreter (sci/fork interpreter) (:ctx room)))))))
          (is (identical? original (room-context/lookup (:id room) :agent)))
          (is (= :retained (sci/eval-string* (chat-context/sci-context original) "user-state")))
          (is (= :alive (sci/eval-string* (chat-context/sci-context original) "(owned-a/ping)")))
          (is (= [0] (mapv :releases (vals (into {} (filter #(= :test/owned-a (ffirst %))) @resources)))))
          (is (= [1] (mapv :releases (vals (into {} (filter #(= :test/owned-b (ffirst %))) @resources)))))
          (d/close-room! room)
          (is (every? #(= 1 (:releases %)) (vals @resources))))))))

(deftest child-projection-never-releases-its-parents-extension-chain
  (with-fixture
    (fn [room participant resources _]
      (prepare! room participant #{:test/owned-a} nil)
      (let [expanded (prepare! room participant #{:test/owned-a :test/owned-b} nil)
            child (binding [spindel/*world* (:ctx room)]
                    (d/fork-room room {:isolation :ctx :clone-participants? true}))
            discarded? (atom false)]
        (try
          (let [projected (binding [spindel/*world* (:ctx child)]
                            (room-context/fork-ctx! room child :agent))]
            (is (= 1 (count (:extension-owners projected))))
            (is (every? #(identical? (:ctx child) (:execution-context %))
                        (:extension-owners projected)))
            (d/discard child)
            (reset! discarded? true)
            (let [parent-resources (filter #(identical? (:ctx room) (:ctx %)) (vals @resources))
                  child-resources (filter #(identical? (:ctx child) (:ctx %)) (vals @resources))]
              (is (= 2 (count parent-resources)))
              (is (= 2 (count child-resources)))
              (is (every? #(zero? (:releases %)) parent-resources))
              (is (every? #(= 1 (:releases %)) child-resources)))
            (is (= :alive (sci/eval-string* (chat-context/sci-context expanded) "(owned-a/ping)")))
            (d/close-room! room)
            (is (every? #(= 1 (:releases %)) (vals @resources))))
          (finally
            (when-not @discarded?
              (d/discard child))))))))

(deftest staged-construction-retains-canonical-capability-options
  (with-fixture
    (fn [room participant _ _]
      (let [captured (atom [])
            construct turn/new-working-ctx]
        (with-redefs [actors/lookup (fn [_ _] {:config {:allowed-domains #{"https://example.test"}}})
                      turn/new-working-ctx (fn [opts] (swap! captured conj opts) (construct opts))]
          (room-context/ensure-ctx! room :sync-agent {:sandbox #{:test/owned-a} :budget-dollars 1.0})
          (prepare! room participant #{:test/owned-a} nil)
          (let [[synchronous staged] @captured
                shared [:execution-ctx :db-conn :kb-conn :room-id :room-runtime-id
                        :room-incarnation :allowed-domains :durable? :sandbox-extensions :budget-dollars]]
            (is (= (select-keys synchronous shared) (select-keys staged shared)))
            (is (= #{"https://example.test"} (:allowed-domains staged)))
            (is (= :agent (:agent-id staged)))
            (is (= (:incarnation room) (:room-incarnation staged)))
            (is (fn? (:own-cleanup! staged)))))))))

(deftest pending-extension-preparation-protects-existing-interpreter-from-sync-drop
  (with-fixture
    (fn [room participant resources _]
      (prepare! room participant #{:test/owned-a} nil)
      (let [finished (promise)
            lease (preparation/admit!
                   room participant
                   {:cancel! #(deliver finished true)
                    :join! #(deref finished % nil)
                    :finished? #(realized? finished)})]
        (try
          (is (= ::preparation/not-quiescent
                 (try (room-context/ensure-ctx! room :agent {:sandbox #{}}) nil
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          (is (= ::preparation/not-quiescent
                 (try (room-context/drop-ctx! room :agent) nil
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          (is (every? #(zero? (:releases %)) (vals @resources)))
          (finally
            (preparation/cancel! lease)
            (is (true? (deref finished 5000 nil)))))))))

(deftest cache-retirement-is-retained-across-a-fresh-participant-rejoin
  (with-fixture
    (fn [room participant resources _]
      (let [original (prepare! room participant #{:test/owned-a} nil)
            entered (promise)
            gate (CountDownLatch. 1)
            release! chat-context/release-sci-in!]
        (d/leave room :agent)
        (try
          (with-redefs [chat-context/release-sci-in!
                        (fn [ctx execution-ctx]
                          (when (= (:capability-id original) (:capability-id ctx))
                            (deliver entered true)
                            (.await gate))
                          (release! ctx execution-ctx))]
            (let [retired (future (room-context/drop-ctx! room :agent {:if-absent? true}))]
              (is (= true (deref entered 3000 ::timeout)))
              (is (nil? (room-context/lookup (:id room) :agent)))
              (is (= [:room-cleanup] (mapv :kind (vals (get @(:meta room) preparation/leases-key)))))
              (let [replacement (d/join room (d/participant {:id :agent :on-message (fn [_ _] (spindel/task nil))}))
                    fresh (prepare! room replacement #{:test/owned-a} nil)]
                (is (not= (:capability-id original) (:capability-id fresh)))
                (is (identical? fresh (room-context/lookup (:id room) :agent)))
                (is (= ::preparation/not-quiescent
                       (try (binding [spindel/*world* (:ctx room)]
                              (d/fork-room room {:clone-participants? false}))
                            nil
                            (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
                (.countDown gate)
                (is (nil? (deref retired 3000 ::timeout)))
                (is (identical? fresh (room-context/lookup (:id room) :agent)))
                (is (= [0 1] (sort (map :releases (vals @resources)))))
                (room-context/drop-ctx! room :agent {:if-absent? true})
                (is (identical? fresh (room-context/lookup (:id room) :agent)))
                (d/close-room! room)
                (is (every? #(= 1 (:releases %)) (vals @resources))))))
          (finally (.countDown gate)))))))

(deftest blocked-preparation-allows-progress-and-leave-joins-before-reuse
  (let [room (d/room :blocked-agent-preparation (ctx/world))
        world (:ctx room)
        staged (promise)
        interrupted (promise)
        gate (CountDownLatch. 1)
        cleaned (promise)
        model-calls (atom 0)
        stage! room-context/stage-ctx!]
    (try
      (let [original (d/join room (llm/llm-agent
                                   {:id :agent :spec {:provider :test :model "fixture"}
                                    :run-turn-fn (fn [_ _] (swap! model-calls inc) :complete)}))]
        (d/join room (d/echo :sibling world))
        (with-redefs [room-context/stage-ctx!
                      (fn [target agent opts lease own!]
                        (let [stage (stage! target agent opts lease own!)]
                          (own! #(deliver cleaned true))
                          (deliver staged {:world (:ctx target) :in-run? (boolean (spindel/active-run))})
                          (loop []
                            (when-not (try (.await gate) true
                                           (catch InterruptedException _
                                             (deliver interrupted true)
                                             false))
                              (recur)))
                          stage))]
          (d/post! room (d/message :human :agent "prepare"))
          (is (= {:world world :in-run? false} (deref staged 30000 ::timeout)))
          (binding [spindel/*world* world]
            (is (= "echo: progress"
                   (:content (spindel/value (d/ask room :sibling {:content "progress"}) 5000 nil))))
            (is (= ::preparation/not-quiescent
                   (try (d/fork-room room {:clone-participants? false}) nil
                        (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
          (let [left (future (d/leave room :agent (:participant/incarnation original)))]
            (try
              (is (true? (deref interrupted 5000 false)))
              (is (not (realized? left)))
              (is (not (realized? cleaned)))
              (is (seq (preparation/open-leases room)))
              (is (nil? (room-context/lookup (:id room) :agent)))
              (let [fresh (d/join room (d/echo :agent world))]
                (.countDown gate)
                (is (nil? (deref left 5000 ::timeout)))
                (is (true? (deref cleaned 5000 false)))
                (d/leave room :agent (:participant/incarnation original))
                (is (= (:participant/incarnation fresh)
                       (:participant/incarnation (get @(:participants room) :agent))))
                (binding [spindel/*world* world]
                  (is (= "echo: replacement"
                         (:content (spindel/value (d/ask room :agent {:content "replacement"}) 5000 nil)))))
                (is (zero? @model-calls))
                (is (nil? (room-context/lookup (:id room) :agent))))
              (finally (.countDown gate) (deref left 5000 nil))))))
      (finally (.countDown gate) (d/close-room! room)))))

(deftest failed-native-release-fences-model-and-survives-close-timeout
  (let [room (d/room :release-ack (ctx/world))
        calls (atom [])
        retry-entered (promise)
        allow-release (promise)
        model-calls (atom 0)
        stage! room-context/stage-ctx!]
    (try
      (d/join room (llm/llm-agent {:id :agent :spec {:provider :test :model "fixture"}
                                   :run-turn-fn (fn [_ _] (swap! model-calls inc) :complete)}))
      (with-redefs [room-context/stage-ctx!
                    (fn [room agent opts lease own!]
                      (own! #(swap! calls conj :first))
                      (own! (fn []
                              (let [[before _] (swap-vals! calls conj :retryable)]
                                (if (some #{:retryable} before)
                                  (do (deliver retry-entered true) @allow-release)
                                  (throw (ex-info "release failed" {}))))))
                      (own! #(swap! calls conj :last))
                      (stage! room agent opts lease own!))]
        (binding [spindel/*world* (:ctx room)]
          (is (= ::preparation/cleanup-failed
                 (try (spindel/value (d/ask room :agent {:content "prepare"}) 30000 ::timeout)
                      (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))
      (is (zero? @model-calls))
      (is (= [:last :retryable :first] @calls))
      (is (= 1 (count (preparation/join-room! room 100))))
      (binding [spindel/*world* (:ctx room)]
        (is (= ::preparation/cleanup-failed
               (try (spindel/value (d/ask room :agent {:content "retry too early"}) 5000 ::timeout)
                    (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))
      (is (zero? @model-calls))
      (is (= [:last :retryable :first] @calls))
      (let [result (d/close-room! room {:deadline-ms 100})]
        (is (= :stuck (:status result)))
        (is (= [:agent] (mapv :agent-id (get-in result [:open :host-operations])))))
      (is (true? (deref retry-entered 5000 nil)))
      (is (= :stuck (:status (d/close-room! room {:deadline-ms 50}))))
      (deliver allow-release true)
      (is (nil? (d/close-room! room)))
      (is (= [:last :retryable :first :retryable] @calls))
      (is (empty? (preparation/open-leases room)))
      (finally
        (deliver allow-release true)
        (d/close-room! room)))))

(deftest room-close-retains-the-failed-native-callback-and-its-interpreter
  (doseq [isolation [:root :none :ctx]]
    (with-fixture
      (fn [parent _ _ _]
        (let [room (if (= :root isolation) parent
                       (d/fork-room parent {:isolation isolation :clone-participants? false}))
              calls (atom 0)]
          (try
            (extensions/register! :test/close-retry
                                  {:version 1 :install (fn [_ _])
                                   :release (fn [_]
                                              (when (= 1 (swap! calls inc))
                                                (throw (ex-info "native release failed" {}))))})
            (let [cctx (room-context/ensure-ctx! room :agent {:sandbox #{:test/close-retry}})
                  key (:sci-component cctx)
                  world (:ctx room)
                  heap (interpreters/own key world)]
              (is (some? heap))
              (is (thrown? clojure.lang.ExceptionInfo (d/close-room! room)))
              (is (= 1 @calls))
              (is (identical? heap (interpreters/own key world)))
              (is (false? (d/room-closed? room)))
              (is (nil? (d/close-room! room)))
              (is (= 2 @calls))
              (is (nil? (interpreters/own key world))))
            (finally
              (d/close-room! room)
              (when (= :ctx isolation) (d/discard room)))))))))

(deftest storeless-participants-have-private-room-owned-chat-connections
  (with-fixture
    (fn [room participant _ _]
      (let [plain (room-context/ensure-ctx! room :sync-agent {})
            prepared (prepare! room participant #{} nil)
            run-conn (run-traces/ensure-connection! room)
            store-ids (mapv #(get-in @% [:config :store :id])
                            [(:db-conn plain) (:db-conn prepared) run-conn])]
        (is (= 3 (count (set store-ids))))
        (is (identical? (:db-conn prepared) (:db-conn (prepare! room participant #{} nil))))
        (is (every? #(contains? @memory/memory-store-registry %) store-ids))
        (d/close-room! room)
        (is (not-any? #(contains? @memory/memory-store-registry %) store-ids))))))
