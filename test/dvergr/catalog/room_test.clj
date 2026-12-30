(ns dvergr.catalog.room-test
  "A workflow defined as files (doc/room-workflows.md): checked for shape, its
   checker run in SCI with no effects, and benchmarked like a catalog
   workflow, the checker's verdict on every Attempt with its `:ad-hoc` tier."
  (:require [dvergr.agent.experiment.funding :as funding]
            [dvergr.agent.experiment.runner]
            [dvergr.tools.llm-call]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.catalog.room :as room-wf]
            [dvergr.catalog.workspace :as ws]
            [dvergr.test-support :as test-support]
            [dvergr.effects :as effects]
            [dvergr.test-world :as tw]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.resource :as resource]
            [dvergr.substrate.paths :as paths]
            [dvergr.system.db :as sdb]))

(def checker
  "(ns competitors.checker
     (:require [clojure.string :as str]))

   (defn check [{:keys [files gold]}]
     (let [text (str/lower-case (get files \"/out/competitors.md\" \"\"))
           found (filter #(str/includes? text (str/lower-case %)) (:competitors gold))
           recall (/ (count found) (max 1 (count (:competitors gold))))]
       {:checks {:wrote-list? (boolean (seq text))
                 :found-all? (= (count found) (count (:competitors gold)))}
        :reward (double recall)}))")

(def files
  {"workflow.edn" (pr-str {:title "Competitors"
                           :doc "Name the products competing with a given one."
                           :task "Read /docs/market.md and write the products competing with {product}, one per line, to /out/competitors.md."
                           :params {:product "Simmis"}
                           :capture ["/out"]})
   "checker.clj" checker
   "gold.edn" (pr-str {:competitors ["Wato" "PromptQL" "Dust" "Buzz"]})
   "fixtures/docs/market.md" "Simmis competes with Wato, PromptQL, Dust and Buzz."})

(deftest a-bundle-is-checked-for-shape
  (is (= [] (room-wf/check-files files)))
  (is (some #(str/includes? % "workflow.edn is missing") (room-wf/check-files (dissoc files "workflow.edn"))))
  (is (some #(str/includes? % "checker.clj is missing") (room-wf/check-files (dissoc files "checker.clj"))))
  (is (some #(str/includes? % "not EDN") (room-wf/check-files (assoc files "workflow.edn" "{:title"))))
  (is (some #(str/includes? % ":task") (room-wf/check-files (assoc files "workflow.edn" (pr-str {:title "x"})))))
  (is (some #(str/includes? % "fixtures/ is empty")
            (room-wf/check-files (dissoc files "fixtures/docs/market.md"))))
  (testing "a bundle is content-addressed and fills its task template"
    (let [b (room-wf/bundle "competitors" files)]
      (is (= {"/docs/market.md" "Simmis competes with Wato, PromptQL, Dust and Buzz."} (:fixtures b)))
      (is (str/includes? (room-wf/task b {}) "competing with Simmis"))
      (is (str/includes? (room-wf/task b {:product "Acme"}) "competing with Acme"))
      (is (not= (:id b) (:id (room-wf/bundle "competitors" (assoc files "gold.edn" "{:competitors []}"))))))))

(deftest the-checker-runs-without-effects
  (let [gold {:competitors ["Wato" "Dust"]}]
    (is (= {:checks {:wrote-list? true :found-all? true} :reward 1.0}
           (room-wf/run-checker checker {:files {"/out/competitors.md" "wato\ndust"} :gold gold})))
    (is (= 0.5 (:reward (room-wf/run-checker checker {:files {"/out/competitors.md" "Wato"} :gold gold})))))
  (testing "it cannot reach the world"
    (doseq [[what source] [["a file" "(ns c) (defn check [_] (slurp \"/etc/hostname\"))"]
                           ["the network" "(ns c) (defn check [_] (slurp \"https://example.com\"))"]
                           ["a host class" "(ns c) (defn check [_] (System/getenv \"HOME\"))"]
                           ["other code" "(ns c (:require [dvergr.room])) (defn check [_] {:checks {} :reward 1.0})"]]]
      (is (thrown? Exception (room-wf/run-checker source {})) what)))
  (testing "a verdict must be one"
    (is (thrown-with-msg? Exception #"no verdict" (room-wf/run-checker "(ns c) (defn check [_] {:reward 2})" {})))
    (is (thrown-with-msg? Exception #"defines no `check`" (room-wf/run-checker "(ns c) (defn chek [_] nil)" {})))))

(defn- scripted-model
  "First call in an attempt: write the list (`answer`); second: end the turn."
  [calls answer]
  (fn [_messages _opts]
    (if (odd? (swap! calls inc))
      {:content ""
       :tool-calls [{:id (str "w" @calls) :name "write_file"
                     :input {:path "/out/competitors.md" :content answer}}]
       :usage {:input-tokens 800 :output-tokens 50}
       :stop-reason :tool-use}
      {:content "Done." :tool-calls nil :usage {:input-tokens 900 :output-tokens 5} :stop-reason :end-turn})))

(defn- run [answer]
  (let [prev (paths/home)
        dir (str (System/getProperty "java.io.tmpdir") "/dvergr-room-workflow-" (random-uuid))
        calls (atom 0)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/messages->api-format (fn [messages _ _] messages)
                    model-chat/chat (scripted-model calls answer)]
        (room-wf/experiment! (room-wf/bundle "competitors" files)
                             ;; D8: the experiment's money is paid into its room by the
                             ;; test's operator and named as its source
                             (merge (test-support/funds)
                                    {:home dir :models ["claude-haiku-4-5"] :repetitions 2 :timeout-ms 60000})))
      (finally
        (paths/set-home! prev)
        (sdb/reset-conn!)))))

(deftest a-bundle-benchmarks-like-a-catalog-workflow
  (testing "a complete answer"
    (let [{:keys [scorecard failed-cells]} (run "Wato\nPromptQL\nDust\nBuzz\n")
          [summary] (:scorecard/summary scorecard)]
      (is (zero? failed-cells) (pr-str (:incomplete scorecard)))
      (is (= 2 (:attempt-count summary)))
      (is (= 1.0 (:reward-mean summary)))
      (is (every? :passed? (:scorecard/entries scorecard)))))
  (testing "a partial one scores its recall; an unpromoted verifier is ad hoc"
    (let [{:keys [scorecard]} (run "Wato\nDust\n")
          [summary] (:scorecard/summary scorecard)]
      (is (= 0.5 (:reward-mean summary)))
      (is (not-any? :passed? (:scorecard/entries scorecard)))
      (is (= :ad-hoc (evaluation/evaluator-tier
                      (get-in (room-wf/experiment-plan (room-wf/bundle "competitors" files)
                                                       {:models ["claude-haiku-4-5"]})
                              [:capabilities :evaluator])))))))

(def calibration
  {:reference {"/out/competitors.md" "Wato\nPromptQL\nDust\nBuzz"}
   :damaged {:one-missing {:files {"/out/competitors.md" "Wato\nPromptQL\nDust"} :loses [:found-all?]}
             :empty {:files {} :loses [:wrote-list? :found-all?]}}})

(deftest a-checker-earns-trust-by-calibration
  (let [b (room-wf/bundle "competitors" (assoc files "calibration.edn" (pr-str calibration)))]
    (testing "the reference passes and scores highest; every damage is noticed"
      (let [c (room-wf/calibrate b)]
        (is (:ok? c) (pr-str (:problems c)))
        (is (= 1.0 (get-in c [:reference :reward])))
        (is (every? :ok? (vals (:damaged c))))))
    (testing "a checker that misses a damage does not calibrate"
      (let [lenient (room-wf/bundle "competitors"
                                    (assoc files
                                           "calibration.edn" (pr-str calibration)
                                           "checker.clj" "(ns c) (defn check [_] {:checks {:wrote-list? true :found-all? true} :reward 1.0})"))
            c (room-wf/calibrate lenient)]
        (is (not (:ok? c)))
        (is (some #(re-find #"one-missing still passes" %) (:problems c)))))
    (testing "without a calibration there is nothing to earn trust with"
      (is (not (:ok? (room-wf/calibrate (room-wf/bundle "competitors" files))))))
    (testing "promotion: calibrated now, recorded on the host, the verifier trusted as :room"
      (let [prev (paths/home)]
        (try
          (paths/set-home! (str (System/getProperty "java.io.tmpdir") "/dvergr-promote-" (random-uuid)))
          (is (= :ad-hoc (room-wf/tier b)))
          (is (:promoted? (room-wf/promote! b "marketing")))
          (is (= :room (room-wf/tier b)))
          (is (= :room (evaluation/evaluator-tier (room-wf/evaluator b {}))))
          (testing "a changed bundle is new and not promoted"
            (is (= :ad-hoc (room-wf/tier (room-wf/bundle "competitors"
                                                         (assoc files "calibration.edn" (pr-str calibration)
                                                                "gold.edn" (pr-str {:competitors ["Wato"]})))))))
          (testing "one that fails calibration is not promoted"
            (is (false? (:promoted? (room-wf/promote! (room-wf/bundle "competitors" files) "marketing")))))
          (finally (paths/set-home! prev)))))))

(defn- with-workspaces [f]
  (tw/with-room! {:systems {"room-repo-fixture" {:type :repo}}}
    (fn [root]
      (let [open (atom [])
            workspace (fn []
                        (let [fork (tw/fork! (:ctx root) {})]
                          (swap! open conj fork)
                          (:world fork)))]
        (try (f workspace)
             (finally (run! tw/discard! (reverse @open))))))))

(defmacro ^:private deftest-with-workspaces [test-name [workspace] & body]
  `(deftest ~test-name
     (with-workspaces (fn [~workspace] ~@body))))

(deftest-with-workspaces a-bundle-travels-as-files-and-a-manifest [workspace]
  (let [room {:id :room-workflow-export :ctx (workspace)}
        other {:id :room-workflow-import :ctx (workspace)}
        fs (assoc files "calibration.edn" (pr-str calibration))]
    (ws/ensure-workspace! room)
    (ws/seed! room (into {} (map (fn [[p t]] [(str "/workflows/competitors/" p) t])) fs))
    (let [{:keys [manifest] :as export} (room-wf/export room "competitors")]
      (testing "the manifest names the bundle and its calibration"
        (is (= "dvergr-workflow/1" (:format manifest)))
        (is (= (str (:id (room-wf/bundle "competitors" fs))) (:bundle manifest)))
        (is (true? (get-in manifest [:calibration :ok?]))))
      (testing "imported elsewhere, it is the same bundle"
        (let [b (room-wf/import! other export "rivals")]
          (is (= (:bundle manifest) (str (:id b))))
          (is (= ["rivals"] (room-wf/list-bundles other)))
          (is (= (:id b) (:id (room-wf/read-bundle other "rivals"))))))
      (testing "files changed after export are refused"
        (is (thrown-with-msg? Exception #"changed after export"
                              (room-wf/import! other (assoc-in export [:files "gold.edn"] "{:competitors []}")))))
      (testing "and it runs from a directory"
        (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "bundle-" (random-uuid)) "competitors")]
          (doseq [[p t] (:files export)]
            (io/make-parents (io/file dir p))
            (spit (io/file dir p) t))
          (is (= (:bundle manifest) (str (:id (room-wf/read-dir dir)))))
          (doseq [f (reverse (file-seq (.getParentFile dir)))] (.delete f)))))))

(deftest-with-workspaces a-checker-can-be-given-the-pages-the-attempt-fetched [workspace]
  (let [fs {"workflow.edn" (pr-str {:title "Quotes" :task "Quote a page." :capture ["/out"] :fetched true})
            "checker.clj" "(ns q (:require [clojure.string :as str]))
                           (defn check [{:keys [files fetched]}]
                             (let [quote (get files \"/out/quote.md\" \"\")
                                   ok (boolean (some #(str/includes? % quote) (vals fetched)))]
                               {:checks {:quote-fetched? ok} :reward (if ok 1.0 0.0)}))"
            "fixtures/README.md" "Quote a page."}
        b (room-wf/bundle "quotes" fs)
        room {:id :room-workflow-fetched :ctx (workspace)}]
    (testing "the environment records the attempt's effects"
      (let [plan (room-wf/experiment-plan b {:models ["claude-haiku-4-5"]})]
        (is (= {:record true} (get-in plan [:environments 0 :environment/world :effects])))))
    (ws/ensure-workspace! room)
    (ws/seed! room {"/out/quote.md" "the page says hello"})
    (let [r (effects/recording!)
          boundary (constantly {:handlers (effects/handlers [[:record {:id r}]])})
          get! #(effects/perform! boundary {:effect :http/request :resource {:method :get :url %1}}
                                  (constantly {:status %2 :headers {} :body %3}))]
      (get! "https://example.test/a" 200 "<p>the page says hello</p>")
      (get! "https://example.test/missing" 404 "not found")
      (effects/set-world-recording! (:ctx room) r)
      (let [ev (room-wf/evaluator b {})
            captured ((:capture ev) {:world/room room})]
        (is (= {"https://example.test/a" "the page says hello"} (:fetched captured))
            "successful GETs only, as text")
        (is (= 1.0 (:reward ((:verify ev) nil {:run-status :completed :files (:files captured)
                                               :fetched (:fetched captured)}))))
        (is (= 0.0 (:reward ((:verify ev) nil {:run-status :completed :files (:files captured) :fetched {}})))
            "a quote from a page not fetched does not count"))
      (effects/release! r))))

(def ^:private quote-checker
  "(ns q (:require [clojure.edn :as edn] [clojure.string :as str]))
   (defn check [{:keys [files fetched]}]
     (let [{:keys [quote source-url]} (edn/read-string (get files \"/out/answer.edn\" \"{}\"))
           page (get fetched source-url \"\")
           ok (boolean (and quote (str/includes? page quote)))]
       {:checks {:quote-fetched? ok} :reward (if ok 1.0 0.0)}))")

(def ^:private quote-files
  {"workflow.edn" (pr-str {:title "Quote" :task "Find a product page and quote it in /out/answer.edn."
                           :capture ["/out"] :fetched true})
   "checker.clj" quote-checker
   "fixtures/README.md" "Quote a page."})

(defn- fetching-model
  "First call: search the (frozen) web, fetch a page, write the quote; second: end."
  [calls]
  (fn [messages _opts]
    (swap! calls inc)
    (if (not-any? #(= :tool-result (or (:role %) (:message/role %))) messages)
      {:content ""
       :tool-calls [{:id (str "e" @calls) :name "clojure_eval"
                     :input {:code (str "(let [s (babashka.http-client/get \"https://api.search.brave.com/res/v1/web/search\" "
                                        "{:query-params {:q \"agents team\" :count 5}}) "
                                        "p (babashka.http-client/get \"https://www.watolabs.com/\")] "
                                        "(spit \"/out/answer.edn\" (pr-str {:quote \"your team and AI agents\" "
                                        ":source-url \"https://www.watolabs.com/\"})) "
                                        "[(:status s) (:status p)])")}}]
       :usage {:input-tokens 800 :output-tokens 80} :stop-reason :tool-use}
      {:content "Done." :tool-calls nil :usage {:input-tokens 900 :output-tokens 5} :stop-reason :end-turn})))

(deftest a-frozen-web-is-the-web-a-live-run-saw
  (let [fetched [{"https://www.watolabs.com/" "<html><title>Wato</title><script>x()</script><p>Wato is where your team and AI agents work together.</p></html>"
                  "https://api.search.brave.com/res/v1/web/search?q=x" "{\"web\":{}}"}
                 {"http://insecure.test/" "skipped"}]
        pages (room-wf/frozen-pages fetched)]
    (testing "fetched pages become frozen text pages; search responses and plain http do not"
      (is (= {"https://www.watolabs.com/" {:title "Wato" :body "Wato Wato is where your team and AI agents work together."}}
             pages)))
    (let [b (room-wf/bundle "quote" quote-files)
          frozen (room-wf/bundle "quote-frozen" (room-wf/freeze b quote-files pages))]
      (testing "the frozen variant is a bundle of its own"
        (is (= :frozen (get-in frozen [:definition :web])))
        (is (not= (:id b) (:id frozen))))
      (testing "an attempt meets the frozen web, and the checker sees what it fetched there"
        (let [prev (paths/home)
              calls (atom 0)]
          (try
            (with-redefs [providers/ensure-initialized! (constantly nil)
                          chat-agent/messages->api-format (fn [messages _ _] messages)
                          model-chat/chat (fetching-model calls)]
              (let [{:keys [scorecard failed-cells]}
                    (room-wf/experiment! frozen (merge (test-support/funds) {:home (str (System/getProperty "java.io.tmpdir") "/dvergr-frozen-" (random-uuid))
                                                                             :models ["claude-haiku-4-5"] :timeout-ms 60000}))]
                (is (zero? failed-cells) (pr-str (:incomplete scorecard)))
                (is (= 1.0 (:reward-mean (first (:scorecard/summary scorecard)))))))
            (finally (paths/set-home! prev) (sdb/reset-conn!))))))))

(deftest a-judge-answers-what-the-checker-asks
  (let [fs {"workflow.edn" (pr-str {:title "Finds" :task "List finds." :capture ["/out"]
                                    :judge {:model "claude-code-haiku" :max-requests 2}})
            "checker.clj" "(ns j (:require [clojure.string :as str]))
                           (defn- finds [files] (remove str/blank? (str/split-lines (get files \"/out/finds.md\" \"\"))))
                           (defn judge-requests [{:keys [files]}]
                             (vec (for [f (finds files)] {:id f :prompt (str \"Is \" f \" relevant? yes or no\")})))
                           (defn check [{:keys [files judgements]}]
                             (let [fs (finds files)
                                   yes (filter #(str/starts-with? (str/lower-case (get judgements % \"\")) \"yes\") fs)]
                               {:checks {:all-relevant? (= (count yes) (count fs))}
                                :reward (double (/ (count yes) (max 1 (count fs))))}))"
            "fixtures/README.md" "x"}
        b (room-wf/bundle "finds" fs)
        asked (atom [])
        ev (room-wf/evaluator b {:judge-fn (fn [p] (swap! asked conj p) (if (re-find #"Dock" p) "Yes." "No."))})
        evidence ((:observe ev) {:default {} :result {:run/status :completed}
                                 :execution/evidence {:files {"/out/finds.md" "Dock\nPizza\nThird"}}})]
    (testing "the judge is asked once, when observed, within max-requests, and its answers kept"
      (is (= 2 (count @asked)))
      (is (= {"Dock" "Yes." "Pizza" "No."} (:judgements evidence))))
    (testing "the checker scores with the answers; re-verifying asks no one"
      (reset! asked [])
      (is (= 0.3333333333333333 (:reward ((:verify ev) nil evidence))))
      (is (empty? @asked)))
    (testing "the judge model is part of the verifier's basis"
      (is (= "claude-code-haiku" (get-in (evaluation/evaluator-ref ev) [:verifier/basis :judge]))))))

(deftest a-model-judge-s-usage-is-charged-to-the-observation
  ;; without `:judge-fn`, the judge is the workflow's model (here stubbed):
  ;; its usage goes to the spend the evaluation binds around `observe`
  (let [fs {"workflow.edn" (pr-str {:title "Finds" :task "List finds." :capture ["/out"]
                                    :judge {:model "claude-haiku-4-5" :max-requests 2}})
            "checker.clj" "(ns j)
                           (defn judge-requests [_] [{:id \"a\" :prompt \"Relevant?\"}])
                           (defn check [{:keys [judgements]}]
                             {:checks {:judged? (= \"Yes.\" (get judgements \"a\"))} :reward 1.0})"
            "fixtures/README.md" "x"}
        ev (room-wf/evaluator (room-wf/bundle "finds" fs) {})
        spending (resource/spending nil [:observe :r])]
    (with-redefs [dvergr.tools.llm-call/cheap-llm-call
                  (fn [_ _ {:keys [model]}] {:text "Yes." :model model :usage {:input-tokens 30 :output-tokens 2}})]
      (let [evidence (binding [resource/*spend-wallet* spending]
                       ((:observe ev) {:default {} :result {:run/status :completed}
                                       :execution/evidence {:files {}}}))]
        (is (= {"a" "Yes."} (:judgements evidence)))
        (let [calls @(:calls spending)]
          (is (= [{:model "claude-haiku-4-5" :usage {:input-tokens 30 :output-tokens 2}}]
                 (mapv #(select-keys % [:model :usage]) calls)))
          (is (true? (get-in calls [0 :priced :priced?]))))))))

(deftest a-task-s-answer-sources-stay-out-of-reach
  (let [b (room-wf/bundle "blocked" (assoc files "workflow.edn"
                                           (pr-str {:title "C" :task "t" :capture ["/out"] :fetched true
                                                    :blocked-sources ["simm.is"]})))]
    (testing "the environment refuses them"
      (is (= {:record true :deny-hosts #{"simm.is"}}
             (get-in (room-wf/experiment-plan b {:models ["claude-haiku-4-5"]})
                     [:environments 0 :environment/world :effects]))))
    (testing "a frozen web leaves them out"
      (let [web (-> (room-wf/freeze b files {"https://simm.is/blog" {:title "answer" :body "Wato PromptQL"}
                                             "https://dust.tt/" {:title "Dust" :body "agents"}})
                    (get "web.edn") clojure.edn/read-string)]
        (is (= ["https://dust.tt/"] (keys web)))))))

(deftest-with-workspaces an-attempt-that-reached-for-the-answer-is-marked [workspace]
  (let [b (room-wf/bundle "blocked2" (assoc files "workflow.edn"
                                            (pr-str {:title "C" :task "t" :capture ["/out"] :blocked-sources ["simm.is"]})))
        room {:id :room-workflow-denials :ctx (workspace)}
        sink (effects/make-sink)]
    (ws/ensure-workspace! room)
    (ws/seed! room {"/out/competitors.md" "Wato"})
    (effects/set-world-sink! (:ctx room) sink)
    (let [boundary (effects/boundary-resolver nil nil {:world (constantly [[:deny-hosts #{"simm.is"}]])
                                                       :world-sink #(effects/world-sink (:ctx room))})]
      (try (effects/perform! boundary {:effect :http/request :resource {:method :get :url "https://simm.is/blog"}}
                             (constantly nil))
           (catch Exception _))
      (dotimes [_ 2000]
        (effects/perform! boundary {:effect :fs/stat} (constantly nil))))
    (is (empty? (effects/denials @sink)) "the denied request fell out of the window")
    (let [ev (room-wf/evaluator b {})
          captured ((:capture ev) {:world/room room})
          evidence ((:observe ev) {:default {} :result {:run/status :completed} :execution/evidence captured})]
      (is (= {:blocked 1} (:denials captured)))
      (is (false? (get-in ((:verify ev) nil evidence) [:checks :no-blocked-fetch?]))))))

(deftest-with-workspaces a-bundle-with-cases-is-a-dataset [workspace]
  (let [fs {"workflow.edn" (pr-str {:title "Cases" :task "Answer /docs/q.txt in /out/a.txt." :capture ["/out"]})
            "checker.clj" "(ns c) (defn check [{:keys [files gold]}]
                             (let [ok (= (:answer gold) (get files \"/out/a.txt\"))]
                               {:checks {:right? ok} :reward (if ok 1.0 0.0)}))"
            "cases/one/fixtures/docs/q.txt" "1+1"
            "cases/one/gold.edn" (pr-str {:answer "2"})
            "cases/two/fixtures/docs/q.txt" "2+2"
            "cases/two/gold.edn" (pr-str {:answer "4"})}
        b (room-wf/bundle "cases" fs)
        plan (room-wf/experiment-plan b {:models ["claude-haiku-4-5"]})
        envs (:environments plan)
        ev (room-wf/evaluator b {})]
    (testing "one environment per case, named in its metadata"
      (is (= ["one" "two"] (mapv #(get-in % [:environment/metadata :case]) envs)))
      (is (= 2 (count (distinct (map :environment/content-id envs))))))
    (testing "each world starts with its case's fixtures"
      (let [room {:id :room-workflow-cases :ctx (workspace)}
            setup (get-in plan [:capabilities :world-setup])]
        ((:prepare setup) {:room room :environment (second envs)})
        (is (= "2+2" (get (ws/read-tree room "/docs") "/docs/q.txt")))))
    (testing "and is scored against its case's gold"
      (is (= 1.0 (:reward ((:verify ev) (second envs) {:run-status :completed :files {"/out/a.txt" "4"}}))))
      (is (= 0.0 (:reward ((:verify ev) (first envs) {:run-status :completed :files {"/out/a.txt" "4"}})))))))

(deftest an-attempt-stopped-by-a-limit-is-scored-only-when-the-workflow-says-so
  (let [answer {:execution/evidence {:files {"/out/competitors.md" "Wato\nPromptQL\nDust\nBuzz"}}}
        verdict (fn [fs observed]
                  (let [ev (room-wf/evaluator (room-wf/bundle "competitors" fs) {})]
                    ((:verify ev) nil ((:observe ev) (merge {:default {}} answer observed)))))
        scoring (assoc files "workflow.edn"
                       (pr-str (assoc (read-string (get files "workflow.edn")) :score-on-limit true)))]
    (doseq [[limit status] [[:timeout :cancelled] [:program-timeout :cancelled] [:model-steps :failed] [:budget :failed]]
            :let [stopped {:result {:run/status status} :stopped-by limit}]]
      (testing (str "stopped by " limit ": by default it scores 0, whatever it wrote")
        (is (= 0.0 (:reward (verdict files stopped))))
        (is (true? (get-in (verdict files stopped) [:checks :found-all?]))))
      (testing (str "stopped by " limit ": :score-on-limit scores the files it left, and it did not complete")
        (is (= 1.0 (:reward (verdict scoring stopped))))
        (is (false? (get-in (verdict scoring stopped) [:checks :completed?])))))
    (testing "only a limit: a Run cancelled or failed for another reason still scores 0"
      (is (= 0.0 (:reward (verdict scoring {:result {:run/status :cancelled}}))))
      (is (= 0.0 (:reward (verdict scoring {:result {:run/status :failed}})))))
    (testing "a completed attempt scores as before"
      (is (= 1.0 (:reward (verdict scoring {:result {:run/status :completed}})))))
    (testing "the old key is refused, not ignored"
      (is (some #(str/includes? % ":score-on-timeout")
                (room-wf/check-files (assoc files "workflow.edn"
                                            (pr-str (assoc (read-string (get files "workflow.edn"))
                                                           :score-on-timeout true)))))))))

(deftest ordinary-program-validation-keeps-benchmark-validation-strict
  (let [program {"workflow.edn" "{:title \"Task\" :task \"Write /out/result.md\" :capture [\"/out\"]}"}
        parsed (room-wf/bundle "task" program :program)]
    (is (empty? (room-wf/check-files program :program)))
    (is (nil? (:checker parsed)))
    (is (empty? (:fixtures parsed)))
    (is (empty? (:cases parsed)))
    (is (= 2 (count (room-wf/check-files program))))
    (is (thrown? Exception (room-wf/bundle "task" program)))
    (is (= (:id (room-wf/bundle "competitors" files))
           (:id (room-wf/bundle "competitors" files :program))))
    (doseq [text ["true" "nil" "[]" "{:title \"missing task\"}" "{:title"]]
      (is (seq (room-wf/check-files (assoc program "workflow.edn" text) :program))))
    (is (thrown? Exception (room-wf/check-files program :unknown)))
    (is (thrown? Exception (room-wf/bundle "task" program :unknown)))))

(deftest program-validation-does-not-bypass-fixture-pack-validation
  (let [program {"workflow.edn" "{:title \"Task\" :task \"Read input\"}"}
        pack (pr-str {:kind :dvergr/fixture-pack :version 1 :files {"/docs/a.md" "packed"}})]
    (doseq [source [(assoc program "fixture-pack.edn" "{}")
                    (assoc program "cases/unselected/fixture-pack.edn" "nil")
                    (assoc program "fixture-pack.edn" pack "fixtures/docs/a.md" "inline")]]
      (is (seq (room-wf/check-files source :program)))
      (is (thrown? clojure.lang.ExceptionInfo (room-wf/bundle "task" source :program))))))

(defn- with-definition [fs f & args]
  (assoc fs "workflow.edn" (pr-str (apply f (read-string (get fs "workflow.edn")) args))))

(defn- candidate-programs [plan]
  (mapv :agent/program (vals (:roster/agents (:team plan)))))

(deftest a-bundle-sets-its-candidates-step-limit
  (let [stepped (room-wf/bundle "competitors" (with-definition files assoc :max-model-steps 200))
        plain (room-wf/bundle "competitors" files)
        opts {:models ["claude-haiku-4-5"]}]
    (testing "workflow.edn's :max-model-steps is the candidate program's"
      (is (= [200] (map :max-model-steps (candidate-programs (room-wf/experiment-plan stepped opts)))))
      (is (= 200 (:max-model-steps (room-wf/plan stepped opts))) "and catalog_start's"))
    (testing "a caller's :max-model-steps overrides it, as :timeout-ms does"
      (is (= [64] (map :max-model-steps
                       (candidate-programs (room-wf/experiment-plan stepped (assoc opts :max-model-steps 64))))))
      (is (= 64 (:max-model-steps (room-wf/plan stepped (assoc opts :max-model-steps 64))))))
    ;; It was `{:kind :llm :budget-dollars 0.5}`: a candidate without a
    ;; named budget no longer carries the flat $0.50, its cell's grant is
    ;; derived from its work (`dvergr.agent.experiment.funding/cell-grant`).
    (testing "without one the program default applies"
      (is (= [{:kind :llm}] (candidate-programs (room-wf/experiment-plan plain opts)))))
    (testing "the AgentDef's own bounds: 1 to 256"
      (doseq [bad [0 257 2.5 "200"]]
        (is (some #(str/includes? % ":max-model-steps")
                  (room-wf/check-files (with-definition files assoc :max-model-steps bad)))
            (pr-str bad)))
      (is (empty? (room-wf/check-files (with-definition files assoc :max-model-steps 256))))
      (is (empty? (room-wf/check-files (with-definition files assoc :max-model-steps 1)))))))

(deftest a-step-limit-is-part-of-the-experiment-s-identity
  (let [b (room-wf/bundle "competitors" files)
        experiment (fn [steps]
                     (dvergr.agent.experiment.runner/experiment-def
                      (assoc (room-wf/experiment-plan b (cond-> {:models ["claude-haiku-4-5"]}
                                                          steps (assoc :max-model-steps steps)))
                             :id :competitors)))
        [default e32 e200] (map experiment [nil 32 200])
        agent-ids #(mapv :candidate/agent-content-id (:experiment/candidates %))]
    (testing "results at 32 and at 200 steps are never one experiment"
      (is (not= (agent-ids e32) (agent-ids e200)))
      (is (not= (:experiment/content-id e32) (:experiment/content-id e200))))
    (testing "the same limit is the same experiment"
      (is (= (:experiment/content-id e200) (:experiment/content-id (experiment 200)))))
    (testing "an explicit limit is not the default one: the AgentDef says which it ran with"
      (is (not= (:experiment/content-id default) (:experiment/content-id e32))))))

(deftest a-bundle-sets-its-candidates-budget
  (let [funded (room-wf/bundle "competitors" (with-definition files assoc :budget-dollars 2.0))
        plain (room-wf/bundle "competitors" files)
        opts {:models ["claude-haiku-4-5"]}]
    (testing "workflow.edn's :budget-dollars is the candidate program's"
      (is (= [2.0] (map :budget-dollars (candidate-programs (room-wf/experiment-plan funded opts)))))
      (is (= 2.0 (:budget-dollars (room-wf/plan funded opts))) "and catalog_start's"))
    (testing "a caller's :budget-dollars overrides it, as :max-model-steps does"
      (is (= [0.25] (map :budget-dollars
                         (candidate-programs (room-wf/experiment-plan funded (assoc opts :budget-dollars 0.25))))))
      (is (= 0.25 (:budget-dollars (room-wf/plan funded (assoc opts :budget-dollars 0.25))))))
    ;; It was "the default applies: $0.50" in the candidate's program: the
    ;; flat default is gone, the cell's grant is derived and is its budget.
    (testing "without one the candidate names none: its cell's derived grant is its budget"
      (is (= [{:kind :llm}] (candidate-programs (room-wf/experiment-plan plain opts))))
      (let [plan (room-wf/experiment-plan plain opts)
            grant (funding/cell-grant (first (vals (:roster/agents (:team plan)))) (first (:environments plan)))]
        (is (= :derived (:basis grant)))
        (is (= (:microdollars grant) (max funding/floor-microdollars (* (:calls grant) (:call-microdollars grant))))
            "its bound on model calls times one worst-case call, at least the floor of $2")))
    (testing "a positive, finite number"
      (doseq [bad [0 -1 0.0 "2" ##Inf ##NaN]]
        (is (some #(str/includes? % ":budget-dollars")
                  (room-wf/check-files (with-definition files assoc :budget-dollars bad)))
            (pr-str bad)))
      (doseq [ok [1 0.01 2.5]]
        (is (empty? (room-wf/check-files (with-definition files assoc :budget-dollars ok))) (pr-str ok))))))

(deftest a-budget-is-part-of-the-experiment-s-identity
  (let [experiment (fn [fs opts]
                     (dvergr.agent.experiment.runner/experiment-def
                      (assoc (room-wf/experiment-plan (room-wf/bundle "competitors" fs)
                                                      (merge {:models ["claude-haiku-4-5"]} opts))
                             :id :competitors)))
        agent-ids #(mapv :candidate/agent-content-id (:experiment/candidates %))
        cheap (experiment files {:budget-dollars 0.5})
        rich (experiment files {:budget-dollars 2.0})]
    (testing "results at $0.50 and at $2 are never one experiment"
      (is (not= (agent-ids cheap) (agent-ids rich)))
      (is (not= (:experiment/content-id cheap) (:experiment/content-id rich))))
    (testing "the same budget is the same experiment"
      (is (= (:experiment/content-id rich) (:experiment/content-id (experiment files {:budget-dollars 2.0})))))
    (testing "a bundle's budget makes the candidate the one a caller's does"
      (is (= (agent-ids rich)
             (agent-ids (experiment (with-definition files assoc :budget-dollars 2.0) {})))))))
