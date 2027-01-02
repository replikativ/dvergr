(ns dvergr.room.ownership-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [datahike.dependency-tracking :as deps]
            [dvergr.room.ownership :as own]))

(deftest concurrent-replacement-and-conditional-release
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)
        workflow (random-uuid) basis (random-uuid)
        claim #(own/acquire! conn workflow basis %)]
    (try
      (own/install! conn)
      (let [a (claim nil) old (:generation a)
            id (random-uuid) digest (random-uuid) payer (random-uuid)]
        (is (thrown-with-msg? Exception #"already-open" (claim nil)))
        (is (thrown-with-msg? Exception #"changed-interpreter"
                              (own/acquire! conn workflow (random-uuid) old)))
        (is (= :ok (own/exclusive! conn a
                                   (fn []
                                     (is (thrown-with-msg? Exception #"busy" (claim old)))
                                     (is (thrown-with-msg? Exception #"busy" (own/release! conn a)))
                                     :ok))))
        (own/reserve! conn a id digest payer)
        (is (thrown-with-msg? Exception #"wrong-attempt" (own/admit! conn a id :dispatch)))
        (own/admit! conn a id :charge)
        (is (thrown-with-msg? Exception #"wrong-attempt" (own/admit! conn a id :charge)))
        (let [go (promise)
              attempts (mapv (fn [_] (future @go (try (claim old) (catch Exception e (:type (ex-data e)))))) (range 2))
              _ (deliver go true)
              results (mapv #(deref % 5000 ::timeout) attempts)
              b (first (filter map? results))]
          (is (= 1 (count (filter map? results))))
          (is (= 1 (count (filter #{::own/stale} results))))
          (own/release! conn a)
          (is (= (:generation b) (own/active @conn workflow)))
          (is (thrown-with-msg? Exception #"stale" (own/exclusive! conn a (fn [] :no))))
          (is (thrown-with-msg? Exception #"stale" (own/reserve! conn a (random-uuid) digest payer)))
          (is (thrown-with-msg? Exception #"stale" (own/admit! conn a id :dispatch)))
          (is (thrown-with-msg? Exception #"wrong-attempt" (own/admit! conn b id :dispatch)))
          (is (thrown? Exception (own/reserve! conn b id digest payer)))
          (is (= old (:delivery.attempt/generation (dh/entity @conn [:delivery.attempt/id id]))))
          (own/release! conn b)
          (is (nil? (own/active @conn workflow)))
          (is (thrown-with-msg? Exception #"stale" (claim old)))
          (is (not= old (:generation (claim nil))))))
      (finally (dh/release conn) (dh/delete-database cfg)))))

(deftest tracking-follows-the-successful-acquisition
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)
        workflow (random-uuid) basis (random-uuid)
        selector {:attributes #{:delivery/active}}
        claim #(own/acquire! conn workflow basis %1 {:track-dependencies {::active %2}})]
    (try
      (own/install! conn)
      (let [ticket (claim nil selector)
            token (deps/token @conn ::active selector)]
        (is (some? token))
        (is (thrown-with-msg? Exception #"already-open" (claim nil nil)))
        (is (identical? token (deps/token @conn ::active selector)))
        (own/release! conn ticket)
        (is (not (deps/valid? token @conn ::active selector)))
        (claim nil nil)
        (is (nil? (deps/token @conn ::active))))
      (finally (dh/release conn) (dh/delete-database cfg)))))
