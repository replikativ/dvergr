(ns dvergr.catalog.context-fixture-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as db]
            [datahike.blob :as blob]
            [dvergr.agent.checkpoint-admission-test :as fixture]
            [dvergr.agent.checkpoint-prediction-test :as prediction]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.catalog.workspace :as catalog]
            [dvergr.substrate.geschichte :as workspace]
            [geschichte.repo :as repo]
            [geschichte.bytes :as bytes]
            [geschichte.query :as query]
            [muschel.fs :as fs]
            [muschel.fs.geschichte :as primary]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.stores :as stores]))

(def limits {:max-files 10 :max-file-bytes 1024 :max-bytes 4096})

(defn- error [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (or (:reason (ex-data e)) (:type (ex-data e)) :exception))))

(deftest fixture-preflight-needs-no-world-and-preserves-exact-text-identity
  (spindel/with-world nil
    (let [files {"/wiki/A.md" "# A €\n" "/a.clj" "(+ 1 2)"}
          entries (catalog/prepare-fixture-files files limits)]
      (is (= ["/a.clj" "/wiki/A.md"] (vec (keys entries))))
      (doseq [[path text] files]
        (let [bytes (.getBytes ^String text "UTF-8")]
          (is (= {:text text :content (blob/blob-id bytes) :size (alength bytes)} (get entries path)))))
      (is (= {"/wiki/A.md" "# A €\n" "/a.clj" "(+ 1 2)"} files))
      (is (= {} (catalog/prepare-fixture-files {} {:max-files 0 :max-file-bytes 0 :max-bytes 0}))))))

