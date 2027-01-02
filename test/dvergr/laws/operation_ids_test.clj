(ns dvergr.laws.operation-ids-test
  "Laws of operation ids (doc/runs.md, Operation ids; `dvergr.room.operation`):
   an operation a caller names by id starts its work once.

   - N concurrent duplicates admit once: one job Run, one Attempt per cell.
   - A duplicate after completion returns the same record.
   - The same id with other arguments is refused (`::operation/op-conflict`).
   - A restart in flight: what a stopped process left (an admitted record,
     with or without its Run) is answered after the restart with the
     reconciled outcome, never with a second Run.

   - An id names one operation of its room: the same id in two rooms (also
     of one store) is two operations.
   - Each store decides an admission once, also under direct contention and
     for a write whose acknowledgement was lost (its admission token), and
     an acknowledged admission survives the process's crash.
   - A duplicate through a second store over the same connection joins the
     first caller (one writer per home: what no caller of this process runs
     and started nothing is orphaned).
   - A repeat answers with the Run its resume chain ends in (a waiting Run:
     waiting, with its reason), as `op_status` reads it; `op_status` shows an operation only to who may read it, as
     its record says from admission on (its job's owner and room; a host
     operation: who administers the home).
   - What the host gives a hire, and a caller's functions (a job's
     callbacks, a preflight's stratum function), are part of the
     arguments: functions by a stable name, an unnamed one is refused.
   - An MCP start without an op-id answers with a warning; with one, none.

   The entry points: the `catalog_benchmark` op (a job), `program/hire!` (a
   Run), `jobs/start!` and `runner/run!` (an experiment in a home), with fake
   models."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.catalog :as catalog]
            [dvergr.catalog.room :as room-wf]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.discourse :as d]
            [dvergr.jobs :as jobs]
            [dvergr.mcp.server :as mcp-server]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.ops :as ops]
            [dvergr.orchestration.daemon :as daemon]
            [dvergr.principal :as principal]
            [dvergr.room.operation :as operation]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.room.store.memory :as memory]
            [dvergr.room.store.operations :as store-operations]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.paths :as paths]
            [dvergr.test-support :as ts]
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

