(ns dvergr.catalog.room-run
  "Benchmark a workflow bundle from a local directory, the way an MCP client
   does it:

     clojure -M -m dvergr.catalog.room-run path/to/competitors \\
       --models claude-haiku-4-5,codex-subscription-luna --repetitions 2 --home runs/competitors

   The directory is a bundle (workflow.edn, checker.clj, gold.edn, fixtures/),
   e.g. an export from `catalog_export` unpacked, or one `casepack-cli`
   wrote. `--home` is a dvergr home (default
   $DVERGR_HOME/workflow-runs/<bundle name>, or workflow-runs/<bundle name>
   without DVERGR_HOME): this process opens it with a
   headless daemon, creates the room <bundle name> there (once), writes the
   bundle into its workspace as workflows/<bundle name>/ (`room_write`), and
   runs `catalog_benchmark` into that room as the experiment <bundle name>.
   Running again resumes it: cells with a verdict made with the current
   inputs (system prompt, tools, resolved model) are kept, the others and
   the faulted ones run again; a changed bundle or model list is a new
   experiment in the same room. The ops are called in process
   (`dvergr.ops/invoke` on the home's daemon), not over an MCP transport. The Scorecard is printed (billed and list-price cost) and the
   report (`experiment_report`) printed to stdout, or written to `--report
   FILE`; the exit code is 1 when cells did not finish. stdout has progress
   lines and the report; the log goes to <home>/dvergr.log. Nothing is
   written outside the home.

   `--fake-models` enables the deterministic fake models on the home
   (`dvergr.model.fake`): `--models fake/replay` plays the bundle's
   scripts, a `:judge {:model \"fake/judge\"}` answers from its recorded
   judgements; free, for CI.

   `--candidates hybrid,rules` runs the bundle's program candidates of those
   names (workflow.edn `:candidates`, `dvergr.catalog.room/candidate-program`)
   beside the models; without `--models` they run alone."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.cli :as cli]
            [dvergr.principal :as principal]
            [datahike.blob :as blob]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.catalog.room :as room-wf]
            [dvergr.ops :as ops]
            [dvergr.rooms.files :as room-files]
            [dvergr.substrate.log :as log]
            [dvergr.system.home :as home]))

