(ns dvergr.system.child-only-merge-test
  "A merge writes the parent room's systems only where the grants of the
   durable room the fork descends from permit it, checked on the stopped
   fork and again immediately before each system's durable merge (F8: the
   recheck at the substrate frontier). A system the fork introduces
   (child-only) needs a write grant too; a refused merge leaves the fork
   open."
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.discourse :as discourse]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.datahike :as substrate]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.rooms :as rooms]
            [dvergr.test-world :as tw]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.settlement :as settlement]
            [yggdrasil.adapters.datahike :as adapter]))

(defn- database []
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :schema-flexibility :write :keep-history? true :commit-graph? true}]
    (dh/create-database cfg)
    {:cfg cfg :conn (dh/connect cfg)}))

(defn- with-world [protected? f]
  (let [registry (database)
        kb (database)
        room-id (random-uuid)
        system-id (random-uuid)
        scope (str "/memory/child-only-" system-id)
        runtime-id (str "room-kb-child-only-" system-id)
        slug (str "child-only-" room-id)
        w (rctx/world)]
    (try
      (dh/transact (:conn registry) sdb/schema)
      (dh/transact (:conn registry)
                   (cond-> [{:room/id room-id :room/slug slug :room/name slug}]
                     protected? (conj {:system/id system-id :system/type :kb
                                       :system/name (str "child-only-" system-id)
                                       :system/scope scope})))
      (dh/transact (:conn kb) [{:db/ident :datum/text :db/valueType :db.type/string
                                :db/cardinality :db.cardinality/one}])
      (dh/transact (:conn kb) [{:db/id 100 :datum/text "base"}])
      (with-redefs [sdb/get-conn (constantly (:conn registry))]
        (when protected? (sdb/attach! room-id system-id :read-write))
        (tw/with-room!
          {:id (keyword slug) :slug slug :ctx w
           :world-spec {:registry (:conn registry) :incarnation room-id
                        :registrations {runtime-id (systems/mount (adapter/create (:conn kb)) :kb
                                                                  {:system-id system-id :owned? false
                                                                   :release! (constantly nil)})}}}
          (fn [parent]
            (f {:parent parent :room-id room-id :system-id system-id
                :runtime-id runtime-id :conn (:conn kb)}))))
      (finally
        (doseq [{:keys [cfg conn]} [registry kb]]
          (dh/release conn)
          (dh/delete-database cfg))))))

(defn- register! [room runtime-id conn]
  (systems/attach! (:ctx room) runtime-id))

(defn- revoke! [room-id system-id operation]
  (case operation
    :downgrade (sdb/attach! room-id system-id :read)
    :detach (sdb/detach! room-id system-id)))

(defn- in-parent? [parent runtime-id]
  (contains? (systems/metas (:ctx parent)) runtime-id))

(deftest protected-child-only-adoption-rechecks-current-grants
  (doseq [operation [:downgrade :detach]]
    (with-world
      true
      (fn [{:keys [parent room-id system-id runtime-id conn]}]
        (let [fork (discourse/fork-room parent {:isolation :ctx})]
          (try
            (register! fork runtime-id conn)
            (is (not (in-parent? parent runtime-id)))
            (is (nil? (get-in (settlement/entries (discourse/fork-handle fork)) [runtime-id :before])))
            (is (some? (get-in (settlement/entries (discourse/fork-handle fork)) [runtime-id :after])))
            (revoke! room-id system-id operation)
            (is (false? ((rooms/system-write-check room-id false) runtime-id))
                "The runtime identity must resolve to the revoked protected system")
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"may not write|permission has changed"
                                  (discourse/merge-room parent fork)))
            (is (not (in-parent? parent runtime-id))
                "Refused settlement must not introduce a protected system")
            (is (= :open (discourse/fork-status fork)))
            (is (nil? (discourse/settlement fork)))
            (finally (discourse/discard fork))))))))

(deftest only-authorized-child-only-systems-can-merge
  (doseq [protected? [true false]]
    (with-world
      protected?
      (fn [{:keys [parent runtime-id conn]}]
        (let [fork (discourse/fork-room parent {:isolation :ctx})]
          (try
            (if protected?
              (do
                (register! fork runtime-id conn)
                (discourse/merge-room parent fork)
                (is (in-parent? parent runtime-id))
                (is (= :merged (:op (discourse/settlement fork)))))
              (do
                (is (thrown? clojure.lang.ExceptionInfo (register! fork runtime-id conn)))
                (is (not (in-parent? parent runtime-id)))))
            (finally (discourse/discard fork))))))))

(deftest protected-shared-system-without-a-usable-delta-fails-closed
  (doseq [missing-delta [{} nil]]
    (with-world
      true
      (fn [{:keys [parent room-id system-id runtime-id conn]}]
        (world/enroll! (world/host (:ctx parent)) runtime-id)
        (let [fork (discourse/fork-room parent {:isolation :ctx})
              diff (if (nil? missing-delta) {runtime-id nil} missing-delta)]
          (try
            (systems/edit! (:ctx fork) runtime-id
                           (fn [writer] (dh/transact writer [{:db/id 100 :datum/text "changed"}]) :ok))
            (sdb/detach! room-id system-id)
            (with-redefs [settlement/entries (constantly diff)]
              (is (thrown? clojure.lang.ExceptionInfo (discourse/merge-room parent fork))))
            (is (= "base" (dh/q '[:find ?text . :where [_ :datum/text ?text]] @conn)))
            (is (= :open (discourse/fork-status fork)))
            (finally (discourse/discard fork))))))))

(deftest late-guard-changes-are-rechecked-at-the-substrate-frontier
  (doseq [operation [:downgrade :detach]]
    (with-world
      true
      (fn [{:keys [parent room-id system-id runtime-id conn]}]
        (world/enroll! (world/host (:ctx parent)) runtime-id)
        (let [fork (discourse/fork-room parent {:isolation :ctx})
              guarded (atom [])]
          (try
            (systems/edit! (:ctx fork) runtime-id
                           (fn [writer] (dh/transact writer [{:db/id 100 :datum/text "changed"}]) :ok))
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo #"may not write|permission has changed"
                 (discourse/merge-room
                  parent fork
                  ;; the precheck passed: the grant changes right before the
                  ;; system's durable merge
                  {:guard (fn [sid _meta]
                            (swap! guarded conj sid)
                            (revoke! room-id system-id operation))})))
            (is (= [runtime-id] @guarded) "the guard ran at the frontier of the system's merge")
            (is (= "base" (dh/q '[:find ?text . :where [_ :datum/text ?text]] @conn)))
            (is (= :open (discourse/fork-status fork)))
            (is (nil? (discourse/settlement fork)))
            (finally (discourse/discard fork))))))))

(deftest a-system-registered-while-the-fork-settles-is-refused
  ;; the old frontier case "a guard introduces a protected system": the
  ;; layer refuses a registration in a fork whose settlement is not open,
  ;; so nothing is introduced behind the precheck's back
  (with-world
    true
    (fn [{:keys [parent room-id system-id runtime-id conn]}]
      (sdb/detach! room-id system-id)
      (let [fork (discourse/fork-room parent {:isolation :ctx})]
        (try
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"settlement is not open"
               (discourse/merge-room parent fork {:precheck #(register! fork runtime-id conn)})))
          (is (not (in-parent? parent runtime-id)))
          (is (not (contains? (systems/metas (:ctx fork)) runtime-id)))
          (is (= :open (discourse/fork-status fork)))
          (finally (discourse/discard fork)))))))
