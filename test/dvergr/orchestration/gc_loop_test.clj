(ns dvergr.orchestration.gc-loop-test
  "The storage GC loop is periodic host work: an owned task of the daemon's
   control world (spec-v2 O1a). Its stop cancels it and waits for a sweep in
   flight, which it does not interrupt."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.runtime.control :as control]))

(deftest the-gc-loop-is-a-control-world-task-whose-stop-waits-for-its-sweep
  (let [c (control/create!)
        entered (promise) release (promise)
        sweeps (atom 0) interrupted (atom false)]
    (try
      (with-redefs-fn
        {#'daemon/run-gc-sweep! (fn [_]
                                  (swap! sweeps inc)
                                  (deliver entered true)
                                  @release
                                  (reset! interrupted (Thread/interrupted)))}
        (fn []
          (#'daemon/start-gc-loop! c {:interval-ms 60000})
          (is (true? (deref entered 5000 false)) "the boot sweep runs")
          (let [stopping (future (#'daemon/stop-gc-loop!) :stopped)]
            (is (= ::waiting (deref stopping 300 ::waiting)) "the stop waits for the sweep in flight")
            (deliver release true)
            (is (= :stopped (deref stopping 5000 ::timeout)))
            (is (false? @interrupted) "the sweep was not interrupted")
            (is (= 1 @sweeps) "no sweep after the stop"))))
      (finally
        (deliver release true)
        (is (true? (control/stop! c 5000)) "the control world completes")))))

(deftest the-control-worlds-stop-ends-the-loop
  (let [c (control/create!)
        sweeps (atom 0)]
    (with-redefs-fn
      {#'daemon/run-gc-sweep! (fn [_] (swap! sweeps inc))}
      (fn []
        (#'daemon/start-gc-loop! c {:interval-ms 20})
        (Thread/sleep 200)
        (is (true? (control/stop! c 5000)))
        (let [n @sweeps]
          (is (pos? n))
          (Thread/sleep 200)
          (is (= n @sweeps) "no sweep after the control world stopped")
          (#'daemon/stop-gc-loop!))))))
