(ns dvergr.benchmarks.rss-test
  (:require [dvergr.test-support :as ts]
            [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [dvergr.agent.evaluation :as evaluation]
            [datahike.api :as db]
            [dvergr.room.run-traces :as traces]
            [dvergr.agent.roster :as roster]
            [dvergr.benchmarks.rss :as rss]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.room.registry :as registry]
            [dvergr.room.store :as store]
            [dvergr.room.store.memory :as memory]
            [dvergr.substrate.geschichte :as g]
            [muschel.fs :as fs]
            [dvergr.catalog.workspace :as workspace]
            [dvergr.runtime.ctx :as ctx]
            [org.replikativ.spindel.core :as spindel]))

(def repaired-source
  (str/replace rss/original-source
               #"(?s)\(if \(str/starts-with\? feed-url \"http\"\).*?feed-url\)\)\)"
               "(str (.resolve (java.net.URI. url) feed-url))"))

(deftest reference-cases-check-resolution-and-preserved-behavior
  (is (= 18 (count rss/url-cases)))
  (is (not= rss/original-source repaired-source))
  (let [broken (rss/check-source rss/original-source)
        repaired (rss/check-source repaired-source)]
    (is (:evaluated? broken))
    (is (false? (:url-0 broken)))
    (doseq [id [:fetch-error :fallback :rss-parse-and-limit :atom-parse]]
      (is (true? (get broken id)) (str id)))
    (is (every? true? (vals repaired)) (pr-str repaired)))
  (doseq [source ["nil" "(" "(ns dvergr.intake.rss)"]]
    (is (false? (:evaluated? (rss/check-source source)))))
  (is (= {:source? false} (rss/check-source nil))))

(deftest standalone-setup-requires-a-workspace
  (let [runtime (ctx/world)]
    (try
      (spindel/with-world runtime
        (with-redefs [g/filesystem (constantly nil)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"registered Geschichte workspace"
                                ((:prepare (rss/world-setup)) {:room {:ctx runtime}})))))
      (finally (spindel/release-world! runtime)))))

(def regression-source
  (str "(ns rss-repair-test (:require [clojure.test :refer [deftest is]] "
       "[dvergr.intake.rss :as rss] [dvergr.intake.core :as intake]))\n"
       "(deftest relative-url (with-redefs [intake/fetch-text "
       "(fn [& _] \"<link rel='alternate' type='application/rss+xml' href='feed.xml'>\")] "
       "(is (= \"https://example.org/blog/feed.xml\" "
       "(:url (first (rss/discover-feeds \"https://example.org/blog/\")))))))\n"))

