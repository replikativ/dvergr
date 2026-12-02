(ns dvergr.agent.checkpoint-sweep-test
  "The checkpoint pin sweep and expiry (port step 7, C4, design §4.4): a pin
   is deleted only when its control Room has an inventory, read from one
   database value, that does not hold its checkpoint and its producer was
   not live. Each test forces the sweep across one moment: a record's
   publication, a terminal retraction, a claim, an expiry; and a Room whose
   inventory cannot be read keeps its pins. Daemon Rooms with production
   stores; Runs, records and pins are made at the store and pin level."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.model.providers :as providers]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.host :as host]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [dvergr.system.forks :as forks]
            [dvergr.system.rooms :as rooms]
            [org.replikativ.spindel.core :as spindel]
            [yggdrasil.protocols :as yp]
            [dvergr.agent.wait-support :refer [await!]]))

(def ^:dynamic *daemon* nil)

(defn- git! [dir & args]
  (let [r (apply shell/sh "git" "-C" dir "-c" "user.email=t@t" "-c" "user.name=sweep-test" args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "git " (str/join " " args) ": " (:err r)) r)))
    (str/trim (:out r))))

(defn- seed-repo! [dir]
  (.mkdirs (io/file dir))
  (git! dir "init" "-q" "-b" "main")
  (spit (io/file dir "README.md") "# sweep test\n")
  (git! dir "add" ".")
  (git! dir "commit" "-qm" "seed")
  dir)

(use-fixtures :once
  (fn [f]
    (let [prev-home (paths/home)
          base (str (System/getProperty "java.io.tmpdir") "/dvergr-checkpoint-sweep-" (random-uuid))
          seed (seed-repo! (str base "/seed"))]
      (paths/set-home! (str base "/home"))
      (sdb/reset-conn!)
      (with-redefs [gs/sandbox-repo (constantly seed)
                    providers/ensure-initialized! (constantly nil)]
        (let [dmn (daemon/start! {:agents {}})]
          (try
            (binding [*daemon* dmn] (f))
            (finally
              (try (daemon/stop! dmn) (catch Exception _))
              (sdb/reset-conn!)
              (paths/set-home! prev-home))))))))

(defn- room!
  "A new daemon Room, its KB's durable handle and a base: the KB's commit."
  [slug]
  (let [room (ops/resolve-room *daemon* (:id (ops/invoke *daemon* principal/local-principal :room/create
                                                         {:title slug :slug slug})))
        rid (:room/id (sdb/room-by-slug slug))
        kb (rooms/kb-system-name (:system/scope (:system (first (sdb/systems-for-room-of-type rid :kb)))))
        hk (first (forks/room-system slug kb))]
    (dh/transact (:conn hk) [{:db/ident :sweep/marker :db/valueType :db.type/string
                              :db/cardinality :db.cardinality/one}])
    {:room room :kb kb :hk hk :base {:snapshot (str (dh/commit-id @(:conn hk)))}}))

(defn- st [{:keys [room]}] (:store room))
(defn- rid [{:keys [room]}] (room-store/conversation-id room))

(defn- row! [{:keys [room] :as r} & [{:keys [live?]}]]
  (let [id (random-uuid)
        now (java.util.Date.)]
    (if live?
      (let [trigger (d/message :test :_runs "sweep" nil {:role :user})]
        (d/post! room trigger)
        (run/start! room :worker trigger nil {:id id :kind :agent-task
                                              :provenance {:run/program-kind :llm :run/chat-id (random-uuid)}}))
      (room-store/-store-run! (st r) (rid r)
                              {:run/id id :run/kind :agent-task :run/room (:id room) :run/actor :worker
                               :run/trigger (random-uuid) :run/status :running :run/created-at now
                               :run/started-at now :run/updated-at now :run/program-kind :llm
                               :run/chat-id (random-uuid)}))
    id))

(defn- stopped! [r id & [ended-at]]
  (let [now (or ended-at (java.util.Date.))]
    (room-store/-store-run! (st r) (rid r) (assoc (room-store/-load-run (st r) (rid r) id)
                                                  :run/status :failed :run/ended-at now :run/updated-at now))))

(defn- record
  "A record of Run `id`'s gap after `step`, its KB base pinned: `[record prepared]`."
  [{:keys [room hk base kb]} id step]
  (let [prepared (capture/prepare [{:message/id (random-uuid) :message/role :user
                                    :message/content (str "step " step) :message/created-at (java.util.Date.)}])
        rec (checkpoint/make-record {:run id :control-room (:id room) :step step :agent {:agent/id :worker}
                                     :task "sweep" :conversation (capture/manifest prepared) :bases {kb base}})]
    (checkpoint/pin! hk base (checkpoint/pin-name rec))
    [rec prepared]))

