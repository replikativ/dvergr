(ns dvergr.laws.funded-program-candidates-catalog-test
  "Law L8 of program candidates that call models
   (`dvergr.laws.funded-program-candidates-test` holds L1-L7): a bundle's
   program candidate runs end to end with a fake model, through the ops
   `room-run` calls: fixtures in, `/out` out, the checker's verdict, the
   spend recorded. And law L10 on that path: a cell whose model call failed
   on the way to the model is a fault, and runs again on resume.

   No test calls a provider: the one model is `fake/replay`, which plays the
   case's script (`dvergr.model.fake`), with no stubbed model call."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.catalog.room :as room-wf]
            [dvergr.catalog.room-run :as room-run]
            [dvergr.model.chat :as model-chat]
            [dvergr.ops :as ops]
            [dvergr.principal :as principal]))

(defn- tmp [prefix] (str (System/getProperty "java.io.tmpdir") "/" prefix (random-uuid)))

(def ^:private hybrid-source
  "Reads the case's invoice, asks the granted model for its total and writes
   the answer where the checker reads it."
  (str "(ns candidate.hybrid)\n"
       "(require '[llm] '[clojure.string :as str])\n"
       "(defn run [task suffix]\n"
       "  (let [invoice (slurp \"/docs/invoice.txt\")\n"
       "        answer (:text (llm/call (str task \" Answer with the number only.\") invoice {:model \"fake/replay\"}))]\n"
       "    (spit \"/out/total.txt\" (str (str/trim answer) suffix))\n"
       "    answer))\n"))

(def ^:private careful-source
  "As `hybrid-source`, but it turns an error of its model call into an
   answer of its own."
  (str "(ns candidate.careful)\n"
       "(require '[llm] '[clojure.string :as str])\n"
       "(defn run [task]\n"
       "  (let [r (llm/call (str task \" Answer with the number only.\") (slurp \"/docs/invoice.txt\") {:model \"fake/replay\"})]\n"
       "    (spit \"/out/total.txt\" (if (:error r) \"unreadable\" (str/trim (:text r))))\n"
       "    :done))\n"))

(def ^:private rules-source
  "Reads the total with a pattern: no model."
  (str "(ns candidate.rules)\n"
       "(defn run [_task]\n"
       "  (let [total (second (re-find #\"Total: (\\d+)\" (slurp \"/docs/invoice.txt\")))]\n"
       "    (spit \"/out/total.txt\" (str total))\n"
       "    total))\n"))

