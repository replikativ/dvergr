(ns dvergr.agent.workflow-test
  "A task attempted several times per model on forks of a room: certified,
   each world kept for review, one adopted, the rest discarded. (The model
   candidates' own cases, billing included, are port step 6.)"
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.workflow :as workflow]
            [dvergr.agent.roster :as roster]
            [dvergr.discourse :as d]
            [dvergr.ops :as ops]
            [dvergr.agent.run :as run]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.forks :as forks]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.ctx :as rctx]))

(defn- echo-candidates
  "Deterministic candidates (`:delay-ms` each), one per model: the workflow's
   mechanics do not depend on the program kind (an LLM candidate's working
   context is SCI, port step 6)."
  ([opts] (echo-candidates 0 opts))
  ([delay-ms {:keys [models]}]
   (let [ids (mapv #(keyword "workflow" (str "echo-" %)) (range (max 1 (count models))))]
     {:team (reduce #(roster/make-agent %1 {:id %2 :prompt "Echo" :tools #{}
                                            :program {:kind :scripted :result "done" :delay-ms delay-ms}})
                    (roster/make-roster {:id :workflow/test}) ids)
      :ids ids})))

(deftest bounds-are-enforced
  (let [room (d/make-room {:id :workflow-bounds :ctx (rctx/world) :store (memory/make)})]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a task"
                            (workflow/attempt! room {:task " "})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"between 1 and 8"
                            (workflow/attempt! room {:task "x" :attempts 9})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"at most 4 models"
                            (workflow/attempt! room {:task "x" :models ["a" "b" "c" "d" "e"]})))
      (finally (d/close-room! room)))))

