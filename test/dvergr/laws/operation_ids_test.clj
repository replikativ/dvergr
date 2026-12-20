(ns dvergr.laws.operation-ids-test
  "Laws of operation ids (doc/runs.md, Operation ids; `dvergr.room.operation`):
   an operation a caller names by id starts its work once.

   - N concurrent duplicates admit once: one job Run, one Attempt per cell.
   - A duplicate after completion returns the same record.
   - The same id with other arguments is refused (`::operation/op-conflict`).
   - A restart in flight: what a stopped process left (an admitted record,
     with or without its Run) is answered after the restart with the
     reconciled outcome, never with a second Run.

   The entry points: the `catalog_benchmark` op (a job), `program/hire!` (a
   Run) and `runner/run!` (an experiment in a home), with fake models."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.catalog :as catalog]
            [dvergr.catalog.room :as room-wf]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.discourse :as d]
            [dvergr.jobs :as jobs]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.room.operation :as operation]
            [dvergr.room.store :as store]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [org.replikativ.spindel.core :as spindel]))

(def ^:private wait-ms
  "The bound on a wait for something that must happen (doc/testing.md)."
  60000)

(defn- with-home
  "Call `(f daemon)` on a daemon of a fresh home `dir` (default a new one)."
  ([f] (with-home (str (System/getProperty "java.io.tmpdir") "/dvergr-op-ids-" (random-uuid)) f))
  ([dir f]
   (let [prev (paths/home)]
     (paths/set-home! dir)
     (sdb/reset-conn!)
     (try
       (let [dm (daemon/start! {:agents {}})]
         (try (f dm)
              (finally (daemon/stop! dm))))
       (finally
         (sdb/reset-conn!)
         (paths/set-home! prev))))))

(defn- op [dm k args] (ops/invoke dm principal/local-principal k args))

