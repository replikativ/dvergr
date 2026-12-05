(ns dvergr.agent.trajectory-test
  "The shape of an exported trajectory (`attempt_export`, `attempt_detail`),
   schema 1, in its two views, and who may read which. A change here is a
   change of the schema: bump `trajectory/schema` and doc/evaluation-model.md
   with it. `schema-1-problems` is also run on a real benchmark's export
   (`dvergr.catalog-daemon-test`)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [dvergr.agent.environment :as environment-def]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.trajectory :as trajectory]
            [dvergr.agent.trajectory.json :as tj]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.context :as chat-context]
            [dvergr.discourse :as d]
            [dvergr.ops :as ops]
            [dvergr.room.registry :as rreg]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [jsonista.core :as j]
            [org.replikativ.spindel.core :as spindel]))

;; ---------------------------------------------------------------------------
;; Schema 1, as predicates over one JSON line (string keys)

(defn- uuid-string? [x] (and (string? x) (some? (parse-uuid x))))
(defn- nil-or [pred] (fn [x] (or (nil? x) (pred x))))
(defn- value? [x] (or (nil? x) (string? x) (number? x) (boolean? x) (map? x) (vector? x)))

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
       (= (conj part-keys "by-model" "basis") (set (keys x)))
       (= "receipt" (get x "basis"))
       (spend-part? (dissoc x "by-model" "basis"))
       (every? string? (keys (get x "by-model")))
       (every? spend-part? (vals (get x "by-model")))))

