(ns dvergr.discourse.generation-test
  (:require [clojure.test :refer [deftest is testing]]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.discourse.generation :as gen]
            [dvergr.runtime.ctx :as rctx]))

(defn- await-ctx
  "Host read of a deferred in world `w`."
  [_w d]
  (spindel/value d 5000 ::timeout))

(deftest sync-handle-completes
  (let [c (rctx/world)
        h (gen/sync-handle c (fn [] (* 6 7)))]
    (is (= 42 (await-ctx c (:done h))))))

(deftest sync-handle-catches-throws
  (let [c (rctx/world)
        h (gen/sync-handle c (fn [] (throw (RuntimeException. "kaboom"))))
        v (await-ctx c (:done h))]
    (is (gen/error-result? v))
    (is (= "kaboom" (::gen/error v)))))

(deftest future-handle-runs-on-other-thread
  (let [c (rctx/world)
        captured-thread (atom nil)
        h (gen/future-handle c
                             (fn []
                               (reset! captured-thread (.getName (Thread/currentThread)))
                               :done))]
    (is (= :done (await-ctx c (:done h))))
    ;; Future ran on a thread distinct from the awaiter.
    (is (not= (.getName (Thread/currentThread)) @captured-thread))))

(deftest race-handles-picks-first
  (let [c (rctx/world)
        ;; sync wins because it delivers immediately; future sleeps 200ms.
        h (gen/race-handles c
                            (gen/sync-handle c (fn [] :fast))
                            (gen/future-handle c (fn [] (Thread/sleep 200) :slow)))]
    (is (= :fast (await-ctx c (:done h))))))

(deftest fallback-handle-recovers-on-error
  (let [c (rctx/world)
        h (gen/fallback-handle
           c
           (gen/sync-handle c (fn [] (throw (RuntimeException. "primary-fail"))))
           (fn [_err] (gen/sync-handle c (fn [] :secondary-ok))))]
    (is (= :secondary-ok (await-ctx c (:done h))))))

(deftest fallback-handle-skips-on-success
  (let [c (rctx/world)
        called-secondary? (atom false)
        h (gen/fallback-handle
           c
           (gen/sync-handle c (fn [] :primary-ok))
           (fn [_err]
             (reset! called-secondary? true)
             (gen/sync-handle c (fn [] :secondary))))]
    (is (= :primary-ok (await-ctx c (:done h))))
    (is (not @called-secondary?))))

(deftest external-handle-delivers-via-caller
  (let [c (rctx/world)
        d (spindel/deferred c)
        h (gen/external-handle d {})]
    ;; Caller (test) delivers manually.
    (future
      (Thread/sleep 30)
      (spindel/deliver! d :externally-decided))
    (is (= :externally-decided (await-ctx c (:done h))))))

(deftest a-cancelled-future-handle-always-completes
  (testing ":done is delivered whether cancel! wins before the body starts or interrupts it"
    (dotimes [_ 20]
      (let [c (rctx/world)
            h (gen/future-handle c (fn [] (deref (promise) 5000 :late)))]
        ((:cancel! h))
        (let [p (promise)]
          (future (deliver p (await-ctx c (:done h))))
          (is (gen/error-result? (deref p 2000 ::timeout))))))))

(deftest a-future-handle-made-in-a-body-is-the-callers-child
  ;; O1/K2: cancelling the caller cancels the call; the caller joins only once
  ;; the call's host work has exited (K3)
  (let [c (rctx/world)
        entered (promise) exited (atom false)
        caller (spindel/with-world c
                 (spindel/task
                  (let [h (gen/future-handle c (fn [] (deliver entered true)
                                                 (try (Thread/sleep 60000)
                                                      (finally (Thread/sleep 50) (reset! exited true)))))]
                    (spindel/await (:done h)))))]
    (is (true? (deref entered 5000 false)))
    (spindel/cancel-task! caller)
    (is (true? (spindel/await-joined caller 5000 false)))
    (is (true? @exited))
    (spindel/release-world! c)
    (is (true? (spindel/await-complete c 5000 false)))))

(deftest cancelling-fallback-does-not-start-recovery
  (let [w (rctx/world)
        primary-done (spindel/deferred w)
        recovered? (atom false)
        cancelled (promise)
        primary (gen/external-handle primary-done
                                     {:cancel! #(do (deliver cancelled true)
                                                    (spindel/deliver! primary-done {::gen/error "cancelled"}))})
        h (gen/fallback-handle w primary
                               (fn [_]
                                 (reset! recovered? true)
                                 (gen/sync-handle w (constantly :unexpected))))]
    (try
      ((:cancel! h))
      (is (true? (deref cancelled 2000 false)))
      (is (= {::gen/error "cancelled"} (await-ctx w (:done h))))
      (is (false? @recovered?))
      (finally (spindel/release-world! w)))))

(deftest cancelling-fallback-reaches-the-active-secondary
  (let [w (rctx/world)
        started (promise)
        cancelled (promise)
        primary (gen/sync-handle w (constantly {::gen/error "retry"}))
        h (gen/fallback-handle
           w primary
           (fn [_]
             (let [secondary (gen/external-handle (spindel/deferred w)
                                                  {:cancel! #(deliver cancelled true)})]
               (deliver started true)
               secondary)))]
    (try
      (is (true? (deref started 2000 false)))
      ((:cancel! h))
      (is (true? (deref cancelled 2000 false)))
      (is (= {::gen/error "cancelled"} (await-ctx w (:done h))))
      (finally (spindel/release-world! w)))))

(deftest fallback-recovery-errors-settle-the-handle
  (let [w (rctx/world)
        primary (gen/sync-handle w (constantly {::gen/error "retry"}))
        h (gen/fallback-handle w primary (fn [_] (throw (ex-info "failed recovery" {}))))]
    (try
      (is (= {::gen/error "failed recovery" ::gen/class "clojure.lang.ExceptionInfo"}
             (await-ctx w (:done h)))
          "the error result keeps the exception's class")
      (finally (spindel/release-world! w)))))
