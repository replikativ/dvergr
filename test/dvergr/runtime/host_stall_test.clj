(ns dvergr.runtime.host-stall-test
  "A stream's stall bound is an owned timer task racing the work that reads
   it (spec-v2 K5): on a stall the work is cancelled, its `on-cancel!` closes
   the stream, and it joins with the task that raced it."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.host-scope :as host-scope]
            [org.replikativ.spindel.core :as spindel]))

(defn- silent-stream
  "An input stream that sends nothing until closed (as an HTTP response body
   whose provider went quiet); closing it fails the blocked read."
  [closed]
  (proxy [java.io.InputStream] []
    (read ([] (deref closed) (throw (java.io.IOException. "closed")))
      ([_ _ _] (deref closed) (throw (java.io.IOException. "closed"))))
    (close [] (deliver closed true))))

(defn- in-world [f]
  (let [w (rctx/world)]
    (try (binding [spindel/*world* w] (f))
         (finally
           (spindel/release-world! w)
           (is (true? (spindel/await-complete w 5000 false)) "the world completes")))))

(defn- outcome
  "The task's value, or the data of its error."
  [t]
  (try (spindel/value t 10000 ::timeout)
       (catch clojure.lang.ExceptionInfo e (assoc (ex-data e) :message (ex-message e)))))

(deftest a-stalled-stream-cancels-its-work-which-joins
  (in-world
   (fn []
     (let [closed (promise)
           returned (promise)
           in (silent-stream closed)
           t (spindel/task
              (host/stall-bounded
               (host-scope/on-cancel! #(.close in))
               (host-scope/watch-stream! {:stall-ms 300 :data {:provider :test}})
               (try (.read in)
                    (finally (deliver returned true)))))
           r (outcome t)]
       (is (= ::host/stalled (:type r)) (pr-str r))
       (is (= 300 (:stall-ms r)))
       (is (= :test (:provider r)) "the arm's data is in the error")
       (is (true? (spindel/await-joined t 5000 false)) "the task joins")
       (is (realized? closed) "the stream was closed")
       (is (realized? returned) "the work returned before the join")))))

(deftest a-stream-that-makes-progress-is-not-stalled
  (in-world
   (fn []
     (let [t (spindel/task
              (host/stall-bounded
               (host-scope/watch-stream! {:stall-ms 400})
               (dotimes [_ 8] (Thread/sleep 150) (host-scope/progress!))
               (host-scope/unwatch-stream!)
               ;; nothing armed: a long pause (a tool running) is no stall
               (Thread/sleep 1200)
               :done))]
       (is (= :done (outcome t)))
       (is (true? (spindel/await-joined t 5000 false)))))))

(deftest a-soft-stop-runs-once-while-the-stream-is-silent
  (in-world
   (fn []
     (let [closed (promise)
           stop? (atom false)
           stops (atom 0)
           in (silent-stream closed)
           t (spindel/task
              (host/stall-bounded
               (host-scope/watch-stream! {:stall-ms 60000
                                          :stop? #(deref stop?)
                                          :stop! #(do (swap! stops inc) (.close in))})
               (try (.read in) :read
                    (catch java.io.IOException _ :stopped))))]
       (Thread/sleep 200)
       (reset! stop? true)
       (is (= :stopped (outcome t)) "the work ends as its stop makes it")
       (is (= 1 @stops))
       (is (realized? closed))))))

(deftest stall-bounded-work-is-cancelled-with-its-owner
  (in-world
   (fn []
     (let [closed (promise)
           in (silent-stream closed)
           started (promise)
           t (spindel/task
              (host/stall-bounded
               (host-scope/on-cancel! #(.close in))
               (host-scope/watch-stream! {:stall-ms 60000})
               (deliver started true)
               (.read in)))]
       (is (true? (deref started 5000 false)))
       (spindel/cancel-task! t)
       (is (true? (spindel/await-joined t 5000 false)) "the timer and the work joined")
       (is (realized? closed))))))

(deftest outside-stall-bounded-work-the-watch-is-a-no-op
  (testing "host code that arms with no watch bound"
    (is (nil? (host-scope/watch-stream! {:stall-ms 1})))
    (is (nil? (host-scope/progress!)))
    (is (nil? (host-scope/unwatch-stream!)))))

(def ^:dynamic *conveyed* nil)

(deftest host-executor-conveys-the-callers-bindings
  (binding [*conveyed* :caller]
    (is (= :caller @(host-scope/submit! #(do (set! *conveyed* :task) :caller))))
    (is (= :caller *conveyed*) "a set! in the task stays in the task"))
  (let [seen (promise)]
    (binding [*conveyed* :caller] (host-scope/settle! #(deliver seen *conveyed*)))
    (is (nil? (deref seen 5000 ::timeout)) "settle! runs with no bindings")))
