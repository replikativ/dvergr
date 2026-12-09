(ns dvergr.system.mail-sync-test
  "The background IMAP pull is an owned task of the daemon's control world
   (spec-v2 O1a, F1), not a scheduled thread: the control world's stop, or
   `stop-sync!`, cancels and joins it. A sync in flight is not interrupted
   (store writes): the join waits for it."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.runtime.control :as control]
            [dvergr.system.mail :as mail]
            [org.replikativ.spindel.core :as spindel]))

(defn- wait-until [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 10) (recur))))))

(defn- slow-sync
  "A `sync!` stub that counts its calls, takes 300 ms (as an IMAP pull with
   its store writes does) and counts the calls that ran to their end and
   those interrupted."
  [calls finished interrupted]
  (fn [_ & _]
    (swap! calls inc)
    (try (Thread/sleep 300) (swap! finished inc)
         (catch InterruptedException e (swap! interrupted inc) (throw e)))))

(deftest mail-sync-stops-with-the-control-world
  (let [calls (atom 0) finished (atom 0) interrupted (atom 0)
        c (control/create!)]
    (try
      (with-redefs [mail/sync! (slow-sync calls finished interrupted)]
        (let [h (mail/start-sync! :test-account 20)]
          (is (some? h) "started as a task")
          (is (wait-until #(pos? @calls) 5000) "it syncs after its interval")
          (is (true? (control/stop! c 5000)) "the control world completes")
          (is (true? (spindel/await-joined h 1000 false)) "the sync task joined")
          (is (zero? @interrupted) "the sync in flight was not interrupted")
          (is (= @calls @finished) "it ran to its end before the join")
          (let [n @calls]
            (Thread/sleep 200)
            (is (= n @calls) "nothing syncs after the stop"))))
      (finally
        (mail/stop-sync! 1000)
        (control/stop! c 1000)))))

(deftest stop-sync-cancels-and-joins-the-loop
  (let [calls (atom 0) finished (atom 0) interrupted (atom 0)
        c (control/create!)]
    (try
      (with-redefs [mail/sync! (slow-sync calls finished interrupted)]
        (let [h (mail/start-sync! :test-account 20)]
          (is (wait-until #(pos? @calls) 5000))
          (is (true? (mail/stop-sync! 5000)) "joined")
          (is (true? (spindel/await-joined h 5000 false)))
          (is (zero? @interrupted) "not interrupted")
          (is (= @calls @finished) "the sync in flight finished first")
          (is (true? (mail/stop-sync! 1000)) "stopping again does nothing")))
      (finally (control/stop! c 1000)))))

(deftest a-failed-sync-is-logged-and-the-loop-goes-on
  (let [calls (atom 0)
        c (control/create!)]
    (try
      (with-redefs [mail/sync! (fn [_ & _] (swap! calls inc) (throw (ex-info "imap down" {})))]
        (mail/start-sync! :test-account 20)
        (is (wait-until #(>= @calls 3) 5000) "it keeps syncing after failures"))
      (finally
        (mail/stop-sync! 1000)
        (control/stop! c 1000)))))

(deftest without-a-daemon-nothing-syncs
  (is (nil? (control/current)))
  (is (nil? (mail/start-sync! :test-account 20))))