(deftest rss-repair-through-real-sci-tools-and-disposal
  (doseq [variant [:unchanged :repaired :failed :scaffold-changed]]
    ;; a store with a ledger: the coder runs on a grant
    (let [room (d/make-room {:id :rss-coding-run :ctx (ctx/world) :store (ts/ledger-store :rss-coding-run)})
          repo (workspace/open-memory-workspace! room)
          repo-cfg (:config @repo)
          source (if (= :unchanged variant) rss/original-source repaired-source)
          team (roster/make-agent (roster/make-roster)
                                  {:id :coder :tools #{:clojure_eval}
                                   :model-policy {:provider :test :model "stub"}
                                   :program {:kind :llm :max-model-steps 3 :auto-compact? false}})
          calls (atom 0)
          tool-result (atom nil)
          code (str "(spit " (pr-str rss/source-path) " " (pr-str source) ") "
                    "(spit " (pr-str rss/test-path) " " (pr-str regression-source) ") "
                    "(require 'dvergr.intake.rss :reload) "
                    "(load-string (slurp " (pr-str rss/test-path) ")) "
                    "(let [result (clojure.test/run-tests 'rss-repair-test)] "
                    (when (= :scaffold-changed variant)
                      (str "(spit " (pr-str rss/dependency-path) " \"restored upstream dependency\") "))
                    "result)")]
      (try
        (spindel/with-world (:ctx room)
          ;; Parent has a different dependency; setup must replace only the fork.
          (fs/write-string! (g/filesystem (g/current-workspace (:ctx room))) rss/dependency-path "parent sentinel" false)
          (let [ws (g/current-workspace (:ctx room))]
            (doseq [argv [["add" "."] ["commit" "-m" "Parent fixture"]]]
              (is (zero? (:exit (g/execute-git ws argv))))))
          (with-redefs [providers/ensure-initialized! (constantly nil)
                        chat-agent/messages->api-format (fn [messages _ _] messages)
                        model-chat/chat
                        (fn [messages _]
                          (if (= 1 (swap! calls inc))
                            {:content "" :tool-calls [{:id "repair" :name "clojure_eval" :input {:code code}}]
                             :usage {:input-tokens 0 :output-tokens 0} :stop-reason :tool-use}
                            (do
                              (reset! tool-result
                                      (:message/content
                                       (last (filter #(= :tool-result (:message/role %)) messages))))
                              (if (= :failed variant)
                                (throw (ex-info "Provider failed after RSS repair" {}))
                                {:content "Saved source and tests." :tool-calls nil
                                 :usage {:input-tokens 0 :output-tokens 0} :stop-reason :end-turn}))))]
            (let [computation (evaluation/evaluate room team :coder (rss/definition) (rss/evaluator)
                                                   (ts/granted room team :coder (rss/definition)
                                                               {:world-setup (rss/world-setup)}))]
              (let [result (spindel/value computation)
                    receipt (:attempt-receipt result)
                    persisted (first (store/-list-attempts (:store room) (:id room) {}))]
                (is (= (if (= :failed variant) :failed :completed) (:attempt/status receipt)))
                (is (= (if (= :repaired variant) 1.0 0.0) (:attempt/reward receipt)))
                (is (str/includes? (str @tool-result) ":test 1") (str @tool-result))
                (is (str/includes? (str @tool-result) ":error 0") (str @tool-result))
                (is (str/includes? (str @tool-result) (if (= :unchanged variant) ":fail 1" ":fail 0"))
                    (str @tool-result))
                (is (= source (get-in persisted [:attempt/evidence :artifacts :files rss/source-path :source])))
                (is (= regression-source (get-in persisted [:attempt/evidence :artifacts :files rss/test-path :source])))
                (is (= (not= :scaffold-changed variant) (:dependency-unchanged? (:attempt/checks receipt))))
                (is (= (if (= :scaffold-changed variant) "restored upstream dependency" rss/dependency-source)
                       (get-in persisted [:attempt/evidence :artifacts :files rss/dependency-path :source])))
                (is (nil? (registry/lookup (get-in result [:run/result :run/world]))))
                (is (nil? (fs/stat (g/filesystem (g/current-workspace (:ctx room))) rss/source-path)))
                (is (nil? (fs/stat (g/filesystem (g/current-workspace (:ctx room))) rss/test-path)))
                (is (= "parent sentinel" (fs/read-file (g/filesystem (g/current-workspace (:ctx room))) rss/dependency-path)))
                (is (= (pr-str {:code code})
                       (db/q '[:find ?input . :where [?call :tool-call/tool-use-id "repair"]
                               [?call :tool-call/input ?input]] @(traces/connection room))))
                (is (= 2 @calls))))))
        (finally
          (try (d/close-room! room)
               (finally
                 (try (db/release repo)
                      (finally (db/delete-database repo-cfg))))))))))

(deftest scaffold-capture-fails-closed
  (let [verify (:verify (rss/evaluator))]
    (with-redefs [rss/check-source (constantly {:evaluated? true})]
      (doseq [dependency [nil {:status :missing} {:status :size-rejected}
                          {:status :ok :source "changed"}
                          {:status :unreadable :source rss/dependency-source}]]
        (let [result (verify (rss/definition)
                             {:completed? true
                              :artifacts {:files {rss/dependency-path dependency}}})]
          (is (false? (get-in result [:checks :dependency-unchanged?])))
          (is (= 0.0 (:reward result))))))))
