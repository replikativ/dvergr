(ns dvergr.participant.datahike-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.participant :as p]
            [dvergr.participant.datahike :as pd]
            [dvergr.participant.journal :as j]
            [dvergr.participant.workspace :as ws]
            [dvergr.room.store.datahike :as store]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.rooms.ephemeral :as ephemeral]
            [dvergr.rooms.world :as world]
            [dvergr.substrate.geschichte :as workspace]
            [yggdrasil.adapters.geschichte :as gy]
            [dvergr.test-support :as support]
            [geschichte.repo :as repo]))

(def address [:project :count])
(def path "agents/counter.clj")
(def sid "room-repo-counter")
(def counter
  "{:revision :v1 :initial 0 :observe (fn [n e] (+ n (:value e)))
    :answer (fn [n _] n)}")
(defn- commit! [rc source]
  (repo/write! rc path (.getBytes ^String source "UTF-8"))
  (repo/stage-all! rc)
  (repo/commit! rc {:message "Change resident"})
  (:geschichte.commit/id (repo/head-commit rc)))

(defn- exercise [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        _ (dh/create-database cfg) db (dh/connect cfg)]
    (try
      (let [w (ctx/world)
            r (d/make-room {:id :project :ctx w :store (store/make db)})
            rc (support/register-repository! w sid {path counter})
            allowed (atom #{})
            scope (random-uuid)
            journal (pd/journal r scope (fn [a ref] (and (= a address) (contains? @allowed ref))))
            controller #(p/controller {:speaker :user :rooms {:project r} :addresses #{address}
                                       :journals {address journal}})
            ref (:program (ws/describe r sid (:geschichte.commit/id (repo/head-commit rc)) path))]
        (try
          (swap! allowed conj ref)
          (f r rc allowed journal controller ref)
          (finally (d/close-room! r) (dh/release rc))))
      (finally (dh/release db)))))

