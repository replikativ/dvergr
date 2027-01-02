(ns dvergr.rooms.scheduler-test
  "Per-room reactive scheduler: the cron entity↔spec adapters, a deterministic
   fire-due! check, and the full reactive path (clock tick → scheduler task →
   task posted into the room), all in the room's own world."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.chat.schema :as cschema]
            [dvergr.scheduler.schema :as sched-schema]
            [dvergr.scheduler.occurrence :as occurrence]
            [dvergr.resource :as resource]
            [dvergr.agent.run :as run]
            [dvergr.test-world :as tw]
            [kontor.governance :as governance]
            [dvergr.scheduler.cron :as cron]
            [dvergr.rooms.scheduler :as rsched]
            [dvergr.discourse :as d]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as store-dh]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.clock :as clock]
            [org.replikativ.spindel.core :as spindel]))

;; =============================================================================
;; cron entity ↔ spec adapters (pure)
;; =============================================================================

(deftest spec->attrs-and-back
  (let [from (java.util.Date. 0)]
    (testing ":interval"
      (let [a (cron/spec->attrs {:interval-ms 300000} from)]
        (is (= :interval (:schedule/kind a)))
        (is (= 300000 (:schedule/interval-ms a)))
        (is (= (java.util.Date. 300000) (:schedule/next-fire a)) "next-fire = from + interval")))
    (testing ":recurring decomposes time-of-day / weekday"
      (let [a (cron/spec->attrs {:every :week :on :monday :at "09:30"} from)]
        (is (= :recurring (:schedule/kind a)))
        (is (= :week (:schedule/every a)))
        (is (= 570 (:schedule/time-of-day a)) "9*60+30")
        (is (= :monday (:schedule/weekday a)))
        (is (= {:every :week :on :monday :at "09:30"} (cron/entity->spec a)) "roundtrips")))))

(deftest compute-next-fire-advances-and-retires
  (let [t0 (java.util.Date. 0)]
    (testing ":interval advances from `from`"
      (let [e {:schedule/kind :interval :schedule/interval-ms 60000}]
        (is (= (java.util.Date. 60000) (cron/compute-next-fire e t0)))))
    (testing ":once retires after it has fired (last-run set ⇒ nil)"
      (let [e {:schedule/kind :once :schedule/next-fire t0 :schedule/last-run t0}]
        (is (nil? (cron/compute-next-fire e t0)))))))

;; =============================================================================
;; firing (datahike-backed room store)
;; =============================================================================

