(ns dvergr.scheduler.core-test
  "Tests for the room-scoped schedule CRUD (RF5). Schedules live in the room's
   own datahike store; firing is covered by dvergr.rooms.scheduler-test."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as dh]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.ns.agent :as agent-ns]
            [dvergr.chat.schema :as cschema]
            [dvergr.scheduler.schema :as sched-schema]
            [dvergr.scheduler.core :as scheduler]
            [dvergr.scheduler.cron :as cron]
            [dvergr.discourse :as d]
            [dvergr.room.store.datahike :as store-dh]
            [dvergr.tools :as tools]
            [dvergr.runtime.ctx :as ctx]
            [sci.core :as sci]))

(def ^:dynamic *room* nil)
(defn- with-schedule-room [slug schema f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (dh/create-database cfg)
    (try
      (let [conn (dh/connect cfg)]
        (try
          (dh/transact conn cschema/full-schema)
          (dh/transact conn schema)
          (dh/transact conn [(merge (cschema/create-chat-entity {:id (random-uuid) :title slug})
                                    {:room/slug slug :room/type :internal})])
          (let [room (d/make-room {:id (keyword slug) :slug slug :ctx (ctx/world)
                                   :store (store-dh/make conn)})]
            (try (f room)
                 (finally (is (nil? (d/close-room! room))))))
          (finally (dh/release conn))))
      (finally (dh/delete-database cfg)))))

(use-fixtures :each
  (fn [f]
    (with-schedule-room "sched-core" sched-schema/schema
      (fn [room] (binding [*room* room] (f))))))

(deftest create-and-list
  (testing "create returns a uuid, list shows the active schedule"
    (let [id (scheduler/create-schedule! *room*
                                         {:agent-id :test-agent :task "Do something"
                                          :interval-ms 60000 :description "Test schedule"})]
      (is (uuid? id))
      (let [schedules (scheduler/list-schedules *room*)]
        (is (= 1 (count schedules)))
        (let [s (first schedules)]
          (is (= :test-agent (:agent-id s)))
          (is (= "Do something" (:task s)))
          (is (= :interval (:kind s)))
          (is (= 60000 (:interval-ms s)))
          (is (= "Test schedule" (:description s)))
          (is (some? (:next-fire s)) "next-fire materialized on create"))))))

(deftest recurring-decomposed
  (testing "a cron schedule stores decomposed transparent attrs"
    (scheduler/create-schedule! *room*
                                {:agent-id :a :task "daily" :schedule {:every :day :at "09:00"}})
    (let [s (first (scheduler/list-schedules *room*))]
      (is (= :recurring (:kind s)))
      (is (= :day (:every s)))
      (is (= "09:00" (:at s))))))

