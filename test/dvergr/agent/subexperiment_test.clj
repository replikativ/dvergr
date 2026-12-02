(ns dvergr.agent.subexperiment-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.program-test :as fixtures]
            [dvergr.agent.program :as program]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.subexperiment :as subexperiment]
            [dvergr.agent.invocations :as invocations]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.discourse :as d]
            [dvergr.jobs :as jobs]
            [dvergr.model.chat :as chat]
            [dvergr.model.providers :as providers]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.memory :as memory]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.ctx :as rctx]))

(deftest job-ownership-needs-both-publication-and-durable-terminality
  ;; A child admitted under a Run's family (R6) is returned only once it is
  ;; terminal AND its publication was acknowledged, in either order.
  (doseq [publication-first? [true false]]
    (let [room (d/make-room {:id (keyword (str "job-frontiers-" publication-first?))
                             :ctx (rctx/world) :store (memory/make)})
          parent (:run/id (run/start! room :parent (random-uuid) nil))
          rc (#'program/run-context room parent {})
          leases #(count (get-in (run/observe-settlement room parent) [:family :leases]))
          published (atom nil) child (random-uuid)]
      (try
        (#'program/own-child!
         rc
         #(do (run/start! room :job (random-uuid) nil {:id child :parent parent})
              {:run/id child ::program/on-settled! (fn [f] (reset! published f))}))
        (is (= 1 (leases)))
        (if publication-first? (@published) (run/finish! child :completed))
        (is (= 1 (leases)) "one frontier alone is insufficient")
        (if publication-first? (run/finish! child :completed) (@published))
        (run/await-family! room parent)
        (is (zero? (leases)))
        (finally
          (when (some #(= child (:run/id %)) (run/active-runs (:id room)))
            (run/finish! child :cancelled))
          (when @published (@published))
          (run/await-family! room parent)
          (run/finish! parent :completed)
          (d/close-room! room))))))

(deftest ambiguous-job-allocation-is-reconciled-before-failed-admission-returns
  (let [[room conn] (#'fixtures/resource-test-room :ambiguous-subexperiment-allocation)
        grant {"microUSD" 10M}
        team (roster/make-agent (roster/make-roster) {:id :cell :program {:kind :echo}})
        scorer (evaluation/make-evaluator
                {:id :test/ambiguous :version 1 :observe identity
                 :verify (fn [_ _] {:reward 1.0})})
        env (environment/make-environment
             {:id :test/ambiguous :task :work :verifier {:id :test/ambiguous :version 1}
              :world {:isolation :ctx :settlement :discard :resources grant}})
        definition (experiment/make-experiment
                    {:id :test/ambiguous :dataset (experiment/make-dataset {:id :test/ambiguous :environments [env]})
                     :candidates [(roster/agent team :cell)]})
        allocate! resource/allocate-run!]
    (try
      (resource/mint! room {:id (random-uuid) :resources grant})
      ;; A Job's :before-finish asks for its wallet's close and does not wait
      ;; for the seal (ledger-hold-return-fix-v4 §6; a Run waits, a Job does
      ;; not): the refund lands at the seal, which may come after the result.
      ;; The seal of the Job's wallet is held until the result is in.
      (let [job-id (promise)
            seal-gate (promise)
            attempt-seal! @#'lifecycle/attempt-seal!]
        (with-redefs [resource/allocate-run! (fn [control id & more]
                                               (deliver job-id id)
                                               (apply allocate! control id more)
                                               (throw (ex-info "lost allocation acknowledgement" {})))
                      lifecycle/attempt-seal! (fn [ledger wallet]
                                                (when (= wallet (resource/run-wallet-id (deref job-id 0 nil)))
                                                  (deref seal-gate 10000 nil))
                                                (attempt-seal! ledger wallet))]
          (try
            ;; the allocation is host work of the Job's task: its failure ends
            ;; the Job, whose wallet closes before the result is published
            (binding [spindel/*world* (:ctx room)]
              (let [result (spindel/value (subexperiment/start!
                                           room room team definition {:resources grant}
                                           {:experiment-capabilities {:evaluators {(evaluation/evaluator-ref scorer) scorer}
                                                                      :world-setups {}}})
                                          10000 ::timeout)
                    wallet (resource/run-wallet-id (deref job-id 0 nil))]
                (is (= :failed (:status result)))
                (is (re-find #"lost allocation acknowledgement" (str (:error result))))
                (is (contains? #{:closing :sealing} (lifecycle/closure-state wallet))
                    "the result is published while the wallet's seal is still to come")
                (deliver seal-gate true)
                (is (= :sealed (:state (lifecycle/await-closed! room wallet 10000))))
                (is (= grant (resource/balance room)) "the seal returned the allocation")))
            (finally (deliver seal-gate true)))))
      (is (= grant (resource/balance room)))
      ;; the result is published before the Job releases its live lease
      (is (loop [n 0] (or (empty? (run/active-runs (:id room)))
                          (when (< n 500) (Thread/sleep 10) (recur (inc n))))))
      (binding [spindel/*world* (:ctx room)]
        (let [job (first (run/runs room))]
          (is (= :failed (:run/status job)))
          (is (= {} (resource/run-balance room (:run/id job))))))
      (finally (#'fixtures/close-resource-test-room! room conn)))))

(deftest host-clean-parent-keeps-accounting-and-result-in-the-caller
  (let [[control conn] (#'fixtures/resource-test-room :clean-parent-control)
        [clean clean-conn] (#'fixtures/resource-test-room :clean-parent-fixture)
        parent (:run/id (run/start! control :parent (random-uuid) nil))
        grant {"microUSD" 20M}
        seen (atom [])
        setup (evaluation/make-world-setup
               {:id :test/clean :version 1 :basis :clean-origin
                :prepare (fn [{:keys [room]}]
                           (swap! seen conj (:parent-id room))
                           {:parent (:parent-id room)})})
        scorer (evaluation/make-evaluator
                {:id :test/clean :version 1
                 :observe (fn [{:keys [default setup/evidence]}] (assoc default :clean-parent (:parent evidence)))
                 :verify (fn [_ observed] {:checks {:clean? (= (:id clean) (:clean-parent observed))}
                                           :reward (if (= (:id clean) (:clean-parent observed)) 1.0 0.0)})})
        team (roster/make-agent (roster/make-roster) {:id :candidate :program {:kind :echo}})
        env (environment/make-environment
             {:id :test/clean :task "clean-parent test" :verifier {:id :test/clean :version 1}
              :world {:isolation :ctx :settlement :discard :setup (evaluation/world-setup-ref setup)
                      :resources {"microUSD" 10M}}})
        definition (experiment/make-experiment
                    {:id :test/clean :dataset (experiment/make-dataset {:id :test/clean :environments [env]})
                     :candidates [(roster/agent team :candidate)]})
        scope {:evaluators {(evaluation/evaluator-ref scorer) scorer}
               :world-setups {(evaluation/world-setup-ref setup) setup}}
        offer {:invocation/id :test/clean-benchmark :invocation/version 1 :invocation/basis :fixture}
        handler (fn [{:keys [control-room work-room authority]} team opts]
                  (subexperiment/start! control-room work-room team definition opts
                                        (assoc authority :experiment-capabilities scope)
                                        {:world-parent clean}))
        authority {:parent-run parent :experiment-capabilities (assoc scope :invocations {offer handler})}]
    (try
      (binding [spindel/*world* (:ctx control)] (registry/register! control))
      (binding [spindel/*world* (:ctx clean)] (registry/register! clean))
      (resource/mint! control {:id (random-uuid) :resources grant})
      (resource/allocate-run! control parent nil grant)
      (binding [spindel/*world* (:ctx control)]
        (let [result (spindel/value (invocations/invoke! control control authority offer team {:resources grant}))]
          (is (= :completed (:status result)))
          (is (= [(:id clean)] @seen))
          (is (= 1.0 (get-in result [:scorecard :scorecard/entries 0 :reward])))
          (is (= parent (:run/parent (run/run control (:job result)))))
          ;; the Job publishes its result, then asks for its wallet's close,
          ;; which returns the remainder to the parent when the ledger seals
          ;; it (lifecycle/close-wallet! never waits): wait for that seal
          (is (= :sealed (:state (lifecycle/await-closed! control (resource/run-wallet-id (:job result)) 10000))))
          (is (= grant (resource/run-balance control parent)))
          (is (empty? (run/runs clean)))
          (is (= {} (resource/balance clean)))))
      (is (thrown? Exception (subexperiment/start! control control team definition {} authority {:world-parent nil})))
      (finally
        ;; the child Job releases its lease after it published its result
        (run/await-family! control parent)
        (lifecycle/close-wallet! control parent)
        (lifecycle/await-closed! control parent 10000)
        (run/finish! parent :completed)
        (#'fixtures/close-resource-test-room! clean clean-conn)
        (#'fixtures/close-resource-test-room! control conn)))))

(deftest host-settlement-failure-retains-capacity-and-parent-acknowledgement
  (let [[room conn] (#'fixtures/resource-test-room :host-settled-recovery)
        parent (:run/id (run/start! room :parent (random-uuid) nil))
        scorer (evaluation/make-evaluator {:id :test/host-settled :version 1
                                           :observe (fn [{:keys [default]}] default)
                                           :verify (fn [_ _] {:reward 1.0})})
        team (roster/make-agent (roster/make-roster) {:id :candidate :program {:kind :echo}})
        env (environment/make-environment {:id :test/host-settled :task :work
                                           :verifier {:id :test/host-settled :version 1}
                                           :world {:isolation :ctx :settlement :discard}})
        definition (experiment/make-experiment
                    {:id :test/host-settled
                     :dataset (experiment/make-dataset {:id :test/host-settled :environments [env]})
                     :candidates [(roster/agent team :candidate)]})
        held (promise) acknowledged (promise) job-id (atom nil) owner (atom nil)
        admissions (atom 0) settlements (atom 0) releases (atom 0)
        gate (java.util.concurrent.Semaphore. 1) acquired (java.util.concurrent.atomic.AtomicBoolean. false)
        authority {:parent-run parent
                   :experiment-capabilities {:evaluators {(evaluation/evaluator-ref scorer) scorer} :world-setups {}}
                   :own-child! (fn [admit!]
                                 (let [handle (admit!)]
                                   ((::program/on-settled! handle) #(deliver acknowledged true)) handle))}
        options {:admit! (fn [id]
                           (reset! job-id id) (swap! admissions inc)
                           (reset! owner (get-in @(var-get #'dvergr.jobs/live) [id :state]))
                           (add-watch @owner ::held
                                      (fn [_ _ _ state] (when (= :held (:phase state)) (deliver held true))))
                           (when-not (.tryAcquire gate) (throw (ex-info "Busy fixture" {})))
                           (.set acquired true))
                 :settled! (fn [_ _]
                             (when (= 1 (swap! settlements inc)) (throw (ex-info "Release failed once" {})))
                             (when (.compareAndSet acquired true false)
                               (.release gate) (swap! releases inc)))}]
    (try
      (binding [spindel/*world* (:ctx room)]
        (registry/register! room)
        (let [result (subexperiment/start! room room team definition {} authority options)]
          (is (true? (deref held 10000 false)))
          (is (= :settled (:stage (dvergr.jobs/recovery-state @job-id))))
          (is (false? (:settled? (dvergr.jobs/status @job-id 0))))
          (is (not (realized? acknowledged)))
          (is (= 0 (.availablePermits gate)))
          (is (= ::pending (spindel/value result 20 ::pending)) "Failed release cannot publish a result")
          (dvergr.jobs/recover! @job-id (dvergr.jobs/recovery-state @job-id) :retry)
          (is (= :completed (:status (spindel/value result))))
          (is (true? (deref acknowledged 10000 false)))
          (is (= 1 @admissions @releases (.availablePermits gate)))
          (is (= 2 @settlements))))
      (finally
        (when-let [state (some-> @job-id dvergr.jobs/recovery-state)]
          (dvergr.jobs/recover! @job-id state :retry))
        (when @owner (remove-watch @owner ::held))
        (run/finish! parent :completed)
        (#'fixtures/close-resource-test-room! room conn)))))
