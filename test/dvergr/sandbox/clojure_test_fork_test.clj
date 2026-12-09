(ns dvergr.sandbox.clojure-test-fork-test
  "The vendored clojure.test works in a forked agent interpreter: its
   implementation Vars are shared by forks through SCI `:fork-fns`
   (0.15.60-replikativ.2 ignores fork-fn metadata)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [org.replikativ.spindel.core :as spindel]
            [sci.core :as sci]))

(deftest clojure-test-runs-in-a-forked-interpreter
  (let [w (rctx/world)
        p (sandbox/fork-for-session w)]
    (try
      (sci/eval-string* p "(ns forked.suite (:require [clojure.test :refer [deftest is use-fixtures]]))
                           (def seen (atom []))
                           (use-fixtures :each (fn [f] (swap! seen conj :fixture) (f)))
                           (deftest passes (is (= 1 1)))
                           (deftest fails (is (= 1 2)))")
      (let [child (sci/fork p)
            out (java.io.StringWriter.)
            counters (sci/binding [sci/out out]
                       (sci/eval-string* child "(binding [clojure.test/*test-out* *out*]
                                                  (clojure.test/run-tests 'forked.suite))"))]
        (is (= {:test 2 :pass 1 :fail 1} (select-keys counters [:test :pass :fail])))
        (is (= 2 (count (sci/eval-string* child "@forked.suite/seen"))) "fixtures ran in the fork")
        (is (str/includes? (str out) "FAIL in") "reported")
        (sci/retire! child))
      (finally (spindel/release-world! w)))))