(defn- datahike-room
  "A room in a world of its own, backed by a fresh in-memory datahike store
   carrying the chat + schedule schema and a seeded room row. Returns [room
   conn cfg]."
  [slug]
  (let [cfg  {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        _    (dh/create-database cfg)
        conn (dh/connect cfg)]
    (dh/transact conn cschema/full-schema)
    (dh/transact conn sched-schema/schema)
    (dh/transact conn [(merge (cschema/create-chat-entity
                               {:id (random-uuid) :title slug})
                              {:room/slug slug :room/type :internal})])
    [(d/make-room {:id (keyword slug) :slug slug :ctx (rctx/world) :store (store-dh/make conn)})
     conn cfg]))

(defn- close! [room conn cfg]
  (is (nil? (d/close-room! room)))
  (dh/release conn)
  (dh/delete-database cfg))

(defn- add-schedule! [conn m]
  (dh/transact conn [(merge {:schedule/id (random-uuid)
                             :schedule/active? true}
                            m)]))

(defn- the-schedule [conn]
  (dh/q '[:find (pull ?s [*]) . :where [?s :schedule/id _]] @conn))

(defn- contents [room] (set (map :content (d/messages room {:limit 50}))))

(defn- eventually [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (pred) true
                   (< (System/currentTimeMillis) deadline) (do (Thread/sleep 10) (recur))
                   :else false))))

(deftest forked-schedule-definitions-are-inert-before-any-io
  (doseq [marker [{:forked-from :parent} {:forked-from nil} {:run-world? true}]]
    (let [room {:id (keyword (str (random-uuid))) :meta (atom marker)}]
      (with-redefs-fn {#'store/room-connection (fn [_] (throw (AssertionError. "Fork scheduler read its store")))}
        #(do (is (nil? (rsched/fire-due! room (java.util.Date.))))
             (is (nil? (rsched/start-room-scheduler! room)))
             (is (not (contains? @@#'rsched/room-schedulers (:id room)))))))))

(deftest marked-room-retains-due-prompt-and-code-rows-unchanged
  (let [[room conn cfg] (datahike-room "sched-inert")]
    (try
      (rsched/stop-room-scheduler! (:id room))
      (swap! (:meta room) assoc :forked-from :parent)
      (doseq [task [{:schedule/task "MUST NOT POST"} {:schedule/code "(throw (Exception.))"}]]
        (add-schedule! conn (merge {:schedule/agent-id :var :schedule/kind :interval
                                    :schedule/interval-ms 60000 :schedule/next-fire (java.util.Date. 0)} task)))
      (let [before @conn]
        (rsched/fire-due! room (java.util.Date.))
        (is (= before @conn))
        (is (empty? (d/messages room {:limit 50}))))
      (finally (close! room conn cfg)))))

(deftest nested-room-is-not-necessarily-a-fork
  (is (clock/wall-clock-room? {:parent-id :parent :meta (atom {})})))

(deftest actual-forks-register-without-wall-clock-handles
  ;; `:none` forks (`:ctx` forks are port step 5's)
  (let [[room conn cfg] (datahike-room "sched-fork-registration")]
    (try
      (let [fork (d/fork-room room {:isolation :none :clone-participants? false})]
        (try
          (is (contains? @(:meta fork) :forked-from))
          (is (not (:run-world? @(:meta fork))) "registration happens before the Run-world tag")
          (is (not (contains? @@#'rsched/room-schedulers (:id fork))))
          (is (nil? (rsched/start-room-scheduler! fork)))
          (finally (d/discard fork))))
      (finally (close! room conn cfg)))))

(deftest fire-due!-posts-task-and-advances-row
  (let [[room conn cfg] (datahike-room "sched-fire")]
    (try
      (add-schedule! conn {:schedule/agent-id :var :schedule/task "PING"
                           :schedule/kind :interval :schedule/interval-ms 600000
                           :schedule/next-fire (java.util.Date. 0)})  ; already due
      (rsched/fire-due! room (java.util.Date.))
      (is (eventually #(contains? (contents room) "PING") 1000) "scheduled task posted into the room")
      (let [row (the-schedule conn)]
        (is (some? (:schedule/last-run row)) "last-run stamped")
        (is (> (.getTime ^java.util.Date (:schedule/next-fire row)) 0)
            "next-fire advanced off the epoch"))
      (finally (close! room conn cfg)))))

(deftest not-yet-due-does-not-fire
  (let [[room conn cfg] (datahike-room "sched-future")]
    (try
      (add-schedule! conn {:schedule/agent-id :var :schedule/task "LATER"
                           :schedule/kind :interval :schedule/interval-ms 600000
                           :schedule/next-fire (java.util.Date. (+ (System/currentTimeMillis) 3600000))})
      ;; fire-due! is synchronous: what it fires is posted when it returns
      (rsched/fire-due! room (java.util.Date.))
      (is (not (contains? (contents room) "LATER")) "a not-yet-due schedule does not fire")
      (finally (close! room conn cfg)))))

(deftest clock-tick-fires-due-schedule
  (testing "the reactive path: make-room starts the room's scheduler and clock in
            its world; a tick of the room's clock fires the due schedule"
    (let [[room conn cfg] (datahike-room "sched-tick")]
      (try
        (is (contains? @@#'rsched/room-schedulers (:id room)) "registration started the scheduler")
        (add-schedule! conn {:schedule/agent-id :var :schedule/task "TICKED"
                             :schedule/kind :interval :schedule/interval-ms 600000
                             :schedule/next-fire (java.util.Date. 0)})
        ;; advance the room's clock an hour ⇒ the scheduler task fires
        (rsched/tick! (:id room) (java.util.Date. (+ (System/currentTimeMillis) 3600000)))
        (is (eventually #(contains? (contents room) "TICKED") 2000)
            "clock tick fired the due schedule into the room")
        (is (eventually #(some? (:schedule/last-run (the-schedule conn))) 2000)
            "and advanced its row")
        (finally (close! room conn cfg))))))

(deftest the-scheduler-and-its-clock-end-with-the-room
  (let [[room conn cfg] (datahike-room "sched-close")
        {:keys [task clock]} (get @@#'rsched/room-schedulers (:id room))]
    (is (some? task))
    (close! room conn cfg)
    (is (spindel/complete? (:ctx room)) "the room's world joined its scheduler and ticker")
    (is (true? (spindel/await-joined task 0 false)))
    (is (true? (spindel/await-joined (:ticker clock) 0 false)))
    (is (not (contains? @@#'rsched/room-schedulers (:id room))))))

(deftest a-code-schedule-is-a-task-of-the-scheduler-with-one-deadline
  ;; S3/K5: the evaluation is host work of a child task of the scheduler,
  ;; raced against the schedule's deadline inside it; on timeout it is
  ;; cancelled (interrupted) and the outcome says so
  (let [[room conn cfg] (datahike-room "sched-code-deadline")
        exited (promise)]
    (try
      (with-redefs [rsched/code-task-ms 200
                    rsched/code-outcome (fn [_ _ _]
                                          (try (Thread/sleep 60000) "late"
                                               (finally (deliver exited true))))]
        (add-schedule! conn {:schedule/agent-id :var :schedule/code "(+ 1 2)"
                             :schedule/description "slow"
                             :schedule/kind :interval :schedule/interval-ms 600000
                             :schedule/next-fire (java.util.Date. 0)})
        (rsched/tick! (:id room) (java.util.Date. (+ (System/currentTimeMillis) 3600000)))
        (is (eventually #(contains? (contents room) "⏱ slow FAILED: timed out") 5000))
        (is (true? (deref exited 5000 false)) "the timed-out evaluation was interrupted"))
      (finally (close! room conn cfg)))))

(deftest a-running-code-schedule-ends-with-the-room
  (let [[room conn cfg] (datahike-room "sched-code-close")
        started (promise) exited (promise)]
    (with-redefs [rsched/code-outcome (fn [_ _ _]
                                        (deliver started true)
                                        (try (Thread/sleep 60000) "late"
                                             (finally (deliver exited true))))]
      (add-schedule! conn {:schedule/agent-id :var :schedule/code "(+ 1 2)"
                           :schedule/kind :interval :schedule/interval-ms 600000
                           :schedule/next-fire (java.util.Date. 0)})
      (rsched/tick! (:id room) (java.util.Date. (+ (System/currentTimeMillis) 3600000)))
      (is (true? (deref started 5000 false)))
      (close! room conn cfg)
      (is (true? (deref exited 0 false)) "the room's close joined the evaluation (L8)")
      (is (spindel/complete? (:ctx room))))))

(deftest identical-ticks-replay-the-same-durable-invocation-after-reopen
  (let [[room conn cfg] (datahike-room "sched-tick-replay")
        due (java.util.Date. 4102444800000)
        at (java.util.Date. 4102444860000)
        row {:schedule/agent-id :var :schedule/task "ONCE"
             :schedule/kind :interval :schedule/interval-ms 600000
             :schedule/next-fire due}
        old (get @@#'rsched/room-schedulers (:id room))
        transact dh/transact
        attempted (promise)]
    (try
      (add-schedule! conn row)
      (with-redefs [dh/transact (fn [c tx & more]
                                  (if (and (identical? conn c) (:schedule/last-run (first tx)))
                                    (do (deliver attempted true)
                                        (throw (ex-info "lost schedule advance" {})))
                                    (apply transact c tx more)))]
        (rsched/tick! (:id room) at)
        (is (true? (deref attempted 5000 ::timeout)))
        (is (nil? (d/close-room! room))))
      (is (true? (spindel/await-joined (:ticker (:clock old)) 5000 false)))
      (is (true? (spindel/await-joined (:task old) 5000 false)))
      (dh/release conn)
      (let [reopened-conn (dh/connect cfg)
            reopened (d/make-room {:id (:id room) :ctx (rctx/world) :store (store-dh/make reopened-conn)})
            advanced (promise)
            future-tick (java.util.Date. 4102444920000)]
        (try
          (with-redefs [dh/transact (fn [c tx & more]
                                      (let [result (apply transact c tx more)]
                                        (when (and (identical? reopened-conn c) (:schedule/last-run (first tx)))
                                          (deliver advanced true))
                                        result))]
            (rsched/tick! (:id reopened) at)
            (rsched/tick! (:id reopened) at)
            (rsched/tick! (:id reopened) future-tick)
            (is (true? (deref advanced 5000 ::timeout)))
            (is (nil? (d/close-room! reopened))))
          (is (= ["ONCE"] (mapv :content (d/messages reopened {:limit 10}))))
          (finally (dh/release reopened-conn))))
      (finally
        (d/close-room! room)
        (dh/delete-database cfg)))))

(deftest room-tick-reader-owns-the-host-handler-through-join
  (let [room (d/make-room {:id :room-tick-reader :ctx (rctx/world)})
        spawn #(d/spawn-in! room %)
        c (clock/start! (:ctx room) spawn)
        at (java.util.Date. 4102444860000)
        entered (promise)
        exited (promise)
        reader (clock/consume! c spawn
                               (fn [tick]
                                 (when (= at tick)
                                   (deliver entered true)
                                   (try (deref (promise) 5000 nil)
                                        (finally (deliver exited true))))))]
    (try
      (clock/set-now! c at)
      (is (true? (deref entered 5000 false)))
      (is (nil? (d/close-room! room)))
      (is (realized? exited))
      (is (true? (spindel/await-joined reader 0 false)))
      (is (true? (spindel/await-joined (:ticker c) 0 false)))
      (finally (d/close-room! room)))))

(deftest manual-ticks-report-a-full-clock-and-can-resume
  (let [w (rctx/world)
        c (clock/start! w #(spindel/with-world w (%)))
        at (clock/minute-now)]
    (try
      (spindel/cancel-task! (:ticker c))
      (is (true? (spindel/await-joined (:ticker c) 5000 false)))
      (dotimes [_ 32] (clock/set-now! c at))
      (is (= :full (try (clock/set-now! c at)
                        (catch clojure.lang.ExceptionInfo e (:status (ex-data e))))))
      (is (= at (first (spindel/value (:start c) 3000 nil))))
      (is (= at (clock/set-now! c at)))
      (finally (spindel/release-world! w)))))

(deftest only-one-child-claims-and-publication-recovers
  (let [[room conn cfg] (datahike-room "sched-handoff")
        at (java.util.Date. 4102444800000)
        later (java.util.Date. 4102444860000)]
    (try
      (add-schedule! conn {:schedule/agent-id :var :schedule/code "42"
                           :schedule/kind :interval :schedule/interval-ms 60000
                           :schedule/next-fire at})
      (let [[candidate] (rsched/fire-due! room at)
            _ (is (= candidate (the-schedule conn)))
            start (promise)
            claims (mapv (fn [_] (future @start (occurrence/claim! conn (:id room) candidate at))) (range 2))
            _ (deliver start true)
            winners (keep deref claims)
            receipt (first winners)
            [next-slot] (rsched/fire-due! room later)]
        (is (= 1 (count winners)))
        (is (= at (:schedule.fire/intended receipt)))
        (is (= later (:schedule/next-fire next-slot)))
        (is (nil? (occurrence/claim! conn (:id room) next-slot later)) "uncertain work blocks overlap")
        (is (nil? (occurrence/save-result! conn (assoc receipt :schedule.fire/claim (random-uuid)) "wrong")))
        (is (some? (occurrence/save-result! conn receipt "answer")))
        ;; Drop the acknowledgement after the durable post, then retry.
        (with-redefs [occurrence/published! (fn [& _] (throw (ex-info "lost ack" {})))]
          (rsched/fire-due! room at))
        (is (= 1 (count (occurrence/outstanding @conn :ready))))
        (is (= ["answer"] (mapv :content (d/messages room {:limit 10}))))
        (rsched/fire-due! room at)
        (is (empty? (occurrence/outstanding @conn :ready)))
        (is (nil? (occurrence/save-result! conn receipt "late")))
        (is (= ["answer"] (mapv :content (d/messages room {:limit 10}))))
        (is (some? (occurrence/claim! conn (:id room) next-slot later))))
      (finally (close! room conn cfg)))))

(deftest cancel-and-edit-invalidate-selected-code
  (let [[room conn cfg] (datahike-room "sched-replace")
        at (java.util.Date. 4102444800000)
        id (random-uuid)]
    (try
      (add-schedule! conn {:schedule/id id :schedule/agent-id :var :schedule/code "old"
                           :schedule/kind :once :schedule/next-fire at})
      (let [[old] (rsched/fire-due! room at)]
        (dh/transact conn [{:schedule/id id :schedule/code "new"}])
        (is (nil? (occurrence/claim! conn (:id room) old at))))
      (let [[selected] (rsched/fire-due! room at)]
        (dh/transact conn [{:schedule/id id :schedule/active? false}])
        (is (nil? (occurrence/claim! conn (:id room) selected at)))
        (is (empty? (occurrence/outstanding @conn :claimed)))
        (is (nil? (:schedule/last-run (the-schedule conn)))))
      (finally (close! room conn cfg)))))

(deftest scheduled-work-shares-a-host-allowance
  (let [[room conn cfg] (datahike-room "sched-meter")
        at (java.util.Date. 4102444800000)
        code {:schedule/agent-id :var :schedule/code "42"
              :schedule/kind :once :schedule/next-fire at}
        unit resource/schedule-admissions
        remaining #(get (resource/balance room) unit 0M)
        fund! #(resource/mint! room {:id (random-uuid) :resources {unit 1M}})]
    (try
      (resource/install-connection! conn (:id room)
                                    (dh/q '[:find ?id . :where [?c :chat/id ?id]] @conn))
      (resource/install-unit! room {:symbol unit :precision 0})
      (add-schedule! conn code)
      (let [[s] (rsched/fire-due! room at)]
        (is (thrown? Exception (occurrence/claim! conn (:id room) s at)))
        (is (= s (the-schedule conn)))
        (is (empty? (occurrence/outstanding @conn :claimed)))
        (fund!)
        (let [won (occurrence/claim! conn (:id room) s at)]
          (is (some? won))
          (is (zero? (remaining)))
          (is (nil? (occurrence/claim! conn (:id room) s at)))
          (occurrence/save-result! conn won "ok")))
      ;; A freshly created timer and another agent share the exhausted grant.
      (add-schedule! conn (-> code (dissoc :schedule/code)
                              (assoc :schedule/agent-id :mira :schedule/task "next")))
      (rsched/fire-due! room at)
      (is (= #{"ok"} (contents room)))
      (fund!)
      (with-redefs [d/post! (fn [& _] (throw (ex-info "post interrupted" {})))]
        (rsched/fire-due! room at))
      (is (zero? (remaining)))
      (is (= #{"ok"} (contents room)))
      (rsched/fire-due! room at)
      (is (= #{"ok" "next"} (contents room)))
      (is (zero? (remaining)))
      (finally
        (governance/ungovern! conn)
        (close! room conn cfg)))))

(deftest reopen-holds-unknown-work-and-retries-only-the-saved-result
  (let [[room conn cfg] (datahike-room "sched-recovery")
        at (java.util.Date. 4102444800000)
        later (java.util.Date. 4102444860000)
        calls (atom 0)]
    (try
      (add-schedule! conn {:schedule/agent-id :var :schedule/code "42"
                           :schedule/kind :interval :schedule/interval-ms 60000
                           :schedule/next-fire at})
      (let [s (first (rsched/fire-due! room at))]
        (is (some? (occurrence/claim! conn (:id room) s at))))
      (is (nil? (d/close-room! room)))
      (dh/release conn)
      (let [c (dh/connect cfg)
            r (d/make-room {:id (:id room) :ctx (rctx/world) :store (store-dh/make c)})]
        (try
          (let [[claim] (occurrence/outstanding @c :claimed)
                [candidate] (rsched/fire-due! r later)]
            (is (= at (:schedule.fire/intended claim)))
            (with-redefs [rsched/code-outcome (fn [& _] (swap! calls inc) "wrong")]
              (spindel/with-world (:ctx r)
                (spindel/value (#'rsched/code-task! r candidate later))))
            (is (zero? @calls))
            (is (some? (occurrence/save-result! c claim "reconciled")))
            (rsched/fire-due! r at)
            (is (= #{"reconciled"} (contents r))))
          (finally (d/close-room! r) (dh/release c))))
      (finally
        (d/close-room! room)
        (dh/delete-database cfg)))))

(deftest hosted-code-is-one-durable-run-and-only-its-result-can-retry
  (let [at (java.util.Date. 4102444800000)
        closed (atom nil)]
    (tw/with-room!
      {}
      (fn [room]
        (let [conn (get-in room [:store :conn])
              calls (atom 0)
              unit resource/schedule-admissions]
          (reset! closed room)
          (dh/transact conn sched-schema/schema)
          (resource/install-unit! room {:symbol unit :precision 0})
          (resource/mint! room {:id (random-uuid) :resources {unit 1M}})
          (add-schedule! conn {:schedule/agent-id :agent :schedule/code "42"
                               :schedule/kind :once :schedule/next-fire at})
          (let [[s] (rsched/fire-due! room at)
                start #(spindel/value (spindel/with-world (:ctx room) (#'rsched/code-task! room s at))
                                      10000 ::timeout)]
            (with-redefs [rsched/code-outcome (fn [& _] (swap! calls inc) "done")
                          rsched/publish! (fn [& _] (throw (ex-info "delivery interrupted" {})))]
              (is (not= ::timeout (start)))
              (is (not= ::timeout (start))))
            (let [[receipt] (occurrence/outstanding @conn :ready)]
              (is (= 1 @calls))
              (is (= :completed (:run/status (run/run room (:schedule.fire/claim receipt)))))
              (is (empty? (run/active-runs (:id room))))
              (is (zero? (get (resource/balance room) unit 0M)))
              (is (empty? (rsched/fire-due! room at)))
              (is (empty? (occurrence/outstanding @conn :ready)))
              (is (= 1 (count (occurrence/outstanding @conn :published))))
              (is (contains? (contents room) "done")))))))
    (with-redefs [store/room-connection (fn [_] (throw (AssertionError. "read after unload")))]
      (is (nil? (rsched/fire-due! @closed at))))))