(defn- authorizing
  "A daemon whose authorizer is `authorize` (`(fn [principal request])`)."
  [room authorize]
  {:execution-ctx (:ctx room) :config {:auth {:authorize authorize}}})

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
              args (merge (ts/funds) {:workflow "wiki/v1" :models ["claude-haiku-4-5"] :room "op-bench" :op-id op-id})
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
            (let [start-args (merge (ts/funds) {:workflow "wiki/v1" :attempts 1 :models ["claude-haiku-4-5"] :op-id (str (random-uuid))})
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
        args (merge (ts/funds) {:workflow "wiki/v1" :models ["claude-haiku-4-5"] :room "op-restart"})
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

(defn- prepare-a [_room] nil)
(defn- prepare-b [_room] nil)

(deftest public-host-hire-distinguishes-execution-from-replay
  (let [room (d/make-room {:id :op-host :ctx (rctx/world) :store (memory/make)})
        team (roster/make-agent (roster/make-roster) {:id :worker :program {:kind :echo}})
        id (random-uuid)
        opts {:id id :on-stage (operation/named ::stage (fn [_ _]))}
        hire #(program/hire-in! room room team :worker {:task "work" :op-id id} %)]
    (try
      (spindel/with-world (:ctx room)
        (doseq [invalid [{:resume {}} {:id (random-uuid)} {:on-stage (fn [_ _])}
                         {:allocation {:from (random-uuid)}}]]
          (is (thrown? clojure.lang.ExceptionInfo (hire invalid))))
        (let [h (hire opts)]
          (is (program/run-handle? h))
          (is (= :completed (:run/status (deref h wait-ms nil))))
          (let [again (hire opts)]
            (is (not (program/run-handle? again)))
            (is (= id (program/run-id h) (program/run-id again))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (hire (assoc opts :on-stage (operation/named ::other (fn [_ _]))))))
          (is (= 1 (count (run/runs room))))))
      (finally (d/close-room! room)))))

(deftest what-the-host-gives-a-hire-is-part-of-its-arguments
  (let [room (d/make-room {:id :op-ids-hire-host :ctx (rctx/world) :store (memory/make)})
        team (roster/make-agent (roster/make-roster {:id :op-team})
                                {:id :worker :program {:kind :scripted :delay-ms 50 :reply :done}})
        policy {:tools #{} :sandboxes #{#{}} :providers #{} :max-attempts 2}
        op-id (random-uuid)
        hire #(spindel/with-world (:ctx room)
                (program/hire-in! room room team :worker {:task "work" :op-id op-id} %))
        args-of (fn [prepare protocol host-options]
                  (operation/args-hash (program/hire-operation-args room room team :worker {:task "work"}
                                                                    prepare protocol host-options)))
        refusal (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))]
    (try
      (testing "another delegation policy under the id is another call"
        (let [first-hire (hire {:delegation-policy policy})]
          (is (not (map? first-hire)) "the first call hires")
          (is (= (program/run-id first-hire) (:run/id (hire {:delegation-policy policy}))) "a repeat is answered")
          (is (= ::operation/op-conflict (:type (refusal #(hire {:delegation-policy (assoc policy :max-attempts 3)})))))
          (is (= 1 (count (run/runs room {:limit 100}))))))
      (testing "each host option counts: capabilities by reference, operations, checkpoints, a resume, the speaker"
        (let [base (args-of nil nil {})]
          (doseq [host-options [{:experiment-capabilities {:evaluators {{:verifier/id :a} (fn [& _])}}}
                                {:operations #{:room/messages}}
                                {:allocation {:money-governed? true :list-price? true}}
                                {:checkpoints {:sid-a (random-uuid)}}
                                {:resume {:from (random-uuid) :step 1}}
                                {:speaker-source "(fn [_] :reviewed)"}]]
            (is (not= base (args-of nil nil host-options)) (pr-str (keys host-options))))
          (is (not= (args-of nil nil {:experiment-capabilities {:evaluators {{:verifier/id :a} (fn [& _])}}})
                    (args-of nil nil {:experiment-capabilities {:evaluators {{:verifier/id :b} (fn [& _])}}})))
          (is (= base (args-of nil nil {:id (random-uuid) :deadline-nanos (System/nanoTime)}))
              "the Run's id and deadline belong to the call")))
      (testing "a protocol counts by its ref, a world preparer by its name; unnamed ones are refused"
        (is (not= (args-of nil {:ref {:protocol/id :p-a} :run identity} {})
                  (args-of nil {:ref {:protocol/id :p-b} :run identity} {})))
        (is (not= (args-of #'prepare-a nil {}) (args-of #'prepare-b nil {})))
        (is (= [::operation/unidentified-fn :protocol]
               ((juxt :type :argument) (refusal #(args-of nil {:run identity} {})))))
        (is (= [::operation/unidentified-fn :prepare-world!]
               ((juxt :type :argument) (refusal #(args-of (fn [_] nil) nil {}))))))
      (testing "a hire named with a var preparer runs, once, and op_status reads it as its Run's"
        (let [op-id (random-uuid)
              named-hire #(spindel/with-world (:ctx room)
                            (program/hire-prepared-in! room room team :worker {:task "prepared" :op-id op-id}
                                                       #'prepare-a))
              first-hire (named-hire)
              again (named-hire)
              read-op (fn [authorize]
                        (try (ops/invoke (authorizing room authorize)
                                         {:principal/id "party/alice" :principal/kind :human}
                                         :op/status {:room "op-ids-hire-host" :op-id (str op-id)})
                             (catch clojure.lang.ExceptionInfo e (ops/error-status e))))
              owner-may (fn [owner] (fn [_ {:keys [resource resolved]}]
                                      (or (= :room (first resource))
                                          (and (= :job (first resource)) (= owner (:owner resolved))
                                               (= "op-ids-hire-host" (:room resolved))))))]
          (is (not (map? first-hire)) (pr-str first-hire))
          (is (= :completed (:run/status (spindel/with-world (:ctx room) @first-hire))))
          (is (= (program/run-id first-hire) (:run/id again)) "the repeat is answered with the Run")
          (is (= :worker (:run/actor (run/run room (program/run-id first-hire)))))
          (is (= "completed" (:status (read-op (owner-may :worker)))) "who may read the hired agent's Runs reads it")
          (is (= 404 (read-op (owner-may :dvergr))) "who may read only the process's jobs does not")
          (is (= 2 (count (run/runs room {:limit 100}))) "one Run per named hire")))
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

(defn- stratum-by-model [cell] (:model cell))
(defn- stratum-by-case [cell] (:case cell))

(deftest a-named-experiment-runs-once
  (with-home
    (fn [dm]
      (let [calls (atom 0)
            op-id (random-uuid)
            opts (assoc (room-wf/experiment-plan (room-wf/bundle "competitors" competitors)
                                                 {:models ["claude-haiku-4-5"] :timeout-ms 60000})
                        :daemon dm :experiment-id :op-ids :repetitions 1 :parallelism 1 :op-id op-id
                        ;; D8: paid into the experiment's room and named as its source
                        :source :development :amount-dollars 1000.0 :top-up (:top-up (ts/funds)))]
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
                (is (= (:funding (first answers)) (:funding again)))
                (is (= 1 (count (attempts room))))
                (is (= 2 @calls))))
            (testing "the same id with other arguments is refused"
              (doseq [changed [(assoc opts :parallelism 2)
                               (assoc opts :judge {:dollars-per-cell 1.0})
                               ;; the CLI's environment changes the ExperimentDef's host metadata
                               (assoc opts :claude-env {"ANTHROPIC_BASE_URL" "http://elsewhere"})
                               (assoc opts :host-context-note "another note")
                               (assoc opts :preflight {:budget {:dollars 1.0}})]]
                (let [e (try (runner/run! changed) nil
                             (catch clojure.lang.ExceptionInfo e e))]
                  (is (= ::operation/op-conflict (:type (ex-data e))) (pr-str e))))
              (is (not= (operation/args-hash (runner/operation-args opts))
                        (operation/args-hash (runner/operation-args
                                              (assoc-in opts [:capabilities :evaluator :ref] {:verifier/id :other}))))
                  "capabilities count by their references"))
            (testing "a repeat still explains why a cell did not run"
              (let [short (assoc opts :op-id (random-uuid) :experiment-id :op-short :amount-dollars 0.000001)
                    initial (runner/run! short)
                    again (runner/run! short)]
                (is (= 1 (get-in initial [:unfunded :cells])))
                (is (:repeated? again))
                (is (= (select-keys initial [:funding :unfunded])
                       (select-keys again [:funding :unfunded])))
                (is (= 2 @calls))))
            (testing "a preflight's stratum function counts by its name; an unnamed one is refused"
              (let [with-stratum #(operation/args-hash
                                   (runner/operation-args (assoc opts :preflight {:budget {:dollars 1.0} :stratum-fn %})))]
                (is (not= (with-stratum #'stratum-by-model) (with-stratum #'stratum-by-case)))
                (is (= (with-stratum #'stratum-by-model)
                       (with-stratum (operation/named `stratum-by-model stratum-by-model))))
                (let [e (try (runner/run! (assoc opts :op-id (random-uuid)
                                                 :preflight {:budget {:dollars 1.0} :stratum-fn (fn [_] :any)}))
                             nil (catch clojure.lang.ExceptionInfo e e))]
                  (is (= [::operation/unidentified-fn :stratum-fn] ((juxt :type :argument) (ex-data e))) (pr-str e)))
                (is (= 1 (count (attempts room))) "nothing started")))))))))

;; ---------------------------------------------------------------------------
;; An id names one operation of its room

(deftest an-id-names-one-operation-of-its-room
  (let [shared (memory/make)
        rooms [(d/make-room {:id :op-ids-a :ctx (rctx/world) :store shared})
               (d/make-room {:id :op-ids-b :ctx (rctx/world) :store shared})
               (d/make-room {:id :op-ids-c :ctx (rctx/world) :store (memory/make)})]
        team (roster/make-agent (roster/make-roster {:id :op-team})
                                {:id :worker :program {:kind :scripted :delay-ms 100 :reply :done}})
        op-id (random-uuid)]
    (try
      (let [answers (concurrently 6 (let [n (atom -1)]
                                      #(let [room (nth rooms (mod (swap! n inc) 3))]
                                         [(:id room)
                                          (spindel/with-world (:ctx room)
                                            (program/hire! room team :worker {:task "work" :op-id op-id}))])))]
        (is (every? vector? answers) (pr-str answers))
        (doseq [room rooms]
          (testing (str (:id room))
            (let [mine (keep (fn [[rid a]] (when (= rid (:id room)) a)) answers)
                  runs (run/runs room {:limit 100})]
              (is (= 1 (count (remove map? mine))) "one caller per room hired")
              (is (= 1 (count runs)) "one Run per room, also where two rooms share a store")
              (is (= (:run/id (first runs)) (:run (operation/status room op-id))))
              (is (every? #(= (:run/id (first runs)) (:run/id %)) mine)))))
        (is (= 3 (count (distinct (map #(:run (operation/status % op-id)) rooms))))))
      (finally (run! d/close-room! rooms)))))

;; ---------------------------------------------------------------------------
;; One writer per home: a duplicate through another store over the connection

(defn- datahike-conn []
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? false :schema-flexibility :write}]
    (dh/create-database cfg)
    (dh/connect cfg)))

(defn- admission [op-id]
  {:operation/id op-id :operation/admission (random-uuid) :operation/kind :test/op
   :operation/args-hash (operation/args-hash {:a 1}) :operation/status :admitted
   ;; one instant for every caller: equal records but for their tokens
   :operation/admitted-at #inst "2026-12-19T00:00:00.000-00:00"})

(deftest a-duplicate-through-a-second-store-over-the-connection-joins
  ;; Two stores over one Datahike connection, as two rooms' views of one
  ;; control store may be: the second caller is not answered (nor taken for
  ;; orphaned) while the first runs, and gets the first caller's answer.
  (let [conn (datahike-conn)
        room (d/make-room {:id :op-ids-wrapper :ctx (rctx/world) :store (datahike-store/make conn)})
        ;; a store that resolves to one over the connection when first used,
        ;; as a fork's store does: equal to the first in nothing but that
        other (assoc room :store (datahike-store/lazy #(datahike-store/make conn) nil))
        op {:id (random-uuid) :kind :test/run-less :args {:a 1}}
        started (promise)
        release (promise)
        starts (atom 0)
        start! (fn [_] (swap! starts inc) (deliver started true) @release :the-value)]
    (try
      (is (not= (:store room) (:store other)))
      (let [first-call (future (operation/admit! room op start! :share? true :settle (fn [v] {:value v})))]
        (is (deref started wait-ms false))
        (is (= :running (:status (operation/status other (:id op))))
            "while the first caller runs it, the operation runs, also read through the second store")
        (let [second-call (future (try (operation/admit! other op start! :share? true :settle (fn [v] {:value v}))
                                       (catch Throwable t t)))]
          (is (= ::waiting (deref second-call 300 ::waiting)) "the duplicate waits for the first caller")
          (deliver release true)
          (is (= :the-value (deref first-call wait-ms ::timeout)))
          (is (= :the-value (deref second-call wait-ms ::timeout)) "and is answered with its value")
          (is (= 1 @starts) "started once")
          (is (= [:completed {:value :the-value}]
                 ((juxt :status :result) (operation/status other (:id op)))))))
      (testing "what no caller of this process runs and started nothing was left by a stopped process"
        (let [left (assoc (admission (random-uuid)) :operation/kind :test/op)]
          (store/-admit-operation! (:store other) (:id room) left)
          (is (= [:failed :orphaned] ((juxt :status :reason) (operation/status room (:operation/id left)))))
          (is (= ::operation/op-failed
                 (:type (ex-data (try (operation/admit! room {:id (:operation/id left) :kind :test/op :args {:a 1}}
                                                        (fn [_] (swap! starts inc)))
                                      nil (catch clojure.lang.ExceptionInfo e e))))))
          (is (= 1 @starts) "never started under its id")))
      (finally (d/close-room! room) (dh/release conn)))))

;; ---------------------------------------------------------------------------
;; A store decides an admission once

(deftest each-store-decides-an-admission-once
  ;; Directly on the stores, without the process's table of admissions.
  (doseq [[label st] [["memory" (memory/make)] ["datahike" (datahike-store/make (datahike-conn))]]]
    (testing label
      (let [op-id (random-uuid)
            records (repeatedly 8 #(admission op-id))
            answers (let [gate (promise)
                          calls (doall (map (fn [r] (future @gate (store/-admit-operation! st :room-a r))) records))]
                      (deliver gate true)
                      (mapv deref calls))
            [winner] (keep :admitted answers)]
        (is (= 1 (count (keep :admitted answers))) "one caller's write admitted the id")
        (is (= 7 (count (keep :existing answers))))
        (is (every? #(= (:operation/admission winner) (:operation/admission (or (:admitted %) (:existing %)))) answers)
            "every caller is answered with the winner's record")
        (is (= winner (store/-load-operation st :room-a op-id)))
        (is (some? (:admitted (store/-admit-operation! st :room-b (admission op-id))))
            "the same id in another room of the store is another operation")
        (is (= :room-b (:operation/room (store/-load-operation st :room-b op-id))))))))

(deftest an-admission-is-live-even-before-the-write-returns
  (let [st (memory/make)
        room (d/make-room {:id :op-ids-window :ctx (rctx/world) :store st})
        id (random-uuid)
        entered (promise)
        gate (promise)]
    (try
      (add-watch (:state st) ::pause
                 (fn [_ _ before after]
                   (when (and (empty? (:operations before)) (seq (:operations after)))
                     (deliver entered true)
                     (deref gate wait-ms ::timeout))))
      (let [work (future (operation/admit! room {:id id :kind :test/op :args {}}
                                           (constantly :ok) :settle identity))]
        (try
          (is (true? (deref entered wait-ms false)))
          (is (= :running (:status (operation/status room id))))
          (finally (deliver gate true)))
        (is (= :ok (deref work wait-ms ::timeout)))
        (is (= :completed (:status (operation/status room id)))))
      (finally
        (remove-watch (:state st) ::pause)
        (d/close-room! room)))))

(deftest an-unacknowledged-admission-is-decided-by-its-token
  (let [conn (datahike-conn)
        st (datahike-store/make conn)
        transact dh/transact]
    (testing "a write that committed but threw is the caller's"
      (let [r (admission (random-uuid))]
        (with-redefs [dh/transact (fn [& args] (apply transact args) (throw (ex-info "ack lost" {})))]
          (is (= (:operation/admission r)
                 (:operation/admission (:admitted (store/-admit-operation! st :room-a r))))))))
    (testing "a write that threw while another's record, equal but for its token, stands is not"
      (let [op-id (random-uuid)
            first-r (admission op-id)
            second-r (admission op-id)]
        (is (:admitted (store/-admit-operation! st :room-a first-r)))
        (is (= (dissoc first-r :operation/admission) (dissoc second-r :operation/admission)))
        (with-redefs [dh/transact (fn [& _] (throw (ex-info "ack lost" {})))]
          (is (= (:operation/admission first-r)
                 (:operation/admission (:existing (store/-admit-operation! st :room-a second-r))))))))))

(defn halt-after-admission!
  "Child JVM entry point. Die before the daemon can start the admitted job."
  [dir args]
  (with-home dir
    (fn [dm]
      (op dm :room/create {:slug (:room args)})
      (let [admit store-operations/admit!]
        (with-redefs [store-operations/admit!
                      (fn [conn record]
                        (let [answer (admit conn record)]
                          (when (and (:admitted answer) (= (str (:operation/id record)) (:op-id args)))
                            (println "PROBE-RESULT" (pr-str {:admitted (:operation/admission record)}))
                            (flush)
                            (.halt (Runtime/getRuntime) 0))
                          answer))
                      jobs/start! (fn [& _] (throw (ex-info "Missed the admission" {})))]
          (op dm :catalog/benchmark args))))))

(defn- run-crash-probe [dir args]
  (let [java (str (System/getProperty "java.home") "/bin/java")
        code (str "(require 'dvergr.laws.operation-ids-test) "
                  "(dvergr.laws.operation-ids-test/halt-after-admission! "
                  (pr-str dir) " " (pr-str args) ")")
        p (.start (doto (ProcessBuilder. ^java.util.List
                         [java "-Xmx1400m" "-XX:ActiveProcessorCount=3" (str "-Djava.io.tmpdir=" (System/getProperty "java.io.tmpdir"))
                          "-cp" (System/getProperty "java.class.path") "clojure.main" "-e" code])
                    (.redirectErrorStream true)))
        out (future (slurp (.getInputStream p)))]
    (if (.waitFor p 240000 java.util.concurrent.TimeUnit/MILLISECONDS)
      (or (some->> (str/split-lines (deref out 10000 ""))
                   (some #(when (str/starts-with? % "PROBE-RESULT ") (subs % 13)))
                   edn/read-string)
          {::no-result (deref out 10000 "")})
      (do (.destroyForcibly p) ::timeout))))

(deftest an-acknowledged-admission-survives-a-crash
  ;; The admission boundary in a process of its own: the process halts as
  ;; soon as its admission is acknowledged; a new process finds the record
  ;; and answers a repeat with it.
  (let [dir (str (System/getProperty "java.io.tmpdir") "/dvergr-op-crash-" (random-uuid))
        id (random-uuid)
        args (merge (ts/funds) {:workflow "wiki/v1" :models ["claude-haiku-4-5"]
                                :room "op-crash" :op-id (str id)})
        {:keys [admitted] :as result} (run-crash-probe dir args)]
    (is (uuid? admitted) (pr-str result))
    (when admitted
      (with-home dir
        (fn [dm]
          (let [room (ops/resolve-room dm (:room args))
                load! #(store/-load-operation (:store room) (store/conversation-id room) id)]
            (is (= admitted (:operation/admission (load!))))
            (is (= {:status "failed" :reason "orphaned"}
                   (select-keys (op dm :op/status (select-keys args [:room :op-id])) [:status :reason])))
            (let [e (try (op dm :catalog/benchmark args) nil (catch clojure.lang.ExceptionInfo e e))]
              (is (= ::operation/op-failed (:type (ex-data e))) (pr-str e)))
            (is (= admitted (:operation/admission (load!))))
            (is (empty? (experiment-runs room)))))))))

;; ---------------------------------------------------------------------------
;; A repeat follows the resume chain; op_status reads as the job is read

(deftest a-repeat-answers-with-the-run-its-resume-chain-ends-in
  (let [room (d/make-room {:id :op-ids-resumed :ctx (rctx/world) :store (memory/make)})
        [r s] [(random-uuid) (random-uuid)]
        at (java.util.Date.)
        base {:run/kind :experiment :run/room (:id room) :run/actor :dvergr :run/trigger (random-uuid)
              :run/created-at at :run/started-at at :run/updated-at at :run/ended-at at}
        op-id (random-uuid)
        opts {:kind :experiment :op-id op-id :op-args {:work "resumed"}}]
    (try
      ;; what a job orphaned by a restart and resumed by a successor leaves
      (store/-store-run! (:store room) (:id room) (assoc base :run/id r :run/status :failed :run/reason :orphaned))
      (store/-store-run! (:store room) (:id room) (assoc base :run/id s :run/status :completed
                                                         :run/resumes r :run/caused-by #{r}))
      (swap! (:state (:store room)) assoc-in [:runs (:id room) r :run/resumed-by] s)
      (store/-admit-operation! (:store room) (:id room)
                               (assoc (admission op-id) :operation/kind :job/experiment :operation/run r
                                      :operation/args-hash (operation/args-hash (jobs/operation-args room opts nil))))
      (let [status (operation/status room op-id)
            again (jobs/start! room opts (fn [_] (throw (ex-info "a repeat must not start" {}))))]
        (is (= [:completed s] [(:status status) (:resumed-as status)]))
        (is (= s (:id again)) "the repeat answers with the successor")
        (is (= [:completed :completed true] [(:status again) (:op-status again) (:repeated? again)])))
      (testing "the job's descriptor is part of its identity: another owner is another call"
        (let [e (try (jobs/start! room (assoc opts :actor :someone-else) (fn [_] nil)) nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= ::operation/op-conflict (:type (ex-data e))) (pr-str e))))
      (finally (d/close-room! room)))))

(defn- finish-a [_] nil)
(defn- finish-b [_] nil)

(deftest a-jobs-callbacks-count-by-their-names
  (let [room (d/make-room {:id :op-ids-callbacks :ctx (rctx/world) :store (memory/make)})
        opts {:kind :experiment :op-args {:work "callbacks"}}
        args-of #(operation/args-hash (jobs/operation-args room opts %))]
    (try
      (is (not= (args-of [:finish #'finish-a]) (args-of [:finish #'finish-b])))
      (is (not= (args-of [:reason-of #'finish-a]) (args-of [:finish #'finish-a])))
      (is (not= (args-of [:reason-of (operation/named :reason/a finish-a)])
                (args-of [:reason-of (operation/named :reason/b finish-a)])))
      (doseq [k [:finish :reason-of :before-finish :settled]]
        (let [e (try (jobs/start! room (assoc opts :op-id (random-uuid))
                                  (fn [_] (throw (ex-info "must not start" {})))
                                  k (fn [& _] nil))
                     nil (catch clojure.lang.ExceptionInfo e e))]
          (is (= [::operation/unidentified-fn k] ((juxt :type :argument) (ex-data e))) (pr-str e))))
      (is (empty? (run/runs room {:limit 10})) "nothing started")
      (finally (d/close-room! room)))))

(deftest op-status-shows-an-operation-only-to-who-may-read-it
  (let [room (d/make-room {:id :op-ids-authz :ctx (rctx/world) :store (memory/make)})
        alice {:principal/id "party/alice" :principal/kind :human :principal/scopes #{:dvergr/admin}}
        at (java.util.Date.)
        admit! (fn [record] (store/-admit-operation! (:store room) (:id room) record) (:operation/id record))
        bobs-job (random-uuid)
        alices-job (random-uuid)
        ;; bob's job runs; alice's never started (its process stopped first)
        bobs (admit! (assoc (admission (random-uuid)) :operation/kind :catalog/benchmark :operation/run bobs-job
                            :operation/authz (operation/job-authz bobs-job (:id room) :party/bob)))
        alices (admit! (assoc (admission (random-uuid)) :operation/kind :catalog/benchmark :operation/run alices-job
                              :operation/authz (operation/job-authz alices-job (:id room) :party/alice)))
        ;; a host operation without a Run (an experiment run in the home)
        hosts (admit! (assoc (admission (random-uuid)) :operation/kind :experiment/run
                             :operation/authz operation/host-authz))
        read-op (fn [authorize id]
                  (try (ops/invoke (authorizing room authorize) alice :op/status {:room "op-ids-authz" :op-id (str id)})
                       (catch clojure.lang.ExceptionInfo e [(ops/error-status e) (ex-message e)])))
        everything (constantly true)
        rooms-only (fn [_ {:keys [resource]}] (= :room (first resource)))
        own-jobs (fn [_ {:keys [resource resolved]}]
                   (or (= :room (first resource))
                       (and (= :job (first resource)) (= :party/alice (:owner resolved))
                            (= "op-ids-authz" (:room resolved)))))
        reads-all (fn [_ {:keys [action]}] (= :read action))]
    (try
      (store/-store-run! (:store room) (:id room)
                         {:run/id bobs-job :run/kind :experiment :run/room (:id room) :run/actor :party/bob
                          :run/trigger (random-uuid) :run/status :running :run/created-at at
                          :run/started-at at :run/updated-at at})
      (testing "an operation that started a job is read as its job"
        (is (= (str bobs-job) (:job (read-op everything bobs))))
        (is (= [404 (str "No operation " bobs " in this room")] (read-op rooms-only bobs))
            "may read the room, not the job: no such operation")
        (is (= 404 (first (read-op own-jobs bobs))) "bob's job is not alice's"))
      (testing "by the owner and room its record names from admission, also when its job never started"
        (is (nil? (store/-load-run (:store room) (:id room) alices-job)))
        (is (= {:status "failed" :reason "orphaned" :job (str alices-job)}
               (select-keys (read-op own-jobs alices) [:status :reason :job])))
        (is (= 404 (first (read-op rooms-only alices)))))
      (testing "a host operation without a Run: who administers the home"
        (is (= 404 (first (read-op reads-all hosts))) "reading everything is not administering")
        (is (= "failed" (:status (read-op everything hosts))))
        (is (= 404 (first (read-op own-jobs hosts)))))
      (finally (d/close-room! room)))))

;; ---------------------------------------------------------------------------
;; Over MCP, a start without an op-id is answered with a warning

(deftest an-mcp-start-without-an-op-id-is-warned
  (let [started (atom [])
        call (fn [tool arguments]
               (with-redefs-fn {#'dvergr.mcp.server/current-daemon (constantly {})
                                #'ops/invoke (fn [_ _ op args] (swap! started conj op) {:id "job-1" :op-id (:op-id args)})}
                 #(-> ((get @mcp-server/tool-handlers tool) {:principal principal/local-principal} arguments)
                      :structuredContent)))]
    (doseq [tool ["catalog_benchmark" "catalog_start"]]
      (testing tool
        (is (= [ops/unnamed-start-warning] (get (call tool {"workflow" "wiki/v1"}) "warnings")))
        (is (not (contains? (call tool {"workflow" "wiki/v1" "op-id" (str (random-uuid))}) "warnings")))))
    (testing "an op that starts nothing is not warned"
      (is (not (contains? (call "job_status" {"job" (str (random-uuid))}) "warnings"))))
    (is (= ["catalog/benchmark" "catalog/benchmark" "catalog/start" "catalog/start" "job/status"]
           (map #(subs (str %) 1) @started))
        "each call ran once; the warning is added to its answer")))

(deftest a-waiting-run-leaves-its-operation-waiting
  (let [room (d/make-room {:id :op-ids-waiting :ctx (rctx/world) :store (memory/make)})
        r (random-uuid)
        at (java.util.Date.)
        op-id (random-uuid)
        opts {:kind :experiment :op-id op-id :op-args {:work "waits"}}]
    (try
      (store/-store-run! (:store room) (:id room)
                         {:run/id r :run/kind :experiment :run/room (:id room) :run/actor :dvergr
                          :run/trigger (random-uuid) :run/status :waiting :run/reason :budget-exhausted
                          :run/created-at at :run/started-at at :run/updated-at at})
      (store/-admit-operation! (:store room) (:id room)
                               (assoc (admission op-id) :operation/kind :job/experiment :operation/run r
                                      :operation/args-hash (operation/args-hash (jobs/operation-args room opts nil))))
      (is (= [:waiting :budget-exhausted] ((juxt :status :reason) (operation/status room op-id))))
      (let [again (jobs/start! room opts (fn [_] (throw (ex-info "a repeat must not start" {}))))]
        (is (= [r :waiting true] [(:id again) (:op-status again) (:repeated? again)])))
      (finally (d/close-room! room)))))
