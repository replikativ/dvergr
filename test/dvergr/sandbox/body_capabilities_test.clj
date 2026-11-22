(ns dvergr.sandbox.body-capabilities-test
  "Which sandbox capabilities agent code may call inside a task or spin body
   (port step 6c, Q-6c-6): those that block on outside I/O or start work
   are host operations and refuse there; reads of world-local state work."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.ns.io :as io]
            [org.replikativ.spindel.v2.core :as v2]))

(deftest blocking-capabilities-refuse-inside-a-body
  (let [w (rctx/world)
        i (sandbox/fork-for-session w)]
    (try
      (sandbox/setup-agent-namespaces! i w)
      (io/add-bash-ns! i {:spindel-ctx w})
      (let [in-body #(sandbox/eval-code i (str "(require '[org.replikativ.spindel.v2.core :refer [task]]) @(task " % ")")
                                        :timeout-ms 20000)]
        (doseq [code ["(babashka.process/shell \"echo hi\")"
                      "(dvergr.shell/run \"echo hi\")"
                      "(babashka.http-client/get \"https://example.org\")"
                      "(llm/call \"system\" \"content\")"]]
          (testing code
            (is (re-find #"host operation" (str (get-in (in-body code) [:error :message]))))))
        (testing "world-local reads still work in a body"
          (is (:success (in-body "(count (babashka.fs/list-dir \".\"))")))
          (is (:success (in-body "(env/keys)"))))
        (testing "at the top level the shell runs"
          (is (= "hi\n" (:value (sandbox/eval-code i "(:out (babashka.process/shell \"echo hi\"))"))))))
      (finally (v2/release-world! w)))))
