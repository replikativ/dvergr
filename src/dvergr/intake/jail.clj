(ns dvergr.intake.jail
  "Real programs in the room shell, jailed: a command on the jail's list
   (python3, node, pytest, …) runs under bubblewrap with the network unshared,
   an environment of its own, only /usr and /etc visible read-only, and cgroup
   limits, over a disk mirror of the project it is started in.

   A project is the repository mounted where the program starts
   (`dvergr.sandbox.mounts/repository`), at the same path as in the shell, or else
   the room's worktree, at /home/agent. The program sees no other mounted
   repository.

   The project stays the truth. It is virtual (a Geschichte repository, forked
   with the room), and bubblewrap needs a real directory, so each spawn writes
   what changed since the last one into the mirror first, runs, then brings what
   the program changed back (written, created, deleted). A fork's shell has its
   own mirrors.

   What a build leaves behind stays in the mirror, for the next program, and is
   not brought back: untracked files that a .gitignore names, and directories
   such as node_modules, target or __pycache__ (`build-directories`).

   The mirror holds what a jailed program left there, and the syncs run outside
   the jail: they never follow a symbolic link, which may name any path of the
   host. Links a program makes stay in the mirror and are not synced.

   Enabled per daemon: `:shell {:jail {:commands [\"python3\" \"pytest\"]
   :mem-max \"2G\" :tasks-max 256 :cpu-quota \"200%\"}}` in the config, or per
   room by a host (`register!`). A jailed command is still inside the shell's
   `:process/run` effect; with no network it cannot reach past the sandbox's HTTP
   boundary, unless a host's own `:run` gives it a gate (`dvergr.intake.network`). Packages are installed in a step of their own, see
   `dvergr.intake.packages`."
  (:refer-clojure :exclude [run!])
  (:require [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [dvergr.agent.process :as dproc]
            [dvergr.intake.packages :as packages]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.substrate.geschichte :as gs]
            [geschichte.ignore :as ignore]
            [muschel.fs :as mfs]
            [muschel.host :as host]
            [replikativ.logging :as log])
  (:import [java.io File IOException]
           [java.nio.file FileVisitResult Files LinkOption NoSuchFileException OpenOption Path
            SimpleFileVisitor StandardOpenOption]
           [java.nio.file.attribute BasicFileAttributes FileAttribute PosixFilePermission]
           [java.util Arrays]
           [java.util.concurrent TimeUnit]))

(def mount-at
  "Where the room's worktree appears inside the jail."
  "/home/agent")

(def default-timeout-ms (* 10 60 1000))

(def build-directories
  "Untracked directories of these names hold what tools can make again."
  #{"node_modules" "target" "__pycache__" ".venv" ".pytest_cache" ".mypy_cache" ".ruff_cache"
    ".hypothesis" ".tox" ".nox" ".cpcache" ".gradle"})

(def ^:private max-file-bytes (* 10 1024 1024))
(def ^:private max-written-bytes (* 64 1024 1024))
(def ^:private max-written-files 5000)

;; ---------------------------------------------------------------------------
;; Which commands a room has

(defonce ^:private providers (atom (sorted-map)))

(defn register!
  "Let a host decide what rooms may run. `f` gets `{:world :room-id :chat-ctx}` at
   every use of a shell and answers nil or what `:shell {:jail …}` of the config
   has, and also

     :toolchain a string that names the files which `:run` gives to programs, when these are not
                those of this computer: packages are installed for each
     :on-exit   a function called after each program with its `:command`, `:exit`,
                `:duration-ms`, the `:system` it ran in, nil for the room's own
                worktree, and the `:tree` that it left there: content ids by path.
                `:background?` when it may go on
     :run       a function that runs the programs in place of `run!`, with its arguments
                and answer, for example in a virtual machine. It needs no bubblewrap,
                and it has to keep them from the host itself. `:installed` has the
                directories of packages that the program reads, {path directory},
                and `:background?` is true for one that the shell does not wait for
                (`server &`): then it may answer before the program is over
     :once      a function like `:run` for a program that is alone, such as one that installs
                packages: it sees `:binds`, which it may write, `:reads`, {directory-or-file path},
                and nothing of the room, and nothing of it stays. The Unix socket in its `:reads`
                is its way out. Without it these run in bubblewrap

   The first answer counts, and the config only when there is none. Returns `id`."
  [id f]
  (swap! providers assoc id f)
  id)

