(ns dvergr.rooms.scriptum-test
  "A dedicated private search index on the production room host."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.substrate.systems :as systems]
            [dvergr.rooms.workspace-test :as files]
            [dvergr.rooms.world :as world]
            [dvergr.rooms.world-publication :as journal]
            [dvergr.rooms.world-test :as fixtures]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.stores :as stores]
            [scriptum.checkpoints :as cp]
            [scriptum.core :as sc]
            [scriptum.yggdrasil.checkpoints :as index]
            [yggdrasil.protocols :as p])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- doc [name] {:name {:type :string :stored? true :value name}})

(defn- documents [reader]
  (frequencies (map #(get % "name") (sc/search-store-snapshot reader :all))))

(defn- close! [workspace]
  (is (= :deleted (:status (stores/await-closed (stores/close! (:ctx workspace)) 10000)))))

(defn- plan [db]
  (when-let [bytes (repo/read (atom db) "plan.txt")]
    (String. ^bytes bytes "UTF-8")))

(defn- routes [db]
  (set (d/q '[:find [?n ...] :where [?e :route ?n]] db)))

(defn- private-review! [host parent sid]
  (let [child (world/workspace! host parent :helper)]
    (try
      ;; Neither the room nor its coordinator started with this database.
      (world/attach! host child :attached)
      (world/edit! host child :attached #(do (d/transact % [{:route 42}]) :ok))
      (world/edit! host child files/sid #(do (repo/write! % "plan.txt" (.getBytes "42" "UTF-8")) :ok))
      (is (= :ok (world/edit! host child sid #(do (sc/add-doc % (doc "plan")) :ok))))
      (is (= {"seed" 1 "plan" 1} (world/read! host child sid documents)))
      (is (= {"seed" 1} (world/read! host parent sid documents)))
      (is (nil? (world/read! host parent files/sid plan)))
      (is (not (contains? (stores/versions (:ctx parent)) :attached)))
      (world/review! host parent child :coordinator)
      (finally (close! child)))))

(defn- restore-review-basis! [owner host parent sid]
  (let [cut (stores/versions (:ctx parent))
        bases (update-vals cut #(hash-map :snapshot (str %)))]
    ;; The pending human review still protects this cut after the author edits again.
    (world/edit! host parent sid #(do (sc/add-doc % (doc "later")) :ok))
    (cp/collect! owner)
    (let [scope (fixtures/open-scope parent {:bases bases})
          w (:world scope)]
      (try
        (is (= cut (stores/versions w)))
        (is (= {"seed" 1 "route" 1 "plan" 1} (systems/read! w sid documents)))
        (is (= #{42} (systems/read! w :attached routes)))
        (is (= "42" (systems/read! w files/sid plan)))
        (finally
          (is (:acknowledged? (settlement/settle! scope :discard {}))))))))

(defn- review-in-room! [owner sid {:keys [host room dbs dir]}]
  (let [parent (world/workspace! host room :coordinator)
        review (private-review! host parent sid)]
    ;; Only the retained review protects the helper's version now.
    (cp/collect! owner)
    (world/edit! host parent sid #(do (sc/add-doc % (doc "route")) :ok))
    (is (= :conflict (:status (world/land! host parent review (:state review)))))
    (let [prepared (world/prepare! host parent review
                                   (fn [{:keys [before after target writer]}]
                                     (is (= {"seed" 1} (documents before)))
                                     (is (= {"seed" 1 "plan" 1} (documents after)))
                                     (is (= {"seed" 1 "route" 1} (documents target)))
                                     (sc/add-doc writer (doc "plan"))
                                     :ok))]
      (is (= :deleted (:status (world/release-review! host review))))
      (cp/collect! owner)
      (is (= :landed (:status (world/land! host parent prepared (:state prepared)))))
      (is (= :deleted (:status (world/release-review! host prepared)))))
    (cp/collect! owner)
    (is (= {"seed" 1 "route" 1 "plan" 1} (world/read! host parent sid documents)))
    (is (= #{42} (world/read! host parent :attached routes)))
    (is (= "42" (world/read! host parent files/sid plan)))
    (let [decision (world/review! host room parent :human)]
      (restore-review-basis! owner host parent sid)
      (close! parent)
      (is (= ::world/proposal-only
             (try (world/proposal host decision [:attached files/sid sid])
                  nil
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
      (is (= :deleted (:status (world/release-review! host decision))))
      (is (empty? (journal/records dir)))
      (is (not (contains? (:members (journal/room-state dir)) :attached)))
      (is (empty? (routes @(:attached dbs))))
      (is (nil? (world/read! host room files/sid plan)))
      (is (= {"seed" 1} (world/read! host room sid documents))))))

(defn- exercise! [owner system]
  (let [sid "search-index"
        actions (fixtures/room-fixture
                 {sid {:type :data :setup (constantly system)}
                  files/sid {:type :repo :setup files/setup}}
                 #(assoc-in % [:registrations sid :proposal-only?] true)
                 (fn [{:keys [actions] :as env}]
                   (fixtures/scheduled! env #(review-in-room! owner sid env))
                   actions))]
    (is (= {[:release :base] 1 [:delete :base] 1 [:release :attached] 1
            [:release sid] 1 [:release files/sid] 1}
           (frequencies (map #(subvec % 0 2) @actions))))))

(deftest dedicated-private-search
  (let [dir (.toFile (Files/createTempDirectory "room-index-" (make-array FileAttribute 0)))
        record (io/file dir "registration.edn")
        registration {:config {:backend :file :path (str dir "/index") :id (random-uuid)}
                      :enrollment (random-uuid)
                      :authority (random-uuid)}]
    (try
      (spit record (pr-str registration))
      (let [{:keys [config enrollment authority]} registration]
        (with-open [owner (cp/create! config enrollment [(doc "seed")])]
          (exercise! owner (index/system owner authority))
          (cp/collect! owner)
          (is (empty? (:roots (cp/inventory owner))))))
      (let [{:keys [config enrollment authority]} (edn/read-string (slurp record))]
        (with-open [owner (cp/open! config enrollment)]
          (let [system (index/system owner authority)
                descriptor (p/as-of system (p/snapshot-id system))]
            (is (= {"seed" 1} (index/with-view system descriptor documents)))
            (is (empty? (:roots (cp/inventory owner)))))))
      (finally (run! io/delete-file (reverse (file-seq dir)))))))
