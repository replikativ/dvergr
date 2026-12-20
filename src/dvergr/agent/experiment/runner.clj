(ns dvergr.agent.experiment.runner
  "Run an experiment durably: what every benchmark provider shares.

   A provider brings its capabilities, EnvironmentDefs and candidates (the
   `org.replikativ/dvergr-benchmarks` artefact has tau2, BFCL, BIRD,
   AutomationBench and SpreadsheetBench; a user's own benchmark is one more:
   doc/benchmarks.md). This namespace brings the
   rest: the experiment's home, the experiment Room, Claude Code
   settings for the run, the subscription allowance (no new cell once a
   window is 80 % used, `default-allowance`) and Claude Code's wait for its
   usage window (`:usage-pause-threshold`, 0.97), resume, and the Scorecard. Every cell (candidate x environment x repetition) is one
   `dvergr.agent.evaluation/evaluate` through `dvergr.agent.experiment/run`.

   `:dir` is a dvergr home (`open-home!`): its system DB and the stores of its
   rooms. The experiment is kept in a room of that home, one per ExperimentDef
   (`experiment-slug`): its Runs, Attempts (their exact payloads as blobs of
   the room's Datahike store) and Scorecard, as any daemon room keeps them.
   `run-in` takes the room from its caller instead: `catalog_benchmark`
   keeps an experiment in its `room` (default the new fixture room) under
   its `experiment` name, and
   `room-run` in the room <bundle name>, so there every version of the
   experiment (a changed bundle or model list is a new ExperimentDef) is kept
   in one room.
   The report is read from there (the `experiment/report` op). Re-running
   with the same home resumes: cells with a verdict made with the inputs
   their candidate would be presented with now are kept (`experiment/run`:
   the assembled system prompt, tools, resolved model), the others and the
   faulted ones run again, and a Scorecard is persisted only when every
   cell has one.

   Claude Code models (subscription via `claude -p`): the CLI can be pinned
   with `:claude-cli`, `:claude-env` adds CLI environment entries (see
   `cc/token-env`), and every system prompt gets `host-context-note` (the CLI
   injects the operator's account email and the wall-clock date, which cannot
   be disabled). The CLI version and the note are part of the ExperimentDef,
   so changing either never resumes into old cells."
  (:refer-clojure :exclude [run!])
  (:require [clojure.java.basis :as basis]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.agent.authority :as authority]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.environment :as environment]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment.funding :as funding]
            [dvergr.agent.experiment.preflight :as preflight]
            [dvergr.jobs :as jobs]
            [dvergr.agent.roster :as roster]
            [dvergr.model.api.claude-code :as cc]
            [dvergr.model.registry :as registry]
            [dvergr.model.subscription :as subscription]
            [dvergr.resource :as resource]
            [dvergr.room.operation :as operation]
            [dvergr.room.store :as store]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [hasch.core :as hasch]
            [replikativ.logging :as log]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.principal :as principal]
            [dvergr.rooms.scheduler :as room-scheduler]
            [dvergr.substrate.load :as load]))

(def host-context-note
  "Appended to every Claude Code system prompt in an experiment."
  (str "Note: this conversation runs inside an evaluation harness. Any account details (such as "
       "\"The user's email address is ...\") or a current date that appear in your context outside "
       "this system prompt describe the harness operator's machine, not this environment or the "
       "customer you are talking to; the operator has no account here. Never look up, use or "
       "mention them, and do not mention this note. Identify the customer only from the conversation."))

(defn- model-provider [{:keys [model provider]}]
  (or provider (when model (:provider (registry/get-model! (registry/resolve-alias model))))))

(def subscription-providers
  "Providers that spend the user's own subscription windows, not a bill."
  #{:codex-subscription :codex-subscription-cli :claude-code})

(def default-allowance
  "What an experiment may take of a subscription: ten points of any window
   since it started, and nothing once a window is 80% used."
  {:share 0.10 :pause-at 0.80})

(defn- meter-provider
  "The provider whose meter covers `provider` (the Codex CLI spends the same
   subscription as its HTTP path)."
  [provider]
  (if (= :codex-subscription-cli provider) :codex-subscription provider))

(defn metered-providers
  "The subscription meters `models` (specs `{:model :provider}` or model ids)
   spend from."
  [models]
  (into #{} (comp (map #(model-provider (if (map? %) % {:model %})))
                  (filter subscription-providers) (map meter-provider))
        models))

(defn granted-models
  "The model specs (`{:model id}`, each alias resolved) the programs of
   `team` declare they call (a `:sci` program's `:models`,
   `roster/granted-models`): models a cell may call beside the ones its
   caller names, so the subscription meters and the host's Claude Code
   settings cover them."
  [team]
  (registry/ensure-models-loaded!)
  (into []
        (comp (mapcat (comp sort roster/granted-models))
              (map registry/resolve-alias)
              (distinct)
              (map (fn [id] {:model id})))
        (roster/agents team)))

(defn admit-for
  "The admission function an experiment of `models` runs under `allowance`
   (default `default-allowance`), or nil when none of them is a subscription
   (or the allowance is nil)."
  ([models] (admit-for models default-allowance))
  ([models allowance]
   (let [metered (metered-providers models)]
     (when (and allowance (seq metered))
       (subscription/governor allowance metered)))))

(defn- cells
  "Every cell of `experiment` as admission sees it."
  [experiment]
  (for [c (:experiment/candidates experiment)
        e (get-in experiment [:experiment/dataset :dataset/environments])
        r (range (:experiment/repetitions experiment))]
    {:candidate/id (:candidate/id c) :environment (environment/environment-ref e) :repetition r}))

