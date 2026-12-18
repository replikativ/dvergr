(ns dvergr.substrate.log
  "The logging backend. Call sites log through `replikativ.logging`, the
   facade the replikativ libraries (datahike, konserve, spindel, ...) use, over
   Trove:

     (require '[replikativ.logging :as log])
     (log/info :daemon/start \"Starting\" {:agents 3})

   An exception goes under `:error` in the data (`{:error e}`): the record
   carries it, and the log file shows its stack trace. A level chosen at run
   time: `(log/log (if retrying? :warn :error) :myapp/op \"Failed\" data)`.

   This namespace decides where the records go. Until `init!` or `to-file!`,
   Trove's console backend prints them; after, they go to the log file
   (default `.dvergr/dvergr.log`, see `dvergr.substrate.paths`), records below
   the minimum level (`:info`) dropped, the file rotated at 4 MiB with 8 old
   parts kept. One background thread writes them, so code that logs (a
   Spindel body, say) does no file I/O."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.substrate.paths :as paths]
            [replikativ.logging :as log]
            [taoensso.trove :as trove]))

(defn default-log-file
  "The default log path: `.dvergr/dvergr.log` under the project state root."
  []
  (paths/log-file))

(def ^:private level-rank
  {:trace 10 :debug 20 :info 50 :warn 60 :error 70 :fatal 80 :report 90})

(defonce ^:private min-level (atom :info))

(defn set-min-level!
  "Records below `level` (∈ :trace :debug :info :warn :error) are dropped."
  [level]
  {:pre [(contains? level-rank level)]}
  (reset! min-level level))

(defn- loggable? [level]
  (>= (level-rank level 0) (level-rank @min-level)))

(defn- record
  "A Trove call as a map: `{:inst :level :ns :coords :id :msg :data :error}`."
  [ns coords level id lazy_]
  (let [{:keys [msg data error]} (force lazy_)]
    (cond-> {:inst (java.time.Instant/now) :level level :ns ns}
      coords (assoc :coords coords)
      id (assoc :id id)
      msg (assoc :msg msg)
      (seq data) (assoc :data data)
      error (assoc :error error))))

(defn- stack-trace ^String [^Throwable error]
  (let [w (java.io.StringWriter.)]
    (.printStackTrace error (java.io.PrintWriter. w))
    (str w)))

(defn format-record
  "One record as log-file text: a line with time, level, namespace and line,
   id and message; then the data and the exception's stack trace, if any."
  ^String [{:keys [inst level ns coords id msg data error]}]
  (str (str/join " " (remove nil? [(str (or inst (java.time.Instant/now)))
                                   (str/upper-case (name level))
                                   (str ns (when-let [[line] coords] (str ":" line)))
                                   (some-> id str)
                                   msg]))
       "\n"
       (when data (str "  data: " (pr-str data) "\n"))
       (when error (str "  error: " (stack-trace error)))))

(defn- rotate!
  "Shift `path.1` … `path.(parts-1)` up by one (the oldest goes), then
   `path` to `path.1`."
  [^java.io.File file parts]
  (let [part #(io/file (str file "." %))]
    (.delete ^java.io.File (part parts))
    (doseq [i (range (dec parts) 0 -1)
            :let [^java.io.File from (part i)]
            :when (.exists from)]
      (.renameTo from (part (inc i))))
    (.renameTo file (part 1))))

(defn- file-writer
  "A function writing one record to the file at `path`, rotating it when it
   grows past `max-bytes` and keeping `parts` old files (`path.1` the newest)."
  [path {:keys [max-bytes parts] :or {max-bytes (* 4 1024 1024) parts 8}}]
  (let [^java.io.File file (.getAbsoluteFile (io/file (str path)))
        lock (Object.)
        writer (volatile! nil)]
    (fn write! [record]
      (let [text (format-record record)]
        (locking lock
          (when (and @writer (> (.length file) (long max-bytes)))
            (.close ^java.io.Writer @writer)
            (vreset! writer nil)
            (rotate! file parts))
          (when-not @writer
            (some-> (.getParentFile file) .mkdirs)
            (vreset! writer (io/writer file :append true :encoding "UTF-8")))
          (doto ^java.io.Writer @writer
            (.write text)
            (.flush)))))))

(defonce ^:private background (atom nil))

(defn- stop-background!
  "Stop the current background writer after it wrote what it holds."
  []
  (when-let [{:keys [^java.util.concurrent.BlockingQueue queue ^Thread thread]} @background]
    (reset! background nil)
    (.put queue ::stop)
    (.join thread 5000)))

(defonce ^:private shutdown-hook
  (delay (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop-background!))))

(defn- background-log-fn
  "A Trove log-fn that hands loggable records to one background thread
   calling `write!`, as Telemere's handlers did: a body that logs does no
   I/O. The record (its data forced, its time taken) is made on the calling
   thread. Holds up to `buffer` records; past that a record is dropped, and
   the next written one is preceded by a warning with the count."
  [write! {:keys [buffer] :or {buffer 1024}}]
  (stop-background!)
  @shutdown-hook
  (let [queue (java.util.concurrent.ArrayBlockingQueue. (int buffer))
        dropped (java.util.concurrent.atomic.AtomicLong.)
        write-safely! #(try (write! %) (catch Throwable _ nil))
        thread (doto (Thread. ^Runnable
                      (fn []
                        (loop []
                          (let [r (.take queue)]
                            (when-not (= ::stop r)
                              (let [n (.getAndSet dropped 0)]
                                (when (pos? n)
                                  (write-safely! {:inst (java.time.Instant/now) :level :warn
                                                  :ns "dvergr.substrate.log" :id ::dropped
                                                  :msg (str n " log record(s) dropped: the writer fell behind")})))
                              (write-safely! r)
                              (recur)))))
                              "dvergr-log-writer")
                 (.setDaemon true)
                 (.start))]
    (reset! background {:queue queue :thread thread})
    (fn log-fn:background [ns coords level id lazy_]
      (when (loggable? level)
        (when-not (.offer queue (record ns coords level id lazy_))
          (.incrementAndGet dropped))))))

(defn file-log-fn
  "A Trove log-fn that appends loggable records to the file at `path`,
   rotating it when it grows past `:max-bytes` (4 MiB) and keeping `:parts`
   (8) old files (`path.1` the newest). With `:background? true` (what
   `to-file!` uses) one background thread writes, see `background-log-fn`;
   otherwise the calling thread does."
  ([path] (file-log-fn path {}))
  ([path {:keys [background?] :as opts}]
   (let [write! (file-writer path opts)]
     (if background?
       (background-log-fn write! opts)
       (fn log-fn:file [ns coords level id lazy_]
         (when (loggable? level)
           (write! (record ns coords level id lazy_))))))))

(defn capture
  "Calls `f` with this thread's log records (those at or above the minimum
   level) captured rather than written. Returns `{:value :error :logs}`: the
   value of `(f)`, or the Throwable it threw, and the records, each
   `{:level :ns :coords :id :msg :data :error}`. For tests."
  [f]
  (let [logs (atom [])
        result (binding [trove/*log-fn* (fn [ns coords level id lazy_]
                                          (when (loggable? level)
                                            (swap! logs conj (record ns coords level id lazy_))))]
                 (try {:value (f)}
                      (catch Throwable t {:error t})))]
    (assoc result :logs @logs)))

(defmacro with-logs
  "Evaluates `body` with its log records captured: `{:value :error :logs}`,
   see `capture`."
  [& body]
  `(capture (fn [] ~@body)))

(defn- jul-handler
  "A java.util.logging handler that hands each record (INFO and up) to
   Trove."
  ^java.util.logging.Handler []
  (let [fmt (java.util.logging.SimpleFormatter.)]
    (doto (proxy [java.util.logging.Handler] []
            (publish [^java.util.logging.LogRecord r]
              (when (.isLoggable ^java.util.logging.Handler this r)
                (let [v (.intValue (.getLevel r))
                      level (cond (>= v 1000) :error (>= v 900) :warn :else :info)]
                  (log/log level :jul/record (.formatMessage fmt r)
                           (cond-> {:logger (.getLoggerName r)}
                             (.getThrown r) (assoc :error (.getThrown r)))))))
            (flush [])
            (close []))
      (.setLevel java.util.logging.Level/INFO))))

(defn to-file!
  "Send the log records (Trove, so replikativ.logging, and java.util.logging)
   to the file at `path` instead of the console, leaving stdout and stderr
   alone: a command line tool keeps stdout for its own output
   (`dvergr.catalog.room-run`)."
  [path]
  ;; JUL (java.util.logging; Lucene uses it): its console handlers go, and
  ;; its records reach Trove, so the same file
  (let [root (java.util.logging.Logger/getLogger "")]
    (doseq [h (into [] (.getHandlers root))]
      (.removeHandler root h))
    (.addHandler root (jul-handler)))
  (trove/set-log-fn! (file-log-fn path {:background? true})))

(defn init!
  "Configure logging. Call once at program entry before starting the daemon.
   - Redirects System.out, System.err, *out* and *err* to the log file
     (captures JVM module warnings and anything else printed)
   - Sends the log records there too (`to-file!`)"
  ([] (init! (default-log-file)))
  ([path]
   ;; JLine (spindel-tui) uses the raw TTY fd directly, NOT System.out, so
   ;; redirecting System.out here does NOT break the TUI terminal rendering.
   (some-> (io/file (str path)) .getAbsoluteFile .getParentFile .mkdirs)
   (let [fos (java.io.FileOutputStream. (io/file (str path)) true)
         ps  (java.io.PrintStream. fos true "UTF-8")
         pw  (java.io.PrintWriter. (java.io.OutputStreamWriter. fos "UTF-8") true)]
     (System/setOut ps)
     (System/setErr ps)
     (alter-var-root #'*out* (constantly pw))
     (alter-var-root #'*err* (constantly pw)))
   (to-file! path)))
