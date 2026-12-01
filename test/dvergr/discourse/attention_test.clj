(ns dvergr.discourse.attention-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.discourse.attention :as attention]
            [dvergr.runtime.ctx :as runtime]
            [org.replikativ.spindel.incremental.interval :as interval]
            [org.replikativ.spindel.core :as spindel]))

(deftest decisions-keep-observation-activation-and-control-independent
  (is (= {:memory :remember
          :activation :none
          :control :continue
          :at :next-safe-boundary
          :priority 0
          :reason :test/passive}
         (attention/observe :test/passive)))
  (is (= :enqueue (:activation (attention/enqueue :test/later))))
  (is (= :quiescent (:at (attention/enqueue :test/later))))
  (is (= :include (:memory (attention/restart :test/correction))))
  (is (= :restart (:control (attention/restart :test/correction)))))

(deftest former-actions-lift-and-project-through-the-compatibility-boundary
  (is (= :steer (attention/legacy-action :steer)))
  (is (= :queue (attention/legacy-action :queue)))
  (is (= :observe (attention/legacy-action :observe)))
  (is (= :steer (attention/legacy-action
                 (attention/restart :test/structured))))
  (is (nil? (attention/legacy-action
             (attention/decision {:activation :wake})))
      "valid future decisions remain explicit instead of acquiring guessed semantics")
  (is (nil? (attention/legacy-action
             (attention/decision {:memory :ignore
                                  :control :restart})))
      "restart does not silently discard the requested memory semantics")
  (is (nil? (attention/legacy-action
             (attention/decision {:control :restart :at :quiescent})))
      "restart does not silently discard the requested boundary")
  (is (nil? (attention/legacy-action
             (attention/decision {:control :restart :priority 10})))
      "the compatibility executor does not pretend to implement priority"))

(deftest malformed-decisions-fail-at-the-pure-boundary
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown keys"
                        (attention/decision {:wake? true})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"control mode"
                        (attention/decision {:control :explode})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"priority"
                        (attention/decision {:priority :high})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"reason"
                        (attention/decision {:reason "because"}))))

(deftest execution-boundaries-are-provider-neutral-data
  (is (= {:attention.boundary/type :after-tool
          :attention.boundary/data {:tool-call :search}}
         (attention/boundary-event :after-tool {:tool-call :search})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown execution boundary"
                        (attention/boundary-event :provider/private-step))))

(deftest execution-plans-negotiate-without-losing-decision-axes
  (let [capabilities {:memory attention/memory-modes
                      :activation attention/activation-modes
                      :control #{:continue :restart :suspend :cancel}
                      :boundaries #{:now :next-safe-boundary :quiescent}
                      :priority? false
                      :accept? (fn [{:keys [control at]}]
                                 (when (and (= :restart control)
                                            (= :quiescent at))
                                   {:axes [:control :at]
                                    :values [control at]}))}
        ready (attention/execution-plan
               {:memory :ignore :activation :wake
                :control :cancel :at :now}
               capabilities)
        unavailable (attention/execution-plan
                     {:memory :include :activation :enqueue
                      :control :integrate :at :after-tool :priority 7}
                     capabilities)
        cross-axis (attention/execution-plan
                    {:control :restart :at :quiescent}
                    capabilities)]
    (is (= :ready (:status ready)))
    (is (= {:memory :ignore :activation :wake
            :control :cancel :at :now :priority 0}
           (:decision ready)))
    (is (= :deferred (:status unavailable)))
    (is (= #{:control :at :priority}
           (into #{} (map :axis) (:unsupported unavailable))))
    (is (= :deferred (:status cross-axis)))
    (is (= [{:axes [:control :at]
             :values [:restart :quiescent]}]
           (:unsupported cross-axis)))))

(deftest attention-composes-reactively-with-execution-boundaries
  (testing "continuous observation can defer integration until a safe boundary"
    (let [ctx (runtime/world)]
      (try
        (binding [spindel/*world* ctx]
          (let [incoming (spindel/signal ctx nil)
                boundary (spindel/signal ctx :before-model)
                plan (spindel/spin
                      (let [message (interval/get-new (spindel/track incoming))
                            at (interval/get-new (spindel/track boundary))]
                        (cond
                          (nil? message) (attention/observe :test/idle)
                          (= :urgent (:force message))
                          (attention/decision {:memory :include
                                               :control :cancel
                                               :at :now
                                               :reason :test/urgent})
                          (= :after-tool at)
                          (attention/decision {:memory :include
                                               :control :integrate
                                               :at :after-tool
                                               :reason :test/boundary})
                          :else (attention/observe :test/deferred))))]
            (is (= :continue (:control (spindel/value plan 1000 ::timeout))))
            (reset! incoming {:force :ordinary})
            (is (= :continue (:control (spindel/value plan 1000 ::timeout))) "message is retained but does not preempt")
            (reset! boundary :after-tool)
            (is (= :integrate (:control (spindel/value plan 1000 ::timeout))) "same fact integrates at the boundary")
            (reset! incoming {:force :urgent})
            (is (= :cancel (:control (spindel/value plan 1000 ::timeout))) "authorized urgency can preempt immediately")))
        (finally
          (spindel/release-world! ctx))))))
