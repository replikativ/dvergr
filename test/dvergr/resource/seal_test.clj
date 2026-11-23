(ns dvergr.resource.seal-test
  "The ledger's wallet seal (design v4 §4): a closable wallet names where it
   refunds; its seal consumes what its reservations have and returns what it
   has in one transaction; one writer-side predicate keeps the seal true for
   every later transaction."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.resource.ledger :as ledger]
            [dvergr.resource.seal :as seal]
            [kontor.gate :as gate]
            [kontor.governance :as governance]
            [kontor.resource :as kontor])
  (:import [java.util Date]))

(def ^:private usd "microUSD")

(defn- with-ledger [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? true :schema-flexibility :write}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try
        (kontor/install! conn)
        (d/transact conn [{:db/ident :run/id :db/valueType :db.type/uuid
                           :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}])
        (ledger/ensure-schema! conn)
        (ledger/govern! conn)
        (kontor/install-unit! conn {:symbol usd :precision 0})
        (f conn)
        (finally
          (governance/ungovern! conn)
          (d/release conn))))))

(defn- ref [id] (kontor/account-ref id))

(defn- send! [conn spec]
  (kontor/transfer! conn (merge {:id (random-uuid)} spec)))

(defn- left [conn id] (get (kontor/balance conn (ref id)) usd 0M))

(defn- consumed [conn]
  (reduce (fn [n {:keys [kind resources]}] (if (= :consume kind) (+ n (get resources usd 0M)) n))
          0M (:transfers (ledger/read-view conn))))

(defn- funded-wallet
  "A Room root `a` holding `minted`, a world wallet `w` refunding to it and
   granted `granted`, and a reservation `r` of `w` granted `reserved`."
  [conn minted granted reserved]
  (let [[a w r] (repeatedly 3 random-uuid)]
    (ledger/open-account! conn {:id a :purpose :room})
    (send! conn {:kind :mint :source kontor/source-account :destination (ref a) :resources {usd minted}})
    (ledger/open-account! conn {:id w :purpose :world :refund-to a})
    (send! conn {:kind :grant :source (ref a) :destination (ref w) :resources {usd granted}})
    (ledger/open-account! conn {:id r :purpose :reservation :refund-to w})
    (when (pos? reserved)
      (send! conn {:kind :grant :source (ref w) :destination (ref r) :resources {usd reserved}}))
    {:a a :w w :r r}))

(deftest a-closable-wallet-names-where-it-refunds
  (with-ledger
    (fn [conn]
      (let [a (random-uuid)]
        (ledger/open-account! conn {:id a :purpose :room})
        (doseq [p [:world :reservation]]
          (is (thrown? Exception (ledger/open-account! conn {:id (random-uuid) :purpose p}))
              (str p " without a refund-to")))
        (is (thrown? Exception (ledger/open-account! conn {:id (random-uuid) :purpose :world
                                                          :refund-to (random-uuid)}))
            "to a wallet that does not exist")
        (is (thrown? Exception (ledger/open-account! conn {:id (random-uuid) :purpose :hold}))
            "no pooled hold is opened any more")
        (let [w (random-uuid)]
          (ledger/open-account! conn {:id w :purpose :world :refund-to a})
          (is (= (ref w) (ledger/open-account! conn {:id w :purpose :world :refund-to a})) "a replay")
          (is (thrown? Exception (ledger/open-account! conn {:id w :purpose :world :refund-to w}))
              "a replay naming another refund-to conflicts")
          (let [other (random-uuid)]
            (ledger/open-account! conn {:id other :purpose :room})
            (is (thrown? Exception (d/transact conn [{:db/id (ref w) :dvergr.resource-account/refund-to (ref other)}]))
                "refund-to never changes")
            (is (thrown? Exception (d/transact conn [[:db/retract (ref w) :dvergr.resource-account/refund-to (ref a)]]))
                "refund-to is never retracted")))))))

(deftest a-seal-consumes-and-returns-in-one-transaction
  (with-ledger
    (fn [conn]
      (let [{:keys [a w r]} (funded-wallet conn 100M 30M 10M)
            spend {:id (random-uuid) :kind :consume :source (ref r) :destination kontor/sink-account
                   :resources {usd 4M}}
            _ (kontor/transfer! conn spend)
            grant {:id (random-uuid) :kind :grant :source (ref a) :destination (ref w) :resources {usd 1M}}]
        (kontor/transfer! conn grant)
        (let [{:keys [status seal]} (seal/seal! conn {:wallet w :exit :close})]
          (is (= :committed status))
          (is (= {:id (seal/seal-id w) :wallet w :refund-to a :exit :close} seal)))
        (is (= [0M 0M 90M] [(left conn w) (left conn r) (left conn a)]) "21 returned, 6 consumed")
        (is (= 10M (consumed conn)))
        (testing "a close replays from its seal"
          (is (= :duplicate (:status (seal/seal! conn {:wallet w :exit :close})))))
        (testing "nothing is posted to a sealed wallet or its reservations"
          (is (thrown? Exception (send! conn {:kind :grant :source (ref a) :destination (ref w) :resources {usd 1M}})))
          (is (thrown? Exception (send! conn {:kind :grant :source (ref a) :destination (ref r) :resources {usd 1M}})))
          (is (= 90M (left conn a))))
        (testing "an exact replay of a command from before the seal is a duplicate"
          (is (= :duplicate (:status (kontor/transfer! conn grant))))
          (is (= :duplicate (:status (kontor/transfer! conn spend))))
          (is (= 90M (left conn a))))
        (testing "no refund edge points into a sealed wallet"
          (is (thrown? Exception (ledger/open-account! conn {:id (random-uuid) :purpose :reservation :refund-to w}))))
        (testing "seal facts are immutable"
          (let [s [:dvergr.wallet-seal/id (seal/seal-id w)]]
            (is (thrown? Exception (d/transact conn [[:db/retract s :dvergr.wallet-seal/exit :close]])))
            (is (thrown? Exception (d/transact conn [{:db/id s :dvergr.wallet-seal/exit :recovery}])))
            (is (thrown? Exception (d/transact conn [[:db/retractEntity s]])))
            (is (= :close (:exit (seal/wallet-seal @conn w))))))))))

