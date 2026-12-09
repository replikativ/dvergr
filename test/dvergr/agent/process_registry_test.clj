(ns dvergr.agent.process-registry-test
  "The process registry is the world's: a world that ran a tracked process
   (every clojure_eval registers one) is collected once it completes."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.agent.process :as proc]
            [dvergr.chat.context :as cc]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]))

(defn- completed-world-ref [register?]
  (let [w (rctx/world)
        c (cc/create-chat-context {:with-sci? false :execution-context w :db-conn nil})]
    (when register? (proc/complete! (proc/register! c {:description "x"})))
    (cc/close-chat! c)
    (spindel/release-world! w)
    (spindel/await-complete w 5000 nil)
    (java.lang.ref.WeakReference. w)))

(deftest a-completed-world-with-processes-is-collected
  (let [with (doall (repeatedly 4 #(completed-world-ref true)))
        without (doall (repeatedly 4 #(completed-world-ref false)))
        alive #(count (filter (fn [^java.lang.ref.WeakReference r] (.get r)) %))]
    (loop [n 0]
      (when (and (< n 20) (pos? (+ (alive with) (alive without))))
        (System/gc) (Thread/sleep 100) (recur (inc n))))
    (is (zero? (alive without)) "the reference case: nothing else retains a completed world")
    (is (zero? (alive with)) "nor does the process registry")))
