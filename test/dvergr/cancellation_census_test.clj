(ns dvergr.cancellation-census-test
  "Census (spec-v2 §11, step 4): after a burst of cancelled turns and jobs —
   cancelled through their Run, by a cancel directive, by the agent leaving
   and by the room's close — nothing is live and every Run is terminal with
   the right status; `:cancelled` is read only after the work joined (R2).

   Turns use a SCI-free working context (the sandbox on Spindel is port step 6).
   A second burst cancels evaluations (port step 5d): their Runs run in
   `:ctx` fork rooms, and none of those worlds outlives the burst."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.room-context :as room-context]
            [dvergr.agent.run :as run]
            [dvergr.chat.context :as cc]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.jobs :as jobs]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(def ^:private wait-ms
  ;; every wait here is for something that happens: generous, so a loaded
  ;; machine (admitting a burst of Runs, forking their worlds) only slows it
  120000)

(def ^:private hold-ms
  ;; host work blocks until its cancellation interrupts it; this bound only
  ;; keeps a work item its cancellation missed from outliving the test run
  900000)

(defn- hold!
  "Block until interrupted (a cancellation) or `release` is delivered (the
   test's end); never finish on its own while the burst is being cancelled,
   however slow the machine."
  [release]
  (when (= ::held (deref release hold-ms ::held))
    (throw (ex-info "Census work was never cancelled" {}))))

