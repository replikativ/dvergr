(ns dvergr.sandbox.fs-parity-test
  "The sandbox's `babashka.fs` against the library itself: the same code, on the
   same files, through the virtual workspace, a physical one, and the library."
  (:require [babashka.fs :as fs]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [dvergr.sandbox.ns.io :as io]
            [muschel.fs :as mfs]
            [muschel.fs.geschichte :as gfs]
            [sci.core :as sci])
  (:import [java.nio.file Path]))

(def ^:private files
  {"a.md" "one\ntwo\n" "b.txt" "bee" ".hidden" "h"
   "src/core.clj" "(ns core)" "src/deep/x.clj" "x" "src/deep/y.md" "y" "src/.dot/z.clj" "z"})

(defn- with-physical [f]
  (let [root (str (fs/canonicalize (fs/create-temp-dir)))]
    (try
      (doseq [[path content] files]
        (fs/create-dirs (fs/parent (fs/path root path)))
        (spit (str (fs/path root path)) content))
      (f root)
      (finally (fs/delete-tree root)))))

(defn- physical-context [root]
  (doto (sci/init {}) (io/add-fs-ns! :base-path root)))

(defn- with-virtual [f]
  (let [{:keys [close!] :as repo} (gfs/memory-repository! {:name (str "parity-" (random-uuid))})
        filesystem (gfs/make-root repo)
        ctx (sci/init {})]
    (try
      (io/add-fs-ns! ctx :filesystem filesystem)
      (doseq [[path content] files]
        (sci/eval-string* ctx (pr-str (list 'spit path content))))
      (f ctx filesystem)
      (finally (close!)))))

(defn- library-context [root]
  (sci/init {:namespaces {'babashka.fs (into {} (keep (fn [[sym v]] (when-not (:macro (meta v)) [sym @v])))
                                             (ns-publics 'babashka.fs))
                          'clojure.core {'slurp slurp 'spit spit}}
             :bindings {'root root}}))

(defn- run
  "The value of `code`, where `$name` is a path in the workspace: strings for
   paths, sequences without order, `:refused` for an error."
  [ctx root code]
  (let [prefix (if root (str root "/") "")
        plain #(cond (instance? Path %) (str/replace-first (str %) prefix "")
                     ;; a virtual workspace is the root directory itself
                     (string? %) (if root (str/replace % prefix "") (str/replace-first % #"^/(?=.)" ""))
                     :else %)
        value (try (sci/eval-string* ctx (str "(require '[babashka.fs :as fs]) "
                                              (str/replace code "$" prefix)))
                   (catch Exception _ :refused))]
    (walk/postwalk plain (if (and (sequential? value) (every? #(or (string? %) (instance? Path %)) value))
                           (sort (map (comp plain str) value))
                           value))))

(def ^:private same
  "Code that means in a workspace what it means in the library."
  ["(str (fs/path \"a\" \"b\" \"c.md\"))" "(str (fs/file \"a\" \"b\"))"
   "(str (fs/normalize \"a/../b/./c\"))" "(str (fs/relativize \"a/b\" \"a/c/d\"))"
   "(map str (fs/components \"a/b/c\"))" "(fs/extension \"x/a.tar.gz\")" "(fs/extension \"x/README\")"
   "(fs/strip-ext \"x/a.tar.gz\")" "(fs/strip-ext \"a.tar.gz\" {:ext \"tar.gz\"})" "(fs/split-ext \"a/b.md\")"
   "(fs/starts-with? \"a/b\" \"a\")" "(fs/starts-with? \"ab\" \"a\")" "(fs/ends-with? \"a/b\" \"b\")"
   "[(fs/absolute? \"/a\") (fs/relative? \"/a\") (fs/absolute? \"a\")]" "(str (fs/unixify \"a/b\"))"
   "(map str (fs/split-paths \"a:b/c\"))" "[fs/file-separator fs/path-separator (fs/windows?)]"
   "[(fs/hidden? \"$.hidden\") (fs/hidden? \"$a.md\")]" "(str (fs/expand-home \"a/b\"))" "(str (fs/file-name \"a/b.c\"))"
   "(fs/file-time->millis (fs/millis->file-time 1700000000123))"
   "(str (fs/file-time->instant (fs/instant->file-time (java.time.Instant/parse \"2026-01-02T03:04:05Z\"))))"
   "[(fs/exists? \"$a.md\" {:nofollow-links true}) (fs/exists? \"$no\") (fs/directory? \"$src\") (fs/regular-file? \"$src\")]"
   "[(fs/readable? \"$a.md\") (fs/readable? \"$no\") (fs/executable? \"$a.md\") (fs/executable? \"$src\")]"
   "(fs/size \"$b.txt\")" "(fs/size \"$no\")"
   "(fs/list-dir \"$src\")" "(fs/list-dir \"$src\" \"*.clj\")" "(fs/list-dir \"$no\")" "(fs/list-dir \"$a.md\")"
   "(fs/list-dir \"$src\" fs/directory?)" "(fs/list-dirs [\"$src\" \"$src/deep\"] \"*.{clj,md}\")"
   "(fs/glob \"$src\" \"*.clj\")" "(fs/glob \"$src\" \"deep/*\")" "(fs/glob \"$src\" \"**.clj\")" "(fs/glob \"$src\" \"**\")"
   "(fs/glob \"$src\" \"**.clj\" {:hidden true})" "(fs/glob \"$src\" \"*.{clj,md}\" {:recursive true})"
   "(fs/glob \"$src\" \"**\" {:max-depth 1})" "(fs/glob \"$src\" \"[xy].*\" {:recursive true})" "(fs/glob \"$src\" \".*\")"
   "(fs/match \"$src\" \"regex:.*\\\\.clj\" {:recursive true})" "(fs/match \"$src\" \"glob:*\")"
   "(fs/glob \"$src\" \"*\")" "(fs/glob \"$src\" \"**.clj\" {:recursive false})" "(fs/glob \"$src\" \"*\" {:hidden true})"
   "[(str (fs/root \"/a/b\")) (fs/root \"a/b\")]"
   "[(fs/slurp \"$b.txt\") (str (fs/spit \"$b.txt\" \"\u00e9\" {:charset \"iso-8859-1\"})) (fs/size \"$b.txt\") (fs/slurp \"$b.txt\" {:charset \"iso-8859-1\"})]"
   "(do (fs/spit \"$b.txt\" \" and more\" {:append true}) (fs/slurp \"$b.txt\"))" "(fs/slurp \"$no\")"
   "(let [seen (atom [])]
      (fs/walk-file-tree \"$src\" {:pre-visit-dir (fn [d _] (swap! seen conj (str \"in \" d)) (if (= \".dot\" (fs/file-name d)) :skip-subtree :continue))
                                   :visit-file (fn [f _] (swap! seen conj (str \"at \" f)) :continue)
                                   :post-visit-dir (fn [d _] (swap! seen conj (str \"out \" d)) :continue)})
      (sort @seen))"
   "(let [seen (atom [])]
      (fs/walk-file-tree \"$src\" {:max-depth 1 :visit-file (fn [f _] (swap! seen conj (str f)) :continue)}) (sort @seen))"
   "(fs/walk-file-tree \"$src\" {:visit-file (constantly nil)})"
   "(fs/read-all-lines \"$a.md\")" "(vec (fs/read-all-bytes \"$b.txt\"))"
   "[(str (fs/write-lines \"$w.txt\" [\"x\" \"y\"])) (slurp \"$w.txt\") (do (fs/write-lines \"$w.txt\" [\"z\"] {:append true}) (slurp \"$w.txt\"))]"
   "[(fs/update-file \"$b.txt\" str \"!\" \"?\") (slurp \"$b.txt\")]" "(fs/update-file \"$b.txt\" {:charset \"utf-8\"} str/upper-case)"
   "[(str (fs/create-file \"$new.txt\")) (fs/size \"$new.txt\")]" "(fs/create-file \"$a.md\")"
   "(do (fs/create-dirs \"$n/m\") (fs/directory? \"$n/m\"))"
   "[(fs/same-file? \"$a.md\" \"$src/../a.md\") (fs/same-file? \"$a.md\" \"$b.txt\")]" "(fs/same-file? \"$a.md\" \"$no\")"
   "(str (fs/real-path \"$src/../a.md\"))" "(fs/real-path \"$no\")"
   "(do (fs/copy \"$a.md\" \"$c.md\") (slurp \"$c.md\"))" "(fs/copy \"$a.md\" \"$b.txt\")"
   "(do (fs/copy \"$a.md\" \"$b.txt\" {:replace-existing true}) (slurp \"$b.txt\"))"
   "(do (fs/copy \"$a.md\" \"$src\") (slurp \"$src/a.md\"))" "(fs/copy \"$no\" \"$c.md\")"
   "(do (fs/move \"$a.md\" \"$src\") [(fs/exists? \"$a.md\") (slurp \"$src/a.md\")])" "(fs/move \"$a.md\" \"$b.txt\")"
   "(do (fs/move \"$a.md\" \"$b.txt\" {:replace-existing true}) [(fs/exists? \"$a.md\") (slurp \"$b.txt\")])"
   "(fs/move \"$no\" \"$c.md\")" "(do (fs/move \"$src\" \"$lib\") [(fs/exists? \"$src\") (slurp \"$lib/deep/x.clj\")])"
   "(fs/copy-tree \"$a.md\" \"$out\")" "(fs/copy-tree \"$src\" \"$b.txt\")"
   "[(fs/delete-if-exists \"$a.md\") (fs/delete-if-exists \"$a.md\") (fs/exists? \"$a.md\")]" "(fs/delete \"$no\")" "(fs/delete \"$src\")"
   "(do (fs/delete-tree \"$src\") (fs/exists? \"$src\"))"
   "(do (fs/zip \"$z.zip\" [] {}) (fs/exists? \"$z.zip\"))"])

(deftest the-same-code-means-the-same
  (doseq [code same]
    (let [expected (with-physical #(run (library-context %) % (str "(require '[clojure.string :as str]) " code)))
          run (fn [ctx] (run ctx nil (str "(require '[clojure.string :as str]) " code)))]
      (testing code
        (is (= expected (with-virtual (fn [ctx _] (run ctx)))) "virtual workspace")
        (is (= expected (with-physical #(run (physical-context %)))) "physical workspace")))))

(defn- both [f]
  (testing "virtual workspace" (with-virtual (fn [ctx _] (f ctx))))
  (testing "physical workspace" (with-physical #(f (physical-context %)))))

(deftest every-public-of-the-library-is-there
  (both (fn [ctx]
          (let [ours (set (sci/eval-string* ctx "(require 'babashka.fs) (keys (ns-publics 'babashka.fs))"))]
            (is (empty? (set/difference (set (keys (ns-publics 'babashka.fs))) ours)))))))

(deftest what-cannot-work-says-what-to-do-instead
  (both (fn [ctx]
          (doseq [[code advice] {"(babashka.fs/which \"git\")" #"which is not available.*babashka.process/shell"
                                 "(babashka.fs/owner \"a.md\")" #"git log"
                                 "(babashka.fs/create-link \"a\" \"b\")" #"Use copy"
                                 "(babashka.fs/delete-on-exit \"a.md\")" #"with-temp-dir"
                                 "(babashka.fs/set-posix-file-permissions \"a.md\" \"rwx------\")" #"chmod"
                                 "(babashka.fs/touch \"a.md\")" #"create-file"
                                 "(babashka.fs/read-link \"a.md\")" #"canonicalize"
                                 "(babashka.fs/home)" #"inside the workspace"
                                 "(babashka.fs/expand-home \"~/x\")" #"inside the workspace"}]
            (is (thrown-with-msg? Exception advice (sci/eval-string* ctx code)) code)))))

(deftest file-times
  (testing "a workspace kept in Git records none, and says so rather than answering 1970"
    (with-virtual
      (fn [ctx _]
        (is (thrown-with-msg? Exception #"git log" (sci/eval-string* ctx "(babashka.fs/last-modified-time \"a.md\")")))
        (is (thrown-with-msg? Exception #"git log" (sci/eval-string* ctx "(vec (babashka.fs/modified-since \"a.md\" \"src\"))"))))))
  (with-physical
    (fn [root]
      (fs/set-last-modified-time (fs/path root "a.md") 1700000000000)
      (let [ctx (physical-context root)]
        (is (= 1700000000000 (sci/eval-string* ctx "(babashka.fs/file-time->millis (babashka.fs/last-modified-time \"a.md\"))")))
        (is (= ["src/core.clj" "src/deep/x.clj"]
               (sort (filter #(re-find #"(core|x)\.clj" %)
                             (sci/eval-string* ctx "(babashka.fs/modified-since \"a.md\" [\"src\" \"a.md\"])")))))))))

(deftest archives-and-temporary-files
  (both
   (fn [ctx]
     (let [run #(sci/eval-string* ctx (str "(require '[babashka.fs :as fs]) " %))]
       (is (= "src.zip" (run "(fs/zip \"src.zip\" \"src\")")))
       (is (= ["(ns core)" "x"] (run "(fs/unzip \"src.zip\" \"out\") [(slurp \"out/src/core.clj\") (slurp \"out/src/deep/x.clj\")]")))
       (is (= "(ns core)" (run "(fs/zip \"r.zip\" [\"src\"] {:root \"src\"}) (fs/unzip \"r.zip\" \"r\") (slurp \"r/core.clj\")")))
       (is (thrown-with-msg? Exception #"must be relative" (run "(fs/zip \"q.zip\" \"/etc\")")))
       (is (thrown-with-msg? Exception #"No such file" (run "(fs/zip \"q.zip\" \"nothing\")")))
       (is (= ["a.md.gz" "un/a.md" "one\ntwo\n"]
              (run "(let [gz (fs/gzip \"a.md\") out (fs/gunzip gz \"un\")] [gz out (slurp out)])")))
       (is (thrown-with-msg? Exception #"replace-existing" (run "(fs/gunzip \"a.md.gz\")")))
       (is (= [true "in" false]
              (run "(let [kept (atom nil)
                          [there text] (fs/with-temp-dir [d {:prefix \"job\"}]
                                         (reset! kept d) (spit (fs/path d \"f\") \"in\")
                                         [(fs/directory? d) (slurp (fs/path d \"f\"))])]
                      [there text (fs/exists? @kept)])")))
       (is (= [true 0] (run "(let [f (fs/create-temp-file {:suffix \".md\"})] [(= \"md\" (fs/extension f)) (fs/size f)])")))
       (is (= "one\ntwo\n" (run "(slurp (fs/path (fs/cwd) \"a.md\"))")))))))

(deftest composed-functions-stay-inside
  (both
   (fn [ctx]
     (doseq [code ["(babashka.fs/read-all-lines \"/etc/passwd\")" "(babashka.fs/read-all-lines \"../../etc/hostname\")"
                   "(babashka.fs/write-lines \".git/config\" [\"x\"])" "(babashka.fs/update-file \".git/config\" str)"
                   "(babashka.fs/create-file \".ssh/key\")" "(babashka.fs/spit \".git/config\" \"x\")" "(babashka.fs/slurp \"/etc/passwd\")" "(babashka.fs/create-temp-dir {:dir \".git\"})"
                   "(babashka.fs/create-temp-dir {:prefix \"../../x\"})" "(babashka.fs/gzip \"/etc/passwd\")"
                   "(babashka.fs/gzip \"a.md\" {:dir \".git\"})" "(babashka.fs/zip \".git/x.zip\" \"a.md\")"
                   "(babashka.fs/list-dir \".git\" \"*\")" "(babashka.fs/match \".git\" \"glob:**\")"]]
       (is (thrown? Exception (sci/eval-string* ctx code)) code))
     (is (every? string? (sci/eval-string* ctx "(let [seen (atom [])] (babashka.fs/list-dir \".\" #(swap! seen conj %)) @seen)"))
         "an accept function sees workspace strings, not host paths"))))
