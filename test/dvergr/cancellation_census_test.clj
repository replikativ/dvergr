(ns dvergr.cancellation-census-test
  "Census (spec-v2 §11, step 4): after a burst of cancelled turns and jobs —
   cancelled through their Run, by a cancel directive, by the agent leaving
   and by the room's close — nothing is live and every Run is terminal with
   the right status; `:cancelled` is read only after the work joined (R2).

   Turns use a SCI-free working context (the sandbox on v2 is port step 6).
   Evaluations are not in the burst: they run in `:ctx` forks (step 5)."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.room-context :as room-context]
            [dvergr.agent.run :as run]
            [dvergr.chat.context :as cc]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.jobs :as jobs]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.v2.core :as v2])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(def ^:private wait-ms 15000)

(deftest a-burst-of-cancelled-work-leaves-nothing-live
  (let [contexts (atom {})
        ;; ids of the Runs whose host work is still running
        running (atom #{})
        ;; Runs that read terminal while their work still ran (R2 violations)
        early (atom [])
        watch-key (Object.)
        n 3
        started (CountDownLatch. (* n 5))
        work! (fn [id]
                (swap! running conj id)
                (.countDown started)
                (try (Thread/sleep 60000)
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
                                         (fn [id] (v2/task (host/blocking (work! id)))))})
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
              (doseq [{:keys [room job]} by-room]
                (run/cancel-run! (run-of room :by-run))
                (d/post! room {:to :by-directive :type :directive/cancel})
                (d/leave room :by-leave)
                (is (= :cancelled (:status (jobs/cancel! (:id job)))))))
            (testing "the rooms close; their close cancels the rest"
              (is (every? nil? (mapv #(d/close-room! % {:deadline-ms wait-ms}) rooms))))
            (testing "nothing is live"
              (is (empty? @running) "every turn's and job's host work exited")
              (is (every? #(v2/complete? (:ctx %)) rooms))
              (is (every? #(empty? (run/active-runs (:id %))) rooms))
              (is (empty? @early) "R2: no Run read terminal while its work ran"))
            (testing "every Run is terminal with the right status"
              (is (= expected
                     (into {} (for [r rooms run (run/runs r {:limit 100})]
                                [(:run/id run) [(:run/status run) (:run/reason run)]])))))))
        (finally (run/unwatch-runs! watch-key))))))
