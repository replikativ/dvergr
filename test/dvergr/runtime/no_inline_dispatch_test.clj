(ns dvergr.runtime.no-inline-dispatch-test
  "Room lifecycle and room-scope work driven from a thread in
   `v2/without-inline-turns` (spec H2, Z#79), as evaluations and SCI programs
   are: bounded joins decide, never zero-timeout snapshots; an abandoned
   spawn request leaves no unowned task."
  (:require [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as rctx]
            [org.replikativ.spindel.v2.core :as v2]))

(deftest a-refused-merge-from-a-no-inline-thread-is-refused-for-its-reason
  ;; F5: the stop joins the fork's runtime with a bounded close; before, a
  ;; zero-timeout snapshot after it read "running" and the merge was refused
  ;; :stuck instead of by its precheck
  (let [parent (d/room (keyword (str "no-inline-merge-" (random-uuid))) (rctx/world))
        fork (d/fork-room parent {:isolation :ctx})]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused for the test"
                            (v2/no-inline
                             (d/merge-room parent fork {:precheck #(throw (ex-info "refused for the test" {}))}))))
      (finally
        (when-not (d/room-closed? fork) (d/discard fork))
        (d/close-room! parent)))))

(deftest a-none-fork-closed-from-a-no-inline-thread-closes
  (let [parent (d/room (keyword (str "no-inline-close-" (random-uuid))) (rctx/world))
        fork (d/fork-room parent {:isolation :none})]
    (try
      (is (nil? (v2/no-inline (d/close-room! fork))) "joined, not stuck")
      (finally (d/close-room! parent)))))

