(ns dvergr.agent.budget-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.agent.budget :as budget]
            [dvergr.agent.run :as run]
            [dvergr.agent.world :as world]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as d]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.system.forks :as forks]
            [dvergr.resource.lifecycle-support :as support]
            [kontor.governance :as governance]
            [dvergr.runtime.ctx :as rctx]
            [kontor.resource :as kontor]
            [org.replikativ.spindel.core :as spindel]))

(defn- ledger-room []
  (let [id :budget-worlds
        cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (schema/create-chat-entity {:id chat-id :title "Budget worlds"})
                                {:room/slug (store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      [(d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)}) conn])))

(deftest outstanding-world-grants-are-not-spend
  ;; a fork of a Run's world funded from the Run's wallet holds budget the
  ;; Run has not spent; what the fork consumes is the Run's spend, and its
  ;; discard returns the rest (escrow and copies that split a grant are step
  ;; 7's)
  (let [[room conn] (ledger-room)
        id (random-uuid)
        run-world (atom nil)]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 100M}})
      (run/start! room :worker (d/message :test :_runs "budget" nil) nil {:id id})
      (resource/allocate-run! room id nil {resource/microdollars 100M})
      (reset! run-world (world/open! room id :discard))
      (let [child (d/fork-room (:work @run-world)
                               {:isolation :ctx :fork-opts {:grant {resource/microdollars 30M}}})]
        (is (= {} (budget/spend-of room id)) "a live world holds 30, but consumed nothing")
        (is (= 70M (resource/wallet-microdollars room id)) "granted from the Run's wallet")
        (store/-transfer-resources! (:store room)
                                    {:id (random-uuid) :kind :consume
                                     :source (forks/world-wallet room (:ctx child))
                                     :destination kontor/sink-account
                                     :resources {resource/microdollars 7M}})
        (is (= {resource/microdollars 7M} (budget/spend-of room id)))
        (d/discard child)
        (is (= :sealed (:state (support/await-fork-closed! (:id (d/fork-handle child)) 10000))))
        (is (= 93M (resource/wallet-microdollars room id)) "the discard returned the rest to the Run")
        (is (= {resource/microdollars 7M} (budget/spend-of room id))))
      (world/settle! @run-world :failed)
      (run/finish! id :failed {:reason :test-cleanup})
      (finally
        (when @run-world (world/settle! @run-world :failed))
        (when (some #(= id (:run/id %)) (run/active-runs (:id room)))
          (run/finish! id :failed {:reason :test-cleanup}))
        (governance/ungovern! conn)
        (d/close-room! room)
        (dh/release conn)))))

(deftest actual-reservations-settlements-and-charges-count-once
  (let [[room conn] (ledger-room)
        id (random-uuid)
        run-world (atom nil)]
    (try
      (do
        (resource/install-unit! room {:symbol resource/model-dispatches :precision 0})
        (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 100M
                                                            resource/model-dispatches 10M}})
        (run/start! room :worker (d/message :test :_runs "reserve" nil) nil {:id id})
        (resource/allocate-run! room id nil {resource/microdollars 100M resource/model-dispatches 10M})
        (reset! run-world (world/open! room id :discard))
        (binding [spindel/*world* (:ctx (:work @run-world))
                  resource/*model-scope* (resource/model-scope room id)
                  resource/*spend-wallet* (resource/spending (resource/spend-wallet room id) [:reservation-test])
                  dispatch/*dispatch-bound* 30M
                  dispatch/*dispatches* (atom [])]
          (dispatch/reserve-dispatch!)
          (is (= {resource/microdollars 30M} (budget/spend-of room id)))
          (dispatch/dispatch-status! 200)
          (dispatch/settle-dispatches! 7M)
          (is (= {resource/microdollars 7M} (budget/spend-of room id))
              "the settlement consumed the answer's cost; its consumers do not charge it again")
          (resource/charge-spend! 2M)
          (is (= {resource/microdollars 9M} (budget/spend-of room id)) "a charge of its own adds once"))
        (world/settle! @run-world :failed)
        (run/finish! id :failed {:reason :test-cleanup}))
      (finally
        (when @run-world (world/settle! @run-world :failed))
        (when (some #(= id (:run/id %)) (run/active-runs (:id room)))
          (run/finish! id :failed {:reason :test-cleanup}))
        (governance/ungovern! conn)
        (d/close-room! room)
        (dh/release conn)))))

(deftest unsupported-store-cannot-fake-a-consistent-ledger-view
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"immutable attribution view"
                        (budget/spend-of {:id :no-view :store {}} (random-uuid)))))

(deftest unrelated-incomplete-history-does-not-poison-a-new-run
  (let [fresh (random-uuid) legacy (random-uuid)
        view {:accounts {fresh {:kind :wallet :purpose :run :run-id fresh :balance {}}
                         legacy {:kind :wallet :balance {}}}
              :transfers []}
        room {:id :partial-history
              :store (reify store/PResourceReadView (-resource-read-view [_] view))}]
    (with-redefs [run/run (fn [_ id] (when (#{fresh legacy} id) {:run/id id}))
                  run/runs (fn [& _] [{:run/id fresh :run/role :fresh}
                                      {:run/id legacy :run/role :legacy}])]
      (is (= {} (budget/spend-of room fresh)))
      (is (= {} (budget/spend-by-role room fresh)))
      (is (thrown? clojure.lang.ExceptionInfo (budget/spend-of room legacy)))
      (is (thrown? clojure.lang.ExceptionInfo (budget/spend-by-role room legacy))))))

(deftest spend-is-room-scoped-on-a-shared-ledger
  (let [[room conn] (ledger-room)
        other-id :budget-other
        other-chat (random-uuid)
        id (random-uuid)
        other (atom nil)]
    (try
      (dh/transact conn [(merge (schema/create-chat-entity {:id other-chat :title "Other budget"})
                                {:room/slug (store/room-id->slug other-id) :room/type :internal})])
      (resource/install-connection! conn other-id other-chat)
      (reset! other (d/make-room {:id other-id :ctx (rctx/world) :store (datahike-store/make conn)}))
      (do
        (resource/mint! @other {:id (random-uuid) :resources {resource/microdollars 100M}})
        (run/start! @other :worker (d/message :test :_runs "other room" nil) nil {:id id})
        (resource/allocate-run! @other id nil {resource/microdollars 100M})
        (store/-transfer-resources! (:store @other)
                                    {:id (random-uuid) :kind :consume
                                     :source (kontor/account-ref id) :destination kontor/sink-account
                                     :resources {resource/microdollars 7M}})
        (is (= {resource/microdollars 7M} (budget/spend-of @other id)))
        (is (= {} (budget/spend-of room id)))
        (is (= {} (budget/spend-by-role room id))))
      (finally
        (when (some #(= id (:run/id %)) (run/active-runs other-id))
          (run/finish! id :failed {:reason :test-cleanup}))
        (governance/ungovern! conn)
        (when @other (d/close-room! @other))
        (d/close-room! room)
        (dh/release conn)))))
