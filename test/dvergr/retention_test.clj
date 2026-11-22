(ns dvergr.retention-test
  "Process-global tables are bounded by live work, not by history (spec-v2
   §11, architecture audit §7): what a finished Room, Run, search or job put
   there leaves with it."
  (:require [clojure.test :refer [deftest is]]
            [datahike.api]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.search :as search]
            [dvergr.agent.workflow :as workflow]
            [dvergr.agent.world :as world]
            [dvergr.discourse :as d]
            [dvergr.discourse.commands :as commands]
            [dvergr.ops :as ops]
            [dvergr.principal :as principal]
            [dvergr.resource :as resource]
            [dvergr.retention-support :as rs]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.room-scope :as room-scope]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.ns.data :as data-ns]
            [dvergr.substrate.datahike :as sdh]
            [dvergr.substrate.store-ids :as store-ids]
            [dvergr.system.db :as sdb]
            [dvergr.test-support :as ts]
            [org.replikativ.spindel.v2.core :as v2])
  (:import [java.lang.ref WeakReference]))

(defn- closed-room-with-a-finished-run
  "Open a Run world on a fresh room, discard it, close the room. Only weak
   references and the room's id leave this fn."
  []
  (let [room (d/make-room {:id (keyword (str "retention-" (random-uuid)))
                           :ctx (rctx/world) :store (memory/make)})
        w (world/open! room (random-uuid) :discard)]
    (is (identical? room (resource/ledger-room (:id room))) "a Run world's record room funds it")
    (is (= :discarded (:status (world/settle! w :completed))))
    (is (nil? (d/close-room! room)))
    {:id (:id room)
     :room (WeakReference. room)
     :world (WeakReference. (:ctx room))}))

(deftest a-closed-room-leaves-the-resource-ledger
  ;; resource/ledger-rooms kept every record Room a Run world opened on: a
  ;; closed room's world, bus log and stores stayed reachable, and with
  ;; them every weak-keyed table entry of that world
  (let [{:keys [id room world]} (closed-room-with-a-finished-run)]
    (is (nil? (resource/ledger-room id)) "resource/ledger-rooms still holds the closed room")
    (is (rs/collected? world)
        (str "the closed room's world is retained; tables holding it: "
             (some-> (.get ^WeakReference world) rs/world-retainers)
             ", tables holding its room: " (some-> (.get ^WeakReference room) rs/room-retainers)))))

;; ---------------------------------------------------------------------------
;; Searches

