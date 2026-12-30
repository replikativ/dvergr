(ns dvergr.rooms.context-scope-test
  "A room's world holds only the room's own systems. An embedder may register
   systems in a world of its own (simmis registers each room's store as a
   `kb:` system); a room created afterwards must not see or branch them."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.paths :as paths]
            [dvergr.substrate.systems :as systems]
            [dvergr.system.db :as sdb]
            [dvergr.system.rooms :as rooms]
            [dvergr.test-support :as test-support]
            [konserve.core :as k]))

(def ^:dynamic *daemon* nil)

(use-fixtures :once
  (fn [f]
    (let [prev-home (paths/home)]
      (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-scope-test-" (random-uuid)))
      (sdb/reset-conn!)
      (let [d (daemon/start! {:agents {}})]
        (try
          (binding [*daemon* d] (f))
          (finally
            (try (daemon/stop! d) (catch Exception _))
            (sdb/reset-conn!)
            (paths/set-home! prev-home)))))))

(defn- system-ids [w] (set (keys (systems/metas w))))

(deftest a-room-sees-none-of-an-embedders-systems
  ;; (the worlds forked from the room come back with `:ctx` fork rooms, port
  ;; step 5c)
  (test-support/with-room-world [embedder]
    (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :read}
          _ (dh/create-database cfg)
          conn (sdh/provision! embedder {:cfg cfg :schema? false :system-name "kb:embedder" :system-type :kb})
          branches #(k/get (:store @conn) :branches nil {:sync? true})
          before (branches)]
      (try
        (is (contains? (system-ids embedder) "kb:embedder") "registered in the embedder's world")
        (ops/invoke *daemon* dvergr.principal/local-principal :room/create {:slug "scoped-room"})
        (let [room (ops/resolve-room *daemon* "scoped-room")]
          (testing "the room holds only the room's own systems"
            (is (not (contains? (system-ids (:ctx room)) "kb:embedder")))
            (is (rooms/holds-msgs-store? (:ctx room) "scoped-room"))
            (is (not (contains? (system-ids (:ctx room)) (rooms/msgs-system-for-slug "scoped-room"))))
            (is (some #(re-find #"^room-kb-" %) (system-ids (:ctx room)))))
          (testing "nor does it branch the embedder's store"
            (is (= before (branches)))))
        (finally
          (systems/unregister! embedder "kb:embedder")
          (dh/release conn)
          (dh/delete-database cfg))))))
