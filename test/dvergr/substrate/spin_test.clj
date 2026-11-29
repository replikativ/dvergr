(ns dvergr.substrate.spin-test
  "Cancellation releases tasks and computations that are parked on an await."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.runtime.ctx :as runtime]
            [org.replikativ.spindel.v2.core :as v2]))

(defn- cancelled? [task]
  (try
    (v2/value task 5000 ::stranded)
    false
    (catch clojure.lang.ExceptionInfo error
      (v2/cancelled? error))))

(deftest a-task-cancelled-at-an-await-joins-without-resuming
  (let [w (runtime/world)
        pending (v2/deferred w)
        parked (promise)
        exited (promise)
        task (binding [v2/*world* w]
               (v2/task
                (try
                  (deliver parked true)
                  (v2/await pending)
                  (deliver exited :resumed)
                  (finally (deliver exited :unwound)))))]
    (try
      (is (true? (deref parked 5000 false)))
      (v2/cancel-task! task)
      (is (cancelled? task))
      (is (true? (v2/await-joined task 5000 false)))
      (v2/deliver! pending :late)
      (is (= :unwound (deref exited 5000 ::stranded)))
      (finally (v2/release-world! w)))))

(deftest cancelling-a-parent-withdraws-its-childs-second-await
  (let [w (runtime/world)
        first-input (v2/deferred w)
        second-input (v2/deferred w)
        first-await (promise)
        second-await (promise)
        exited (promise)
        child (binding [v2/*world* w]
                (v2/spin
                 (try
                   (deliver first-await true)
                   (v2/await first-input)
                   (deliver second-await true)
                   (v2/await second-input)
                   (deliver exited :resumed)
                   (finally (deliver exited :unwound)))))
        parent (binding [v2/*world* w] (v2/task (v2/await child)))]
    (try
      (is (true? (deref first-await 5000 false)))
      (v2/deliver! first-input :first)
      (is (true? (deref second-await 5000 false)))
      (v2/cancel-task! parent)
      (is (cancelled? parent))
      (is (true? (v2/await-joined parent 5000 false)))
      (is (= :unwound (deref exited 5000 ::stranded)))
      (v2/deliver! second-input :late)
      (finally (v2/release-world! w)))))
