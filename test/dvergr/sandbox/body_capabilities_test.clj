(ns dvergr.sandbox.body-capabilities-test
  "Which sandbox capabilities agent code may call inside a task or spin body
   (port step 6c, Q-6c-6): those that block on outside I/O or start work
   are host operations and refuse there; reads of world-local state work."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.ns.io :as io]
            [dvergr.test-support :as ts]
            [org.replikativ.spindel.core :as spindel]))

(deftest blocking-capabilities-refuse-inside-a-body
  (let [w (rctx/world)
        _ (ts/register-repository! w "repo")
        i (sandbox/fork-for-session w)]
    (try
      (sandbox/setup-agent-namespaces! i w)
      (io/add-bash-ns! i {:spindel-ctx w})
      (let [in-body #(sandbox/eval-code i (str "(require '[org.replikativ.spindel.core :refer [task]]) @(task " % ")")
                                        :timeout-ms 20000)]
        (doseq [code ["(babashka.process/shell \"echo hi\")"
                      "(dvergr.shell/run \"echo hi\")"
                      "(babashka.http-client/get \"https://example.org\")"
                      "(llm/call \"system\" \"content\")"]]
          (testing code
            (is (re-find #"host operation" (str (get-in (in-body code) [:error :message]))))))
        (testing "world-local reads still work in a body"
          (is (:success (in-body "(env/keys)"))))
        (testing "the managed filesystem and shell work at the top level"
          (is (= ["identity.txt"] (:value (sandbox/eval-code i "(babashka.fs/list-dir \".\")"))))
          (is (= "hi\n" (:value (sandbox/eval-code i "(:out (babashka.process/shell \"echo hi\"))"))))))
      (finally (spindel/release-world! w)))))

;; review 6c, finding 5: subprocesses (git and its hooks), IMAP, Maven
;; fetches and room lifecycle refuse inside a body too

(deftest more-host-operations-refuse-inside-a-body
  (let [w (rctx/world)
        _ (ts/register-repository! w "repo")
        i (sandbox/fork-for-session w)]
    (try
      (sandbox/setup-agent-namespaces! i w)
      (is (map? (:value (sandbox/eval-code i "(git/status)"))) "git runs at the top level")
      (let [in-body #(sandbox/eval-code i (str "(require '[org.replikativ.spindel.core :refer [task]]) @(task " % ")")
                                        :timeout-ms 20000)]
        (doseq [code ["(git/status)"
                      "(clojure.repl.deps/add-libs '{org.example/none {:mvn/version \"0.0.1\"}})"
                      "(clojure.repl.deps/sync-deps)"
                      "(dvergr.room/create! {:slug \"in-body\"})"
                      "(dvergr.room/delete! :nothing)"]]
          (testing code
            (is (re-find #"host operation|inside a spin body" (str (get-in (in-body code) [:error :message])))))))
      (finally (spindel/release-world! w)))))