(defn- wiki-writer
  "A scripted model that writes wiki/v1's reference wiki, then ends its turn."
  []
  (let [fixtures ((get-in (catalog/lookup "wiki/v1") [:benchmark :fixtures]))
        page (str "# Tessellate Instruments\n\n" (str/join "\n\n" (vals fixtures))
                  "\n\n[source](../docs/company.md) [products](../docs/products.md)")]
    (fn [messages _opts]
      (if (not-any? #(= :tool-result (or (:role %) (:message/role %))) messages)
        {:content ""
         :tool-calls [{:id (str "index-" (random-uuid)) :name "write_file"
                       :input {:path "/wiki/index.md" :content "# Wiki\n\n- [Tessellate](tessellate.md)\n"}}
                      {:id (str "page-" (random-uuid)) :name "write_file"
                       :input {:path "/wiki/tessellate.md" :content page}}]
         :usage {:input-tokens 1000 :output-tokens 400}
         :stop-reason :tool-use}
        {:content "Wrote the wiki." :tool-calls nil
         :usage {:input-tokens 1200 :output-tokens 20} :stop-reason :end-turn}))))

(defmacro ^:private with-fake-models [& body]
  `(with-redefs [providers/ensure-initialized! (constantly nil)
                 chat-agent/messages->api-format (fn [messages# _# _#] messages#)
                 model-chat/chat (wiki-writer)]
     ~@body))

(defn- settled [dm job-id]
  (loop [n 0]
    (let [st (op dm :job/status {:job job-id :wait-ms 20000})]
      (if (or (and (not= "running" (:status st)) (:settled st)) (< 8 n)) st (recur (inc n))))))

(defn- experiment-runs [room]
  (filterv #(= :experiment (:run/kind %)) (run/runs room {:limit 1000})))

(defn- attempts [room]
  (store/-list-attempts (:store room) (store/conversation-id room) {:limit 1000}))

(defn- concurrently
  "Call `f` from `n` threads at once; each answer, or what it threw."
  [n f]
  (let [gate (promise)
        calls (doall (repeatedly n #(future @gate (try (f) (catch Throwable t t)))))]
    (deliver gate true)
    (mapv deref calls)))

;; ---------------------------------------------------------------------------
;; catalog_benchmark: a job

(deftest a-named-benchmark-starts-one-job
  (with-home
    (fn [dm]
      (op dm :room/create {:slug "op-bench"})
      (with-fake-models
        (let [op-id (str (random-uuid))
              args {:workflow "wiki/v1" :models ["claude-haiku-4-5"] :room "op-bench" :op-id op-id}
              room (ops/resolve-room dm "op-bench")
              answers (concurrently 4 #(op dm :catalog/benchmark args))]
          (testing "N concurrent duplicates admit once: one job, one Attempt per cell"
            (is (every? map? answers) (pr-str (remove map? answers)))
            (is (= 1 (count (distinct (map :id answers)))) "every caller is answered with the one job")
            (is (= 1 (count (remove :repeated answers))) "one caller started it, the others joined")
            (is (every? #(= op-id (:op-id %)) answers))
            (let [done (settled dm (:id (first answers)))]
              (is (= "completed" (:status done)) (pr-str done)))
            (is (= 1 (count (experiment-runs room))) "one job Run")
            (is (= 1 (count (attempts room))) "one Attempt in the one cell"))
          (testing "a duplicate after completion returns the same record"
            (let [again (op dm :catalog/benchmark args)
                  status (op dm :op/status {:room "op-bench" :op-id op-id})]
              (is (true? (:repeated again)))
              (is (= (:id (first answers)) (:id again)))
              (is (= "completed" (:status again)))
              (is (= {:id op-id :kind "catalog/benchmark" :status "completed" :job (:id again)}
                     (select-keys status [:id :kind :status :job])))
              (is (= status (op dm :op/status {:room "op-bench" :op-id op-id})) "the record does not change")
              (is (= 1 (count (experiment-runs room))) "no second job")
              (is (= 1 (count (attempts room))) "no second Attempt")))
          (testing "the same id with other arguments is refused"
            (let [e (try (op dm :catalog/benchmark (assoc args :repetitions 2)) nil
                         (catch clojure.lang.ExceptionInfo e e))]
              (is (= ::operation/op-conflict (:type (ex-data e))) (pr-str e))
              (is (= 409 (ops/error-status e))))
            (is (= 1 (count (experiment-runs room))) "nothing started"))
          (testing "without a room, the home's room keeps the operation; its job runs in a new room"
            (let [elsewhere (op dm :catalog/benchmark (dissoc args :room))
                  done (settled dm (:id elsewhere))
                  again (op dm :catalog/benchmark (dissoc args :room))
                  status (op dm :op/status {:op-id op-id})]
              (is (not= (:id elsewhere) (:id (first answers)))
                  "an id names an operation of its room: in another room it is another operation")
              (is (= "completed" (:status done)))
              (is (true? (:repeated again)))
              (is (= (:id elsewhere) (:id again) (:job status)))
              (is (= "completed" (:status status)))
              (is (= (:room elsewhere) (:job-room status)) "the record names the new room before it existed")
              (is (str/starts-with? (:room elsewhere) "bench-wiki-v1-"))))
          (testing "catalog_start: concurrent duplicates start one job"
            (let [start-args {:workflow "wiki/v1" :attempts 1 :models ["claude-haiku-4-5"] :op-id (str (random-uuid))}
                  answers (concurrently 3 #(op dm :catalog/start start-args))
                  done (settled dm (:id (first answers)))]
              (is (every? map? answers) (pr-str (remove map? answers)))
              (is (= 1 (count (distinct (map :id answers)))))
              (is (= 1 (count (remove :repeated answers))))
              (is (= "completed" (:status done)))
              (is (= 1 (count (get-in done [:result :attempts]))) "one attempt")
              (is (= (:id done) (:job (op dm :op/status {:op-id (:op-id start-args)})))))))))))

(deftest a-restart-in-flight-answers-with-the-reconciled-outcome
  ;; What a process killed in flight leaves: an admitted record whose job Run
  ;; is still `:running` (killed after the Run started), and one whose Run was
  ;; never written (killed between admission and the Run's start). The
  ;; process "dies" by leaving its records as they are: `jobs/start!` writes
  ;; the job's Run row as running (or nothing) and returns.
  (let [dir (str (System/getProperty "java.io.tmpdir") "/dvergr-op-ids-restart-" (random-uuid))
        started (str (random-uuid))
        unstarted (str (random-uuid))
        args {:workflow "wiki/v1" :models ["claude-haiku-4-5"] :room "op-restart"}
        killed (fn [write-run?]
                 (fn [room opts _work & _]
                   (let [at (java.util.Date.)
                         id (:id opts)]
                     (when write-run?
                       (store/-store-run! (:store room) (store/conversation-id room)
                                          {:run/id id :run/kind :experiment :run/room (:id room)
                                           :run/actor :dvergr :run/trigger (random-uuid)
                                           :run/status :running :run/created-at at
                                           :run/started-at at :run/updated-at at}))
                     {:id id :kind :experiment :room (:id room) :status :running})))]
    (with-home dir
      (fn [dm]
        (op dm :room/create {:slug "op-restart"})
        (with-redefs [jobs/start! (killed true)]
          (op dm :catalog/benchmark (assoc args :op-id started)))
        (with-redefs [jobs/start! (killed false)]
          (op dm :catalog/benchmark (assoc args :op-id unstarted)))))
    (with-home dir
      (fn [dm]
        (let [room (ops/resolve-room dm "op-restart")
              runs-before (experiment-runs room)]
          (is (= 1 (count runs-before)))
          (testing "killed after its Run started: the Run's reconciled outcome"
            (let [status (op dm :op/status {:room "op-restart" :op-id started})
                  again (op dm :catalog/benchmark (assoc args :op-id started))]
              (is (= {:status "failed" :reason "orphaned" :job (str (:run/id (first runs-before)))}
                     (select-keys status [:status :reason :job])))
              (is (true? (:repeated again)))
              (is (= (:job status) (:id again)))
              (is (= "failed" (:status again)))))
          (testing "killed before its Run started: failed, orphaned, and never started"
            (let [status (op dm :op/status {:room "op-restart" :op-id unstarted})
                  e (try (op dm :catalog/benchmark (assoc args :op-id unstarted)) nil
                         (catch clojure.lang.ExceptionInfo e e))]
              (is (= {:status "failed" :reason "orphaned"} (select-keys status [:status :reason])))
              (is (= ::operation/op-failed (:type (ex-data e))) (pr-str e))))
          (is (= (mapv :run/id runs-before) (mapv :run/id (experiment-runs room)))
              "no repeat started a Run"))))))

;; ---------------------------------------------------------------------------
;; program/hire!: a Run

(deftest a-named-hire-hires-one-run
  (let [room (d/make-room {:id :op-ids-hire :ctx (rctx/world) :store (memory/make)})
        team (roster/make-agent (roster/make-roster {:id :op-team})
                                {:id :worker :program {:kind :scripted :delay-ms 200 :reply :done}})
        op-id (random-uuid)
        hire #(spindel/with-world (:ctx room)
                (program/hire! room team :worker (merge {:task "work" :op-id op-id} %)))]
    (try
      (let [answers (concurrently 4 #(hire nil))
            handles (remove map? answers)
            records (filter map? answers)]
        (testing "N concurrent duplicates admit once"
          (is (= 1 (count handles)) (pr-str answers))
          (is (= 3 (count records)))
          (is (every? #(= (program/run-id (first handles)) (:run/id %)) records))
          (is (= :completed (:run/status (spindel/with-world (:ctx room) @(first handles)))))
          (is (= 1 (count (run/runs room {:limit 100}))) "one Run"))
        (testing "a duplicate after completion returns the same record"
          (let [again (hire nil)]
            (is (map? again))
            (is (= (program/run-id (first handles)) (:run/id again)))
            (is (= :completed (:status again)))
            (is (= again (hire nil)))
            (is (= 1 (count (run/runs room {:limit 100}))))))
        (testing "the same id with other arguments is refused"
          (let [e (try (hire {:task "other work"}) nil (catch clojure.lang.ExceptionInfo e e))]
            (is (= ::operation/op-conflict (:type (ex-data e))) (pr-str e)))
          (is (= 1 (count (run/runs room {:limit 100}))))))
      (finally (d/close-room! room)))))

;; ---------------------------------------------------------------------------
;; runner/run!: an experiment in a home

(def ^:private competitors
  {"workflow.edn" (pr-str {:title "Competitors"
                           :task "Write the products competing with Simmis, one per line, to /out/competitors.md."
                           :capture ["/out"]})
   "checker.clj" "(ns competitors.checker (:require [clojure.string :as str]))
                  (defn check [{:keys [files]}]
                    (let [ok? (str/includes? (get files \"/out/competitors.md\" \"\") \"Wato\")]
                      {:checks {:wato? ok?} :reward (if ok? 1.0 0.0)}))"
   "gold.edn" (pr-str {})
   "fixtures/docs/market.md" "Simmis competes with Wato."})

(defn- competitor-writer [calls]
  (fn [messages _opts]
    (swap! calls inc)
    (if (not-any? #(= :tool-result (or (:role %) (:message/role %))) messages)
      {:content "" :usage {:input-tokens 800 :output-tokens 50} :stop-reason :tool-use
       :tool-calls [{:id (str "w" (random-uuid)) :name "write_file"
                     :input {:path "/out/competitors.md" :content "Wato\n"}}]}
      {:content "Done." :tool-calls nil :usage {:input-tokens 900 :output-tokens 5} :stop-reason :end-turn})))

(deftest a-named-experiment-runs-once
  (with-home
    (fn [dm]
      (let [calls (atom 0)
            op-id (random-uuid)
            opts (assoc (room-wf/experiment-plan (room-wf/bundle "competitors" competitors)
                                                 {:models ["claude-haiku-4-5"] :timeout-ms 60000})
                        :daemon dm :experiment-id :op-ids :repetitions 1 :parallelism 1 :op-id op-id)]
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/messages->api-format (fn [messages _ _] messages)
                      model-chat/chat (competitor-writer calls)]
          (let [answers (concurrently 3 #(runner/run! opts))
                room (ops/resolve-room dm (:room (first answers)))]
            (testing "N concurrent duplicates admit once: one Attempt per cell"
              (is (every? map? answers) (pr-str (remove map? answers)))
              (is (apply = (map :scorecard answers)) "every caller is answered with the one run")
              (is (some? (:scorecard (first answers))))
              (is (= 1 (count (attempts room))))
              (is (= 2 @calls) "the one cell's two model calls"))
            (testing "a duplicate after completion returns the same record"
              (let [again (runner/run! opts)]
                (is (true? (:repeated? again)))
                (is (= (str (get-in (first answers) [:scorecard :scorecard/content-id])) (:scorecard again)))
                (is (= (:room (first answers)) (:room again)))
                (is (= 1 (count (attempts room))))
                (is (= 2 @calls))))
            (testing "the same id with other arguments is refused"
              (let [e (try (runner/run! (assoc opts :parallelism 2)) nil
                           (catch clojure.lang.ExceptionInfo e e))]
                (is (= ::operation/op-conflict (:type (ex-data e))) (pr-str e))))))))))
