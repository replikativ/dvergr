(ns dvergr.scheduler.activation-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.scheduler.activation :as a]
            [dvergr.runtime.clock :as clock]))

(deftest anchored-and-bounded
  (let [start 1750000000000
        plan (a/start :desk :owner "id" :v1 start 60000 2)
        tick #(a/step %1 (+ start %2) (constantly true) (constantly :value))
        {:keys [occurrence plan]} (tick plan 190000)]
    (is (= 2 (:coalesced occurrence)))
    (is (= (+ start 180000) (:intended occurrence)))
    (is (= :value (:output occurrence)))
    (is (= 1 (:remaining plan)))
    (is (nil? (tick plan 190001)))
    (is (nil? (tick plan 0)))
    (let [last-plan (:plan (tick plan 240000))]
      (is (= :exhausted (:state last-plan)))
      (is (nil? (tick last-plan 500000)))
      (is (thrown? Exception (a/control last-plan :resume start))))))

(deftest control-and-revalidation
  (let [p (a/start :desk :owner "id" :v1 0 10 3)
        pause (a/control p :pause 5)
        resume (a/control pause :resume 101)
        calls (atom 0)
        tick #(a/step %1 %2 (constantly %3) (fn [] (swap! calls inc)))]
    (is (nil? (tick pause 100 true)))
    (is (= 111 (:next-fire resume)))
    (is (nil? (tick resume 110 true)))
    (is (nil? (tick (a/control resume :stop 110) 111 true)))
    (is (= :held (get-in (tick resume 111 false) [:plan :state])))
    (is (zero? @calls))
    (is (= (get-in (tick p 10 true) [:occurrence :id])
           (get-in (tick p 19 true) [:occurrence :id])))
    (is (not (clock/wall-clock-room? {:meta (atom {:forked-from :desk})})))
    (is (not (clock/wall-clock-room? {:meta (atom {:run-world? true})})))))
