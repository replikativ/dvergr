(ns dvergr.tools.workspace-test
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.principal :as principal]
            [dvergr.runtime.ctx :as runtime]
            [dvergr.substrate.git :as git]
            [dvergr.substrate.systems :as systems]
            [dvergr.tools :as tools]
            [org.replikativ.spindel.core :as spindel]))

(deftest workspace-free-tool-context
  (let [world (runtime/world)]
    (try
      (spindel/assoc-in-world! world [:dvergr/run-id] (random-uuid))
      (let [context (tools/make-context {:execution-ctx world
                                         :principal principal/local-principal
                                         :isolation :native})]
        (is (nil? (:cwd context)))
        (testing "file tools require a workspace"
          (doseq [[tool input] [["read_file" {:path "README.md"}]
                                ["write_file" {:path "workspace-required.txt" :content "no"}]
                                ["glob" {:pattern "*.md"}]
                                ["grep" {:pattern "workspace"}]
                                ["clj_kondo" {:lint ["src"]}]]]
            (let [result (tools/execute tool input context)]
              (is (= :error (:type result)) tool)
              (is (str/includes? (str (:error result)) "requires a workspace") tool))))
        (testing "evaluation without file access still works"
          (is (= :success (:type (tools/execute "clojure_eval" {:code "(+ 1 2)"} context))))))
      (finally (spindel/release-world! world)))))

(deftest explicit-host-tool-workspace
  (let [root (fs/create-temp-dir {:prefix "dvergr-host-tools-"})
        context (tools/make-context {:cwd (str root) :principal principal/local-principal})]
    (try
      (is (= :success (:type (tools/execute "write_file" {:path "sample.txt" :content "workspace"} context))))
      (is (= "workspace" (:content (tools/execute "read_file" {:path "sample.txt"} context))))
      (is (= :success (:type (tools/execute "glob" {:pattern "*.txt"} context))))
      (is (= :success (:type (tools/execute "grep" {:pattern "workspace"} context))))
      (finally (fs/delete-tree root)))))

(deftest file-tools-name-workspace-paths-never-host-paths
  ;; what a tool returns is the model's observation and the Run's transcript:
  ;; on a host workspace, paths relative to it, not where it lives on the host
  (let [root (fs/create-temp-dir {:prefix "dvergr-host-paths-"})
        host (str (fs/canonicalize root))
        context (tools/make-context {:cwd (str root) :principal principal/local-principal})
        source "(ns demo)\n(defn answer [] 41)\n"
        results [(tools/execute "write_file" {:path "src/demo.clj" :content source} context)
                 (tools/execute "read_file" {:path "src/demo.clj"} context)
                 (tools/execute "edit_file" {:path (str host "/src/demo.clj") :old_string "41" :new_string "42"} context)
                 (tools/execute "clojure_edit" {:file_path (str host "/src/demo.clj") :form_type "defn"
                                                :form_name "answer" :operation "replace"
                                                :new_source "(defn answer [] 43)"} context)
                 (tools/execute "glob" {:pattern "**/*.clj"} context)]]
    (try
      (is (= [:success :success :success :success :success] (mapv :type results)) (pr-str results))
      (is (= "(ns demo)\n(defn answer [] 43)" (str/trim (slurp (str host "/src/demo.clj")))))
      (doseq [r results]
        (is (not (str/includes? (pr-str (:metadata r)) host)) (pr-str r)))
      (doseq [i [0 1 3 4]]
        (is (not (str/includes? (str (:content (results i))) host)) (pr-str (results i))))
      (is (= "src/demo.clj" (get-in results [0 :metadata :path])))
      (is (= (str "Wrote " (count source) " bytes to src/demo.clj") (:content (results 0))))
      (is (= "src/demo.clj" (get-in results [1 :metadata :path])))
      (is (= "src/demo.clj" (get-in results [2 :metadata :path])))
      (is (= "src/demo.clj" (get-in results [3 :metadata :file])))
      (is (str/ends-with? (:content (results 3)) " in src/demo.clj"))
      (is (= "src/demo.clj" (:content (results 4))))
      (finally (fs/delete-tree root)))))

(deftest registered-native-tool-workspace
  (let [root (fs/create-temp-dir {:prefix "dvergr-native-tools-"})
        world (runtime/world)]
    (try
      (is (zero? (:exit (shell/sh "git" "init" "-q" "-b" "main" :dir (str root)))))
      (let [system (git/create-git-system :repo-path (str root) :worktrees-dir "worktrees"
                                          :system-name "native-tool-workspace")]
        (systems/register! world system :git)
        (let [context (tools/make-context {:execution-ctx world :principal principal/local-principal})]
          (is (= (str (fs/canonicalize root)) (str (:cwd context))))
          (is (= :success (:type (tools/execute "write_file" {:path "sample.txt" :content "native"} context))))
          (is (= "native" (slurp (fs/file root "sample.txt"))))))
      (finally
        (spindel/release-world! world)
        (fs/delete-tree root)))))
