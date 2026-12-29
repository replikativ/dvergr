(ns dvergr.intake.packages-test
  "What does not need the registries."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [dvergr.intake.packages :as packages]
            [muschel.fs.virtual :as virtual])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- project [files]
  {:fs (virtual/make files) :at "/work" :dir "/work" :opts {:commands ["python3" "npm"] :packages {}}
   :run! (fn [_ argv] (throw (ex-info "Nothing should run" {:argv argv})))})

(deftest what-a-project-asks-for
  (let [context (project {"/requirements.txt" "idna\n-e .\n" "/dev.requirements.txt" "pytest\n" "/deep" :dir "/deep/x.py" ""})
        wants (#'packages/python-wants (assoc context :dir "/work/deep"))]
    (is (= {"requirements.txt" "idna" "dev.requirements.txt" "pytest"} (:files wants)) "of the nearest directory above")
    (is (= "" (:dir wants)))
    (is (= (:key wants) (:key (#'packages/python-wants context))))
    (is (nil? (#'packages/node-wants context)))
    (is (= ["The packages of this project are not installed. To install them, run: pip install -r dev.requirements.txt"]
           (packages/hints context (packages/installed context) ["python3"])))
    (is (nil? (packages/hints context (packages/installed context) ["sh"])))))

(deftest packages-are-for-a-toolchain
  (with-redefs [packages/version (constantly "1")]
    (let [context (project {"/requirements.txt" "idna\n" "/package.json" "{}"})
          keys-of (fn [toolchain] (mapv #(:key (% (cond-> context toolchain (assoc-in [:opts :toolchain] toolchain)))) [#'packages/python-wants #'packages/node-wants]))]
      (is (= (keys-of "a") (keys-of "a")))
      (is (= 6 (count (set (mapcat keys-of [nil "a" "b"]))))))))

(deftest a-pyproject-that-could-not-be-read
  (with-redefs [packages/version (constantly "1")]
    (let [text (str "[project]\nname = \"x" (random-uuid) "\"") ran (atom 0)
          context (fn [exit said] (assoc (project {"/pyproject.toml" text})
                                         :run! (fn [{:keys [^java.io.OutputStream out]} _] (swap! ran inc) (.write out (.getBytes ^String said)) exit)))]
      (is (:unread? (#'packages/python-wants (context 126 ""))))
      (is (= 126 (:exit (packages/handle! (context 126 "") ["pip" "install" "-r" "requirements.txt"] nil nil))))
      (is (= {"pyproject.txt" "idna"} (:files (#'packages/python-wants (context 0 "idna")))) "is read by the next that can")
      (reset! ran 0)
      (is (= {"pyproject.txt" "idna"} (:files (#'packages/python-wants (context 126 "")))))
      (is (zero? @ran) "once"))))

(deftest installing-is-refused
  ;; Also on a machine without Node.
  (with-redefs [packages/version (constantly "1")]
    (let [context (project {"/package.json" "{}" "/requirements.txt" "idna"})
          exit #(:exit (packages/handle! context (packages/program %) nil nil))]
      (testing "for what the project does not ask for, and for what is no name of a package"
        (doseq [argv [["pip" "install" "requests"] ["pip3" "download" "idna"] ["python" "-m" "pip" "install" "idna"]
                      ["npm" "install" "https://example.com/x.tgz"] ["npm" "install" "../x"] ["npm" "i" "git+ssh://x"]
                      ["npm" "install" "x" "--registry=https://example.com"] ["npm" "ci"]]]
          (is (= 2 (exit argv)) argv)))
      (testing "where the room does not install packages"
        (is (= 126 (:exit (packages/handle! (update context :opts dissoc :packages) ["npm" "install"] nil nil)))))
      (testing "and other programs are left alone"
        (is (nil? (exit ["npm" "test"])))
        (is (nil? (exit ["python" "a.py"])))))))

(deftest what-is-installed-is-found
  (let [directory (.toFile (Files/createTempDirectory "packages-test" (make-array FileAttribute 0)))]
    (try
      (with-redefs [packages/version (constantly "1") packages/store (constantly directory)]
        (let [context (project {"/app/package.json" "{}" "/app/requirements.txt" "idna"})
              context (assoc context :dir "/work/app" :opts {:commands ["python3" "node"]})
              kept #(#'packages/kept %1 (%2 context))
              node (kept :node #'packages/node-wants) python (kept :python #'packages/python-wants)]
          (is (= {} (packages/directories (packages/installed context))))
          (run! #(#'packages/keep! (doto (io/file directory "installing" (.getName ^java.io.File %)) .mkdirs) %) [node python])
          (is (= "node_modules" (.getName node)) "Node packages find each other by this name")
          (is (= {"/packages/python" (str python) "/work/app/node_modules" (str node)}
                 (packages/directories (packages/installed context))))
          (testing "unless it is a link to elsewhere, which is not followed either"
            (let [work (doto (io/file directory "installing-2") .mkdirs) link (io/file work "python") secret (io/file directory "secret")]
              (spit secret "secret")
              (doseq [[^java.io.File l to] {link (io/file "nowhere") (io/file work "package.json") (.getAbsoluteFile secret)}]
                (Files/createSymbolicLink (.toPath l) (.toPath ^java.io.File to) (make-array FileAttribute 0)))
              (is (nil? (#'packages/read-installed work "package.json")))
              (is (thrown? clojure.lang.ExceptionInfo (#'packages/keep! link (io/file directory "python-x"))))
              (run! #(Files/delete (.toPath ^java.io.File %)) [link (io/file work "package.json") secret work])))
          (testing "and kept while it is used"
            (let [old (.getParentFile node)]
              (.setLastModified old 0)
              (packages/installed context)
              (#'packages/sweep!)
              (is (.isDirectory node))
              (.setLastModified old 0)
              (#'packages/sweep!)
              (is (not (.exists old)))))))
      (finally (run! io/delete-file (reverse (file-seq directory)))))))
