(ns dvergr.cli.main
  "CLI entry point: starts the daemon and an nREPL server, and optionally
   serves MCP. It has no user interface; Simmis is the application.

   Usage:
     clj -M:cli                       ; daemon + nREPL on :7888
     clj -M:cli -p 18080              ; pick the nREPL port
     clj -M:cli --mcp                 ; MCP on the home's socket (see bin/dvergr-mcp); --mcp-tcp adds 127.0.0.1:17888
     clj -M:cli --help

   The nREPL server is the integration seam for Claude Code, Cursor,
   Calva, or any nREPL client. From there rooms and agents are driven
   through `dvergr.core`, `dvergr.ops` and `dvergr.discourse`. The process
   stays up until it is stopped; the shutdown hook stops the daemon."
  (:require [clojure.java.io :as io]
            [clojure.tools.cli :as cli]
            [dvergr.substrate.paths :as paths]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.substrate.config :as config]
            [dvergr.substrate.log :as dvergr-log]
            [dvergr.system.rooms :as srooms]
            [nrepl.server :as nrepl]
            [replikativ.logging :as log])
  ;; AOT-compiled to a real Java entry class so the harness uberjar runs as
  ;; `java -jar dvergr-…-harness.jar` (see build.clj `harness`).
  (:gen-class))

(def ^:private cli-options
  [["-p" "--port PORT" "nREPL port"
    :default  7888
    :parse-fn #(Integer/parseInt %)]
   [nil  "--nrepl-port-file PATH" "Where to write the nREPL port"
    :default ".nrepl-port"]
   [nil  "--mcp"        "Also serve MCP on the home's Unix domain socket (clients connect through bin/dvergr-mcp)"]
   [nil  "--mcp-tcp"    "With --mcp, also on loopback TCP (--mcp-port): a TCP client sends its token to whoever holds the port"]
   [nil  "--mcp-port PORT" "MCP TCP port (with --mcp-tcp)"
    :default  17888
    :parse-fn #(Integer/parseInt %)]
   ["-h" "--help"       "Show this help"]])

(defn- write-nrepl-port-file!
  "Write the nREPL port to `path` (default `.nrepl-port` in the current
   working directory) so editors (CIDER, Calva, Cursive) and `clj-nrepl-eval`
   can auto-discover the connection without flags. Deletes on exit. A file
   that cannot be written stops the start, loudly: whoever asked for it
   (`bin/dvergr-mcp`) finds the daemon by it."
  [port path]
  (let [f (.getAbsoluteFile (io/file path))]
    (try
      (io/make-parents f)
      (spit f (str port))
      (.deleteOnExit f)
      (catch Throwable e
        (binding [*out* *err*]
          (println (str "[dvergr] Cannot write the nREPL port file " f ": " (.getMessage e))))
        (System/exit 1)))))

(defn- write-pid-file!
  "Record this daemon's pid in the state root (`daemon.pid`), so that
   `bin/dvergr-mcp` does not start a second daemon on the same state.
   Deletes on exit."
  []
  (let [f (io/file (paths/path "daemon.pid"))]
    (try
      (spit f (str (.pid (java.lang.ProcessHandle/current))))
      (.deleteOnExit f)
      (catch Throwable _))))

(defn- report-withheld-rooms!
  "Tell the console which Rooms could not be opened at the start, and why
   (`srooms/withheld-rooms`); the daemon runs without them."
  [^java.io.PrintStream console]
  (when-let [withheld (seq (srooms/withheld-rooms))]
    (.println console (str "\n[dvergr] " (count withheld) " room(s) could not be opened; "
                           "dvergr runs without them and leaves their data as it is:"))
    (doseq [{:room/keys [slug id] :keys [reason]} withheld]
      (.println console (str "[dvergr]   " (or slug id) ": " reason)))
    (when (some :stale? withheld)
      (.println console (str "[dvergr] Stores written by an older dvergr are not migrated. "
                             "To start fresh, stop dvergr and remove " (paths/home))))
    (.flush console)))

(defn -main [& args]
  (let [{:keys [options errors summary]} (cli/parse-opts args cli-options)]
    (cond
      (seq errors)
      (binding [*out* *err*]
        (run! println errors)
        (println)
        (println summary)
        (System/exit 1))

      (:help options)
      (do (println summary) (System/exit 0))

      :else
      (let [{:keys [port mcp mcp-tcp mcp-port nrepl-port-file]} options
            nrepl-server   (nrepl/start-server :port port)
            port           (:port nrepl-server) ; the bound one, when -p 0
            _              (write-nrepl-port-file! port nrepl-port-file)
            _              (write-pid-file!)
            d-ref          (atom nil)
            ;; The REAL console PrintStream, captured BEFORE `dvergr-log/init!`
            ;; redirects System.out/err + *out*/*err* to the log file — so a boot
            ;; failure can still be surfaced to the terminal.
            console        System/out
            shutdown-hook  (Thread.
                            (fn []
                              (when-let [d @d-ref]
                                (try (daemon/stop! d) (catch Throwable _)))
                              (try (nrepl/stop-server nrepl-server)
                                   (catch Throwable _))))]
        (.addShutdownHook (Runtime/getRuntime) shutdown-hook)
        (println (str "[dvergr] nREPL listening on port " port))
        (println (str "[dvergr] Logging to "             (dvergr-log/default-log-file)))
        (flush)
        (try
          (dvergr-log/init!)                 ; from here, console output goes to the log
          (let [d (try
                    (daemon/start-from-config!
                     (when mcp {:mcp (merge (:mcp (config/daemon-config))
                                            {:port mcp-port}
                                            (when mcp-tcp {:tcp true}))}))
                    (catch Throwable t
                      ;; Boot failed. `init!` has already redirected the console to
                      ;; the log, so the error would otherwise vanish and the
                      ;; process would linger as a bare nREPL (no message).
                      ;; Surface it on the captured real console, tear down, EXIT.
                      (log/error :daemon/start-failed "The daemon failed to start" {:error t})
                      (.println console (str "\n[dvergr] FAILED to start — " (.getMessage t)))
                      (.println console (str "[dvergr] full stack trace in the log: "
                                             (dvergr-log/default-log-file)))
                      (.flush console)
                      (try (.removeShutdownHook (Runtime/getRuntime) shutdown-hook)
                           (catch Throwable _))
                      (try (nrepl/stop-server nrepl-server) (catch Throwable _))
                      (System/exit 1)))]
            (reset! d-ref d)
            (report-withheld-rooms! console)
            (try
              ;; Block so the daemon stays up; the shutdown hook stops it.
              @(promise)
              (finally
                (daemon/stop! d)
                (reset! d-ref nil))))
          (finally
            (try (.removeShutdownHook (Runtime/getRuntime) shutdown-hook)
                 (catch Throwable _))
            (try (nrepl/stop-server nrepl-server) (catch Throwable _))))))))
