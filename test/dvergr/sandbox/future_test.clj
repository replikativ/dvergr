(ns dvergr.sandbox.future-test
  "`future` in agent SCI (port step 6c, Q-6c-2): an owned task offloading
   its body."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [org.replikativ.spindel.v2.core :as v2]
            [sci.core :as sci]))

(defn- ev [i code] (let [r (sandbox/eval-code i code :timeout-ms 20000)]
                     (if (:success r) (:value r) [:error (get-in r [:error :message])])))

(deftest a-future-is-an-owned-task
  (let [w (rctx/world)
        i (sandbox/fork-for-session w)]
    ;; Thread is not in the sandbox's classes: a host sleep
    (sci/intern i (sci/create-ns 'user nil) 'nap (fn [ms] (Thread/sleep (long ms))))
    (try
      (testing "the Clojure surface"
        (is (= [3 true true false] (ev i "(let [f (future (+ 1 2))] [@f (future? f) (future-done? f) (future-cancelled? f)])")))
        (is (= :timeout (ev i "(deref (future (nap 5000)) 50 :timeout)")))
        (is (= [true true] (ev i "(let [f (future (nap 60000))]
                                   (future-cancel f)
                                   (loop [n 0] (when (and (not (future-done? f)) (< n 100)) (nap 50) (recur (inc n))))
                                   [(future-cancelled? f) (future-done? f)])"))))
      (testing "deref inside a body is refused: await the task"
        (is (re-find #"(?i)deref inside a body"
                     (str (ev i "(require '[org.replikativ.spindel.v2.core :refer [task]]) @(task @(future 1))")))))
      (testing "a future started at the top level stops when its world is released"
        (let [stopped (promise)]
          (sci/intern i (sci/create-ns 'user nil) 'stopped! #(deliver stopped true))
          (ev i "(def f (future (try (nap 60000) (finally (stopped!)))))")
          (Thread/sleep 100)
          (v2/release-world! w)
          (is (true? (deref stopped 5000 false)) "the offload was interrupted")))
      (finally (v2/release-world! w)))))
