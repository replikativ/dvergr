(ns dvergr.substrate.kontor-book-test
  "A room's business book settles by replay: a fork books as the root does,
   the parent renumbers what it takes in, review sees intents and the
   parent's claims, and a claim both sides made blocks the merge."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.substrate.kontor-book :as book]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.rooms :as rooms]
            [dvergr.test-support :as test-support]
            [kontor.book :as kbook]
            [kontor.numbering :as numbering]
            [dvergr.rooms.world :as world]
            [dvergr.test-world :as tw]
            [org.replikativ.spindel.stores :as stores]))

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

(defn- sell! [conn amount date & [opts]]
  (kbook/sell! conn (merge {:debit-account ar :credit-account rev :amount amount
                            :commodity eur :effective-date date}
                           opts)))

(defn- numbers [conn]
  (sort (d/q '[:find [?x ...] :where [?t :kontor.transaction/sequence-number _]
               [?t :kontor.transaction/external-id ?x]]
             @conn)))

(defn- review-book! [f]
  (test-support/with-room-world [w]
    (let [conn (book-conn)]
      (try
        (book/register-book! w conn "book")
        (seed! conn)
        (sell! conn 100 #inst "2026-03-01")
        (tw/with-room!
          {:ctx w}
          (fn [room]
            (let [h (world/host w)
                  child (world/workspace! h room :book)]
              (try (f conn h room child)
                   (finally
                     (is (= :deleted (:status (stores/await-closed (stores/close! (:ctx child)) 10000)))))))))
        (finally (d/release conn))))))

(defn- review! [conn h room child opts]
  (systems/edit! (:ctx child) "book" (fn [writer] (sell! writer 250 #inst "2026-03-02" opts) :done))
  (is (= (sort ["RE/2026/0001" (or (:external-id opts) "RE/2026/0002")])
         (systems/read! (:ctx child) "book" #(vec (numbers (delay %))))))
  (sell! conn 40 #inst "2026-03-02" opts)
  (stores/refresh! (:ctx room))
  (world/review! h room child :accountant))

(deftest a-fork-s-book-settles-by-replay
  (review-book!
   (fn [conn h room child]
     (let [review (review! conn h room child nil)]
       (try
         (is (thrown? clojure.lang.ExceptionInfo (world/proposal h review ["book"])))
         (let [prepared (world/prepare! h room review nil)]
           (try
             (let [p (world/proposal h prepared ["book"])]
               (is (= :landed (:status (world/publish! h p (:state p)))))
               (is (= ["RE/2026/0001" "RE/2026/0002" "RE/2026/0003"] (numbers conn))))
             (finally (world/release-review! h prepared))))
         (finally (world/release-review! h review)))))))

(deftest a-bank-line-both-sides-matched-blocks-the-merge
  (review-book!
   (fn [conn h room child]
     (let [review (review! conn h room child {:external-id "PAY-line-7"})
           head (d/commit-id @conn)]
       (try
         (let [refusal (try (world/prepare! h room review nil) nil
                            (catch clojure.lang.ExceptionInfo e (ex-data e)))]
           (is (= ::book/conflicts (:type refusal)))
           (is (= [{:system "book" :key [:external-id "PAY-line-7"]}]
                  (mapv #(select-keys % [:system :key]) (:conflicts refusal)))))
         (is (= head (d/commit-id @conn)))
         (finally (world/release-review! h review)))))))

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