(defn unregister! [id] (swap! providers dissoc id) nil)

(defn- bubblewrap? []
  (try (zero? (:exit (shell/sh "bwrap" "--version"))) (catch IOException _ false)))

(def ^:private available? (delay (bubblewrap?)))

(defn settings
  "What the room of `context` may run: the first answer of `register!`, else
   `configured`. Nil for nothing, also where nothing can run it."
  [context configured]
  (let [found (or (some (fn [[id f]]
                          (try (f context)
                               (catch Throwable t
                                 (log/warn ::provider-failed {:provider id :error (ex-message t)})
                                 ;; Never more than the host meant to allow.
                                 {:commands []})))
                        @providers)
                  configured)]
    (when (and (seq (:commands found)) (or (:run found) @available?)) found)))

;; ---------------------------------------------------------------------------
;; Files on disk, without following links

(def ^:private no-follow
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(def ^:private write-options
  (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/TRUNCATE_EXISTING
                          StandardOpenOption/WRITE LinkOption/NOFOLLOW_LINKS]))

(defn- directory? [^Path path]
  (Files/isDirectory path no-follow))

(defn- walk!
  "Visit what is under `root` without following links. `file!` gets each path
   that is no directory with its attributes, `leave!` each directory after its
   content. Goes into the directories that `enter?` accepts. What cannot be read
   is left out."
  [^Path root enter? file! leave!]
  (Files/walkFileTree
   root
   (proxy [SimpleFileVisitor] []
     (preVisitDirectory [path _]
       (if (or (= root path) (enter? path)) FileVisitResult/CONTINUE FileVisitResult/SKIP_SUBTREE))
     (visitFile [path attributes] (file! path attributes) FileVisitResult/CONTINUE)
     (visitFileFailed [_ _] FileVisitResult/CONTINUE)
     (postVisitDirectory [path _] (leave! path) FileVisitResult/CONTINUE))))

(defn- delete-tree! [^Path path]
  (walk! path (constantly true)
         (fn [^Path file _] (Files/deleteIfExists file))
         (fn [^Path directory] (Files/deleteIfExists directory))))

(defn- relative [^Path root ^Path path]
  (str "/" (str/join "/" (map str (.relativize root path)))))

(defn- signature
  "What differs once a program has written the file, or nil if there is no such
   regular file. A program cannot set the time of the last change."
  [^Path path]
  (try (let [{:strs [size ctime ino isRegularFile]}
             (Files/readAttributes path "unix:size,ctime,ino,isRegularFile" ^"[Ljava.nio.file.LinkOption;" no-follow)]
         (when isRegularFile [size (str ctime) ino]))
       (catch IOException _ nil)))

(defn- read-disk [^Path path]
  (try (with-open [in (Files/newInputStream path no-follow)] (.readAllBytes in))
       (catch IOException _ nil)))

