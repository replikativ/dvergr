(ns dvergr.runtime.multicast-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]))

(deftest one-durable-envelope-reaches-every-selected-inbox-once
  (let [room (d/make-room {:ctx (rctx/world) :id (keyword (str "multicast-" (random-uuid)))
                           :store (memory/make)})
        message (d/with-recipients (d/message :human nil "work") [:a :b :a])
        seen (atom {})
        labels [:a :b :outsider nil :typed]
        barriers (zipmap labels (repeatedly promise))
        subs (mapv #(bus/subscribe! (:bus room)
                                    (if (= :typed %) [:type :user/message] [:to %])) labels)
        readers (binding [spindel/*world* (:ctx room)]
                  (mapv (fn [[label sub]]
                          (spindel/task
                           (loop [p (:position sub)]
                             (when-let [[msg more] (spindel/await p)]
                               (cond
                                 (= (:id message) (:id msg)) (swap! seen update label (fnil conj []) msg)
                                 (= "barrier" (:content msg)) (deliver (get barriers label) true))
                               (recur more)))))
                        (map vector labels subs)))]
    (try
      (let [posted (d/post! room message)]
        (d/post! room message)
        (d/post! room (d/with-recipients message [:outsider]))
        ;; Each FIFO inbox observes a barrier after both posts. Negative
        ;; assertions do not depend on sleeping for an assumed delivery time.
        (doseq [target [:a :b :outsider nil]]
          (d/post! room (d/message :human target "barrier")))
        (doseq [barrier (vals barriers)]
          (is (true? (deref barrier 10000 ::timeout))))
        (is (= #{:a :b} (get-in message [:metadata :dvergr/recipients])))
        (is (= [posted] (get @seen :a)))
        (is (= [posted] (get @seen :b)))
        (is (= [posted] (get @seen :typed)))
        (is (empty? (get @seen :outsider)))
        (is (empty? (get @seen nil)))
        (is (= 1 (count (filter #(= (:id message) (:id %)) (d/messages room)))))
        (is (= 1 (count (filter #(= (:id message) (:id %)) (bus/log (:bus room)))))))
      (finally
        (doseq [r readers] (spindel/cancel-task! r))
        (d/close-room! room)))))

(deftest malformed-multicast-is-refused-before-durability
  (let [room (d/make-room {:ctx (rctx/world) :id (keyword (str "bad-multicast-" (random-uuid)))
                           :store (memory/make)})]
    (try
      (doseq [targets [#{} #{:a nil} [:a :b] "a" #{:a "b"}]]
        (is (thrown? clojure.lang.ExceptionInfo
                     (d/post! room (d/message :human nil "bad" nil
                                              {:dvergr/recipients targets})))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (d/post! room (d/message :human :a "ambiguous" nil
                                            {:dvergr/recipients #{:b}}))))
      (is (empty? (d/messages room)))
      (is (empty? (bus/log (:bus room))))
      (finally (d/close-room! room)))))

(deftest a-routing-view-is-a-value
  ;; Views keep no mutable cursor: two readers of one position read the same
  ;; elements (realized once, shared), and reading consumes nothing.
  (let [b (bus/create-bus {:ctx (rctx/world)})
        message {:to nil :metadata {:dvergr/recipients #{:a :b}}}
        a-view (:position (bus/subscribe! b [:to :a]))
        b-view (:position (bus/subscribe! b [:to :b]))]
    (bus/post! b message)
    (bus/post! b {:to :a :content "only a"})
    (let [[first-a rest-a] (spindel/value a-view 1000 ::timeout)
          [again _] (spindel/value a-view 1000 ::timeout)
          [first-b _] (spindel/value b-view 1000 ::timeout)]
      (is (= first-a again first-b) "the same envelope, read twice and by both")
      (is (= (:id first-a) (:id (first (bus/log b)))))
      (is (= "only a" (:content (first (spindel/value rest-a 1000 ::timeout))))))))
