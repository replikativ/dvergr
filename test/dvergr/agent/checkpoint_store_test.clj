(ns dvergr.agent.checkpoint-store-test
  "The Run checkpoint store (port step 7, D10 option B) on the Datahike Room
   store: the claim that moves a checkpoint onto a resumed Run, its release,
   the stopping writes that retract it, and the loader's producer contract.
   Storage-boundary fixtures only: no Run executes."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as discourse]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as native-store]))

(defn- with-store [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :keep-history? false :schema-flexibility :write}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (schema/ensure-full-schema! conn)
      (let [s (native-store/make conn)
            room (discourse/make-room {:id (keyword (str "checkpoint-" (random-uuid))) :ctx (rctx/world) :store s})]
        (try (f {:room room :conn conn :store s})
             (finally
               (discourse/close-room! room)
               (d/release conn)
               (d/delete-database cfg)))))))

(defn- message [content]
  {:message/id (random-uuid) :message/role :user :message/content content
   :message/created-at (java.util.Date.) :message/compacted? false})

(defn- row
  "A durable Run row of `room`, as admission writes it."
  [room & {:as extra}]
  (let [now (java.util.Date.)]
    (merge {:run/id (random-uuid) :run/kind :agent-task :run/room (:id room)
            :run/actor :worker :run/trigger (random-uuid) :run/status :running
            :run/created-at now :run/started-at now :run/updated-at now}
           extra)))

(defn- running! [{:keys [room store]} & extra]
  (let [run (apply row room extra)]
    (store/-store-run! store (:id room) run)
    run))

(defn- stop! [{:keys [room store]} run status]
  (store/-store-run! store (:id room)
                     (cond-> (assoc run :run/status status :run/updated-at (java.util.Date.))
                       (store/terminal-run-statuses status) (assoc :run/ended-at (java.util.Date.)))))

(defn- row-of [{:keys [room store]} run-id] (store/-load-run store (:id room) run-id))

(defn- held-id [fixture run-id]
  (:checkpoint/id (checkpoint/run-record (row-of fixture run-id))))

(defn- record!
  "Record a checkpoint of step `step` on running `run`; returns the record."
  [{:keys [room store] :as fixture} run step]
  (let [prepared (capture/prepare [(message (str "step " step " of " (:run/id run)))])
        record (checkpoint/make-record {:run (:run/id run) :control-room (:run/room run) :step step
                                        :agent {:agent/id :worker} :task "fixture"
                                        :conversation (capture/manifest prepared) :bases {}})]
    (store/-record-run-checkpoint! store (:id room) (:run/id run) (held-id fixture (:run/id run))
                                   record prepared)
    record))

(defn- successor [room predecessor-id]
  (row room :run/caused-by #{predecessor-id} :run/resumes predecessor-id))

(defn- admit! [{:keys [room store]} run predecessor-id checkpoint-id]
  (store/-admit-resumed-run! store (:id room) run predecessor-id checkpoint-id))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (or (:type (ex-data e)) :refused))))

(defn- failed-holder!
  "A Run that recorded a checkpoint and then failed: `[run record]`."
  [fixture]
  (let [run (running! fixture)
        record (record! fixture run 0)]
    (stop! fixture run :failed)
    [run record]))

(deftest admit-resumed-moves-the-checkpoint-onto-the-successor
  (with-store
    (fn [fixture]
      (let [[t record] (failed-holder! fixture)
            ref (:run/conversation-ref (row-of fixture (:run/id t)))
            s (successor (:room fixture) (:run/id t))
            admitted (admit! fixture s (:run/id t) (:checkpoint/id record))]
        (is (= (:run/id s) (:run/id admitted)))
        (is (= :running (:run/status admitted)))
        (is (= (:run/id t) (:run/resumes admitted)))
        (is (= record (checkpoint/run-record admitted)) "the record is unchanged: producer T, its id")
        (is (= ref (:run/conversation-ref admitted)) "its conversation moved with it")
        (let [old (row-of fixture (:run/id t))]
          (is (= (:run/id s) (:run/resumed-by old)))
          (is (nil? (:run/checkpoint old)))
          (is (nil? (:run/conversation-ref old)))
          (is (= :failed (:run/status old)) "the old row's lifecycle is unchanged"))
        (is (= (:run/id t) (get-in (store/-load-run-checkpoint (:store fixture) (:id (:room fixture)) (:run/id s))
                                   [:record :checkpoint/run]))
            "the successor loads the predecessor's record")))))

