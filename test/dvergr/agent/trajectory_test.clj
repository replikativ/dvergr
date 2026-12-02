(ns dvergr.agent.trajectory-test
  "The shape of an exported trajectory (`attempt_export`), schema 1: the keys
   of one JSON line and their types. A change here is a change of the schema:
   bump `trajectory/schema` and doc/evaluation-model.md with it.
   `schema-1-problems` is also run on a real benchmark's export
   (`dvergr.catalog-daemon-test`)."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.program :as program]
            [dvergr.agent.run :as run]
            [dvergr.agent.trajectory :as trajectory]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.context :as chat-context]
            [dvergr.discourse :as d]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [jsonista.core :as j]
            [org.replikativ.spindel.core :as spindel]))

;; ---------------------------------------------------------------------------
;; Schema 1, as predicates over one JSON line (string keys)

(defn- uuid-string? [x] (and (string? x) (some? (parse-uuid x))))
(defn- nil-or [pred] (fn [x] (or (nil? x) (pred x))))

(def ^:private token-keys #{"input" "output" "cache-read" "cache-write" "reasoning"})
(def ^:private part-keys #{"microdollars" "tokens" "priced?" "notional-microdollars"})

(defn- spend-part? [x]
  (and (map? x)
       (= part-keys (set (keys x)))
       (integer? (get x "microdollars"))
       (= token-keys (set (keys (get x "tokens"))))
       (every? (nil-or integer?) (vals (get x "tokens")))
       (boolean? (get x "priced?"))
       (integer? (get x "notional-microdollars"))))

(defn- spend? [x]
  (and (map? x)
       (= (conj part-keys "by-model") (set (keys x)))
       (spend-part? (dissoc x "by-model"))
       (every? string? (keys (get x "by-model")))
       (every? spend-part? (vals (get x "by-model")))))

(def ^:private message-keys
  #{"id" "role" "content" "turn" "tool-uses" "tool-use-id" "output-tokens" "created-at"
    "compacted?" "compacted-message-ids"})

(defn- message? [m]
  (and (= message-keys (set (keys m)))
       ((nil-or uuid-string?) (get m "id"))
       (string? (get m "role"))
       ((nil-or string?) (get m "content"))
       ((nil-or integer?) (get m "turn"))
       (vector? (get m "tool-uses"))
       (every? #(and (= #{"id" "name" "input"} (set (keys %)))
                     (string? (get % "id")) (string? (get % "name")) (map? (get % "input")))
               (get m "tool-uses"))
       ((nil-or string?) (get m "tool-use-id"))
       ((nil-or integer?) (get m "output-tokens"))
       ((nil-or integer?) (get m "created-at"))
       (boolean? (get m "compacted?"))
       ((nil-or #(and (vector? %) (every? uuid-string? %))) (get m "compacted-message-ids"))))

(def ^:private effect-keys #{"effect" "resource" "decision" "by" "idempotency" "digest" "ms" "error"})

(defn- effect? [e]
  (and (= effect-keys (set (keys e)))
       (string? (get e "effect"))
       ((nil-or map?) (get e "resource"))
       (every? (nil-or string?) (map #(get e %) ["decision" "by" "idempotency" "digest" "error"]))
       ((nil-or integer?) (get e "ms"))))

(def line-keys
  #{"schema" "attempt" "environment" "bundle" "candidate" "model" "inputs-id" "inputs-ref" "context"
    "experiment" "repetition" "parent-run" "seed"
    "status" "reward" "checks" "verification" "failure" "timed-out?" "verifier-trust"
    "started-at" "elapsed-ms" "settlement"
    "spend-microdollars" "spend" "judge-spend" "messages" "effects"})

(defn schema-1-problems
  "What in one exported JSON line `t` (string keys) is not schema 1: a vector
   of the keys whose value is wrong, `[:keys …]` for a wrong key set; empty
   when it is schema 1."
  [t]
  (let [checks
        {"schema" #(= 1 %)
         "attempt" uuid-string?
         "environment" #(and (= #{"id" "content-id" "task"} (set (keys %)))
                             (string? (get % "id")) (uuid-string? (get % "content-id"))
                             (some? (get % "task")))
         "bundle" (nil-or uuid-string?)
         "candidate" string?
         "model" string?
         "inputs-id" (nil-or uuid-string?)
         "inputs-ref" (nil-or string?)
         "context" (nil-or #(and (= #{"id" "ref"} (set (keys %)))
                                 (uuid-string? (get % "id")) ((nil-or string?) (get % "ref"))))
         "experiment" (nil-or uuid-string?)
         "repetition" (nil-or integer?)
         "parent-run" (nil-or uuid-string?)
         "seed" (nil-or integer?)
         "status" #{"completed" "failed" "cancelled"}
         "reward" number?
         "checks" #(and (map? %) (every? boolean? (vals %)))
         "verification" (nil-or map?)
         "failure" (nil-or #(and (= #{"kind" "cause"} (set (keys %)))
                                 (string? (get % "kind")) ((nil-or string?) (get % "cause"))))
         "timed-out?" boolean?
         "verifier-trust" #{"trusted" "room" "ad-hoc"}
         "started-at" integer?
         "elapsed-ms" integer?
         "settlement" (nil-or string?)
         "spend-microdollars" integer?
         "spend" spend?
         "judge-spend" (nil-or spend?)
         "messages" #(and (vector? %) (every? message? %))
         "effects" #(and (vector? %) (every? effect? %))}]
    (cond-> (vec (for [[k ok?] checks :when (not (ok? (get t k)))] k))
      (not= line-keys (set (keys t))) (conj [:keys (set (keys t))]))))

;; ---------------------------------------------------------------------------
;; A fixture with every value present, in the store's real shapes

(def ^:private run-id #uuid "5b8a3f0e-4c1d-4b6e-9a51-3f2d9c0e7a11")

(def ^:private haiku
  ;; one model's part of a spend, as `dvergr.agent.spend/of-budget` makes it
  {:microdollars 1200 :tokens {:input 900 :output 55 :cache-read 400} :priced? true})

(def ^:private subscription
  ;; a subscription model's part: nothing paid, worth its list price
  {:microdollars 0 :tokens {:input 200 :output 10} :priced? true :notional-microdollars 300})

(def ^:private attempt
  ;; a certified Attempt as the store keeps it: the full EnvironmentDef, a
  ;; receipt that names it by reference (`environment/environment-ref`)
  {:attempt/id run-id
   :attempt/run-id run-id
   :attempt/agent {:agent/id :workflow/claude-haiku-4-5-0}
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
    :attempt/checks {:all? false :completed? false}
    :attempt/started-at 1796213027672
    :attempt/elapsed-ms 39
    :attempt/metrics
    {:verifier-trust :room
     :inputs-id #uuid "7e0c2a9b-3f4d-4e5a-b6c7-d8e9f0a1b2c3"
     :inputs-ref "aa11bb22-cc33-4d44-8e55-ff6677889900"
     :context-id #uuid "3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f"
     :context-ref "c0ffee11-2233-4455-8677-8899aabbccdd"
     :experiment-content-id #uuid "11111111-2222-4333-8444-555555555555"
     :experiment-candidate :workflow/claude-haiku-4-5-0
     :experiment-repetition 2
     :failure {:kind :model :cause "timed out after 60000 ms"}
     :timed-out? true
     :verification {:cells 12 :mismatched [[:a 1] [:b 2]]}
     :spend (assoc haiku :by-model {"claude-haiku-4-5" haiku})
     :judge-spend (assoc subscription :by-model {:claude-code-haiku subscription})
     :effects {:log "a1b2"}}}})

(def ^:private messages
  ;; the Run's chat as `chat-context/load-messages` pulls it
  [{:db/id 11 :message/id #uuid "6a6a6a6a-0000-4000-8000-000000000001"
    :message/role :assistant :message/content "" :message/turn-number 1
    :message/tokens 55 :message/created-at (java.util.Date. 1796213027700) :message/compacted? false
    :message/tool-uses [{:db/id 12 :tool-use/id "w1" :tool-use/name "write_file"
                         :tool-use/input {:db/id 13 :tool-input.raw/tool-name "write_file"
                                          :tool-input.raw/content "{:path \"/out/list.md\" :content \"Wato\"}"}}]}
   {:db/id 14 :message/id #uuid "6a6a6a6a-0000-4000-8000-000000000002"
    :message/role :tool-result :message/content "ok" :message/tool-use-id "w1"
    :message/turn-number 1 :message/created-at (java.util.Date. 1796213027705) :message/compacted? false}])

(def ^:private receipts
  [{:effect :fs/write :resource {:path "/out/list.md"} :decision :allow :by :world
    :idempotency :idempotent :digest "d1" :ms 3}])

(defn- export-line
  "`a` as `attempt_export` writes it to a file, read back as JSON."
  [a msgs]
  (with-redefs [chat-context/load-messages (fn [_ _] msgs)
                grounds/effect-log (fn [_ _] receipts)
                run/run (fn [_ _] {:run/id run-id :run/parent #uuid "99999999-8888-4777-8666-555555555555"
                                   :run/settlement-status :discarded})]
    (let [f (java.io.File/createTempFile "trajectory" ".jsonl")]
      (try
        (trajectory/write-jsonl! (str f) [(trajectory/trajectory {} a)])
        (j/read-value (first (line-seq (io/reader f))))
        (finally (.delete f))))))

(deftest one-exported-line-is-schema-1
  (let [t (export-line attempt messages)]
    (is (= [] (schema-1-problems t)))
    (is (= 1 (get t "schema") trajectory/schema))
    (testing "values, every one present"
      (is (= "Write the competitors to /out/list.md." (get-in t ["environment" "task"]))
          "the task is the definition's: the receipt names the environment only")
      (is (= "aa11bb22-cc33-4d44-8e55-ff6677889900" (get t "inputs-ref")))
      (is (= {"id" "3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f" "ref" "c0ffee11-2233-4455-8677-8899aabbccdd"}
             (get t "context")))
      (is (= 2 (get t "repetition")))
      (is (= 7 (get t "seed")))
      (is (= {"kind" "model" "cause" "timed out after 60000 ms"} (get t "failure")))
      (is (true? (get t "timed-out?")))
      (is (= "discarded" (get t "settlement")))
      (is (= 0.0 (get t "reward")) "the scalar reward, whole")
      (is (= {"all?" false "completed?" false} (get t "checks")) "per criterion, whole"))
    (testing "spends: fixed keys, a closed token set, per-model parts, notional always"
      (is (= 1200 (get-in t ["spend" "notional-microdollars"])) "no list price: the cost")
      (is (nil? (get-in t ["spend" "tokens" "reasoning"])) "not reported is null, not 0")
      (is (= ["claude-code-haiku"] (keys (get-in t ["judge-spend" "by-model"])))
          "a keyword model id as the export spells keywords")
      (is (= 300 (get-in t ["judge-spend" "by-model" "claude-code-haiku" "notional-microdollars"]))))
    (testing "messages: the tool calls as the model made them"
      (let [[call result] (get t "messages")]
        (is (= [{"id" "w1" "name" "write_file" "input" {"path" "/out/list.md" "content" "Wato"}}]
               (get call "tool-uses")))
        (is (= 55 (get call "output-tokens")))
        (is (= [] (get result "tool-uses")))
        (is (= "w1" (get result "tool-use-id")))))
    (testing "effects: every key of the receipt, no body"
      (is (= ["fs/write" "allow" "world" "idempotent"]
             (mapv #(get (first (get t "effects")) %) ["effect" "decision" "by" "idempotency"]))))))

(deftest absent-values-are-null-not-missing
  (let [bare (-> attempt
                 (update :attempt/environment dissoc :environment/metadata :environment/world)
                 (update-in [:attempt/receipt :attempt/metrics] dissoc
                            :inputs-id :inputs-ref :context-id :context-ref :judge-spend :failure
                            :timed-out? :verification :experiment-content-id :experiment-repetition))
        t (with-redefs [chat-context/load-messages (fn [_ _] [])
                        grounds/effect-log (fn [_ _] nil)
                        run/run (fn [_ _] nil)]
            (j/read-value (j/write-value-as-string (trajectory/trajectory {} bare))))]
    (is (= [] (schema-1-problems t)))
    (doseq [k ["bundle" "inputs-id" "inputs-ref" "context" "experiment" "repetition" "parent-run"
               "seed" "verification" "failure" "settlement" "judge-spend"]]
      (is (contains? t k) k)
      (is (nil? (get t k)) k))
    (is (false? (get t "timed-out?")))
    (is (= [] (get t "messages") (get t "effects")))))

(deftest a-verdict-always-carries-its-whole-reward-and-checks
  ;; whatever the verifier measured beside them, and however much: only
  ;; `verification` is bounded
  (doseq [v [nil {} {:cells 3} {:rows (vec (range 100000))}]]
    (let [t (export-line (assoc-in attempt [:attempt/receipt :attempt/metrics :verification] v) [])]
      (is (= [] (schema-1-problems t)))
      (is (= 0.0 (get t "reward")))
      (is (= {"all?" false "completed?" false} (get t "checks")))
      (when (and v (< 16384 (count (pr-str v))))
        (is (= true (get-in t ["verification" "truncated"])))
        (is (< 16384 (get-in t ["verification" "chars"])))))))

(deftest a-compacted-run-says-what-its-model-saw
  ;; A Run's chat compacted as `compaction/compact!` compacts it: the
  ;; messages it covered are marked, the summary lists them. The export keeps
  ;; every message and says which is which, so what the model saw at each
  ;; turn can be told: before the summary the originals, after it the
  ;; summary in their place.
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
      (let [t (with-redefs [grounds/effect-log (fn [_ _] nil)
                            run/run (fn [_ _] nil)]
                (j/read-value (j/write-value-as-string (trajectory/trajectory room attempt))))
            ms (get t "messages")
            summary (last ms)
            covered (set (get summary "compacted-message-ids"))]
        (is (= [] (schema-1-problems t)))
        (is (= 9 (count ms)) "every message, the compacted ones and the summary")
        (is (= "system" (get summary "role")))
        (is (true? (get summary "compacted?")))
        (is (seq covered))
        (is (= covered (set (keep #(when (and (get % "compacted?") (nil? (get % "compacted-message-ids")))
                                     (get % "id"))
                                  ms)))
            "the summary lists exactly the messages marked compacted")
        (is (= #{"assistant" "tool-result"}
               (set (keep #(when (covered (get % "id")) (get % "role")) ms)))
            "the tool call and its result were replaced by the summary"))
      (finally
        (d/close-room! room)))))