(defn- echo-candidates [{:keys [models]}]
  (let [ids (mapv #(keyword "workflow" (str "echo-" %)) (range (max 1 (count models))))]
    {:team (reduce #(roster/make-agent %1 {:id %2 :prompt "Echo" :tools #{} :program {:kind :echo}})
                   (roster/make-roster {:id :retention/search}) ids)
     :ids ids}))

(defn- search-tables []
  {:merged-worlds @@#'search/merged-worlds
   :search-locks @@#'search/search-locks
   :search-members @@#'search/search-members
   :search-reservations @@#'run/search-reservations})

(deftest a-finished-search-leaves-the-search-tables
  ;; agent.search kept every merged world, a lock and the member set of
  ;; every search id, and agent.run every member's reservation, for the life
  ;; of the process
  (let [room (d/make-room {:id (keyword (str "retention-search-" (random-uuid)))
                           :ctx (rctx/world) :store (memory/make)})]
    (try
      (with-redefs [workflow/candidates echo-candidates]
        (let [weights (atom [-2.0 -0.1 -1.0])
              outcome (search/search! room {:task "tidy the notes" :attempts 3 :models ["m"]
                                            :weigh (fn [_] (let [w (first @weights)] (swap! weights subvec 1) w))})
              worlds (set (map :world (:search/members outcome)))
              run-ids (set (map :run/id (:search/members outcome)))
              {:keys [merged-worlds search-locks search-members search-reservations]} (search-tables)]
          (is (some? (:search/selected outcome)) "one member merged")
          (is (empty? (filter worlds merged-worlds)) "agent.search/merged-worlds keeps a merged world")
          (is (not (contains? search-locks (:search/id outcome))) "agent.search/search-locks keeps the search's lock")
          (is (not (contains? search-members (:search/id outcome))) "agent.search/search-members keeps the finished search")
          (is (empty? (filter run-ids (keys search-reservations))) "agent.run/search-reservations keeps the members")))
      (finally (ts/close-registered-rooms!)))))

(defn- with-search-lock [id f]
  ((requiring-resolve 'dvergr.agent.search/call-with-search-lock) id f))

(deftest a-search-lock-is-shared-while-held-and-leaves-with-its-last-holder
  (let [id (random-uuid)
        inside (promise)
        release (promise)
        first-holder (future (with-search-lock id (fn [] (deliver inside true) @release :first)))
        _ (deref inside 5000 nil)
        second-holder (future (with-search-lock id (fn [] :second)))]
    (Thread/sleep 100)
    (is (= 2 (get-in (:search-locks (search-tables)) [id :holders])) "a waiter shares the held lock")
    (is (not (realized? second-holder)) "selection of one search is serialized")
    (deliver release true)
    (is (= [:first :second] [(deref first-holder 5000 nil) (deref second-holder 5000 nil)]))
    (is (not (contains? (:search-locks (search-tables)) id)))))

;; ---------------------------------------------------------------------------
;; Wallet locks and benchmark plans

(deftest wallet-locks-do-not-grow-with-wallets
  ;; resource/wallet-locks made a monitor for every wallet ever charged
  (let [wallet (random-uuid)
        lock (#'resource/wallet-lock wallet)]
    (dotimes [_ 1000] (#'resource/wallet-lock (random-uuid)))
    (is (identical? lock (#'resource/wallet-lock wallet)) "one wallet, one lock")
    (is (= 256 (count @#'resource/wallet-locks)) "resource/wallet-locks grows with the wallets charged")))

(deftest benchmark-plans-are-kept-for-the-latest-jobs
  ;; ops/job-experiments and job-cells kept every benchmark job's plan
  (let [cap @#'ops/job-plan-cap
        ids (repeatedly (+ cap 10) random-uuid)]
    (doseq [id ids] (#'ops/remember-job-plan! id {:experiment id :cells 1}))
    (is (= cap (count (:plans @@#'ops/job-plans))) "ops/job-plans grows with the jobs started")
    (is (= cap (count (:order @@#'ops/job-plans))))
    (is (nil? (#'ops/job-plan (first ids))) "the oldest plan left")
    (is (= {:experiment (last ids) :cells 1} (#'ops/job-plan (last ids))) "the latest stays")))

;; ---------------------------------------------------------------------------
;; Settings of a room

(deftest a-rooms-mode-and-model-overrides-leave-with-it
  ;; discourse.commands kept /plan and /model settings of every room ever
  ;; touched
  (let [room (d/make-room {:id (keyword (str "retention-mode-" (random-uuid)))
                           :ctx (rctx/world) :store (memory/make)})
        other [(keyword (str "retention-other-" (random-uuid))) :agent]]
    (try
      (is (:handled? (commands/execute! "/plan" {:principal principal/local-principal :room room})))
      (is (= :plan (commands/room-mode (:id room))))
      (swap! commands/model-overrides assoc [(:id room) :agent] "m" other "m")
      (is (nil? (d/close-room! room)))
      (is (not (contains? @commands/room-modes (:id room))) "discourse.commands/room-modes keeps the closed room")
      (is (not (contains? @commands/model-overrides [(:id room) :agent]))
          "discourse.commands/model-overrides keeps the closed room")
      (is (= "m" (get @commands/model-overrides other)) "another room's override stays")
      (finally (swap! commands/model-overrides dissoc other)))))

;; ---------------------------------------------------------------------------
;; Store ids

(deftest a-forgotten-store-id-leaves-the-durable-set
  (let [dir (java.nio.file.Files/createTempDirectory "retention-store-ids-" (make-array java.nio.file.attribute.FileAttribute 0))
        path (str (.resolve dir "store"))
        durable #(count (filter (fn [[f _]] (= (str (store-ids/id-file path)) f)) @@#'store-ids/durable))]
    (try
      (is (uuid? (store-ids/store-id path (fn [_] (random-uuid)))))
      (is (= 1 (durable)))
      (store-ids/forget! path)
      (is (zero? (durable)) "substrate.store-ids/durable keeps a deleted store's id file")
      (finally
        (doseq [f (reverse (file-seq (.toFile dir)))] (.delete ^java.io.File f))))))

;; ---------------------------------------------------------------------------
;; foerster sessions

(defn- dropped-foerster-interpreter
  "An interpreter with foerster's sandbox installed, dropped without its
   release (a lost interpreter): a weak reference to its env."
  []
  (let [root (rctx/world)
        interpreter (sandbox/create-interpreter)]
    (try
      (data-ns/install-foerster! interpreter root)
      (is (some? (.get ^java.util.Map @#'data-ns/foerster-sessions (:env interpreter))))
      (WeakReference. (:env interpreter))
      (finally (v2/release-world! root)))))

(deftest a-dropped-interpreters-foerster-session-is-collected
  ;; foerster-sessions is weakly keyed by the interpreter's env: its value
  ;; (foerster's namespaces, the job set) must not reach the env, or the
  ;; entry would never clear
  (let [env (dropped-foerster-interpreter)]
    (is (rs/collected? env) "sandbox.ns.data/foerster-sessions keeps a dropped interpreter")))

;; ---------------------------------------------------------------------------
;; Datahike connections

(def ^:dynamic *bound* nil)

(defn- connected-while-bound
  "Connect a fresh store while `*bound*` holds an object, as host work of a
   Run does with its world: a weak reference to that object, and the conn."
  []
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :read}
        held (Object.)]
    (datahike.api/create-database cfg)
    [(WeakReference. held) (binding [*bound* held] (sdh/connect cfg))]))

(deftest a-connection-keeps-no-binding-of-who-opened-it
  ;; a Datahike connection's writer is a `go` loop: it kept the bindings of
  ;; the code that connected first (a Run's world, through spindel's op
  ;; control) for as long as the connection was open
  (let [[held conn] (connected-while-bound)]
    (try
      (is (rs/collected? held) "a Datahike connection's writer keeps the bindings it was opened under")
      (finally (datahike.api/release conn)))))

;; ---------------------------------------------------------------------------
;; A room's runtime owner

(defn- spawned-in-the-room [room n]
  (vec (for [_ (range n)]
         (let [h (room-scope/spawn! (:ctx room) @(:runtime room) #(v2/task (Object.)))]
           (is (true? (v2/await-joined h 5000 false)))
           (WeakReference. h)))))

(deftest a-rooms-owner-keeps-no-task-it-spawned
  ;; the owner's join subscription of each spawn kept its reply, and through
  ;; it the spawned task's handle (a Run's, with its world), until spindel
  ;; pruned the withdrawn subscriptions (every 16)
  (let [room (d/make-room {:id (keyword (str "retention-owner-" (random-uuid)))
                           :ctx (rctx/world) :store (memory/make)})]
    (try
      (let [refs (spawned-in-the-room room 8)]
        (is (every? rs/collected? refs) "the room's runtime owner keeps the handles of tasks it spawned"))
      (finally (d/close-room! room)))))

(deftest a-system-db-write-keeps-no-binding-of-its-caller
  ;; a Datahike writer keeps the binding frame of the last transaction made
  ;; through it until the next one: the process-wide system DB kept the last
  ;; Run that wrote a fork row (its world and room) after its room closed
  (let [held (let [held (Object.)]
               (binding [*bound* held] (sdb/write-fork-row! (random-uuid) {:status :cleaned}))
               (WeakReference. held))]
    (is (rs/collected? held) "the system DB's writer keeps the bindings of its last write")))
