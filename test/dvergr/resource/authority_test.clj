(ns dvergr.resource.authority-test
  "dvergr's conserved budgets for v2 worlds (B1-B4): a granted `:ctx` fork
   owns a wallet keyed by its world, funded from its parent's in one ledger
   transfer and returned at its settlement; a fork that only inherited a
   wallet cannot spend or return it; spend in a funded world is taken from
   its share; charges are debited once per charge scope."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.system.forks :as forks]
            [dvergr.resource.lifecycle-support :as support]
            [dvergr.test-support :as test-support]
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

(defn- pending [what why]
  (test-support/skip! (str what ": " why)))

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
        (binding [spindel/*world* (:ctx child)
                  resource/*spend-wallet* (resource/spending (resource/room-spend-wallet room) [:unfunded])]
          (is (thrown? clojure.lang.ExceptionInfo (resource/charge-spend! 1M))
              "an unfunded child must not fall back to a bound ancestor payer"))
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
          (binding [spindel/*world* c]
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
          (binding [resource/*spend-wallet* (resource/spending payer [:test :child])
                    spindel/*world* (:ctx child)]
            (is (= 2M (:charged (resource/charge-spend! 2M)))))
          (is (= 1M (usd room child-wallet)))
          (is (= 7M (usd room room-wallet)) "the Room paid only the grant"))
        (testing "the share bounds the world's spend"
          (binding [resource/*spend-wallet* (resource/spending payer [:test :child-more])
                    spindel/*world* (:ctx child)]
            (let [{:keys [charged exhausted?]} (resource/charge-spend! 5M)]
              (is (= 1M charged))
              (is exhausted?)))
          (is (= 0M (usd room child-wallet))))
        (testing "a funded world is charged where no charge scope is bound"
          (let [other (d/fork-room room {:isolation :ctx :fork-opts {:grant {resource/microdollars 2M}}})]
            (binding [spindel/*world* (:ctx other)]
              (is (= 1M (:charged (resource/charge-spend! 1M)))))
            (is (= 1M (usd room (forks/world-wallet room (:ctx other)))))
            (is (= 5M (usd room room-wallet)) "7M less the 2M granted")
            (d/discard other)
            (sealed! other)
            (is (= 6M (usd room room-wallet)) "the 1M left came back")))
        (testing "outside a funded world the charge scope's payer pays, as before"
          (binding [resource/*spend-wallet* (resource/spending payer [:test :root])
                    spindel/*world* (:ctx room)]
            (resource/charge-spend! 1M))
          (is (= 5M (usd room room-wallet))))
        (d/merge-room room child)
        (sealed! child)
        (is (= 5M (usd room room-wallet)) "conserved: 5M spent, the empty share returned nothing"))
      (finally (close! room conn)))))

(deftest unreadable-committed-grants-retain-live-recovery-ownership
  (pending "unreadable-committed-grants-retain-live-recovery-ownership"
           "a grant is no longer recovered in a live world: a failed grant discards the fresh fork and its durable row returns what committed (committed-grants-with-lost-acknowledgements-are-reconciled)"))

(deftest missing-receipt-does-not-retire-a-still-pending-grant
  (pending "missing-receipt-does-not-retire-a-still-pending-grant"
           "superseded as unreadable-committed-grants-retain-live-recovery-ownership; boot cleanup returns a pending grant's wallet (fork-lifecycle-test)"))

(deftest a-run-inside-a-funded-world-selects-its-own-payer
  (pending "a-run-inside-a-funded-world-selects-its-own-payer" "Runs in worlds are port step 5d"))

(deftest admission-only-run-does-not-fall-back-to-a-foreign-model-scope
  (pending "admission-only-run-does-not-fall-back-to-a-foreign-model-scope" "Runs in worlds are port step 5d"))

(deftest legacy-money-only-runs-retain-native-gateway-accounting
  (pending "legacy-money-only-runs-retain-native-gateway-accounting" "Runs in worlds are port step 5d"))

(deftest a-run-world-s-forks-spend-the-run-s-budget
  (pending "a-run-world-s-forks-spend-the-run-s-budget" "Run worlds are port step 5d"))

(deftest model-spend-is-paid-from-the-run-s-wallet
  (pending "model-spend-is-paid-from-the-run-s-wallet" "Run worlds are port step 5d"))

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