(defmacro ^:private with-room [[sym id] & body]
  `(let [~sym (d/make-room {:id ~id :ctx (rctx/world) :store (memory/make)})]
     (try
       (binding [spindel/*world* (:ctx ~sym)] (rreg/register! ~sym))
       ~@body
       (finally
         (d/close-room! ~sym)))))

(deftest a-workflow-runs-as-a-job-a-client-polls
  (with-room [room :workflow-job-test]
    (let [daemon {:execution-ctx (:ctx room)}]
      (with-redefs [workflow/candidates echo-candidates]
        (let [started (ops/invoke daemon dvergr.principal/local-principal :workflow/start
                                  {:room "workflow-job-test" :task "summarise" :attempts 2
                                   :models ["claude-haiku-4-5"]})
              job (:id started)]
          (is (= "running" (:status started)) "returns at once")
          (is (pos? (:poll-after-ms started)))
          (let [done (loop [n 0]
                       (let [st (ops/invoke daemon dvergr.principal/local-principal :job/status {:job job :wait-ms 5000})]
                         (if (or (not= "running" (:status st)) (< 20 n)) st (recur (inc n)))))
                result (:result done)]
            (is (= "completed" (:status done)) (pr-str (dissoc done :result)))
            (is (= 2 (count (:attempts result))))
            (testing "the job is a Run of the room, and its attempts are its children"
              (let [job-id (java.util.UUID/fromString job)
                    tree (binding [spindel/*world* (:ctx room)]
                           (run/runs room {:root-run-id job-id}))]
                (is (= :workflow (:run/kind (first (filter #(= job-id (:run/id %)) tree)))))
                (is (= 2 (count (filter #(= job-id (:run/parent %)) tree)))
                    "each attempt's Run is a child of the job")
                (is (= (set (map :run-id (:attempts result)))
                       (set (map (comp str :run/id) (filter #(= job-id (:run/parent %)) tree))))
                    "the result lists exactly the job's attempts")))
            (is (every? #(string? (get-in % [:review :state])) (:attempts result))
                "each attempt's review carries the state to pin a merge to")
            (is (contains? result :wallet) "the result says what is left to spend")
            (is (some #(= job (:id %)) (ops/invoke daemon dvergr.principal/local-principal :job/list {:room "workflow-job-test"})))
            (is (not-any? :result (ops/invoke daemon dvergr.principal/local-principal :job/list {})) "lists stay small")
            (let [[a b] (:attempts result)]
              (is (= (:world a) (:merged (ops/invoke daemon dvergr.principal/local-principal :room/merge
                                                     {:room (:world a)
                                                      :expect-state (get-in a [:review :state])}))))
              (ops/invoke daemon dvergr.principal/local-principal :room/discard {:room (:world b)}))))))))

(deftest a-job-can-be-cancelled
  (with-room [room :workflow-cancel-test]
    (let [daemon {:execution-ctx (:ctx room)}]
      (with-redefs [workflow/candidates (partial echo-candidates 20000)]
        (let [job (:id (ops/invoke daemon dvergr.principal/local-principal :workflow/start
                                   {:room "workflow-cancel-test" :task "slow" :models ["claude-haiku-4-5"]}))
              cancelled (ops/invoke daemon dvergr.principal/local-principal :job/cancel {:job job})]
          (is (= "cancelled" (:status cancelled)))
          (Thread/sleep 500)
          (is (= "cancelled" (:status (ops/invoke daemon dvergr.principal/local-principal :job/status {:job job})))
              "the job stays cancelled")
          (is (empty? (filter #(= :running (:run/status %)) (run/runs room)))
              "its attempts' Runs were cancelled with it"))))))

(deftest a-merge-is-pinned-to-the-reviewed-state
  (with-room [room :workflow-pin-test]
    (let [daemon {:execution-ctx (:ctx room)}
          fork (binding [spindel/*world* (:ctx room)] (forks/fork! room))
          fid (name (:id fork))]
      (with-redefs [forks/state-token (fn [_] "state-now")]
        (is (= "state-now" (:state (ops/invoke daemon dvergr.principal/local-principal :room/review {:room fid}))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"changed since it was reviewed"
                              (ops/invoke daemon dvergr.principal/local-principal :room/merge {:room fid :expect-state "state-then"})))
        (is (some? (binding [spindel/*world* (:ctx room)] (rreg/lookup (:id fork))))
            "a refused merge leaves the fork open")
        (is (= fid (:merged (ops/invoke daemon dvergr.principal/local-principal :room/merge {:room fid :expect-state "state-now"}))))))))

(deftest a-failed-merge-is-reported-as-a-failure
  (with-room [room :workflow-merge-fail-test]
    (let [daemon {:execution-ctx (:ctx room)}
          fork (binding [spindel/*world* (:ctx room)] (forks/fork! room))]
      (with-redefs [forks/reconcile-merge! (fn [& _] {:ok? false :error "parent is gone"})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed: parent is gone"
                              (ops/invoke daemon dvergr.principal/local-principal :room/merge {:room (name (:id fork))}))))
      ;; Refusal intentionally leaves an open proposal; the fixture owns its
      ;; explicit discard before releasing the parent's shared executor.
      (d/discard fork))))

(deftest a-daemon-room-is-evaluated-in-its-own-world
  ;; The ops are given the daemon (another world); the workflow's evaluations
  ;; run in the room's own world, where its Runs' results are delivered.
  (let [host (d/make-room {:id :workflow-host :ctx (rctx/world) :store (memory/make)})
        daemon {:execution-ctx (:ctx host)}
        room (d/make-room {:id :workflow-child :ctx (rctx/world) :store (memory/make)})]
    (try
      (binding [spindel/*world* (:ctx host)] (rreg/register! room))
      (with-redefs [workflow/candidates echo-candidates]
        (let [job (:id (ops/invoke daemon dvergr.principal/local-principal :workflow/start
                                   {:room "workflow-child" :task "summarise" :attempts 2
                                    :models ["claude-haiku-4-5"] :timeout-ms 20000}))
              done (ops/invoke daemon dvergr.principal/local-principal :job/status {:job job :wait-ms 25000})]
          (is (= "completed" (:status done)) (pr-str (dissoc done :result)))
          (is (= ["completed" "completed"] (mapv :status (get-in done [:result :attempts]))))))
      (finally
        (doseq [fork (rreg/list-rooms)
                :when (= (:id room) (:parent-id fork))]
          (d/discard fork))
        (d/close-room! room)
        (d/close-room! host)))))

(deftest a-settlement-hook-decides-a-retained-world-on-a-worker
  (with-room [room :workflow-settlement-hook]
    (let [seen (atom [])]
      (with-redefs [workflow/candidates echo-candidates]
        (let [[row] (workflow/attempt!
                     room {:task "prepare a proposal" :models ["claude-haiku-4-5"]
                           :on-settlement
                           (fn [{:keys [room world run-id result]}]
                             (swap! seen conj {:world world :run-id run-id :in-run? (boolean (spindel/active-run))
                                               :result-status (:run/settlement-status result)
                                               :durable-status (:run/settlement-status (run/run room run-id))
                                               :discarded? (:ok? (forks/discard! (rreg/lookup world)))}))})
              [{:keys [world run-id in-run? result-status durable-status discarded?]}] @seen]
          (is (false? in-run?))
          (is (= :review result-status durable-status))
          (is discarded?)
          (is (= world (:world row)))
          (is (= :discarded (:run/settlement-status (run/run room run-id))))
          (is (nil? (binding [spindel/*world* (:ctx room)] (rreg/lookup world)))))))))
