(ns dvergr.resource.authority-test
  "dvergr's conserved budgets for worlds (B1-B4): a granted `:ctx` fork
   owns a wallet keyed by its world, funded from its parent's in one ledger
   transfer and returned at its settlement; a fork that only inherited a
   wallet cannot spend or return it; spend in a funded world is taken from
   its share; charges are debited once per charge scope. A Run's world pays
   from the Run's own wallet, also when it forks a funded world, and so do
   the forks granted from it; a Run funded only in microdollars keeps
   after-the-call accounting unless it opted into money governance, then it
   reserves before each dispatch and spends no admissions."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.world :as run-world]
            [dvergr.chat.accounting :as accounting]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.system.forks :as forks]
            [dvergr.resource.lifecycle-support :as support]
            [kontor.governance :as kontor-governance]
            [kontor.resource :as kontor]
            [org.replikativ.spindel.core :as spindel]))

(defn- ledger-room []
  (let [id :authority-room
        cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title "authority"})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      [(d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)}) conn])))

(defn- usd [room account]
  (get (room-store/-resource-balance (:store room) account) resource/microdollars 0M))

(defn- close! [room conn]
  (doseq [f (d/unsettled-forks room)] (d/discard f))
  (kontor-governance/ungovern! conn)
  (d/close-room! room))

(defn- sealed!
  "Wait for `fork`'s wallet's seal: its ledger's close worker seals it once
   the fork's world completed (design v4 §5)."
  [fork]
  (is (= :sealed (:state (support/await-fork-closed! (:id (d/fork-handle fork)) 10000)))))

