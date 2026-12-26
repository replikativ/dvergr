(ns dvergr.intake.packages
  "Packages for the programs of `dvergr.intake.jail`, from PyPI and npm.

   Programs have no network. `pip install -r requirements.txt` and `npm install`
   are a step of their own instead: it can reach the registries and nothing else,
   and it sees the files that name the packages and nothing else of the project. No
   code of a package runs in it: only wheels are installed, and no scripts of npm
   packages.

   The network of that step is a proxy in this process. The step itself has none
   either, only a Unix socket that leads there, and the proxy connects to
   `default-hosts` or those of the setting `:packages {:hosts …}`.

   What is installed is kept once for all projects under the state root
   (`packages/`), by a digest of what was asked for, and programs can read it. It is
   there whenever the project asks for the same: a fork, a later Run or another room
   need not install again."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [dvergr.substrate.paths :as paths]
            [jsonista.core :as json]
            [muschel.fs :as mfs]
            [replikativ.logging :as log])
  (:import [java.io File InputStream OutputStream]
           [java.net InetSocketAddress Socket StandardProtocolFamily URI UnixDomainSocketAddress]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpResponse$BodyHandlers]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.file CopyOption Files LinkOption StandardCopyOption]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.util.concurrent.atomic AtomicLong]))

(def default-hosts
  "Where packages come from."
  #{"pypi.org" "files.pythonhosted.org" "registry.npmjs.org"})

(def ^:private max-download-bytes (* 2 1024 1024 1024))
(def ^:private unused-ms (* 30 24 60 60 1000))

(def ^:private pip
  "Not every machine has pip. Its wheel runs as it is."
  {:name "pip-26.3.1-py3-none-any.whl"
   :url "https://files.pythonhosted.org/packages/81/58/267b69da183283de67d6f1567dca30b7725f556a5a96451a096e426097e4/pip-26.3.1-py3-none-any.whl"
   :sha256 "5a08f47025d7d2502ca1434017098ba9ad26ab253cbfde8065aa4accc0d22afb"})

(defn- digest [^bytes bs]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") bs))))

(defn- key-of [& parts] (digest (.getBytes (pr-str parts) "UTF-8")))

(defn- store ^File [] (io/file (str (paths/path "packages"))))

(defn- delete-tree! [^File file]
  (when-not (Files/isSymbolicLink (.toPath file))
    (run! delete-tree! (.listFiles file)))
  (Files/deleteIfExists (.toPath file)))

(defn- temporary ^File [parent prefix]
  (.toFile (Files/createTempDirectory (.toPath (doto (io/file parent) .mkdirs)) prefix (make-array FileAttribute 0))))

;; ---------------------------------------------------------------------------
;; The way to the registries

(defn- pump [^InputStream in ^OutputStream out ^AtomicLong left]
  (let [buffer (byte-array 65536)]
    (loop []
      (let [n (.read in buffer)]
        (when (and (pos? n) (<= 0 (.addAndGet left (- n))))
          (.write out buffer 0 n)
          (.flush out)
          (recur))))))

(defn- request-line
  "The first line of an HTTP request, read up to the empty line after its headers."
  [^InputStream in]
  (loop [text (StringBuilder.)]
    (let [c (.read in)]
      (cond
        (or (neg? c) (< 8192 (.length text))) nil
        :else (do (.append text (char c))
                  (if (str/ends-with? (str text) "\r\n\r\n") (first (str/split-lines (str text))) (recur text)))))))

(defn- connect!
  "Serve one connection: `CONNECT host:443` for one of `hosts`, nothing else."
  [^SocketChannel channel hosts left]
  (with-open [channel channel]
    (let [in (Channels/newInputStream channel) out (Channels/newOutputStream channel)
          answer! (fn [text] (.write out (.getBytes (str "HTTP/1.1 " text "\r\n\r\n") "UTF-8")) (.flush out))
          [_ host] (some->> (request-line in) (re-matches #"CONNECT ([A-Za-z0-9.-]+):443 HTTP/1\.[01]"))]
      (if-not (contains? hosts (some-> host str/lower-case))
        (do (log/warn ::refused {:host host}) (answer! "403 Forbidden"))
        (with-open [socket (Socket.)]
          (.connect socket (InetSocketAddress. ^String host 443) 20000)
          (answer! "200 Connection established")
          (let [up (Thread/startVirtualThread
                    #(try (pump in (.getOutputStream socket) left)
                          (.shutdownOutput socket)
                          (catch java.io.IOException _)))]
            (try (pump (.getInputStream socket) out left)
                 (finally (.close socket) (.interrupt up)))))))))

(defn- with-proxy
  "Call `f` while a proxy to `hosts` listens at the Unix socket `file`."
  [^File file hosts f]
  (let [left (AtomicLong. max-download-bytes)]
    (with-open [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
      (.bind server (UnixDomainSocketAddress/of (.toPath file)))
      (Thread/startVirtualThread
       #(try (while true
               (let [channel (.accept server)]
                 (Thread/startVirtualThread
                  (fn [] (try (connect! channel hosts left)
                              (catch java.io.IOException _)
                              (catch java.nio.channels.UnresolvedAddressException _))))))
             (catch java.nio.channels.ClosedChannelException _)))
      (f))))

(defn- pip-wheel! ^File []
  (let [{:keys [name url sha256]} pip file (io/file (store) name)]
    (locking pip
      (when-not (.exists file)
        (let [client (-> (HttpClient/newBuilder) (.followRedirects HttpClient$Redirect/NEVER) .build)
              bytes (.body (.send client (-> (HttpRequest/newBuilder (URI. url)) .build) (HttpResponse$BodyHandlers/ofByteArray)))]
          (when-not (= sha256 (digest bytes)) (throw (ex-info "This is not the expected pip" {:url url})))
          (.mkdirs (store))
          (let [part (io/file (store) (str name "." (random-uuid)))]
            (io/copy bytes part)
            (Files/move (.toPath part) (.toPath file) (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))))))
    file))

;; ---------------------------------------------------------------------------
;; What a project asks for

(def ^:private version
  (memoize (fn [& argv] (str/trim (:out (apply shell/sh argv))))))

(defn- text-of
  "A file of the project as text. Not from the mirror, where a program may have put
   a link to any file of the host."
  [{:keys [fs]} path]
  (some-> (mfs/read-bytes fs path) (String. "UTF-8")))

(defn- upwards
  "The directory `dir` of the project and those above it."
  [{:keys [at dir]}]
  (let [inner (subs dir (count at))]
    (take-while some? (iterate #(when-not (= "" %) (subs % 0 (.lastIndexOf ^String % "/"))) inner))))

(defn- names-in [{:keys [fs]} dir]
  (into #{} (comp (filter #(= :file (:type %))) (map :name)) (mfs/list-dir fs (if (= "" dir) "/" dir))))

(def ^:private requirements-file #"(?i)([a-z0-9]+[-_.])?requirements([-_.][a-z0-9_.-]+)?\.txt")

(def ^:private declared
  ;; pyproject.toml -> its requirements
  (atom {}))

(defn- pyproject-requirements [{:keys [run!]} text]
  (or (get @declared text)
      (let [out (java.io.ByteArrayOutputStream.)
            exit (run! {:dir "/tmp" :env {"PATH" "/usr/bin:/bin"} :timeout-ms 20000
                        :in (io/input-stream (.getBytes ^String text "UTF-8")) :out out}
                       ["python3" "-c" (slurp (io/resource "dvergr/packages/requirements.py"))])
            found (if (zero? exit) (str out) "")]
        (swap! declared #(assoc (if (< (count %) 256) % {}) text found))
        found)))

(defn- without-itself
  "The project is on the path of its programs, so nothing has to install it."
  [text]
  (->> (str/split-lines text)
       (remove #(re-matches #"\s*(-e|--editable)?\s*\.(\[[^\]]*\])?\s*" %))
       (str/join "\n")))

(defn- python-wants
  "`{:dir :files :key}` of the nearest directory that says which Python packages it
   needs, or nil."
  [context]
  (some (fn [dir]
          (let [names (names-in context dir)
                files (into (sorted-map)
                            (concat
                             (for [name names :when (re-matches requirements-file name)]
                               [name (without-itself (str (text-of context (str dir "/" name))))])
                             (when (names "pyproject.toml")
                               (let [found (pyproject-requirements context (str (text-of context (str dir "/pyproject.toml"))))]
                                 (when-not (str/blank? found) [["pyproject.txt" found]])))))]
            (when (or (seq files) (names "pyproject.toml"))
              {:dir dir :files files :key (key-of :python (version "python3" "--version") files)})))
        (upwards context)))

(defn- node-wants [context]
  (some (fn [dir]
          (when-let [package (text-of context (str dir "/package.json"))]
            (let [lock (text-of context (str dir "/package-lock.json"))]
              {:dir dir :package package :lock lock
               :key (key-of :node (version "node" "--version") package lock)})))
        (upwards context)))

(defn- kept
  "The directory of what is installed for `wants`. Node packages find each other through
   the name of theirs."
  ^File [kind {:keys [key]}]
  (cond-> (io/file (store) (str (name kind) "-" key)) (= :node kind) (io/file "node_modules")))

(defn- used!
  "So that `sweep!` leaves what is `kept` here."
  [^File directory]
  (let [top (if (= "node_modules" (.getName directory)) (.getParentFile directory) directory)]
    (.setLastModified top (System/currentTimeMillis))))

;; ---------------------------------------------------------------------------
;; For programs

(defn program
  "`argv` as this machine has it."
  [[cmd & args :as argv]]
  (case cmd
    "python" (into ["python3"] args)
    "pip3" (into ["pip"] args)
    argv))

(defn- python? [cmd] (boolean (re-matches #"python3?|pip3?|pytest|ruff|mypy|black" cmd)))
(defn- node? [cmd] (contains? #{"node" "npm" "npx"} cmd))

(defn installed
  "What is installed of that which the project of `context` asks for, as
   `:python` and `:node`."
  [{:keys [at opts] :as context}]
  (let [commands (set (:commands opts))
        found (fn [kind wants path]
                (when wants
                  (let [directory (kept kind wants)]
                    (if (.isDirectory directory)
                      (do (used! directory)
                          {:directory directory :path path})
                      {:missing? true :files (keys (:files wants))
                       :any? (boolean (or (:package wants) (seq (:files wants))))}))))
        python (when (some python? commands) (python-wants context))
        node (when (some node? commands) (node-wants context))]
    {:at at
     :python (found :python python "/packages/python")
     :sources (when python [(str at (:dir python)) (str at (:dir python) "/src")])
     :node (found :node node (str at (:dir node) "/node_modules"))}))

(def ^:private overlay?
  "Whether programs can have a node_modules to write to, as many put caches there.
   What they write is gone afterwards."
  (delay (try (zero? (:exit (shell/sh "bwrap" "--ro-bind" "/" "/" "--overlay-src" "/etc" "--tmp-overlay" "/mnt" "true")))
              (catch java.io.IOException _ false))))

(defn directories
  "Where a program finds what is installed, {path directory}."
  [{:keys [python node]}]
  (into {} (for [{:keys [directory path]} [python node] :when directory] [path (str directory)])))

(defn binds
  "Arguments for bubblewrap."
  [{:keys [python node]}]
  (concat (when (:directory python) ["--ro-bind" (str (:directory python)) (:path python)])
          (when (:directory node)
            (if @overlay?
              ["--overlay-src" (str (:directory node)) "--tmp-overlay" (:path node)]
              ["--ro-bind" (str (:directory node)) (:path node)]))))

(defn environment
  "Variables with which programs find what is installed, and Python the project."
  [{:keys [python sources]} python-path]
  (let [there (:path python)
        path (concat (when python-path [python-path]) sources (when (:directory python) [there]))]
    (cond-> {"npm_config_update_notifier" "false"}
      (seq path) (assoc "PYTHONPATH" (str/join ":" path))
      (:directory python) (assoc "PATH" (str there "/bin:/usr/local/bin:/usr/bin:/bin")))))

(defn hints
  "What to say when the program `argv` failed."
  [{:keys [opts]} {:keys [python node]} [cmd]]
  (let [command (cond (and (python? cmd) (:missing? python) (:any? python))
                      (if-let [file (some #(when-not (= "pyproject.txt" %) %) (:files python))]
                        (str "pip install -r " file)
                        "pip install -e .")

                      (and (node? cmd) (:missing? node)) "npm install")]
    (when command
      [(if (:packages opts)
         (str "The packages of this project are not installed. To install them, run: " command)
         "The packages of this project are not installed, and this room does not install any.")])))

;; ---------------------------------------------------------------------------
;; Installing

(defonce ^:private locks (atom {}))
(defn- lock-of [k] (get (swap! locks update k #(or % (Object.))) k))

(defn- sweep! []
  (doseq [^File old (.listFiles (store))
          :when (and (.isDirectory old) (< (.lastModified old) (- (System/currentTimeMillis) unused-ms)))]
    (try (delete-tree! old) (catch java.io.IOException e (log/warn ::not-swept {:error (ex-message e)})))))

(defn- install!
  "Run `argv` in a directory `/install` that has `files`, by way of the proxy.
   `finish!` gets the directory when that succeeded."
  [{:keys [run! opts]} {:keys [files argv tools]} out err finish!]
  (sweep!)
  (let [work (temporary (store) "installing-") sockets (temporary (System/getProperty "java.io.tmpdir") "pkg")]
    (try
      (doseq [[name text] files] (spit (doto (io/file work name) io/make-parents) text))
      (.mkdirs (io/file work "tmp"))
      (let [forward (if (= "npm" (first argv)) ["node" "/tools/forward.js"] ["python3" "/tools/forward.py"])]
        (doseq [name ["forward.py" "forward.js"]] (spit (io/file sockets name) (slurp (io/resource (str "dvergr/packages/" name)))))
        (with-proxy (io/file sockets "proxy") (set (or (:hosts (:packages opts)) default-hosts))
          (fn []
            (let [exit (run! {:binds [[(str work) "/install"]]
                              :reads (concat ["--ro-bind" (str sockets) "/tools"]
                                             (mapcat (fn [[file path]] ["--ro-bind" (str file) path]) tools))
                              :dir "/install" :out out :err err :timeout-ms (:timeout-ms opts)
                              :env {"PATH" "/usr/local/bin:/usr/bin:/bin" "HOME" "/tmp" "TMPDIR" "/install/tmp"
                                    "npm_config_cache" "/install/tmp/npm" "npm_config_update_notifier" "false"
                                    "HTTPS_PROXY" "http://127.0.0.1:8899" "HTTP_PROXY" "http://127.0.0.1:8899"}}
                             (into (conj forward "/tools/proxy") argv))]
              (when (zero? exit) (finish! work))
              exit))))
      (finally (delete-tree! sockets) (delete-tree! work)))))

(defn- keep! [^File from ^File to]
  (when-not (.exists to)
    (run! #(.mkdirs ^File %) [from (.getParentFile to)])
    (Files/move (.toPath from) (.toPath to) (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
    (used! to)))

(defn- pip! [context args out err]
  (let [{:keys [files] :as wants} (python-wants context)
        directory (when wants (kept :python wants))]
    (cond
      (not (and (= "install" (first args))
                (every? #(or (str/starts-with? % "-") (re-find #"\.txt$" %) (re-matches #"\.(\[[^\]]*\])?" %)) (rest args))))
      {:exit 2 :said ["Packages are those that the project asks for. Add them to requirements.txt or pyproject.toml, then run: pip install -r requirements.txt"]}
      (empty? files) {:exit 2 :said ["There is no requirements.txt here, and no pyproject.toml with dependencies."]}
      :else
      (locking (lock-of directory)
        (if (.isDirectory directory)
          {:exit 0}
          (let [wheel (pip-wheel!)
                exit (install! context
                               {:files (update-keys files #(str "wants/" %))
                                :tools {(str wheel) (str "/wheels/" (.getName wheel))}
                                :argv (concat ["python3" (str "/wheels/" (.getName wheel) "/pip") "install" "--isolated" "--quiet"
                                               "--disable-pip-version-check" "--no-input" "--no-cache-dir"
                                               "--proxy" "http://127.0.0.1:8899" "--only-binary" ":all:" "--target" "/install/python"]
                                              (mapcat (fn [name] ["-r" (str "wants/" name)]) (keys files)))}
                               out err (fn [work] (keep! (io/file work "python") directory)))]
            {:exit exit
             :said (when-not (zero? exit)
                     ["Only packages that come as wheels can be installed, since nothing of a package may run while it is installed."])}))))))

(defn- npm! [{:keys [fs] :as context} args out err]
  (let [{:keys [dir package lock] :as wants} (node-wants context)
        [names flags] ((juxt remove filter) #(str/starts-with? % "-") (rest args))
        ci? (= "ci" (first args))]
    (cond
      (nil? wants) {:exit 2 :said ["There is no package.json here."]}
      (not (and (every? #(re-matches #"(@[a-z0-9._-]+/)?[a-z0-9._-]+(@[\w.^~<>=*-]+)?" %) names)
                (every? #{"-D" "--save-dev" "-S" "--save" "--no-audit" "--no-fund" "--ignore-scripts" "--silent" "--quiet"} flags)))
      {:exit 2 :said ["Give names of packages, such as npm install --save-dev vitest@4. Other options cannot be used here."]}
      (and ci? (nil? lock)) {:exit 2 :said ["There is no package-lock.json. Run npm install first."]}
      :else
      (locking (lock-of (str "npm" (:key wants)))
        (if (and (empty? names) (.isDirectory (kept :node wants)))
          {:exit 0}
          (let [write! (fn [name before text]
                         (when-not (= before text)
                           (with-open [out ^OutputStream (mfs/-open-sink fs (str dir "/" name) false)]
                             (.write out (.getBytes ^String text "UTF-8")))))
                exit (install! context
                               {:files (cond-> {"package.json" package} lock (assoc "package-lock.json" lock))
                                :argv (concat ["npm" (if ci? "ci" "install")] names (filter #{"-D" "--save-dev"} flags)
                                              ["--ignore-scripts" "--no-audit" "--no-fund" "--loglevel=error"])}
                               out err
                               (fn [work]
                                 (let [text #(let [file (io/file work %)] (when (.isFile file) (slurp file)))
                                       [package-now lock-now] (map text ["package.json" "package-lock.json"])
                                       now {:key (key-of :node (version "node" "--version") package-now lock-now)}]
                                   (keep! (io/file work "node_modules") (kept :node now))
                                   (write! "package.json" package package-now)
                                   (when lock-now (write! "package-lock.json" lock lock-now)))))]
            {:exit exit}))))))

(defn handle!
  "Install packages if that is what `argv` is for. Returns the `:exit` code and lines
   to be `:said`, or nil if it is another program."
  [{:keys [opts] :as context} [cmd & args] out err]
  (when (or (= "pip" cmd)
            (and (= "npm" cmd) (contains? #{"install" "i" "add" "ci"} (first args)))
            (and (= "python3" cmd) (= ["-m" "pip"] (take 2 args))))
    (let [args (if (= "python3" cmd) (drop 2 args) args)]
      (cond
        (not (:packages opts)) {:exit 126 :said ["This room does not install packages."]}
        (= "npm" cmd) (npm! context args out err)
        :else (pip! context args out err)))))
