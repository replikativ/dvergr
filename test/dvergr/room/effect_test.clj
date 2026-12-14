(ns dvergr.room.effect-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.effects :as effects]
            [dvergr.room.effect :as effect]
            [dvergr.runtime.ctx :as ctx]
            [org.replikativ.spindel.core :as sp]))

(sp/defeffect ask [[value] _]
  (effect/operation :assess value))

(defn- start [world x]
  (sp/with-world world (sp/task (ask x))))

(defn- install [w f]
  (effect/install! w {:room :desk :actor :clerk :operations {:assess {:invoke f}}}))

(deftest exact-world-policy-and-receipts
  (let [w (ctx/world)
        calls (atom [])
        sink (install w #(do (swap! calls conj %) :ok))]
    (try
      (is (= :ok (sp/value (start w :original) 5000 nil)))
      (effects/install-world! w [[:read-only]])
      (is (thrown-with-msg? Exception #"read-only" (sp/value (start w :restricted) 5000 nil)))
      (is (= [:original] @calls))
      (is (= [:allowed :denied] (mapv :decision @sink)))
      (is (= {:agent :clerk :room :desk} (:subject (first @sink))))
      (effect/revoke! w)
      (is (thrown-with-msg? Exception #"denied" (sp/value (start w :closed) 5000 nil)))
      (finally (effect/revoke! w) (sp/release-world! w)))))

(deftest cancellation-joins-the-native-handler
  (let [w (ctx/world) entered (promise) interrupted (promise) release (promise)
        accepted (promise)
        slow (fn [_]
               (deliver entered true)
               (loop []
                 (when-not (try @release (catch InterruptedException _ (deliver interrupted true) false))
                   (recur)))
               :late)
        _ (effect/install! w {:room :desk :actor :clerk
                              :operations {:assess {:invoke slow :accept! #(deliver accepted %)}}})
        task (start w :work)]
    (try
      (is (true? (deref entered 5000 false)))
      (sp/cancel-task! task)
      (is (true? (deref interrupted 5000 false)))
      (is (false? (sp/await-joined task 50 false)))
      (deliver release true)
      (is (true? (sp/await-joined task 5000 false)))
      (is (not (realized? accepted)))
      (finally (deliver release true) (effect/revoke! w) (sp/release-world! w)))))

(deftest replacing-an-installation-fences-an-in-flight-result
  (let [w (ctx/world) entered (promise) release (promise) accepted (atom [])]
    (try
      (effect/install! w {:room :desk :actor :clerk
                          :operations {:assess {:invoke (fn [_] (deliver entered true) @release)
                                                :accept! #(swap! accepted conj %)}}})
      (let [old (start w :first)]
        (is (true? (deref entered 5000 false)))
        (install w (constantly :replacement))
        (deliver release :late)
        (is (thrown-with-msg? Exception #"denied" (sp/value old 5000 nil)))
        (is (empty? @accepted))
        (is (= :replacement (sp/value (start w :second) 5000 nil))))
      (finally (deliver release true) (effect/close! w)))))

(deftest closing-a-world-waits-for-native-exit
  (let [w (ctx/world) entered (promise) release (promise) interrupted (promise)]
    (try
      (install w (fn [_]
                   (deliver entered true)
                   (loop []
                     (when-not (try @release (catch InterruptedException _ (deliver interrupted true) false))
                       (recur)))))
      (start w :work)
      (is (true? (deref entered 5000 false)))
      (let [closing (future (effect/close! w))]
        (is (true? (deref interrupted 5000 false)))
        (is (not (realized? closing)))
        (deliver release true)
        (is (true? (deref closing 5000 false))))
      (finally (deliver release true) (effect/close! w)))))

(deftest an-old-stream-cannot-deliver-to-a-new-installation
  (let [w (ctx/world)
        seen (atom [])
        install! #(effect/install! w {:room :desk :actor :clerk
                                      :operations {:assess {:invoke identity}}
                                      :output (fn [x] (swap! seen conj x))})]
    (try
      (install!)
      (let [ticket (effect/output-ticket w)]
        (install!)
        (sp/with-world w
          (is (thrown-with-msg? Exception #"Stale" (effect/emit! ticket :assess :old)))
          (effect/emit! (effect/output-ticket w) :assess :new))
        (is (= [:new] @seen)))
      (finally (effect/close! w)))))
