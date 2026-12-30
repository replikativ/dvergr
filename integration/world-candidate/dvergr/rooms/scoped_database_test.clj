(ns dvergr.rooms.scoped-database-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.world-test :as wt]
            [dvergr.sandbox.ns.datahike :as sandbox]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.rooms :as rooms]
            [org.replikativ.spindel.core :as sp :refer [task]]
            [org.replikativ.spindel.stores :as stores]
            [sci.core :as sci]))

(deftest scoped-sci-access
  (wt/room-fixture
   {}
   (fn [{:keys [host room registry dbs grant]}]
     (let [w (:ctx (world/workspace! host room :worker))
           _ (systems/attach! w :attached)
           connection (fn [sid] (sandbox/world-connection #(sdh/room-database w sid)))
           ctx (sci/init {:bindings {'a (connection :base) 'b (connection :attached)}})
           run #(sci/eval-string* ctx %)
           original (stores/versions w)
           cfg {:store {:backend :memory :id (random-uuid)}}]
       (sandbox/add-datahike-ns! ctx nil w)
       (run "(require '[datahike.api :as d]) (def old @a)")
       (is (thrown? Exception (run "(d/with a [{:x :illegal}])")))
       (is (thrown? Exception (run "(d/transact old [{:x :illegal}])")))
       (is (thrown? Exception (sdh/provision! w {:cfg cfg :system-name :new})))
       (is (not (d/database-exists? cfg)))
       (is (thrown? Exception (rooms/delete-room-db! w (:incarnation room) :anything)))
       (is (= original (stores/versions w)))
       (run "(def result (d/transact a [{:x 1}])) (def other @(d/transact! b [{:y 1}]))")
       (is (= (:base original) (run "(d/commit-id (:db-before result))")))
       (is (= (:base (stores/versions w)) (run "(d/commit-id (:db-after result))")))
       (is (= (:attached (stores/versions w)) (run "(d/commit-id (:db-after other))")))
       (is (= #{} (run "(d/q '[:find ?x :where [_ :x ?x]] old)")))
       (is (= #{[1]} (run "(d/q '[:find ?x :in $a $b :where [$a _ :x ?x] [$b _ :y ?x]] @a @b)")))
       (is (= #{[1]} (run "(d/q {:query '[:find ?x :where [_ :x ?x]] :args [@a]})")))
       (is (= (:base original) (d/commit-id @(:base dbs))))
       (is (= (:attached original) (d/commit-id @(:attached dbs))))
       (run "(def snap @a) (def held (d/entity snap (d/q '[:find ?e . :where [?e :x 1]] snap)))")
       (is (= 1 (run "(:x held)")))
       (is (integer? (run "(:db/id held)")))
       (is (= (:base (stores/versions w)) (run "(d/commit-id (d/entity-db held))")))
       (run "(def hypothetical (:db-after (d/with snap [{:x 42}])))")
       (is (= true (run "(let [read-time (fn [] (d/q '[:find ?t . :where [_ :x 42 ?tx] [?tx :db/txInstant ?t]] hypothetical))
                                first-time (read-time)]
                            (and (some? first-time) (= first-time (read-time))))")))
       (is (= #{[1]} (run "(d/q '[:find ?x :where [_ :x ?x]] @a)")))
       (d/transact registry [[:db/retractEntity [:grant/id grant]]])
       (is (thrown? Exception (run "(:x held)")))
       (is (thrown? Exception (run "(d/entity-db held)")))
       (is (thrown? Exception (run "(d/q '[:find ?x :where [_ :x ?x]] hypothetical)")))
       (is (thrown? Exception (run "(d/q '[:find ?x :where [_ :x ?x]] old)")))
       (is (thrown? Exception (run "(d/transact a [{:x 2}])")))
       (is (= #{[1]} (run "(d/q '[:find ?y :where [_ :y ?y]] @b)")))))))

(deftest plain-fork-uses-inherited-access
  (wt/room-fixture
   {}
   (fn [{:keys [room registry grant]}]
     (let [root (:ctx room)
           particle (sp/fork! root)
           before (stores/versions root)
           read-id #(sp/value (sp/with-world particle (task (systems/query :base d/commit-id))))]
       (try
         (is (= (:base before) (read-id)))
         (is (= :done
                (sp/value (sp/with-world particle
                            (task (systems/write :base (fn [writer]
                                                         (d/transact writer [{:x :particle}])
                                                         :done)))))))
         (is (not= (:base before) (read-id)))
         (is (= before (stores/versions root)))
         (d/transact registry [[:db/retractEntity [:grant/id grant]]])
         (is (thrown? Exception (read-id)))
         (finally (sp/close-world! root particle)))))))