(defn- disk-path
  "Where the file `p` of the project goes under `root`, below real directories
   only: a link or a file in place of one is removed."
  ^Path [^File root p]
  (let [segments (remove str/blank? (str/split p #"/"))]
    (when (some #{"." ".."} segments)
      (throw (ex-info "Not a path in the worktree" {:path p})))
    (loop [directory (.toPath root) [segment & more] segments]
      (let [path (.resolve ^Path directory ^String segment)]
        (if more
          (do (when-not (directory? path)
                (Files/deleteIfExists path)
                (Files/createDirectory path (make-array FileAttribute 0)))
              (recur path more))
          path)))))

(defn- write-disk! [root p ^bytes bs executable?]
  (let [path (disk-path root p)]
    (when-not (Files/isRegularFile path no-follow)
      (try (delete-tree! path) (catch NoSuchFileException _ nil)))
    (Files/write path bs ^"[Ljava.nio.file.OpenOption;" write-options)
    (let [permissions (Files/getPosixFilePermissions path no-follow)
          wanted (cond-> (disj (set permissions) PosixFilePermission/OWNER_EXECUTE)
                   executable? (conj PosixFilePermission/OWNER_EXECUTE))]
      (when (not= wanted (set permissions))
        (Files/setPosixFilePermissions path wanted)))
    path))

(defn- executable? [^Path path]
  (try (contains? (Files/getPosixFilePermissions path no-follow) PosixFilePermission/OWNER_EXECUTE)
       (catch IOException _ false)))

;; ---------------------------------------------------------------------------
;; Files of a project

(defn- read-project! [{:keys [workspace check-read!]} f]
  (when check-read! (check-read!))
  (let [answer (gs/read-workspace! workspace f)]
    (when check-read! (check-read!))
    answer))

(defn tree
  "The files of a project, `{path {:id :executable?}}`. Equal ids are equal bytes."
  [{:keys [fs conn mounted? workspace] :as project}]
  (cond
    (and mounted? workspace) (read-project! project mounts/repository-tree)
    conn (mounts/repository-tree conn)
    :else (mounts/walked-tree fs)))

(defn- project-at
  "The project that the shell's directory `dir` is in, and that directory in it."
  [fs source dir]
  (let [dir (if (str/blank? dir) "/" dir)]
    (if-let [{:keys [mount system filesystem workspace check-read!]} (mounts/repository-at fs dir)]
      {:at mount :dir dir :fs filesystem :workspace workspace :mounted? true
       :check-read! check-read! :system system}
      ;; The root tree includes shared mounts. Read ignore rules only from
      ;; its own workspace, without entering other projects.
      (assoc {:at mount-at :dir (str mount-at (when-not (= "/" dir) dir)) :fs fs}
             (if (and (map? source) (:repository source)) :workspace :rules-of) source))))

(defn- project-rules [project]
  ;; A compiled Pattern is not portable data. Keep the rules of one exact
  ;; snapshot, compile their patterns only after grant-checked delivery.
  (let [rules (read-project!
               project
               (fn [conn]
                 (mapv (fn [rule]
                         (if-let [^java.util.regex.Pattern p (:regex rule)]
                           (assoc rule :regex [(.pattern p) (.flags p)]) rule))
                       (ignore/rules conn))))]
    (mapv (fn [rule]
            (if-let [[pattern flags] (:regex rule)]
              (assoc rule :regex (java.util.regex.Pattern/compile pattern flags)) rule))
          rules)))

(defn- kept-out
  "A predicate of untracked paths that a build made and that stay in the mirror."
  [{:keys [rules-of workspace] :as project}]
  (let [rules (cond workspace (project-rules project)
                    rules-of (ignore/rules rules-of)
                    :else [])]
    (fn [p]
      (or (some build-directories (str/split p #"/"))
          (ignore/ignored? rules (subs p 1))))))

(defn- directories
  "All directories that have one of `paths` in them."
  [paths]
  (into #{} (mapcat (fn [p] (take-while seq (iterate #(subs % 0 (max 0 (.lastIndexOf ^String % "/")))
                                                     (subs p 0 (.lastIndexOf ^String p "/"))))))
        paths))

(defn- disk-files
  "`{path signature}` of the regular files under `root` that are not kept out,
   and all other paths there as `:others`."
  [^File root tracked kept-out?]
  (let [base (.toPath root) with-tracked (directories (keys tracked))
        found (volatile! {}) others (volatile! #{})]
    (walk! base
           (fn [path] (let [p (relative base path)] (or (contains? with-tracked p) (not (kept-out? p)))))
           (fn [^Path path ^BasicFileAttributes attributes]
             (let [p (relative base path)]
               (when (or (contains? tracked p) (not (kept-out? p)))
                 (if-let [signature (when (.isRegularFile attributes) (signature path))]
                   (vswap! found assoc p signature)
                   (vswap! others conj p)))))
           (fn [_]))
    {:files @found :others @others}))

(defn- ensure-virtual-dirs! [fs path]
  (doseq [d (butlast (reductions #(str %1 "/" %2) "" (remove empty? (str/split path #"/"))))
          :when (seq d)]
    (when-not (mfs/exists? fs d) (mfs/mkdir fs d))))

(defn- write-virtual! [fs path ^bytes bs]
  (ensure-virtual-dirs! fs path)
  (with-open [^java.io.OutputStream out (mfs/-open-sink fs path false)]
    (.write out bs)))

(defn sync-in!
  "Make `root` hold the `project`: write files that differ, delete those that it
   no longer has. `known` is what this returned for the same directory before,
   `{path {:id :executable? :signature}}`, or nil."
  [{:keys [fs] :as project} ^File root known]
  (.mkdirs root)
  (let [want (tree project)
        base (.toPath root)
        there (fn [p] (signature (.resolve base (subs p 1))))]
    ;; First, since a file may be where the project has a directory now.
    (doseq [p (keys (:files (disk-files root want (kept-out project)))) :when (not (contains? want p))]
      (Files/deleteIfExists (disk-path root p)))
    (into {}
          (for [[p {:keys [executable?] :as entry}] want
                :let [before (get known p)]]
            [p (if (and before (= entry (dissoc before :signature)) (= (:signature before) (there p)))
                 before
                 (let [path (write-disk! root p (or (mfs/read-bytes fs p) (byte-array 0)) executable?)]
                   (assoc entry :signature (signature path))))]))))

(defn sync-out!
  "Bring what a program changed under `root` back into the `project`: files
   written or created since `known`, the answer of `sync-in!`, and files deleted.
   Returns their paths as `:written` and `:deleted`, and as `:left` those that are
   too large or too many, or that the project does not take, `[path reason]`."
  [{:keys [fs] :as project} ^File root known]
  (let [base (.toPath root)
        {:keys [files others]} (disk-files root known (kept-out project))
        changed (sort-by key (remove (fn [[p signature]] (= signature (:signature (get known p)))) files))
        ;; A file that only cannot be read is still there.
        deleted (sort (remove #(or (contains? files %) (Files/isRegularFile (.resolve base (subs ^String % 1)) no-follow)) (keys known)))
        refuse (fn [e] (when-not (= :dvergr.sandbox.mounts/refused (:type (ex-data e))) (throw e)) "read-only")
        result (reduce
                (fn [{:keys [bytes] :as result} [p [size]]]
                  (let [path (.resolve base (subs p 1))]
                    (cond
                      (< max-file-bytes size) (update result :left conj [p "larger than 10 MB"])
                      (or (< max-written-bytes (+ bytes size)) (<= max-written-files (count (:written result))))
                      (update result :left conj [p "too much written at once"])
                      :else
                      (if-let [bs (read-disk path)]
                        (let [run? (executable? path) {was? :executable?} (get known p)
                              same? (and (contains? known p) (Arrays/equals ^bytes bs ^bytes (mfs/read-bytes fs p)))]
                          (if (and same? (= run? was?))
                            result
                            (try
                              (when-not same? (write-virtual! fs p bs))
                              (when (not= run? (boolean was?)) (mfs/chmod fs p (if run? 0755 0644)))
                              (-> result (update :written conj p) (update :bytes + size))
                              (catch clojure.lang.ExceptionInfo e (update result :left conj [p (refuse e)])))))
                        result))))
                {:written [] :deleted [] :left [] :bytes 0} changed)
        result (reduce (fn [result p]
                         (try (when (mfs/exists? fs p) (mfs/delete fs p))
                              (update result :deleted conj p)
                              (catch clojure.lang.ExceptionInfo e (update result :left conj [p (refuse e)]))))
                       result deleted)]
    (when (seq others) (log/debug ::not-synced {:paths (take 20 others)}))
    (dissoc result :bytes)))

;; ---------------------------------------------------------------------------
;; Mirrors

(defonce ^:private mirrors
  ;; Canonical path -> its lock and what `sync-in!` knows of it. One for all
  ;; shells over the same workspace.
  (atom {}))

(defn- mirror [^File directory]
  (let [k (.getCanonicalPath directory)]
    (get (swap! mirrors update k #(or % {:lock (Object.) :known (atom nil)})) k)))

(def ^:private unused-ms (* 24 60 60 1000))

(defn sweep!
  "Delete the mirrors under `directory` that no program used for a day: those of
   Runs that are over."
  [^File directory]
  (doseq [^File old (.listFiles directory)
          :when (and (directory? (.toPath old))
                     (< (.lastModified old) (- (System/currentTimeMillis) unused-ms)))
          :let [prefix (str (.getCanonicalPath old) File/separator)
                inside (filter #(str/starts-with? (key %) prefix) @mirrors)]]
    (try
      ((reduce (fn [f [_ {:keys [lock]}]] (fn [] (locking lock (f))))
               (fn [] (delete-tree! (.toPath old))) inside))
      (swap! mirrors #(apply dissoc % (map key inside)))
      (catch IOException e (log/warn ::not-swept {:directory (str old) :error (ex-message e)})))))

;; ---------------------------------------------------------------------------
;; Running

(def ^:private passed-on
  "What a program gets of the shell's own variables, besides those that an
   agent exported there."
  #{"LANG" "LC_ALL" "TZ"})

(defn- environment
  "The variables of a program: never those of the daemon, which has keys in its."
  [given installed]
  (let [host (System/getenv)
        chosen (into {} (remove (fn [[k v]] (and (= v (get host k)) (not (passed-on k))))) given)]
    (merge {"TERM" "dumb" "NO_COLOR" "1"} ; an agent reads the output
           (dissoc chosen "PATH" "HOME" "PWD" "OLDPWD")
           {"PATH" "/usr/local/bin:/usr/bin:/bin" "HOME" "/tmp"}
           (packages/environment installed (get chosen "PYTHONPATH")))))

(defn- limits [{:keys [mem-max cpu-quota tasks-max]}]
  (when (or mem-max cpu-quota tasks-max)
    (concat ["systemd-run" "--user" "--scope" "--quiet"]
            (when mem-max ["-p" (str "MemoryMax=" mem-max) "-p" "MemorySwapMax=0"])
            (when cpu-quota ["-p" (str "CPUQuota=" cpu-quota)])
            (when tasks-max ["-p" (str "TasksMax=" tasks-max)])
            ["--"])))

(defn command-line
  "The bubblewrap call for `argv`. `:binds` are `[directory path]` pairs that can be
   written, `:reads` those that can be read, `:more` arguments for bubblewrap. There is no
   way to turn the network on."
  [{:keys [binds reads more dir env] :as opts} argv]
  (vec (concat (limits opts)
               ["bwrap" "--unshare-all" "--die-with-parent" "--new-session" "--cap-drop" "ALL" "--clearenv"
                "--ro-bind" "/usr" "/usr" "--ro-bind" "/etc" "/etc"
                "--symlink" "usr/bin" "/bin" "--symlink" "usr/sbin" "/sbin"
                "--symlink" "usr/lib" "/lib" "--symlink" "usr/lib64" "/lib64"
                "--proc" "/proc" "--dev" "/dev" "--tmpfs" "/tmp"]
               (mapcat (fn [[from to]] ["--bind" from to]) binds)
               (mapcat (fn [[from to]] ["--ro-bind" from to]) reads)
               more
               (mapcat (fn [[k v]] ["--setenv" k v]) env)
               ["--chdir" dir "--"]
               argv)))

(def ^:private outer-environment
  "For bubblewrap and systemd-run themselves. A program can read that of the first
   process in the jail, so it has nothing else in it."
  (delay (into {"PATH" "/usr/local/bin:/usr/bin:/bin"}
               (filter (comp #{"XDG_RUNTIME_DIR" "DBUS_SESSION_BUS_ADDRESS"} key)) (System/getenv))))

(defn run!
  "Run `argv` in a jail as `command-line` has it and wait for it. Returns the exit
   code, 124 after `:timeout-ms`, 130 when the turn it is part of was stopped."
  [{:keys [in out err timeout-ms] :as opts} argv]
  (let [{:keys [^Process proc] :as running}
        (process/process (cond-> {:cmd (command-line opts argv) :env @outer-environment}
                           in (assoc :in in) out (assoc :out out) err (assoc :err err)))
        turn dproc/*current-process*
        until (+ (System/currentTimeMillis) (or timeout-ms default-timeout-ms))]
    (loop []
      (let [reason (cond (.waitFor proc 100 TimeUnit/MILLISECONDS) :done
                         (< until (System/currentTimeMillis)) 124
                         (and turn (dproc/aborted? turn)) 130)]
        (case reason
          nil (recur)
          :done (:exit @running)
          (do (process/destroy-tree running)
              (.destroyForcibly proc)
              ;; The output of what was killed is complete then.
              @running
              reason))))))

(defn- say! [wrapped err & lines]
  (when (and err (seq lines)) (host/-write-string! wrapped err (str (str/join "\n" lines) "\n"))))

(defn- left-text [left]
  (when (seq left)
    (into ["Not kept in the workspace:"]
          (concat (map (fn [[p reason]] (str "  " (subs p 1) " (" reason ")")) (take 10 left))
                  (when (< 10 (count left)) [(str "  and " (- (count left) 10) " more")])))))

(defn- spawn!
  [wrapped fs conn ^File directory {:keys [timeout-ms on-exit] :as opts} {:keys [cmd args dir extra-env in out err background?]}]
  (let [{:keys [at system dir] :as project} (project-at fs conn dir)
        root (io/file directory (if system (str "projects/" (mounts/sha256 (.getBytes ^String system "UTF-8"))) "home/agent"))
        {:keys [lock known]} (mirror root)
        argv (packages/program (into [cmd] args))
        start (System/currentTimeMillis)
        once (or (:once opts) (when @available? run!))
        opts (cond-> opts (not once) (dissoc :packages))
        ;; bubblewrap ends a program with its command, so it is waited for
        background? (boolean (and background? (:run opts)))
        limited (fn [more] (merge (select-keys opts [:mem-max :cpu-quota :tasks-max]) more))
        context {:fs (:fs project) :at at :dir dir :opts opts
                 :run! (fn [more argv] (if once (once (limited more) argv) 126))}
        finish (fn [exit said]
                 (apply say! wrapped err (concat (when-not (zero? exit) said)
                                                 (when (= 124 exit) [(str "Stopped after " (quot (- (System/currentTimeMillis) start) 1000) " seconds.")])))
                 exit)]
    ;; One program at a time over a mirror: syncs must not interleave.
    (locking lock
      (.setLastModified directory start)
      (if-let [{:keys [exit said]} (packages/handle! context argv out err)]
        (finish exit said)
        (let [_ (reset! known (sync-in! project root @known))
              installed (packages/installed context)
              exit ((:run opts run!)
                    (limited {:binds [[(str root) at]] :more (packages/binds installed) :installed (packages/directories installed)
                              :dir dir :env (environment extra-env installed)
                              :in in :out out :err err :timeout-ms timeout-ms :background? background?})
                    argv)
              {:keys [written left]} (sync-out! project root @known)
              after (tree project)
              back (set written)]
        ;; What came back is known now, so that the next program need not write it.
        ;; A file that somebody else changed meanwhile is not.
          (reset! known (into {} (for [[p entry] after
                                       :when (or (back p)
                                                 (and (= entry (dissoc (get @known p) :signature))
                                                      (not-any? #(= p (first %)) left)))
                                       :let [signature (signature (.resolve (.toPath root) (subs p 1)))]
                                       :when signature]
                                   [p (assoc entry :signature signature)])))
          (finish exit (packages/hints context installed argv))
          (apply say! wrapped err (left-text left))
          (when on-exit
            (try (on-exit {:command (into [cmd] args) :exit exit :system system :background? background?
                           :duration-ms (- (System/currentTimeMillis) start)
                           :tree (update-vals after :id)})
                 (catch Exception e (log/warn ::on-exit-failed {:error (ex-message e)}))))
          exit)))))

(defn host
  "A host for the builtin host's fallback: every spawn is a program in the jail,
   see the namespace. `fs` is the shell's filesystem, `conn` the workspace descriptor,
   standalone connection or nil, `directory` is for the mirrors, and `current` an atom
   with the `settings` that hold now. Everything else is `wrapped`'s."
  [wrapped fs conn ^File directory current]
  (reify host/Host
    (-write-string!    [_ sink s]  (host/-write-string! wrapped sink s))
    (-read-all-string  [_ source]  (host/-read-all-string wrapped source))
    (-close!           [_ io]      (host/-close! wrapped io))
    (-string-sink      [_]         (host/-string-sink wrapped))
    (-sink->string     [_ sink]    (host/-sink->string wrapped sink))
    (-string-source    [_ s]       (host/-string-source wrapped s))
    (-open-file-sink   [_ p ap?]   (host/-open-file-sink wrapped p ap?))
    (-open-file-source [_ p]       (host/-open-file-source wrapped p))
    (-file-info        [_ p]       (host/-file-info wrapped p))
    (-read-file        [_ p]       (host/-read-file wrapped p))
    (-make-pipe        [_]         (host/-make-pipe wrapped))
    (-async            [_ thunk]   (host/-async wrapped thunk))
    (-await            [_ h]       (host/-await wrapped h))
    (-spawn [_ spawn-opts]
      (let [opts (or @current (throw (ex-info "Programs are switched off in this room" {:type ::off})))
            _ (when-not (.exists directory)
                (some-> (.getParentFile directory) sweep!)
                (.mkdirs directory))
            exit (spawn! wrapped fs conn directory opts spawn-opts)]
        {:handle nil :wait (constantly exit)}))))
