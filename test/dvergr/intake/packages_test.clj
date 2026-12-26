(ns dvergr.intake.packages-test
  "What does not need the registries. They are reached only through the proxy, so
   that it refuses everything else matters most."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.intake.packages :as packages]
            [muschel.fs.virtual :as virtual])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels SocketChannel]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- answer
  "The first line that the proxy answers to `request`."
  [file request]
  (with-open [channel (SocketChannel/open StandardProtocolFamily/UNIX)]
    (.connect channel (UnixDomainSocketAddress/of (.toPath (io/file file))))
    (doto (Channels/newOutputStream channel) (.write (.getBytes ^String request "UTF-8")) .flush)
    (.shutdownOutput channel)
    (first (str/split-lines (slurp (Channels/newInputStream channel))))))

(deftest the-proxy-leads-to-the-registries-only
  (let [directory (.toFile (Files/createTempDirectory "packages-test" (make-array FileAttribute 0)))
        file (io/file directory "proxy")]
    (try
      (#'packages/with-proxy file #{"pypi.org"}
                             (fn []
                               (doseq [request ["CONNECT example.com:443 HTTP/1.1\r\n\r\n"
                                                "CONNECT pypi.org:80 HTTP/1.1\r\n\r\n"
                                                "CONNECT pypi.org.example.com:443 HTTP/1.1\r\n\r\n"
                                                "CONNECT 127.0.0.1:443 HTTP/1.1\r\nHost: pypi.org\r\n\r\n"
                                                "GET http://pypi.org/ HTTP/1.1\r\n\r\n"]]
                                 (is (= "HTTP/1.1 403 Forbidden" (answer file request)) request))))
      (finally (run! io/delete-file (reverse (file-seq directory)))))))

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