(defn- write! [r id expected [rec prepared]]
  (room-store/-record-run-checkpoint! (st r) (rid r) id (:checkpoint/id expected) rec prepared)
  rec)

(defn- pinned? [{:keys [hk]} rec]
  (contains? (set (yp/branches hk)) (keyword (checkpoint/pin-name rec))))

(defn- held [r id] (checkpoint/run-record (room-store/-load-run (st r) (rid r) id)))

(defn- record-tx? [args]
  (let [tx (second args)]
    (and (sequential? tx) (sequential? (first tx)) (= :db.fn/call (ffirst tx))
         (identical? datahike-store/record-run-checkpoint-tx (second (first tx))))))

(defn- claim!
  "Admit a successor of stopped Run `pred` holding `rec`: its id."
  [{:keys [room] :as r} pred rec]
  (let [id (random-uuid) now (java.util.Date.)]
    (room-store/-admit-resumed-run! (st r) (rid r)
                                    {:run/id id :run/kind :agent-task :run/room (:id room) :run/actor :worker
                                     :run/trigger (random-uuid) :run/status :running :run/created-at now
                                     :run/started-at now :run/updated-at now :run/caused-by #{pred}
                                     :run/resumes pred}
                                    pred (:checkpoint/id rec))
    id))

(defn- after-inventory
  "Run `f` once `room`'s inventory has been read by the sweep."
  [{:keys [room]} f body]
  (let [inventory checkpoint/room-inventory]
    (with-redefs [checkpoint/room-inventory (fn [room-id]
                                              (let [inv (inventory room-id)]
                                                (when (= room-id (:id room)) (f))
                                                inv))]
      (body))))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest across-publication-a-live-producers-pins-are-kept
  (let [r (room! "sweep-publication")
        p (row! r {:live? true})
        r1 (record r p 0)
        orphan (record r p 1)
        transact dh/transact
        gate (promise)
        held-at-writer (promise)]
    (try
      (testing "its record held at the writer while the sweep runs"
        (let [w (with-redefs [dh/transact (fn [& args]
                                            (when (record-tx? args)
                                              (deliver held-at-writer true)
                                              (await! gate 60000 "the test's release of the held write"))
                                            (apply transact args))]
                  (let [w (future (write! r p nil r1))]
                    (is (true? (deref held-at-writer 30000 false)))
                    (is (empty? (:deleted (checkpoint/sweep-pins!))))
                    (is (pinned? r (first r1)) "kept: its producer is live")
                    (deliver gate true)
                    w))]
          (is (= (first r1) (deref w 30000 ::timeout)) "the record commits after the sweep")
          (is (pinned? r (first r1)) "and its pins remain")))
      (testing "a pin whose record was refused: kept while its producer is live, deleted once it stopped"
        (is (= ::datahike-store/checkpoint-refused (error-type #(write! r p nil orphan))))
        (checkpoint/sweep-pins!)
        (is (pinned? r (first orphan)))
        (run/finish! p :failed)
        (is (= [(checkpoint/pin-name (first orphan))] (mapv :pin (:deleted (checkpoint/sweep-pins!)))))
        (is (not (pinned? r (first orphan))))
        (is (pinned? r (first r1)) "the held record's pins stay"))
      (finally (deliver gate true)))))

(deftest across-terminal-retraction
  (let [r (room! "sweep-terminal")]
    (testing "the :completed write before the inventory read: its pins go"
      (let [l (row! r {:live? true})
            rec (write! r l nil (record r l 0))]
        (run/finish! l :completed)
        (is (nil? (held r l)) "the completed write released it")
        (is (= [(checkpoint/pin-name rec)] (mapv :pin (:deleted (checkpoint/sweep-pins!)))))
        (is (not (pinned? r rec)))))
    (testing "the :completed write after the inventory read: kept now, gone at the next sweep"
      (let [l (row! r {:live? true})
            rec (write! r l nil (record r l 0))]
        (after-inventory r #(run/finish! l :completed)
                         #(is (empty? (:deleted (checkpoint/sweep-pins!)))))
        (is (nil? (held r l)))
        (is (pinned? r rec))
        (checkpoint/sweep-pins!)
        (is (not (pinned? r rec)))))))

(deftest across-transfer-a-claim-is-never-missed-on-both-rows
  (let [r (room! "sweep-transfer")]
    (doseq [[label order] [["the claim before the inventory read" :before]
                           ["the claim after the inventory read" :after]]]
      (testing label
        (let [t (row! r)
              rec (write! r t nil (record r t 0))
              _ (stopped! r t)
              s (atom nil)]
          (case order
            :before (do (reset! s (claim! r t rec)) (checkpoint/sweep-pins!))
            :after (after-inventory r #(reset! s (claim! r t rec)) #(checkpoint/sweep-pins!)))
          (is (= rec (held r @s)) "the successor holds it")
          (is (pinned? r rec) "and its pins are kept"))))))

(defn- release-tx-run
  "The Run of a release transaction `d/transact` is given, or nil."
  [args]
  (let [tx (second args)]
    (when (and (sequential? tx) (sequential? (first tx)) (= :db.fn/call (ffirst tx))
               (identical? datahike-store/release-run-checkpoint-tx (second (first tx))))
      (nth (first tx) 3))))

(defn- with-sweep-hooks
  "Run `body` with the sweep's reads of `r`'s inventory numbered (1 is the
   expiry's, 2 the deletion's): `(get-in steps [:after n])` runs right after
   read n, `(get-in steps [:before n])` right before it.
   Each release transaction's outcome is recorded in `releases` by its Run:
   `:committed` or the refusal's type."
  [{:keys [room]} releases steps body]
  (let [inventory checkpoint/room-inventory
        transact dh/transact
        n (atom 0)]
    (with-redefs [checkpoint/room-inventory (fn [room-id]
                                              (if (= room-id (:id room))
                                                (let [k (swap! n inc)
                                                      _ (when-let [f (get-in steps [:before k])] (f))
                                                      inv (inventory room-id)]
                                                  (when-let [f (get-in steps [:after k])] (f))
                                                  inv)
                                                (inventory room-id)))
                  dh/transact (fn [& args]
                                (if-let [run-id (release-tx-run args)]
                                  (try (let [report (apply transact args)]
                                         (swap! releases assoc run-id :committed)
                                         report)
                                       (catch Throwable t
                                         (swap! releases assoc run-id
                                                (or (some (fn [e] (let [k (:type (ex-data e))]
                                                                    (when (and (keyword? k) (= "dvergr.room.store.datahike" (namespace k)))
                                                                      k)))
                                                          (take-while some? (iterate ex-cause t)))
                                                    :failed))
                                         (throw t)))
                                  (apply transact args)))]
      (body))))

(deftest expiry-releases-then-sweeps-in-one-pass-and-races-a-resume
  (let [r (room! "sweep-expiry")
        old (java.util.Date. (- (System/currentTimeMillis) (* 10 24 3600 1000)))
        stopped-holder! (fn [] (let [t (row! r) rec (write! r t nil (record r t 0))]
                                 (stopped! r t old)
                                 [t rec]))]
    (testing "an expired checkpoint: released and its pins deleted in one pass"
      (let [[t rec] (stopped-holder!)
            {:keys [released deleted]} (checkpoint/sweep-pins! {:release-before (java.util.Date.)})]
        (is (some #{(:checkpoint/id rec)} released))
        (is (some #{(checkpoint/pin-name rec)} (map :pin deleted)))
        (is (nil? (held r t)))
        (is (not (pinned? r rec)))))
    (testing "not yet expired: kept"
      (let [[t rec] (stopped-holder!)
            {:keys [released]} (checkpoint/sweep-pins! {:release-before old})]
        (is (not-any? #{(:checkpoint/id rec)} released))
        (is (= rec (held r t)))
        (is (pinned? r rec))))
    (testing (str "through the sweep: its expiry reads the holder as eligible, a resume's claim moves "
                  "the checkpoint, the stale release is refused, and the inventory then protects the "
                  "successor's pins")
      (let [[t rec] (stopped-holder!)
            s (atom nil)
            releases (atom {})]
        (with-sweep-hooks r releases
          {:after {1 #(reset! s (claim! r t rec))}}
          #(let [{:keys [released]} (checkpoint/sweep-pins! {:release-before (java.util.Date.)})]
             (is (not-any? #{(:checkpoint/id rec)} released))))
        (is (= ::datahike-store/checkpoint-refused (get @releases t)) "the stale release was submitted and refused")
        (is (= rec (held r @s)) "the successor holds it")
        (is (pinned? r rec) "and its pins are kept")))
    (testing (str "through the sweep, the other order: the release commits, then the claim, before the "
                  "inventory, is refused, and the pins go")
      (let [[t rec] (stopped-holder!)
            claim (atom nil)
            releases (atom {})]
        (with-sweep-hooks r releases
          {:before {2 #(reset! claim (error-type (fn [] (claim! r t rec))))}}
          #(let [{:keys [released deleted]} (checkpoint/sweep-pins! {:release-before (java.util.Date.)})]
             (is (some #{(:checkpoint/id rec)} released))
             (is (some #{(checkpoint/pin-name rec)} (map :pin deleted)))))
        (is (= :committed (get @releases t)))
        (is (= ::datahike-store/checkpoint-refused @claim) "the claim after the release is refused")
        (is (nil? (held r t)))
        (is (not (pinned? r rec)))))))

(deftest a-room-whose-inventory-fails-keeps-its-pins
  (let [a (room! "sweep-failed-inventory")
        b (room! "sweep-good-inventory")
        orphan (fn [r] (first (record r (random-uuid) 0)))
        ra (orphan a)
        rb (orphan b)
        lookup rreg/lookup
        failing (reify room-store/PRunCheckpointStore
                  (-checkpoint-inventory [_ _] (throw (ex-info "the store failed" {}))))]
    (with-redefs [rreg/lookup (fn [id] (let [room (lookup id)]
                                         (if (= id (:id (:room a))) (assoc room :store failing) room)))]
      (let [{:keys [deleted inventories]} (checkpoint/sweep-pins!)]
        (is (not (contains? inventories (:id (:room a)))) "no inventory for the failing Room")
        (is (not-any? #{(checkpoint/pin-name ra)} (map :pin deleted)))
        (is (some #{(checkpoint/pin-name rb)} (map :pin deleted)) "the other Rooms are swept")))
    (is (pinned? a ra))
    (is (not (pinned? b rb)))
    (testing "once its inventory reads, its orphan goes"
      (checkpoint/sweep-pins!)
      (is (not (pinned? a ra))))))

(deftest the-collection-sweeps-first-and-the-retention-expires
  (let [r (room! "sweep-gc")
        old (java.util.Date. (- (System/currentTimeMillis) (* 10 24 3600 1000)))
        t (row! r)
        rec (write! r t nil (record r t 0))
        _ (stopped! r t old)
        orphan (first (record r (random-uuid) 0))
        prev (rooms/storage-gc-enabled?)]
    (try
      (rooms/enable-storage-gc! true)
      (let [report (rooms/gc-stores! {:release-before (java.util.Date.)})]
        (is (some #{(:checkpoint/id rec)} (get-in report [:checkpoint-pins :released])))
        (is (every? (set (map :pin (get-in report [:checkpoint-pins :deleted])))
                    [(checkpoint/pin-name rec) (checkpoint/pin-name orphan)])))
      (is (nil? (held r t)))
      (is (not (pinned? r rec)))
      (is (not (pinned? r orphan)))
      (finally (rooms/enable-storage-gc! prev)))))

(defn- in-body
  "Run `f` inside a body in `r`'s Room world: `:ran`, or the type of what it
   threw."
  [{:keys [room]} f]
  (binding [spindel/*world* (:ctx room)]
    (await! (future (spindel/value (binding [spindel/*world* (:ctx room)]
                                     (spindel/task (try (f) :ran
                                                        (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
                                   30000 ::timeout))
            60000 "the body")))

(deftest checkpoint-host-operations-refuse-inside-a-body-and-change-nothing
  (let [r (room! "sweep-in-body")
        old (java.util.Date. (- (System/currentTimeMillis) (* 10 24 3600 1000)))
        t (row! r)
        rec (write! r t nil (record r t 0))
        _ (stopped! r t old)
        orphan (first (record r (random-uuid) 0))
        fresh (str checkpoint/pin-prefix (name (:id (:room r))) "." (random-uuid) "." (random-uuid))
        refused? #(= ::host/requires-host (in-body r %))]
    (try
      (testing "the sweep, with an expiry due and an orphan pin"
        (is (refused? #(checkpoint/sweep-pins! {:release-before (java.util.Date.)})))
        (is (= rec (held r t)) "nothing released")
        (is (pinned? r orphan) "nothing deleted"))
      (testing "pins"
        (is (refused? #(checkpoint/pin! (:hk r) (:base r) fresh)))
        (is (not (contains? (set (yp/branches (:hk r))) (keyword fresh))) "no pin made")
        (is (refused? #(checkpoint/unpin! (:hk r) (:base r) (checkpoint/pin-name orphan))))
        (is (pinned? r orphan) "no pin deleted")
        (is (refused? #(checkpoint/pin-bases! {:slug "sweep-in-body"} rec)))
        (is (refused? #(checkpoint/unpin-bases! {:slug "sweep-in-body"} rec)))
        (is (pinned? r rec)))
      (testing "the reads and writes a resume and a gap make"
        (is (refused? #(checkpoint/room-inventory (:id (:room r)))))
        (is (refused? #(checkpoint/preflight! (:room r) (:room r) rec)))
        (is (refused? #(checkpoint/exact-bases (:ctx (:room r)) (constantly nil))))
        (is (refused? #(checkpoint/write! {:control-room (:room r) :run-id t})))
        (is (= rec (held r t)) "no record written"))
      (finally
        (checkpoint/unpin! (:hk r) (:base r) (checkpoint/pin-name orphan))))))
