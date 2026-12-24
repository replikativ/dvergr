(ns dvergr.tools.workspace-test
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [dvergr.principal :as principal]
            [dvergr.runtime.ctx :as runtime]
            [dvergr.substrate.git :as git]
            [dvergr.substrate.systems :as systems]
            [dvergr.tools :as tools]
            [muschel.fs :as mfs]
            [muschel.fs.mount :as mount]
            [muschel.fs.virtual :as virtual]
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

(def ^:private searched
  {"/README.md" "needle" "/user.clj" "needle" "/code/a.clj" "needle" "/code/src/b.clj" "needle" "/notes/c.md" "other"})

(defn- check-search
  "`found` answers the relative paths a tool names for its input."
  [found root]
  (testing "relative patterns"
    (are [pattern paths] (= paths (found "glob" {:pattern pattern}))
      "*.md"           #{"README.md"}
      "./*.md"         #{"README.md"}
      "README.md"      #{"README.md"}
      "code/*"         #{"code/a.clj" "code/src"}
      "code/**"        #{"code/a.clj" "code/src" "code/src/b.clj"}
      "**/*.clj"       #{"user.clj" "code/a.clj" "code/src/b.clj"}
      "code/**/b.clj"  #{"code/src/b.clj"}
      "code/**/a.clj"  #{"code/a.clj"}
      "**/*.{md,clj}"  #{"README.md" "user.clj" "code/a.clj" "code/src/b.clj" "notes/c.md"}
      "nothing/*"      #{}))
  (testing "absolute patterns"
    (are [pattern paths] (= paths (found "glob" {:pattern (str root pattern)}))
      "/*.md"     #{"README.md"}
      "/**/*.clj" #{"user.clj" "code/a.clj" "code/src/b.clj"}
      "/code/*"   #{"code/a.clj" "code/src"})))

(deftest search-a-mounted-workspace
  (let [child (virtual/make)
        filesystem (mount/make (virtual/make) {"/memories/m" child})
        _ (doseq [[path text] searched]
            (doseq [dir ["/code" "/code/src" "/notes"] :when (not (mfs/exists? child dir))] (mfs/mkdir child dir))
            (is (mfs/write-string! child path text false)))
        context (assoc (tools/make-context {:cwd "/memories/m" :principal principal/local-principal})
                       :filesystem filesystem)
        run #(let [result (tools/execute %1 %2 context)]
               (is (= :success (:type result)) (pr-str %2 result))
               result)
        found (fn [tool input]
                (let [{:keys [content metadata]} (run tool input)]
                  (if (zero? (or (:count metadata) (:matches metadata)))
                    #{}
                    (into #{} (map #(str/replace (first (str/split % #":")) #"^/memories/m/" ""))
                          (str/split-lines content)))))]
    (check-search found "/memories/m")
    (testing "paths keep the form of the pattern"
      (is (= "/memories/m/README.md" (:content (run "glob" {:pattern "/memories/m/*.md"}))))
      (is (= "/memories/m" (:content (run "glob" {:pattern "/memories/*"})))))
    (testing "an empty result says so"
      (is (= "No files match *.txt" (:content (run "glob" {:pattern "*.txt"})))))
    (testing "a grep filter without a directory applies at any depth"
      (are [glob paths] (= paths (found "grep" (cond-> {:pattern "needle"} glob (assoc :glob glob))))
        nil              #{"README.md" "user.clj" "code/a.clj" "code/src/b.clj"}
        "*.clj"          #{"user.clj" "code/a.clj" "code/src/b.clj"}
        "code/*.clj"     #{"code/a.clj"}
        "/memories/m/**" #{"README.md" "user.clj" "code/a.clj" "code/src/b.clj"}))))

(deftest search-a-host-workspace
  (let [root (fs/canonicalize (fs/create-temp-dir {:prefix "dvergr-host-search-"}))
        context (tools/make-context {:cwd (str root) :principal principal/local-principal})
        found (fn [tool input]
                (let [{:keys [type content metadata] :as result} (tools/execute tool input context)]
                  (is (= :success type) (pr-str input result))
                  (if (zero? (:count metadata))
                    #{}
                    (into #{} (map #(str (fs/relativize root %))) (str/split-lines content)))))]
    (try
      (doseq [[path text] searched]
        (let [file (fs/file (str root path))]
          (fs/create-dirs (fs/parent file))
          (spit file text)))
      (check-search found (str root))
      (testing "a pattern cannot reach outside the workspace"
        (doseq [pattern ["/etc/*" "../*" "code/../../*"]]
          (is (= :error (:type (tools/execute "glob" {:pattern pattern} context))) pattern)))
      (finally (fs/delete-tree root)))))
