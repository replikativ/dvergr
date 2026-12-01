(ns dvergr.substrate.spin-test
  "Cancellation releases tasks and computations that are parked on an await."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.runtime.ctx :as runtime]
            [org.replikativ.spindel.core :as spindel]))

(defn- cancelled? [task]
  (try
    (spindel/value task 5000 ::stranded)
    false
    (catch clojure.lang.ExceptionInfo error
      (spindel/cancelled? error))))

(defn- await-park! [w reached-await]
  (is (true? (deref reached-await 5000 false)))
  ;; Run a subsequent turn so the body has suspended before the host acts.
  (let [marker (binding [spindel/*world* w] (spindel/task :parked))]
    (is (= :parked (spindel/value marker 5000 ::stranded)))))

(deftest a-task-cancelled-at-an-await-joins-without-resuming
  (let [w (runtime/world)
        pending (spindel/deferred w)
        parked (promise)
        exited (promise)
        task (binding [spindel/*world* w]
               (spindel/task
                (try
                  (deliver parked true)
                  (spindel/await pending)
                  (deliver exited :resumed)
                  (finally (deliver exited :unwound)))))]
    (try
      (await-park! w parked)
      (spindel/cancel-task! task)
      (is (cancelled? task))
      (is (true? (spindel/await-joined task 5000 false)))
      (spindel/deliver! pending :late)
      (is (= :unwound (deref exited 5000 ::stranded)))
      (finally (spindel/release-world! w)))))

(deftest cancelling-a-parent-withdraws-its-childs-second-await
  (let [w (runtime/world)
        first-input (spindel/deferred w)
        second-input (spindel/deferred w)
        first-await (promise)
        second-await (promise)
        exited (promise)
        child (binding [spindel/*world* w]
                (spindel/spin
                 (try
                   (deliver first-await true)
                   (spindel/await first-input)
                   (deliver second-await true)
                   (spindel/await second-input)
                   (deliver exited :resumed)
                   (finally (deliver exited :unwound)))))
        parent (binding [spindel/*world* w] (spindel/task (spindel/await child)))]
    (try
      (await-park! w first-await)
      (spindel/deliver! first-input :first)
      (await-park! w second-await)
      (spindel/cancel-task! parent)
      (is (cancelled? parent))
      (is (true? (spindel/await-joined parent 5000 false)))
      (is (= :unwound (deref exited 5000 ::stranded)))
      (spindel/deliver! second-input :late)
      (finally (spindel/release-world! w)))))