(deftest restore-and-rollback
  (exercise
   (fn [r rc approved journal controller v1]
     (let [first-c (controller)
           first-ticket (p/install! first-c address {:program v1})
           second-c (controller)
           next-commit (commit! rc "{:revision :v2 :initial 10 :observe (fn [s e] (+ s (:value e)))
                                       :answer (fn [s _] s)}")
           v2 (:program (ws/describe r sid next-commit path))]
       (is (= :accepted (p/tell! first-c address :one 2)))
       (is (= :accepted (p/tell! first-c address :two 5)))
       (p/close! first-c)
       (is (thrown? Exception (p/install! second-c address {:program v1})))
       (swap! approved disj v1)
       (is (thrown? Exception (p/restore! second-c address)))
       (swap! approved conj v1)
       (repo/write! rc path (.getBytes "uncommitted" "UTF-8"))
       (let [fresh (p/restore! second-c address)]
         (is (not= (:generation fresh) (:generation first-ticket)))
         (is (= 7 (p/ask! second-c address :total)))
         (is (= :duplicate (p/tell! second-c address :one 2)))
         (is (thrown? Exception (p/tell! second-c address :one 3)))
         (is (thrown? Exception (p/replace! second-c fresh {:program v2})))
         (swap! approved conj v2)
         (let [t2 (p/replace! second-c fresh {:program v2})]
           (is (= 17 (p/ask! second-c address :total)))
           (is (thrown? Exception (p/stop! second-c fresh)))
           (let [back (p/replace! second-c t2 {:program v1})]
             (is (= 7 (p/ask! second-c address :total)))
             (is (= 2 (:position (j/snapshot journal r address))))
             (let [db @(get-in r [:store :conn])
                   change (dh/entity db [:resident.change/generation (:generation back)])]
               (is (= (:generation t2) (:resident.change/previous change)))
               (is (= (:commit v1) (:resident.change/commit change)))
               (is (= #{[(:generation first-ticket)]}
                      (dh/q '[:find ?g :where [?e :resident.event/generation ?g]] db))))
             (is (p/stop! second-c back))
             (is (thrown? Exception (p/restore! second-c address)))
             (is (false? (:active? (j/snapshot journal r address)))))))
       (p/close! second-c)))))

(deftest fail-closed
  (exercise
   (fn [r rc approved journal controller v1]
     (let [c (controller) ticket (p/install! c address {:program v1})
           bad (assoc v1 :sha256 "incorrect")
           disallowed (:program (ws/describe r sid (commit! rc "(slurp \"missing\")") path))]
       (is (thrown? Exception (ws/describe r sid (:commit v1) "../counter.clj")))
       (swap! approved into [bad disallowed])
       (is (thrown-with-msg? Exception #"digest-mismatch" (p/replace! c ticket {:program bad})))
       (is (thrown-with-msg? Exception #"not allowed|resolve symbol" (p/replace! c ticket {:program disallowed})))
       (is (thrown? Exception (p/replace! c ticket {:revision :local})))
       (is (thrown? Exception (p/install! c address :dvergr.participant/restore)))
       (is (= :accepted (p/tell! c address :one 3)))
       (is (= 3 (p/ask! c address :total)))
       (is (= 1 (:position (j/snapshot journal r address))))
       (p/close! c)))))

(deftest stale-writers-and-incomplete-history
  (exercise
   (fn [r _ _ journal controller v1]
     (let [c (controller) t (p/install! c address {:program v1})
           old (j/snapshot journal r address)
           event {:id :one :from :user :value 4}]
       (is (= :accepted (p/tell! c address :one 4)))
        ;; Neither a stale replacement nor a second writer at position zero
        ;; may silently drop the accepted event.
       (is (thrown? Exception (j/transition! journal r address old (random-uuid) v1)))
       (is (thrown? Exception (j/append! journal r address (:generation t) 0 event)))
       (let [new-ticket (p/replace! c t {:program v1})]
         (is (not= (:generation t) (:generation new-ticket)))
         (is (thrown? Exception (j/append! journal r address (:generation t) 1 event)))
         (is (= [event] (:events (j/snapshot journal r address))))
         (p/close! c)
         (let [conn (get-in r [:store :conn])
               eid (dh/q '[:find ?e . :where [?e :resident.event/position 1]] @conn)]
           (dh/transact conn [[:db.fn/retractEntity eid]])
           (is (thrown-with-msg? Exception #"incomplete" (p/restore! (controller) address)))
           (is (nil? (get @(:participants r) :count)))))))))

(deftest journal-encoding-ignores-caller-printer-settings
  (exercise
   (fn [r _ _ journal controller v1]
     (let [c (controller)
           ticket (p/install! c address {:program v1})
           event {:id :one :from :user :value 4}]
       (try
         (binding [*print-meta* true *print-length* 1 *print-level* 1 *print-readably* false]
           (j/append! journal r address (:generation ticket) 0 (with-meta event {:private r})))
         (let [[stored] (:events (j/snapshot journal r address))]
           (is (= event stored))
           (is (nil? (meta stored))))
         (finally (p/close! c)))
       (let [fresh (controller)]
         (try
           (p/restore! fresh address)
           (is (= 4 (p/ask! fresh address :total)))
           (is (= :duplicate (p/tell! fresh address :one 4)))
           (finally (p/close! fresh))))))))

(deftest approved-programs-use-the-admitted-workspace
  (let [cfg (assoc workspace/repository-options :store {:backend :memory :id (random-uuid)})
        _ (dh/create-database cfg)
        conn (dh/connect cfg)]
    (try
      (repo/init! conn {:name sid})
      (commit! conn "{}")
      (ephemeral/with-room! :project {sid [(gy/create conn {:system-name sid}) :repo]}
        (fn [room]
          (let [ws (workspace/workspace-by-id! (:ctx room) sid)
                commit (workspace/with-canonical! ws #(commit! (:conn %) counter))
                ref (:program (ws/describe room sid commit path))
                pin (str "refs/dvergr-residents/" commit)
                child (d/fork-room room {:isolation :ctx :clone-participants? false})
                access (:access (world/host (:ctx room)))
                lost? (atom false)]
            ;; Observe even a transient denial during a journal commit. A concurrent
            ;; particle can actually read or write its fork at that exact point.
            (add-watch access ::grants
                       (fn [_ _ _ grants]
                         (when-not (= #{:read :write} (get grants sid))
                           (reset! lost? true))))
            (try
              (is (= counter (:source (ws/describe child sid commit path))))
              (is (thrown? Exception (ws/load-policy! child ref)))
              (is (thrown? Exception (ws/load-policy! room (assoc ref :sha256 "changed"))))
              (is (nil? (get (repo/refs conn) pin)))
              (let [journal (pd/journal room (random-uuid) #(and (= address %1) (= ref %2)))
                    controller #(p/controller {:speaker :user :rooms {:project room} :addresses #{address}
                                               :journals {address journal}})
                    first-c (controller)]
                (try
                  (p/install! first-c address {:program ref})
                  (is (= :accepted (p/tell! first-c address :one 7)))
                  (finally (p/close! first-c)))
                (let [second-c (controller)]
                  (try
                    (p/restore! second-c address)
                    (is (= 7 (p/ask! second-c address :total)))
                    (is (= :duplicate (p/tell! second-c address :one 7)))
                    (finally (p/close! second-c)))))
              (is (= commit (get (repo/refs conn) pin)))
              (is (nil? (workspace/read-workspace!
                         (workspace/workspace-by-id! (:ctx child) sid) #(get (repo/refs %) pin))))
              (is (not @lost?) "journal commits cannot revoke fixed workspace grants")
              (finally
                (remove-watch access ::grants)
                (d/discard child))))))
      (finally (dh/release conn) (dh/delete-database cfg)))))