(deftest a-seal-waits-for-the-wallets-that-refund-to-it
  (with-ledger
    (fn [conn]
      (let [{:keys [a w]} (funded-wallet conn 100M 30M 0M)
            c (random-uuid)]
        (ledger/open-account! conn {:id c :purpose :world :refund-to w})
        (send! conn {:kind :grant :source (ref w) :destination (ref c) :resources {usd 10M}})
        (is (= ::seal/seal-children-open
               (:type (ex-data (try (seal/seal! conn {:wallet w :exit :close}) (catch Exception e e))))))
        (testing "a hand-built seal of the parent is refused by the writer"
          (is (thrown? Exception
                       (gate/transact-with-validation
                        conn (seal/seal-tx-data (seal/sample @conn w) :close a (Date.))))))
        (is (= :committed (:status (seal/seal! conn {:wallet c :exit :close}))))
        (is (= 30M (left conn w)) "the child refunded into its open parent")
        (is (= :committed (:status (seal/seal! conn {:wallet w :exit :close}))))
        (is (= 100M (left conn a)))))))

(deftest the-writer-refuses-a-seal-that-is-not-its-postcondition
  (with-ledger
    (fn [conn]
      (let [{:keys [a w r]} (funded-wallet conn 100M 30M 10M)
            x (random-uuid)
            now (Date.)
            seal-entity (fn [wallet id] {:dvergr.wallet-seal/id id :dvergr.wallet-seal/wallet (ref wallet)
                                         :dvergr.wallet-seal/refund-to (ref a) :dvergr.wallet-seal/exit :close})
            refused? #(try (gate/transact-with-validation conn %) false (catch Exception _ true))]
        (ledger/open-account! conn {:id x :purpose :room})
        (is (refused? [(seal-entity w (seal/seal-id w))]) "a member keeps a balance")
        (is (refused? (seal/seal-tx-data (update (seal/sample @conn w) :reservations dissoc r) :close a now))
            "a plan that omits a reservation")
        (is (refused? (seal/seal-tx-data (seal/sample @conn w) :close x now))
            "a return that pays another wallet than its refund-to")
        (is (refused? (into (seal/seal-tx-data (seal/sample @conn w) :close a now)
                            (kontor/transfer-tx-data {:id (random-uuid) :kind :grant :source (ref a)
                                                      :destination (ref x) :resources {usd 1M}
                                                      :effective-date now :tx-tempid "extra"})))
            "no leg but its own")
        (is (refused? [(assoc (seal-entity a (seal/seal-id a)) :dvergr.wallet-seal/refund-to (ref x))])
            "a Room root is never sealed")
        (testing "a stale sample aborts; a fresh one seals with what came since"
          (let [stale (seal/seal-tx-data (seal/sample @conn w) :close a now)]
            (send! conn {:kind :grant :source (ref a) :destination (ref w) :resources {usd 5M}})
            (is (refused? stale))
            (is (nil? (seal/wallet-seal @conn w)))
            (is (= :committed (:status (seal/seal! conn {:wallet w :exit :close}))))
            (is (= 90M (left conn a)) "25 returned, the reservation's 10 consumed")))
        (is (refused? [(seal-entity w (seal/seal-id w))]) "a second seal of a wallet")))))

(deftest a-historical-wallet-seals-to-a-room-root
  (with-ledger
    (fn [conn]
      (let [a (random-uuid) e (random-uuid) x (random-uuid)]
        (ledger/open-account! conn {:id a :purpose :room})
        (ledger/open-account! conn {:id x :purpose :world :refund-to a})
        (send! conn {:kind :mint :source kontor/source-account :destination (ref a) :resources {usd 10M}})
        ;; an escrow, as the deleted LedgerAuthority opened them: no refund-to
        (ledger/open-account! conn {:id e :purpose :escrow})
        (send! conn {:kind :grant :source (ref a) :destination (ref e) :resources {usd 4M}})
        (is (thrown? Exception (gate/transact-with-validation
                                conn (seal/seal-tx-data (seal/sample @conn e) :recovery x (Date.))))
            "not to a wallet that is no Room root")
        (is (= ::seal/no-refund-destination
               (:type (ex-data (try (seal/seal! conn {:wallet e :exit :recovery}) (catch Exception ex ex))))))
        (is (= :committed (:status (seal/seal! conn {:wallet e :exit :recovery :destination a}))))
        (is (= 10M (left conn a)))
        (is (= ::seal/seal-conflict
               (:type (ex-data (try (seal/seal! conn {:wallet e :exit :recovery :destination x})
                                    (catch Exception ex ex))))))))))

(deftest a-wallet-without-an-account-needs-no-seal
  (with-ledger
    (fn [conn]
      (is (= {:status :absent} (seal/seal! conn {:wallet (random-uuid) :exit :close}))))))