(deftest hourly-seconds-survive-the-store
  (let [id (scheduler/create-schedule! *room*
                                       {:agent-id :a :task "hourly"
                                        :schedule {:every :hour :at "00:15:30" :tz "UTC"}})
        conn (get-in *room* [:store :conn])
        e (dh/pull @conn '[*] [:schedule/id id])
        fired (java.util.Date/from (java.time.Instant/parse "2026-10-10T12:15:30Z"))]
    (is (= "00:15:30" (:at (first (scheduler/list-schedules *room*)))))
    (is (= (java.time.Instant/parse "2026-10-10T13:15:30Z")
           (.toInstant (cron/compute-next-fire (assoc e :schedule/last-run fired) fired)))
        "the stored rule fires at :15:30, not :15:00")
    (testing "re-created under the same id without seconds, it loses them"
      (scheduler/create-schedule! *room* {:id id :agent-id :a :task "hourly"
                                          :schedule {:every :hour :at "00:15" :tz "UTC"}})
      (let [e (dh/pull @conn '[*] [:schedule/id id])]
        (is (nil? (:schedule/second e)))
        (is (= "00:15" (:at (first (scheduler/list-schedules *room*)))))))))

(deftest a-room-without-the-seconds-attribute-installs-it
  (with-schedule-room "sched-legacy" (vec (remove #(= :schedule/second (:db/ident %)) sched-schema/schema))
    (fn [room]
      (let [id (scheduler/create-schedule! room {:agent-id :a :task "t"
                                                 :schedule {:every :hour :at "00:15:30"}})]
        (is (= 30 (:schedule/second (dh/pull @(get-in room [:store :conn])
                                             '[:schedule/second] [:schedule/id id]))))))))

(deftest cancel-deactivates
  (testing "cancel flips active? false → drops from the active list"
    (let [id (scheduler/create-schedule! *room*
                                         {:agent-id :a :task "x" :interval-ms 60000})]
      (is (= 1 (count (scheduler/list-schedules *room*))))
      (is (= :cancelled (scheduler/cancel-schedule! *room* id)))
      (is (= 0 (count (scheduler/list-schedules *room*)))))))

(deftest cancel-nonexistent
  (is (nil? (scheduler/cancel-schedule! *room* (random-uuid)))))

(deftest list-all-fans-out
  (testing "list-all-schedules aggregates across rooms, tagged with :room"
    (scheduler/create-schedule! *room* {:agent-id :a :task "t1" :interval-ms 60000})
    (let [all (scheduler/list-all-schedules)]
      (is (some #(= "sched-core" (:room %)) all)))))

(deftest validation
  (testing "invalid interval / non-keyword agent / missing task throw"
    (is (thrown? AssertionError
                 (scheduler/create-schedule! *room* {:agent-id :t :task "bad" :interval-ms -1})))
    (is (thrown? AssertionError
                 (scheduler/create-schedule! *room* {:agent-id "nope" :task "bad" :interval-ms 60000})))
    (is (thrown? AssertionError
                 (scheduler/create-schedule! *room* {:agent-id :t :task nil :interval-ms 60000})))))

(deftest tools-registered
  (testing "schedule_* tools are registered"
    (require 'dvergr.scheduler.tools :reload)
    (is (some? (tools/get-tool "schedule_create")))
    (is (some? (tools/get-tool "schedule_list")))
    (is (some? (tools/get-tool "schedule_cancel")))))

(deftest the-sandbox-prompts-scheduler-calls-run
  (testing "every `(dvergr.scheduler/…)` call the sandbox system prompt shows
            creates a schedule in the room as written"
    (let [forms (->> (re-seq #"`(\(dvergr\.scheduler/[^`]+)`" sandbox/sandbox-prompt-pointer)
                     (map second)
                     ;; the CODE-task example names the agent as `<you>`
                     (map #(str/replace % "<you>" ":agent")))]
      (is (= #{"every" "at" "create"}
             (set (map #(second (re-find #"^\(dvergr\.scheduler/(\S+)" %)) forms))))
      (with-redefs [scheduler/current-room (constantly *room*)]
        (let [ctx (doto (sci/init {}) (agent-ns/add-scheduler-ns!))]
          (doseq [form forms]
            (is (uuid? (sci/eval-string* ctx form)) form))
          (is (= (count forms) (count (scheduler/list-schedules *room*))))
          (testing "a one-shot `at` needs a date: a bare time is refused"
            (is (thrown? Exception
                         (sci/eval-string*
                          ctx "(dvergr.scheduler/at \"09:00\" :agent \"task\")")))))))))

(deftest replacing-code-with-a-prompt-removes-the-body
  (let [id (scheduler/create-schedule! *room* {:agent-id :a :code "42" :interval-ms 60000})]
    (scheduler/create-schedule! *room* {:id id :agent-id :b :task "check" :interval-ms 60000})
    (is (= [{:agent-id :b :task "check" :code nil}]
           (mapv #(select-keys % [:agent-id :task :code]) (scheduler/list-schedules *room*))))))

(deftest activity-keeps-unsettled-work-after-cancellation
  (let [conn (get-in *room* [:store :conn])
        id (scheduler/create-schedule! *room* {:agent-id :ada :code "(private)" :interval-ms 60000})
        fire (random-uuid)
        at (java.util.Date.)]
    (dh/transact conn sched-schema/occurrence-schema)
    (dh/transact conn [{:schedule.fire/id fire :schedule.fire/schedule id
                        :schedule.fire/state :claimed :schedule.fire/intended at
                        :schedule.fire/claim (random-uuid) :schedule.fire/agent :ada}])
    (let [before @conn
          {:keys [plans outstanding]} (scheduler/activity *room*)]
      (is (= before @conn))
      (is (= [id] (mapv :id plans)))
      (is (not (contains? (first plans) :code)))
      (is (= [{:id fire :schedule id :state :claimed :agent-id :ada
               :definition nil :intended at}] outstanding)))
    (let [basis @conn]
      (scheduler/cancel-schedule! *room* id)
      (is (= [id] (mapv :id (:plans (scheduler/activity-at basis))))))
    (dh/transact conn [{:schedule.fire/id fire :schedule.fire/state :ready :schedule.fire/result "private"}])
    (let [{:keys [plans outstanding]} (scheduler/activity *room*)]
      (is (empty? plans))
      (is (= [:ready] (mapv :state outstanding)))
      (is (not (str/includes? (pr-str outstanding) "private"))))
    (dh/transact conn [{:schedule.fire/id fire :schedule.fire/state :published}])
    (is (= {:plans [] :outstanding []} (scheduler/activity *room*)))))
