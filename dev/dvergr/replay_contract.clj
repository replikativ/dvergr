(ns dvergr.replay-contract
  "Opt-in shared-ID replay contract. Run via Simmis scripts/room-contracts.sh replay."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.effects :as effects])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(deftest concurrent-readers-claim-distinct-answers
  (let [effect {:effect :fs/read :resource {:path "fixture"}}
        k (effects/effect-key effect)
        answers [(byte-array [1]) (byte-array [2])]
        id (effects/replay! (mapv #(hash-map :key k :value %) answers))
        boundary (constantly {:handlers (effects/handlers [[:replay {:id id}]])})
        read! #(effects/perform! boundary effect
                                 (fn [] (throw (AssertionError. "Replay reached the world"))))
        both (CountDownLatch. 2)]
    (try
      ;; Only the interleaving hook accesses internals. Pause both proposed
      ;; first pops before CAS. The validator never changes or rejects data.
      (set-validator! (#'effects/state id)
                      (fn [proposed]
                        (when (= 1 (count (get proposed k)))
                          (.countDown both)
                          (when-not (.await both 3 TimeUnit/SECONDS)
                            (throw (ex-info "Could not force competing replay claims" {}))))
                        true))
      (let [calls (mapv (fn [_] (future (read!))) (range 2))]
        (try
          (let [results (mapv #(deref % 6000 ::timeout) calls)]
            (is (zero? (.getCount both)) "Both readers reached the contested transition")
            (is (every? bytes? results))
            (when (every? bytes? results)
              (is (= [[1] [2]] (sort (map vec results))))
              (doseq [result results] (aset-byte result 0 (byte 0)))
              (is (= [[1] [2]] (mapv vec answers)) "Answers own their byte arrays")))
          (finally (doseq [call calls] (future-cancel call)))))
      (is (= :effect/replay-divergence
             (try (read!) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
      (finally (effects/release! id)))))
