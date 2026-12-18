(ns dvergr.room.capabilities-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.program :as agent]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.model.api.openai :as openai]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.providers :as providers]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.resource.wallet-closure-test :as fixture]
            [dvergr.room.capabilities :as caps]
            [dvergr.room.resident :as resident]
            [dvergr.room.meter :as meter]
            [dvergr.room.ownership :as own]
            [org.replikativ.spindel.core :as sp]))

(def usd resource/microdollars)
(def dispatch resource/model-dispatches)
(def grant {usd 10000000M dispatch 1M})

(defn- open! [room actor ops]
  (resident/open!
   {:grant {:room (:id room) :actor actor :operations ops}
    :timeout-ms 30000
    :source "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
                     (sp/task
                       (loop [cursor inbox]
                         (when-let [[event tail] (sp/await cursor)]
                           (let [answer (room/perform (:op event) (:task event))]
                             (room/commit (:id event) (:run/id answer) answer)
                             (recur tail)))))"}))

(defn- perform! [room ops op task]
  (let [r (open! room :test ops)]
    (try
      (resident/step! r {:id (random-uuid) :op op :task task})
      (finally (resident/close! r)))))

(deftest reviewed-capabilities
  (let [source "(require '[org.replikativ.spindel.core :as sp]) (sp/task :pause)"
        team (-> (roster/make-roster)
                 (roster/make-agent {:id :worker :tools #{}
                                     :model-policy {:provider :openai :model "gpt-5.6-luna"}
                                     :program {:kind :llm :auto-compact? false :max-model-steps 1
                                               :speaker-id (agent/speaker-id source)}})
                 (roster/make-agent {:id :echo :tools #{} :program {:kind :echo}}))
        [room conn] (#'fixture/ledger-room {usd 20000000M dispatch 2M})
        parent (#'fixture/start-run! room grant)
        host {:control room :run parent :roster team
              :delegation-policy {:tools #{:code-query :shell} :providers #{:openai}
                                  :sandboxes #{#{}} :program-kinds #{:echo :llm}}}
        worker {:agent :worker :resources grant :speaker-source source :limits {:max-model-steps 1}}
        chat! model-chat/chat
        calls (atom [])]
    (try
      (doseq [spec [(dissoc worker :resources) (assoc worker :resources {usd 1M})
                    (dissoc worker :speaker-source) (assoc worker :speaker-source "wrong")
                    {:agent :echo :parent-run nil} {:agent :echo :settlement :automatic}
                    {:tool :shell} {:tool :budget} {:tool :code-query :invoke identity}]]
        (is (thrown? Exception (caps/operations host {:review spec}))))
      (is (thrown? Exception (caps/operations (assoc-in host [:delegation-policy :providers] #{})
                                              {:review worker})))
      (let [ops (caps/operations host {:review worker :mirror {:agent :echo}
                                       :lookup {:tool :code-query :session-id (random-uuid)}})
            input {:parent-run nil :resources {usd 1000000000M} :agent :worker}]
        (is (thrown-with-msg? Exception #"Operation denied" (perform! room ops :worker "test")))
        (is (thrown-with-msg? Exception #"another room" (perform! {:id :other} ops :mirror "test")))
        (is (thrown-with-msg? Exception #"Run owner" (open! room :other ops)))
        (is (= :success (:type (perform! room ops :lookup {:operation "list_functions"}))))
        (let [result (perform! room ops :mirror input)]
          (is (= input (:run/value result)))
          (is (= :discarded (:run/settlement-status result)))
          (is (= parent (:run/parent (run/run room (:run/id result))))))
        (is (= grant (resource/run-balance room parent)))
        (with-redefs [providers/get-provider! (constantly (openai/create {:api-key "test" :base-url "https://model.test"}))
                      providers/ensure-initialized! (constantly nil)
                      model-chat/chat (fn [messages opts]
                                        (binding [gateway/*request-fn*
                                                  (fn [_]
                                                    (swap! calls conj (:run-id resource/*model-scope*))
                                                    (#'fixture/paid-stream "answer" true))]
                                          (chat! messages opts)))]
          (let [result (perform! room ops :review "verify")]
            (is (= [:completed :discarded "answer"]
                   ((juxt :run/status :run/settlement-status :run/value) result)))
            (is (= parent (:run/parent (run/run room (:run/id result)))))
            (is (= [(:run/id result)] @calls))
            (is (= {usd 23M dispatch 1M} (#'fixture/consumed room)))
            (is (= 9999977M (get (resource/run-balance room parent) usd)))
            (is (= grant (resource/balance room)))
            (is (thrown-with-msg? Exception #"insufficient balance" (perform! room ops :review "again")))
            (is (= 1 (count @calls)))))
        (lifecycle/close-wallet! room parent)
        (is (= :sealed (:state (lifecycle/await-closed! room parent 10000))))
        (run/finish! parent :completed)
        (is (thrown? Exception (perform! room ops :lookup {})))
        (is (empty? (#'fixture/stranded room))))
      (finally (#'fixture/close! room conn)))))

(deftest retiring-a-resident-joins-the-child
  (let [[room conn] (#'fixture/ledger-room grant)
        team (roster/make-agent (roster/make-roster)
                                {:id :slow :tools #{} :program {:kind :echo :delay-ms 60000}})
        handle (sp/with-world (:ctx room)
                 (agent/hire! room team :slow {:task "supervise" :resources grant :settlement :discard}))
        parent (agent/run-id handle)
        host {:control room :run parent :roster team
              :delegation-policy {:tools #{} :providers #{} :sandboxes #{#{}}}}
        ops (caps/operations host {:slow {:agent :slow :resources grant}})
        r (open! room :slow ops)
        entered (promise)
        await! agent/await-ended]
    (try
      (is (= (:run/world (run/run room parent)) (get-in ops [:slow :work :id])))
      (with-redefs [agent/await-ended (fn [handle]
                                        (deliver entered (agent/run-id handle))
                                        (await! handle))]
        (let [reply (future (try (resident/step! r {:id 1 :op :slow :task "wait"})
                                 (catch Exception _ :stopped)))
              id (deref entered 15000 nil)]
          (is (uuid? id))
          (resident/close! r)
          (is (= :stopped (deref reply 1000 nil)))
          (when id
            (is (= [:cancelled :discarded]
                   ((juxt :run/status :run/settlement-status) (run/run room id)))))
          (is (= grant (resource/run-balance room parent)))))
      (finally
        (resident/close! r)
        (agent/cancel! room parent)
        (agent/await-ended handle)
        (#'fixture/close! room conn)))))

(deftest a-durable-resident-fences-metered-work-with-its-own-generation
  (let [[room conn] (#'fixture/ledger-room {usd 8M})
        run (#'fixture/start-run! room {usd 8M})
        attrs [:fixture/op :fixture/evidence]
        workflow (random-uuid)
        op {:id (random-uuid) :digest (random-uuid) :resources {usd 2M}}
        opts {:storage {:conn conn :workflow workflow} :revision :v1 :preference nil
              :source "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
                       (sp/task (loop [cursor inbox]
                                  (when-let [[event tail] (sp/await cursor)]
                                    (room/commit (:id event) nil (room/perform :evaluate nil))
                                    (recur tail))))"
              :grant {:room (:id room) :actor :test
                      :operations {:evaluate {:control room :run run
                                              :invoke (fn [_] (meter/once! attrs op (constantly :ok)))}}}}]
    (try
      (meter/install! conn attrs)
      (let [r (resident/open! opts)]
        (try
          (resident/replace! r :v1 (assoc opts :revision :v2))
          (is (= :ok (resident/step! r {:id (random-uuid)})))
          (is (own/attempted? @conn (:id op)))
          (is (= :ok (:answer (meter/confirmed room attrs op))))
          (is (= {usd 6M} (resource/run-balance room run)))
          (finally (resident/close! r))))
      (finally (#'fixture/close! room conn)))))
