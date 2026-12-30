(ns dvergr.intake.jail-test
  "The syncs around a jailed program run outside the jail, over a directory the
   program could write to."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.intake.jail :as jail]
            [dvergr.intake.packages :as packages]
            [dvergr.test-support :as ts]
            [dvergr.test-world :as tw]
            [dvergr.substrate.geschichte :as gs]
            [geschichte.repo :as repo]
            [muschel.fs :as mfs]
            [muschel.fs.geschichte :as gfs]
            [muschel.host :as host]
            [muschel.host.jvm :as jvm])
  (:import [java.io File]
           [java.nio.file Files LinkOption Path]
           [java.nio.file.attribute FileAttribute]))

(def ^:private no-attributes (make-array FileAttribute 0))

(defn- path ^Path [^File f] (.toPath f))

(defn- link! [^File at ^File target]
  (Files/createSymbolicLink (path at) (path target) no-attributes))

(defn- link? [^File f] (Files/isSymbolicLink (path f)))

(defn- write! [fs p text] (#'jail/write-virtual! fs p (.getBytes ^String text "UTF-8")))

(defn- worktree [{:keys [fs] :as project}]
  (into {} (for [p (keys (jail/tree project))] [p (String. ^bytes (mfs/read-bytes fs p) "UTF-8")])))

(defn- with-worktree
  "Call `f` with a worktree as a project, the directory of its mirror, and a directory
   outside of it whose path is longer than the mirror's."
  [f]
  (let [config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write
                :keep-history? true}
        _ (d/create-database config)
        conn (d/connect config)
        base (.toRealPath (Files/createTempDirectory "jail-test" no-attributes) (make-array LinkOption 0))
        root (io/file (.toFile base) "mirror")
        outside (io/file (.toFile base) (apply str "outside-" (repeat 40 "x")))]
    (try
      (repo/init! conn)
      (.mkdirs outside)
      (f {:fs (gfs/make conn) :conn conn :rules-of conn} root outside)
      (finally
        (d/release conn)
        (d/delete-database config)
        (#'jail/delete-tree! base)))))

(deftest what-a-program-changed-comes-back
  (with-worktree
    (fn [{:keys [fs] :as project} root _]
      (write! fs "/a.txt" "a")
      (write! fs "/src/b.txt" "b")
      (write! fs "/gone.txt" "x")
      (let [base (jail/sync-in! project root nil)]
        (is (= "b" (slurp (io/file root "src/b.txt"))))
        (spit (io/file root "a.txt") "A")
        (.delete (io/file root "gone.txt"))
        (.mkdirs (io/file root "out/deep"))
        (spit (io/file root "out/deep/c.txt") "c")
        (is (= {:written ["/a.txt" "/out/deep/c.txt"] :deleted ["/gone.txt"] :left []}
               (jail/sync-out! project root base)))
        (is (= {"/a.txt" "A" "/src/b.txt" "b" "/out/deep/c.txt" "c"} (worktree project))))
      (testing "a file that cannot be read is not deleted"
        (let [base (jail/sync-in! project root nil)]
          (.setReadable (io/file root "a.txt") false false)
          (is (= [] (:deleted (jail/sync-out! project root base))))
          (.setReadable (io/file root "a.txt") true true)))
      (testing "a file becomes a directory and the other way round"
        (mfs/delete fs "/a.txt")
        (write! fs "/a.txt/inner" "i")
        (mfs/delete fs "/src/b.txt")
        (mfs/delete fs "/src")
        (write! fs "/src" "file")
        (jail/sync-in! project root nil)
        (is (= "i" (slurp (io/file root "a.txt/inner"))))
        (is (= "file" (slurp (io/file root "src"))))))))

(deftest syncs-do-not-read-through-links
  (with-worktree
    (fn [{:keys [fs] :as project} root outside]
      (spit (io/file outside "secret.txt") "secret")
      (write! fs "/a.txt" "a")
      (let [base (jail/sync-in! project root nil)]
        (link! (io/file root "file") (io/file outside "secret.txt"))
        (link! (io/file root "directory") outside)
        (link! (io/file root "loop") root)
        (.delete (io/file root "a.txt"))
        (link! (io/file root "a.txt") (io/file outside "secret.txt"))
        (is (= {:written [] :deleted ["/a.txt"] :left []} (jail/sync-out! project root base)))
        (is (= {} (worktree project))))
      (testing "links stay for the next program"
        (jail/sync-in! project root nil)
        (is (link? (io/file root "directory")))))))

(deftest syncs-do-not-write-through-links
  (with-worktree
    (fn [{:keys [fs] :as project} root outside]
      (spit (io/file outside "kept.txt") "kept")
      (jail/sync-in! project root nil)
      (link! (io/file root "d") outside)
      (link! (io/file root "f") (io/file outside "kept.txt"))
      (link! (io/file root "new") (io/file outside "new.txt"))
      (write! fs "/d/kept.txt" "changed")
      (write! fs "/d/planted.txt" "planted")
      (write! fs "/f" "changed")
      (write! fs "/new" "planted")
      (jail/sync-in! project root nil)
      (is (= ["kept.txt"] (vec (.list outside))))
      (is (= "kept" (slurp (io/file outside "kept.txt"))))
      (is (= "planted" (slurp (io/file root "d/planted.txt"))))
      (is (not (link? (io/file root "d"))))
      (testing "nor delete"
        (doseq [p ["/d/kept.txt" "/d/planted.txt" "/d"]] (mfs/delete fs p))
        (#'jail/delete-tree! (path (io/file root "d")))
        (link! (io/file root "d") outside)
        (jail/sync-in! project root nil)
        (is (= "kept" (slurp (io/file outside "kept.txt"))))))))

(defn- jailed? []
  (try (zero? (:exit (shell/sh "bwrap" "--ro-bind" "/" "/" "--unshare-net" "--unshare-pid" "true")))
       (catch java.io.IOException _ false)))

(deftest only-what-changed-is-written
  (with-worktree
    (fn [{:keys [fs] :as project} root _]
      (write! fs "/a.txt" "a")
      (write! fs "/b.txt" "b")
      (mfs/chmod fs "/b.txt" 0755)
      (let [known (jail/sync-in! project root nil)
            a (io/file root "a.txt")]
        (is (.canExecute (io/file root "b.txt")))
        (is (not (.canExecute a)))
        (.setLastModified a 1000000)
        (let [known (jail/sync-in! project root (assoc-in known ["/a.txt" :signature] (#'jail/signature (path a))))]
          (is (= 1000000 (.lastModified a)) "an unchanged file is left alone")
          (testing "unless a program changed it and that did not come back"
            (spit a "z")
            (jail/sync-in! project root known)
            (is (= "a" (slurp a)))))))))

(deftest what-a-build-makes-stays-in-the-mirror
  (with-worktree
    (fn [{:keys [fs] :as project} root _]
      (write! fs "/.gitignore" "*.log\n/out/\n")
      (write! fs "/target/kept.txt" "tracked")
      (let [known (jail/sync-in! project root nil)]
        (doseq [p ["a.log" "out/x" "web/node_modules/m/index.js" "target/classes/A.class" "result.txt"]]
          (spit (doto (io/file root p) io/make-parents) p))
        (spit (io/file root "target/kept.txt") "changed")
        (is (= {:written ["/result.txt" "/target/kept.txt"] :deleted [] :left []}
               (jail/sync-out! project root known)))
        (jail/sync-in! project root nil)
        (is (.exists (io/file root "web/node_modules/m/index.js")) "for the next program")
        (is (.exists (io/file root "a.log")))))))

(defn- jailed? []
  (try (zero? (:exit (shell/sh "bwrap" "--ro-bind" "/" "/" "--unshare-net" "--unshare-pid" "true")))
       (catch java.io.IOException _ false)))

(defn- shell
  "A function that runs a shell script in the jail and returns its exit code and
   what it printed."
  [{:keys [fs conn]} root settings]
  (let [host (jail/host (jvm/make) fs conn (io/file (.getParentFile ^File root) "jail") settings)]
    (fn [script & {:as opts}]
      (let [out (host/-string-sink host)]
        [((:wait (host/-spawn host (merge {:cmd "sh" :args ["-c" script] :dir "/" :out out :err out} opts))))
         (host/-sink->string host out)]))))

(deftest a-host-runs-the-programs-itself
  (with-worktree
    (fn [{:keys [fs] :as project} root _]
      (write! fs "/in.txt" "one")
      (let [asked (atom []) ended (atom [])
            settings {:commands ["sh"] :mem-max "1G" :on-exit #(swap! ended conj (:exit %))
                      :run (fn [{[[directory at]] :binds :as opts} argv]
                             (swap! asked conj [at (:mem-max opts) argv])
                             (spit (io/file directory "out.txt") (str (slurp (io/file directory "in.txt")) " two"))
                             3)}
            current (atom settings) run (shell project root current)]
        (testing "with the project's files, which come back, and its exit code"
          (is (= 3 (first (run "make it"))))
          (is (= [[jail/mount-at "1G" ["sh" "-c" "make it"]]] @asked))
          (is (= "one two" (get (worktree project) "/out.txt")))
          (is (= [3] @ended)))
        (testing "and it learns what the shell does not wait for"
          (let [seen (atom [])
                run (shell project root (atom {:commands ["sh"] :on-exit #(swap! seen conj (:background? %))
                                               :run (fn [opts _] (swap! seen conj (:background? opts)) 0)}))]
            (run "serve" :background? true)
            (run "serve")
            (is (= [true true false false] @seen))))
        (testing "and one that is alone, to install packages, when it has a way for that"
          (let [asked (atom nil) said #(second (run "install" :cmd "pip" :args ["install" "-r" "requirements.txt"]))]
            (write! fs "/requirements.txt" "idna")
            (with-redefs [jail/available? (delay false) packages/version (constantly "1")
                          packages/pip-wheel! (constantly (io/file root "pip.whl"))]
              (reset! current (assoc settings :packages {}))
              (is (str/includes? (said) "does not install packages"))
              (swap! current assoc :once (fn [{:keys [binds reads env]} argv] (reset! asked [(map second binds) (set (vals reads)) (some #{"install"} argv) (get env "HTTPS_PROXY")]) 7))
              (said)
              (is (= [["/install"] #{"/tools" "/wheels/pip.whl"} "install" "http://127.0.0.1:8899"] @asked)))))
        (testing "also on a host without bubblewrap"
          (with-redefs [jail/available? (delay false)]
            (is (= settings (jail/settings {} settings)))
            (is (nil? (jail/settings {} (dissoc settings :run))))))))))

(deftest a-program-in-the-jail
  ;; Needs bubblewrap, and a machine that allows user namespaces.
  (if-not (jailed?)
    (ts/skip! "no bubblewrap, or this host refuses unprivileged namespaces")
    (with-worktree
      (fn [{:keys [fs] :as project} root outside]
        (spit (io/file outside "secret.txt") "secret")
        (write! fs "/in.txt" "one\ntwo\n")
        (let [ended (atom [])
              settings (atom {:commands ["sh"] :on-exit #(swap! ended conj %)})
              run (shell project root settings)
              secret (str (io/file outside "secret.txt"))]
          (is (= 0 (first (run "wc -l < in.txt > count.txt"))))
          (is (= "2" (str/trim (get (worktree project) "/count.txt"))))
          (testing "what ran is told, with the tree it left"
            (is (= [{:command ["sh" "-c" "wc -l < in.txt > count.txt"] :exit 0 :system nil}]
                   (map #(dissoc % :tree :duration-ms :background?) @ended)))
            (is (= (update-vals (jail/tree (dissoc project :conn)) :id) (:tree (first @ended)))))
          (is (not= 0 (first (run (str "cat " secret)))))
          (is (= 0 (first (run (str "ln -s " secret " link")))))
          (is (= #{"/in.txt" "/count.txt"} (set (keys (worktree project)))))
          (testing "without the variables of this process"
            (let [given (System/getenv)
                  [_ printed] (run "env; cat /proc/1/environ | tr '\\0' '\\n'" :extra-env (assoc (into {} given) "MINE" "yes"))
                  there (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v]))) (str/split-lines printed))]
              (is (= "yes" (get there "MINE")))
              (is (= "/tmp" (get there "HOME")))
              (is (= #{} (set (remove #{"PATH" "HOME" "PWD" "LANG" "LC_ALL" "TZ" "TERM" "NO_COLOR" "SHLVL" "_" "XDG_RUNTIME_DIR" "DBUS_SESSION_BUS_ADDRESS"}
                                      (filter there (keys given))))))))
          (testing "without a network"
            (is (= "lo" (str/trim (second (run "ls /sys/class/net 2>/dev/null || tail -n +3 /proc/net/dev | cut -d: -f1 | tr -d ' '"))))))
          (testing "stopped when it takes too long"
            (swap! settings assoc :timeout-ms 300)
            (let [[exit printed] (run "sleep 60")]
              (is (= 124 exit))
              (is (str/includes? printed "Stopped after"))))
          (testing "and not at all once it is switched off"
            (reset! settings nil)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"switched off" (run "true")))))))))

(deftest private-workspace-preserves-ignore-rules
  (tw/with-room! {:systems {"room-repo-build" {:type :repo :files {".gitignore" "*.cache"
                                                                   "app/.gitignore" "!keep.cache"}}}}
    (fn [room]
      (let [fork (tw/fork! (:ctx room) {})
            ws (gs/current-workspace (:world fork))
            fs (gs/filesystem ws)
            project (#'jail/project-at fs ws "/app")]
        (try
          (let [skip? (#'jail/kept-out project)]
            (is (skip? "/app/data.cache"))
            (is (not (skip? "/app/keep.cache"))))
          (is (mfs/write-string! fs "/app/.gitignore" "!data.cache" false))
          (let [skip? (#'jail/kept-out project)]
            (is (not (skip? "/app/data.cache")))
            (is (skip? "/app/keep.cache")))
          (finally (tw/discard! fork)))))))
