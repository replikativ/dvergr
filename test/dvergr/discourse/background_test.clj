(ns dvergr.discourse.background-test
  "A background task is a task in its room's scope (O1) with one deadline, a
   race inside it (K5); cancelling it cancels the task (K1) and its status is
   derived from its completion."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [dvergr.discourse.background :as bg]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]))

(defn- room [] (d/make-room {:id (keyword (str "bg-" (random-uuid))) :ctx (rctx/world)}))

(defn- await-status [h status ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond (= status ((:status h))) true
            (< deadline (System/currentTimeMillis)) ((:status h))
            :else (do (Thread/sleep 10) (recur))))))

(deftest a-background-task-notifies-on-completion
  (let [r (room)]
    (try
      (d/join r (d/echo :echo))
      (let [sub (bus/subscribe! (:bus r) [:to :human])
            h (bg/spawn-task! {:room r :agent :echo :task {:content "hi"} :notify :human})
            [m _] (spindel/value (:position sub) 5000 nil)]
        (is (= "echo: hi" (:content m)))
        (is (= :task-complete (get-in m [:metadata :notification/type])))
        (is (true? (await-status h :complete 5000)))
        (is (empty? (bg/list-tasks r)) "a joined task leaves the registry"))
      (finally (is (nil? (d/close-room! r {:deadline-ms 5000})))))))

(deftest the-deadline-cancels-the-ask
  (let [r (room)]
    (try
      ;; a participant that never answers
      (d/join r (d/participant {:id :silent :on-message (fn [_ _] (spindel/task (spindel/await (spindel/deferred (spindel/current-world)))))}))
      (let [sub (bus/subscribe! (:bus r) [:to :human])
            h (bg/spawn-task! {:room r :agent :silent :task {:content "hi"} :notify :human :timeout-ms 100})
            [m _] (spindel/value (:position sub) 5000 nil)]
        (is (= "[timed out]" (:content m)))
        (is (true? (await-status h :failed 5000)))
        (is (not-any? #(re-find #"^:ask-" (str %)) (keys @(:participants r))) "the ask's asker is gone"))
      (finally (is (nil? (d/close-room! r {:deadline-ms 5000})))))))

(deftest cancelling-a-background-task-cancels-its-task
  (let [r (room)]
    (try
      (d/join r (d/participant {:id :silent :on-message (fn [_ _] (spindel/task (spindel/await (spindel/deferred (spindel/current-world)))))}))
      (let [h (bg/spawn-task! {:room r :agent :silent :task {:content "hi"} :notify :human})]
        (is (= :running ((:status h))))
        (is (= 1 (count (bg/list-tasks r))))
        (is (true? (bg/cancel-task! r (:task-id h))))
        (is (true? (spindel/await-joined (:task h) 5000 false)))
        (is (true? (await-status h :cancelled 5000)))
        (is (empty? (bg/list-tasks r))))
      (finally (is (nil? (d/close-room! r {:deadline-ms 5000})))))))
