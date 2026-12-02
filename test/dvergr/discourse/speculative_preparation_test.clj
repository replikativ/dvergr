(ns dvergr.discourse.speculative-preparation-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.room-context :as room-context]
            [dvergr.chat.context :as chat]
            [dvergr.discourse :as d]
            [dvergr.room.registry :as registry]
            [dvergr.runtime.ctx :as ctx]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(deftest shared-and-independent-speculations-retire-their-exact-forks
  (doseq [shared? [true false]]
    (let [room (d/room :overlap (ctx/world))
          expected (if shared? 1 2)
          entered (CountDownLatch. expected)
          gate (CountDownLatch. 1)
          children (atom [])]
      (try
        (binding [spindel/*world* (:ctx room)]
          (let [workflow (fn [child]
                           (swap! children conj child)
                           (.countDown entered)
                           (.await gate)
                           (spindel/task :done))
                first-work (d/imagine-conversation room workflow)
                other-work (if shared? first-work (d/imagine-conversation room workflow))]
            (is (empty? @children))
            (let [first-waiter (spindel/task (spindel/await first-work))
                  other-waiter (spindel/task (spindel/await other-work))]
              (is (.await entered 10 TimeUnit/SECONDS))
              (is (= expected (count @children)))
              (.countDown gate)
              (doseq [waiter [first-waiter other-waiter]]
                (is (= :done (:outcome (spindel/value waiter 10000 nil)))))
              (is (= expected (count (set (map :id @children)))))
              (is (every? #(nil? (registry/lookup (:id %))) @children))
              (is (empty? (d/log room))))))
        (finally (.countDown gate) (d/close-room! room))))))

(deftest cancelling-the-last-waiter-discards-the-exact-child
  (let [room (d/room :cancel-imagination (ctx/world))
        child (promise)
        cleaning (promise)
        gate (CountDownLatch. 1)
        discarded (promise)
        discard! d/discard-outcome]
    (try
      (with-redefs [d/discard-outcome
                    (fn [fork]
                      (deliver cleaning fork)
                      (loop []
                        (when-not (try (.await gate) true (catch InterruptedException _ false))
                          (recur)))
                      (let [outcome (discard! fork)]
                        (deliver discarded (= :discarded (:outcome outcome)))
                        outcome))]
        (binding [spindel/*world* (:ctx room)]
          (let [work (d/imagine-conversation
                      room (fn [fork]
                             (deliver child fork)
                             (spindel/task (spindel/await (spindel/deferred (spindel/current-world))))))
                waiter (spindel/task (spindel/await work))]
            (let [fork (deref child 10000 nil)]
              (is (some? fork))
              (spindel/cancel-task! waiter)
              (is (identical? fork (deref cleaning 5000 ::timeout)))
              (is (identical? fork (registry/lookup (:id fork))))
              (is (not (realized? discarded)))
              (.countDown gate)
              (is (true? (deref discarded 10000 false)))
              (is (nil? (registry/lookup (:id fork))))))))
      (finally (.countDown gate) (d/close-room! room)))))

(deftest an-unacknowledged-discard-cannot-return-a-successful-simulation
  (let [room (d/room :unconfirmed-simulation (ctx/world))
        child (promise)
        held {:outcome :lost :settlement {:op :merged} :in-progress? true}]
    (try
      (with-redefs [d/discard-outcome (constantly held)]
        (binding [spindel/*world* (:ctx room)]
          (let [work (d/imagine-conversation
                      room (fn [fork] (deliver child fork) (spindel/task :complete)))
                error (try (spindel/value work 10000 ::timeout) nil
                           (catch clojure.lang.ExceptionInfo e (ex-data e)))]
            (is (= ::d/speculative-discard-unconfirmed (:type error)))
            (is (= held (:settlement error)))
            (is (identical? (deref child 0 nil) (registry/lookup (:room-id error)))))))
      (when-let [fork (deref child 0 nil)]
        (is (= {:outcome :discarded} (d/discard-outcome fork))))
      (finally (d/close-room! room)))))

(deftest failed-speculative-cleanup-keeps-its-room-and-retries-only-failed-entries
  (let [room (d/room :failed-imagination (ctx/world))
        child (promise)
        entries (atom {})
        attempts (atom [])
        fail? (atom true)
        release! chat/release-sci-in!]
    (try
      (with-redefs [chat/release-sci-in!
                    (fn [cctx world]
                      (let [id (:capability-id cctx)]
                        (swap! attempts conj id)
                        (when (and (= id (:first @entries)) @fail?)
                          (throw (ex-info "fixture cleanup failed" {})))
                        (release! cctx world)))]
        (binding [spindel/*world* (:ctx room)]
          (let [work (d/imagine-conversation
                      room (fn [fork]
                             (deliver child fork)
                             (doseq [id [:first :second]]
                               (swap! entries assoc id (:capability-id (room-context/ensure-ctx! fork id {}))))
                             (spindel/task :done)))]
            (is (thrown? Exception (spindel/value work 30000 ::timeout)))))
        (let [fork (deref child 0 nil)]
          (is (some? fork))
          (is (identical? fork (registry/lookup (:id fork))))
          (is (identical? room (registry/lookup (:id room))))
          (is (= 2 (count @entries)))
          (reset! fail? false)
          (d/discard fork)
          (is (= {(:first @entries) 2 (:second @entries) 1} (frequencies @attempts)))
          (is (nil? (registry/lookup (:id fork))))))
      (finally
        (reset! fail? false)
        (when-let [fork (deref child 0 nil)]
          (when (registry/lookup (:id fork)) (d/discard fork)))
        (d/close-room! room)))))
