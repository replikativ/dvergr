(ns dvergr.system.component-merge-test
  "Merge permissions per system: the registry identity of a runtime system
   is exact, and a merge that would write a system the room may no longer
   write is refused, on a whole fork and on an adopted settlement leaf
   (`dvergr.rooms.forks` adoption, D1)."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.discourse :as discourse]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.datahike :as substrate]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.rooms :as rooms]
            [dvergr.test-support :as test-support]
            [dvergr.test-world :as tw]
            [dvergr.rooms.settlement :as settlement]))

(defn- database []
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :schema-flexibility :write :keep-history? true :commit-graph? true}]
    (dh/create-database cfg)
    {:cfg cfg :conn (dh/connect cfg)}))

(defn with-world [f]
  (let [registry (database) left (database) right (database)
        room-id (random-uuid) slug (str "component-merge-" room-id)
        w (rctx/world)
        systems (mapv (fn [side]
                        (let [id (random-uuid) name (str "component-" (name side) "-" id)]
                          {:system/id id :system/type :kb :system/name name
                           :system/scope (str "/memory/" name) :sid (str "room-kb-" name)})) [:left :right])]
    (try
      (dh/transact (:conn registry) sdb/schema)
      (dh/transact (:conn registry) (into [{:room/id room-id :room/slug slug :room/name slug}]
                                          (map #(dissoc % :sid) systems)))
      (doseq [[db system] (map vector [left right] systems)]
        (substrate/provision! w
                              {:conn (:conn db) :schema? false :system-name (:sid system) :system-type :kb
                               :extra-schema [{:db/ident :datum/id :db/valueType :db.type/uuid
                                               :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
                                              {:db/ident :datum/text :db/valueType :db.type/string
                                               :db/cardinality :db.cardinality/one}]})
        (dh/transact (:conn db) [{:datum/id room-id :datum/text "base"}]))
      (with-redefs [sdb/get-conn (constantly (:conn registry))]
        (doseq [system systems] (sdb/attach! room-id (:system/id system) :read-write))
        (tw/with-room!
          {:ctx w :id (keyword slug) :slug slug
           :world-spec {:registry (:conn registry) :incarnation room-id
                        :registrations (into {} (for [sys systems]
                                                  [(:sid sys) {:system-id (:system/id sys) :owned? false
                                                               :release! (constantly nil)}]))}}
          (fn [parent]
            (f {:parent parent :room-id room-id :slug slug :systems systems
                :left (:conn left) :right (:conn right)}))))
      (finally
        (doseq [{:keys [cfg conn]} [registry left right]]
          (dh/release conn)
          (dh/delete-database cfg))))))

(defn value [conn]
  (dh/q '[:find ?text . :where [_ :datum/text ?text]] @conn))

(defn fork-and-change [parent room-id systems sides]
  (let [fork (discourse/fork-room parent {:isolation :ctx})]
    (doseq [n sides]
      (systems/edit! (:ctx fork) (:sid (nth systems n))
                     (fn [conn]
                       (dh/transact conn [{:datum/id room-id :datum/text (str "changed-" n)}])
                       :ok)))
    fork))

(defn partition-world
  "Adopt `fork` and split it into one leaf per system, keyed `:left` and
   `:right`."
  [fork systems]
  (let [transfer (forks/adopt! fork :test-adopter {:prepare! (constantly :adoption-receipt)})]
    (forks/partition-adoption! transfer (zipmap [:left :right] (map (comp hash-set :sid) systems))
                               {:independent? (fn [_ _] true)})))

(defn leaf [tree sid]
  (first (filter #(contains? (get-in % [:fork/descriptor :fork/systems]) sid) (:fork/partitions tree))))

(defn lifecycle
  "The owner's settlement callbacks: the grant preflight on a merge, then
   its durable intent (counted)."
  [slug node prepared]
  {:prepare! (fn [_]
               (rooms/assert-fork-merge-permitted! slug (:fork/handle node))
               (swap! prepared inc))})

(defn- settle [node operation lifecycle]
  (forks/settle-adoption! node (if (= :discard operation) :discard :merge)
                          (if (= :discard operation) (dissoc lifecycle :prepare!) lifecycle)))

(deftest adopted-component-rechecks-downgraded-and-detached-grants-before-journaling
  (doseq [revocation [:downgrade :detach]]
    (with-world
      (fn [{:keys [parent room-id slug systems left right]}]
        (let [fork (fork-and-change parent room-id systems [0 1])
              tree (partition-world fork systems)
              blocked (leaf tree (:sid (first systems)))
              allowed (leaf tree (:sid (second systems)))
              prepared (atom 0)]
          (if (= revocation :downgrade)
            (sdb/attach! room-id (:system/id (first systems)) :read)
            (sdb/detach! room-id (:system/id (first systems))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"may no longer write|Cannot inspect the selected"
                                (settle blocked :merge (lifecycle slug blocked prepared))))
          (is (zero? @prepared) "No durable settling intent before permission")
          (is (= :transferred (:fork/status (forks/fork-descriptor blocked))))
          (is (= "base" (value left)))
          (let [merged (settle allowed :merge (lifecycle slug allowed prepared))
                discarded (settle blocked :discard (lifecycle slug blocked prepared))]
            (is (= "changed-1" (value right)) "A blocked sibling does not block the selected allowed leaf")
            (is (= "base" (value left)))
            (is (= 1 @prepared) "Revocation does not prevent discard")
            (forks/release-adoption! (assoc tree :fork/partitions [merged discarded]))))))))

(deftest unchanged-blocked-component-can-settle-without-authorizing-a-write
  (with-world
    (fn [{:keys [parent room-id slug systems left right]}]
      (let [tree (partition-world (fork-and-change parent room-id systems [1]) systems)
            prepared (atom 0)]
        (sdb/attach! room-id (:system/id (first systems)) :read)
        (let [settled (mapv #(settle % :merge (lifecycle slug % prepared)) (:fork/partitions tree))]
          (is (= "base" (value left)))
          (is (= "changed-1" (value right)))
          (forks/release-adoption! (assoc tree :fork/partitions settled)))))))

(deftest protected-unknown-error-and-uninspectable-deltas-fail-closed
  (with-world
    (fn [{:keys [parent room-id slug systems left]}]
      (let [tree (partition-world (fork-and-change parent room-id systems [0]) systems)
            node (leaf tree (:sid (first systems))) handle (:fork/handle node)
            sid (:sid (first systems))]
        (sdb/detach! room-id (:system/id (first systems)))
        (doseq [diff [{} {sid nil} {sid {:error :unavailable}}]]
          (with-redefs [settlement/entries (constantly diff)]
            (is (thrown? clojure.lang.ExceptionInfo (rooms/assert-fork-merge-permitted! slug handle)))))
        (with-redefs [settlement/entries (fn [_] (throw (ex-info "Cannot diff" {})))]
          (is (thrown? clojure.lang.ExceptionInfo (rooms/assert-fork-merge-permitted! slug handle))))
        (is (thrown? clojure.lang.ExceptionInfo (rooms/assert-fork-merge-permitted! "missing-room" handle)))
        (is (= "base" (value left)))
        (is (= :transferred (:fork/status (forks/fork-descriptor node))))
        (forks/release-adoption!
         (assoc tree :fork/partitions (mapv #(settle % :discard {}) (:fork/partitions tree))))))))

(deftest unpartitioned-authority-is-not-confused-with-a-fixed-settlement-leaf
  (with-world
    (fn [{:keys [parent room-id slug systems]}]
      (let [transfer (forks/adopt! (fork-and-change parent room-id systems []) :test-adopter
                                   {:prepare! (constantly :receipt)})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"fixed partition leaf"
                              (rooms/assert-fork-merge-permitted! slug (:fork/handle transfer))))
        (forks/release-adoption! (forks/settle-adoption! transfer :discard))))))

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