(defn- run-preflight!
  "Run the pilot cells of `experiment` (under the governor `admit` too), then
   estimate the rest and gate it against the budget. Returns the estimate,
   with `:over` when the conservative estimate exceeds the budget."
  [{:keys [preflight experiment team metered parallelism admit run-once]}]
  (let [{:keys [budget stratum-fn]} preflight
        pilot (preflight/pilot-cells (cells experiment) (or stratum-fn preflight/stratum))
        pilot-admit (preflight/pilot-admit pilot)
        started (System/currentTimeMillis)
        r (run-once (fn [cell] (or (pilot-admit cell) (when admit (admit cell)))))
        attempts (keep :attempt (:results r))
        pilot? (fn [a] (contains? pilot [(get-in a [:attempt/receipt :attempt/metrics :experiment-candidate])
                                         (get-in a [:attempt/receipt :attempt/environment :environment/content-id])]))
        ;; a cell made with other inputs than predicted is no Scorecard's: it
        ;; runs again, and measures nothing (its spend is kept, as a fault's)
        done (frequencies (keep (fn [{:keys [attempt unpredicted?]}]
                                  (when (and attempt (not unpredicted?) (experiment/verdict? attempt))
                                    (get-in attempt [:attempt/receipt :attempt/metrics :experiment-candidate])))
                                (:results r)))
        pilot-receipts (vec (keep (fn [{:keys [attempt unpredicted?]}]
                                    (when (and attempt (pilot? attempt))
                                      (cond-> (:attempt/receipt attempt)
                                        unpredicted? (assoc :unpredicted? true))))
                                  (:results r)))
        per-candidate (* (count (get-in experiment [:experiment/dataset :dataset/environments]))
                         (:experiment/repetitions experiment))
        remaining (into {} (map (fn [c] [(:candidate/id c) (- per-candidate (get done (:candidate/id c) 0))]))
                        (:experiment/candidates experiment))
        points (some->> (seq (keep #(subscription/moved % started) metered)) (reduce max))
        caps (into {} (keep (fn [c] (when-let [d (get-in (roster/agent team (:candidate/agent c))
                                                         [:agent/program :budget-dollars])]
                                      [(:candidate/id c) (* 1e6 (double d))])))
                   (:experiment/candidates experiment))
        est (preflight/estimate {:pilot-receipts pilot-receipts
                                 :remaining remaining :parallelism parallelism :cell-caps caps
                                 ;; the most drained window decides: rate of its provider
                                 :calibration (some->> (seq (keep subscription/points-per-token metered))
                                                       (apply max-key :points-per-token))
                                 :window-points (when (seq metered) (or points 0.0))
                                 :resolution subscription/resolution})
        over (preflight/gate est budget)]
    (log/log (if over :warn :info) :experiment/preflight (if over "Preflight: the estimate exceeds the budget" "Preflight: within budget") {:experiment (:experiment/id experiment) :budget budget :over over
                                                                                                                                            :total (:total est) :window-points (:window-points est)})
    ;; the pilot's Attempts ride along as metadata (not portable data): the
    ;; run records what they spent
    (with-meta (cond-> (assoc est :budget budget)
                 over (assoc :over over))
      {:attempts attempts})))

(defn- tokens-by-meter
  "Tokens the `attempts` spent, per subscription meter."
  [attempts]
  (reduce (fn [acc a]
            (reduce-kv (fn [acc model {:keys [tokens]}]
                         (let [p (some-> (model-provider {:model model}) meter-provider)]
                           (if (subscription-providers p)
                             (update acc p (fnil + 0) (+ (:input tokens 0) (:output tokens 0)))
                             acc)))
                       acc (get-in a [:attempt/receipt :attempt/metrics :spend :by-model])))
          {} attempts))

(defn- record-calibration!
  "Record what this invocation spent per meter and how far its window moved."
  [metered started-ms attempts]
  (doseq [[p tokens] (tokens-by-meter attempts)
          :when (contains? metered p)]
    (try (subscription/record-run! p {:tokens tokens :cells (count attempts)
                                      :points (or (subscription/moved p started-ms) 0.0)})
         (catch Exception e
           (log/warn ::calibration-not-recorded "Could not record the subscription calibration" {:error e})))))

(def ^:private identity-libraries
  "The libraries an experiment's execution and grading run on: their versions
   are part of its identity, so a resume never folds Attempts of one version
   into a Scorecard with another's (provider prompt and grader versions are
   already in it)."
  [["org.replikativ" "spindel"] ["org.replikativ" "datahike"] ["org.replikativ" "pg-datahike"]
   ["org.replikativ" "rechentafel"] ["org.replikativ" "kontor"] ["org.replikativ" "partial-cps"]
   ["org.babashka" "sci"]])

(defn- git-identity [lib {:keys [git/sha deps/root] :as source}]
  (let [path (some-> root io/file .toPath .normalize)
        parts (when path (mapv str (iterator-seq (.iterator path))))
        ;; tools.gitlibs' resolved layout is <cache>/libs/<group>/<name>/<sha>.
        ;; Match the whole boundary, not an arbitrary SHA-named subdirectory.
        marker (into ["libs"] (conj (str/split lib #"/") sha))
        indices (filterv #(= marker (subvec parts % (+ % (count marker))))
                         (range (inc (- (count parts) (count marker)))))
        relative (if (and path (.isAbsolute path))
                   (if (= 1 (count indices))
                     (subvec parts (+ (first indices) (count marker)))
                     (throw (ex-info "Unsupported resolved Git root; expected an unambiguous Gitlibs cache layout"
                                     {:type ::unverified-git-root :git/sha sha :deps/root root})))
                   parts)
        subdir (not-empty (str/join "/" relative))]
    (cond-> (select-keys source [:git/url :git/sha])
      subdir (assoc :deps/root subdir))))

(defn library-versions
  "Execution library identities: Maven version strings or resolved Git
   coordinates, never a stale Maven version from a Git checkout's pom.
   Local checkouts remain absent: their paths are not reproducible identities.
   Packaged hosts without a runtime basis fall back to pom.properties."
  []
  (let [libs (:libs (basis/current-basis))]
    (into (sorted-map)
          (keep (fn [[g a]]
                  (let [lib (str g "/" a)
                        source (get libs (symbol lib))
                        version (cond
                                  (:local/root source) nil
                                  (:git/sha source) (git-identity lib source)
                                  (:mvn/version source) (:mvn/version source)
                                  (nil? libs)
                                  (when-let [r (io/resource (str "META-INF/maven/" g "/" a "/pom.properties"))]
                                    (with-open [in (io/input-stream r)]
                                      (.getProperty (doto (java.util.Properties.) (.load in)) "version"))))]
                    (when version [lib version]))))
          identity-libraries)))

(defn runtime-identity
  "What an experiment's identity takes from the host it runs on: the
   `library-versions`, and the Claude Code CLI's version when `models` (specs
   or ids) include a Claude Code model. Part of the ExperimentDef's metadata,
   so a resume never mixes Attempts of two versions."
  [models]
  (cond-> {:libraries (library-versions)}
    (some #{:claude-code} (map #(model-provider (if (map? %) % {:model %})) models))
    (assoc :claude-cli (cc/cli-version))))

(defn experiment-def
  "The ExperimentDef of a provider's pieces: `benchmark` (namespaces the ids),
   `id`, `environments`, the candidate `team`, `dataset` `{:id :metadata}`,
   `metadata`, `repetitions`."
  [{:keys [benchmark id environments team dataset metadata repetitions]
    :or {repetitions 1}}]
  (experiment/make-experiment
   {:id (keyword (name benchmark) (name id))
    :dataset (experiment/make-dataset
              {:id (:id dataset)
               :environments environments
               :metadata (:metadata dataset)})
    :candidates (roster/agents team)
    :repetitions repetitions
    :metadata (or metadata {})}))

(defn- log-cell [benchmark {:keys [attempt error] job :experiment/job}]
  (let [r (:attempt/receipt attempt)
        m (:attempt/metrics r)]
    (log/info :experiment/cell "Experiment cell finished" (cond-> {:benchmark benchmark
                                                                   :candidate (:candidate/id job)
                                                                   :repetition (:repetition job)}
                                                            attempt (assoc :status (:attempt/status r) :reward (:attempt/reward r)
                                                                           :microdollars (get-in m [:spend :microdollars]))
                                                            (:failure m) (assoc :failure (:failure m))
                                                            error (assoc :error error)))))

(defn- world-setups! [capabilities]
  (when (and (contains? capabilities :world-setup)
             (contains? capabilities :world-setups))
    (throw (ex-info "Use either :world-setup or :world-setups"
                    {:type ::ambiguous-world-setups})))
  (let [setups (if (contains? capabilities :world-setups)
                 (:world-setups capabilities)
                 (if-let [setup (:world-setup capabilities)]
                   {(evaluation/world-setup-ref setup) setup}
                   {}))]
    (when-not (map? setups)
      (throw (ex-info "WorldSetups must be an exact host capability map"
                      {:type ::invalid-world-setups})))
    (doseq [[ref setup] setups]
      (evaluation/validate-world-setup setup)
      (when-not (= ref (evaluation/world-setup-ref setup))
        (throw (ex-info "WorldSetup map key does not match its exact reference"
                        {:type ::world-setup-reference-mismatch}))))
    setups))

(declare funding-plan)

(defn run-in
  "The experiment `experiment` (an ExperimentDef) of `team` in `room`, as a
   task: every cell an evaluation in a fork of `room`, certified into its
   store, resumable; `:parent-run` makes every cell's Run its child. With
   `:world-parent`, the cells fork that room instead while `room` keeps the
   records (a benchmark set's fixture room, reported in the caller's room).
   The cells run on grants (`:funding`, a `funding-plan`; without the key
   the plan derived from the candidates and the caller's `:source` and
   `:amount-dollars`, `:funding nil` for none): from `:parent-run`'s wallet,
   which this makes the experiment's, funded from the source (`run-funded`
   starts such a job), else split from the Room's development account.
   Cells that are granted money need a source and an amount
   (`funding/require-source!`); cells they do not cover do not run (the
   result's `:unfunded`).
   Called on the host it is a root task of the world of the room the cells
   fork (`:world-parent`, else `room`), whose Runs' results it awaits; called
   in a body it is the body's child. `capabilities` is
   `{:world-setup :protocol :evaluator}` (setup and protocol when named).
   For distinct environment setups, replace :world-setup with :world-setups,
   a map from exact setup references to HOST WorldSetup capabilities.
   Optional :experiment-capabilities and :delegation-policy govern the
   candidates' child work, independently of the outer scoring capabilities.
   Explicit empty scopes remain empty; absence retains trusted-host defaults.
   A cancelled run can leave committed Attempts behind: read what was
   certified from the store (`report`, `progress`), not from the task's
   outcome; running again resumes from it."
  [room {:keys [capabilities team experiment parallelism benchmark parent-run
                world-parent admit resume? funding]
         :or {parallelism 1 resume? true} :as options}]
  (let [{:keys [protocol evaluator]} capabilities
        world-setups (world-setups! capabilities)
        cells (* (count (:experiment/candidates experiment))
                 (count (get-in experiment [:experiment/dataset :dataset/environments]))
                 (:experiment/repetitions experiment))]
    (spindel/with-world (:ctx (or world-parent room))
      (experiment/run
       room team experiment
       {(evaluation/evaluator-ref evaluator) evaluator}
       (merge {:world-setups world-setups
               :protocols (if protocol {(evaluation/protocol-ref protocol) protocol} {})
               :parallelism parallelism
               :max-parallelism (max 16 parallelism)
               :max-attempts (max 256 cells)
               :resume? resume?
               :complete-only? true
               :on-result #(log-cell benchmark %)
               :parent-run parent-run
               :world-parent world-parent
               :admit admit}
              ;; the cells' grants: the caller's plan, else the derived one
              (when-let [funding (if (contains? options :funding)
                                   funding
                                   (funding-plan team experiment options))]
                {:funding funding})
              (select-keys options authority/host-option-keys))))))

(def funding-option-keys
  "The options of `run!` that fund an experiment's cells: a benchmark's
   `run!` forwards them."
  [:source :amount-dollars :top-up :max-total-dollars :on-funding])

(defn funding-plan
  "What `experiment` over `team` may cost at most and what each cell is
   granted (`dvergr.agent.experiment.funding/plan`), from a caller's options:
   `:source` and `:amount-dollars` (where its money comes from, and how much
   of it the caller grants),
   `:max-total-dollars`, `:judge`."
  [team experiment options]
  (funding/plan team experiment (select-keys options [:max-total-dollars :judge
                                                      :source :amount-dollars])))

(defn run-funded
  "HOST: `run-in` as a job Run of `room` that is the experiment's wallet
   (`:funding`, a `funding-plan` that names its source and amount): every
   cell its child, granted from it; the wallet closes when the job ends and
   what is left returns to the source. Refused before the job starts when
   the plan grants money and names no source or amount. Blocks until the
   job settled; the experiment's result with `:settlement` (`funding/close!`:
   what the job's wallet was granted and returned), or throws what failed
   it."
  [room options]
  (funding/require-source! (:funding options))
  ;; a source that is no account of this ledger is refused here too
  (when (pos? (:total (:funding options) 0M))
    (resource/source-wallet room (:source (:funding options))))
  (let [settled (promise)
        closed (atom nil)
        job (jobs/start! room {:kind :experiment}
                         (fn [id] (run-in room (assoc options :parent-run id)))
                         :before-finish (fn [id _ _] (reset! closed (funding/close! room id)))
                         :settled (fn [status value] (deliver settled [status value])))
        [status value] @settled]
    (cond
      (= :completed status) (cond-> value @closed (assoc :settlement @closed))
      (instance? Throwable value) (throw value)
      :else (throw (ex-info "The experiment's job did not complete"
                            {:type ::job-not-completed :status status :job (:id job)})))))

;; ---------------------------------------------------------------------------
;; A home of its own: an experiment's directory is a dvergr home
;; ---------------------------------------------------------------------------

(defn old-layout?
  "Is `dir` an experiment directory of the layout before homes (`artifacts/`
   beside `store/`, `home/` inside)?"
  [dir]
  (let [has? #(.exists (io/file dir %))]
    (boolean (or (has? "artifacts") (and (has? "store") (has? "home"))))))

(defn- current-daemon [] @@(load/resolve! 'dvergr.orchestration.daemon/current-daemon))

(defn- current-control [] ((load/resolve! 'dvergr.runtime.control/current)))

(defn- mcp-running? [] (:running ((load/resolve! 'dvergr.mcp.server/status))))

(defonce ^:private active-home (atom nil))

(defn- lifecycle-lock []
  @(load/resolve! 'dvergr.orchestration.daemon/lifecycle-lock))

(defn- finish-home!
  [{:keys [daemon mcp-before? prev-home cc-before suspended-before?]} phase opts]
  (let [[stop ack] (case phase
                     :daemon ['dvergr.orchestration.daemon/stop! :stopped]
                     :abort ['dvergr.orchestration.daemon/abort-start! :aborted]
                     :restore [nil nil])
        args (cond-> [] daemon (conj daemon) opts (conj opts))
        result (when stop (apply (load/resolve! stop) args))]
    (if (= result ack)
      (do
        ;; Keep the acknowledgement even if process-global restoration throws.
        (swap! active-home assoc :phase :restore)
        (when (and (not mcp-before?) (mcp-running?))
          ((load/resolve! 'dvergr.mcp.server/stop!)))
        (sdb/reset-conn!)
        (cc/restore-settings! cc-before)
        (paths/set-home! prev-home)
        (room-scheduler/suspend! suspended-before?)
        (reset! active-home nil)
        nil)
      {:result result})))

(defn close-home!
  "Close this runner home and restore process globals after the daemon
   acknowledges shutdown. If cleanup is unfinished or throws, ex-data
   contains :home, the exact handle to pass back here to retry. If shutdown
   returned a nonterminal result, ex-data also contains :result. Accepts
   daemon shutdown options, such as :deadline-ms, on retry. A previously
   closed handle is safe to pass again."
  ([home] (close-home! home nil))
  ([home opts]
   (locking (lifecycle-lock)
     (when-let [{:keys [handle phase owned-control]} @active-home]
       (when (identical? home handle)
         (swap! active-home assoc :closing? true)
         (let [data {:type ::home-close-incomplete :home home}
               unfinished (try
                            (let [running (current-daemon)
                                  control (when-not (= phase :daemon) (current-control))]
                              (when (or (and running (not (identical? running (:daemon home))))
                                        (and control (or (= phase :restore)
                                                         (not (identical? control owned-control)))))
                                (throw (ex-info "A different runtime now owns the process" {}))))
                            (finish-home! home phase opts)
                            (catch Throwable t
                              (throw (ex-info "Could not close the experiment home" data t))))]
           (when unfinished
             (throw (ex-info "Experiment home shutdown needs a retry" (merge data unfinished))))))))))

(defn- close-home-after-error!
  [home failure]
  (try
    (close-home! home)
    (catch Throwable cleanup
      (.addSuppressed cleanup failure)
      (throw cleanup)))
  (throw failure))

(defn open-home!
  "Make `dir` the process's dvergr home and start a headless daemon on it:
   no Telegram or MCP listener, no agents, schedules or storage GC (a Claude Code candidate's MCP
   calls get a server on the home's Unix domain socket, `dvergr.mcp.server/
   ensure-listening!`). The home holds the system DB and the rooms' stores
   registered there; a moved home is adopted, a copied one refused
   (`dvergr.system.home/claim!`). Refuses a directory of the old experiment
   layout, and a process that already runs a daemon (run in its home with
   `run!`'s `:daemon`, or `run-in`). Returns the handle `close-home!` takes.
   On failed startup, incomplete cleanup throws with a :home retry handle."
  [dir]
  (when-not dir
    (throw (ex-info "An experiment needs a home directory (:dir)" {:type ::no-home})))
  (when (old-layout? dir)
    (throw (ex-info (str dir " is an experiment directory of the old layout (artifacts/, store/, "
                         "home/), which this version neither reads nor resumes. Start a new home "
                         "elsewhere; the old directory stays as it is.")
                    {:type ::old-layout :dir (str dir)})))
  (locking (lifecycle-lock)
    (when-let [{:keys [handle closing?]} @active-home]
      (when closing?
        (throw (ex-info "An experiment home's cleanup is still pending"
                        {:type ::home-close-incomplete :home handle}))))
    (when (or @active-home (current-daemon) (current-control))
      (throw (ex-info (str "This process runs a daemon: an experiment runs in its home (run! with "
                           ":daemon, or run-in), not in a home of its own")
                      {:type ::daemon-running :dir (str dir)})))
    (let [path (.getCanonicalPath (io/file dir))
          start! (load/resolve! 'dvergr.orchestration.daemon/start!)
          home {:dir (str dir)
                :prev-home (paths/home-override)
                :mcp-before? (mcp-running?)
                :cc-before (cc/settings-snapshot)
                :suspended-before? (room-scheduler/suspended?)}]
      (reset! active-home {:handle home :phase :restore})
      (try
        (paths/set-home! path)
        (sdb/reset-conn!)
        ;; Opening an experiment or reading a report never runs its schedules.
        (room-scheduler/suspend! true)
        (reset! active-home {:handle home :phase :abort})
        (let [daemon (start! {:agents {} :headless? true :gc false})
              started (assoc home :daemon daemon)]
          (reset! active-home {:handle started :phase :daemon})
          started)
        (catch Throwable t
          (when (= :abort (:phase @active-home))
            (swap! active-home assoc :owned-control (current-control)))
          (close-home-after-error! home t))))))

(defn with-home
  "Run `(f daemon)` with `dir` as the home and close it on exit. If cleanup
   needs a retry, pass `:home` from the exception's ex-data to `close-home!`."
  [dir f]
  (let [home (open-home! dir)
        result (try
                 (f (:daemon home))
                 (catch Throwable t (close-home-after-error! home t)))]
    (close-home! home)
    result))

(defn- op
  "Op `k` on this home's daemon, as the local principal: the runner is the process."
  [daemon k args]
  ((load/resolve! 'dvergr.ops/invoke) daemon principal/local-principal k args))

(defn- live-room [daemon slug] ((load/resolve! 'dvergr.ops/resolve-room) daemon slug))

(defn- slug-part [s]
  (-> (str s) str/lower-case (str/replace #"[^a-z0-9]+" "-") (str/replace #"(^-+|-+$)" "")))

(defn experiment-slug
  "The slug of the room an ExperimentDef is kept in: its readable id (cut to
   40 characters) and the start of its content id. A change of provider
   prompt or grader version, candidates or library versions is a new
   ExperimentDef, so a new room: nothing resumes into another version's
   cells. What a Run resolves only when it starts (the assembled system
   prompt, the tools, the model an alias names) changes no room: its cells
   re-run in this one (`experiment/run`, inputs ids)."
  [experiment]
  (let [id (:experiment/id experiment)
        readable (slug-part (str (namespace id) "-" (name id)))
        readable (str/replace (subs readable 0 (min 40 (count readable))) #"-+$" "")]
    (str (if (str/blank? readable) "experiment" readable)
         "-" (subs (str (:experiment/content-id experiment)) 0 8))))

(defn experiment-room!
  "The room of the daemon's home `experiment` is kept in, created (through
   the `room/create` op) on first use; its title names the experiment."
  [daemon experiment title]
  (let [slug (experiment-slug experiment)]
    (or (live-room daemon slug)
        (do (op daemon :room/create {:title title :slug slug})
            (live-room daemon slug))
        (throw (ex-info (str "The experiment room " slug " could not be created") {:type ::no-room :slug slug})))))

(defn- experiment-rooms
  "The live rooms of the daemon's home other than its global room."
  [daemon]
  (let [global (or (:global-room-slug (:config daemon)) "boardroom")]
    (->> (sdb/all-rooms)
         (map :room/slug)
         (remove #{global})
         sort
         (keep #(live-room daemon %)))))

(defn progress
  "What the experiments kept in the home `dir` have done so far, derived from
   their rooms' stores (the `experiment/progress` op of each): see
   `dvergr.agent.experiment/progress`."
  [dir]
  (with-home dir
    (fn [daemon]
      (let [ps (mapv #(op daemon :experiment/progress {:room (:slug %)}) (experiment-rooms daemon))]
        {:rooms (mapv :slug (experiment-rooms daemon))
         :experiments (vec (mapcat :experiments ps))
         :running (vec (mapcat :running ps))
         :microdollars (when (every? #(some? (:microdollars %)) ps) (reduce + 0 (map :microdollars ps)))
         :priced? (every? :priced? ps)
         :unpriced-attempts (reduce + 0 (map #(or (:unpriced-attempts %) 0) ps))}))))

(defn- only-room [daemon room]
  (or (some->> room (live-room daemon))
      (let [rs (experiment-rooms daemon)]
        (if (and (nil? room) (= 1 (count rs)))
          (first rs)
          (throw (ex-info (str "The home keeps " (count rs) " experiment rooms; name one"
                               (when room (str " (no room " room ")")) ": " (str/join ", " (map :slug rs)))
                          {:type ::which-room :rooms (mapv :slug rs)}))))))

(defn report
  "The report (`experiment/report` op) of an experiment kept in the home
   `dir`: of room `room` (a slug), else of its only experiment room."
  ([dir] (report dir nil))
  ([dir room]
   (with-home dir
     (fn [daemon] (op daemon :experiment/report {:room (:slug (only-room daemon room))})))))

(defn top-up!
  "Pay `:dollars` into the development account of an experiment room of the
   home `dir` (room `room`, a slug; default its only experiment room), as
   `:who` and for `:why` (text): the one way money enters a home
   (`dvergr.resource/pay-in!` through the `wallet_topup` op). `:id`, a
   uuid, makes a repeated call pay in once. Returns the op's result: the
   top-up and the account's balance. A new experiment's room exists once
   `run!` ran (its `:top-up` pays in before the first cell)."
  ([dir top-up] (top-up! dir nil top-up))
  ([dir room {:keys [dollars who why id]}]
   (with-home dir
     (fn [daemon]
       (op daemon :wallet/topup (cond-> {:room (:slug (only-room daemon room)) :dollars dollars :who who :why why}
                                  id (assoc :id (str id))))))))

(defn open-experiment
  "Open the home `dir` to read the experiment kept in room `room` (a slug;
   default its only experiment room) with the store functions:
   `{:home :room :store :room-id}`, `:room-id` the id its records are kept
   under. `close-experiment` closes it."
  ([dir] (open-experiment dir nil))
  ([dir room]
   (let [h (open-home! dir)]
     (try
       (let [r (only-room (:daemon h) room)]
         {:home h :room r :store (:store r) :room-id (store/conversation-id r)})
       (catch Throwable t (close-home-after-error! h t))))))

(defn close-experiment [{:keys [home]}] (close-home! home))

;; ---------------------------------------------------------------------------
;; run!
;; ---------------------------------------------------------------------------

(defn- run-on*
  "`run!` in `daemon`'s home; `run-on` restores Claude Code's settings."
  [daemon
   {:keys [dir benchmark capabilities environments team models dataset metadata
           repetitions parallelism experiment-id claude-cli claude-env
           usage-pause-threshold usage-retries fault-retries title]
    :or {repetitions 1 parallelism 1 usage-pause-threshold 0.97 usage-retries 3 fault-retries 1}
    :as opts}]
  (let [started-ms (System/currentTimeMillis)
        allowance (get opts :allowance default-allowance)
        ;; a program candidate that calls models declares them: they count
        ;; as the caller's `:models` do
        models (into (vec models) (granted-models team))
        metered (metered-providers models)
        before (select-keys (subscription/all-readings) metered)
        admit (admit-for models allowance)
        uses-cc? (boolean (some #{:claude-code} (map model-provider models)))
        note (let [n (get opts :host-context-note :auto)]
               (cond (= :auto n) (when uses-cc? host-context-note)
                     (string? n) n))
        _ (when uses-cc? (cc/configure! (cond-> {:system-note note}
                                          claude-cli (assoc :cli claude-cli)
                                          claude-env (assoc :env claude-env))))
        host (when uses-cc?
               {:claude-cli (or (cc/cli-version)
                                (throw (ex-info "Claude Code CLI not runnable"
                                                {:cli (:cli (cc/settings-snapshot))})))
                :host-context-note-id (some-> note hasch/uuid str)
                :claude-env-keys (vec (sort (keys claude-env)))})
        room-id (or experiment-id
                    (when dir (keyword (name benchmark) (.getName (io/file dir))))
                    (throw (ex-info "An experiment in a running daemon needs an :experiment-id"
                                    {:type ::no-experiment-id})))
        experiment-def (experiment-def {:benchmark benchmark :id room-id
                                        :environments environments :team team
                                        :dataset dataset :repetitions repetitions
                                        :metadata (cond-> (assoc (or metadata {}) :libraries (library-versions))
                                                    host (assoc :host host))})
        ;; the home's room for exactly this ExperimentDef: a Claude Code
        ;; candidate's MCP tool calls reach its forks through the daemon
        ;; the title is display only: the ExperimentDef's id (and so what
        ;; resumes) stays the one above
        title (or title (str (name benchmark) " — " (name room-id)))
        room (experiment-room! daemon experiment-def title)
        slug (:slug room)
        ;; an embedder that serves the experiment's rooms learns the room
        ;; they fork from
        _ (when-let [f (:on-room opts)] (f room))
        ;; the cells made with other inputs when this call started (its
        ;; first run, the pilot's when there is one): they run again
        stale-cells (atom nil)
        ;; what the experiment may cost at most, known before anything
        ;; starts; above `:max-total-dollars` nothing does
        funding (funding/require-source! (funding-plan team experiment-def opts))
        ;; an explicit top-up of the room's development account, by its
        ;; operator: the one way money enters (a replay of its :id pays in
        ;; once)
        _ (when-let [t (:top-up opts)]
            (op daemon :wallet/topup (cond-> {:room slug :dollars (:dollars t) :who (:who t) :why (:why t)}
                                       (:id t) (assoc :id (str (:id t))))))
        _ (log/info :experiment/funding "What the experiment may cost at most" (assoc (funding/summary funding) :room slug))
        _ (when-let [f (:on-funding opts)] (f (funding/summary funding)))
        ;; the amount is the call's: a later job of it (after the pilot, a
        ;; retry of faulted cells) gets what the earlier ones left of it.
        ;; `:max-total-dollars` bounds the call the same way: what all its
        ;; jobs take together, not each job's plan again
        amount-left (atom (let [amount (:amount funding)
                                ceiling (some-> (:max-total-dollars opts) funding/microdollars)]
                            (if (and amount ceiling) (min amount ceiling) amount)))
        run-once (fn run-once
                   ([] (run-once admit))
                   ([admit]
                   ;; Wait outside the Runs: inside one, the wait would count
                   ;; against the evaluation's own timeout.
                    (when uses-cc? (cc/await-usage-window! {:threshold usage-pause-threshold}))
                    (let [options {:capabilities capabilities :team team :admit admit
                                   :experiment experiment-def :parallelism parallelism
                                   :benchmark benchmark}
                          ;; cells that are granted money run under a job
                          ;; Run, the experiment's wallet
                          r (if (pos? (:total funding))
                              (if (pos? @amount-left)
                                (run-funded room (assoc options :funding (assoc funding :amount @amount-left)))
                                ;; the amount is spent: nothing more is
                                ;; funded, kept cells are read
                                (spindel/value (run-in room (assoc options :funding (assoc funding :amount 0M)))))
                              (spindel/value (run-in room options)))
                          {:keys [granted returned state]} (:settlement r)]
                      ;; what the job took of the amount: what its wallet
                      ;; was granted less what it returned (all of the
                      ;; grant while its return is not confirmed)
                      (when granted
                        (swap! amount-left #(max 0M (- % (- granted (if (= :sealed state) returned 0M))))))
                      (compare-and-set! stale-cells nil (:stale-cells r 0))
                      r)))]
    (let [estimate (when-let [pf (:preflight opts)]
                     (run-preflight! {:preflight pf :experiment experiment-def :team team :metered metered
                                      :parallelism parallelism :admit admit :run-once run-once}))]
      (if (:over estimate)
      ;; the pilot's cells are kept: running again with a larger budget
      ;; (or none) resumes from them
        (do (record-calibration! metered started-ms (:attempts (meta estimate)))
            {:dir dir :room slug :experiment-room room-id :experiment experiment-def
             :stale-cells (or @stale-cells 0)
             :funding (funding/summary funding)
             :preflight estimate :stopped :over-budget})
        (let [result (loop [n 0]
                       (let [r (run-once)]
                     ;; Cells a rejected subscription call failed are re-run
                     ;; (resume skips the completed ones) after the reset.
                         ;; So are cells that faulted or failed (a lost
                         ;; connection): a fresh run with one such cell had
                         ;; no Scorecard, its report nothing to show.
                         (if (let [inc (:incomplete (:scorecard r))]
                               (and inc (not (:refused r)) (not (:unfunded r))
                                    (or (and (< n fault-retries) (or (pos? (:faults inc 0)) (seq (:errors inc))))
                                        (and uses-cc? (< n usage-retries) (cc/usage-limited?)))))
                           (recur (inc n))
                           r)))
              failed-cells (get-in result [:scorecard :incomplete :cells] 0)
              ;; every Attempt this invocation ran, the pilot's included
              ran (filter #(>= (or (get-in % [:attempt/receipt :attempt/started-at]) 0) started-ms)
                          (keep :attempt (:results result)))
              _ (record-calibration! metered started-ms ran)]
          {:dir dir :room slug :experiment-room room-id :experiment experiment-def
           :results (count (:results result)) :failed-cells failed-cells
           ;; cells kept from an earlier run but made with other inputs
           ;; (prompt text, tools, resolved model): run again
           :stale-cells (or @stale-cells 0)
           ;; the receipts of the Attempts this invocation has (a report's
           ;; checks and times), by Attempt id
           :receipts (mapv (fn [a] (assoc (:attempt/receipt a) :attempt/id (:attempt/id a)))
                           (keep :attempt (:results result)))
           :refused (:refused result)
           ;; cells the funding source or the amount did not cover: they
           ;; did not run; running again after a top-up (or with a larger
           ;; amount) funds them
           :unfunded (when-let [u (:unfunded result)]
                       {:cells (:cells u)
                        :short-dollars (funding/dollars (:short-microdollars u))
                        :available-dollars (funding/dollars (:available-microdollars u))})
           ;; what it could cost at most: the cells' grants and
           ;; the judge's line; its source and amount, and what is left of
           ;; the amount
           :funding (cond-> (funding/summary funding)
                      (:amount funding) (assoc :amount-left-dollars (funding/dollars @amount-left)))
           :preflight estimate
           ;; a fresh process has no reading before its first call: then
           ;; the first one taken during the run
           :subscription (into {} (map (fn [p] [p {:before (or (get before p)
                                                               (first (filter #(>= (:at-ms %) started-ms)
                                                                              (subscription/samples p))))
                                                   :after (subscription/reading p)}]))
                               metered)
           :scorecard (:scorecard result)
           ;; the report is the room's, read through the op every binding
           ;; uses (experiment_report): nothing beside the stores
           :report (some->
                    (:markdown
                     (try (op daemon :experiment/report
                              (cond-> {:room slug :title title
                                       :experiment (str (:experiment/content-id experiment-def))}
                                (:scorecard/content-id (:scorecard result))
                                (assoc :scorecard (str (:scorecard/content-id (:scorecard result))))))
                          (catch Throwable e
                            (log/warn :experiment/report-failed {:room slug :error (ex-message e)})
                            nil)))
                    (str (let [n (get-in result [:scorecard :incomplete :unpredicted] 0)]
                           (when (pos? n)
                             (str "\n**Unpredicted inputs:** " n " cell" (when (not= 1 n) "s")
                                  " ran with other inputs than computed before they started (a world setup "
                                  "that rewrites the workspace's skills or AGENTS.md?), so no Scorecard "
                                  "takes them, and a resume runs them again.\n")))))})))))

(defn- run-on
  "`run!` in `daemon`'s home, giving Claude Code's process-wide settings back
   however it ends, setup failures included."
  [daemon opts]
  (let [cc-before (cc/settings-snapshot)]
    (try (run-on* daemon opts)
         (finally (cc/restore-settings! cc-before)))))

(defn- capability-refs
  "The capabilities of a `run!` by their exact portable references (and the
   evaluator's trust tier): what names their code, not the host objects."
  [{:keys [evaluator protocol] :as capabilities}]
  (cond-> {:world-setups (into (sorted-map) (map (fn [[ref _]] [(pr-str ref) ref]))
                               (world-setups! capabilities))}
    evaluator (assoc :evaluator (evaluation/evaluator-ref evaluator)
                     :evaluator-tier (evaluation/evaluator-tier evaluator))
    protocol (assoc :protocol (evaluation/protocol-ref protocol))))

(defn operation-args
  "What identifies a `run!` call as an operation: the experiment (what its
   ExperimentDef is made of), its capabilities by reference
   (`capability-refs`), and every setting that changes how it runs or what
   the ExperimentDef's host metadata records: parallelism, retries, the
   allowance, the preflight's budget, the Claude Code CLI, its environment
   (hashed: the values never enter a record) and context note, the usage
   waits, and its funding (source, amount, ceiling, top-up). Display-only options (`:title`) and callbacks (`:on-room`) are
   not part of it; a preflight's stratum function counts by its stable name
   (a var, or `dvergr.room.operation/named`), and an unnamed one is
   refused (`:dvergr.room.operation/unidentified-fn`)."
  [{:keys [capabilities preflight claude-env] :as opts}]
  (cond-> (select-keys opts [:benchmark :experiment-id :environments :team :dataset :metadata :models
                             :repetitions :parallelism :fault-retries :allowance :claude-cli
                             :host-context-note :usage-pause-threshold :usage-retries
                             ;; its funding: another source, amount, ceiling
                             ;; judge allowance or top-up is another operation
                             :source :amount-dollars :max-total-dollars :judge :top-up])
    capabilities (assoc :capabilities (capability-refs capabilities))
    preflight (assoc :preflight {:budget (:budget preflight)
                                 :stratum-fn (operation/identify :stratum-fn (:stratum-fn preflight))})
    claude-env (assoc :claude-env (hasch/uuid (into (sorted-map) claude-env)))))

(defn- operation-result
  "What the record of a `run!` operation keeps of its result."
  [{:keys [experiment scorecard refused] :as result}]
  (cond-> (select-keys result [:room :experiment-room :results :failed-cells :stale-cells :stopped :funding :unfunded])
    experiment (assoc :experiment (str (:experiment/content-id experiment)))
    (:scorecard/content-id scorecard) (assoc :scorecard (str (:scorecard/content-id scorecard)))
    refused (assoc :refused? true)))

(defn- run-operation [daemon {:keys [op-id] :as opts}]
  (let [global (or (live-room daemon (or (:global-room-slug (:config daemon)) "boardroom"))
                   (throw (ex-info "The home has no global room to keep the operation in"
                                   {:type ::no-global-room})))]
    (operation/admit!
     global {:id op-id :kind :experiment/run :args (operation-args opts)}
     (fn [{:operation/keys [id]}] (assoc (run-on daemon (dissoc opts :op-id)) :op-id id))
     :share? true
     :settle operation-result
     :observe (fn [{:keys [id result]}] (assoc result :op-id id :repeated? true)))))

(defn run!
  "Run (or resume) an experiment. Returns `{:dir :room :experiment-room
   :experiment :results :failed-cells :stale-cells :scorecard :receipts :refused
   :unfunded :funding :preflight :subscription :report}` (`:room` is the slug of the room that
   keeps it, `:results` the number of cell results, `:stale-cells` the cells
   an earlier run made with other inputs, which ran again, `:receipts` the Attempts' receipts,
   `:report` the `experiment/report` Markdown). A preflight stop returns
   `{:dir :room :experiment-room :experiment :preflight :stopped :over-budget}`.

     :dir           the experiment's home (`open-home!`): its system DB and
                    the stores of its rooms; the experiment is kept in a room
                    of its own there (`experiment-slug`), so running the same
                    ExperimentDef again resumes it
     :daemon        instead of `:dir`: run in this running daemon's home
                    (needs `:experiment-id`)
     :benchmark     keyword; namespaces the experiment and dataset ids
     :capabilities  `{:world-setup :protocol :evaluator}`; replace :world-setup
                    with :world-setups for an exact reference-to-capability map.
                    Setup and protocol only when environments name them (an
                    ordinary agent program has no protocol)
     :environments  EnvironmentDefs, one per task
     :team          roster of candidate AgentDefs
     :models        every model spec `{:model :provider}` a cell may call
                    (candidates and paid roles), to know whether Claude Code
                    is involved; the models the team's programs declare
                    (`granted-models`) are added
     :dataset       `{:id kw :metadata map}`
     :metadata      goes into the ExperimentDef
     :repetitions :parallelism :experiment-id
     :title         the report's (and a new experiment room's) title; display
                    only, not part of the ExperimentDef (default
                    `<benchmark> — <experiment id>`)
     :claude-cli :claude-env :host-context-note (`:auto`, a string, or nil)
     :usage-pause-threshold :usage-retries
     :fault-retries how often cells that faulted or errored are re-run within
                    this call (default 1; not when cells were `:refused`)
     :on-room       `(fn [room])`, called with the experiment Room
     :preflight     `{:budget {:dollars d :subscription share} :stratum-fn f}`:
                    run a pilot first (one cell per candidate per stratum,
                    `experiment.preflight`), estimate the rest, and stop with
                    the estimate (`:stopped :over-budget`) when its
                    conservative bound exceeds the budget, or a candidate
                    with cells left has no pilot Attempt with a verdict
                    (`:unpiloted`; a faulted pilot cell measures nothing);
                    the result's `:preflight` is the estimate
     :source        where the money of cells that are granted some comes
                    from: `:development`, the development account of the
                    experiment's room, or the uuid of a pool of its ledger
                    (`dvergr.resource/source-wallet`). dvergr creates no
                    money: without `:source` and `:amount-dollars` such an
                    experiment starts nothing
     :amount-dollars what the call may take from the source in all (its
                    pilot and retries included). The result's `:funding`
                    says what the experiment could cost at most
                    (`:total-dollars`); with less, or with a source that
                    holds less, the cells not covered do not run, the result
                    carries `:unfunded {:cells :short-dollars
                    :available-dollars}`, and running again after a top-up
                    runs them. What is not spent returns to the source
     :top-up        `{:dollars d :who \"…\" :why \"…\" :id uuid?}`: first pay
                    that much into the room's development account (the
                    `wallet_topup` op, `top-up!`): a ledger entry naming
                    who and why; with an `:id`, running again pays in once
     :allowance     what the experiment may take of the subscriptions its
                    models use (`default-allowance`; nil: no bound): once
                    reached no new cell starts, the result carries
                    `:refused`, and running again resumes the rest

   The result's `:subscription` is `{provider {:before :after}}`, the meter
   readings around the run: with the tokens on the Scorecard, what a unit of
   work costs in window points.

   With `:dir`, `run!` is `open-home!` + the run + `close-home!`: the process's
   home is `dir` for the call's length (a dedicated JVM or REPL; a process
   with a daemon passes `:daemon`).

   `:op-id` (an operation id, `dvergr.room.operation`) runs the experiment
   once per id in the home: the call that admits it runs it (its result
   carries `:op-id`); a concurrent repeat with the same arguments
   (`operation-args`) waits for that run and returns its result; a repeat
   after it ended returns what its record kept (`{:room :experiment-room
   :experiment :scorecard :results :failed-cells :stale-cells :refused?
   :stopped :funding :unfunded}`, `:op-id`, `:repeated? true`), or throws
   `:dvergr.room.operation/op-failed` when it failed or its process
   stopped while it ran. Other arguments under the id are refused
   (`:dvergr.room.operation/op-conflict`). The record is kept in the home's
   global room."
  [{:keys [dir daemon op-id] :as opts}]
  (let [run #(if op-id (run-operation % opts) (run-on % opts))]
    (if daemon
      (run daemon)
      (with-home dir run))))
