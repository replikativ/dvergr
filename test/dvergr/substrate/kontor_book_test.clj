(ns dvergr.substrate.kontor-book-test
  "A room's business book settles by replay: a fork books as the root does,
   the parent renumbers what it takes in, review sees intents and the
   parent's claims, and a claim both sides made blocks the merge. The forks
   are the v2 yggdrasil layer's, the book's settlement its policy hooks."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.substrate.kontor-book :as book]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.rooms :as rooms]
            [dvergr.test-support :as test-support]
            [kontor.book :as kbook]
            [kontor.numbering :as numbering]
            [org.replikativ.spindel.v2.yggdrasil :as vygg]))

(def ^:private eur [:kontor.commodity/symbol "EUR"])
(def ^:private ar [:kontor.account/path "Assets:Receivable"])
(def ^:private rev [:kontor.account/path "Income:Sales"])

(defn- book-conn []
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? true :commit-graph? true :schema-flexibility :write}]
    (d/create-database cfg)
    (d/connect cfg)))

(defn- seed! [conn]
  (d/transact conn [{:kontor.commodity/symbol "EUR" :kontor.commodity/name "Euro" :kontor.commodity/precision 2}
                    {:kontor.journal/code "SALE" :kontor.journal/type :sale}
                    {:kontor.account/path "Assets:Receivable" :kontor.account/type :asset}
                    {:kontor.account/path "Income:Sales" :kontor.account/type :income}])
  (numbering/configure-journal! conn [:kontor.journal/code "SALE"]
                                {:prefix "RE/{year}/" :reset :yearly :padding 4}))

(defn- conn-in [fork] (:conn (systems/system (:world fork) "book")))

(defn- sell! [conn amount date & [opts]]
  (kbook/sell! conn (merge {:debit-account ar :credit-account rev :amount amount
                            :commodity eur :effective-date date}
                           opts)))

(defn- numbers [conn]
  (sort (d/q '[:find [?x ...] :where [?t :kontor.transaction/sequence-number _]
               [?t :kontor.transaction/external-id ?x]]
             (d/db conn))))

(deftest a-fork-s-book-settles-by-replay
  (test-support/with-room-world [w]
    (let [conn (book-conn)]
      (book/register-book! w conn "book")
      (seed! conn)
      (sell! conn 100 #inst "2026-03-01")
      (let [f (systems/fork! w {})]
        (sell! (conn-in f) 250 #inst "2026-03-02")
        (is (= ["RE/2026/0001" "RE/2026/0002"] (numbers (conn-in f))))
        ;; the room books meanwhile
        (sell! conn 40 #inst "2026-03-02")
        (testing "review reads intents, not datoms"
          (is (= 1 (count (get-in (vygg/diff f) ["book" :intents]))))
          (is (empty? (vygg/conflicts f))))
        (is (= :merged (:status (vygg/merge! f {}))))
        (is (= ["RE/2026/0001" "RE/2026/0002" "RE/2026/0003"] (numbers conn))
            "gapless: the fork's entry took the room's next number")))))

(deftest a-bank-line-both-sides-matched-blocks-the-merge
  (test-support/with-room-world [w]
    (let [conn (book-conn)]
      (book/register-book! w conn "book")
      (seed! conn)
      (let [f (systems/fork! w {})]
        (sell! (conn-in f) 70 #inst "2026-03-02" {:external-id "PAY-line-7"})
        (sell! conn 70 #inst "2026-03-02" {:external-id "PAY-line-7"})
        (is (= [{:system "book" :key [:external-id "PAY-line-7"]}]
               (mapv #(select-keys % [:system :key]) (vygg/conflicts f))))
        (let [refusal (try (vygg/merge! f {}) nil
                           (catch clojure.lang.ExceptionInfo e (ex-data e)))]
          (is (= [::vygg/refused :conflicts] [(:type refusal) (:reason refusal)])))
        (is (= :open (:status (vygg/status f))) "the refused merge left the fork open")
        (is (= 1 (count (numbers conn))) "nothing was booked twice")
        (vygg/discard! f {})))))

(deftest a-room-book-registers-in-the-room-world
  ;; the path a room's :book system takes when the room is hydrated: a
  ;; system of type :book in the room's world, merged after the repo and
  ;; before the datahike stores (:merge-rank 1), its kontor schema installed
  (let [dir (str (System/getProperty "java.io.tmpdir") "/room-book-" (random-uuid))]
    (test-support/with-room-world [w]
      (#'rooms/register-system-into! w {:system/type :book :system/scope dir})
      (let [sid (rooms/book-system-name dir)
            conn (:conn (systems/system w sid))]
        (try
          (is (= {:type :book :merge-rank 1} (get (systems/metas w) sid)))
          (seed! conn)
          (sell! conn 30 #inst "2026-03-02")
          (is (= ["RE/2026/0001"] (numbers conn)))
          (is (thrown? clojure.lang.ExceptionInfo (book/register-book! nil conn sid))
              "a book is registered in a named world")
          (finally
            (systems/unregister! w sid)
            (d/release conn)))))))
