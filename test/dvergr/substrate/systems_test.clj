(ns dvergr.substrate.systems-test
  "A world's stores over the v2 layer: the world is the first argument and
   nil is refused (P6), registrations carry their type and merge rank, and a
   closed room's stores stay reachable for their release (L6)."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.rooms :as rooms]
            [org.replikativ.spindel.v2.core :as v2]
            [yggdrasil.adapters.datahike :as dh-adapter]))

(defn- with-store [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true
             :commit-graph? true :schema-flexibility :read}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try (f conn)
           (finally (d/release conn) (d/delete-database cfg))))))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest a-nil-world-is-refused-never-an-ambient-one
  (with-store
    (fn [conn]
      (let [w (rctx/world)
            sys (dh-adapter/create conn {:system-name "room-kb-x"})]
        (try
          (systems/register! w sys :kb)
          (binding [v2/*world* w]
            (doseq [f [#(systems/register! nil sys :kb) #(systems/unregister! nil "room-kb-x")
                       #(systems/metas nil) #(systems/system nil "room-kb-x")
                       #(systems/registered nil) #(rooms/room-kb-conn nil (random-uuid))
                       #(rooms/room-msgs-conn nil (random-uuid)) #(rooms/room-system {} "room-kb-x")]]
              (is (= ::systems/no-world (refusal f)))))
          (finally (v2/release-world! w)))))))

(deftest registration-records-type-and-merge-rank
  (with-store
    (fn [conn]
      (let [w (rctx/world)]
        (try
          (systems/register! w (dh-adapter/create conn {:system-name "room-kb-x"}) :kb {:meta {:grant {:x 1}}})
          (is (= {"room-kb-x" {:type :kb :merge-rank 2 :grant {:x 1}}} (systems/metas w)))
          (is (identical? conn (:conn (systems/system w "room-kb-x"))))
          (is (identical? conn (:conn (rooms/room-system {:ctx w} "room-kb-x"))))
          (is (nil? (systems/system w "room-kb-absent")) "an unknown system is nil, as before")
          (is (= [0 1 2] (mapv systems/merge-rank [:repo :book :msgs])))
          (finally (v2/release-world! w)))))))

(deftest a-closed-worlds-stores-stay-reachable-for-their-release
  (with-store
    (fn [conn]
      (let [w (rctx/world)]
        (systems/register! w (dh-adapter/create conn {:system-name "room-msgs-x"}) :msgs)
        (v2/release-world! w)
        (is (true? (v2/await-complete w 10000 false)))
        (testing "the layer dropped the world; dvergr's record still names the store"
          (is (= #{"room-msgs-x"} (set (keys (systems/metas w)))))
          (is (identical? conn (:conn (get (systems/registered w) "room-msgs-x")))))
        (is (true? (systems/unregister! w "room-msgs-x")))
        (is (empty? (systems/metas w)))))))