(deftest repeated-host-installation-keeps-both-writer-governors
  (let [[room conn] (ledger-room)
        chat-id (dh/q '[:find ?id . :where [_ :chat/id ?id]] @conn)
        wallet (kontor/account-ref (resource/room-wallet-id (:id room)))]
    (try
      (dotimes [_ 2]
        (is (identical? conn (resource/install-connection! conn (:id room) chat-id)))
        (datahike-store/make conn)
        (testing "Kontor still rejects a raw overdraft"
          (let [tx (kontor/transfer-tx-data
                    {:id (random-uuid) :kind :consume
                     :source wallet :destination kontor/sink-account
                     :resources {resource/microdollars 1M}
                     :effective-date (java.util.Date.)})]
            (is (thrown? Exception (dh/transact conn tx)))
            (is (= {} (resource/balance room wallet)))))
        (testing "reinstalling Kontor did not replace Attempt protection"
          (let [id (random-uuid)]
            (is (thrown? Exception (dh/transact conn [{:attempt/id id}])))
            (is (nil? (dh/q '[:find ?e . :in $ ?id :where [?e :attempt/id ?id]] @conn id)))))
        (testing "purpose classification remains protected after both boot paths"
          (is (thrown? Exception
                       (dh/transact conn [{:db/id wallet :dvergr.resource-account/purpose :world}])))
          (is (thrown? Exception
                       (dh/transact conn [[:db/retract wallet :dvergr.resource-account/purpose :room]])))
          (is (= :room (:dvergr.resource-account/purpose
                        (dh/pull @conn [:dvergr.resource-account/purpose] wallet))))))
      (finally
        (kontor-governance/ungovern! conn)
        (d/close-room! room)))))

(deftest an-unfunded-descendant-cannot-spend-or-return-its-ancestors-wallet
  (let [[room conn] (ledger-room)
        room-wallet (kontor/account-ref (resource/room-wallet-id (:id room)))]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 10M}})
      (let [funded (d/fork-room room {:isolation :ctx :fork-opts {:grant {resource/microdollars 4M}}})
            account (forks/world-wallet room (:ctx funded))
            child (d/fork-room funded {:isolation :ctx})]
        (is (= 4M (usd room account)))
        (spindel/with-world (:ctx child)
          (binding [resource/*spend-wallet* (resource/spending (resource/room-spend-wallet room) [:unfunded])]
            (is (thrown? clojure.lang.ExceptionInfo (resource/charge-spend! 1M))
                "an unfunded child must not fall back to a bound ancestor payer")))
        (is (thrown? clojure.lang.ExceptionInfo (forks/world-wallet room (:ctx child))))
        (d/discard child)
        (is (= 4M (usd room account)) "the child's discard cannot refund its parent's live grant")
        (is (= 6M (usd room room-wallet)))
        (d/discard funded)
        (sealed! funded)
        (is (= 10M (usd room room-wallet))))
      (finally (close! room conn)))))

(deftest unfunded-copies-do-not-inherit-a-live-wallet
  ;; any fork of a funded world, whoever makes it (foerster's particles, an
  ;; SCI fork), inherits the wallet by value and does not own it
  (let [[room conn] (ledger-room)]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 10M}})
      (let [funded (d/fork-room room {:isolation :ctx :fork-opts {:grant {resource/microdollars 3M}}})
            copies (repeatedly 3 #(spindel/fork! (:ctx funded)))]
        (doseq [c copies]
          (is (thrown? clojure.lang.ExceptionInfo (forks/world-wallet room c)))
          (spindel/with-world c
            (is (thrown? clojure.lang.ExceptionInfo (resource/charge-spend! 1M)))))
        (doseq [c copies] (spindel/release-world! c))
        (is (= 3M (usd room (forks/world-wallet room (:ctx funded)))) "nothing was spent or split")
        (d/discard funded)
        (sealed! funded)
        (is (= 10M (get (resource/balance room) resource/microdollars))))
      (finally (close! room conn)))))

(deftest a-fork-moves-ledger-budget
  (let [[room conn] (ledger-room)
        room-wallet (kontor/account-ref (resource/room-wallet-id (:id room)))]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 10M}})
      (let [child (d/fork-room room {:isolation :ctx :fork-opts {:grant {resource/microdollars 3M}}})
            child-wallet (forks/world-wallet room (:ctx child))]
        (testing "a grant moves budget from the source's wallet into the child's"
          (is (= 3M (usd room child-wallet)))
          (is (= 7M (usd room room-wallet))))
        (testing "a grant the source cannot afford fails the fork"
          (is (thrown? Exception (d/fork-room room {:isolation :ctx :fork-opts {:grant {resource/microdollars 100M}}})))
          (is (= 7M (usd room room-wallet))))
        (testing "a fork of a funded fork is funded from the fork's wallet"
          (let [grandchild (d/fork-room child {:isolation :ctx :fork-opts {:grant {resource/microdollars 1M}}})]
            (is (= 2M (usd room child-wallet)))
            (is (= 1M (usd room (forks/world-wallet room (:ctx grandchild)))))
            (d/discard grandchild)
            (sealed! grandchild)
            (is (= 3M (usd room child-wallet)) "it returns where it came from")))
        (testing "discarding returns what the world has left"
          (d/discard child)
          (sealed! child)
          (is (= 10M (usd room room-wallet)))
          (is (= 0M (usd room child-wallet)))))
      (finally (close! room conn)))))

(deftest committed-grants-with-lost-acknowledgements-are-reconciled
  ;; the grant committed but its acknowledgement was lost: the construction
  ;; fails, the fresh fork is discarded, and the row's wallet returns what
  ;; committed, so nothing is duplicated or lost
  (let [[room conn] (ledger-room)
        room-wallet (kontor/account-ref (resource/room-wallet-id (:id room)))
        transfer kontor/transfer!
        grant forks/grant!
        granted (atom nil)
        lost (atom 0)]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 10M}})
      (with-redefs [forks/grant! (fn [r fork-id & args] (reset! granted fork-id) (apply grant r fork-id args))
                    kontor/transfer!
                    (fn [st spec]
                      (let [r (transfer st spec)]
                        (when (and (= :grant (:kind spec)) (zero? @lost))
                          (swap! lost inc)
                          (throw (ex-info "acknowledgement lost" {})))
                        r))]
        (is (thrown-with-msg? Exception #"acknowledgement lost"
                              (d/fork-room room {:isolation :ctx :fork-opts {:grant {resource/microdollars 3M}}}))))
      (is (= 1 @lost))
      (is (= :sealed (:state (support/await-fork-closed! @granted 10000))))
      (is (= 10M (usd room room-wallet)) "the committed grant came back with the discard")
      (is (empty? (d/unsettled-forks room)))
      (finally (close! room conn)))))

(deftest spend-follows-the-world
  ;; a model call made in a world that was granted a share is charged to that
  ;; share, not to the wallet the charge scope names, and cannot spend more
  (let [[room conn] (ledger-room)
        room-wallet (kontor/account-ref (resource/room-wallet-id (:id room)))]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 10M}})
      (let [child (d/fork-room room {:isolation :ctx :fork-opts {:grant {resource/microdollars 3M}}})
            child-wallet (forks/world-wallet room (:ctx child))
            payer (resource/room-spend-wallet room)]
        (testing "a charge in the funded world is taken from its share"
          (spindel/with-world (:ctx child)
            (binding [resource/*spend-wallet* (resource/spending payer [:test :child])]
              (is (= 2M (:charged (resource/charge-spend! 2M))))))
          (is (= 1M (usd room child-wallet)))
          (is (= 7M (usd room room-wallet)) "the Room paid only the grant"))
        (testing "the share bounds the world's spend"
          (spindel/with-world (:ctx child)
            (binding [resource/*spend-wallet* (resource/spending payer [:test :child-more])]
              (let [{:keys [charged exhausted?]} (resource/charge-spend! 5M)]
                (is (= 1M charged))
                (is exhausted?))))
          (is (= 0M (usd room child-wallet))))
        (testing "a funded world is charged where no charge scope is bound"
          (let [other (d/fork-room room {:isolation :ctx :fork-opts {:grant {resource/microdollars 2M}}})]
            (spindel/with-world (:ctx other)
              (is (= 1M (:charged (resource/charge-spend! 1M)))))
            (is (= 1M (usd room (forks/world-wallet room (:ctx other)))))
            (is (= 5M (usd room room-wallet)) "7M less the 2M granted")
            (d/discard other)
            (sealed! other)
            (is (= 6M (usd room room-wallet)) "the 1M left came back")))
        (testing "outside a funded world the charge scope's payer pays, as before"
          (spindel/with-world (:ctx room)
            (binding [resource/*spend-wallet* (resource/spending payer [:test :root])]
              (resource/charge-spend! 1M)))
          (is (= 5M (usd room room-wallet))))
        (d/merge-room room child)
        (sealed! child)
        (is (= 5M (usd room room-wallet)) "conserved: 5M spent, the empty share returned nothing"))
      (finally (close! room conn)))))

(defn- start-run!
  "A durable Run `run-id` in `room`, allocated `resources` from the Room's
   root wallet with allocation `opts` (`resource/allocate-run!`)."
  ([room run-id resources] (start-run! room run-id resources nil))
  ([room run-id resources opts]
   (let [trigger (d/message :test :_runs "authority" nil {:role :user})]
     (d/post! room trigger)
     (run/start! room :test trigger nil {:id run-id}))
   (resource/allocate-run! room run-id nil resources opts)))

(defn- finish-runs!
  "Finish those of `run-ids` that are still live (a test that failed before
   it ended them)."
  [run-ids]
  (doseq [id run-ids
          :when (some #(= id (:run/id %)) (run/active-runs))]
    (run/finish! id :completed)))

(defn- end-run!
  "Close `run-id`'s wallet (it returns what is left to its source), wait for
   its seal, and finish the Run."
  [room run-id]
  (try
    (lifecycle/close-wallet! room run-id)
    (is (= :sealed (:state (lifecycle/await-closed! room run-id 10000))))
    (finally (finish-runs! [run-id]))))

(deftest a-run-inside-a-funded-world-selects-its-own-payer
  ;; a Run world forked from a granted world inherits that world's wallet by
  ;; value; it spends and admits from the Run's own wallet, never the funded
  ;; ancestor's
  (let [[room conn] (ledger-room)
        run-id (random-uuid)
        dispatches resource/model-dispatches
        usd' resource/microdollars]
    (try
      (resource/install-unit! room {:symbol dispatches :name "admission" :precision 0})
      (resource/mint! room {:id (random-uuid) :resources {usd' 20M dispatches 10M}})
      (let [parent (d/fork-room room {:isolation :ctx :clone-participants? false
                                      :fork-opts {:grant {usd' 5M dispatches 2M}}})
            parent-account (forks/world-wallet room (:ctx parent))]
        (start-run! room run-id {usd' 8M dispatches 3M})
        (let [world (run-world/open! parent run-id :discard room)]
          (try
            (spindel/with-world (:ctx (:work world))
              (binding [resource/*spend-wallet* (resource/spending (resource/spend-wallet room run-id) [:nested run-id])
                        resource/*model-scope* (resource/model-scope room run-id)]
                (is (true? (resource/admission-governed? resource/*model-scope*)))
                (is (= 2M (:charged (resource/charge-spend! 2M))))
                (dispatch/admit-model-dispatch!)))
            (is (= {usd' 6M dispatches 2M} (resource/run-balance room run-id))
                "the Run's wallet paid the charge and the admission")
            (is (= {usd' 5M dispatches 2M} (resource/balance room parent-account))
                "the funded world the Run's world forked paid nothing")
            (finally (run-world/settle! world :cancelled))))
        (end-run! room run-id)
        (d/discard parent)
        (sealed! parent)
        (is (= {usd' 18M dispatches 9M} (resource/balance room))
            "conserved: 2M and one admission spent, the rest home"))
      (finally (finish-runs! [run-id]) (close! room conn)))))

(deftest admission-only-run-does-not-fall-back-to-a-foreign-model-scope
  (let [[room conn] (ledger-room)
        parent (random-uuid)
        child (random-uuid)
        dispatches resource/model-dispatches]
    (try
      (resource/install-unit! room {:symbol dispatches :name "admission" :precision 0})
      (resource/mint! room {:id (random-uuid) :resources {dispatches 3M}})
      (start-run! room parent {dispatches 2M})
      (start-run! room child {dispatches 1M})
      (let [world (run-world/open! room child :discard)]
        (try
          (testing "the world's own Run pays its admission, not the bound scope's Run"
            (spindel/with-world (:ctx (:work world))
              (binding [resource/*model-scope* (resource/model-scope room parent)]
                (dispatch/admit-model-dispatch!)
                (is (nil? (resource/charge-spend! 1M)) "no monetary coordinate still means recording-only")))
            (is (= {dispatches 2M} (resource/run-balance room parent)))
            (is (= {} (resource/run-balance room child))))
          (testing "an admitting Run's world without a model-call scope is refused"
            (spindel/with-world (:ctx (:work world))
              (binding [resource/*model-scope* nil]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"host model-call scope"
                                      (dispatch/admit-model-dispatch!)))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"host model-call scope"
                                      (dispatch/reserve-dispatch!)))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"host model-call scope"
                                      (gateway/request! {})))))
            (is (= {} (resource/run-balance room child)) "nothing more was admitted"))
          (finally (run-world/settle! world :cancelled))))
      (end-run! room child)
      (end-run! room parent)
      (is (= {dispatches 2M} (resource/balance room)) "conserved: one admission spent")
      (finally (finish-runs! [child parent]) (close! room conn)))))

(deftest legacy-money-only-runs-retain-native-gateway-accounting
  ;; a Run allocated only microdollars that did not opt into money
  ;; governance has no model-call scope: its dispatches leave unreserved and
  ;; its spend is charged to its wallet after the call
  (let [[room conn] (ledger-room)
        id (random-uuid)
        called (atom 0)]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 10M}})
      (start-run! room id {resource/microdollars 10M})
      (let [world (run-world/open! room id :discard)]
        (try
          (spindel/with-world (:ctx (:work world))
            (binding [resource/*model-scope* (resource/model-scope room id)
                      resource/*spend-wallet* (resource/spending (resource/spend-wallet room id) [:legacy id])
                      gateway/*request-fn* (fn [_] (swap! called inc) {:status 200})]
              (is (nil? resource/*model-scope*))
              (is (= 200 (:status (gateway/request!
                                   {:url "https://model.test/responses" :method :post
                                    :credentials (gateway/static-credentials :test {} #{"https://model.test"})}))))
              (is (= 1M (:charged (resource/charge-spend! 1M))))))
          (is (= 1 @called))
          (is (= {resource/microdollars 9M} (resource/run-balance room id)))
          (finally (run-world/settle! world :cancelled))))
      (end-run! room id)
      (is (= {resource/microdollars 9M} (resource/balance room)))
      (finally (finish-runs! [id]) (close! room conn)))))

(deftest a-money-governed-run-s-world-reserves-and-spends-no-admissions
  ;; a Run allocated only microdollars that opted into money governance has,
  ;; in its own world, a model-call scope that admits nothing: a dispatch
  ;; must reserve a bound of its cost before it leaves, and spend is still
  ;; charged to its wallet
  (let [[room conn] (ledger-room)
        id (random-uuid)
        called (atom 0)]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 10M}})
      (start-run! room id {resource/microdollars 10M} {:money-governed? true})
      (let [world (run-world/open! room id :discard)]
        (try
          (spindel/with-world (:ctx (:work world))
            (binding [resource/*model-scope* (resource/model-scope room id)
                      resource/*spend-wallet* (resource/spending (resource/spend-wallet room id) [:money-only id])
                      gateway/*request-fn* (fn [_] (swap! called inc) {:status 200})]
              (is (= {:room room :run-id id :admission? false :money-governed? true :list-price? false}
                     resource/*model-scope*)
                  "a scope that reserves but admits nothing")
              (is (false? (resource/admission-governed? resource/*model-scope*)))
              (is (nil? dispatch/*dispatch-bound*))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a bound"
                                    (gateway/request!
                                     {:url "https://model.test/responses" :method :post
                                      :credentials (gateway/static-credentials :test {} #{"https://model.test"})}))
                  "a dispatch with no bound on its cost does not leave")
              (is (nil? (dispatch/admit-model-dispatch!)) "the scope spends no admission")
              (is (= 1M (:charged (resource/charge-spend! 1M))))))
          (is (zero? @called) "nothing reached the provider")
          (is (= {resource/microdollars 9M} (resource/run-balance room id))
              "only the charge was taken: nothing reserved, no admission")
          (finally (run-world/settle! world :cancelled))))
      (end-run! room id)
      (is (= {resource/microdollars 9M} (resource/balance room)))
      (finally (finish-runs! [id]) (close! room conn)))))

(def ^:private test-model
  {:provider :test :model "authority-test"})

(defn- in-room [room f] (spindel/with-world (:ctx room) (f)))

(deftest a-run-world-s-forks-spend-the-run-s-budget
  ;; inside a Run, a granted fork of the Run's world is funded from the Run's
  ;; wallet, spends its share, and returns what it left there
  (let [[room conn] (ledger-room)
        team (roster/make-agent (roster/make-roster {:id :authority-team})
                                {:id :worker :tools #{} :model-policy test-model
                                 :program {:kind :llm :max-model-steps 2 :auto-compact? false}})
        seen (promise)]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 10M}})
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [chat-ctx opts]
                      (try
                        (let [run-id (:run-id opts)
                              run-wallet (kontor/account-ref (resource/run-wallet-id run-id))
                              work (rreg/lookup (:run/world (run/run room run-id)))
                              before (usd room run-wallet)
                              child (d/fork-room work {:isolation :ctx :clone-participants? false
                                                       :fork-opts {:grant {resource/microdollars 2M}}})
                              child-wallet (forks/world-wallet room (:ctx child))
                              during (usd room run-wallet)
                              granted (usd room child-wallet)
                              charged (spindel/with-world (:ctx child)
                                        (:charged (resource/charge-spend! 1M)))]
                          (d/discard child)
                          (deliver seen {:work? (some? work) :before before :during during
                                         :granted granted :charged charged
                                         :sealed (:state (support/await-fork-closed! (:id (d/fork-handle child)) 10000))
                                         :child (usd room child-wallet)
                                         :after (usd room run-wallet)}))
                        (catch Throwable t (deliver seen {:error t})))
                      (chat-context/add-message! chat-ctx {:role :assistant :content "done"})
                      :complete)]
        (let [handle (in-room room #(program/hire! room team :worker {:task "work" :settlement :discard
                                                                      :resources {resource/microdollars 4M}}))
              result (in-room room #(deref handle 60000 ::timeout))
              {:keys [error work? before during granted charged sealed child after]} (deref seen 10000 {})]
          (is (nil? error) (some-> error str))
          (is (= :completed (:run/status result)))
          (is work? "the turn found its Run's world")
          (is (= 4M before))
          (is (= 2M during) "the fork's grant came out of the Run's wallet")
          (is (= 2M granted))
          (is (= 1M charged) "the fork's spend was taken from its share")
          (is (= :sealed sealed))
          (is (= 0M child) "what it left went back when it was discarded")
          (is (= 3M after) "to the Run's wallet")
          (is (= :sealed (:state (lifecycle/await-closed! room (program/run-id handle) 10000))))
          (is (= {resource/microdollars 9M} (resource/balance room))
              "everything home once the Run ended, less the fork's spend")))
      (finally (close! room conn)))))

(deftest model-spend-is-paid-from-the-run-s-wallet
  (let [[room conn] (ledger-room)
        team (roster/make-agent (roster/make-roster {:id :spend-team})
                                {:id :worker :tools #{} :model-policy test-model
                                 :program {:kind :llm :max-model-steps 4 :auto-compact? false :budget-dollars 5.0}})
        costs (atom [400000 700000])
        wallets (atom [])]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 10000000M}})
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    ;; a model call costs what it is accounted as, here in microdollars
                    accounting/calculate-cost (fn [_type amount & _] amount)
                    chat-agent/run-agent-turn!
                    (fn [chat-ctx opts]
                      (chat-context/account-usage! chat-ctx :output-tokens (first @costs))
                      (swap! costs rest)
                      (swap! wallets conj (resource/wallet-microdollars room (:run-id opts)))
                      (chat-context/add-message! chat-ctx {:role :assistant :content "working"})
                      :continue)]
        (let [handle (in-room room #(program/hire! room team :worker {:task "work"
                                                                      :resources {resource/microdollars 1000000M}}))
              result (in-room room #(deref handle 60000 ::timeout))]
          (is (= [600000M 0M] @wallets) "each model call is paid from the wallet; the overrun takes the rest")
          (is (= :waiting (:run/status result)) "an empty wallet is an exhausted budget")
          (is (= 1100000 (get-in result [:run/metrics :usage :used]))
              "the budget records what the calls cost, not the budget it ended")
          (is (= {resource/microdollars 9000000M} (resource/balance room)) "$1 spent on models, nothing created or lost")))
      (finally (close! room conn)))))

(deftest a-charge-scope-debits-each-charge-once
  (let [[room conn] (ledger-room)
        left #(get (resource/balance room) resource/microdollars 0M)]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 1000M}})
      (let [payer (resource/room-spend-wallet room)
            step! (fn [scope costs]
                    (binding [resource/*spend-wallet* (resource/spending payer scope)]
                      (mapv resource/charge-spend! costs)))]
        (is payer "a Room wallet holding microdollars pays")
        (testing "two calls in one scope are two debits"
          (step! [:llm-step :r 0] [100 50])
          (is (= 850M (left))))
        (testing "charging the same scope again (a retried step) debits nothing more"
          (is (= [{:charged 100M :exhausted? false} {:charged 50M :exhausted? false}]
                 (step! [:llm-step :r 0] [100 50])))
          (is (= 850M (left))))
        (testing "a further call in the retried step is a new debit"
          (step! [:llm-step :r 0] [100 50 25])
          (is (= 825M (left))))
        (testing "another step is another scope"
          (step! [:llm-step :r 1] [100])
          (is (= 725M (left))))
        (testing "provider usage is priced, recorded and charged"
          (let [s (resource/spending payer [:judge :r])]
            (with-redefs [registry/pricing-of (fn [_] {:input 1 :output 2})]
              (binding [resource/*spend-wallet* s]
                (resource/charge-usage! "m" {:input-tokens 10 :output-tokens 5})))
            (is (= [{:model "m" :usage {:input-tokens 10 :output-tokens 5}}]
                   (mapv #(select-keys % [:model :usage]) @(:calls s))))
            (is (= 20 (get-in (first @(:calls s)) [:priced :microdollars]))
                "the call carries the one price it was charged at")
            (is (= 705M (left)))))
        (testing "concurrent charges to one wallet take what is left, not fail"
          (let [n (left)
                charge! #(future (binding [resource/*spend-wallet*
                                           (resource/spending payer [:parallel (random-uuid)])]
                                   (resource/charge-spend! (* 2 (quot (long n) 3)))))
                results (mapv deref (doall (repeatedly 2 charge!)))]
            (is (= 0M (left)))
            (is (= n (reduce + (map :charged results))))))
        (testing "without a payer, nothing is charged"
          (binding [resource/*spend-wallet* (resource/spending nil [:x])]
            (is (nil? (resource/charge-spend! 100))))
          (is (= 0M (left)))))
      (finally
        (kontor-governance/ungovern! conn)
        (d/close-room! room)))))

(deftest a-charge-takes-what-another-writer-left
  (let [[room conn] (ledger-room)
        wallet (kontor/account-ref (resource/room-wallet-id :authority-room))
        transfer kontor/transfer!
        raced (atom false)]
    (try
      (resource/mint! room {:id (random-uuid) :resources {resource/microdollars 100M}})
      ;; between the charge's read and its debit, a grant elsewhere takes 60
      (with-redefs [kontor/transfer!
                    (fn [st spec]
                      (when (and (= :consume (:kind spec)) (compare-and-set! raced false true))
                        (transfer st {:id (random-uuid) :kind :consume :source wallet
                                      :destination kontor/sink-account
                                      :resources {resource/microdollars 60M}}))
                      (transfer st spec))]
        (binding [resource/*spend-wallet* (resource/spending (resource/room-spend-wallet room) [:race])]
          (is (= 40M (:charged (resource/charge-spend! 80))) "the provider was paid: the rest is taken")))
      (is (zero? (get (resource/balance room) resource/microdollars 0M)) "the wallet is empty, not overdrawn")
      (finally
        (kontor-governance/ungovern! conn)
        (d/close-room! room)))))

