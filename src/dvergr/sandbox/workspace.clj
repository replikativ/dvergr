(ns dvergr.sandbox.workspace
  "SCI source loading from the current world's workspace and host-authorized
   roots. Files are path-clamped to their source root."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [muschel.fs :as mfs]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.sandbox.retired :as retired]
            [org.replikativ.spindel.core :as spindel]))

(def ^:dynamic *workspace-dir*
  "Explicit host directory for a world without a selected workspace."
  nil)

(defn workspace-root
  "The primary root, or nil. An explicitly selected Geschichte workspace
   must resolve in the current world. Otherwise use an explicit host
   directory or the world's legacy registered workspace."
  []
  (let [world (spindel/current-world)
        host-root (some-> *workspace-dir* io/file)
        workspace (when (and world (or (nil? host-root) (geschichte/workspace-selected? world)))
                    (geschichte/optional-workspace world))]
    (if workspace
      {:id (:id workspace)
       :world world
       :root "/"
       :fs (geschichte/filesystem workspace)}
      host-root)))

(def ^:dynamic *workspace-roots*
  "Additional load roots authorized by the host for this eval, such as
   room attachments. Mounted room descriptors name the world they belong to.
   Roots are searched after the primary root."
  nil)

(defn workspace-roots
  "Ordered roots the sandbox resolves `require` against for the current eval."
  []
  (let [world (spindel/current-world)
        primary (workspace-root)
        roots (filter #(or (not (:world %)) (identical? world (:world %))) *workspace-roots*)]
    (cond->> roots
      primary (cons primary))))

(defn under-root?
  "True iff canonical `f` is inside canonical `root` — blocks `..`/symlink escape."
  [^java.io.File root ^java.io.File f]
  (let [rp (.getCanonicalPath root)
        fp (.getCanonicalPath f)]
    (or (= fp rp)
        (str/starts-with? fp (str rp java.io.File/separator)))))

(defn virtual-root? [root]
  (and (map? root) (satisfies? mfs/FS (:fs root))))

(defn- ns->rel-paths
  "Candidate workspace-relative file paths for a namespace symbol
   (mirrors Clojure's namespace→file munging): `my-app.core` → my_app/core.clj."
  [lib]
  (let [base (-> (name lib) namespace-munge (str/replace "." "/"))]
    [(str base ".clj") (str base ".cljc")]))

(defn resolve-source
  "Resolve namespace `lib` to `{:file :source}` under `root` (a File or path
   string), or nil if absent. Path-clamped — only files genuinely inside `root`
   are read."
  [root lib]
  (if (virtual-root? root)
    (some (fn [rel]
            (let [path (str (str/replace (:root root) #"/$" "") "/" rel)]
              (when (= :file (:type (mfs/stat (:fs root) path)))
                {:file (str "geschichte:" (:id root) ":" path)
                 :source (mfs/read-file (:fs root) path)})))
          (ns->rel-paths lib))
    (let [root (io/file root)]
      (some (fn [rel]
              (let [f (io/file root rel)]
                (when (and (.isFile f) (under-root? root f))
                  {:file (.getCanonicalPath f) :source (slurp f)})))
            (ns->rel-paths lib)))))

(def ^:private source-subdirs
  "Per workspace root, the source-root candidates the load-fn searches, in
   order. `\"\"` is the worktree root itself (a file written directly there);
   `\"src\"` is the conventional Clojure source root (what `deps.edn` projects —
   and agents following the convention — use). Without `\"src\"`, an agent that
   wrote `src/my/ns.clj` (the natural layout) could not `(require 'my.ns)` and
   was forced to inline its code into the caller — defeating the
   write-a-namespace-then-require pipeline pattern the prompt teaches."
  ["" "src"])

(defn- resolve-in-root
  "Resolve `lib` under `root`, trying each source-subdir (root, root/src)."
  [root lib]
  (some (fn [sub]
          (when-let [source-root
                     (cond
                       (str/blank? sub) root
                       (virtual-root? root) (update root :root #(str % "/" sub))
                       :else (let [source-root (io/file root sub)]
                               (when (under-root? (io/file root) source-root) source-root)))]
            (resolve-source source-root lib)))
        source-subdirs))

(defn workspace-guide
  "The workspace's own `AGENTS.md` — its self-description and stdlib map
   (the intake catalog, the copy-a-source pattern, the conventions),
   read from the ctx-bound worktree root, path-clamped, or nil. Meant to
   be spliced into the agent's system prompt so it always sees its
   workspace's guidance — the AGENTS.md/CLAUDE.md convention. Kept small
   by design (the file is the summary; INTAKES.md et al. are read on
   demand). `max-chars` caps a runaway edit (default 8k)."
  ([] (workspace-guide (workspace-root) 8192))
  ([root] (workspace-guide root 8192))
  ([root max-chars]
   (when root
     (try
       (let [s (if (virtual-root? root)
                 (mfs/read-file (:fs root)
                                (str (str/replace (:root root) #"/$" "")
                                     "/AGENTS.md"))
                 (let [root (io/file root)
                       f (io/file root "AGENTS.md")]
                   (when (and (.isFile f) (under-root? root f))
                     (slurp f))))]
         (when s (if (> (count s) max-chars) (subs s 0 max-chars) s)))
       (catch Throwable _ nil)))))

(defn load-fn
  "An SCI `:load-fn`. SCI calls this for `(require …)`/`(load …)`; we return the
   source for `lib` from the current workspace (or nil → SCI throws not-found).
   Re-reads on every call, so `:reload` works for free. Each workspace root is
   searched both at its top level and under `src/` (see `source-subdirs`)."
  [{:keys [namespace]}]
  (when-let [found (some #(resolve-in-root % namespace) (workspace-roots))]
    (retired/check! (:source found))
    found))