(def ^:private definition
  {:title "Invoice totals"
   :task "Read /docs/invoice.txt and write its total to /out/total.txt."
   :capture ["/out"]
   :timeout-ms 60000
   :candidates {"hybrid" {:source "candidates/hybrid.clj"
                          :entrypoint 'candidate.hybrid/run
                          :args [""]
                          :models ["fake/replay"]
                          :budget-dollars 0.25
                          :timeout-ms 30000}
                "careful" {:source "candidates/careful.clj"
                           :entrypoint 'candidate.careful/run
                           :models ["fake/replay"]
                           :max-model-calls 4}
                "rules" {:source "candidates/rules.clj"
                         :entrypoint 'candidate.rules/run}}})

(def files
  "A two-case bundle. The script of case `right` answers with the invoice's
   total, the script of case `wrong` with another number."
  {"workflow.edn" (pr-str definition)
   "checker.clj" (str "(ns totals.checker (:require [clojure.string :as str]))\n"
                      "(defn check [{:keys [files gold]}]\n"
                      "  (let [total (get files \"/out/total.txt\")\n"
                      "        right? (= (:total gold) (some-> total str/trim))]\n"
                      "    {:checks {:wrote-total? (some? total) :right? right?} :reward (if right? 1.0 0.0)}))\n")
   "candidates/hybrid.clj" hybrid-source
   "candidates/careful.clj" careful-source
   "candidates/rules.clj" rules-source
   "cases/right/fixtures/docs/invoice.txt" "Invoice 7\nWidgets 30\nGadgets 12\nShipping and handling 0\nTotal: 42\n"
   "cases/right/gold.edn" (pr-str {:total "42"})
   "cases/right/fake.edn" (pr-str {:turns [{:text "42"}]})
   "cases/wrong/fixtures/docs/invoice.txt" "Invoice 8\nWidgets 5\nGadgets 4\nTotal: 9\n"
   "cases/wrong/gold.edn" (pr-str {:total "9"})
   "cases/wrong/fake.edn" (pr-str {:turns [{:text "11"}]})})

(def ^:private bundle-name "law-fpc-totals")

(defn- bundle [] (room-wf/bundle bundle-name files))

(defn- bench! [b home opts]
  (room-run/benchmark! b (merge {:home home :models [] :fault-retries 0 :timeout-ms 60000} opts)))

(defn- attempts
  "The room's certified Attempts in full (`attempt_detail`), by case, of the
   candidates `candidates` as `catalog_benchmark` plans them in `home`."
  [b home candidates]
  (runner/with-home home
    (fn [daemon]
      (let [op (fn [k args] (ops/invoke daemon principal/local-principal k args))
            case-of (into {} (map (juxt #(str (:environment/content-id %)) #(get-in % [:environment/metadata :case])))
                          (:environments (room-wf/experiment-plan b {:candidates candidates :timeout-ms 60000})))]
        (into (sorted-map)
              (map (fn [{:keys [id environment]}]
                     [(case-of (:content-id environment)) (op :attempt/detail {:room bundle-name :id id})]))
              (op :attempt/list {:room bundle-name :limit 100}))))))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest l8-a-bundle-s-program-candidate-runs-end-to-end-with-a-fake-model
  (let [b (bundle)
        home (tmp "dvergr-law-fpc-home-")
        run (bench! b home {:candidates ["hybrid"] :fake-models? true})]
    (testing "the program is the one candidate, scored by the bundle's checker on both cases"
      (is (zero? (:failed-cells run)) (pr-str (dissoc (:job run) :result)))
      (let [summaries (:scorecard/summary (:scorecard run))
            [summary] summaries]
        (is (= [:candidate/hybrid] (mapv :candidate/id summaries)) "no default model joins it")
        (is (= 2 (:attempt-count summary)))
        (is (= 1 (:passed-count summary)))
        (is (= 0.5 (:reward-mean summary)))
        (is (zero? (get-in summary [:spend :microdollars])) "the fake model is free")))
    (testing "each Attempt: the case's fixture in, /out out, the checker's verdict, the spend"
      (let [as (attempts b home ["hybrid"])
            right (get as "right") wrong (get as "wrong")]
        (is (= #{"right" "wrong"} (set (keys as))))
        (is (= "completed" (:status right)))
        (is (= {:wrote-total? true :right? true} (select-keys (:checks right) [:wrote-total? :right?])))
        (is (= 1.0 (:reward right)))
        (is (= "completed" (:status wrong)))
        (is (= {:wrote-total? true :right? false} (select-keys (:checks wrong) [:wrote-total? :right?]))
            "what the model answered is what the program wrote, and the checker scored it")
        (is (= 0.0 (:reward wrong)))
        (doseq [a [right wrong]]
          (is (pos? (get-in a [:spend :tokens :input])) "the call's input is recorded")
          (is (pos? (get-in a [:spend :tokens :output])) "the call's output is recorded")
          (is (zero? (get-in a [:spend :microdollars]))))
        (is (< (get-in wrong [:spend :tokens :input]) (get-in right [:spend :tokens :input]))
            "each call carried its own case's invoice: the shorter one is fewer tokens")))
    (testing "the report says a fake model ran"
      (is (str/includes? (:report run) "**Fake models:** fake/replay")))))

(deftest l8-a-program-candidate-that-calls-no-model-runs-without-fakes
  (let [b (bundle)
        home (tmp "dvergr-law-fpc-home-")
        run (bench! b home {:candidates ["rules"]})]
    (is (zero? (:failed-cells run)) (pr-str (dissoc (:job run) :result)))
    (let [summaries (:scorecard/summary (:scorecard run))
          [summary] summaries]
      (is (= [:candidate/rules] (mapv :candidate/id summaries)))
      (is (= 2 (:attempt-count summary)))
      (is (= 2 (:passed-count summary)) "it read each case's own invoice")
      (is (= 1.0 (:reward-mean summary)))
      (is (zero? (get-in summary [:spend :microdollars] 0))))
    (let [as (attempts b home ["rules"])]
      (doseq [a (vals as)]
        (is (zero? (get-in a [:spend :tokens :input] 0)) "no model was called")
        (is (zero? (get-in a [:spend :tokens :output] 0)))))))

(deftest l8-a-plan-names-the-program-candidates-and-their-models
  (let [b (bundle)]
    (testing "a candidate is a :sci AgentDef whose source is the bundle's file"
      (let [program (room-wf/candidate-program b "hybrid")]
        (is (= :sci (:kind program)))
        (is (= hybrid-source (:source program)))
        (is (= 'candidate.hybrid/run (:entrypoint program)))
        (is (= #{"fake/replay"} (:models program)))
        (is (= 0.25 (:budget-dollars program)))
        (is (= 30000 (:timeout-ms program)))
        (is (= 0.1 (:budget-dollars (room-wf/candidate-program b "hybrid" 0.1)))
            "a caller's budget is over the candidate's"))
      (let [program (room-wf/candidate-program b "rules" 0.1)]
        (is (nil? (:models program)))
        (is (nil? (:budget-dollars program)) "a program that calls no model has no budget")))
    (testing "a name the bundle does not define is refused"
      (is (= ::room-wf/unknown-candidate (refusal #(room-wf/candidate-program b "nobody"))))
      (is (= ::room-wf/unknown-candidate (refusal #(room-wf/experiment-plan b {:candidates ["nobody"]})))))
    (testing "a program that calls no model is real work: it shares no Scorecard with a fake model"
      (is (= ::room-wf/mixed-fake-models
             (refusal #(room-wf/experiment-plan b {:candidates ["hybrid" "rules"]})))))
    (testing "a candidate's source must be a bundle file, and its program a valid SCI program"
      (let [problems (fn [candidates]
                       (room-wf/check-files (assoc files "workflow.edn" (pr-str (assoc definition :candidates candidates)))))]
        (is (empty? (room-wf/check-files files)))
        (is (some #(str/includes? % "is not a file of the bundle")
                  (problems {"lost" {:source "candidates/lost.clj" :entrypoint 'candidate.lost/run}})))
        (is (some #(str/includes? % "Candidate rules")
                  (problems {"rules" {:source "candidates/rules.clj" :entrypoint 'candidate.rules/run
                                      :budget-dollars 0.25}}))
            "a budget without models")
        (is (seq (problems {"Bad Name" {:source "candidates/rules.clj" :entrypoint 'candidate.rules/run}})))
        (is (seq (problems {"rules" {:source "candidates/rules.clj" :entrypoint 'unqualified}})))))))

(deftest l10-a-cell-whose-model-call-failed-runs-again-on-resume
  (let [b (bundle)
        home (tmp "dvergr-law-fpc-home-")
        ;; the candidate writes an answer of its own when its call errs
        broken (with-redefs [model-chat/chat (fn [_messages _opts]
                                               (throw (ex-info "Max retries exceeded" {:status 503})))]
                 (bench! b home {:candidates ["careful"] :fake-models? true}))]
    (testing "an outage certifies no verdict, whatever the program wrote"
      (is (= 2 (:failed-cells broken)) (pr-str (dissoc (:job broken) :result)))
      (is (nil? (:scorecard broken))))
    (testing "running again runs both cells, now with a model"
      (let [again (bench! b home {:candidates ["careful"] :fake-models? true})
            [summary] (:scorecard/summary (:scorecard again))]
        (is (zero? (:failed-cells again)) (pr-str (dissoc (:job again) :result)))
        (is (= :candidate/careful (:candidate/id summary)))
        (is (= 2 (:attempt-count summary)))
        (is (= 1 (:passed-count summary)))))
    (testing "the bundle's bound on the candidate's model calls is in its program"
      (is (= 4 (:max-model-calls (room-wf/candidate-program b "careful"))))
      (is (nil? (:max-model-calls (room-wf/candidate-program b "hybrid")))))))