(deftest a-burst-of-cancelled-work-leaves-nothing-live
  (let [contexts (atom {})
        ;; ids of the Runs whose host work is still running
        running (atom #{})
        ;; Runs that read terminal while their work still ran (R2 violations)
        early (atom [])
        watch-key (Object.)
        n 3
        started (CountDownLatch. (* n 5))
        release (promise)
        work! (fn [id]
                (swap! running conj id)
                (.countDown started)
                (try (hold! release)
                     (finally (Thread/sleep 20) (swap! running disj id))))]
    (with-redefs [room-context/stage-ctx!
                  (fn [room agent-id & _]
                    {:entry {:chat-ctx (or (get @contexts [(:id room) agent-id])
                                           (get (swap! contexts assoc [(:id room) agent-id]
                                                       (cc/create-chat-context {:with-sci? false :budget-dollars 10.0
                                                                                :execution-context (:ctx room)}))
                                                [(:id room) agent-id]))}})
                  room-context/publish-staged! (fn [stage] (get-in stage [:entry :chat-ctx]))
                  room-context/append-inbound! (fn [room agent-id _id role content & _]
                                                 (cc/add-message! (get @contexts [(:id room) agent-id])
                                                                  {:role role :content content}))]
      (run/watch-runs! watch-key (fn [{:keys [type run]}]
                                   (when (and (= :run/finished type) (contains? @running (:run/id run)))
                                     (swap! early conj (:run/id run)))))
      (try
        (let [agent (fn [id] (llm/llm-agent {:id id :spec {:provider :mock :model "mock"}
                                             :budget {:dollars 10.0} :room-safe? false
                                             :run-turn-fn (fn [_ {:keys [run-id]}] (work! run-id) :complete)}))
              rooms (vec (for [_ (range n)]
                           (d/make-room {:id (keyword (str "cancel-census-" (random-uuid)))
                                         :ctx (rctx/world) :store (memory/make)})))
              by-room
              (mapv (fn [r]
                      (doseq [a [:by-run :by-directive :by-leave :by-close]]
                        (d/join r (agent a))
                        (d/post! r (d/message :alice a "work" nil)))
                      {:room r
                       :job (jobs/start! r {:kind :workflow}
                                         (fn [id] (spindel/task (host/blocking (work! id)))))})
                    rooms)]
          (is (.await started wait-ms TimeUnit/MILLISECONDS) "every turn and job has host work in flight")
          (let [run-of (fn [r actor] (:run/id (first (filter #(= actor (:run/actor %)) (run/active-runs (:id r))))))
                expected (into {}
                               (mapcat (fn [{:keys [room job]}]
                                         [[(run-of room :by-run) [:cancelled :cancel-requested]]
                                          [(run-of room :by-directive) [:cancelled :cancel-requested]]
                                          [(run-of room :by-leave) [:cancelled :participant-left]]
                                          [(run-of room :by-close) [:cancelled :cancel-requested]]
                                          [(:id job) [:cancelled nil]]]))
                               by-room)]
            (testing "cancel through the Run, a directive, leave, jobs/cancel!"
              ;; jobs/cancel! returns once the cancellation settled, or after
              ;; its client bound (25 s) with the job still `:running`: the
              ;; bound sized to this test, so it is the settled status
              (with-redefs [jobs/max-wait-ms wait-ms]
                (doseq [{:keys [room job]} by-room]
                  (run/cancel-run! (run-of room :by-run))
                  (d/post! room {:to :by-directive :type :directive/cancel})
                  (d/leave room :by-leave)
                  (is (= :cancelled (:status (jobs/cancel! (:id job))))))))
            (testing "the rooms close; their close cancels the rest"
              (is (every? nil? (mapv #(d/close-room! % {:deadline-ms wait-ms}) rooms))))
            (testing "nothing is live"
              (is (empty? @running) "every turn's and job's host work exited")
              (is (every? #(spindel/complete? (:ctx %)) rooms))
              (is (every? #(empty? (run/active-runs (:id %))) rooms))
              (is (empty? @early) "R2: no Run read terminal while its work ran"))
            (testing "every Run is terminal with the right status"
              (is (= expected
                     (into {} (for [r rooms run (run/runs r {:limit 100})]
                                [(:run/id run) [(:run/status run) (:run/reason run)]])))))))
        (finally (deliver release true) (run/unwatch-runs! watch-key))))))

(deftest a-burst-of-cancelled-evaluations-leaves-nothing-live
  ;; Evaluations whose Runs are blocked in host work (a protocol), stopped
  ;; four ways: the evaluation's own cancel (it owns its Run), the Run's
  ;; cancel, the Run's deadline, and the room's close.
  (let [running (atom #{})
        run-ids (atom {})
        early (atom [])
        watch-key (Object.)
        n 2
        ;; the Runs stopped by the test; the deadline's Run counts down apart
        started (CountDownLatch. (* n 3))
        deadline-started (CountDownLatch. n)
        release (promise)
        protocol (evaluation/make-protocol
                  {:id :census/blocked
                   :run (fn [{id :run/id room :control-room task :task}]
                          (swap! run-ids assoc [(:id room) task] id)
                          (swap! running conj id)
                          (.countDown (if (= :by-deadline task) deadline-started started))
                          (try (hold! release) {:done true}
                               (finally (Thread/sleep 20) (swap! running disj id))))})
        evaluator (evaluation/make-evaluator
                   {:id :census/check :observe (fn [{:keys [default]}] default)
                    :verify (fn [_ _] {:checks {:ok? true} :reward 1.0})})
        env (fn [task timeout-ms]
              (environment/make-environment
               {:id :census/env :task task :verifier {:id :census/check :version 1}
                :limits {:timeout-ms timeout-ms}
                :world {:isolation :ctx :settlement :discard
                        :protocol (evaluation/protocol-ref protocol)}}))
        team (roster/make-agent (roster/make-roster) {:id :candidate :program {:kind :echo}})
        settled (fn [t] (try (spindel/value t wait-ms ::timeout) (catch Throwable e e)))]
    (run/watch-runs! watch-key (fn [{:keys [type run]}]
                                 (when (and (= :run/finished type) (contains? @running (:run/id run)))
                                   (swap! early conj (:run/id run)))))
    (try
      (let [rooms (vec (for [_ (range n)]
                         (d/make-room {:id (keyword (str "eval-census-" (random-uuid)))
                                       :ctx (rctx/world) :store (memory/make)})))
            evaluate (fn [room task timeout-ms]
                       (binding [spindel/*world* (:ctx room)]
                         (evaluation/evaluate room team :candidate (env task timeout-ms) evaluator
                                              {:protocol protocol})))
            ;; the limits of the Runs the test stops never expire in it
            by-room (mapv (fn [r]
                            (binding [spindel/*world* (:ctx r)] (registry/register! r))
                            {:room r
                             :by-evaluation (evaluate r :by-evaluation hold-ms)
                             :by-run (evaluate r :by-run hold-ms)
                             :by-close (evaluate r :by-close hold-ms)})
                          rooms)
            run-of (fn [r task] (get @run-ids [(:id r) task]))
            ;; a cold JVM forks six Run worlds and loads the evaluation path
            _ (is (.await started wait-ms TimeUnit/MILLISECONDS) "every evaluation's Run has host work in flight")
            ;; The deadline counts from the evaluation's start, admission
            ;; included: started once the burst is in flight, it admits one
            ;; Run per room, so its limit stays short and still expires with
            ;; the Run blocked in its protocol.
            deadline-ms 30000
            by-room (mapv #(assoc % :by-deadline (evaluate (:room %) :by-deadline deadline-ms)) by-room)]
        (is (.await deadline-started deadline-ms TimeUnit/MILLISECONDS)
            "the deadline's Runs have host work in flight before their deadline")
        (testing "cancel an evaluation, cancel a Run, let one time out"
          (doseq [{:keys [room by-evaluation by-run by-deadline]} by-room]
            (spindel/cancel-task! by-evaluation)
            (is (true? (spindel/await-joined by-evaluation wait-ms false)))
            (run/cancel-run! (run-of room :by-run))
            (is (map? (settled by-run)) "an evaluation certifies its cancelled Run")
            (is (map? (try (spindel/value by-deadline (+ deadline-ms wait-ms) ::timeout) (catch Throwable e e)))
                "and its timed-out Run")))
        (testing "the rooms close; their close cancels the rest"
          (is (every? nil? (mapv #(d/close-room! % {:deadline-ms wait-ms}) rooms)))
          (doseq [{:keys [by-close]} by-room]
            (is (true? (spindel/await-joined by-close wait-ms false)))))
        (testing "nothing is live"
          (is (empty? @running) "every Run's host work exited")
          (is (every? #(empty? (run/active-runs (:id %))) rooms))
          (is (empty? @early) "R2: no Run read terminal while its work ran"))
        (testing "every Run is terminal with the right status, and its world is gone"
          (doseq [{:keys [room]} by-room
                  :let [status #(let [r (run/run room (run-of room %))] [(:run/status r) (:run/reason r)])]]
            (is (= {:by-evaluation [:cancelled :cancel-requested]
                    :by-run [:cancelled :cancel-requested]
                    :by-deadline [:cancelled :deadline]
                    :by-close [:cancelled :cancel-requested]}
                   (into {} (map (juxt identity status)) [:by-evaluation :by-run :by-deadline :by-close])))
            (is (every? #(nil? (registry/lookup (:run/world %))) (run/runs room {:limit 100}))
                "no Run world of the room's lineage is left registered"))))
      (finally (deliver release true) (run/unwatch-runs! watch-key)))))
