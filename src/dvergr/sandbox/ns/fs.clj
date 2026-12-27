(ns dvergr.sandbox.ns.fs
  "The rest of `babashka.fs`, built on the operations a sandbox filesystem
   already provides.

   `dvergr.sandbox.ns.io` supplies the operations that touch files, each checked
   against the workspace and recorded as an effect. `complete` adds every other
   public of the real library: path arithmetic, which touches nothing, and
   functions composed from the supplied operations, which therefore reach only
   what those reach. A function that cannot mean here what it means in the
   library throws and says what to do instead; no public name is missing.

   Paths are strings, not `java.nio.file.Path`, so that they stay values inside
   the interpreter."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dvergr.io.binary :as binary]
            [dvergr.sandbox.ns.doc :as doc])
  (:import [java.io BufferedReader ByteArrayInputStream ByteArrayOutputStream InputStreamReader]
           [java.nio.charset Charset]
           [java.nio.file FileSystems PathMatcher Paths]
           [java.nio.file.attribute FileTime]
           [java.time Instant]
           [java.util.zip GZIPInputStream GZIPOutputStream ZipEntry ZipOutputStream]))

;; --- matching ---------------------------------------------------------------

(defn- without-leading-dirs
  "`**/x` in a Java glob needs a directory, so it misses `x` itself. Every
   spelling of `pattern` with some `**/` left out matches those too."
  [pattern]
  (if-let [i (str/index-of pattern "**/")]
    (let [head (subs pattern 0 i)
          tails (without-leading-dirs (subs pattern (+ i 3)))]
      (take 64 (concat (map #(str head "**/" %) tails) (map #(str head %) tails))))
    [pattern]))

(defn- matcher
  "A predicate on relative path strings for a `glob:` or `regex:` pattern."
  [pattern]
  (let [[_ syntax body] (or (re-matches #"(?s)(glob|regex):(.*)" pattern)
                            (throw (ex-info "A match pattern starts with glob: or regex:" {:pattern pattern})))
        matchers (mapv #(.getPathMatcher (FileSystems/getDefault) (str syntax ":" %))
                       (if (= "glob" syntax) (without-leading-dirs body) [body]))]
    (fn [path]
      (let [path (Paths/get path (make-array String 0))]
        (boolean (some #(.matches ^PathMatcher % path) matchers))))))

(defn hidden? [path] (str/starts-with? (fs/file-name (str path)) "."))

(defn match-below
  "Paths below a root that match `pattern`, relative to that root. `children`
   maps a relative path (\"\" is the root) to `[name directory?]` pairs. Hidden
   paths and what lies below them need `:hidden`."
  [children pattern {:keys [hidden recursive max-depth]}]
  (let [matches? (matcher pattern)]
    (letfn [(below [parent depth]
              (when (<= depth (or max-depth Integer/MAX_VALUE))
                (mapcat (fn [[name dir?]]
                          (when (or hidden (not (hidden? name)))
                            (let [path (if (= "" parent) name (str parent "/" name))]
                              (concat (when (matches? path) [path])
                                      (when (and dir? recursive) (below path (inc depth)))))))
                        (children parent))))]
      (vec (below "" 1)))))

(defn glob-options
  "What `babashka.fs/glob` derives from the pattern when the options do not say."
  [pattern opts]
  (merge {:recursive (or (str/includes? pattern "**") (str/includes? pattern "/"))
          :hidden (str/starts-with? pattern ".")}
         opts))

;; --- what cannot work here --------------------------------------------------

(def ^:private advice
  "Publics with no honest meaning in a workspace: the reason and what to do."
  (let [shell "Run the program with babashka.process/shell; it fails with a clear error if the program is not available."
        times "File times cannot be set here. Write the file; its history is in Git."
        attributes "Use size, directory?, regular-file?, sym-link?, executable? or last-modified-time."
        permissions "Only the executable bit is kept. Set it with (babashka.process/shell \"chmod +x FILE\") and read it with executable?."
        home "There is no home directory. Use a path inside the workspace."]
    {'which shell 'which-all shell 'exec-paths shell
     'set-creation-time times 'set-last-modified-time times
     'get-attribute attributes 'read-attributes attributes 'read-attributes* attributes
     'set-attribute permissions
     'posix-file-permissions permissions 'set-posix-file-permissions permissions
     'posix->str permissions 'str->posix permissions
     'owner "Files have no owner here. The author of a change is in Git: (babashka.process/shell \"git log -- FILE\")."
     'touch "File times cannot be set here. Make an empty file with create-file."
     'read-link "Where one link leads is not available. canonicalize follows all of them; for one, use (babashka.process/shell \"readlink LINK\")."
     'creation-time "Creation times are not kept here. See when a file appeared with (babashka.process/shell \"git log -- FILE\")."
     'create-link "Hard links are not available. Use copy."
     'create-sym-link "Links cannot be created here. Use copy, or refer to the original path."
     'delete-on-exit "This process does not exit when your code is done. Use with-temp-dir, or delete the file yourself."
     'writable? "Whether a path may be written is decided when you write it. Write, and read the error if it is refused."
     'home home 'xdg-cache-home home 'xdg-config-home home 'xdg-data-home home 'xdg-state-home home}))

(defn unavailable!
  "Refuse a `babashka.fs` function, saying what to do instead."
  ([sym] (unavailable! sym (advice sym)))
  ([sym instead]
   (throw (ex-info (str "babashka.fs/" sym " is not available in this workspace. " instead)
                   {:type ::unavailable :function sym}))))

;; --- composed functions -----------------------------------------------------

(defn- charset ^Charset [c]
  (cond (instance? Charset c) c
        (some? c) (Charset/forName (str c))
        :else (Charset/forName "UTF-8")))

(defn- bounded-output
  "Bytes written by `f` to a stream it is given."
  ^bytes [f]
  (let [out (ByteArrayOutputStream.)]
    (f out)
    (.toByteArray out)))

(defn- path-functions
  "Functions of the path alone. They never look at a file."
  []
  (let [string (fn [f] (fn [& args] (str (apply f args))))]
    {'path (string fs/path)
     'file (string fs/file)
     'normalize (string fs/normalize)
     'relativize (string fs/relativize)
     'unixify (string fs/unixify)
     'root (fn [f] (some-> (fs/root f) str))
     'components (fn [f] (map str (fs/components f)))
     'split-paths (fn [joined] (mapv str (fs/split-paths joined)))
     'split-ext fs/split-ext
     'strip-ext fs/strip-ext
     'extension fs/extension
     'starts-with? fs/starts-with?
     'ends-with? fs/ends-with?
     'absolute? fs/absolute?
     'relative? fs/relative?
     'hidden? hidden?
     'windows? (constantly false)
     'file-separator "/"
     'path-separator ":"
     'expand-home (fn [f] (if (str/starts-with? (str f) "~")
                            (unavailable! 'expand-home (advice 'home))
                            (str f)))
     ;; A file time is the ISO string `last-modified-time` returns.
     'file-time->instant (fn [t] (Instant/parse (str t)))
     'file-time->millis (fn [t] (.toEpochMilli (Instant/parse (str t))))
     'instant->file-time (fn [t] (str (FileTime/from ^Instant t)))
     'millis->file-time (fn [t] (str (FileTime/fromMillis t)))}))

(defn- walk-tree
  "`java.nio.file.Files/walkFileTree` over the supplied operations. Links are
   visited, not followed."
  [{list-dir 'list-dir directory? 'directory? sym-link? 'sym-link? exists? 'exists?}
   root {:keys [pre-visit-dir post-visit-dir visit-file visit-file-failed max-depth follow-links]}]
  (when follow-links
    (throw (ex-info "walk-file-tree does not follow links here. Walk the target of the link instead."
                    {:type ::unavailable :option :follow-links})))
  (let [max-depth (or max-depth Integer/MAX_VALUE)
        call (fn [f & args]
               (let [result (if f (apply f args) :continue)]
                 (or (#{:continue :skip-subtree :skip-siblings :terminate} result)
                     (throw (ex-info "Expected: one of :continue, :skip-subtree, :skip-siblings, :terminate."
                                     {:returned result})))))]
    (letfn [(visit [path depth]
              (if (and (< depth max-depth) (directory? path) (not (sym-link? path)))
                (let [entered (call pre-visit-dir path {:type :dir})]
                  (case entered
                    :continue (if (= :terminate (visit-all (sort (list-dir path)) (inc depth)))
                                :terminate
                                (call post-visit-dir path nil))
                    :skip-subtree :continue
                    entered))
                (call visit-file path {:type (if (directory? path) :dir :file)})))
            (visit-all [paths depth]
              (reduce (fn [_ path]
                        (let [result (visit path depth)]
                          (if (#{:terminate :skip-siblings} result) (reduced result) result)))
                      :continue paths))]
      (if (exists? root)
        (visit root 0)
        (call visit-file-failed root nil))
      root)))

(defn- composed-functions
  [{exists? 'exists? directory? 'directory? regular-file? 'regular-file? list-dir 'list-dir
    read-bytes 'read-all-bytes write-bytes 'write-bytes create-dirs 'create-dirs delete-tree 'delete-tree
    canonicalize 'canonicalize last-modified-time 'last-modified-time sym-link? 'sym-link? :as base}
   {:keys [cwd]}]
  (let [no-file! (fn [path] (throw (ex-info (str "No such file or directory: " path) {:path (str path)})))
        existing (fn [path] (if (exists? path) path (no-file! path)))
        list-dir (fn
                   ([dir] (list-dir dir))
                   ([dir glob-or-accept]
                    (let [accept (if (string? glob-or-accept)
                                   (comp (matcher (str "glob:" glob-or-accept)) fs/file-name)
                                   glob-or-accept)]
                      (filterv accept (list-dir dir)))))
        base (assoc base 'list-dir list-dir)
        files-below (fn files-below [path]
                      (cond (regular-file? path) [path]
                            (and (directory? path) (not (sym-link? path))) (mapcat files-below (list-dir path))))
        millis #(.toEpochMilli (Instant/parse (last-modified-time %)))
        match (fn [root pattern opts]
                (let [root (str root)
                      join #(cond (= "" %) root (= "." root) % :else (str (fs/path root %)))]
                  (mapv join
                        (match-below (fn [below]
                                       (map (fn [p] [(fs/file-name p) (and (directory? p) (not (sym-link? p)))])
                                            (sort (list-dir (join below)))))
                                     pattern opts))))
        read-lines (fn [path opts]
                     (with-open [reader (BufferedReader.
                                         (InputStreamReader. (ByteArrayInputStream. (read-bytes path))
                                                             (charset (:charset opts))))]
                       (vec (line-seq reader))))
        text (fn [path opts] (String. ^bytes (read-bytes path) (charset (:charset opts))))
        write-text (fn [path content opts]
                     (write-bytes path (.getBytes (str content) (charset (:charset opts))) {:append (boolean (:append opts))})
                     (str path))
        write-lines (fn [path lines opts]
                      (write-bytes path
                                   (.getBytes (str/join (map #(str % "\n") lines)) (charset (:charset opts)))
                                   {:append (boolean (:append opts))})
                      (str path))
        update-file (fn [path opts f xs]
                      (let [cs (charset (:charset opts))
                            value (str (apply f (String. ^bytes (read-bytes path) cs) xs))]
                        (write-bytes path (.getBytes value cs))
                        value))
        new-file! (fn [path replace?]
                    (when (and (exists? path) (not replace?))
                      (throw (ex-info (str "File exists: " path ". Pass {:replace-existing true} to overwrite it.")
                                      {:path (str path)}))))
        temp-path (fn [{:keys [dir prefix suffix] :as opts}]
                    (let [name (str (or prefix (random-uuid)) (random-uuid) suffix)]
                      (when (str/includes? name "/")
                        (throw (ex-info "A temporary file's prefix and suffix cannot contain /" {:name name})))
                      (str (fs/path (str (or dir (:path opts) "tmp")) name))))
        zip (fn [target entries {:keys [root path-fn]}]
              (let [entries (map str (if (or (string? entries) (not (coll? entries))) [entries] entries))
                    prefix (when root (str root "/"))
                    entry-name (or path-fn #(if (and prefix (str/starts-with? % prefix)) (subs % (count prefix)) %))
                    total (volatile! 0)]
                (when-let [absolute (seq (filter fs/absolute? entries))]
                  (throw (ex-info "All entries must be relative" {:entries (vec absolute)})))
                (write-bytes
                 target
                 (bounded-output
                  (fn [out]
                    (with-open [zos (ZipOutputStream. out)]
                      (letfn [(add [path]
                                (let [dir? (directory? path)
                                      data (when-not dir? (read-bytes path))
                                      name (cond-> (str (entry-name path)) dir? (str "/"))]
                                  (when data
                                    (when (> (vswap! total + (alength ^bytes data)) binary/max-bytes)
                                      (throw (ex-info "ZIP input exceeds size limit" {:max-bytes binary/max-bytes}))))
                                  (when-not (or (#{"/" "./"} name) (and dir? root (= path (str root))))
                                    (.putNextEntry zos (ZipEntry. ^String name))
                                    (when data (.write zos ^bytes data))
                                    (.closeEntry zos))
                                  (when dir? (run! add (sort (list-dir path))))))]
                        (run! #(add (existing %)) entries))))))
                (str target)))]
    {'list-dir list-dir
     'list-dirs (fn [dirs glob-or-accept] (mapcat #(list-dir % glob-or-accept) dirs))
     'cwd (fn [] (cwd))
     'match (fn ([root pattern] (match root pattern nil))
              ([root pattern opts] (match root pattern opts)))
     'walk-file-tree (fn [root opts] (walk-tree base (str root) opts))
     'read-all-lines (fn ([path] (read-lines path nil))
                       ([path opts] (read-lines path opts)))
     'slurp (fn ([path] (text path nil))
              ([path opts] (text path opts)))
     'spit (fn ([path content] (write-text path content nil))
             ([path content opts] (write-text path content opts)))
     'write-lines (fn ([path lines] (write-lines path lines nil))
                    ([path lines opts] (write-lines path lines opts)))
     'update-file (fn [path f & xs]
                    (if (map? f)
                      (update-file path f (first xs) (rest xs))
                      (update-file path nil f xs)))
     'create-file (fn [path & [opts]]
                    (when (:posix-file-permissions opts) (unavailable! 'posix-file-permissions))
                    (when (exists? path) (throw (ex-info (str "File exists: " path) {:path (str path)})))
                    (write-bytes path (byte-array 0))
                    (str path))
     'temp-dir (fn [] "tmp")
     'create-temp-dir (fn [& [opts]] (create-dirs (temp-path opts)))
     'create-temp-file (fn [& [opts]]
                         (let [path (temp-path opts)] (write-bytes path (byte-array 0)) path))
     'with-temp-dir ^{:sci/macro true
                      :arglists '([[binding-name options] & body])}
     (fn [_form _env [binding options] & body]
       `(let [~binding (babashka.fs/create-temp-dir ~options)]
          (try ~@body (finally (babashka.fs/delete-tree ~binding)))))
     'readable? (fn [path] (boolean (exists? path)))
     'real-path (fn [path & _] (canonicalize (existing path)))
     'same-file? (fn [a b] (= (canonicalize (existing a)) (canonicalize (existing b))))
     'modified-since (fn [anchor file-set]
                       (let [since (reduce max 0 (map millis (files-below anchor)))]
                         (filter #(> (millis %) since)
                                 (mapcat files-below (if (coll? file-set) file-set [file-set])))))
     'zip (fn ([target entries] (zip target entries nil))
            ([target entries opts] (zip target entries opts)))
     'gzip (fn [source & [{:keys [dir out-file] :or {dir "."}}]]
             (let [target (str (fs/normalize (fs/path (str dir) (str (or out-file (str source ".gz"))))))
                   data (read-bytes source)]
               (write-bytes target (bounded-output #(with-open [gz (GZIPOutputStream. %)] (.write gz ^bytes data))))
               target))
     'gunzip (fn [source & [dest {:keys [replace-existing]}]]
               (let [target (str (fs/normalize (fs/path (str (or dest "."))
                                                        (str/replace-first (str source) #"\.gz$" ""))))]
                 (new-file! target replace-existing)
                 (with-open [gz (GZIPInputStream. (ByteArrayInputStream. (read-bytes source)))]
                   (write-bytes target (binary/read-bounded gz binary/max-bytes)))
                 target))}))

(def ^:private with-options
  "Functions whose library form takes an option map that changes nothing here:
   how links are followed, and permissions of new directories."
  '#{exists? directory? regular-file? last-modified-time canonicalize create-dir create-dirs delete-tree})

(def ^:private publics
  (delay (into {} (map (fn [[sym v]] [sym (meta v)])) (ns-publics 'babashka.fs))))

(defn complete
  "Every public of `babashka.fs` over `base`, a map from symbol to the checked
   operations of one filesystem. `base` wins where it defines a name.
   `:cwd` is a function returning the workspace folder."
  [base opts]
  (let [composed (composed-functions base opts)
        refused (into {} (map (fn [sym] [sym (fn [& _] (unavailable! sym))])) (keys advice))
        all (merge refused (path-functions) composed (dissoc base 'list-dir))]
    (into {}
          (map (fn [[sym f]]
                 (let [{:keys [arglists doc]} (@publics sym)
                       f (if (with-options sym) (fn [path & _] (f path)) f)
                       doc (if (identical? f (refused sym))
                             (str "Not available in this workspace. " (advice sym))
                             doc)]
                   [sym (if (or (:doc (meta f)) (not (ifn? f)))
                          f
                          (doc/documented sym (or (:arglists (meta f)) arglists) doc f))])))
          all)))
