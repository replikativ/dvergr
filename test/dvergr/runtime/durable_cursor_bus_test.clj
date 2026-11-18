(ns dvergr.runtime.durable-cursor-bus-test
  "Regression tests for the durable log (a v2 stream): durability before
   visibility, no loss and no redelivery (each reader sees each message
   once), history absorption never delivered, and post-order preservation.
   There is no pump and no cursor: an appended message is on the log, and
   a crash between durability and the append cannot redeliver anything."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.bus-test :refer [new-bus drain-into! wait-until]]))

(deftest durability-before-visibility
  (testing "the durable-append! hook runs synchronously inside post!,
          BEFORE the message is on the log or delivered anywhere; a
          throwing hook fails the post and nothing is half-delivered"
    (let [appended (atom [])
          b (new-bus {:durable-append! (fn [m] (swap! appended conj (:id m)))})
          got (atom [])
          sub (bus/subscribe! b [:to :x])]
      (drain-into! b sub got :content)
      (bus/post! b {:to :x :content "one"})
      ;; Synchronous: by the time post! returns, durability happened —
      ;; regardless of whether any delivery has run yet.
      (is (= 1 (count @appended)))
      (is (wait-until #(= ["one"] @got) 3000))
      ;; Failure inversion: a store failure fails the post loudly and the
      ;; message never becomes visible.
      (let [b2 (new-bus {:durable-append!
                         (fn [_] (throw (ex-info "store down" {})))})
            got2 (atom [])
            sub2 (bus/subscribe! b2 [:to :x])]
        (drain-into! b2 sub2 got2 :content)
        (is (thrown-with-msg? Exception #"store down"
                              (bus/post! b2 {:to :x :content "lost?"})))
        (is (empty? (bus/log b2)) "nothing on the log")
        (Thread/sleep 150)
        (is (empty? @got2) "nothing delivered"))
      (testing "legacy boolean failure also fails closed"
        (let [b3 (new-bus {:durable-append! (constantly false)})]
          (is (thrown-with-msg? Exception #"Durable bus append failed"
                                (bus/post! b3 {:to :x :content "lost?"})))
          (is (empty? (bus/log b3))))))))

(deftest durable-duplicate-is-not-visible-twice
  (testing "first-write-wins covers the live log and subscribers"
    (let [seen (atom #{})
          append! (fn [message]
                    (locking seen
                      (if (contains? @seen (:id message))
                        :duplicate
                        (do (swap! seen conj (:id message)) :inserted))))
          b (new-bus {:durable-append! append!})
          got (atom [])
          sub (bus/subscribe! b [:to :x])
          id (random-uuid)
          message {:id id :to :x :content "canonical"}]
      (drain-into! b sub got :content)
      (bus/post! b message)
      (bus/post! b message)
      (is (wait-until #(= ["canonical"] @got) 3000))
      (Thread/sleep 100)
      (is (= ["canonical"] @got)
          "projectors and external relays see only the winning post")
      (is (= [message] (bus/log b))))))

(deftest every-reader-sees-each-message-once
  (testing "readers consume nothing: two readers of one topic each see every
          message once, and a reader that starts later sees exactly the
          messages appended after its position"
    (let [b (new-bus {:durable-append! (fn [_] :inserted)})
          a1 (atom []) a2 (atom []) late (atom [])
          s1 (bus/subscribe! b [:to :x])
          s2 (bus/subscribe! b [:to :x])]
      (drain-into! b s1 a1 :content)
      (drain-into! b s2 a2 :content)
      (bus/post! b {:to :x :content "a"})
      (bus/post! b {:to :x :content "b"})
      (let [s3 (bus/subscribe! b [:to :x])]
        (drain-into! b s3 late :content)
        (bus/post! b {:to :x :content "c"}))
      (is (wait-until #(and (= 3 (count @a1)) (= 3 (count @a2)) (= 1 (count @late))) 3000))
      (Thread/sleep 100)
      (is (= ["a" "b" "c"] @a1 @a2) "no loss, no redelivery")
      (is (= ["c"] @late))
      (is (= ["a" "b" "c"] (mapv :content (bus/log b)))))))

(deftest history-absorption-never-delivered
  (testing "a bus's :history and append-log! put entries on the record without
          firing live readers; live posts still deliver"
    (let [b (new-bus {:history [{:to :x :content "seeded-1"}
                                {:to :x :content "seeded-2"}]})
          got (atom [])
          sub (bus/subscribe! b [:to :x])]
      (drain-into! b sub got :content)
      (bus/append-log! b [{:to :x :content "merged-1"}])
      (bus/post! b {:to :x :content "live"})
      (is (wait-until #(= ["live"] @got) 3000)
          "only the live post reached the subscriber")
      (Thread/sleep 150)
      (is (= ["live"] @got) "…and nothing else trickled in")
      (is (= ["seeded-1" "seeded-2" "merged-1" "live"]
             (mapv :content (bus/log b)))
          "the log shows the full record, history included"))))

(deftest post-order-preserved
  (testing "log order == post order == delivery order (the log is the
          serialization point, upstream of delivery)"
    (let [b (new-bus)
          got (atom [])
          sub (bus/subscribe! b [:to :x])
          n 50]
      (drain-into! b sub got :content)
      (dotimes [i n]
        (bus/post! b {:to :x :content i}))
      (is (wait-until #(= n (count @got)) 5000))
      (is (= (vec (range n)) @got) "delivered in post order")
      (is (= (vec (range n)) (mapv :content (bus/log b))) "logged in post order"))))
