(ns dvergr.runtime.no-inline-dispatch-test
  "Room lifecycle and room-scope work driven from a thread in
   `spindel/without-inline-turns` (spec H2, Z#79), as evaluations and SCI programs
   are: bounded joins decide, never zero-timeout snapshots; an abandoned
   spawn request leaves no unowned task."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.core :as spindel]))

(deftest a-refused-merge-from-a-no-inline-thread-is-refused-for-its-reason
  ;; F5: the stop joins the fork's runtime with a bounded close; before, a
  ;; zero-timeout snapshot after it read "running" and the merge was refused
  ;; :stuck instead of by its precheck
  (let [parent (d/room (keyword (str "no-inline-merge-" (random-uuid))) (rctx/world))
        fork (d/fork-room parent {:isolation :ctx})]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused for the test"
                            (spindel/without-inline-turns (fn []
                                                            (d/merge-room parent fork {:precheck #(throw (ex-info "refused for the test" {}))})))))
      (finally
        (when-not (d/room-closed? fork) (d/discard fork))
        (d/close-room! parent)))))

(deftest a-none-fork-closed-from-a-no-inline-thread-closes
  (let [parent (d/room (keyword (str "no-inline-close-" (random-uuid))) (rctx/world))
        fork (d/fork-room parent {:isolation :none})]
    (try
      (is (nil? (spindel/without-inline-turns (fn [] (d/close-room! fork)))) "joined, not stuck")
      (finally (d/close-room! parent)))))

(deftest an-interrupted-spawn-request-leaves-no-unowned-task
  ;; a no-inline caller waits for the owner to run its request; interrupted
  ;; there, its task must not run on unowned
  (let [room (d/room (keyword (str "no-inline-spawn-" (random-uuid))) (rctx/world))
        created (promise)
        outcome (promise)]
    (try
      (.interrupt (Thread/currentThread))
      (is (thrown? InterruptedException
                   (spindel/without-inline-turns (fn []
                                                   (d/spawn-in! room #(let [t (spindel/task (spindel/sleep 60000) :ran)]
                                                                        (deliver created t)
                                                                        t))))))
      (Thread/interrupted)
      (let [t (deref created 5000 nil)]
        (is (some? t) "the owner ran the request")
        (deliver outcome (try (spindel/value t 5000 ::timeout)
                              (catch clojure.lang.ExceptionInfo e (if (spindel/cancelled? e) ::cancelled e))))
        (is (= ::cancelled @outcome) "and cancelled the task nobody holds"))
      (finally
        (Thread/interrupted)
        (d/close-room! room)))))
