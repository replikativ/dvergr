(ns dvergr.benchmarks.spreadsheetbench.experiment
  "SpreadsheetBench experiments (`dvergr.agent.experiment.runner`), over the
   tasks the oracle certifies (`certification-resource`, written from
   `spreadsheetbench.oracle/report`):

     (run! {:dir \"~/.cache/dvergr-bench/sb-dev\" :split :dev :sample 20 :repetitions 2
            :candidates [{:id :luna :model \"codex-subscription-luna\"}]})

   `:search` runs every episode as an SMC search over episodes instead
   (`spreadsheetbench.smc/run` options, e.g. {:particles 4 :twist :oracle};
   `:judge-model` a model spec for the `:judge` potential, e.g.
   {:model \"codex-subscription-sol-6.1\" :effort :medium}. `:export` a file
   that collects the searches' trajectories as finetune-rstr training records
   (`smc/training-records`), one EDN record per line."
  (:refer-clojure :exclude [run!])
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.benchmarks.live :as live]
            [dvergr.benchmarks.pyjson :as pj]
            [dvergr.benchmarks.spreadsheetbench.core :as sb]
            [dvergr.benchmarks.spreadsheetbench.provider :as provider]
            [dvergr.benchmarks.spreadsheetbench.smc :as smc]
            [hasch.core :as hasch])
  (:import [java.util ArrayList Collections Random]))

(def certification-resource
  "The oracle's certification of SpreadsheetBench verified_400 at the pinned
   commit (`.circleci/fetch-upstream.sh`), on the classpath. After a
   rechentafel or data bump, write it again:

     (spit \"benchmarks/resources/dvergr/benchmarks/spreadsheetbench/certified-verified-400.edn\"
           (with-out-str (clojure.pprint/pprint
                          (oracle/certification (oracle/report) \"<commit>\"))))"
  "dvergr/benchmarks/spreadsheetbench/certified-verified-400.edn")

(def upstream-faults
  "Tasks whose gold answer is wrong upstream, with the evidence: never
   graded (as BFCL's upstream-unsatisfiable tasks are not)."
  {"118-50" (str "The gold lists 11 pairs; the rule the prompt states finds 12 in the input: "
                 "ABORTING/TABORING are both in column A and the gold omits them, shifting every later "
                 "row (an independent recomputation; Opus and Sonnet both answered the 12).")})

(defn certified-ids
  "The ids the oracle certified (`certification-resource`), less the
   `upstream-faults`."
  []
  (let [{:keys [certified]} (edn/read-string (slurp (io/resource certification-resource)))]
    (into #{} (remove #(contains? upstream-faults (str %))) certified)))

(defn split-of
  "`:dev` (a third) or `:eval`, fixed by the digest of the task id."
  [{:keys [id]}]
  (if (< (Long/parseLong (subs (pj/sha256-hex (str "spreadsheetbench/" id)) 0 8) 16) (quot 0x100000000 3)) :dev :eval))

(defn select-tasks
  [{:keys [split sample seed ids] :or {seed 20260930}}]
  (let [certified (certified-ids)
        ts (cond->> (filter #(certified (:id %)) (sb/tasks))
             split (filter #(= split (split-of %)))
             ids (filter #((set ids) (:id %))))]
    (if (or (nil? sample) (>= sample (count ts)))
      (vec ts)
      (let [l (ArrayList. ^java.util.Collection (vec ts))]
        (Collections/shuffle l (Random. (long seed)))
        (vec (sort-by :id (take sample l)))))))

(defn- export-records!
  "Append `records` to the EDN-lines file `path`, one per line."
  [path records]
  (locking export-records!
    (with-open [w (io/writer (io/file path) :append true)]
      (doseq [r records] (.write w (pr-str r)) (.write w "\n")))))

(defn- search-episode
  "The protocol's episode as an SMC search (`smc/run`) with `search`'s
  options."
  [search export]
  (let [judge (some-> (:judge-model search) live/model-generate)]
    (fn [task {:keys [generate max-turns max-model-steps cancelled?]}]
      (smc/run task (cond-> (assoc search :generate generate :max-turns max-turns
                                   ;; the candidate's allowance, the search's whole
                                   :max-model-steps max-model-steps :cancelled? cancelled?)
                      judge (assoc :judge judge)
                      export (assoc :on-trajectories
                                    #(export-records! export (smc/training-records task %))))))))

(defn run!
  "Run (or resume) a SpreadsheetBench experiment over the certified tasks
   `select-tasks` picks (`:split`, `:sample`, `:seed`, `:ids`); see
   `dvergr.agent.experiment.runner/run!` for the directory, resume, fault
   re-runs and report. It forwards `:dir :repetitions :parallelism
   :experiment-id :fault-retries :preflight :allowance
   :usage-pause-threshold :usage-retries`, not the Claude Code options
   (`:claude-cli`, `:claude-env`, `:host-context-note`: the runner's defaults
   apply)."
  [{:keys [candidates agent-generate max-turns search export] :or {max-turns 30} :as opts}]
  (let [selected (select-tasks opts)
        caps (provider/capabilities selected
                                    (cond-> {:agent-generate agent-generate}
                                      search (assoc :run-episode (search-episode search export))))]
    (runner/run!
     (merge
      ;; where the cells' money comes from, and how much of it
      (select-keys opts runner/funding-option-keys)
      (select-keys opts [:dir :daemon :repetitions :parallelism :experiment-id :fault-retries :preflight :allowance
                         :usage-pause-threshold :usage-retries])
      {:benchmark :spreadsheetbench
       :capabilities caps
       :environments (mapv #(provider/environment-def % caps {:max-turns max-turns}) selected)
       :team (provider/candidate-roster candidates)
       :models candidates
       :dataset {:id (keyword "spreadsheetbench" (str "tasks-" (hasch/uuid (mapv :id selected))))
                 :metadata {:upstream "SpreadsheetBench verified_400" :tasks (count selected)}}
       :metadata {:sample (:sample opts) :seed (:seed opts) :split (:split opts)
                  :search (dissoc search :generate)}}))))
