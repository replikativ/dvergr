(ns dvergr.rooms.world-review-test
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.rooms.world-review :as review]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.core :as sp :refer [task]]
            [org.replikativ.spindel.stores :as stores]
            [org.replikativ.spindel.stores.yggdrasil :as y]
            [yggdrasil.adapters.geschichte :as gs]
            [yggdrasil.convergent.lwwr :as reg]))

(defn- close! [x]
  (is (= :deleted (:status (stores/await-closed (stores/close! x) 10000)))))

(defn- memory [sid]
  (y/world-store (reg/lwwr sid {:init :base}) {:ephemeral true}))

(defn- with-rooms [systems f]
  (let [root {:id :root :incarnation (random-uuid) :ctx (sp/world)}]
    (try
      (doseq [[sid store] systems] (stores/register! (:ctx root) sid store))
      (let [parent (review/fork! root :parent)
            fork (review/fork! parent :fork)]
        (try (f root parent fork)
             (finally (close! (:ctx fork)) (close! (:ctx parent)))))
      (finally (close! (:ctx root))))
    (is (every? empty? (map stores/leftovers (vals systems))))))

(defn- write! [{:keys [ctx]} sid f]
  (is (= :ok (sp/value (sp/with-world ctx (task (stores/write sid f))) 10000 ::timeout))))

(defn- put! [room sid value]
  (write! room sid (fn [a] (swap! a reg/set-register value) :ok)))

(defn- read-at [room sid] (stores/view-in (:ctx room) sid reg/value))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defn- with-review [{:keys [retention] :as reviewed} f]
  (let [{:keys [status holder changes]} @retention]
    (is (= :retained status))
    (when holder
      (try (f reviewed changes) (finally (close! holder))))))

(deftest approve-only-the-frozen-subset
  (with-rooms (zipmap ["code" "notes" "grants"] (map memory ["code" "notes" "grants"]))
    (fn [root parent fork]
      (put! fork "code" :reviewed)
      (put! fork "notes" :unapproved)
      (with-review (review/retain! parent fork #{"code"} #{"grants"})
        (fn [{:keys [state land!]} changes]
          (is (= #{"code" "grants"} (set (keys (:entries state)))))
          (put! fork "code" :later)
          (put! parent "notes" :independent)
          (close! (:ctx fork))
          (is (= [:base :reviewed] (mapv #(stores/view-change changes "code" % reg/value)
                                             [:before :after])))
          (is (= ::review/review-changed (refusal #(land! parent (dissoc state :reads)))))
          (is (= ::review/wrong-parent (refusal #(land! (assoc parent :incarnation (random-uuid)) state))))
          (is (= ::review/wrong-parent (refusal #(land! (assoc parent :ctx (:ctx root)) state))))
          (is (= :base (read-at parent "code")))
          (is (= :landed (:status @(land! parent state))))
          (is (= [:reviewed :independent] (mapv #(read-at parent %) ["code" "notes"])))
          (is (= :base (read-at root "code")))
          (is (= :conflict (:status @(land! parent state)))))))))

(deftest moved-grants-or-selected-store-refuse-the-whole-decision
  (doseq [moved ["grants" "notes"]]
    (testing moved
      (with-rooms (zipmap ["code" "notes" "grants"] (map memory ["code" "notes" "grants"]))
        (fn [_ parent fork]
          (put! fork "code" :reviewed)
          (put! fork "notes" :reviewed)
          (with-review (review/retain! parent fork #{"code" "notes"} #{"grants"})
            (fn [{:keys [state land!]} changes]
              (put! parent moved :concurrent)
              (is (= :conflict (:status @(land! parent state))))
              (is (= :base (read-at parent "code")))
              (is (= :concurrent (read-at parent moved)))
              (is (= :reviewed (stores/view-change changes "code" :after reg/value))))))))))

(deftest reject-invalid-decisions
  (with-rooms {"code" (memory "code")}
    (fn [root parent fork]
      (put! fork "code" :work)
      (stores/register! (:ctx fork) "child" (memory "child"))
      (is (= ::review/new-registration (refusal #(review/retain! parent fork #{"child"} #{}))))
      (is (= ::review/invalid-selection (refusal #(review/retain! parent fork #{} #{}))))
      (is (= ::review/invalid-selection (refusal #(review/retain! parent fork #{"code"} #{"code"}))))
      (is (= ::stores/unknown-store (refusal #(review/retain! parent fork #{"missing"} #{}))))
      (is (= ::stores/invalid-guard (refusal #(review/retain! parent fork #{"code"} #{"child"}))))
      (is (= ::review/wrong-parent (refusal #(review/retain! root fork #{"code"} #{}))))
      (let [replacement (review/fork! root :parent)]
        (try
          (is (= ::review/wrong-parent (refusal #(review/retain! replacement fork #{"code"} #{}))))
          (finally (close! (:ctx replacement)))))
      (put! parent "code" :candidate)
      (with-review (review/retain! root parent #{"code"} #{})
        (fn [{:keys [state land!]} _]
          (is (= ::stores/root (refusal #(land! root state))))
          (is (= :base (read-at root "code"))))))))

(deftest dirty-workspace-survives-the-source
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :read :commit-graph? true}
        _ (d/create-database cfg)
        conn (d/connect cfg)
        edit (fn [c text] (repo/write! c "file" (.getBytes ^String text "UTF-8")) :ok)
        text (fn [db] (String. ^bytes (repo/read (atom db) "file") "UTF-8"))]
    (try
      (repo/init! conn)
      (edit conn "dirty")
      (with-rooms {"files" (y/world-store (gs/create conn))}
        (fn [_ parent fork]
          (write! fork "files" #(edit % "reviewed"))
          (with-review (review/retain! parent fork #{"files"} #{})
            (fn [{:keys [state land!]} changes]
              (close! (:ctx fork))
              (is (= "dirty" (stores/view-change changes "files" :before text)))
              (is (= "reviewed" (stores/view-change changes "files" :after text)))
              (is (= :landed (:status @(land! parent state))))
              (is (= "reviewed" (stores/view-in (:ctx parent) "files" text)))
              (is (= "dirty" (text @conn)))))))
      (finally (d/release conn true) (d/delete-database cfg)))))
