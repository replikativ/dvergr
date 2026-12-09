(ns dvergr.fork-retention-test
  "What an ended fork or a finished future must not keep alive: a fork's own
   timers (an armed timer held the whole fork until it fired; on Spindel a timer
   is a task's, so an ended fork's world completes with none left), and the
   bindings a future conveyed to its pool thread."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.threads :as threads]
            [dvergr.test-support :as test-support]
            [org.replikativ.spindel.core :as spindel]))

(defn- arm!
  "A task of `room`'s runtime asleep for ten minutes: an armed timer."
  [room]
  (d/spawn-in! room #(spindel/task (spindel/sleep 600000))))

(defn- live?
  "Not joined within a second: a live world decides a join in an item."
  [h]
  (not (true? (spindel/await-joined h 1000 false))))

(deftest an-ended-fork-leaves-no-armed-timer
  (doseq [[how end!] [["discarded" (fn [_ fork] (d/discard fork))]
                      ["merged" (fn [parent fork] (d/merge-room parent fork))]
                      ["closed" (fn [_ fork] (d/close-room! fork))]]]
    (testing how
      (let [parent (d/room (keyword (str "fork-timers-" how)) (rctx/world))
            ;; armed BEFORE the fork: the fork must neither run nor end it
            parent-timer (arm! parent)
            fork (d/fork-room parent {:isolation :ctx})
            fork-timer (arm! fork)]
        (try
          (end! parent fork)
          (is (spindel/complete? (:ctx fork)) "the fork's world completed: no timer of it is armed")
          (is (not (live? fork-timer)))
          (is (live? parent-timer) "the parent's is not touched")
          (finally (d/close-room! parent)))))))

(deftest a-shared-context-fork-leaves-its-owners-timers
  ;; A :none fork inside an isolated fork shares that fork's world: ending it
  ;; must not end the isolated fork's timers.
  (let [root (d/room :fork-timers-nested (rctx/world))
        fork (d/fork-room root {:isolation :ctx})
        fork-timer (arm! fork)
        nested (d/fork-room fork {:isolation :none})]
    (try
      (is (identical? (:ctx fork) (:ctx nested)))
      (d/discard nested)
      (is (live? fork-timer) "discarding the :none fork keeps them")
      (d/discard fork)
      (is (not (live? fork-timer)) "discarding their owner ends them")
      (finally (d/close-room! root)))))

(deftest a-transferred-fork-releases-its-timers-once-settled
  ;; an adoption acts on a fork whose runtime ended (F3): nothing of it stays
  ;; armed while its owner decides; settling and releasing it unregisters it
  (doseq [operation [:merge :discard]]
    (testing (name operation)
      (let [parent (d/room (keyword (str "fork-timers-transfer-" (name operation))) (rctx/world))
            fork (d/fork-room parent {:isolation :ctx})
            fork-timer (arm! fork)
            transfer (forks/adopt! fork :owner {:prepare! (constantly :receipt)})]
        (try
          (is (:ok? transfer))
          (is (not (live? fork-timer)) "the adoption ended the fork's runtime")
          (is (spindel/complete? (:ctx fork)))
          (forks/release-adoption! (forks/settle-adoption! transfer operation))
          (is (nil? (dvergr.room.registry/lookup (:id fork))))
          (finally (d/close-room! parent)))))))

(deftest a-partition-of-a-transfer-cannot-release-it
  (let [parent (d/room :fork-timers-partition (rctx/world))
        _ (test-support/register-datahike! (:ctx parent) "room-kb-first")
        _ (test-support/register-datahike! (:ctx parent) "room-kb-second")
        fork (d/fork-room parent {:isolation :ctx})
        transfer (forks/adopt! fork :owner {:prepare! (constantly :receipt)})]
    (try
      (let [tree (forks/partition-adoption! transfer {:a #{"room-kb-first"} :b #{"room-kb-second"}})
            [a b] (:fork/partitions tree)
            a (forks/settle-adoption! a :discard)]
        (is (= ::forks/partition-cannot-release
               (:type (ex-data (try (forks/release-adoption! a)
                                    (catch clojure.lang.ExceptionInfo e e))))))
        (is (some? (dvergr.room.registry/lookup (:id fork))) "the open sibling keeps the fork")
        (let [b (forks/settle-adoption! b :discard)]
          (forks/release-adoption! (assoc tree :fork/partitions [a b])))
        (is (nil? (dvergr.room.registry/lookup (:id fork))) "releasing the whole tree ends it"))
      (finally (d/close-room! parent)))))

(def ^:dynamic *held* nil)

(defn- worker-holds-after?
  "Run `start-task` (which starts a future) with `*held*` bound, on a single
   worker thread standing in for the agent pool, then ask that worker whether
   it still has `*held*` bound: deterministic, no GC or pool reuse involved."
  [start-task]
  (let [worker (java.util.concurrent.Executors/newSingleThreadExecutor)
        original clojure.lang.Agent/soloExecutor]
    (try
      (set-agent-send-off-executor! worker)
      (binding [*held* :bound] @(start-task))
      (.get (.submit worker ^java.util.concurrent.Callable
                     #(contains? (get-thread-bindings) #'*held*)))
      (finally
        (set-agent-send-off-executor! original)
        (.shutdown worker)))))

(deftest a-finished-future-drops-what-it-was-bound-to
  (is (false? (worker-holds-after? #(threads/future (assert (= :bound *held*)))))
      "the worker holds nothing once the task ended")
  (is (true? (worker-holds-after? #(future (assert (= :bound *held*)))))
      "clojure.core/future, by contrast, leaves the task's bindings on the worker"))

(deftest a-future-queued-by-its-own-worker-drops-its-bindings
  ;; a task that starts a future on the same single worker: it runs later, on
  ;; the same thread, and must not leave the bindings behind either
  (is (false? (worker-holds-after?
               #(threads/future
                  (binding [*held* :nested] (threads/future (assert (= :nested *held*)))))))))

(deftest a-future-run-later-by-its-caller-keeps-the-callers-bindings
  ;; evaluation-test queues the task and runs it itself on the calling thread
  (let [queued (promise)]
    (with-redefs [clojure.core/future-call (fn [f] (deliver queued f) (promise))]
      (binding [*held* :outer]
        (threads/future (assert (= :outer *held*)))
        (binding [*held* :inner]
          (@queued)
          (is (= :inner *held*) "the caller's own frame is restored"))
        (is (= :outer *held*))))))

(deftest a-future-run-inline-keeps-the-callers-bindings
  ;; an executor (or a test) may run the task on the calling thread
  (with-redefs [clojure.core/future-call (fn [f] (doto (promise) (deliver (f))))]
    (binding [*held* :outer]
      (is (= :outer @(threads/future *held*)))
      (is (= :outer *held*) "the caller's frame is untouched"))))
