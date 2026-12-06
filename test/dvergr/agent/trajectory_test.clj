(ns dvergr.agent.trajectory-test
  "The shape of an exported trajectory (`attempt_export`, `attempt_detail`),
   schema 1, in its two views (`trajectory/narrow-schema`,
   `trajectory/full-schema`), the export file (a CBOR sequence), and who may
   read which. A change here is a change of the schema: bump
   `trajectory/schema` and doc/evaluation-model.md with it. `narrow-problems`
   is also run on a real benchmark's export (`dvergr.catalog-daemon-test`)."
  (:require [boring.core :as boring]
            [clojure.edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.environment :as environment-def]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.trajectory :as trajectory]
            [datahike.api :as dh]
            [dvergr.agent.workflow :as workflow]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.mcp.server :as mcp-server]
            [dvergr.ops :as ops]
            [dvergr.room.registry :as rreg]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.paths]
            [dvergr.tools :as tools]
            [dvergr.web.api :as web-api]
            [malli.core :as m]
            [malli.error :as me]
            [org.replikativ.spindel.core :as spindel]))

;; ---------------------------------------------------------------------------
;; Schema 1: the malli schemas, as one trajectory's problems

(defn narrow-problems
  "What in narrow trajectory `t` is not `trajectory/narrow-schema`, humanized;
   nil when it is."
  [t]
  (some-> (m/explain trajectory/narrow-schema t) me/humanize))

(defn full-problems
  "What in full trajectory `t` is not `trajectory/full-schema`; nil when it is."
  [t]
  (some-> (m/explain trajectory/full-schema t) me/humanize))

(defn- problems [t]
  (if (= :full (:view t)) (full-problems t) (narrow-problems t)))

;; ---------------------------------------------------------------------------
;; A fixture with every value present, in the store's real shapes

