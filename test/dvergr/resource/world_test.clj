(ns dvergr.resource.world-test
  "The runtime's world provider (`dvergr.resource.world`, installed by
   `dvergr.runtime.ctx`): charges follow the world. The thin client's path,
   without the runtime, is `dvergr.model.startup-test`."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.resource :as resource]
            [dvergr.resource.world :as world]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host-scope :as host-scope]
            [org.replikativ.spindel.core :as spindel]))

(deftest the-runtime-installs-a-world-provider
  (let [w (rctx/world) other (rctx/world)]
    (try
      (testing "the host's bound world, else none"
        (is (nil? (binding [spindel/*world* nil] (world/charging-world))))
        (is (identical? w (binding [spindel/*world* w] (world/charging-world)))))
      (testing "a body charges in its own world, whatever the host binds"
        (is (identical? w (binding [spindel/*world* other]
                            (spindel/value (binding [spindel/*world* w]
                                             (spindel/task (world/charging-world)))
                                           5000 ::timeout)))))
      (testing "wallet state, identity and the debit ordinal are the world's"
        (is (nil? (world/wallet-state w)))
        (is (nil? (world/wallet-state nil)))
        (spindel/swap-world! w assoc :dvergr/wallet {:kind :world :world-id (spindel/world-id w)})
        (is (= (spindel/world-id w) (:world-id (world/wallet-state w))))
        (is (= (spindel/world-id w) (world/world-id w)))
        (is (= [1 2] [(world/next-debit! w) (world/next-debit! w)]))
        (is (= 2 (get-in (spindel/world-state w) [:dvergr/wallet :debits]))))
      (testing "a fork inherits the wallet by value and does not own it: it refuses the charge"
        (let [fork (rctx/fork-world! w)]
          (try
            (is (= (:world-id (world/wallet-state fork)) (spindel/world-id w)))
            (is (not= (spindel/world-id fork) (spindel/world-id w)))
            (is (= ::resource/unfunded-world
                   (try (binding [spindel/*world* fork] (resource/current-payer))
                        (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
            (finally (spindel/release-world! fork)))))
      (testing "an unfunded world charges the bound payer"
        (let [payer {:room {:id :bound} :wallet :bound-wallet}]
          (is (= payer (binding [spindel/*world* (rctx/world)
                                 resource/*spend-wallet* {:payer payer}]
                         (resource/current-payer))))))
      (finally
        (spindel/release-world! w)
        (spindel/release-world! other)))))

(deftest the-runtime-installs-the-engine-cancel-hook
  ;; outside `cancellable` work, inside an operation's start, a hook goes to
  ;; the engine: it runs when the waiting task is cancelled
  (let [w (rctx/world)
        ran (promise)
        started (promise)]
    (try
      (let [t (binding [spindel/*world* w]
                (spindel/task
                 (spindel/await-op
                  (fn [_resolve reject]
                    ;; the hook stops the operation: it settles, so the task joins
                    (host-scope/on-cancel! #(do (deliver ran true) (reject (ex-info "stopped" {}))))
                    (deliver started true)))))]
        (is (true? (deref started 5000 false)))
        (spindel/cancel-task! t)
        (is (true? (deref ran 5000 false)) "the engine ran the hook on cancel")
        (is (true? (spindel/await-joined t 5000 false))))
      (finally (spindel/release-world! w)))))
