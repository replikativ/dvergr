(ns dvergr.laws.funded-program-candidates-cli-test
  "Law L12 of program candidates that call models
   (`dvergr.laws.funded-program-candidates-test` holds L1-L11): a granted
   call to a Claude Code model runs the CLI in explicit text mode, held to
   the execution policy the Run's inputs record. Under a dispatch-governed
   Run it is one bounded dispatch: the Run's grant admits it before the CLI
   starts, and a call the grant does not cover starts no CLI and ends the
   Run as a fault.

   No test calls a provider: the CLI is a shell script that records its
   starts and answers one fixed line, and `dvergr.model.chat/chat` is the
   real one (wrapped only to see the options a call was made with)."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.laws.funded-program-candidates-test :as laws]
            [dvergr.model.api.claude-code :as claude-code]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource]
            [dvergr.resource.statement :as statement]
            [dvergr.test-support :as ts]
            [jsonista.core :as json]))

(def ^:private cli-model "claude-code-haiku")

(def ^:private policy
  "The execution policy the Run's inputs record, in place of the one probed
   from an installed CLI."
  {:version 1 :mode :text :cli-version "law-fpc"})

(def ^:private answer
  (json/write-value-as-string
   {:type "result" :result "from the CLI" :session_id "s"
    :usage {:input_tokens 100 :output_tokens 20} :modelUsage {"claude-haiku-5-5" {}}}))

