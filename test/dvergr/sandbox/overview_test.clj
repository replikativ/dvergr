(ns dvergr.sandbox.overview-test
  "The sandbox exposes a drift-free overview of its integrated namespaces."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.sandbox :as sandbox]
            [sci.core :as sci]
            [dvergr.runtime.ctx :as runtime]
            [org.replikativ.spindel.core :as spindel]))

(deftest sandbox-overview-reflects-injected-namespaces
  (testing "the overview lists the capability primitives intakes compose over"
    (let [ec      (runtime/world)
          sci-ctx (sandbox/fork-for-session ec)]
      (try
        (sandbox/setup-agent-namespaces! sci-ctx ec)
        (let [data  (sandbox/ns-overview-data sci-ctx)
              by-ns (into {} (map (juxt :ns :fns)) data)]
          ;; Intakes now load as cloned-stdlib SOURCE via :load-fn (not pre-mounted),
          ;; so the overview reflects the native capability PRIMITIVES they compose over.
          ;; Borrowed surfaces are mounted under their real babashka/clojure names.
          (is (contains? by-ns "clojure.data.xml") "hardened xml under the real name")
          (is (some #{"parse-str"} (by-ns "clojure.data.xml")) "with the data.xml fns")
          (is (contains? by-ns "cheshire.core") "the real cheshire is mounted")
          (is (contains? by-ns "babashka.fs") "babashka.fs is mounted")
          (is (not (some #(= "clojure.core" (:ns %)) data)) "stock clojure nss hidden")
          (is (string? (sandbox/ns-overview-md sci-ctx))))
        (finally (spindel/release-world! ec))))))

(deftest user-has-the-repl-tools-and-keeps-its-own-definitions
  (let [ec      (runtime/world)
        sci-ctx (sandbox/fork-for-session ec)
        ev      #(:value (sandbox/eval-code sci-ctx %))]
    (try
      (spindel/with-world ec
        (sandbox/setup-agent-namespaces! sci-ctx ec)
        (is (re-find #"dvergr.agent/hire!" (ev "(doc dvergr.agent/hire!)")) "doc, as in a Clojure REPL")
        (is (re-find #"run-experiment!" (ev "(dir dvergr.agent)")))
        (is (re-find #"dvergr.agent" (ev "(help)")))
        (is (= [] (:vars (sandbox/sandbox-status sci-ctx))) "the tools are not the session's own defs")
        (ev "(defn help [] :mine)")
        (sandbox/setup-agent-namespaces! sci-ctx ec)
        (is (= :mine (ev "(help)")) "a rebind keeps a definition of one's own")
        (is (= ["help"] (:vars (sandbox/sandbox-status sci-ctx)))))
      (finally (spindel/release-world! ec)))))

(deftest a-later-run-keeps-a-variable-named-dir-after-the-first-run-retires
  (let [ec (runtime/world)]
    (try
      (spindel/with-world ec
        (let [base (sandbox/fork-for-session ec)
              first-run (sci/fork base)]
          (sandbox/setup-agent-namespaces! first-run ec)
          (sci/eval-string* first-run "(def dir \"project\")")
          (let [next-run (sci/fork first-run)]
            (sci/retire! first-run)
            (try
              (is (= ["dir"] (:vars (sandbox/sandbox-status next-run))))
              (sandbox/setup-agent-namespaces! next-run ec)
              (is (= "project" (sci/eval-string* next-run "dir")))
              (is (= ["dir"] (:vars (sandbox/sandbox-status next-run))))
              (finally (sci/retire! next-run))))))
      (finally (spindel/release-world! ec)))))