(def narrow-message-keys
  #{"id" "seq" "role" "chars" "tool-calls" "compacted?" "compacted-message-ids"})

(def full-message-keys
  (into narrow-message-keys
        #{"content" "reasoning" "turn" "tool-uses" "tool-use-id" "output-tokens" "created-at"}))

(defn- message? [full?]
  (fn [m]
    (and (= (if full? full-message-keys narrow-message-keys) (set (keys m)))
         ((nil-or uuid-string?) (get m "id"))
         (integer? (get m "seq"))
         (string? (get m "role"))
         (integer? (get m "chars"))
         (and (vector? (get m "tool-calls")) (every? string? (get m "tool-calls")))
         (boolean? (get m "compacted?"))
         ((nil-or #(and (vector? %) (every? uuid-string? %))) (get m "compacted-message-ids"))
         (or (not full?)
             (and (value? (get m "content"))
                  (value? (get m "reasoning"))
                  ((nil-or integer?) (get m "turn"))
                  (vector? (get m "tool-uses"))
                  (every? #(and (= #{"id" "name" "input"} (set (keys %)))
                                (string? (get % "id")) (string? (get % "name")) (map? (get % "input")))
                          (get m "tool-uses"))
                  ((nil-or string?) (get m "tool-use-id"))
                  ((nil-or integer?) (get m "output-tokens"))
                  ((nil-or integer?) (get m "created-at")))))))

(def ^:private receipt-keys #{"effect" "resource" "decision" "by" "idempotency" "digest" "ms" "error"})

(defn- effects? [full?]
  (fn [e]
    (and (= (cond-> #{"count" "denials" "once"} full? (into #{"status" "retained" "exact?" "receipts"}))
            (set (keys e)))
         ((nil-or integer?) (get e "count"))
         ((nil-or integer?) (get e "once"))
         (value? (get e "denials"))
         (or (not full?)
             (and (#{"complete" "truncated" "unknown" "unavailable"} (get e "status"))
                  ((nil-or #(and (vector? %)
                                 (every? (fn [r] (and (= receipt-keys (set (keys r)))
                                                      (string? (get r "effect"))))
                                         %)))
                   (get e "receipts")))))))

(def narrow-keys
  #{"type" "schema" "view" "attempt" "run" "parent-run" "candidate" "model" "environment"
    "experiment" "repetition" "seed" "bundle" "startup"
    "status" "verdict?" "reward" "checks" "verifier-trust" "timed-out?" "failure"
    "started-at" "elapsed-ms" "spend" "judge-spend" "settlement" "effects" "messages" "capture"})

(def full-keys (conj narrow-keys "verification"))

(defn schema-1-problems
  "What in one exported trajectory line `t` (string keys) is not schema 1 in
   the view it names: a vector of the keys whose value is wrong, `[:keys …]`
   for a wrong key set; empty when it is schema 1."
  [t]
  (let [full? (= "full" (get t "view"))
        checks
        {"type" #(= "trajectory" %)
         "schema" #(= 1 %)
         "view" #{"narrow" "full"}
         "attempt" uuid-string?
         "run" (nil-or uuid-string?)
         "parent-run" (nil-or uuid-string?)
         "candidate" string?
         "model" (nil-or string?)
         "environment" #(and (= (if full? #{"id" "content-id" "task"} #{"id"}) (set (keys %)))
                             (string? (get % "id"))
                             (or (not full?) (uuid-string? (get % "content-id"))))
         "experiment" (nil-or uuid-string?)
         "repetition" (nil-or integer?)
         "seed" value?
         "bundle" (nil-or uuid-string?)
         "startup" #(and (= #{"context-id" "inputs-id" "drift"} (set (keys %)))
                         ((nil-or uuid-string?) (get % "context-id"))
                         ((nil-or uuid-string?) (get % "inputs-id"))
                         (boolean? (get % "drift")))
         "status" #{"completed" "failed" "cancelled"}
         "verdict?" boolean?
         "reward" number?
         "checks" #(and (vector? %)
                        (every? (fn [c] (and (= #{"name" "pass"} (set (keys c)))
                                             (string? (get c "name")) (boolean? (get c "pass"))))
                                %))
         "verifier-trust" (nil-or #{"trusted" "room" "ad-hoc"})
         "timed-out?" boolean?
         "failure" (nil-or #(and (= (if full? #{"type" "cause"} #{"type"}) (set (keys %)))
                                 ((nil-or string?) (get % "type"))))
         "started-at" (nil-or integer?)
         "elapsed-ms" (nil-or integer?)
         "spend" (nil-or spend?)
         "judge-spend" (nil-or spend?)
         "settlement" #(and (= #{"status" "observed-at"} (set (keys %)))
                            ((nil-or string?) (get % "status"))
                            (integer? (get % "observed-at")))
         "effects" (nil-or (effects? full?))
         "messages" #(and (vector? %) (every? (message? full?) %))
         "capture" #(= {"status" "disabled"} %)}]
    (cond-> (vec (for [[k ok?] (cond-> checks full? (assoc "verification" value?))
                       :when (not (ok? (get t k)))]
                   k))
      (not= (if full? full-keys narrow-keys) (set (keys t))) (conj [:keys (set (keys t))]))))

;; ---------------------------------------------------------------------------
;; The value domain

(defn- round-trip
  "`x` encoded, written as JSON, read back and decoded."
  [x]
  (tj/decode (j/read-value (j/write-value-as-string (tj/encode x)))))

(defrecord Opaque [a])

(deftest the-value-domain-is-strict-json-or-reversible-edn
  (testing "strict values are plain JSON"
    (doseq [x [nil true false "" "text" "ü€😀" 0 -1 tj/max-safe-integer (- tj/max-safe-integer)
               0.5 1.0 -0.0 1.0E300 [] [1 "a" nil] {} {:a 1 :b [true {:c "d"}]}]]
      (is (= x (round-trip x)) (pr-str x))
      (is (not (str/includes? (j/write-value-as-string (tj/encode x)) "$edn")) (pr-str x))))
  (testing "integer and floating-point lexemes stay distinct"
    (is (= "[1,1.0]" (j/write-value-as-string (tj/encode [1 1.0]))))
    (is (instance? Long (round-trip 1)))
    (is (instance? Double (round-trip 1.0))))
  (testing "everything else is EDN, reversibly"
    (doseq [x [{:a 1 "a" 2}                      ; mixed keyword and string keys
               {"a" 1 "b" 2}                     ; string keys
               {:a/b 1}                          ; a qualified keyword
               {1 :one}                          ; a number key
               :kw :ns/kw 'sym
               (inc tj/max-safe-integer) Long/MIN_VALUE 12345678901234567890N 1.25M
               #{1 2} '(1 2) (list)
               #uuid "6a6a6a6a-0000-4000-8000-000000000001" #inst "2026-12-05T00:00:00.000-00:00"
               {:nested {:mixed {:k 1 "k" 2} :set #{:a}}}
               [{:x 1 "x" 2} :kw 1.5]]]
      (let [back (round-trip x)]
        (is (= x back) (pr-str x))
        (is (= (type x) (type back)) (pr-str x)))))
  (testing "a key that starts with $ gets one more $, so markers are never data"
    (doseq [x [{:$edn "not EDN"} {:$omitted "x"} {:$$a 1 :$a 2 :a 3}]]
      (is (= x (round-trip x)) (pr-str x)))
    (is (= {"$$edn" "not EDN"} (tj/encode {:$edn "not EDN"})))
    (is (thrown? clojure.lang.ExceptionInfo (tj/decode {"$unknown" 1}))))
  (testing "no object has two equal keys: keyword and string \"a\" are EDN together"
    (is (= ["$edn"] (keys (tj/encode {:a 1 "a" 2}))))
    (let [s (j/write-value-as-string (tj/encode {:a 1 "a" 2}))]
      (is (= 1 (count (re-seq #"\"\$edn\"" s))))))
  (testing "what EDN cannot carry is omitted, by type, never coerced"
    (doseq [x [##NaN ##Inf (float 0.1) 1/3 (->Opaque 1) (Object.) (str "lone" (char 0xD800))
               {:k (str (char 0xDC00))} (apply list (repeat 70000 "a"))]]
      (let [e (tj/encode x)
            found (atom nil)]
        (walk/postwalk #(do (when (and (map? %) (contains? % "$omitted")) (reset! found %)) %) e)
        (is (some? @found) (pr-str (type x)))
        (is (tj/omitted? (tj/decode @found)))))
    (testing "nested too deep"
      (let [deep (reduce (fn [acc _] (list acc)) 1 (range 80))]
        (is (= "unrepresentable" (get (tj/encode deep) "$omitted")))))))

(deftest the-file-writer-refuses-malformed-text
  (let [f (java.io.File/createTempFile "trajectory" ".jsonl")]
    (try
      (is (thrown? java.io.IOException
                   (with-open [w (tj/writer f)]
                     (tj/write-line! w {:s (str "x" (char 0xD800))}))))
      (with-open [w (tj/writer f)]
        (tj/write-line! w {:s "ü😀"}))
      (is (= {"s" "ü😀"} (j/read-value (slurp f :encoding "UTF-8"))))
      (finally (.delete f)))))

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
     :context-id #uuid "3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f"
     :experiment-content-id #uuid "11111111-2222-4333-8444-555555555555"
     :experiment-candidate :workflow/claude-haiku-4-5-0
     :experiment-repetition 2
     :failure {:kind :model :cause "timed out after 60000 ms reading /home/someone/secret"}
     :timed-out? true
     :verification {:cells 12 :mismatched [[:a 1] [:b 2]]}
     :spend (assoc haiku :by-model {"claude-haiku-4-5" haiku})
     :judge-spend (assoc subscription :by-model {:claude-code-haiku subscription})
     :effects {:log "a1b2" :count 1 :retained 1 :denials {} :once 0}}}})

(def ^:private messages
  ;; the Run's chat as `chat-context/load-messages` pulls it
  [{:db/id 11 :message/id #uuid "6a6a6a6a-0000-4000-8000-000000000001"
    :message/role :assistant :message/content "" :message/turn-number 1
    :message/reasoning "I should write the list."
    :message/tokens 55 :message/created-at (java.util.Date. 1796213027700) :message/compacted? false
    :message/tool-uses [{:db/id 12 :tool-use/id "w1" :tool-use/name "write_file"
                         :tool-use/input {:db/id 13 :tool-input.raw/tool-name "write_file"
                                          :tool-input.raw/content "{:path \"/out/list.md\" :content \"Wato\"}"}}]}
   {:db/id 14 :message/id #uuid "6a6a6a6a-0000-4000-8000-000000000002"
    :message/role :tool-result :message/content "Wrote 4 bytes to out/list.md" :message/tool-use-id "w1"
    :message/turn-number 1 :message/created-at (java.util.Date. 1796213027705) :message/compacted? false}])

(def ^:private receipts
  [{:effect :fs/write :resource {:path "/out/list.md"} :decision :allow :by :world
    :idempotency :idempotent :digest "sha-digest-1" :ms 3}])

(defn- export-lines
  "`a` as `attempt_export` writes it to a file in view `v`, read back: the
   header and the trajectory."
  [a msgs v]
  (with-redefs [chat-context/load-messages (fn [_ _] msgs)
                grounds/effect-log (fn [_ _] receipts)
                run/run (fn [_ _] {:run/id run-id :run/parent #uuid "99999999-8888-4777-8666-555555555555"
                                   :run/settlement-status :discarded})]
    (let [f (java.io.File/createTempFile "trajectory" ".jsonl")
          opts {:view v :observed-at 1796213030000}]
      (try
        (is (= 1 (trajectory/write-jsonl! f (trajectory/header [a] opts)
                                          (trajectory/trajectories {} [a] opts))))
        (trajectory/read-lines f)
        (finally (.delete f))))))

(def ^:private sensitive
  "What only the full view may carry, from the fixture."
  ["Write the competitors" "/out/list.md" "Wato" "I should write" "Wrote 4 bytes" "/home/someone"
   "mismatched" "sha-digest-1" "2d2a0cc2-c10c-55fa-9ec6-51632e72be2b"])

(deftest the-narrow-view-is-schema-1-and-carries-nothing-sensitive
  (let [[header t] (export-lines attempt messages nil)
        s (j/write-value-as-string t)]
    (is (= {"type" "header" "schema" 1 "view" "narrow" "basis" {"observed-at" 1796213030000}
            "attempts" [(str run-id)]}
           header))
    (is (= [] (schema-1-problems t)))
    (is (= "narrow" (get t "view")))
    (doseq [x sensitive]
      (is (not (str/includes? s x)) x))
    (testing "values, every one present"
      (is (= {"id" "room-workflow/competitors"} (get t "environment")))
      (is (= {"context-id" "3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f"
              "inputs-id" "7e0c2a9b-3f4d-4e5a-b6c7-d8e9f0a1b2c3"
              "drift" false}
             (get t "startup")))
      (is (= 2 (get t "repetition")))
      (is (= 7 (get t "seed")))
      (is (= "0f6b7c3a-1d2e-4f5a-8b9c-0d1e2f3a4b5c" (get t "bundle")))
      (is (= "99999999-8888-4777-8666-555555555555" (get t "parent-run")))
      (is (= {"type" "model"} (get t "failure")) "the failure's type, never its text")
      (is (true? (get t "timed-out?")))
      (is (= {"status" "discarded" "observed-at" 1796213030000} (get t "settlement")))
      (is (= 0.0 (get t "reward")))
      (is (= [{"name" "all?" "pass" false} {"name" "completed?" "pass" false}] (get t "checks")))
      (is (= {"count" 1 "denials" {} "once" 0} (get t "effects"))))
    (testing "spends: fixed keys, a closed token set, per-model parts, notional always, a basis"
      (is (= 1200 (get-in t ["spend" "notional-microdollars"])) "no list price: the cost")
      (is (nil? (get-in t ["spend" "tokens" "reasoning"])) "not reported is null, not 0")
      (is (= ["claude-code-haiku"] (keys (get-in t ["judge-spend" "by-model"]))))
      (is (= 300 (get-in t ["judge-spend" "by-model" "claude-code-haiku" "notional-microdollars"]))))
    (testing "messages: skeletons"
      (is (= [{"id" "6a6a6a6a-0000-4000-8000-000000000001" "seq" 0 "role" "assistant" "chars" 0
               "tool-calls" ["write_file"] "compacted?" false "compacted-message-ids" nil}
              {"id" "6a6a6a6a-0000-4000-8000-000000000002" "seq" 1 "role" "tool-result" "chars" 28
               "tool-calls" [] "compacted?" false "compacted-message-ids" nil}]
             (get t "messages"))))))

(deftest the-full-view-adds-what-the-narrow-one-omits
  (let [[header t] (export-lines attempt messages :full)
        s (j/write-value-as-string t)]
    (is (= "full" (get header "view")))
    (is (= [] (schema-1-problems t)))
    (doseq [x sensitive]
      (is (str/includes? s x) x))
    (is (= (dissoc (first (export-lines attempt messages nil)) "view")
           (dissoc header "view")))
    (is (= "Write the competitors to /out/list.md." (get-in t ["environment" "task"]))
        "the task is the definition's: the receipt names the environment only")
    (is (= {"type" "model" "cause" "timed out after 60000 ms reading /home/someone/secret"} (get t "failure")))
    (is (= {"cells" 12 "mismatched" [[{"$edn" ":a"} 1] [{"$edn" ":b"} 2]]} (get t "verification")))
    (is (= {:cells 12 :mismatched [[:a 1] [:b 2]]} (tj/decode (get t "verification"))))
    (let [[call result] (get t "messages")]
      (is (= [{"id" "w1" "name" "write_file" "input" {"path" "/out/list.md" "content" "Wato"}}]
             (get call "tool-uses")))
      (is (= "I should write the list." (get call "reasoning")))
      (is (= 55 (get call "output-tokens")))
      (is (= "w1" (get result "tool-use-id"))))
    (is (= ["fs/write" "allow" "world" "idempotent" {"path" "/out/list.md"}]
           (mapv #(get (first (get-in t ["effects" "receipts"])) %)
                 ["effect" "decision" "by" "idempotency" "resource"])))
    (testing "the narrow keys, each with the narrow value where the narrow view has one"
      (let [narrow (second (export-lines attempt messages nil))]
        (doseq [k (disj narrow-keys "view" "environment" "failure" "effects" "messages")]
          (is (= (get narrow k) (get t k)) k))))))

(deftest a-verification-too-large-is-omitted-with-its-size
  (let [[_ t] (export-lines (assoc-in attempt [:attempt/receipt :attempt/metrics :verification]
                                      {:rows (vec (range 100000))})
                            [] :full)]
    (is (= [] (schema-1-problems t)))
    (is (= {"$omitted" "too-large" "type" "verification"} (dissoc (get t "verification") "chars")))
    (is (< 16384 (get-in t ["verification" "chars"])))))

(deftest absent-values-are-null-not-missing
  (let [bare (-> attempt
                 (update :attempt/environment dissoc :environment/metadata :environment/world)
                 (update-in [:attempt/receipt :attempt/metrics] dissoc
                            :inputs-id :context-id :judge-spend :failure :spend :effects
                            :timed-out? :verification :experiment-content-id :experiment-repetition))]
    (doseq [v [nil :full]]
      (let [t (with-redefs [chat-context/load-messages (fn [_ _] [])
                            grounds/effect-log (fn [_ _] nil)
                            run/run (fn [_ _] nil)]
                (j/read-value (j/write-value-as-string (trajectory/trajectory {} bare {:view v}))))]
        (is (= [] (schema-1-problems t)) (str v))
        (doseq [k ["bundle" "experiment" "repetition" "parent-run" "seed" "failure" "judge-spend" "spend"]]
          (is (contains? t k) k)
          (is (nil? (get t k)) k))
        (is (= {"context-id" nil "inputs-id" nil "drift" false} (get t "startup")))
        (is (nil? (get-in t ["settlement" "status"])))
        (is (false? (get t "timed-out?")))
        (is (= [] (get t "messages")))))))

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
                  (j/read-value (j/write-value-as-string (trajectory/trajectory room attempt {:view v}))))
              ms (get t "messages")
              summary (last ms)
              covered (set (get summary "compacted-message-ids"))]
          (is (= [] (schema-1-problems t)))
          (is (= 9 (count ms)) "every message, the compacted ones and the summary")
          (is (= (range 9) (map #(get % "seq") ms)))
          (is (= "system" (get summary "role")))
          (is (true? (get summary "compacted?")))
          (is (seq covered))
          (is (= covered (set (keep #(when (and (get % "compacted?") (nil? (get % "compacted-message-ids")))
                                       (get % "id"))
                                    ms)))
              "the summary lists exactly the messages marked compacted")
          (is (= #{"assistant" "tool-result"}
                 (set (keep #(when (covered (get % "id")) (get % "role")) ms)))
              "the tool call and its result were replaced by the summary")
          (when-not v
            (is (not (str/includes? (j/write-value-as-string t) "wrote Wato")) "no summary text"))))
      (finally
        (d/close-room! room)))))

;; ---------------------------------------------------------------------------
;; Who reads which view, through the ops every binding calls

(def ^:private exact-evaluator
  (evaluation/make-evaluator
   {:id :trajectory-test/exact :version 1 :basis "trajectory-test:v1"
    :observe (fn [{:keys [default]}] default)
    :verify (fn [definition evidence]
              (let [ok? (= (:environment/task definition) (:result evidence))]
                {:checks {:exact? ok?} :reward (if ok? 1.0 0.0)
                 :metrics {:measured "VERIFIER-SECRET"}}))}))

(def ^:private reader {:principal/id "party/reader" :principal/kind :human})

(defn- reader-only
  "An authorizer that lets anyone read, nobody more."
  [_ request]
  (= :read (:action request)))

(deftest a-room-reader-gets-the-narrow-view-an-admin-the-full-one
  (let [team (-> (roster/make-roster {:id :trajectory-test/team})
                 (roster/make-agent {:id :alpha :program {:kind :echo}}))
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
    (try
      (binding [spindel/*world* (:ctx room)]
        (rreg/register! room)
        (spindel/value (experiment/run room team definition {(:ref exact-evaluator) exact-evaluator}))
        (let [[a] (episode/attempts room {:limit 1})
              chat (chat-context/create-chat-context
                    {:chat-id (program/run-chat-id (:attempt/run-id a))
                     :db-conn (run-traces/ensure-connection! room)
                     :execution-context (:ctx room) :with-sci? false})
              args {:room "trajectory-access" :id (str (:attempt/id a))}
              secrets ["TASK-SECRET" "SYSTEM-SECRET" "REASONING-SECRET" "INPUT-SECRET" "RESULT-SECRET"
                       "VERIFIER-SECRET" host-path]]
          ;; the Run's chat, as an LLM candidate leaves it
          (doseq [m [{:role :system :content "SYSTEM-SECRET"}
                     {:role :user :content "TASK-SECRET" :turn-number 1}
                     {:role :assistant :content "" :reasoning "REASONING-SECRET" :turn-number 1
                      :tool-uses [{:tool-use/id "e1" :tool-use/name "clojure_edit"
                                   :tool-use/input {:file_path host-path :new_source "INPUT-SECRET"}}]}
                     {:role :tool-result :content (str "RESULT-SECRET in " host-path) :tool-use-id "e1"
                      :turn-number 1}]]
            (chat-context/add-message! chat m))
          (testing "a reader at :read gets the narrow view of both ops"
            (let [dmn (daemon reader-only)
                  [t] (ops/invoke dmn reader :attempt/export {:room "trajectory-access"})
                  detail (ops/invoke dmn reader :attempt/detail args)]
              (doseq [result [t detail]
                      :let [line (j/read-value (j/write-value-as-string result))
                            s (pr-str result)]]
                (is (= "narrow" (get line "view")))
                (is (= [] (schema-1-problems line)))
                (is (= ["system" "user" "assistant" "tool-result"] (mapv #(get % "role") (get line "messages"))))
                (is (= ["clojure_edit"] (get-in line ["messages" 2 "tool-calls"])))
                (doseq [x secrets]
                  (is (not (str/includes? s x)) x)))
              (is (= (mapv #(update % :settlement dissoc :observed-at)
                           (ops/invoke dmn reader :attempt/export {:room "trajectory-access" :view "narrow"}))
                     (mapv #(update % :settlement dissoc :observed-at)
                           (ops/invoke dmn reader :attempt/export {:room "trajectory-access"})))
                  "narrow is the default")
              (doseq [[op extra] [[:attempt/export {:room "trajectory-access" :view "full"}]
                                  [:attempt/detail (assoc args :view "full")]
                                  [:attempt/detail (assoc args :view "anything-else")]]]
                (let [e (try (ops/invoke dmn reader op extra) nil
                             (catch clojure.lang.ExceptionInfo e e))]
                  (is (= 403 (some-> e ops/error-status)) (str op " " extra))))))
          (testing "room :admin gets the full view"
            (let [dmn (daemon (constantly true))
                  [t] (ops/invoke dmn reader :attempt/export {:room "trajectory-access" :view "full"})
                  detail (ops/invoke dmn reader :attempt/detail (assoc args :view "full"))
                  line (j/read-value (j/write-value-as-string t))]
              (is (= [] (schema-1-problems line)))
              (doseq [x secrets]
                (is (str/includes? (pr-str t) x) x))
              (is (= {:file_path host-path :new_source "INPUT-SECRET"}
                     (tj/decode (get-in line ["messages" 2 "tool-uses" 0 "input"]))))
              (is (= "full" (:view detail)))
              (is (= "TASK-SECRET" (get-in detail [:environment :task])))
              (is (contains? detail :evidence) "the Attempt's evidence")))
          (testing "the action the authorizer sees is the existing vocabulary"
            (is (= :read (:action (ops/authz-request (daemon nil) :attempt/detail args))))
            (is (= :admin (:action (ops/authz-request (daemon nil) :attempt/detail (assoc args :view "full")))))
            (is (= :admin (:action (ops/authz-request (daemon nil) :attempt/export
                                                      {:room "trajectory-access" :view "full"})))))))
      (finally (d/close-room! room)))))
