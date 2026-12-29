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

(deftest shell-honours-its-options
  (let [w (rctx/world)
        _ (ts/register-repository! w "repo")
        i (sandbox/fork-for-session w)]
    (try
      (sandbox/setup-agent-namespaces! i w)
      (io/add-bash-ns! i {:spindel-ctx w})
      (let [run #(sandbox/eval-code i (str "(require '[babashka.process :as p]) " %) :timeout-ms 20000)
            out #(:value (run (str "(:out " % ")")))]
        (run "(babashka.fs/create-dirs \"a b\") (spit \"a b/it's.txt\" \"found\\n\")")
        (testing "a command runs in the directory asked for, and only that command"
          (is (= "it's.txt\n" (out "(p/shell {:dir \"a b\" :out :string} \"ls\")")))
          (is (= "1:found\n" (out "(p/shell {:dir \"a b\" :continue true} \"grep -n found *  # all\")")))
          (is (= (out "(p/shell \"pwd\")") (out "(do (p/shell {:dir \"a b\"} \"ls\") (p/shell \"pwd\"))"))))
        (testing "a directory that is not there is an error"
          (is (= [1 ""] (:value (run "((juxt :exit :out) (p/shell {:dir \"none\"} \"echo hi\"))")))))
        (testing "words after the command are one argument each"
          (is (= "found\n" (out "(p/shell \"cat\" \"a b/it's.txt\")")))
          (is (= "found\n" (out "(p/sh [\"cat\" \"it's.txt\"] {:dir \"a b\"})"))))
        (testing "variables and input"
          (is (= "x'y\n" (out "(p/shell {:extra-env {\"WHO\" \"x'y\"}} \"echo $WHO\")")))
          (is (= "\n" (out "(p/shell \"echo $WHO\")")))
          (is (= "ä\n" (out "(p/shell {:in \"ä\\n\"} \"cat\")")))
          (is (= "0\n" (out "(p/shell {:extra-env {\"GIT_TERMINAL_PROMPT\" \"1\"}} \"echo $GIT_TERMINAL_PROMPT\")")))
          (is (= "" (out "(p/shell \"cat\")"))))
        (testing "what has no effect here is refused"
          (doseq [opts ["{:dir false}" "{:extra-env {\"a b\" \"v\"}}" "{:env {}}" "{:out :inherit}" "{:shutdown nil}" "{:in :inherit}"]]
            (is (re-find #"shell has no" (str (get-in (run (str "(p/shell " opts " \"echo hi\")")) [:error :message]))) opts)))
        (testing "options in the middle are not silently dropped"
          (is (get-in (run "(p/shell \"echo\" {:dir \"a b\"} \"hi\")") [:error :message])))
        (testing "a text as a regular expression"
          (is (= ["a.b"] (:value (run "(re-seq (java.util.regex.Pattern/compile (java.util.regex.Pattern/quote \"a.b\")) \"a.b acb\")"))))))
      (finally (spindel/release-world! w)))))
