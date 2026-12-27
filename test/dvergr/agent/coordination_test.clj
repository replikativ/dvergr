(ns dvergr.agent.coordination-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.coordination :as c]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as sp]))

(deftest posting-before-visibility-and-bounds
  (let [box (c/inbox)
        send! #(c/post! nil :a nil :b box :note % nil)]
    (with-redefs [d/post! (fn [_ _] (throw (ex-info "store failed" {})))]
      (is (thrown-with-msg? Exception #"store failed" (send! "lost")))
      (is (nil? (c/take-note! box))))
    (with-redefs [d/post! (fn [_ msg] msg)]
      (is (thrown? Exception (send! " ")))
      (is (thrown? Exception (send! (apply str (repeat 1025 "a")))))
      (dotimes [i 16] (is (uuid? (send! (str "note " i)))))
      (is (re-find #"(?s)note 0.*note 15" (c/take-note! box)))
      (is (nil? (c/take-note! box)))
      (is (thrown? Exception (send! "overflow"))))))

(deftest one-answer-to-the-current-question
  (let [w (rctx/world) child (c/inbox) lead (c/inbox)
        ask #(c/post! nil :child child :lead lead :ask "Why?" nil)
        answer #(c/post! nil :lead lead :child child :reply "Because." %)]
    (try
      (sp/with-world w
        (with-redefs [d/post! (fn [_ msg] msg)]
          (let [id (ask)]
            (is (thrown? Exception (ask)))
            (is (thrown? Exception (answer (random-uuid))))
            (is (uuid? (answer id)))
            (is (thrown? Exception (answer id)))
            (c/finish-question! child)
            (is (re-find #"Because" (c/take-note! child))))
          (let [id (ask)]
            (c/finish-question! child)
            (is (re-find #"expired-question" (c/take-note! child)))
            (ask)
            (is (thrown? Exception (answer id)))
            (is (nil? (c/take-note! child))))))
      (finally (sp/release-world! w)))))

(deftest unrelated-runs-cannot-exchange-messages
  (let [room (d/make-room {:id :test-mail :ctx (rctx/world) :store (memory/make)})
        start (fn [] (:run/id (run/start! room :same (random-uuid) nil
                                          {:native-controls {:run-inbox (c/inbox)}})))
        a (start) b (start)]
    (try
      (is (thrown? Exception (run/run-inbox room a b)))
      (is (thrown? Exception (run/run-inbox room a :parent)))
      (is (thrown? Exception (run/run-inbox room a a)))
      (finally
        (run/finish! a :completed)
        (run/finish! b :completed)
        (d/close-room! room)))))

(deftest progress-does-not-answer-a-question
  (let [w (rctx/world) child (c/inbox) lead (c/inbox)]
    (try
      (sp/with-world w
        (with-redefs [d/post! (fn [_ msg] msg)]
          (let [question (c/post! nil :child child :lead lead :ask "Which count?" nil)
                ready (get-in @child [:question :ready])]
            (c/post! nil :lead lead :child child :note "Working" nil)
            (is (= :pending (sp/value (sp/timeout ready 10 :pending) 5000 :stalled)))
            (c/post! nil :lead lead :child child :reply "63" question)
            (is (= true (sp/value ready 5000 :stalled)))
            (c/finish-question! child)
            (is (re-find #"(?s)Working.*63" (c/take-note! child))))))
      (finally (sp/release-world! w)))))

(deftest sci-readers-share-a-position-without-consuming-it
  (let [w (rctx/world) box (c/inbox :sci)]
    (try
      (sp/with-world w
        (with-redefs [d/post! (fn [_ msg] msg)]
          (let [a (c/message-at box 0)
                b (c/message-at box 0)]
            (is (= :timeout (sp/value (sp/timeout a 10 :timeout) 5000 :stalled)))
            (is (nil? (c/take-note! box)))
            (let [id (c/post! nil :a nil :b box :note "63" nil)
                  first-message (sp/value b 5000 :stalled)]
              (is (= {:from-run :a :to-run :b :message-id id :text "63"} first-message))
              (is (= first-message (sp/value (c/message-at box 0) 5000 :stalled)))
              (is (thrown? Exception (sp/value (c/message-at box 2) 5000 :stalled)))
              (is (thrown? Exception (sp/value (c/message-at box -1) 5000 :stalled)))))))
      (finally (sp/release-world! w)))))