(def ^:private run-id #uuid "5b8a3f0e-4c1d-4b6e-9a51-3f2d9c0e7a11")

(def ^:private haiku
  ;; one model's part of a spend, as `dvergr.agent.spend/of-budget` makes it
  {:microdollars 1200 :tokens {:input 900 :output 55 :cache-read 400} :priced? true})

(def ^:private subscription
  ;; a subscription model's part: nothing paid, worth its list price
  {:microdollars 0 :tokens {:input 200 :output 10} :priced? true :notional-microdollars 300})

(def ^:private public-metrics
  ;; every public metric, of its type, as the certification boundary writes them
  {:verifier-trust :room
   :inputs-id #uuid "7e0c2a9b-3f4d-4e5a-b6c7-d8e9f0a1b2c3"
   :context-id #uuid "3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f"
   :offered-tools ["write_file"]
   :experiment-content-id #uuid "11111111-2222-4333-8444-555555555555"
   :experiment-key #uuid "44444444-3333-4222-8111-000000000000"
   :public-checks [:all? :completed?]
   :experiment-candidate :workflow/claude-haiku-4-5-0
   :experiment-repetition 2
   :failure {:kind :model :cause "timed out after 60000 ms reading /home/someone/secret"}
   :timed-out? true
   :verification {:cells 12 :mismatched [[:a 1] [:b 2]]}
   :spend (assoc haiku :by-model {"claude-haiku-4-5" haiku})
   :judge-spend (assoc subscription :by-model {"claude-code-haiku" subscription})
   :effects {:log "a1b2" :count 3 :retained 1 :denials {:read-only 1 :handler-from-path 1} :once 0}})

(def ^:private attempt
  ;; a certified Attempt as the store keeps it: the full EnvironmentDef, a
  ;; receipt that names it by reference (`environment/environment-ref`),
  ;; stamped by the certification boundary
  {:attempt/id run-id
   :attempt/run-id run-id
   :attempt/agent {:agent/id :workflow/claude-haiku-4-5-0 :agent/tools #{:write-file}}
   :attempt/environment {:environment/id :room-workflow/competitors
                         :environment/version 1
                         :environment/task "Write the competitors to /out/list.md."
                         :environment/world {:isolation :ctx :settlement :discard
                                             :effects {:faults {:seed 7 :rate 0.1}}}
                         :environment/metadata {:bundle #uuid "0f6b7c3a-1d2e-4f5a-8b9c-0d1e2f3a4b5c"
                                                :case "c1"}
                         :environment/content-id #uuid "2d2a0cc2-c10c-55fa-9ec6-51632e72be2b"}
   :attempt/receipt
   {:attempt/environment {:environment/id :room-workflow/competitors
                          :environment/version 1
                          :environment/content-id #uuid "2d2a0cc2-c10c-55fa-9ec6-51632e72be2b"}
    :attempt/model "claude-haiku-4-5"
    :attempt/status :failed
    :attempt/reward 0.0
    :attempt/checks {:all? false :completed? false :saw-secret-txt? true}
    :attempt/started-at 1796213027672
    :attempt/elapsed-ms 39
    :attempt/provenance environment-def/provenance
    :attempt/metrics public-metrics}})

(def ^:private messages
  ;; the Run's chat as `chat-context/read-messages` pulls it
  [{:db/id 11 :message/id #uuid "6a6a6a6a-0000-4000-8000-000000000001"
    :message/role :assistant :message/content "" :message/turn-number 1
    :message/reasoning "I should write the list."
    :message/tokens 55 :message/created-at (java.util.Date. 1796213027700) :message/compacted? false
    :message/tool-uses [{:db/id 12 :tool-use/id "w1" :tool-use/name "write_file"
                         :tool-use/input {:db/id 13 :tool-input.raw/tool-name "write_file"
                                          :tool-input.raw/content "{:path \"/out/list.md\" :content \"Wato\"}"}}
                        ;; a provider returned a pathname in the name slot:
                        ;; persisted as it came, never offered to the Run
                        {:db/id 15 :tool-use/id "w2" :tool-use/name "/home/someone/secret.txt"}]}
   {:db/id 14 :message/id #uuid "6a6a6a6a-0000-4000-8000-000000000002"
    :message/role :tool-result :message/content "Wrote 4 bytes to out/list.md" :message/tool-use-id "w1"
    :message/turn-number 1 :message/created-at (java.util.Date. 1796213027705) :message/compacted? false}])

(def ^:private receipts
  [{:effect :fs/write :resource {:path "/out/list.md"} :decision :allow :by :world
    :idempotency :idempotent :digest "sha-digest-1" :ms 3}])

(defmacro ^:private with-store
  "`body` with the fixture's chat `msgs`, effect log and Run."
  [msgs & body]
  `(with-redefs [chat-context/read-messages (fn [_# _#] ~msgs)
                 grounds/effect-log (fn [_# _#] receipts)
                 run/run (fn [_# _#] {:run/id run-id :run/parent #uuid "99999999-8888-4777-8666-555555555555"
                                      :run/settlement-status :discarded})]
     ~@body))

(defn- export-lines
  "`a` as `attempt_export` writes it to a file in view `v`, read back: the
   header and the trajectory."
  [a msgs v]
  (with-store msgs
    (let [f (java.io.File/createTempFile "trajectory" ".cbor")
          opts {:view v :observed-at 1796213030000}]
      (try
        (is (= 1 (trajectory/write-export! f (trajectory/header [a] opts)
                                           (trajectory/trajectories {} [a] opts))))
        (trajectory/read-export f)
        (finally (.delete f))))))

(def ^:private sensitive
  "What only the full view may carry, from the fixture."
  ["Write the competitors" "/out/list.md" "Wato" "I should write" "Wrote 4 bytes" "/home/someone"
   "mismatched" "sha-digest-1" "2d2a0cc2-c10c-55fa-9ec6-51632e72be2b"
   ;; content ids that confirm a guess: the experiment's, the bundle's
   "11111111-2222-4333-8444-555555555555" "0f6b7c3a-1d2e-4f5a-8b9c-0d1e2f3a4b5c"
   ;; labels a verifier or handler derived from what it saw
   "saw-secret-txt" "handler-from-path"])

(deftest the-export-file-is-a-cbor-sequence-of-the-trajectories-as-they-are
  (doseq [v [nil :full]]
    (let [[header t & more] (export-lines attempt messages v)]
      (is (nil? more))
      (is (m/validate trajectory/header-schema header) (pr-str header))
      (is (nil? (problems t)) (pr-str (problems t)))
      (is (= (with-store messages
               (trajectory/trajectory {} attempt {:view v :observed-at 1796213030000}))
             t)
          "read back, the trajectory is the value: ids, keywords, instants, the task")))
  (testing "a plain CBOR sequence: boring's reader reads it item by item"
    (with-store messages
      (let [f (java.io.File/createTempFile "trajectory" ".cbor")]
        (try
          (with-redefs [trajectory/attempts (fn [_ _] [attempt attempt])]
            (is (= 2 (trajectory/export! {} f {:view :full}))))
          (let [items (with-open [in (clojure.java.io/input-stream f)]
                        (vec (boring/decode-seq-from in {:max-depth 64 :max-items 100000})))]
            (is (= [:header :trajectory :trajectory] (mapv :type items)))
            (is (= [run-id run-id] (:attempts (first items)))))
          (finally (.delete f)))))))

(deftest each-live-read-is-timed-by-itself
  (with-store messages
    (let [f (java.io.File/createTempFile "trajectory" ".cbor")]
      (try
        (with-redefs [trajectory/attempts (fn [_ _] [attempt attempt])
                      run/run (fn [_ _] (Thread/sleep 5) {:run/id run-id :run/settlement-status :discarded})]
          (is (= 2 (trajectory/export! {} f {:view :narrow}))))
        (let [[header a b] (trajectory/read-export f)
              selected (get-in header [:basis :observed-at])]
          (is (< selected (get-in a [:settlement :observed-at]) (get-in b [:settlement :observed-at]))
              "the header says when the Attempts were selected, each trajectory when its Run was read"))
        (finally (.delete f))))))

(deftest the-narrow-view-is-schema-1-and-carries-nothing-sensitive
  (let [[header t] (export-lines attempt messages nil)
        s (pr-str t)]
    (is (= {:type :header :schema 1 :view :narrow :basis {:observed-at 1796213030000} :attempts [run-id]}
           header))
    (is (nil? (narrow-problems t)))
    (is (= :narrow (:view t)))
    (doseq [x sensitive]
      (is (not (str/includes? s x)) x))
    (testing "values, every one present"
      (is (= {:id :room-workflow/competitors} (:environment t)))
      (is (= {:context-id #uuid "3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f"
              :inputs-id #uuid "7e0c2a9b-3f4d-4e5a-b6c7-d8e9f0a1b2c3"
              :drift nil}
             (:startup t))
          "a drift the Run did not record is unknown, not false")
      (is (= 2 (:repetition t)))
      (is (= 7 (:seed t)))
      (is (= #uuid "44444444-3333-4222-8111-000000000000" (:experiment t)) "the opaque id")
      (is (= #uuid "99999999-8888-4777-8666-555555555555" (:parent-run t)))
      (is (= {:type :model} (:failure t)) "the failure's type, never its text")
      (is (true? (:verdict? t)) "a stamped failure of the candidate's own: a verdict")
      (is (true? (:timed-out? t)))
      (is (= {:status :discarded :observed-at 1796213030000} (:settlement t)))
      (is (= 0.0 (:reward t)))
      (is (= [{:name :all? :pass false} {:name :completed? :pass false}] (:checks t))
          "the checks the verifier declares public, no other")
      (is (= {:count 3 :denials {:read-only 1 :other 1} :once 0} (:effects t))
          "dvergr's handler ids by name, any other one as other"))
    (testing "spends: fixed keys, a closed token set, per-model parts, notional always, a basis"
      (is (= 1200 (get-in t [:spend :notional-microdollars])) "no list price: the cost")
      (is (contains? (get-in t [:spend :tokens]) :reasoning))
      (is (nil? (get-in t [:spend :tokens :reasoning])) "not reported is nil, not 0")
      (is (= ["claude-code-haiku"] (keys (get-in t [:judge-spend :by-model]))))
      (is (= 300 (get-in t [:judge-spend :by-model "claude-code-haiku" :notional-microdollars])))
      (is (= :receipt (get-in t [:spend :basis]))))
    (testing "messages: skeletons"
      (is (= [{:id #uuid "6a6a6a6a-0000-4000-8000-000000000001" :seq 0 :role :assistant :chars 0
               :tool-calls ["write_file" nil] :compacted? false :compacted-message-ids nil}
              {:id #uuid "6a6a6a6a-0000-4000-8000-000000000002" :seq 1 :role :tool-result :chars 28
               :tool-calls [] :compacted? false :compacted-message-ids nil}]
             (:messages t))))))

(deftest the-full-view-adds-what-the-narrow-one-omits
  (let [[header t] (export-lines attempt messages :full)
        s (pr-str t)]
    (is (= :full (:view header)))
    (is (nil? (full-problems t)))
    (doseq [x sensitive]
      (is (str/includes? s x) x))
    (is (= (dissoc (first (export-lines attempt messages nil)) :view)
           (dissoc header :view)))
    (is (= "Write the competitors to /out/list.md." (get-in t [:environment :task]))
        "the task is the definition's: the receipt names the environment only")
    (is (= :model (get-in t [:failure :type])))
    (is (= "unclassified" (get-in t [:failure :cause]))
        "a raw cause, as the receipt boundary retains it now")
    (let [[_ typed] (export-lines (assoc-in attempt [:attempt/receipt :attempt/metrics :failure]
                                            {:kind :infrastructure :cause "rate-limited" :status 429})
                                  messages :full)]
      (is (= {:type :infrastructure :cause "rate-limited"} (:failure typed))))
    (is (= {:cells 12 :mismatched [[:a 1] [:b 2]]} (:verification t)) "the value itself")
    (is (= #uuid "11111111-2222-4333-8444-555555555555" (:experiment-content-id t)))
    (is (= #uuid "0f6b7c3a-1d2e-4f5a-8b9c-0d1e2f3a4b5c" (:bundle t)))
    (is (= [:all? :completed? :saw-secret-txt?] (mapv :name (:checks t))) "every check")
    (is (= {:read-only 1 :handler-from-path 1} (get-in t [:effects :denials])))
    (let [[call result] (:messages t)]
      (is (= [{:id "w1" :name "write_file" :argument nil :exact? false :basis :stored
               :text "{:path \"/out/list.md\" :content \"Wato\"}"}
              {:id "w2" :name "/home/someone/secret.txt" :argument {} :exact? false :basis :stored}]
             (:tool-uses call))
          "the names as the model made them; stored text as it is, never parsed")
      (is (= "I should write the list." (:reasoning call)))
      (is (= 55 (:output-tokens call)))
      (is (= "w1" (:tool-use-id result))))
    (is (= {:effect :fs/write :decision :allow :by :world :idempotency :idempotent :resource {:path "/out/list.md"}}
           (select-keys (first (get-in t [:effects :receipts])) [:effect :decision :by :idempotency :resource])))
    (testing "the narrow keys, each with the narrow value where the narrow view has one"
      (let [narrow (second (export-lines attempt messages nil))]
        (doseq [k (disj (set (keys narrow)) :view :environment :failure :effects :messages :checks)]
          (is (= (get narrow k) (get t k)) k))))))

(deftest absent-values-are-nil-not-missing
  ;; stamped, with every public metric absent: each is unknown (nil), the
  ;; narrow checks none
  (let [bare (-> attempt
                 (update :attempt/environment dissoc :environment/metadata :environment/world)
                 (assoc-in [:attempt/receipt :attempt/metrics] {}))]
    (doseq [v [nil :full]]
      (let [t (with-redefs [chat-context/read-messages (fn [_ _] [])
                            grounds/effect-log (fn [_ _] (throw (ex-info "no log to read" {})))
                            run/run (fn [_ _] nil)]
                (trajectory/trajectory {} bare {:view v}))]
        (is (nil? (problems t)) (str v))
        (doseq [k (cond-> [:experiment :repetition :parent-run :seed :failure :judge-spend :spend :effects
                           :verifier-trust :timed-out?]
                    v (conj :bundle :experiment-content-id :verification))]
          (is (contains? t k) k)
          (is (nil? (get t k)) k))
        (is (= {:context-id nil :inputs-id nil :drift nil} (:startup t)))
        (is (nil? (get-in t [:settlement :status])))
        (is (false? (:verdict? t)) "stamped, failed without the candidate's own failure: no verdict")
        (is (= (if v [:all? :completed? :saw-secret-txt?] []) (mapv :name (:checks t)))
            "no public checks declared: narrow shows none")
        (is (= [] (:messages t)))))))

(deftest the-seed-is-an-integer-or-nil
  ;; the integers an evaluation admits (`environment/public-seed?`), whatever
  ;; a historical receipt's definition holds
  (doseq [[seed expected] [[7 7] [-3 -3] [{:path "/home/someone/faults.edn"} nil] ["/home/someone" nil]
                           [9007199254740991 9007199254740991] [(inc 9007199254740991) nil] [1.5 nil]]]
    (let [a (assoc-in attempt [:attempt/environment :environment/world :effects :faults :seed] seed)
          [_ narrow-line] (export-lines a [] nil)
          [_ full-line] (export-lines a [] :full)]
      (is (= expected (:seed narrow-line)) (pr-str seed))
      (is (not (str/includes? (pr-str narrow-line) "/home/someone")))
      (is (nil? (full-problems full-line)) (pr-str seed)))))

(deftest the-reward-is-certified-as-a-double
  (let [definition (environment-def/make-environment
                    {:id :trajectory-test/reward :task "t"
                     :verifier {:id :trajectory-test/exact :version 1 :basis "trajectory-test:v1"}})
        receipt #(environment-def/make-attempt-receipt
                  definition
                  {:run-id run-id :provider :echo :model "echo" :status :completed
                   :started-at 0 :elapsed-ms 0 :metrics {} :checks {} :reward %})]
    (doseq [[r expected] [[1/2 0.5] [0.5M 0.5] [1N 1.0] [1 1.0] [0.25 0.25]]]
      (let [got (:attempt/reward (receipt r))]
        (is (instance? Double got) (pr-str r))
        (is (= expected got) (pr-str r))))
    (doseq [r [##Inf ##NaN (bigint (apply str "1" (repeat 400 "0"))) "1" nil]]
      (is (thrown? clojure.lang.ExceptionInfo (receipt r)) (pr-str (type r))))
    (testing "a legacy receipt's reward is a double in a trajectory too"
      (let [[_ t] (export-lines (assoc-in attempt [:attempt/receipt :attempt/reward] 1) [] nil)]
        (is (= 1.0 (:reward t)))
        (is (nil? (narrow-problems t)))))))

(deftest an-unknown-view-is-refused
  (is (= :narrow (trajectory/view nil)))
  (is (= :full (trajectory/view "full")))
  (is (thrown? clojure.lang.ExceptionInfo (trajectory/view "review"))))

(deftest a-compacted-run-says-what-its-model-saw
  ;; A Run's chat compacted as `compaction/compact!` compacts it: the
  ;; messages it covered are marked, the summary lists them. Both views
  ;; keep every message and say which is which.
  (let [room (d/make-room {:id :trajectory-compaction :ctx (rctx/world) :store (memory/make)})
        conn (run-traces/ensure-connection! room)
        chat (chat-context/create-chat-context {:chat-id (program/run-chat-id run-id) :db-conn conn
                                                :execution-context (:ctx room) :with-sci? false})]
    (try
      (doseq [m [{:role :system :content "You are a model inside the Dvergr harness."}
                 {:role :user :content "Write the competitors." :turn-number 1}
                 {:role :assistant :content "" :turn-number 1
                  :tool-uses [{:tool-use/id "w1" :tool-use/name "write_file"
                               :tool-use/input {:path "/out/list.md" :content "Wato"}}]}
                 {:role :tool-result :content "ok" :tool-use-id "w1" :turn-number 1}
                 {:role :user :content "Add Dust." :turn-number 2}
                 {:role :assistant :content "Added." :turn-number 2}
                 {:role :user :content "Done?" :turn-number 3}
                 {:role :assistant :content "Done." :turn-number 3}]]
        (chat-context/add-message! chat m))
      (with-redefs [compaction/compaction-needed-tokens (fn [& _] 1)]
        (is (pos? (:compacted-count (compaction/compact! chat :summarizer (fn [_ _] "wrote Wato"))))))
      (doseq [v [nil :full]]
        (let [t (with-redefs [grounds/effect-log (fn [_ _] nil)
                              run/run (fn [_ _] nil)]
                  (trajectory/trajectory room attempt {:view v}))
              ms (:messages t)
              summary (last ms)
              covered (set (:compacted-message-ids summary))]
          (is (nil? (problems t)))
          (is (= 9 (count ms)) "every message, the compacted ones and the summary")
          (is (= (range 9) (map :seq ms)))
          (is (= :system (:role summary)))
          (is (true? (:compacted? summary)))
          (is (seq covered))
          (is (= covered (set (keep #(when (and (:compacted? %) (nil? (:compacted-message-ids %))) (:id %)) ms)))
              "the summary lists exactly the messages marked compacted")
          (is (= #{:assistant :tool-result}
                 (set (keep #(when (covered (:id %)) (:role %)) ms)))
              "the tool call and its result were replaced by the summary")
          (when-not v
            (is (not (str/includes? (pr-str t) "wrote Wato")) "no summary text"))))
      (finally
        (d/close-room! room)))))

;; ---------------------------------------------------------------------------
;; Who reads which view, through the ops every binding calls

(def ^:private exact-evaluator
  (evaluation/make-evaluator
   {:id :trajectory-test/exact :version 1 :basis "trajectory-test:v1"
    ;; the stable check id a room reader may see
    :public-checks #{:exact?}
    :observe (fn [{:keys [default]}] default)
    :verify (fn [definition evidence]
              (let [ok? (= (:environment/task definition) (:result evidence))]
                {:checks {:exact? ok?
                          ;; a label the verifier derived from what it saw
                          (keyword (str "saw-" (:environment/task definition))) true}
                 ;; an integer: certified as a double
                 :reward (if ok? 1 0)
                 :metrics {:measured "VERIFIER-SECRET"}}))}))

(def ^:private nested-tool
  ;; a tool whose input nests typed objects, stored as entities
  {:name "trajectory_nested_probe"
   :description "A test tool with nested object parameters."
   :parameters {:type "object"
                :properties {:file_path {:type "string"}
                             :outer_opts {:type "object"
                                          :properties {:inner_name {:type "string"}
                                                       :rows {:type "array"
                                                              :items {:type "object"
                                                                      :properties {:row_id {:type "integer"}}}}}}}}
   :effect :reads
   :execute (fn [_ _] {:type :success :content "ok"})})

(def ^:private reader {:principal/id "party/reader" :principal/kind :human})

(defn- reader-only
  "An authorizer that lets anyone read, nobody more."
  [_ request]
  (= :read (:action request)))

(defn- room-admin
  "An authorizer that lets anyone do anything in a room, nothing global."
  [_ request]
  (not= [:global] (:resource request)))

(defn- op-status
  "The HTTP status of op `op`'s failure for `args`, or :ok."
  [dmn op args]
  (try (ops/invoke dmn reader op args) :ok
       (catch clojure.lang.ExceptionInfo e (ops/error-status e))))

(deftest a-room-reader-gets-the-narrow-view-an-admin-the-full-one
  (let [team (-> (roster/make-roster {:id :trajectory-test/team})
                 (roster/make-agent {:id :alpha :program {:kind :echo}
                                     :tools #{:clojure-edit :trajectory-nested-probe}}))
        definition (experiment/make-experiment
                    {:id :trajectory-test/exp
                     :dataset (experiment/make-dataset
                               {:id :trajectory-test/tasks
                                :environments [(environment-def/make-environment
                                                {:id :trajectory-test/t1 :task "TASK-SECRET"
                                                 :verifier {:id :trajectory-test/exact :version 1
                                                            :basis "trajectory-test:v1"}
                                                 :limits {:timeout-ms 2000 :cancel-timeout-ms 1000}
                                                 :world {:isolation :ctx :settlement :discard}})]})
                     :candidates [(roster/agent team :alpha)]})
        room (d/make-room {:id :trajectory-access :ctx (rctx/world) :store (memory/make)})
        daemon (fn [authorize] {:execution-ctx (:ctx room) :config {:auth {:authorize authorize}}})
        host-path "/home/someone/workspace/src/core.clj"]
    (let [previous (get @tools/registry (:name nested-tool))]
      (tools/register! nested-tool)
      (try
        (spindel/with-world (:ctx room)
          (rreg/register! room)
          (spindel/value (experiment/run room team definition {(:ref exact-evaluator) exact-evaluator}))
          (let [[a] (episode/attempts room {:limit 1})
                run-id (:attempt/run-id a)
                conn (run-traces/ensure-connection! room)
                chat (chat-context/create-chat-context
                      {:chat-id (program/run-chat-id run-id) :db-conn conn
                       :execution-context (:ctx room) :with-sci? false})
                args {:room "trajectory-access" :id (str (:attempt/id a))}
                secrets ["TASK-SECRET" "SYSTEM-SECRET" "REASONING-SECRET" "INPUT-SECRET" "RESULT-SECRET"
                         "VERIFIER-SECRET" "/home/someone" (str (:experiment/content-id definition))]]
          ;; the Run's chat, as an LLM candidate leaves it
            (doseq [m [{:role :system :content "SYSTEM-SECRET"}
                       {:role :user :content "TASK-SECRET" :turn-number 1}
                       {:role :assistant :content "" :reasoning "REASONING-SECRET" :turn-number 1
                        :tool-uses [{:tool-use/id "e1" :tool-use/name "clojure_edit"
                                     :tool-use/input {:file_path host-path :new_source "INPUT-SECRET"}}
                                    {:tool-use/id "e2" :tool-use/name "trajectory_nested_probe"
                                     :tool-use/input {:file_path "INPUT-SECRET-2"
                                                      :outer_opts {:inner_name "n"
                                                                   :rows [{:row_id 1} {:row_id 2}]}}}
                                  ;; a pathname a provider returned in the name slot
                                    {:tool-use/id "e3" :tool-use/name "/home/someone/workspace/leak"}]}
                       {:role :tool-result :content (str "RESULT-SECRET in " host-path) :tool-use-id "e1"
                        :turn-number 1}]]
              (chat-context/add-message! chat m))
          ;; the call record of e1, as the agent's tool loop writes it: the
          ;; input the tool got, which the typed store narrowed
            (dh/transact conn [{:tool-call/id (random-uuid) :tool-call/name "clojure_edit"
                                :tool-call/input (pr-str {:file_path host-path :new_source "INPUT-SECRET"
                                                          :dry_run true})
                                :tool-call/tool-use-id "e1" :tool-call/run-id run-id
                                :tool-call/status :completed :tool-call/started-at (java.util.Date.)}])
            (testing "a reader at :read gets the narrow view of both ops"
              (let [dmn (daemon reader-only)
                    [t] (ops/invoke dmn reader :attempt/export {:room "trajectory-access"})
                    detail (ops/invoke dmn reader :attempt/detail args)]
                (is (m/validate (ops/result-schema :attempt/export) [t]))
                (is (m/validate (ops/result-schema :attempt/detail) detail))
                (doseq [line [t detail]
                        :let [s (pr-str line)]]
                  (is (= :narrow (:view line)))
                  (is (nil? (narrow-problems line)))
                  (is (= [:system :user :assistant :tool-result] (mapv :role (:messages line))))
                  (is (= [nil nil nil] (get-in line [:messages 2 :tool-calls]))
                      "an echo Run offered a model no tool: none is named, whatever its AgentDef declares")
                  (is (= [{:name :exact? :pass true}] (:checks line))
                      "the check the verifier declares public, not the one it derived")
                  (is (= 1.0 (:reward line)))
                  (is (uuid? (:experiment line)) "an opaque id, not the content id")
                  (is (not= (:experiment/content-id definition) (:experiment line)))
                  (doseq [x secrets]
                    (is (not (str/includes? s x)) x)))
                (is (= (mapv #(update % :settlement dissoc :observed-at)
                             (ops/invoke dmn reader :attempt/export {:room "trajectory-access" :view "narrow"}))
                       (mapv #(update % :settlement dissoc :observed-at)
                             (ops/invoke dmn reader :attempt/export {:room "trajectory-access" :view :narrow}))
                       (mapv #(update % :settlement dissoc :observed-at)
                             (ops/invoke dmn reader :attempt/export {:room "trajectory-access"})))
                    "narrow is the default, as a string or a keyword")
                (doseq [[op extra] [[:attempt/export {:room "trajectory-access" :view "full"}]
                                    [:attempt/export {:room "trajectory-access" :view :full}]
                                    [:attempt/detail (assoc args :view "full")]]]
                  (is (= 403 (op-status dmn op extra)) (str op " " extra)))))
            (testing "room :admin gets the full view"
              (let [dmn (daemon (constantly true))
                    exported (ops/invoke dmn reader :attempt/export {:room "trajectory-access" :view "full"})
                    [line] exported
                    detail (ops/invoke dmn reader :attempt/detail (assoc args :view :full))
                    [e1 e2 e3] (get-in line [:messages 2 :tool-uses])]
                (is (m/validate (ops/result-schema :attempt/export) exported))
                (is (m/validate (ops/result-schema :attempt/detail) detail))
                (is (not (m/validate (ops/result-schema :attempt/detail) {:view "full"}))
                    "the full detail's schema is its shape, not any map naming the view")
                (let [missing (ops/invoke dmn reader :attempt/export {:room "trajectory-no-such-room"})]
                  (is (nil? missing))
                  (is (m/validate (ops/result-schema :attempt/export) missing)
                      "a room that does not resolve: nil, inside the declared result"))
                (is (nil? (full-problems line)))
                (doseq [x secrets]
                  (is (str/includes? (pr-str line) x) x))
                (testing "tool arguments: a record from before arguments were kept is its text"
                  (is (= {:basis :call :exact? false :argument nil}
                         (select-keys e1 [:basis :exact? :argument])))
                  (is (= (pr-str {:file_path host-path :new_source "INPUT-SECRET" :dry_run true}) (:text e1))
                      "the call record keeps what the typed store dropped, as it wrote it")
                  (is (= :schema (:basis e2)))
                  (let [in (:argument e2)]
                    (is (= {:file_path "INPUT-SECRET-2" :inner_name "n"}
                           (assoc (dissoc in :outer_opts) :inner_name (get-in in [:outer_opts :inner_name]))))
                    (is (= #{{:row_id 1} {:row_id 2}} (set (get-in in [:outer_opts :rows])))
                        "nested typed objects under their declared names"))
                  (is (= {:id "e3" :name "/home/someone/workspace/leak" :argument {} :exact? false :basis :stored} e3)))
                (is (= (:experiment/content-id definition) (:experiment-content-id line)))
                (is (= [:exact? :saw-TASK-SECRET] (mapv :name (:checks line))))
                (is (= "full" (:view detail)))
                (is (= "TASK-SECRET" (get-in detail [:environment :task])))
                (is (contains? detail :evidence) "the Attempt's evidence")))
            (testing "arguments are checked once, before authorization, for every binding"
              (doseq [authorize [reader-only (constantly true)]
                      :let [dmn (daemon authorize)]]
                (doseq [[op extra] [[:attempt/detail (assoc args :view "anything-else")]
                                    [:attempt/export {:room "trajectory-access" :view "review"}]
                                    [:attempt/export {:room "trajectory-access" :view 5}]
                                    [:attempt/export {:room "trajectory-access" :limit 0}]
                                    [:attempt/export {:room "trajectory-access" :limit 1001}]
                                    [:attempt/export {:room "trajectory-access" :limit "5"}]
                                    [:attempt/export {:room "trajectory-access" :file "../escape.cbor"}]
                                    [:attempt/export {:room "trajectory-access" :file "t.jsonl"}]
                                    [:attempt/export {:room "trajectory-access" :file "t.json"}]]]
                  (is (= 400 (op-status dmn op extra)) (str op " " extra))))
              (is (= :ok (op-status (daemon reader-only) :attempt/export {:room "trajectory-access" :limit 1000}))))
            (testing "a file export needs global :admin too, in either view"
              (let [dir (java.io.File/createTempFile "trajectory-exports" "")]
                (.delete dir)
                (try
                  (with-redefs [dvergr.substrate.paths/path (fn [& segs] (str (apply clojure.java.io/file dir segs)))]
                    (doseq [[authorize view expected] [[reader-only nil 403] [reader-only "full" 403]
                                                       [room-admin nil 403] [room-admin "full" 403]
                                                       [(constantly true) nil :ok] [(constantly true) "full" :ok]]]
                      (is (= expected (op-status (daemon authorize) :attempt/export
                                                 (cond-> {:room "trajectory-access" :file "t.cbor"} view (assoc :view view))))
                          (str view))))
                  (is (= ["t.cbor"] (vec (.list (clojure.java.io/file dir "exports")))) "no temporary file left")
                  (let [[header t] (trajectory/read-export (clojure.java.io/file dir "exports" "t.cbor"))]
                    (is (= :full (:view header)))
                    (is (nil? (full-problems t))))
                  (finally (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))
            (testing "the action the authorizer sees is the existing vocabulary"
              (is (= :read (:action (ops/authz-request (daemon nil) :attempt/detail args))))
              (is (= :admin (:action (ops/authz-request (daemon nil) :attempt/detail (assoc args :view "full")))))
              (is (= :admin (:action (ops/authz-request (daemon nil) :attempt/export
                                                        {:room "trajectory-access" :view "full"})))))
            (testing "another run of the experiment in the room keeps its opaque id"
              (spindel/value (experiment/run room team definition {(:ref exact-evaluator) exact-evaluator}))
              (let [keys (map #(get-in % [:attempt/receipt :attempt/metrics :experiment-key])
                              (episode/attempts room {}))]
                (is (= 2 (count keys)))
                (is (uuid? (first keys)))
                (is (apply = keys))))))
        (finally
          (if previous
            (swap! tools/registry assoc (:name nested-tool) previous)
            (swap! tools/registry dissoc (:name nested-tool)))
          (d/close-room! room))))))

(deftest public-labels-have-a-declared-domain
  (testing "a public check id is a stable id the evaluator declares"
    (doseq [bad [#{"exact?"} #{(keyword "saw /home/someone/x")} #{(keyword (apply str (repeat 70 "a")))} :exact?]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (evaluation/make-evaluator {:id :trajectory-test/bad :public-checks bad
                                               :observe identity :verify (fn [_ _] nil)}))
          (pr-str bad)))
    (is (some? (evaluation/make-evaluator {:id :trajectory-test/ok :public-checks #{:exact? :io/read-ok}
                                           :observe identity :verify (fn [_ _] nil)}))))
  (testing "a fault seed is an integer a JSON reader reads exactly"
    (let [team (-> (roster/make-roster {:id :trajectory-test/seed-team})
                   (roster/make-agent {:id :alpha :program {:kind :echo}}))
          room (d/make-room {:id :trajectory-seed :ctx (rctx/world) :store (memory/make)})
          env #(environment-def/make-environment
                {:id :trajectory-test/seeded :task "t"
                 :verifier {:id :trajectory-test/exact :version 1 :basis "trajectory-test:v1"}
                 :world {:isolation :ctx :settlement :discard :effects {:faults {:seed % :rate 0.1}}}})]
      (try
        (spindel/with-world (:ctx room)
          (is (nil? (evaluation/validate-evaluation room team :alpha (env 7) exact-evaluator)))
          (doseq [bad ["/home/someone/faults" {:path "x"} 1.5 (inc 9007199254740991) false nil]]
            (is (= ::evaluation/unsupported-world-effects
                   (try (evaluation/validate-evaluation room team :alpha (env bad) exact-evaluator) nil
                        (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
                (pr-str bad))))
        (finally (d/close-room! room))))))

(deftest a-failed-read-names-no-host-path-on-any-binding
  ;; a store whose read fails with a message naming a host path: the op's
  ;; error names its class only, over ops/invoke, HTTP and MCP alike
  (let [room (d/make-room {:id :trajectory-fault :ctx (rctx/world) :store (memory/make)})
        dmn {:execution-ctx (:ctx room) :config {:auth {:authorize (constantly true)}}}
        args {:room "trajectory-fault"}
        leak "/home/someone/store/attempts.db"]
    (try
      (spindel/with-world (:ctx room)
        (rreg/register! room)
        (with-redefs [episode/attempts (fn [& _] (throw (ex-info (str "cannot read " leak) {:path leak})))]
          (let [e (try (ops/invoke dmn reader :attempt/export args) nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (= 500 (ops/error-status e)))
            (is (= "Trajectory read failed" (ex-message e)))
            (is (not (str/includes? (pr-str (ex-data e)) leak))))
          (let [http ((#'web-api/op-handler :attempt/export)
                      {:dvergr/daemon dmn :dvergr/principal reader :parameters {:body args}})]
            (is (= 500 (:status http)))
            (is (not (str/includes? (pr-str http) leak))))
          (with-redefs [mcp-server/current-daemon (constantly dmn)]
            (let [tool (#'mcp-server/op->tool :attempt/export (ops/specification :attempt/export))
                  result ((:handler tool) {:principal reader} (update-keys args name))]
              (is (:isError result))
              (is (not (str/includes? (pr-str result) leak)))))))
      (finally (d/close-room! room)))))

(deftest a-failed-export-leaves-the-complete-one-in-place
  (let [dir (java.io.File/createTempFile "trajectory-publish" "")
        _ (.delete dir)
        f (clojure.java.io/file dir "t.cbor")
        export! (fn [a]
                  (with-redefs [chat-context/read-messages (fn [_ _] messages)
                                grounds/effect-log (fn [_ _] receipts)
                                run/run (fn [_ _] nil)]
                    (trajectory/write-export! f (trajectory/header [a] {:view :full :observed-at 1})
                                              (trajectory/trajectories {} [a] {:view :full :observed-at 1}))))]
    (try
      (is (= 1 (export! attempt)))
      (let [complete (vec (java.nio.file.Files/readAllBytes (.toPath f)))
            ;; a verifier measurement boring has no encoding for
            bad (assoc-in attempt [:attempt/receipt :attempt/metrics :verification] {:handle (Object.)})
            e (try (export! bad) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= ::trajectory/export-failed (:type (ex-data e))))
        (is (= "unencodable" (:reason (ex-data e))))
        (is (not (str/includes? (ex-message e) (str dir))) "names no path")
        (is (= complete (vec (java.nio.file.Files/readAllBytes (.toPath f)))) "the earlier export is as it was")
        (is (= ["t.cbor"] (vec (.list dir))) "no temporary file left"))
      (finally (doseq [x (reverse (file-seq dir))] (.delete ^java.io.File x))))))

(deftest messages-keep-their-durable-order
  ;; sixteen messages in one millisecond, after four written before
  ;; `:message/seq` (legacy rows, ordered by time then entity id)
  (let [room (d/make-room {:id :trajectory-order :ctx (rctx/world) :store (memory/make)})
        conn (run-traces/ensure-connection! room)
        chat-id (random-uuid)
        chat (chat-context/create-chat-context {:chat-id chat-id :db-conn conn
                                                :execution-context (:ctx room) :with-sci? false})
        same-ms (java.util.Date. 1796213027700)]
    (try
      (doseq [[content ms] [["legacy-b" 5] ["legacy-a" 1] ["legacy-c" 7] ["legacy-d" 7]]]
        (dh/transact conn [{:message/id (random-uuid) :message/chat [:chat/id chat-id] :message/role :user
                            :message/content content :message/created-at (java.util.Date. (long ms))
                            :message/compacted? false}]))
      (let [create @#'dvergr.chat.schema/create-message-entity*]
        (with-redefs [dvergr.chat.schema/create-message-entity*
                      (fn [registry opts] (assoc (create registry opts) :message/created-at same-ms))]
          (doseq [i (range 16)]
            (chat-context/add-message! chat {:role :user :content (str "m" i)}))))
      (let [ms (chat-context/load-messages conn chat-id)]
        (is (= (into ["legacy-a" "legacy-b" "legacy-c" "legacy-d"] (map #(str "m" %)) (range 16))
               (mapv :message/content ms))
            "legacy rows first, by time then entity id; then by seq")
        (is (= (range 1 17) (keep :message/seq ms))))
      (finally (d/close-room! room)))))

(deftest a-workflow-task-s-digest-id-is-not-named-narrow
  ;; a workflow task given without an environment id gets one that is a
  ;; digest of the task: narrow names its kind, full the id
  (let [id (workflow/task-environment-id "TASK-SECRET")
        a (-> attempt
              (assoc-in [:attempt/environment :environment/id] id)
              (assoc-in [:attempt/receipt :attempt/environment :environment/id] id))
        [_ narrow] (export-lines a [] nil)
        [_ full] (export-lines a [] :full)]
    (is (workflow/task-environment-id? id))
    (is (not (workflow/task-environment-id? :room-workflow/competitors)))
    (is (= {:id :workflow/task} (:environment narrow)))
    (is (not (str/includes? (pr-str narrow) (name id))))
    (is (= id (get-in full [:environment :id]))))
  (testing "nor can a reader filter by such an id"
    (let [dmn {:execution-ctx nil :config {:auth {:authorize (constantly true)}}}
          status (fn [env]
                   (some-> (try (ops/invoke dmn reader :attempt/export {:room "r" :environment env}) nil
                                (catch clojure.lang.ExceptionInfo e e))
                           ops/error-status))]
      (is (= 400 (status "workflow/task-0123abcd")))
      (is (= 400 (status :workflow/task-0123abcd)))
      (testing "in any representation an in-process caller may pass"
        (is (= 400 (status 'workflow/task-0123abcd)) "a symbol is not an environment")
        (is (= 400 (status 42)))))))

(defn- full-tool-uses
  "The full trajectory's tool uses of `attempt` in `room`, per message."
  [room]
  (with-redefs [grounds/effect-log (fn [_ _] nil) run/run (fn [_ _] nil)]
    (let [t (trajectory/trajectory room attempt {:view :full})]
      (is (nil? (full-problems t)))
      (mapv :tool-uses (:messages t)))))

(deftest an-ambiguous-call-record-is-not-taken-for-exact
  ;; two messages of one Run reuse a tool-use id and name; only the second
  ;; has a call record, from before records named their message: neither
  ;; takes it. A record that names its message joins exactly.
  (let [room (d/make-room {:id :trajectory-join :ctx (rctx/world) :store (memory/make)})
        conn (run-traces/ensure-connection! room)
        chat (chat-context/create-chat-context {:chat-id (program/run-chat-id run-id) :db-conn conn
                                                :execution-context (:ctx room) :with-sci? false})
        use {:tool-use/id "dup" :tool-use/name "read_file" :tool-use/input {:path "first.txt"}}
        record (fn [extra input]
                 (dh/transact conn [(merge {:tool-call/id (random-uuid) :tool-call/name "read_file"
                                            :tool-call/input (pr-str input) :tool-call/tool-use-id "dup"
                                            :tool-call/run-id run-id :tool-call/status :completed
                                            :tool-call/started-at (java.util.Date.)}
                                           extra)]))]
    (try
      (let [m1 (chat-context/add-message! chat {:role :assistant :content "" :tool-uses [use]})
            m2 (chat-context/add-message! chat {:role :assistant :content ""
                                                :tool-uses [(assoc-in use [:tool-use/input :path] "second.txt")]})
            inputs #(mapv first (full-tool-uses room))]
        (record {} {:path "second.txt" :legacy true})
        (is (= [:schema :schema] (mapv :basis (inputs))) "ambiguous: no exact claim")
        (#'chat-agent/record-tool-call-start! conn {:name "read_file" :input {:path "second.txt" :exact true}
                                                    :tool-use-id "dup" :run-id run-id :started-at 0
                                                    :message-id (:message/id m2) :position 0})
        (let [[i1 i2] (inputs)]
          (is (= :schema (:basis i1)))
          (is (= [:call {:path "second.txt" :exact true} true] ((juxt :basis :argument :exact?) i2)))
          (is (not= (:message/id m1) (:message/id m2)))))
      (finally (d/close-room! room)))))

(deftest one-message-repeating-a-tool-use-id-joins-each-use-to-its-own-record
  ;; a provider repeats a tool-use id within one message; only the second
  ;; use's call record was written (the first record's write failed)
  (let [room (d/make-room {:id :trajectory-same-message :ctx (rctx/world) :store (memory/make)})
        conn (run-traces/ensure-connection! room)
        chat (chat-context/create-chat-context {:chat-id (program/run-chat-id run-id) :db-conn conn
                                                :execution-context (:ctx room) :with-sci? false})
        use {:tool-use/id "dup" :tool-use/name "read_file" :tool-use/input {:path "first.txt"}}]
    (try
      (let [m (chat-context/add-message! chat {:role :assistant :content ""
                                               :tool-uses [use (assoc-in use [:tool-use/input :path] "second.txt")]})]
        (#'chat-agent/record-tool-call-start! conn {:name "read_file" :input {:path "second.txt"} :tool-use-id "dup"
                                                    :run-id run-id :started-at 0
                                                    :message-id (:message/id m) :position 1})
        (let [[[u1 u2]] (full-tool-uses room)]
          (is (not= :call (:basis u1)) "the first use has no record: no exact claim")
          (is (false? (:exact? u1)))
          (is (= "first.txt" (get-in u1 [:argument :path])))
          (is (= [:call {:path "second.txt"} true] ((juxt :basis :argument :exact?) u2)))))
      (finally (d/close-room! room)))))

(deftest a-message-from-before-tool-use-positions-claims-no-ambiguous-record
  (let [room (d/make-room {:id :trajectory-old-positions :ctx (rctx/world) :store (memory/make)})
        conn (run-traces/ensure-connection! room)
        chat-id (program/run-chat-id run-id)
        _ (chat-context/create-chat-context {:chat-id chat-id :db-conn conn :execution-context (:ctx room)
                                             :with-sci? false})
        use {:tool-use/id "dup" :tool-use/name "read_file" :tool-use/input {:path "first.txt"}}
        entity (chat-schema/create-message-entity!
                conn {:chat-id chat-id :role :assistant :content ""
                      :tool-uses [use (assoc-in use [:tool-use/input :path] "second.txt")]})]
    (try
      ;; written as before tool uses kept their place: no seq, no positions
      (dh/transact conn [entity])
      (#'chat-agent/record-tool-call-start! conn {:name "read_file" :input {:path "second.txt"} :tool-use-id "dup"
                                                  :run-id run-id :started-at 0
                                                  :message-id (:message/id entity) :position 1})
      (is (= [[[:schema false] [:schema false]]] (mapv #(mapv (juxt :basis :exact?) %) (full-tool-uses room)))
          "two uses of one id, no persisted occurrence: neither is exact")
      (finally (d/close-room! room)))))

(deftest a-recorded-input-is-printed-whole-whatever-the-printer-bindings
  (let [room (d/make-room {:id :trajectory-print-length :ctx (rctx/world) :store (memory/make)})
        conn (run-traces/ensure-connection! room)
        chat (chat-context/create-chat-context {:chat-id (program/run-chat-id run-id) :db-conn conn
                                                :execution-context (:ctx room) :with-sci? false})
        input {:path "a.txt" :lines [[1 2 3 4 5] [6 7 8 9 10]]}]
    (try
      (binding [*print-length* 2 *print-level* 3]
        (let [m (chat-context/add-message! chat {:role :assistant :content ""
                                                 :tool-uses [{:tool-use/id "t1" :tool-use/name "no_such_tool"
                                                              :tool-use/input input}]})]
          (#'chat-agent/record-tool-call-start! conn {:name "no_such_tool" :input input :tool-use-id "t1"
                                                      :run-id run-id :started-at 0
                                                      :message-id (:message/id m) :position 0})))
      (let [[[u]] (full-tool-uses room)]
        (is (= [:call input true] ((juxt :basis :argument :exact?) u))))
      (testing "the stored raw input: its text, whole"
        (dh/transact conn [[:db/retractEntity (dh/q '[:find ?c . :where [?c :tool-call/tool-use-id "t1"]] @conn)]])
        (let [[[u]] (full-tool-uses room)]
          (is (= [:stored nil false] ((juxt :basis :argument :exact?) u)))
          (is (= input (clojure.edn/read-string (:text u))))))
      (finally (d/close-room! room)))))

(deftest an-unreadable-stored-input-is-not-an-empty-one
  (let [room (d/make-room {:id :trajectory-unreadable :ctx (rctx/world) :store (memory/make)})
        conn (run-traces/ensure-connection! room)
        chat-id (program/run-chat-id run-id)
        _ (chat-context/create-chat-context {:chat-id chat-id :db-conn conn :execution-context (:ctx room)
                                             :with-sci? false})
        message (fn [content]
                  {:message/id (random-uuid) :message/chat [:chat/id chat-id] :message/role :assistant
                   :message/content "" :message/created-at (java.util.Date.)
                   :message/tool-uses [{:tool-use/id "t" :tool-use/name "no_such_tool" :tool-use/position 0
                                        :tool-use/input {:tool-input.raw/tool-name "no_such_tool"
                                                         :tool-input.raw/content content}}]})]
    (try
      (doseq [content ["{:path" "{:lines [1 2 ...]}"]]
        (dh/transact conn (chat-schema/with-message-seq (message content))))
      (is (= [[:stored nil "{:path"] [:stored nil "{:lines [1 2 ...]}"]]
             (mapv (fn [[u]] ((juxt :basis :argument :text) u)) (full-tool-uses room)))
          "unreadable, and a print cut short by *print-length*: the text as stored, neither {} nor parsed")
      (finally (d/close-room! room)))))

(deftest a-retried-message-write-keeps-its-place
  ;; A commits, its acknowledgement is lost, B commits, A's write is retried
  (let [room (d/make-room {:id :trajectory-retry :ctx (rctx/world) :store (memory/make)})
        conn (run-traces/ensure-connection! room)
        chat-id (random-uuid)
        _ (chat-context/create-chat-context {:chat-id chat-id :db-conn conn :execution-context (:ctx room)
                                             :with-sci? false})
        entity #(chat-schema/create-message-entity!
                 conn {:chat-id chat-id :role :assistant :content %
                       :tool-uses [{:tool-use/id "t" :tool-use/name "read_file" :tool-use/input {:path "a"}}]})]
    (try
      (let [a (entity "A") b (entity "B")]
        (dh/transact conn (chat-schema/with-message-seq a))
        (dh/transact conn (chat-schema/with-message-seq b))
        (dh/transact conn (chat-schema/with-message-seq a))
        (let [ms (chat-context/read-messages conn chat-id)]
          (is (= [["A" 1] ["B" 2]] (mapv (juxt :message/content :message/seq) ms)))
          (is (= [1 1] (mapv #(count (:message/tool-uses %)) ms)) "no duplicated components")))
      (finally (d/close-room! room)))))

(deftest a-failed-chat-read-fails-the-trajectory
  ;; never an empty transcript in its place
  (let [room (d/make-room {:id :trajectory-chat-fault :ctx (rctx/world) :store (memory/make)})
        dmn {:execution-ctx (:ctx room) :config {:auth {:authorize (constantly true)}}}
        q dh/q]
    (try
      (spindel/with-world (:ctx room)
        (rreg/register! room)
        (run-traces/ensure-connection! room)
        (with-redefs [episode/attempts (fn [& _] [attempt])
                      grounds/effect-log (fn [_ _] nil)
                      dh/q (fn [query & args]
                             (if (some #{:message/chat} (flatten (seq query)))
                               (throw (ex-info "cannot read /home/someone/store" {}))
                               (apply q query args)))]
          (let [e (try (ops/invoke dmn reader :attempt/export {:room "trajectory-chat-fault"}) nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (= 500 (some-> e ops/error-status)))
            (is (not (str/includes? (str (ex-message e) (ex-data e)) "/home/someone"))))))
      (finally (d/close-room! room)))))

(deftest the-experiment-key-is-the-room-s-own
  ;; minted by the room's store, even in a memory room no Run has touched
  (let [st (memory/make)
        room (d/make-room {:id :trajectory-key :ctx (rctx/world) :store st})
        other (d/make-room {:id :trajectory-key-2 :ctx (rctx/world) :store st})
        cid (random-uuid)
        key-of #(:experiment-key (#'evaluation/cell-measured % {:experiment-content-id cid :experiment-candidate :alpha
                                                                :experiment-repetition 0}))]
    (try
      (is (nil? (run-traces/connection room)) "no trace database yet")
      (let [keys (doall (pmap (fn [_] (key-of room)) (range 8)))]
        (is (= 1 (count (set keys))) "concurrent first cells share it")
        (is (uuid? (first keys)))
        (is (not= cid (first keys)))
        (is (not= (first keys) (key-of other)) "another room on the same store: another key"))
      (finally (d/close-room! room) (d/close-room! other)))))

(deftest offered-tool-names-are-the-run-s-startup-record
  (let [names (fn [a] (with-redefs [chat-context/read-messages (fn [_ _] messages)
                                    grounds/effect-log (fn [_ _] nil) run/run (fn [_ _] nil)]
                        (get-in (trajectory/trajectory {} a {}) [:messages 0 :tool-calls])))]
    (is (= ["write_file" nil] (names attempt)))
    (testing "not the AgentDef or the registry at the time of reading"
      (let [old (update-in attempt [:attempt/receipt :attempt/metrics] dissoc :offered-tools)]
        (is (= [nil nil] (names old)) "a Run that recorded none: no name is shown")
        (is (= [nil nil] (names (assoc-in old [:attempt/agent :agent/tools] #{:write-file}))))))
    (is (= [nil nil] (names (assoc-in attempt [:attempt/receipt :attempt/metrics :offered-tools] "write_file")))
        "a record of another type names nothing")
    (is (= [nil nil] (names (update attempt :attempt/receipt dissoc :attempt/provenance)))
        "nor does an unstamped receipt's")))

(deftest owned-narrow-fields-are-projected-only-with-their-types
  ;; an older receipt's host metrics may hold anything under these keys
  (let [t (with-redefs [chat-context/read-messages (fn [_ _] []) grounds/effect-log (fn [_ _] nil)
                        run/run (fn [_ _] nil)]
            (trajectory/trajectory {} (update-in attempt [:attempt/receipt :attempt/metrics] merge
                                                 {:experiment-key "Acme pricing study, round 2"
                                                  :experiment-repetition {:customer "acme"}
                                                  :context-id "the prompt we use for acme"
                                                  :inputs-id 7 :inputs-drifted? "yes"})
                                   {}))]
    (is (= [nil nil] [(:experiment t) (:repetition t)]))
    (is (= {:context-id nil :inputs-id nil :drift nil} (:startup t)))))
