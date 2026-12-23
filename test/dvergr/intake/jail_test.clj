(ns dvergr.intake.jail-test
  "The syncs around a jailed program run outside the jail, over a directory the
   program could write to."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.intake.jail :as jail]
            [dvergr.test-support :as ts]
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

(defn- worktree [fs]
  (update-vals (#'jail/virtual-files fs) #(String. ^bytes % "UTF-8")))

(defn- with-worktree
  "Call `f` with a worktree, the directory of its mirror, and a directory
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
      (f (gfs/make conn) root outside)
      (finally
        (d/release conn)
        (d/delete-database config)
        (#'jail/delete-tree! base)))))

(deftest what-a-program-changed-comes-back
  (with-worktree
    (fn [fs root _]
      (write! fs "/a.txt" "a")
      (write! fs "/src/b.txt" "b")
      (write! fs "/gone.txt" "x")
      (let [base (jail/sync-in! fs root)]
        (is (= "b" (slurp (io/file root "src/b.txt"))))
        (spit (io/file root "a.txt") "A")
        (.delete (io/file root "gone.txt"))
        (.mkdirs (io/file root "out/deep"))
        (spit (io/file root "out/deep/c.txt") "c")
        (is (= {:written ["/a.txt" "/out/deep/c.txt"] :deleted ["/gone.txt"]}
               (jail/sync-out! fs root base)))
        (is (= {"/a.txt" "A" "/src/b.txt" "b" "/out/deep/c.txt" "c"} (worktree fs))))
      (testing "a file that cannot be read is not deleted"
        (let [base (jail/sync-in! fs root)]
          (.setReadable (io/file root "a.txt") false false)
          (is (= [] (:deleted (jail/sync-out! fs root base))))
          (.setReadable (io/file root "a.txt") true true)))
      (testing "a file becomes a directory and the other way round"
        (mfs/delete fs "/a.txt")
        (write! fs "/a.txt/inner" "i")
        (mfs/delete fs "/src/b.txt")
        (mfs/delete fs "/src")
        (write! fs "/src" "file")
        (jail/sync-in! fs root)
        (is (= "i" (slurp (io/file root "a.txt/inner"))))
        (is (= "file" (slurp (io/file root "src"))))))))

(deftest syncs-do-not-read-through-links
  (with-worktree
    (fn [fs root outside]
      (spit (io/file outside "secret.txt") "secret")
      (write! fs "/a.txt" "a")
      (let [base (jail/sync-in! fs root)]
        (link! (io/file root "file") (io/file outside "secret.txt"))
        (link! (io/file root "directory") outside)
        (link! (io/file root "loop") root)
        (.delete (io/file root "a.txt"))
        (link! (io/file root "a.txt") (io/file outside "secret.txt"))
        (is (= {:written [] :deleted ["/a.txt"]} (jail/sync-out! fs root base)))
        (is (= {} (worktree fs))))
      (testing "links stay for the next program"
        (jail/sync-in! fs root)
        (is (link? (io/file root "directory")))))))

(deftest syncs-do-not-write-through-links
  (with-worktree
    (fn [fs root outside]
      (spit (io/file outside "kept.txt") "kept")
      (jail/sync-in! fs root)
      (link! (io/file root "d") outside)
      (link! (io/file root "f") (io/file outside "kept.txt"))
      (link! (io/file root "new") (io/file outside "new.txt"))
      (write! fs "/d/kept.txt" "changed")
      (write! fs "/d/planted.txt" "planted")
      (write! fs "/f" "changed")
      (write! fs "/new" "planted")
      (jail/sync-in! fs root)
      (is (= ["kept.txt"] (vec (.list outside))))
      (is (= "kept" (slurp (io/file outside "kept.txt"))))
      (is (= "planted" (slurp (io/file root "d/planted.txt"))))
      (is (not (link? (io/file root "d"))))
      (testing "nor delete"
        (doseq [p ["/d/kept.txt" "/d/planted.txt" "/d"]] (mfs/delete fs p))
        (#'jail/delete-tree! (path (io/file root "d")))
        (link! (io/file root "d") outside)
        (jail/sync-in! fs root)
        (is (= "kept" (slurp (io/file outside "kept.txt"))))))))

(defn- jailed? []
  (try (zero? (:exit (shell/sh "bwrap" "--ro-bind" "/" "/" "--unshare-net" "--unshare-pid" "true")))
       (catch java.io.IOException _ false)))

(deftest a-program-in-the-jail
  ;; Needs bubblewrap, and a machine that allows user namespaces.
  (if-not (jailed?)
    (ts/skip! "no bubblewrap, or this host refuses unprivileged namespaces")
    (with-worktree
      (fn [fs root outside]
        (spit (io/file outside "secret.txt") "secret")
        (write! fs "/in.txt" "one\ntwo\n")
        (let [host (jail/host (jvm/make) fs (io/file (.getParentFile ^File root) "jail") {})
              run! (fn [script]
                     (let [out (host/-string-sink host)]
                       [((:wait (host/-spawn host {:cmd "sh" :args ["-c" script] :env {} :dir "/"
                                                   :out out :err out})))
                        (host/-sink->string host out)]))
              secret (str (io/file outside "secret.txt"))]
          (is (= 0 (first (run! "wc -l < in.txt > count.txt"))))
          (is (= "2" (str/trim (get (worktree fs) "/count.txt"))))
          (is (not= 0 (first (run! (str "cat " secret)))))
          (is (= 0 (first (run! (str "ln -s " secret " link")))))
          (is (= #{"/in.txt" "/count.txt"} (set (keys (worktree fs))))))))))