(def ^:private options
  [[nil "--models MODELS" "Comma-separated model ids or aliases" :parse-fn #(str/split % #",")]
   [nil "--candidates NAMES" "Comma-separated program candidates of the bundle (workflow.edn :candidates)"
    :parse-fn #(str/split % #",")]
   [nil "--repetitions N" "Attempts per model" :default 1 :parse-fn #(Integer/parseInt %)]
   [nil "--budget-dollars USD" "Budget per attempt, its grant (over workflow.edn's :budget-dollars; default: sized to the work, at least 2.00)"
    :parse-fn #(Double/parseDouble %) :validate [#(and (pos? %) (Double/isFinite %)) "Must be positive"]]
   [nil "--overdraft-dollars USD" "What each attempt may draw beyond its grant from the experiment's wallet (default: nothing)"
    :parse-fn #(Double/parseDouble %) :validate [#(and (pos? %) (Double/isFinite %)) "Must be positive"]]
   [nil "--max-total-dollars USD" "Do not start when the experiment may cost more than this (its grants, overdrafts and judge)"
    :parse-fn #(Double/parseDouble %) :validate [#(and (pos? %) (Double/isFinite %)) "Must be positive"]]
   [nil "--source SOURCE" (str "Where the attempts' money comes from: development (the room's development account) or "
                               "the id of a pool of its ledger. Needed, with --amount-dollars, when attempts are granted money")]
   [nil "--amount-dollars USD" "What this run may take from the source in all; what it does not spend returns there"
    :parse-fn #(Double/parseDouble %) :validate [#(and (pos? %) (Double/isFinite %)) "Must be positive"]]
   [nil "--top-up-dollars USD" (str "First pay this much into the room's development account (wallet_topup): a ledger "
                                    "entry, needs --who and --why. dvergr creates no money by itself")
    :parse-fn #(Double/parseDouble %) :validate [#(and (pos? %) (Double/isFinite %)) "Must be positive"]]
   [nil "--who NAME" "Who pays the top-up in"]
   [nil "--why TEXT" "What the top-up is for"]
   [nil "--timeout-ms MS" "Per attempt" :parse-fn #(Integer/parseInt %)]
   [nil "--max-model-steps N" "Model steps per attempt (1-256; over workflow.edn's :max-model-steps, default 128)"
    :parse-fn #(Integer/parseInt %) :validate [#(<= 1 % 256) "Must be from 1 to 256"]]
   [nil "--cases N" "A dataset's first N cases of a fixed shuffle (default all)" :parse-fn #(Integer/parseInt %)]
   [nil "--home DIR" (str "The dvergr home the experiment is kept in (default $DVERGR_HOME/workflow-runs/<bundle name>, "
                          "or workflow-runs/<bundle name> without DVERGR_HOME)")]
   [nil "--report FILE" "Write the report to FILE instead of printing it"]
   [nil "--check" "Only check and calibrate the bundle (in its room)"]
   [nil "--fake-models" "Enable the fake models (fake/replay, fake/judge) on the home"]
   ["-h" "--help"]])

;; ---------------------------------------------------------------------------
;; The bundle into the room, through room_files / room_write
;; ---------------------------------------------------------------------------

(defn- room-tree
  "`{path content-id}` of every file under `dir` of `room`'s workspace
   (relative to the workspace root, no leading slash), through `room_files`."
  [daemon room dir]
  (loop [todo [dir] acc []]
    (if-let [[d & more] (seq todo)]
      (let [entries (loop [offset 0 acc []]
                      (let [{:keys [entries next-offset]}
                            (try (ops/invoke daemon principal/local-principal :room/files {:room room :path d :offset offset})
                                 (catch clojure.lang.ExceptionInfo e
                                   (if (= :dvergr.rooms.files/not-found (:type (ex-data e))) {} (throw e))))
                            acc (into acc entries)]
                        (if next-offset (recur next-offset acc) acc)))]
        (recur (into (vec more) (keep #(when (= "dir" (name (:kind %))) (:path %)) entries))
               (into acc (keep #(when (= "file" (name (:kind %))) [(:path %) (:content-id %)]) entries))))
      (into {} (map (fn [[p id]] [(str/replace p #"^/+" "") id])) acc))))

(defn- batches
  "`files` (`{path content}`) in batches one `room_write` takes."
  [files]
  (let [size #(count (.getBytes (str (get (val %) "text" "")) "UTF-8"))]
    (reduce (fn [bs e]
              (let [cur (peek bs)]
                (if (and (seq cur)
                         (or (<= room-files/max-batch-files (count cur))
                             (< (* 3/4 room-files/max-batch-bytes) (+ (size e) (reduce + 0 (map size cur))))))
                  (conj bs [e])
                  (conj (pop bs) (conj cur e)))))
            [[]] (sort-by key files))))

(defn sync-bundle!
  "Make workflows/<name>/ of `room` exactly `files` (`{relative-path text}`):
   written, and what is no longer in the bundle removed, through the gated
   `room_write` (a commit per batch; what already is as given commits
   nothing). Returns the commits."
  [daemon room name files]
  (let [dir (str "workflows/" name)
        there (room-tree daemon room dir)
        ;; what is already there as given is not written again: a resumed
        ;; run writes nothing
        wanted (into {} (keep (fn [[p t]]
                                (let [path (str dir "/" p)]
                                  (when-not (= (get there path) (str (blob/blob-id (.getBytes ^String t "UTF-8"))))
                                    [path {"text" t}]))))
                     files)
        stale (remove #(contains? files (subs % (inc (count dir)))) (keys there))
        b (room-wf/bundle name files)
        write! (fn [batch]
                 (when (seq batch)
                   (:commit (ops/invoke daemon principal/local-principal :room/write
                                        {:room room :files (into {} batch)
                                         :message (str "Workflow bundle " name " " (subs (str (:id b)) 0 8))}))))]
    ;; removals first, on their own: a file the bundle turned into a
    ;; directory (fixtures/docs → fixtures/docs/q.txt) is gone before its
    ;; descendants are written
    (into [] (keep write!)
          (concat (batches (zipmap stale (repeat nil))) (batches wanted)))))

;; ---------------------------------------------------------------------------
;; The benchmark, through catalog_benchmark / job_status / experiment_report
;; ---------------------------------------------------------------------------

(defn- wait-for
  "The job's status once it is over and settled (its fixture room archived):
   the home closes after this. `on-progress` gets each new `:progress` (cells
   done of the total, faults, phase)."
  [daemon job on-progress]
  (loop [seen nil]
    (let [st (ops/invoke daemon principal/local-principal :job/status {:job (:id job) :wait-ms 20000})
          p (:progress st)]
      (when (and on-progress p (not= p seen)) (on-progress p))
      (if (or (= "running" (:status st)) (false? (:settled st))) (recur (or p seen)) st))))

(defn- verify!
  "Throw unless `found` (the content id of the bundle an op read from the
   room) is `b`'s."
  [b found]
  (when-not (= (str (:id b)) (some-> found str))
    (throw (ex-info (str "The room's workflows/" (:name b) "/ is not the bundle given")
                    {:type ::bundle-mismatch :expected (str (:id b)) :found found}))))

(defn benchmark!
  "Benchmark bundle `b` (with its `:files`, e.g. from `room-wf/read-dir`) in
   the home `home`, through the ops an MCP client calls: the room <name>
   (created once), the bundle written into its workspace, `catalog_benchmark`
   into that room as the experiment <name> (so running again resumes it),
   once more when cells faulted (`:fault-retries`, default 1), and the report
   from `experiment_report`. `:candidates` names the bundle's program
   candidates to run beside `:models` (alone when there are no models).
   `:parallelism`, `:params`, `:prompt`, `:overdraft-dollars`,
   `:max-total-dollars`, `:source` and `:amount-dollars` go to
   `catalog_benchmark`: attempts that are granted money take it from the
   source (`:development`, the room's development account, or a pool's id),
   the call in all at most the amount (a retry gets what the first job left
   of it), and without them nothing starts. `:top-up` (`{:dollars :who :why
   :id?}`) first pays into the room's development account through
   `wallet_topup`. `:on-funding`, a fn, gets what the experiment may cost
   at most (the job's `:funding`) before its cells start; `:judge-fn` and `:tier` cannot cross an op and are
   refused. With `:check?`, only `catalog_calibrate`. `:on-progress`, a fn,
   gets the job's progress whenever it changes. `:fake-models? true` enables
   the fake models on the home once it holds it
   (`dvergr.system.home/enable-fake-models!`).
   Returns `{:home :room :job :experiment :scorecard (the Scorecard) :failed-cells
   :report (Markdown)}`. The failed-cell count is nil if the job ended without
   a cell result or its in-process summary expired. With `:check?`, returns `{:home :room :calibration}`."
  [{:keys [name files] :as b} {:keys [home models candidates repetitions budget-dollars timeout-ms max-model-steps cases check?
                                      fault-retries parallelism params prompt on-progress fake-models?
                                      overdraft-dollars max-total-dollars on-funding
                                      source amount-dollars top-up]
                               :or {fault-retries 1} :as opts}]
  (when-not (re-matches #"[a-z0-9][a-z0-9-]*" (str name))
    (throw (ex-info (str "A bundle's name (its directory's) is lowercase letters, digits and dashes: " name)
                    {:type ::invalid-name :name name})))
  (when-not files
    (throw (ex-info "The bundle has no :files (read it with read-dir or bundle)" {:type ::no-files})))
  ;; what crosses the op is data: a function, or trust granted by the
  ;; caller, cannot
  (when-let [unsupported (seq (filter #(contains? opts %) [:judge-fn :tier]))]
    (throw (ex-info (str "Not through catalog_benchmark: " (vec unsupported)
                         " (promote the bundle for its tier; a judge is the bundle's :judge model)")
                    {:type ::unsupported-options :options (vec unsupported)})))
  (runner/with-home home
    (fn [daemon]
      ;; the process holds the home now: the one writer of its home.edn
      (when fake-models? (home/enable-fake-models!))
      (when-not (ops/resolve-room daemon name)
        (ops/invoke daemon principal/local-principal :room/create {:title (str "Workflow " (get-in b [:definition :title] name)) :slug name}))
      (sync-bundle! daemon name name files)
      ;; what the benchmark reads back from the room must be exactly the
      ;; bundle given (`verify!` on what calibrate/benchmark report)
      (if check?
        (let [c (ops/invoke daemon principal/local-principal :catalog/calibrate {:room name :name name})]
          (verify! b (:bundle c))
          {:home (str home) :room name :calibration c})
        (let [;; an explicit top-up of the room's development account, the
              ;; one way money enters
              _ (when top-up
                  (ops/invoke daemon principal/local-principal :wallet/topup
                              (cond-> {:room name :dollars (double (:dollars top-up))
                                       :who (:who top-up) :why (:why top-up)}
                                (:id top-up) (assoc :id (str (:id top-up))))))
              args (cond-> {:workflow (str name "/" name) :models (vec models) :room name :name name
                            :repetitions (or repetitions 1)}
                     source (assoc :source (if (keyword? source) (clojure.core/name source) (str source)))
                     (seq candidates) (assoc :candidates (vec candidates))
                     budget-dollars (assoc :budget-dollars (double budget-dollars))
                     overdraft-dollars (assoc :overdraft-dollars (double overdraft-dollars))
                     max-total-dollars (assoc :max-total-dollars (double max-total-dollars))
                     timeout-ms (assoc :timeout-ms timeout-ms)
                     max-model-steps (assoc :max-model-steps max-model-steps)
                     (number? cases) (assoc :cases cases)
                     (and cases (not (number? cases))) (assoc :case-ids (vec cases))
                     parallelism (assoc :parallelism parallelism)
                     params (assoc :params params)
                     prompt (assoc :prompt prompt))
              report-of (fn [exp-id job]
                          (ops/invoke daemon principal/local-principal :experiment/report
                                      (cond-> {:room name :title (get-in b [:definition :title]) :experiment exp-id}
                                        (get-in job [:result :scorecard])
                                        (assoc :scorecard (get-in job [:result :scorecard])))))
              ;; what a job took of `amount`, the amount it was given: what
              ;; its wallet was granted less what it returned, read from
              ;; its statement. A job without a wallet took nothing. When
              ;; the statement cannot be read, or does not say what the
              ;; wallet was granted and returned, the job counts as having
              ;; taken all it was given: an amount is never granted twice
              ;; because its first use could not be confirmed.
              taken (fn [job amount]
                      (let [{:keys [available no-wallet granted returned]}
                            (try (ops/invoke daemon principal/local-principal :run/spend {:room name :run (:id job)})
                                 (catch Throwable _ nil))]
                        (cond
                          no-wallet 0.0
                          (and available (number? granted) (number? returned)) (max 0.0 (- granted returned))
                          :else amount)))
              [done exp-id report]
              ;; the amount is the call's, and so is `max-total-dollars`:
              ;; a retry gets what the earlier jobs left of the lesser
              (loop [n 0 amount (if (and amount-dollars max-total-dollars)
                                  (min amount-dollars max-total-dollars)
                                  amount-dollars)]
                (let [{exp-id :experiment :as job}
                      (ops/invoke daemon principal/local-principal :catalog/benchmark
                                  (cond-> args amount (assoc :amount-dollars (double amount))))
                      ;; what it may cost at most, known before any cell starts
                      _ (when (and on-funding (zero? n)) (on-funding (:funding job)))
                      _ (try (verify! b (:bundle job))
                             (catch Throwable t
                               (ops/invoke daemon principal/local-principal :job/cancel {:job (:id job)})
                               (throw t)))
                      st (wait-for daemon job on-progress)
                      report (report-of exp-id st)]
                  ;; cells that faulted (a lost connection, a provider
                  ;; failure) run once more: the resume keeps the rest
                  ;; not when admission refused cells (an allowance): each
                  ;; call would grant a fresh share
                  ;; nor when its funding did not cover cells: a retry
                  ;; gets what is left of the amount, and none without any
                  (let [left (when amount (- amount (taken job amount)))]
                    (if (and (= "completed" (:status st)) (not (contains? #{"refused" "unfunded"} (:reason st)))
                             (or (pos? (or (get-in st [:result :failed-cells]) 0))
                                 (not (:complete report))) (< n fault-retries)
                             (or (nil? left) (pos? left)))
                      (recur (inc n) left)
                      [st exp-id report]))))
              ;; the job joined: its evaluations and their Runs have ended
              r (ops/resolve-room daemon name)
              failed-cells (get-in done [:result :failed-cells])
              scorecard (when-let [id (when (zero? (or failed-cells -1))
                                        (get-in done [:result :scorecard]))]
                          (experiment/scorecard r (parse-uuid id)))]
          {:home (str home) :room name :job done :experiment exp-id
           :scorecard scorecard
           :failed-cells (if scorecard 0 failed-cells)
           :report (if (and (nil? scorecard) (:complete report))
                     (str "No Scorecard was confirmed for this job. The stored experiment report follows.\n\n"
                          (:markdown report))
                     (:markdown report))})))))

(defn default-home
  "Where `room-run` keeps the bundle `name`'s experiment without `--home`:
   `$DVERGR_HOME/workflow-runs/<name>` when DVERGR_HOME is set (a home of its
   own beside the daemon's stores: a daemon may have the home itself open),
   else `workflow-runs/<name>` in the working directory."
  [name]
  (if-let [h (not-empty (System/getenv "DVERGR_HOME"))]
    (str (io/file h "workflow-runs" name))
    (str "workflow-runs/" name)))

(defn -main [& args]
  (let [{:keys [options arguments errors summary]} (cli/parse-opts args options)
        [dir] arguments]
    (cond
      (or (:help options) (not dir) (seq errors)
          (and (not (:check options)) (empty? (:models options)) (empty? (:candidates options))))
      (do (run! println errors) (println "Usage: room-run <bundle-dir> --models m1,m2 [--candidates c1,c2] [options]") (println summary)
          (System/exit (if (:help options) 0 1)))

      :else
      (let [b (room-wf/read-dir dir)
            home (or (:home options) (default-home (:name b)))
            log-file (str (io/file home "dvergr.log"))
            ;; stdout is for progress and the report; the daemon's log goes
            ;; to the home
            _ (log/to-file! log-file)
            _ (println "Bundle" (:name b) (str (:id b)) "in home" home)
            _ (println "Log:" log-file)
            {:keys [calibration scorecard failed-cells report job]}
            (benchmark! b (cond-> {:home home :models (:models options) :candidates (:candidates options)
                                   :repetitions (:repetitions options)
                                   :check? (:check options)
                                   :fake-models? (:fake-models options)
                                   :on-progress (fn [{:keys [cells-done cells-total faults phase]}]
                                                  (println (str "Progress: " cells-done
                                                                (when cells-total (str "/" cells-total))
                                                                " cells done"
                                                                (when (pos? (or faults 0)) (str ", " faults " faulted"))
                                                                " (" phase ")")))}
                            true (assoc :on-funding
                                        (fn [{:keys [total-dollars grants-dollars overdraft-dollars judge-dollars cells
                                                     source amount-dollars]}]
                                          (println (format "Funding: at most $%.2f (%d cells: grants $%.2f, overdraft $%.2f, judge $%.2f)"
                                                           (double (or total-dollars 0)) (long (or cells 0))
                                                           (double (or grants-dollars 0)) (double (or overdraft-dollars 0))
                                                           (double (or judge-dollars 0))))
                                          (when source
                                            (println (format "Source: %s, up to $%.2f" source (double (or amount-dollars 0)))))))
                            (:budget-dollars options) (assoc :budget-dollars (:budget-dollars options))
                            (:source options) (assoc :source (:source options))
                            (:amount-dollars options) (assoc :amount-dollars (:amount-dollars options))
                            (:top-up-dollars options) (assoc :top-up {:dollars (:top-up-dollars options)
                                                                      :who (:who options) :why (:why options)})
                            (:overdraft-dollars options) (assoc :overdraft-dollars (:overdraft-dollars options))
                            (:max-total-dollars options) (assoc :max-total-dollars (:max-total-dollars options))
                            (:timeout-ms options) (assoc :timeout-ms (:timeout-ms options))
                            (:max-model-steps options) (assoc :max-model-steps (:max-model-steps options))
                            (:cases options) (assoc :cases (:cases options))))]
        (if (:check options)
          (do (prn (select-keys calibration [:ok? :problems]))
              (shutdown-agents)
              (System/exit (if (:ok? calibration) 0 1)))
          (do
            (doseq [s (:scorecard/summary scorecard)]
              (println (format "%-40s reward %.3f  passed %d/%d  billed $%.4f  list price $%.4f"
                               (name (:candidate/id s)) (double (or (:reward-mean s) 0))
                               (:passed-count s 0) (:attempt-count s 0)
                               (/ (double (get-in s [:spend :microdollars] 0)) 1e6)
                               (/ (double (get-in s [:spend :notional-microdollars]
                                                  (get-in s [:spend :microdollars] 0))) 1e6))))
            (when (not= "completed" (:status job)) (println "The benchmark job" (:status job) (str (:error job))))
            (when (pos? (or failed-cells 0)) (println failed-cells "cells did not finish"))
            ;; cells the funding did not cover: not run, never on credit
            (when-let [{:keys [cells short-dollars available-dollars]} (get-in job [:result :unfunded])]
              (println (format (str "%d cells were not funded and did not run: they need $%.2f more than the $%.2f the "
                                    "source and the amount covered. Top up the room (--top-up-dollars, --who, --why) or "
                                    "raise --amount-dollars, and run again.")
                               (long cells) (double short-dollars) (double available-dollars))))
            ;; the report a pilot hands over: the room's, read through the op
            (if-let [f (:report options)]
              (do (io/make-parents (io/file f))
                  (spit f report)
                  (println "Report:" f))
              (println (str "\n" report)))
            (shutdown-agents)
            ;; unfinished cells are a failed run: run again to resume them
            (System/exit (if scorecard 0 1))))))))
