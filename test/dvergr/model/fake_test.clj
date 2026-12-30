(ns dvergr.model.fake-test
  "The deterministic fake models: a bundle runs end to end on `fake/replay`
   and `fake/judge` through `catalog_benchmark`, without a stubbed model
   call, and twice the same way; they are refused unless enabled; a script
   that does not fit fails as `:fake-script`; a missing judgement is an
   error."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.catalog.room :as room-wf]
            [dvergr.catalog.room-run :as room-run]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.fake :as fake]
            [dvergr.model.provider :as model-provider]
            [dvergr.ops :as ops]
            [dvergr.principal :as principal]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]
            [dvergr.system.home :as home]))

(def bundle-dir "examples/workflows/fake-memo")

(defn- tmp [prefix] (str (System/getProperty "java.io.tmpdir") "/" prefix (random-uuid)))

(defn- op [daemon k args] (ops/invoke daemon principal/local-principal k args))

(defn- in-claimed-home
  "`(f)` with a new home `h` as the process's current home, claimed (as a
   daemon holds it), and `enable?` enabling the fake models on it."
  [h enable? f]
  (let [prev (paths/home)]
    (.mkdirs (io/file h))
    (paths/set-home! h)
    (try (home/claim!)
         (when enable? (home/enable-fake-models!))
         (f)
         (finally (home-lock/release!)
                  (paths/set-home! prev)))))

(defn- bench! [b home & {:as opts}]
  (room-run/benchmark! b (merge {:home home :models ["fake/replay"] :fake-models? true
                                 :fault-retries 0 :timeout-ms 60000}
                                opts)))