(deftest admit-resumed-refuses-a-predecessor-that-cannot-be-claimed
  (with-store
    (fn [fixture]
      (let [check (fn [label t checkpoint-id]
                    (let [before (row-of fixture (:run/id t))
                          s (successor (:room fixture) (:run/id t))]
                      (is (some? (refusal #(admit! fixture s (:run/id t) checkpoint-id))) label)
                      (is (nil? (row-of fixture (:run/id s))) (str label ": no successor row"))
                      (is (= before (row-of fixture (:run/id t))) (str label ": the predecessor is unchanged"))))]
        (testing "running"
          (let [t (running! fixture) record (record! fixture t 0)]
            ;; a running cause is refused by the causal contract too
            (check "running" t (:checkpoint/id record))))
        (testing "waiting and completed: the stopping write released the checkpoint"
          (doseq [status [:waiting :completed]]
            (let [t (running! fixture) record (record! fixture t 0)]
              (stop! fixture t status)
              (check (name status) t (:checkpoint/id record)))))
        (testing "already resumed"
          (let [[t record] (failed-holder! fixture)]
            (admit! fixture (successor (:room fixture) (:run/id t)) (:run/id t) (:checkpoint/id record))
            (check "already resumed" t (:checkpoint/id record))))
        (testing "holds another id"
          (let [[t _] (failed-holder! fixture)]
            (check "another id" t (random-uuid))))
        (testing "the successor must name its predecessor"
          (let [[t record] (failed-holder! fixture)
                s (row (:room fixture) :run/caused-by #{(:run/id t)})]
            (is (some? (refusal #(admit! fixture s (:run/id t) (:checkpoint/id record)))))
            (is (nil? (row-of fixture (:run/id s))))))))))

;; ---------------------------------------------------------------------------
;; Two writes held at the writer, released in a forced order

(def ^:private ^:dynamic *tag* nil)

(defn- in-order
  "Run `writes` ({tag thunk}) on two threads whose `d/transact` calls are held
   until both arrived, then released in `order`, each after the previous one's
   transaction returned. Returns {tag {:value v} | {:error type}}."
  [writes order]
  (let [transact d/transact
        arrived (java.util.concurrent.CountDownLatch. (count writes))
        gates (into {} (map (fn [t] [t (promise)])) order)
        done (into {} (map (fn [t] [t (promise)])) order)]
    (with-redefs [d/transact (fn [& args]
                               (if-let [tag *tag*]
                                 (do (.countDown arrived)
                                     (deref (gates tag) 60000 nil)
                                     (try (apply transact args)
                                          (finally (deliver (done tag) true))))
                                 (apply transact args)))]
      (let [workers (into {} (map (fn [[tag f]]
                                    [tag (future (binding [*tag* tag]
                                                   (try {:value (f)}
                                                        (catch clojure.lang.ExceptionInfo e
                                                          {:error (or (:type (ex-data e)) :refused)})
                                                        (finally (deliver (done tag) true)))))]))
                          writes)]
        (try
          (is (.await arrived 30 java.util.concurrent.TimeUnit/SECONDS) "both writes reached the writer")
          (doseq [tag order]
            (deliver (gates tag) true)
            (deref (done tag) 30000 ::timeout))
          (into {} (map (fn [[tag w]] [tag (deref w 30000 {:error ::timeout})])) workers)
          (finally
            (doseq [[_ g] gates] (deliver g true))
            (doseq [[_ w] workers] (is (not= ::timeout (deref w 30000 ::timeout)) "the worker joined"))))))))

(deftest two-admissions-of-one-predecessor-commit-one-successor
  (doseq [order [[:a :b] [:b :a]]]
    (with-store
      (fn [fixture]
        (let [[t record] (failed-holder! fixture)
              sa (successor (:room fixture) (:run/id t))
              sb (successor (:room fixture) (:run/id t))
              result (in-order {:a #(admit! fixture sa (:run/id t) (:checkpoint/id record))
                                :b #(admit! fixture sb (:run/id t) (:checkpoint/id record))}
                               order)
              [winner loser] order
              ids {:a (:run/id sa) :b (:run/id sb)}]
          (is (contains? (result winner) :value) (pr-str order result))
          (is (contains? (result loser) :error) (pr-str order result))
          (is (some? (row-of fixture (ids winner))))
          (is (nil? (row-of fixture (ids loser))) "one successor row")
          (is (= (ids winner) (:run/resumed-by (row-of fixture (:run/id t)))))
          (is (= (:checkpoint/id record) (held-id fixture (ids winner))))
          (is (nil? (held-id fixture (:run/id t)))))))))

(deftest release-and-admission-of-one-checkpoint-one-wins
  (doseq [order [[:release :admit] [:admit :release]]]
    (with-store
      (fn [{:keys [room store] :as fixture}]
        (let [[t record] (failed-holder! fixture)
              s (successor room (:run/id t))
              result (in-order {:release #(store/-release-run-checkpoint! store (:id room) (:run/id t)
                                                                          (:checkpoint/id record))
                                :admit #(admit! fixture s (:run/id t) (:checkpoint/id record))}
                               order)
              [winner loser] order]
          (is (contains? (result winner) :value) (pr-str order result))
          (is (contains? (result loser) :error) (pr-str order result))
          (is (nil? (held-id fixture (:run/id t))))
          (case winner
            :release (do (is (nil? (row-of fixture (:run/id s))))
                         (is (nil? (:run/resumed-by (row-of fixture (:run/id t))))))
            :admit (do (is (= (:checkpoint/id record) (held-id fixture (:run/id s))))
                       (is (= (:run/id s) (:run/resumed-by (row-of fixture (:run/id t))))))))))))

(deftest release-retracts-a-stopped-holder's-checkpoint-only
  (with-store
    (fn [{:keys [room store] :as fixture}]
      (let [t (running! fixture)
            record (record! fixture t 0)]
        (is (some? (refusal #(store/-release-run-checkpoint! store (:id room) (:run/id t) (:checkpoint/id record))))
            "a running holder is not released")
        (stop! fixture t :cancelled)
        (is (some? (refusal #(store/-release-run-checkpoint! store (:id room) (:run/id t) (random-uuid))))
            "another id")
        (is (= (:checkpoint/id record) (held-id fixture (:run/id t))))
        (store/-release-run-checkpoint! store (:id room) (:run/id t) (:checkpoint/id record))
        (is (nil? (:run/checkpoint (row-of fixture (:run/id t)))))
        (is (nil? (:run/conversation-ref (row-of fixture (:run/id t)))))
        (is (nil? (store/-load-run-checkpoint store (:id room) (:run/id t))))))))

(deftest stopping-writes-release-and-resumed-by-is-set-once
  (with-store
    (fn [{:keys [room store] :as fixture}]
      (testing ":completed and :waiting retract the checkpoint in the same write"
        (doseq [status [:completed :waiting]]
          (let [t (running! fixture)]
            (record! fixture t 0)
            (stop! fixture t status)
            (let [stored (row-of fixture (:run/id t))]
              (is (= status (:run/status stored)))
              (is (nil? (:run/checkpoint stored)) (name status))
              (is (nil? (:run/conversation-ref stored)) (name status))))))
      (testing ":failed and :cancelled keep it"
        (doseq [status [:failed :cancelled]]
          (let [t (running! fixture)
                record (record! fixture t 0)]
            (stop! fixture t status)
            (is (= (:checkpoint/id record) (held-id fixture (:run/id t))) (name status)))))
      (testing "-store-run! cannot change :run/resumed-by"
        (let [[t record] (failed-holder! fixture)
              forged (assoc (row-of fixture (:run/id t)) :run/resumed-by (random-uuid)
                            :run/settlement-status :open)]
          (is (some? (refusal #(store/-store-run! store (:id room) forged))) "not set by a plain write")
          (is (nil? (:run/resumed-by (row-of fixture (:run/id t)))))
          (let [s (successor room (:run/id t))]
            (admit! fixture s (:run/id t) (:checkpoint/id record))
            (is (some? (refusal #(store/-store-run! store (:id room)
                                                    (assoc (row-of fixture (:run/id t)) :run/resumed-by (random-uuid))))))
            (store/-store-run! store (:id room) (-> (row-of fixture (:run/id t))
                                                    (dissoc :run/resumed-by)
                                                    (assoc :run/settlement-status :discarded)))
            (is (= (:run/id s) (:run/resumed-by (row-of fixture (:run/id t))))
                "a write that omits it keeps it")))))))

(deftest the-loader-checks-the-producer-through-the-resume-ancestry
  (with-store
    (fn [{:keys [room store conn] :as fixture}]
      (let [[a record] (failed-holder! fixture)
            loaded (fn [id] (store/-load-run-checkpoint store (:id room) id))]
        (testing "producer = holder"
          (is (= record (:record (loaded (:run/id a)))))
          (is (= [(str "step 0 of " (:run/id a))] (mapv :message/content (:messages (loaded (:run/id a)))))))
        (testing "an A -> B -> C transfer is accepted at C"
          (let [b (successor room (:run/id a))
                _ (admit! fixture b (:run/id a) (:checkpoint/id record))
                _ (stop! fixture (row-of fixture (:run/id b)) :failed)
                c (successor room (:run/id b))
                _ (admit! fixture c (:run/id b) (:checkpoint/id record))
                at-c (loaded (:run/id c))]
            (is (= record (:record at-c)))
            (is (= (:run/id a) (get-in at-c [:record :checkpoint/run])) "the producer never changes")
            (is (= [(str "step 0 of " (:run/id a))] (mapv :message/content (:messages at-c))))
            (is (nil? (loaded (:run/id a))))
            (is (nil? (loaded (:run/id b))))))
        (testing "a forged holder (the record copied onto an unrelated row by a raw transaction) is refused"
          (let [[p precord] (failed-holder! fixture)
                stored (row-of fixture (:run/id p))
                x (running! fixture)]
            (stop! fixture x :failed)
            (d/transact conn [{:db/id [:run/id (:run/id x)]
                               :run/checkpoint (:run/checkpoint stored)
                               :run/conversation-ref (:run/conversation-ref stored)}])
            (is (= ::checkpoint/invalid-checkpoint (refusal #(loaded (:run/id x)))))
            (testing "also with a forged :run/resumes link the predecessor never confirmed"
              (let [y (running! fixture)]
                (stop! fixture y :failed)
                (d/transact conn [{:db/id [:run/id (:run/id y)]
                                   :run/resumes (:run/id p)
                                   :run/checkpoint (:run/checkpoint stored)
                                   :run/conversation-ref (:run/conversation-ref stored)}])
                (is (= ::checkpoint/invalid-checkpoint (refusal #(loaded (:run/id y)))))))
            (is (= precord (:record (loaded (:run/id p)))) "the producer still loads its own")))))))
