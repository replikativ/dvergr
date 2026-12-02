(ns dvergr.system.room-store-gc-test
  "The storage GC sweep (`gc-stores!`, the daemon's `:gc`) collects room
   stores, not only the system DB: each room system's collection runs and is
   awaited (D15). Room stores lose orphan garbage only and keep all history,
   whatever retention the sweep was given (step 7, D11); a KB attached
   `:read` from another room is its owner's storage; a disabled GC refuses."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [clojure.core.async :as async]
            [datahike.versioning :as dv]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [dvergr.system.rooms :as rooms]
            [org.replikativ.spindel.core :as spindel]))

(def ^:dynamic *daemon* nil)

(use-fixtures :once
  (fn [f]
    (let [prev-home (paths/home)]
      (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-room-store-gc-" (random-uuid)))
      (sdb/reset-conn!)
      (let [dmn (daemon/start! {:agents {}})]
        (try
          (binding [*daemon* dmn] (f))
          (finally
            (try (daemon/stop! dmn) (catch Exception _))
            (sdb/reset-conn!)
            (paths/set-home! prev-home)))))))

(defn- op [k args] (ops/invoke *daemon* principal/local-principal k args))

(defn- room
  "A new room: `{:room live-room :id registry-uuid :kb kb-system-id
   :kb-sid runtime-system-id}`."
  [slug]
  (let [name (:id (op :room/create {:title slug :slug slug}))
        live (ops/resolve-room *daemon* name)
        rid (:room/id (sdb/room-by-slug slug))
        kb (:system (first (sdb/systems-for-room-of-type rid :kb)))]
    {:room live :id rid :kb (:system/id kb) :kb-sid (rooms/kb-system-name (:system/scope kb))}))

(def ^:private schema
  [{:db/ident :gc/key :db/valueType :db.type/string :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :gc/value :db/valueType :db.type/long :db/cardinality :db.cardinality/one}])

(defn- overwrite!
  "Write one entity, then overwrite its value `n` times."
  [{:keys [room id]} n]
  (binding [spindel/*world* (:ctx room)]
    (let [conn (rooms/room-kb-conn (:ctx room) id)]
      (dh/transact conn schema)
      (dotimes [i n]
        (dh/transact conn [{:gc/key "k" :gc/value i}])))))

(defn- dead-branch-garbage!
  "Leave orphaned index blobs in the room's KB store, as a dead fork branch
   does: write `n` entities onto a branch of the KB, then delete the branch."
  [{:keys [room id]} n]
  (binding [spindel/*world* (:ctx room)]
    (let [conn (rooms/room-kb-conn (:ctx room) id)
          db (:db-after (dh/with @conn (mapv (fn [i] {:gc/key (str "branch-" i) :gc/value i}) (range n))))]
      (dv/force-branch! db :gc-dead #{:db})
      (dv/delete-branch! conn :gc-dead))))

(defn- current-and-history
  "The KB's current value, the values its history index keeps, and the
   number of commits reachable from its head (history collapse deletes the
   commits before its cutoff)."
  [{:keys [room id]}]
  (binding [spindel/*world* (:ctx room)]
    (let [conn (rooms/room-kb-conn (:ctx room) id)]
      [(dh/q '[:find ?v . :where [?e :gc/key "k"] [?e :gc/value ?v]] @conn)
       (set (dh/q '[:find [?v ...] :where [?e :gc/key "k"] [?e :gc/value ?v]] (dh/history @conn)))
       (count (async/<!! (dv/branch-history conn)))])))

(defn- with-gc
  "Run `f` with deleting GC enabled (`on?`). The stores' writers are shared
   (datahike's default), so a collection spares blobs younger than 15 minutes
   (`:min-age-ms`): the test's fresh garbage is collected with no floor."
  [on? f]
  (let [prev (rooms/storage-gc-enabled?)
        gc-storage dh/gc-storage]
    (try (rooms/enable-storage-gc! on?)
         (with-redefs [dh/gc-storage (fn
                                       ([conn] (gc-storage conn (java.util.Date. 0) {:min-age-ms 0}))
                                       ([conn rb] (gc-storage conn rb {:min-age-ms 0}))
                                       ([conn rb opts] (gc-storage conn rb (assoc opts :min-age-ms 0))))]
           (f))
         (finally (rooms/enable-storage-gc! prev)))))

(deftest a-sweep-collects-room-stores-and-keeps-their-history
  (let [a (room "gc-a") b (room "gc-b")]
    (overwrite! a 40)
    (overwrite! b 5)
    (dead-branch-garbage! a 200)
    (dead-branch-garbage! b 50)
    ;; B's KB attached `:read` to A: registered in A's world, B's storage
    (sdb/attach! (:id a) (:kb b) :read)
    (rooms/ensure-granted-kb! (:id a) (:kb b))
    (with-gc true
      (fn []
        (let [a-before (current-and-history a) b-before (current-and-history b)]
        ;; what the daemon passes for `:retention-days 1`
          (let [report (rooms/gc-stores! {:remove-before (java.util.Date.)})
                a-reports (get-in report [:systems (:id a)])]
            (is (= (count (sdb/all-rooms)) (:rooms report)) (pr-str report))
            (is (contains? (:system-db report) :reclaimed) (pr-str (:system-db report)))
            (testing "a room KB's orphaned blobs (a dead branch's) are reclaimed: the collection ran and was awaited"
              (is (pos? (long (or (:reclaimed (get a-reports (:kb-sid a))) 0)))
                  (pr-str (get a-reports (:kb-sid a)))))
            (testing "every collected system reports its outcome, none merely started"
              (is (seq a-reports))
              (is (every? #(and (map? %) (not (contains? % :error))) (vals a-reports)) (pr-str a-reports)))
            (testing "a KB attached :read from another room is not collected by it"
              (is (not (contains? a-reports (:kb-sid b))) (pr-str (keys a-reports)))
              (is (contains? (get-in report [:systems (:id b)]) (:kb-sid b)) "only by its owner"))
            (testing "the data is intact and its history kept despite the retention"
              (is (= [39 (set (range 40))] (pop a-before)))
              (is (< 40 (peek a-before)) "a's 40 overwrites are commits")
              (is (= a-before (current-and-history a)))
              (is (= b-before (current-and-history b))))))))))

(deftest a-disabled-gc-still-refuses
  (with-gc false
    (fn []
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Storage GC is off" (rooms/gc-stores!)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Storage GC is off"
                            (rooms/gc-stores! {:remove-before (java.util.Date.)}))))))
