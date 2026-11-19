(ns dvergr.system.component-merge-test
  "Merge permissions per system: the registry identity of a runtime system
   is exact, and a merge that would write a system the room may no longer
   write is refused. The cases on adopted settlement leaves (transfer and
   partition) come back with port step 5c-3."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.discourse :as discourse]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.datahike :as substrate]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.rooms :as rooms]
            [dvergr.test-support :as test-support]))

(defn- database []
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :schema-flexibility :write :keep-history? true :commit-graph? true}]
    (dh/create-database cfg)
    {:cfg cfg :conn (dh/connect cfg)}))

(defn with-world [f]
  (let [registry (database) left (database) right (database)
        room-id (random-uuid) slug (str "component-merge-" room-id)
        parent (discourse/make-room {:id (keyword slug) :ctx (rctx/world) :store (memory/make)})
        systems (mapv (fn [side]
                        (let [id (random-uuid) name (str "component-" (name side) "-" id)]
                          {:system/id id :system/type :kb :system/name name
                           :system/scope (str "/memory/" name) :sid (str "room-kb-" name)})) [:left :right])]
    (try
      (dh/transact (:conn registry) sdb/schema)
      (dh/transact (:conn registry) (into [{:room/id room-id :room/slug slug :room/name slug}]
                                          (map #(dissoc % :sid) systems)))
      (doseq [[db system] (map vector [left right] systems)]
        (substrate/provision! (:ctx parent)
                              {:conn (:conn db) :schema? false :system-name (:sid system) :system-type :kb
                               :extra-schema [{:db/ident :datum/id :db/valueType :db.type/uuid
                                               :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
                                              {:db/ident :datum/text :db/valueType :db.type/string
                                               :db/cardinality :db.cardinality/one}]})
        (dh/transact (:conn db) [{:datum/id room-id :datum/text "base"}]))
      (with-redefs [sdb/get-conn (constantly (:conn registry))]
        (doseq [system systems] (sdb/attach! room-id (:system/id system) :read-write))
        (f {:parent parent :room-id room-id :slug slug :systems systems
            :left (:conn left) :right (:conn right)}))
      (finally
        (discourse/close-room! parent)
        (doseq [{:keys [cfg conn]} [registry left right]]
          (dh/release conn)
          (dh/delete-database cfg))))))

(defn value [conn]
  (dh/q '[:find ?text . :where [_ :datum/text ?text]] @conn))

(defn fork-and-change [parent room-id systems sides]
  (let [fork (discourse/fork-room parent {:isolation :ctx})]
    (doseq [n sides]
      (dh/transact (:conn (systems/system (:ctx fork) (:sid (nth systems n))))
                   [{:datum/id room-id :datum/text (str "changed-" n)}]))
    fork))

(defn- pending-5c-3 [what]
  (test-support/skip! (str what ": adopted settlement leaves (transfer/partition), port step 5c-3")))

(deftest adopted-component-rechecks-downgraded-and-detached-grants-before-journaling
  (pending-5c-3 "adopted-component-rechecks-downgraded-and-detached-grants-before-journaling"))

(deftest unchanged-blocked-component-can-settle-without-authorizing-a-write
  (pending-5c-3 "unchanged-blocked-component-can-settle-without-authorizing-a-write"))

(deftest protected-unknown-error-and-uninspectable-deltas-fail-closed
  (pending-5c-3 "protected-unknown-error-and-uninspectable-deltas-fail-closed"))

(deftest unpartitioned-authority-is-not-confused-with-a-fixed-settlement-leaf
  (pending-5c-3 "unpartitioned-authority-is-not-confused-with-a-fixed-settlement-leaf"))

(deftest registry-identity-is-exact-and-ambiguity-refuses
  (with-world
    (fn [{:keys [systems]}]
      (let [db @(sdb/get-conn) system (first systems)]
        (is (= (:system/id system) (:system/id (rooms/registry-system-for db (:sid system)))))
        (is (nil? (rooms/registry-system-for db "not-registered")))
        (dh/transact (sdb/get-conn) [{:system/id (random-uuid) :system/type :kb
                                      :system/name "collision" :system/scope (str "/other/" (:system/name system))}])
        (is (thrown? clojure.lang.ExceptionInfo (rooms/registry-system-for (:sid system))))))))

(deftest ambiguous-target-cannot-borrow-a-colliding-systems-write-grant
  ;; the whole-fork merge; the same on an adopted leaf comes with 5c-3
  (with-world
    (fn [{:keys [parent room-id slug systems left]}]
      (let [fork (fork-and-change parent room-id systems [0])
            system (first systems)
            before-collision (rooms/system-write-check room-id false)]
        (dh/transact (sdb/get-conn)
                     [{:system/id (random-uuid) :system/type :kb :system/name "collision"
                       :system/scope (str "/other/" (:system/name system))}])
        (is (true? (before-collision (:sid system))) "A previously captured policy keeps its DB snapshot")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ambiguous registry identity"
                              ((rooms/system-write-check room-id false) (:sid system))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ambiguous registry identity"
                              (rooms/assert-merge-permitted! slug (discourse/fork-handle fork))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ambiguous registry identity"
                              (discourse/merge-room parent fork)))
        (is (= "base" (value left)))
        (is (= :open (discourse/fork-status fork)) "the refused merge left the fork open")
        (discourse/discard fork)))))

(deftest malformed-protected-locator-never-becomes-an-unregistered-local-system
  (with-world
    (fn [{:keys [room-id systems]}]
      (let [system (first systems)]
        (dh/transact (sdb/get-conn)
                     [[:db/retract [:system/id (:system/id system)]
                       :system/scope (:system/scope system)]])
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no valid scope locator"
                              (rooms/registry-system-for (:sid system)))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no valid scope locator"
                            (rooms/system-write-check room-id false))))))