(defn- cases
  "`{environment-content-id case-id}` of bundle `b` as `catalog_benchmark`
   plans it (`bench!`'s timeout) in `home`."
  [b home]
  (runner/with-home home
    (fn [_]
      (into {} (map (juxt #(str (:environment/content-id %)) #(get-in % [:environment/metadata :case])))
            (:environments (room-wf/experiment-plan b {:models ["fake/replay"] :timeout-ms 60000}))))))

(defn- attempts
  "The room's certified Attempts in full (`attempt_detail`), by case."
  [b home]
  (let [case-of (cases b home)]
    (runner/with-home home
      (fn [daemon]
        (into (sorted-map)
              (map (fn [{:keys [id environment]}]
                     [(case-of (:content-id environment)) (op daemon :attempt/detail {:room "fake-memo" :id id})]))
              (op daemon :attempt/list {:room "fake-memo" :limit 100}))))))

(defn- export-lines
  "The room's `attempt_export` lines (JSON-ready maps), by case."
  [b home]
  (let [case-of (cases b home)]
    (runner/with-home home
      (fn [daemon]
        ;; The benchmark runs in its own fixture room and reports to fake-memo.
        (let [fixtures (sdb/archived-room-slugs)
              fixture-id (:room/id (sdb/room-by-slug (first fixtures)))
              repos (sdb/systems-for-room-of-type fixture-id :repo)
              workspace-id (get-in repos [0 :system :system/id])
              lines (op daemon :attempt/export {:room "fake-memo" :limit 100})]
          (is (= 1 (count fixtures) (count repos)))
          (is (uuid? workspace-id))
          (doseq [line lines effect (:effects line) :when (= "fs/write" (:effect effect))]
            (is (= workspace-id (get-in effect [:resource :system-id]))))
          (into (sorted-map) (map (juxt #(case-of (get-in % [:environment :content-id])) identity))
                lines))))))

(defn- stable-attempt
  "An Attempt without what differs between two runs of the same bundle, case
   and script (doc/room-workflows.md, \"Fake models\"): its ids (and its
   content id, which hashes them), its times, its effect log's id, its Run's
   and parent Run's ids in the trace."
  [a]
  (-> a
      (dissoc :id :run-id :content-id :started-at :elapsed-ms :certified-at)
      (update-in [:metrics :effects] dissoc :log)
      (update-in [:evidence :trace :runs] (partial mapv #(dissoc % :run/id :run/parent)))))

(defn- stable-line
  "Compare the same logical workspace across two independent homes.
   export-lines checks the physical id in each home before normalization."
  [line]
  (let [stable (fn [effect]
                 (cond-> (dissoc effect :ms)
                   (= "fs/write" (:effect effect)) (assoc-in [:resource :system-id] :workspace)))]
    (-> line (dissoc :attempt) (update :effects (partial mapv stable)))))

(deftest a-bundle-runs-end-to-end-on-fake-models
  (let [b (room-wf/read-dir bundle-dir)
        home (tmp "dvergr-fake-home-")
        run (bench! b home :repetitions 1)]
    (testing "both cases are scored by the bundle's checker"
      (is (zero? (:failed-cells run)) (pr-str (dissoc (:job run) :result)))
      (let [[summary] (:scorecard/summary (:scorecard run))]
        (is (= :workflow/fake-replay-0 (:candidate/id summary)))
        (is (= 2 (:attempt-count summary)))
        (is (= 1 (:passed-count summary)))
        (is (< (Math/abs (- (/ (+ 1.0 (/ 4.0 6.0)) 2) (:reward-mean summary))) 1e-9))
        (is (zero? (get-in summary [:spend :microdollars])))))
    (testing "each Attempt: its checks, reward, the judge's answers, and nothing spent"
      (let [as (attempts b home)
            alpha (get as "alpha") beta (get as "beta")]
        (is (= #{"alpha" "beta"} (set (keys as))))
        (is (= "fake/replay" (:model alpha)))
        (is (= "fake" (:provider alpha)))
        (is (= "completed" (:status alpha)))
        (is (= {:wrote-memo? true :tracker-right? true :memo-addresses-all? true :completed? true}
               (:checks alpha)))
        (is (= 1.0 (:reward alpha)))
        (is (= {:wrote-memo? true :tracker-right? false :memo-addresses-all? false :completed? true}
               (:checks beta)))
        (is (< (Math/abs (- (/ 4.0 6.0) (:reward beta))) 1e-9))
        (doseq [a [alpha beta]]
          (is (zero? (get-in a [:spend :microdollars])) "the candidate cost nothing")
          (is (zero? (get-in a [:judge-spend :microdollars])) "the judge cost nothing")
          (is (pos? (get-in a [:spend :tokens :output])) "synthetic usage is recorded"))
        (is (= {"addresses-L1" "Yes." "addresses-L2" "Yes."
                "addresses-L3" "No: the memo does not mention the break clause."}
               (get-in beta [:evidence :judgements])))))
    (testing "the report says fake models ran"
      (is (str/includes? (:report run) "**Fake models:** fake/judge, fake/replay")))
    (testing "the export lines carry the trajectory"
      (let [lines (export-lines b home)
            line (get lines "alpha")]
        (is (= #{"alpha" "beta"} (set (keys lines))))
        (is (= #{:attempt :environment :candidate :model :status :verdict? :reward :checks :verifier-trust
                 :spend-microdollars :messages :effects-status :effects-totals :effects}
               (set (keys line))))
        (is (true? (:verdict? line)))
        (is (= "complete" (:effects-status line)) "the effect log is complete")
        (is (= "fake/replay" (:model line)))
        (is (zero? (:spend-microdollars line)))
        (is (= [["fake-0-0" "read_file"] ["fake-1-0" "write_file"] ["fake-1-1" "write_file"]]
               (vec (for [m (:messages line) u (:tool-uses m)]
                      [(:tool-use/id u) (:tool-use/name u)]))))
        (is (= {:tool-use/id "fake-0-0" :tool-use/name "read_file" :tool-use/input {"path" "/docs/matter.md"}}
               (first (mapcat :tool-uses (:messages line))))
            "a tool call as data: its input as the tool took it, no store entity ids")
        (is (some #(= "/out/memo.md" (get-in % [:resource :path])) (:effects line)))))
    (testing "the same bundle, cases and scripts give the same Attempts and export lines"
      (let [home2 (tmp "dvergr-fake-home-")
            run2 (bench! b home2 :repetitions 1)]
        (is (zero? (:failed-cells run2)))
        (is (= (:experiment run) (:experiment run2)) "the same ExperimentDef")
        (is (= (update-vals (attempts b home) stable-attempt) (update-vals (attempts b home2) stable-attempt)))
        (is (= (update-vals (export-lines b home) stable-line) (update-vals (export-lines b home2) stable-line)))))))

(deftest fake-models-are-refused-unless-enabled
  (let [b (room-wf/read-dir bundle-dir)
        prev (paths/home)]
    (testing "a candidate"
      (let [e (try (room-run/benchmark! b {:home (tmp "dvergr-fake-home-") :models ["fake/replay"]
                                           :fault-retries 0})
                   nil
                   (catch Exception e e))]
        (is (some? e))
        (is (some #(= ::fake/not-enabled (:type (ex-data %))) (take-while some? (iterate ex-cause e)))
            (pr-str e))
        (is (= prev (paths/home)) "the process gets its home back")))
    (testing "a judge"
      (in-claimed-home (tmp "dvergr-fake-home-") false
                       (fn []
                         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"fake models are not enabled"
                                               (room-wf/evaluator b {})))
                         (home/enable-fake-models!)
                         (is (fake/enabled?))
                         (is (some? (room-wf/evaluator b {})) "enabled on the home, the judge is admitted"))))
    (testing "a home is enabled only while this process holds it"
      (let [h (tmp "dvergr-fake-home-")]
        (.mkdirs (io/file h))
        (paths/set-home! h)
        (try (is (thrown? clojure.lang.ExceptionInfo (home/enable-fake-models!)))
             (is (not (.exists (io/file h "home.edn"))) "nothing written")
             (finally (paths/set-home! prev)))))
    (testing "the provider itself refuses"
      (when-not (fake/enabled?)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not enabled"
                              (model-provider/direct-chat fake/provider [] {:model "fake/replay"})))))))

(deftest a-script-that-does-not-fit-fails-as-fake-script
  (let [script {:turns [{:text "one" :tool-calls [{:name "read_file" :input {:path "/a"}}]}
                        {:text "done"}]}
        tools [{:name "read_file"} {:name "write_file"}]
        failure #(try (fake/replay %1 %2 %3) nil
                      (catch clojure.lang.ExceptionInfo e (:dvergr.chat.agent/failure (ex-data e))))]
    (testing "the turn whose predecessors' tool calls the conversation answered"
      (is (= {:content "one" :tool-calls [{:id "fake-0-0" :name "read_file" :input {:path "/a"}}]
              :stop-reason :tool-use}
             (select-keys (fake/replay script [{:role :system} {:role :user}] tools)
                          [:content :tool-calls :stop-reason])))
      (is (= "done" (:content (fake/replay script [{:role :user} {:role :assistant}
                                                   {:role :tool-result :tool-use-id "fake-0-0"}] tools)))))
    (testing "a mismatch is a :fake-script failure"
      (is (= :fake-script (:kind (failure script [{:role :user} {:role :assistant}] tools))))
      (is (str/includes? (:cause (failure script [{:role :user} {:role :assistant}
                                                  {:role :tool-result :tool-use-id "other-call"}] tools))
                         "expects the results of the calls [\"fake-0-0\"]")
          "the result of another call than the script's")
      (is (str/includes? (:cause (failure script [{:role :user} {:role :assistant}
                                                  {:role :tool-result :tool-use-id "fake-0-0"}
                                                  {:role :assistant}] tools))
                         "the script has 2 turns"))
      (is (str/includes? (:cause (failure script [{:role :user}] [{:name "write_file"}])) "not offered"))))
  (testing "end to end: the cell faults with the failure on its Attempt, and a missing judgement is an error"
    (let [files (:files (room-wf/read-dir bundle-dir))
          b (room-wf/bundle "fake-memo"
                            (-> files
                                ;; alpha's script ends before the conversation does
                                (assoc "cases/alpha/fake.edn"
                                       (pr-str {:turns [{:tool-calls [{:name "read_file" :input {:path "/docs/matter.md"}}]}]}))
                                ;; beta's judgements leave a criterion out
                                (assoc "cases/beta/judgements.edn" (pr-str {"addresses-L1" "Yes." "addresses-L2" "Yes."}))))
          home (tmp "dvergr-fake-home-")
          run (bench! b home :repetitions 1)]
      (is (= 2 (:failed-cells run)))
      (is (nil? (:scorecard run)))
      (let [as (attempts b home)]
        (is (= {:kind :fake-script :cause "the script has 1 turns; the model was asked for turn 2 (1 tool results seen)"}
               (select-keys (get-in as ["alpha" :metrics :failure]) [:kind :cause]))
            (pr-str (get as "alpha")))
        (is (not (contains? as "beta")) "an Attempt whose judge failed is not certified"))
      (is (= {:cells-done 0 :faults 1 :cells-total 2} (select-keys (get-in run [:job :progress]) [:cells-done :faults :cells-total]))
          "neither cell has a verdict")
      (is (= {"the script has 1 turns; the model was asked for turn 2 (1 tool results seen)" 1}
             (get-in run [:job :result :incomplete :experiments 0 :candidates 0 :failures]))))))

(deftest fake-models-keep-to-their-roles-and-to-fakes
  (in-claimed-home
   (tmp "dvergr-fake-home-") true
   (fn []
     (let [b (room-wf/read-dir bundle-dir)
           refused (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
       (testing "fake and real candidates never share a run, and fake/judge judges only fakes"
         (is (= ::room-wf/mixed-fake-models
                (refused #(room-wf/experiment-plan b {:models ["fake/replay" "claude-haiku-4-5"]}))))
         (is (= ::room-wf/fake-judge-real-candidates
                (refused #(room-wf/experiment-plan b {:models ["claude-haiku-4-5"]}))))
         (is (= ::room-wf/fake-judge-real-candidates (refused #(room-wf/plan b {})))
             "no models: the default model, a real one"))
       (testing "each fake only in its role"
         (is (= ::fake/wrong-role (refused #(room-wf/experiment-plan b {:models ["fake/judge"]}))))
         (is (= ::fake/wrong-role
                (refused #(room-wf/evaluator (room-wf/bundle "fake-memo"
                                                             (assoc (:files b) "workflow.edn"
                                                                    (pr-str (assoc-in (:definition b) [:judge :model] "fake/replay"))))
                                             {})))))
       (testing "a fake model runs only on the fake provider"
         (is (= ::model-chat/fake-model-provider
                (refused #(model-chat/chat [{:role :user :content "hi"}]
                                           {:model "fake/replay" :provider :claude-code})))))))))

(deftest a-script-is-its-room-s-own
  (let [room {:id :fake-room :meta (atom {})}
        script {:turns [{:text "done"}]}]
    (fake/install-script! room script)
    (is (= {:room :fake-room :script script} (::fake/script @(:meta room))))
    (testing "a fork copies the room's :meta, but not the script: another id"
      (let [fork {:id :fake-fork :meta (atom @(:meta room))}]
        (is (= script (#'fake/room-script* room)))
        (is (= :fake-script (:kind (:dvergr.chat.agent/failure
                                    (try (#'fake/room-script* fork) nil
                                         (catch clojure.lang.ExceptionInfo e (ex-data e)))))))))))

(deftest a-missing-judgement-is-an-error
  (let [h (tmp "dvergr-fake-home-")
        b (room-wf/read-dir bundle-dir)
        environment {:environment/metadata {:case "beta"}}
        observe (fn [b] ((:observe (room-wf/evaluator b {}))
                         {:default {} :result {:run/status :completed} :environment environment
                          :execution/evidence {:files {"/out/memo.md" "# Memo"}}}))]
    (in-claimed-home
     h true
     (fn []
       (testing "every criterion recorded: the judge answers each by its id"
         (is (= ["addresses-L1" "addresses-L2" "addresses-L3"] (sort (keys (:judgements (observe b)))))))
       (testing "a criterion without a judgement throws, naming it"
         (let [b (room-wf/bundle "fake-memo" (assoc (:files b) "cases/beta/judgements.edn"
                                                    (pr-str {"addresses-L1" "Yes." "addresses-L2" "Yes."})))
               e (try (observe b) nil (catch clojure.lang.ExceptionInfo e e))]
           (is (= {:type ::fake/missing-judgement :criterion "addresses-L3"} (ex-data e)))
           (is (str/includes? (ex-message e) "\"addresses-L3\""))))))))

(deftest a-bundle-s-fake-files-are-checked
  (let [files (:files (room-wf/read-dir bundle-dir))]
    (is (= [] (room-wf/check-files files)))
    (is (some #(str/includes? % "cases/alpha/fake.edn")
              (room-wf/check-files (assoc files "cases/alpha/fake.edn" (pr-str {:turns [{}]})))))
    (is (some #(str/includes? % "cases/beta/judgements.edn")
              (room-wf/check-files (assoc files "cases/beta/judgements.edn" (pr-str {:a 1})))))
    (is (some #(str/includes? % "calibration.edn :judgements")
              (room-wf/check-files (assoc files "calibration.edn"
                                          (pr-str (assoc (read-string (get files "calibration.edn"))
                                                         :judgements {"addresses-L1" 1}))))))
    (testing "the fixture bundle calibrates with its recorded judgements"
      (is (:ok? (room-wf/calibrate (room-wf/bundle "fake-memo" files)))))))
