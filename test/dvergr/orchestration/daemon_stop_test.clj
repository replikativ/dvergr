(ns dvergr.orchestration.daemon-stop-test
  "Daemon stop with a stuck room (spec L7, Q4): the stuck room stays
   registered and reachable with the control world and the root discourse
   room; a later stop resumes its join."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.room.registry :as rreg]
            [dvergr.runtime.control :as control]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [dvergr.system.rooms :as srooms]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util.concurrent CountDownLatch]))

(defn- await-uninterruptibly! [^CountDownLatch gate interrupted]
  (loop []
    (when-not (try (.await gate) true
                   (catch InterruptedException _ (deliver interrupted true) false))
      (recur))))

(defn- stuck-room!
  "A registered room whose listener is in host work that ignores
   interruption until `gate` opens."
  [gate interrupted]
  (let [room (d/make-room {:id (keyword (str "stuck-" (random-uuid))) :ctx (rctx/world)})
        entered (promise)]
    (d/on-each-message room (fn [_] (deliver entered true) (await-uninterruptibly! gate interrupted)))
    (d/post! room (d/message :human nil "block" nil))
    (is (true? (deref entered 3000 ::timeout)))
    room))

(deftest stop-with-a-stuck-room-keeps-it-and-a-later-stop-resumes
  (let [gate (CountDownLatch. 1) interrupted (promise)
        ctl (control/create!)
        status (atom :running)
        root (d/make-room {:id (keyword (str "root-" (random-uuid))) :ctx (rctx/world)})
        dmn {:status status :control ctl :discourse-room root}]
    (try
      (rreg/set-discourse-root! root)
      (let [room (stuck-room! gate interrupted)
            result (daemon/stop! dmn {:deadline-ms 300})]
        (testing "the stop reports the stuck room"
          (is (= :stuck (:status result)))
          (is (= #{(:id room)} (set (keys (:rooms result)))))
          (is (true? (deref interrupted 1000 ::timeout)) "it was asked to stop")
          (is (= :stuck @status)))
        (testing "nothing a later stop needs is torn down"
          (is (identical? room (rreg/lookup (:id room))))
          (is (not (spindel/complete? (:ctx room))))
          (is (identical? ctl (control/current)) "the control world lives on")
          (is (not (spindel/complete? (:world ctl))))
          (is (identical? root (rreg/discourse-root))))
        (testing "a later stop resumes the join"
          (.countDown gate)
          (is (= :stopped (daemon/stop! dmn {:deadline-ms 5000})))
          (is (= :stopped @status))
          (is (nil? (rreg/lookup (:id room))))
          (is (spindel/complete? (:ctx room)))
          (is (nil? (control/current)))
          (is (spindel/complete? (:world ctl)))
          (is (nil? (rreg/discourse-root)))))
      (finally
        (.countDown gate)
        (when (identical? ctl (control/current)) (control/stop! ctl))
        (rreg/set-discourse-root! nil)
        (d/close-registered-rooms!)))))

(deftest abort-start-with-a-stuck-room-keeps-it-and-a-later-abort-resumes
  (let [gate (CountDownLatch. 1) interrupted (promise)
        ctl (control/create!)]
    (try
      (let [room (stuck-room! gate interrupted)
            result (daemon/abort-start! {:deadline-ms 300})]
        (is (= :stuck (:status result)))
        (is (= #{(:id room)} (set (keys (:rooms result)))))
        (is (identical? room (rreg/lookup (:id room))))
        (is (identical? ctl (control/current)))
        (.countDown gate)
        (is (= :aborted (daemon/abort-start! {:deadline-ms 5000})))
        (is (nil? (rreg/lookup (:id room))))
        (is (nil? (control/current))))
      (finally
        (.countDown gate)
        (when (identical? ctl (control/current)) (control/stop! ctl))
        (d/close-registered-rooms!)))))

(deftest stop-reports-a-room-registered-by-an-in-flight-close
  (let [ctl (control/create!)
        original (d/room :late-at-stop (rctx/world))
        late (atom nil)
        close! d/close-room!]
    (try
      (let [result (with-redefs [d/close-room!
                                 (fn [room opts]
                                   (let [result (close! room opts)]
                                     (when (and (identical? room original)
                                                (d/room-closed? original)
                                                (nil? @late))
                                       (reset! late (d/room (:id room) (rctx/world))))
                                     result))]
                     (daemon/abort-start! {:deadline-ms 5000}))]
        (is (= :stuck (:status result)))
        (is (contains? (:rooms result) (:id original)))
        (is (identical? @late (rreg/lookup (:id original))))
        (is (identical? ctl (control/current)))
        (is (= :aborted (daemon/abort-start! {:deadline-ms 5000})))
        (is (nil? (rreg/lookup (:id original)))))
      (finally
        (when @late (close! @late))
        (close! original)
        (when (identical? ctl (control/current)) (control/stop! ctl))))))

(deftest stop-keeps-the-stores-while-a-gc-sweep-runs-and-a-later-stop-resumes
  ;; the sweep outlives the stop's join of it (shortened here): nothing is
  ;; released under it, and the stop is resumable
  (let [ctl (control/create!)
        status (atom :running)
        dmn {:status status :control ctl}
        entered (promise) release (promise)
        releases (atom 0)]
    (try
      (with-redefs-fn
        {#'daemon/run-gc-sweep! (fn [_] (deliver entered true) (deref release 20000 nil))
         #'daemon/gc-join-ms 200
         #'srooms/release-room-stores! (fn [] (swap! releases inc))
         #'daemon/release-home! (fn [] nil)}
        (fn []
          (#'daemon/start-gc-loop! ctl {:interval-ms 60000})
          (is (true? (deref entered 5000 false)))
          (let [result (daemon/stop! dmn {:deadline-ms 1000})]
            (is (= {:status :stuck :ingress {:gc :running}} result))
            (is (= :stuck @status))
            (is (zero? @releases) "no store released under the sweep")
            (is (identical? ctl (control/current))))
          (deliver release true)
          (is (= :stopped (daemon/stop! dmn {:deadline-ms 5000})))
          (is (= 1 @releases))
          (is (nil? (control/current)))))
      (finally
        (deliver release true)
        (when (identical? ctl (control/current)) (control/stop! ctl))))))

(deftest stop-is-stuck-until-the-control-world-completes
  (let [ctl (control/create!)
        status (atom :running)
        dmn {:status status :control ctl}
        entered (promise) release (promise)
        home-released (atom 0)
        real-stop control/stop!]
    (try
      ;; control-world work that outlives the control stop's wait (shortened)
      (binding [spindel/*world* (:world ctl)]
        (spindel/task (host/uninterrupted (deliver entered true) (deref release 20000 nil))))
      (is (true? (deref entered 5000 false)))
      (with-redefs-fn
        {#'control/stop! (fn [c] (real-stop c 200))
         #'daemon/release-home! (fn [] (swap! home-released inc))}
        (fn []
          (is (= {:status :stuck :control :running} (daemon/stop! dmn {:deadline-ms 1000})))
          (is (zero? @home-released) "the home stays claimed")
          (is (identical? ctl (control/current)) "no second plane can start")
          (deliver release true)
          (is (= :stopped (daemon/stop! dmn {:deadline-ms 5000})))
          (is (= 1 @home-released))
          (is (nil? (control/current)))))
      (finally
        (deliver release true)
        (when (identical? ctl (control/current)) (control/stop! ctl))))))