(defn- with-cli
  "`(f cli)` with the Claude Code provider's CLI a script that appends a line
   to a file at every start, with the output limit it was given, and then
   answers `answer`. `cli` is `{:starts (fn [] [limit ...]) :seen atom}`:
   the output limit of each start, and the options of each `chat` call."
  [f]
  (let [dir (doto (.getAbsoluteFile (java.io.File/createTempFile "law-fpc-cli" "")) (.delete) (.mkdirs))
        script (doto (java.io.File. dir "claude") (.createNewFile) (.setExecutable true))
        starts (java.io.File. dir "starts")
        before (claude-code/settings-snapshot)
        seen (atom [])
        chat model-chat/chat]
    (try
      (spit script (str "#!/bin/sh\ncat >/dev/null\n"
                        "printf 'limit=%s\\n' \"$CLAUDE_CODE_MAX_OUTPUT_TOKENS\" >> '" starts "'\n"
                        "printf '%s\\n' '" answer "'\n"))
      (claude-code/configure! {:cli (.getAbsolutePath script) :env nil})
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    providers/get-provider! (constantly (claude-code/create {}))
                    claude-code/execution-policy (constantly policy)
                    model-chat/chat (fn [messages opts] (swap! seen conj opts) (chat messages opts))]
        (f {:seen seen
            :starts #(if (.exists starts) (with-open [r (io/reader starts)] (vec (line-seq r))) [])}))
      (finally
        (claude-code/restore-settings! before)
        (run! #(.delete ^java.io.File %) (reverse (file-seq dir)))))))

(defn- cli-program
  "A program that declares the Claude Code model and calls it `n` times,
   keeping what each call returned: its text, or `:error`."
  [n]
  (laws/sci (str "(defn main [_]"
                 " (mapv (fn [i] (let [r (llm/call \"extract\" (str i) {:model " (pr-str cli-model) "})]"
                 "                (if (:error r) :error (:text r))))"
                 "       (range " n ")))")
            {:models #{cli-model}}))

(deftest l12-a-granted-claude-code-call-runs-in-text-mode
  (testing "the Run's inputs record the execution policy"
    (with-redefs [claude-code/execution-policy (constantly policy)]
      (is (= policy (:provider-policy (program/run-inputs (roster/agent (laws/team (cli-program 1)) :candidate)))))))
  (testing "a top-level Run without a grant of resources"
    (laws/with-memory-room :law-fpc-l12
      (fn [room]
        (with-cli
          (fn [{:keys [seen starts]}]
            (let [result @(program/hire! room (laws/team (cli-program 1)) :candidate
                                         {:task :work :settlement :discard})]
              (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/error])))
              (is (= ["from the CLI"] (:run/value result)))
              (is (= 1 (count (starts))) "the CLI started once")
              (is (= [:text] (mapv :execution-mode @seen)) "in explicit text mode")
              (is (= [policy] (mapv :expected-provider-policy @seen))
                  "held to the policy its inputs record")
              (is (= 1 (get-in result [:run/metrics :model-calls]))))))))))

(deftest l12-a-governed-run-s-grant-admits-each-cli-call-before-it-starts
  (laws/with-ledger-room :law-fpc-l12-governed
    (fn [room]
      (resource/install-unit! room {:symbol resource/model-dispatches :name "Admission" :precision 0})
      (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 1000000M
                                                    resource/model-dispatches 8M}})
      (with-cli
        (fn [{:keys [seen starts]}]
          ;; the Run is granted one dispatch and its program makes two calls
          (let [result @(program/hire! room (laws/team (cli-program 2)) :candidate
                                       {:task :work :settlement :discard
                                        :resources {resource/microdollars 100000M
                                                    resource/model-dispatches 1M}})]
            (testing "the first call is one bounded dispatch: the CLI starts with the output limit the call asked for"
              (is (= ["limit=500"] (starts))))
            (testing "the second, which the grant does not cover, starts no CLI"
              (is (= 2 (count @seen)) "both calls entered the provider path")
              (is (= 1 (count (starts)))))
            (testing "and ends the Run as a fault, though the program kept the error as data"
              (is (= :failed (:run/status result)))
              (is (= :infrastructure (get-in result [:run/metrics :failure :kind])))
              (is (= 2 (get-in result [:run/metrics :model-calls]))))
            (testing "the dispatch the Run spent is gone; the rest of its grant returned"
              (is (= {resource/microdollars 1000000M resource/model-dispatches 7M}
                     (resource/balance room))))))))))

;; D5: a single-use CLI Run is granted money beside its one admission, and
;; its call is reserved and settled at the list price of the model its
;; tokens are worth, as any other granted call.
(deftest d5-a-single-use-cli-run-pays-its-call-from-a-grant-at-list-price
  (laws/with-ledger-room :law-fpc-d5-single-use
    (fn [room]
      (resource/install-unit! room {:symbol resource/cli-run-admissions :name "CLI Run admissions" :precision 0})
      (resource/install-unit! room {:symbol resource/model-dispatches :name "Admission" :precision 0})
      (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 1000000M
                                                    resource/cli-run-admissions 2M
                                                    resource/model-dispatches 1M}})
      (let [team (roster/make-agent
                  (roster/make-roster)
                  {:id :candidate :tools #{} :model-policy {:provider :claude-code :model cli-model}
                   :program {:kind :llm :execution-mode :text :single-use? true
                             :max-model-steps 1 :auto-compact? false}})
            hire! (fn [resources]
                    ;; as `evaluation/evaluate` hires a granted cell
                    (program/hire-prepared-in! room room team :candidate
                                               {:task "answer" :settlement :discard :resources resources}
                                               nil nil
                                               {:allocation {:money-governed? true :list-price? true}}))
            cost (:microdollars (pricing/priced-usage (:list-price-of (registry/get-model! cli-model))
                                                      {:input-tokens 100 :output-tokens 20}))]
        (with-cli
          (fn [{:keys [starts]}]
            (let [handle (hire! {resource/cli-run-admissions 1M resource/microdollars 100000M})
                  result @handle
                  s (statement/statement room (program/run-id handle))]
              (is (= :completed (:run/status result)) (pr-str (:run/metrics result)))
              (is (= 1 (count (starts))) "the CLI started once")
              (is (= 100000M (:granted s)))
              (is (= [[:list :settle]] (map (juxt :basis :outcome) (:calls s))))
              (is (= [(bigdec cost)] (map :settled (:calls s))) "the reported usage at list price")
              (is (pos? cost))
              (is (= (- 1000000M cost) (get (resource/balance room) resource/microdollars))
                  "the rest of the grant returned"))
            (testing "no other unit beside the admission and microdollars"
              (is (= ::program/invalid-cli-grant
                     (try @(hire! {resource/cli-run-admissions 1M resource/model-dispatches 1M})
                          nil
                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))))))
