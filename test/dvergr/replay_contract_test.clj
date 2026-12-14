(ns dvergr.replay-contract-test
  "Replay claim order and ownership of recorded answers."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.effects :as effects])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- race-readers [answers]
  (let [effect {:effect :fs/read :resource {:path "fixture"}}
        k (effects/effect-key effect)
        id (effects/replay! (mapv #(hash-map :key k :value %) answers))
        boundary (constantly {:handlers (effects/handlers [[:replay {:id id}]])})
        read! #(try (effects/perform! boundary effect
                                      (fn [] (throw (AssertionError. "Replay reached the world"))))
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))
        both (CountDownLatch. 2)]
    (try
      ;; Only the interleaving hook accesses internals. Pause both proposed
      ;; first pops before CAS. A timeout invalidates the test.
      (set-validator! (#'effects/state id)
                      (fn [proposed]
                        (when (= (dec (count answers)) (count (get proposed k)))
                          (.countDown both)
                          (when-not (.await both 3 TimeUnit/SECONDS)
                            (throw (ex-info "Could not force competing replay claims" {}))))
                        true))
      (let [calls (mapv (fn [_] (future (read!))) (range 2))]
        (try
          (let [results (mapv #(deref % 6000 ::timeout) calls)]
            (is (zero? (.getCount both)) "Both readers reached the contested transition")
            (is (= :effect/replay-divergence (read!)))
            results)
          (finally (doseq [call calls] (future-cancel call)))))
      (finally (effects/release! id)))))

(deftest concurrent-readers-claim-distinct-answers
  (let [answers [(byte-array [1]) (byte-array [2])]
        results (race-readers answers)]
    (is (every? bytes? results))
    (when (every? bytes? results)
      (is (= [[1] [2]] (sort (map vec results))))
      (doseq [result results] (aset-byte result 0 (byte 0)))
      (is (= [[1] [2]] (mapv vec answers)) "Answers own their byte arrays"))))

(deftest only-one-reader-can-claim-the-last-answer
  (is (= #{"last" :effect/replay-divergence} (set (race-readers ["last"])))))

(deftest a-replayed-error-consumes-only-its-own-entry
  (let [a {:effect :fs/read :resource {:path "a"}}
        b {:effect :fs/read :resource {:path "b"}}
        id (effects/replay! [{:key (effects/effect-key a) :error "absent"}
                             {:key (effects/effect-key b) :value "other"}
                             {:key (effects/effect-key a) :value "created"}])
        boundary (constantly {:handlers (effects/handlers [[:replay {:id id}]])})
        read! #(try (effects/perform! boundary % (fn [] (throw (AssertionError. "Unexpected IO"))))
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))]
    (try
      (is (= [:effect/replayed-error "created" :effect/replay-divergence "other"]
             (mapv read! [a a a b])))
      (finally (effects/release! id)))))