(deftest fixture-preflight-refuses-invalid-bytes-paths-and-file-parent-collisions
  (spindel/with-world nil
    (doseq [files [{"relative.clj" "x"} {"/a/../alias" "x"}
                   {"/a" "parent" "/a/b" "child"}
                   {"/invalid.txt" (String. (char-array [(char 0xD800)]))}
                   {"/large.txt" (apply str (repeat 1024 "€"))}]]
      (is (some? (error #(catalog/prepare-fixture-files files limits)))))))

(defn- with-child [f]
  (@#'fixture/with-room-workspace
   (fn [room conn]
     (@#'fixture/commit! conn "C0")
     (stores/refresh! (:ctx room))
     (let [branches (db/branches conn)
           result (evaluation/with-checkpoint-fixture! room room (@#'prediction/checkpoint conn)
                    #(f (workspace/current-workspace (spindel/current-world)) conn))]
       (is (= branches (db/branches conn)))
       (is (= "C0" (fs/read-file (workspace/filesystem (workspace/current-workspace (:ctx room))) "/state.md")))
       (is (false? (fs/exists? (workspace/filesystem (workspace/current-workspace (:ctx room))) "/wiki/Company.md")))
       result))))

(defn- version [child]
  (workspace/read-workspace! child #(db/commit-id @%)))

(defn- status [child]
  (workspace/read-workspace! child #(select-keys (repo/status %) [:clean? :staged :head])))

(deftest bounded-primary-seeding-is-readable-and-repeated-input-is-a-logical-no-op
  (with-child
    (fn [child parent]
      (let [files {"/wiki/Company.md" "# Company €\n" "/helpers/code.clj" "(+ 1 2)" "/helpers/empty.txt" ""}
           ;; An ambient mount pointing at the parent must never redirect the
           ;; fixed primary-repository initializer.
            parent-fs (primary/make parent)
            result (with-redefs [workspace/filesystem (fn [& _] parent-fs)]
                     (catalog/seed-in-context! (spindel/current-world) files limits))
            head (:head (status child))
            repeated (catalog/seed-in-context! (spindel/current-world) files limits)]
        (is (= 3 (:files result)))
        (is (:changed? result))
        (is (= (set (keys files)) (set (keys (:manifest result)))))
        (is (= (into {} (map (fn [[path entry]] [path (select-keys entry [:content :size])])
                             (catalog/prepare-fixture-files files limits)))
               (into {} (map (fn [[path entry]] [path (select-keys entry [:content :size])])
                             (:manifest result)))))
        (is (= "# Company €\n" (fs/read-file (workspace/filesystem (workspace/current-workspace (spindel/current-world))) "/wiki/Company.md")))
        (is (= "" (fs/read-file (workspace/filesystem (workspace/current-workspace (spindel/current-world))) "/helpers/empty.txt")))
        (is (:clean? (status child)))
        (is (false? (:changed? repeated)))
        (is (= (:manifest result) (:manifest repeated)))
        (is (= head (:head (status child))))
        (is (false? (fs/exists? parent-fs "/helpers/code.clj")))
        :ok))))

(deftest empty-input-is-read-only-and-dirty-input-is-never-committed
  (with-child
    (fn [child _]
      (let [before (version child)
            result (catalog/seed-in-context! (spindel/current-world) {} limits)]
        (is (= {:files 0 :bytes 0 :changed? false :manifest {}} result))
        (is (= before (version child))))
      (fs/write-string! (workspace/filesystem (workspace/current-workspace (spindel/current-world))) "/unrelated.md" "Do not commit" false)
      (let [before (version child)]
        (is (= :dirty-workspace (error #(catalog/seed-in-context! (spindel/current-world) {} limits))))
        (is (= :dirty-workspace (error #(catalog/seed-in-context! (spindel/current-world) {"/wiki/Company.md" "x"} limits))))
        (is (= before (version child)))
        (is (empty? (:staged (status child)))))
      :ok)))

(deftest invalid-entire-input-refuses-before-any-mutation
  (with-child
    (fn [child _]
      (doseq [[files caps]
              [[{"/a-valid.md" "x" "relative.md" "bad"} limits]
               [{"/a-valid.md" "x" "/z/../bad.md" "bad"} limits]
               [{"/a-valid.md" "x" "//a-valid.md" "alias"} limits]
               [{"/a" "file" "/a/nested" "child"} limits]
               [{"/state.md/nested" "child"} limits]
               [{"/unicode.txt" "€"} (assoc limits :max-file-bytes 2)]
               [{"/a" "é" "/b" "é"} (assoc limits :max-bytes 3)]
               [{"/a" "x" "/b" "y"} (assoc limits :max-files 1)]
               [{"/a" "x"} (assoc limits :max-files 201)]
               [{"/a-valid.md" "x" "/bad.md" (str (char 0xd800))} limits]
               [{"/a-valid.md" "x" "/bad.md" (str (char 0xdc00))} limits]
               [{(str "/" (char 0xd800) ".md") "x"} limits]]]

        (let [before (version child)]
          (is (some? (error #(catalog/seed-in-context! (spindel/current-world) files caps))))
          (is (= before (version child)))
          (is (:clean? (status child)))))
      :ok)))

(deftest existing-executable-mode-is-preserved-with-new-and-repeated-bytes
  (with-child
    (fn [child _]
      (workspace/edit-workspace! child
                                 (fn [writer]
                                   (repo/write! writer "exec.sh" (bytes/utf8 "before") {:mode 33261})
                                   (repo/stage-all! writer)
                                   (repo/commit! writer {:message "Executable baseline"})
                                   nil))
      (let [result (catalog/seed-in-context! (spindel/current-world) {"/exec.sh" "after"} limits)
            repeated (catalog/seed-in-context! (spindel/current-world) {"/exec.sh" "after"} limits)]
        (is (= 33261 (get-in result [:manifest "/exec.sh" :mode])))
        (is (= 33261 (workspace/read-workspace! child #(get-in (query/worktree @%) ["exec.sh" :mode]))))
        (is (= "after" (fs/read-file (workspace/filesystem (workspace/current-workspace (spindel/current-world))) "/exec.sh")))
        (is (false? (:changed? repeated))))
      :ok)))

(deftest an-unselected-context-refuses-without-reading-a-fallback-workspace
  (with-child
    (fn [child _]
      (let [before (version child)]
        (with-redefs [workspace/workspace-selected? (constantly false)
                      workspace/current-workspace (fn [_] (throw (AssertionError. "No workspace fallback")))]
          (is (= :workspace-not-selected (error #(catalog/seed-in-context! (spindel/current-world) {"/wiki/Company.md" "x"} limits)))))
        (is (= before (version child))))
      :ok)))
