(ns dvergr.sandbox.workspace-ownership-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.prompt :as prompt]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.workspace :as workspace]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.substrate.git :as git]
            [dvergr.substrate.paths :as paths]
            [dvergr.tools :as tools]
            [org.replikativ.spindel.core :as spindel]))

(deftest an-explicit-project-does-not-become-another-worlds-default
  (let [home (fs/create-temp-dir)
        legacy (fs/file home "workspace")
        a (rctx/world)
        b (rctx/world)
        guide "private fixture instructions"
        render #(prompt/assemble-system-prompt "task" {:tools ["clojure_eval"]})]
    (try
      (with-redefs [paths/home (constantly (str home))]
        (testing "a fresh bare world computes without initializing a project"
          (spindel/with-world b
            (is (nil? (:cwd (tools/make-context {:execution-ctx b}))))
            (is (= 42 (:value (sandbox/eval-code (sandbox/create-base-ctx) "(+ 40 2)"))))
            (render)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #":repo-path" (git/create-git-system)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #":scope" (geschichte/create-system)))
            (is (not (fs/exists? legacy)))
            (is (not (fs/exists? (fs/file home "geschichte-workspace"))))))
        (testing "the operator can still explicitly open the legacy checkout"
          (fs/create-dirs legacy)
          (spindel/with-world a
            (binding [workspace/*workspace-dir* legacy]
              (let [ctx (tools/make-context {:execution-ctx a :cwd (str legacy)})]
                (tools/workspace-write! ctx "private_fixture.clj" "(ns private-fixture) (def answer 17)")
                (tools/workspace-write! ctx "AGENTS.md" guide))
              (is (= 17 (:value (sandbox/eval-code (sandbox/create-base-ctx)
                                                   "(require 'private-fixture) private-fixture/answer"))))
              (is (str/includes? (render) guide)))))
        (testing "a second world in the same home sees neither source nor instructions"
          (spindel/with-world b
            (is (false? (:success (sandbox/eval-code (sandbox/create-base-ctx)
                                                     "(require 'private-fixture)"))))
            (is (not (str/includes? (render) guide)))
            (is (thrown? clojure.lang.ExceptionInfo
                         (tools/workspace-write! (tools/make-context {:execution-ctx b}) "AGENTS.md" "overwritten")))
            (is (= guide (slurp (fs/file legacy "AGENTS.md")))))))
      (finally
        (spindel/release-world! a)
        (spindel/release-world! b)
        (fs/delete-tree home)))))
