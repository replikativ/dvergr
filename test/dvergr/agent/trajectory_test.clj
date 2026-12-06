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
            [datahike.api :as dh]
            [dvergr.agent.workflow :as workflow]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.compaction :as compaction]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.mcp.server :as mcp-server]
            [dvergr.effects :as effects]
            [dvergr.ops :as ops]
            [dvergr.room.registry :as rreg]
            [dvergr.room.run-traces :as run-traces]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.paths]
            [dvergr.tools :as tools]
            [dvergr.web.api :as web-api]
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

(def input-bases #{"call" "stored" "schema" "guessed" "unreadable"})

(defn- message? [full?]
  (fn [m]
    (and (= (if full? full-message-keys narrow-message-keys) (set (keys m)))
         ((nil-or uuid-string?) (get m "id"))
         (integer? (get m "seq"))
         (string? (get m "role"))
         (integer? (get m "chars"))
         ;; a tool's name, or null for one not offered to the Run
         (and (vector? (get m "tool-calls")) (every? (nil-or string?) (get m "tool-calls")))
         (boolean? (get m "compacted?"))
         ((nil-or #(and (vector? %) (every? uuid-string? %))) (get m "compacted-message-ids"))
         (or (not full?)
             (and (value? (get m "content"))
                  (value? (get m "reasoning"))
                  ((nil-or integer?) (get m "turn"))
                  (vector? (get m "tool-uses"))
                  (every? #(and (= #{"id" "name" "input" "input-basis"} (set (keys %)))
                                (string? (get % "id")) (string? (get % "name")) (map? (get % "input"))
                                (input-bases (get % "input-basis")))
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
         (if full?
           (value? (get e "denials"))
           ;; dvergr's own handler ids, every other one counted as other
           ((nil-or #(and (map? %)
                          (every? (conj (into #{} (map name) effects/public-handler-ids) "other") (keys %))
                          (every? integer? (vals %))))
            (get e "denials")))
         (or (not full?)
             (and (#{"complete" "truncated" "unknown" "unavailable"} (get e "status"))
                  ((nil-or #(and (vector? %)
                                 (every? (fn [r] (and (= receipt-keys (set (keys r)))
                                                      (string? (get r "effect"))))
                                         %)))
                   (get e "receipts")))))))

(def narrow-keys
  #{"type" "schema" "view" "attempt" "run" "parent-run" "candidate" "model" "environment"
    "experiment" "repetition" "seed" "startup"
    "status" "verdict?" "reward" "checks" "verifier-trust" "timed-out?" "failure"
    "started-at" "elapsed-ms" "spend" "judge-spend" "settlement" "effects" "messages" "capture"})

(def full-keys (conj narrow-keys "verification" "experiment-content-id" "bundle"))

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
         ;; the experiment's opaque id, never its content id
         "experiment" (nil-or uuid-string?)
         "repetition" (nil-or integer?)
         "seed" (nil-or integer?)
         "startup" #(and (= #{"context-id" "inputs-id" "drift"} (set (keys %)))
                         ((nil-or uuid-string?) (get % "context-id"))
                         ((nil-or uuid-string?) (get % "inputs-id"))
                         (boolean? (get % "drift")))
         "status" #{"completed" "failed" "cancelled"}
         "verdict?" boolean?
         "reward" #(instance? Double %)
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
    (cond-> (vec (for [[k ok?] (cond-> checks
                                 full? (assoc "verification" value?
                                              "experiment-content-id" (nil-or uuid-string?)
                                              "bundle" (nil-or uuid-string?)))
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
    (testing "nested too deep, EDN or strict JSON alike"
      (doseq [deep [(reduce (fn [acc _] (list acc)) 1 (range 80))
                    (reduce (fn [acc _] [acc]) 1 (range 80))
                    (reduce (fn [acc _] {:a acc}) 1 (range 80))]]
        (is (= "too-deep" (get (tj/encode deep) "$omitted")))))
    (testing "an EDN text over its bound is omitted as too large, never printed whole"
      (is (= "too-large" (get (tj/encode (apply list (repeat 70000 "a"))) "$omitted"))))))

(deftest the-reference-reader-enforces-the-wire-grammar
  (testing "a line is one object and nothing after it"
    (is (thrown? Exception (tj/read-line "{\"a\":1} {\"b\":2}")))
    (is (thrown? Exception (tj/read-line "{\"a\":1}]"))))
  (testing "a member name is a simple keyword: a qualified one was written as EDN"
    (is (thrown? clojure.lang.ExceptionInfo (tj/decode {"a/b" 1})))
    (is (= {:a/b 1} (tj/decode (tj/encode {:a/b 1})))))
  (testing "a value as deep as the domain allows reads back, a marker no level of its own"
    (doseq [leaf [:kw 1.25M "s" #{1}]]
      (let [x (reduce (fn [acc _] [acc]) leaf (range (if (coll? leaf) 63 64)))]
        (is (= x (tj/decode (get (tj/read-line (j/write-value-as-string {:v (tj/encode x)})) "v")))
            (pr-str leaf))
        (is (= x (tj/decode (tj/encode x))) (pr-str leaf)))))
  (testing "an $edn text's nesting is bounded before it is parsed"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"deeper"
                          (tj/decode {"$edn" (str (apply str (repeat 5000 "[")) (apply str (repeat 5000 "]")))})))
    (is (= #{"[" "]"} (tj/decode {"$edn" "#{\"[\" \"]\"}"})) "brackets in strings are not nesting")
    (testing "in the syntax the writer prints: nothing else the reader recurses into"
      ;; each would recurse through the reader once per level, past any
      ;; post-parse bound, with no exception to catch
      (doseq [s [(str (apply str (repeat 30000 "#_ ")) "1")
                 (str (apply str (repeat 20000 "#t ")) "1")
                 (str ";\r" (apply str (repeat 30000 "[")) (apply str (repeat 30000 "]")))
                 (str (apply str (repeat 20000 "^:m ")) "[]")
                 "\\a"]]
        (is (= ::tj/malformed (try (tj/decode {"$edn" s}) nil
                                   (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
            (subs s 0 (min 8 (count s)))))
      (is (= {:a #{'x#y} :u #uuid "00000000-0000-0000-0000-000000000001" :t #inst "2020-01-01T00:00:00.000-00:00"}
             (tj/decode (tj/encode {:a #{'x#y} :u #uuid "00000000-0000-0000-0000-000000000001"
                                    :t #inst "2020-01-01T00:00:00.000-00:00"})))
          "what the writer prints reads back: sets, a # inside a symbol, the two tags")))
  (testing "a duplicate member is refused while parsing"
    (is (thrown? Exception (tj/read-line "{\"a\":1,\"a\":2}")))
    (is (thrown? Exception (tj/read-line "{\"v\":{\"$edn\":\":a\",\"$edn\":\":b\"}}")))
    (is (= {"a" 1} (tj/read-line "{\"a\":1}"))))
  (testing "a line nests at most max-line-depth deep"
    (let [deep #(str (apply str (repeat % "[")) (apply str (repeat % "]")))]
      (is (map? (tj/read-line (str "{\"v\":" (deep 60) "}"))))
      (is (thrown? Exception (tj/read-line (str "{\"v\":" (deep 200) "}"))))))
  (testing "a value nests at most max-depth deep, strict JSON too"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"deeper"
                          (tj/decode (reduce (fn [acc _] [acc]) 1 (range 70)))))
    (is (some? (tj/decode (reduce (fn [acc _] [acc]) 1 (range 60))))))
  (testing "$edn holds exactly one value of the EDN subset"
    (doseq [bad [{"$edn" "1/2"} {"$edn" "1 2"} {"$edn" ""} {"$edn" "#foo 1"} {"$edn" ":a" "x" 1}
                 {"$edn" 1} {"$edn" (str "\"" (apply str (repeat 70000 "a")) "\"")}]]
      (is (thrown? clojure.lang.ExceptionInfo (tj/decode bad)) (pr-str (update-vals bad #(if (string? %) (subs % 0 (min 20 (count %))) %))))))
  (testing "$omitted has its reason, type and optional size, nothing else"
    (is (tj/omitted? (tj/decode {"$omitted" "too-large" "type" "verification" "chars" 20000})))
    (doseq [bad [{"$omitted" "unrepresentable" "type" "x" "$edn" "1"}
                 {"$omitted" "unrepresentable" "type" "x" "extra" 1}
                 {"$omitted" "made-up" "type" "x"}
                 {"$omitted" "unrepresentable"}]]
      (is (thrown? clojure.lang.ExceptionInfo (tj/decode bad)) (pr-str bad))))
  (testing "an integer outside the safe range is refused, a JSON integer reads as a Long"
    (is (thrown? clojure.lang.ExceptionInfo (tj/decode (bigint (inc tj/max-safe-integer)))))
    (is (instance? Long (tj/decode (int 1))))
    (is (instance? Long (get (tj/decode (tj/read-line "{\"a\":1}")) :a)))))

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
    :attempt/metrics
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
     :judge-spend (assoc subscription :by-model {:claude-code-haiku subscription})
     :effects {:log "a1b2" :count 3 :retained 1 :denials {:read-only 1 :handler-from-path 1} :once 0}}}})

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

(defn- export-lines
  "`a` as `attempt_export` writes it to a file in view `v`, read back: the
   header and the trajectory."
  [a msgs v]
  (with-redefs [chat-context/read-messages (fn [_ _] msgs)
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
   "mismatched" "sha-digest-1" "2d2a0cc2-c10c-55fa-9ec6-51632e72be2b"
   ;; content ids that confirm a guess: the experiment's, the bundle's
   "11111111-2222-4333-8444-555555555555" "0f6b7c3a-1d2e-4f5a-8b9c-0d1e2f3a4b5c"
   ;; labels a verifier or handler derived from what it saw
   "saw-secret-txt" "handler-from-path"])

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
      (is (= "44444444-3333-4222-8111-000000000000" (get t "experiment")) "the opaque id")
      (is (= "99999999-8888-4777-8666-555555555555" (get t "parent-run")))
      (is (= {"type" "model"} (get t "failure")) "the failure's type, never its text")
      (is (true? (get t "timed-out?")))
      (is (= {"status" "discarded" "observed-at" 1796213030000} (get t "settlement")))
      (is (= 0.0 (get t "reward")))
      (is (= [{"name" "all?" "pass" false} {"name" "completed?" "pass" false}] (get t "checks"))
          "the checks the verifier declares public, no other")
      (is (= {"count" 3 "denials" {"read-only" 1 "other" 1} "once" 0} (get t "effects"))
          "dvergr's handler ids by name, any other one as other"))
    (testing "spends: fixed keys, a closed token set, per-model parts, notional always, a basis"
      (is (= 1200 (get-in t ["spend" "notional-microdollars"])) "no list price: the cost")
      (is (nil? (get-in t ["spend" "tokens" "reasoning"])) "not reported is null, not 0")
      (is (= ["claude-code-haiku"] (keys (get-in t ["judge-spend" "by-model"]))))
      (is (= 300 (get-in t ["judge-spend" "by-model" "claude-code-haiku" "notional-microdollars"]))))
    (testing "messages: skeletons"
      (is (= [{"id" "6a6a6a6a-0000-4000-8000-000000000001" "seq" 0 "role" "assistant" "chars" 0
               "tool-calls" ["write_file" nil] "compacted?" false "compacted-message-ids" nil}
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
    (is (= {"type" "model" "cause" "unclassified"} (get t "failure"))
        "an older receipt's raw cause, as the receipt boundary retains it now")
    (let [[_ typed] (export-lines (assoc-in attempt [:attempt/receipt :attempt/metrics :failure]
                                            {:kind :infrastructure :cause "rate-limited" :status 429})
                                  messages :full)]
      (is (= {"type" "infrastructure" "cause" "rate-limited"} (get typed "failure"))))
    (is (= {"cells" 12 "mismatched" [[{"$edn" ":a"} 1] [{"$edn" ":b"} 2]]} (get t "verification")))
    (is (= {:cells 12 :mismatched [[:a 1] [:b 2]]} (tj/decode (get t "verification"))))
    (is (= "11111111-2222-4333-8444-555555555555" (get t "experiment-content-id")))
    (is (= "0f6b7c3a-1d2e-4f5a-8b9c-0d1e2f3a4b5c" (get t "bundle")))
    (is (= ["all?" "completed?" "saw-secret-txt?"] (mapv #(get % "name") (get t "checks"))) "every check")
    (is (= {"read-only" 1 "handler-from-path" 1} (get-in t ["effects" "denials"])))
    (let [[call result] (get t "messages")]
      (is (= [{"id" "w1" "name" "write_file" "input" {"path" "/out/list.md" "content" "Wato"}
               "input-basis" "stored"}
              {"id" "w2" "name" "/home/someone/secret.txt" "input" {} "input-basis" "stored"}]
             (get call "tool-uses"))
          "the names as the model made them")
      (is (= "I should write the list." (get call "reasoning")))
      (is (= 55 (get call "output-tokens")))
      (is (= "w1" (get result "tool-use-id"))))
    (is (= ["fs/write" "allow" "world" "idempotent" {"path" "/out/list.md"}]
           (mapv #(get (first (get-in t ["effects" "receipts"])) %)
                 ["effect" "decision" "by" "idempotency" "resource"])))
    (testing "the narrow keys, each with the narrow value where the narrow view has one"
      (let [narrow (second (export-lines attempt messages nil))]
        (doseq [k (disj narrow-keys "view" "environment" "failure" "effects" "messages" "checks")]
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
                            :timed-out? :verification :experiment-content-id :experiment-key
                            :experiment-repetition :public-checks))]
    (doseq [v [nil :full]]
      (let [t (with-redefs [chat-context/read-messages (fn [_ _] [])
                            grounds/effect-log (fn [_ _] nil)
                            run/run (fn [_ _] nil)]
                (j/read-value (j/write-value-as-string (trajectory/trajectory {} bare {:view v}))))]
        (is (= [] (schema-1-problems t)) (str v))
        (doseq [k (cond-> ["experiment" "repetition" "parent-run" "seed" "failure" "judge-spend" "spend"]
                    v (conj "bundle" "experiment-content-id"))]
          (is (contains? t k) k)
          (is (nil? (get t k)) k))
        (is (= {"context-id" nil "inputs-id" nil "drift" false} (get t "startup")))
        (is (nil? (get-in t ["settlement" "status"])))
        (is (false? (get t "timed-out?")))
        (is (= [] (get t "messages")))))))

(deftest the-narrow-seed-is-a-safe-integer-or-null
  (doseq [[seed narrow] [[7 7] [-3 -3] [{:path "/home/someone/faults.edn"} nil] ["/home/someone" nil]
                         [(inc tj/max-safe-integer) nil] [1.5 nil]]]
    (let [a (assoc-in attempt [:attempt/environment :environment/world :effects :faults :seed] seed)
          [_ narrow-line] (export-lines a [] nil)
          [_ full-line] (export-lines a [] :full)]
      (is (= narrow (get narrow-line "seed")) (pr-str seed))
      (is (not (str/includes? (j/write-value-as-string narrow-line) "/home/someone")))
      (is (= [] (schema-1-problems full-line)) (pr-str seed)))))

(deftest the-reward-is-certified-as-a-json-number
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
        (is (= 1.0 (get t "reward")))
        (is (= [] (schema-1-problems t)))))))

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
        (binding [spindel/*world* (:ctx room)]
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
                (doseq [result [t detail]
                        :let [line (j/read-value (j/write-value-as-string result))
                              s (pr-str result)]]
                  (is (= "narrow" (get line "view")))
                  (is (= [] (schema-1-problems line)))
                  (is (= ["system" "user" "assistant" "tool-result"] (mapv #(get % "role") (get line "messages"))))
                  (is (= [nil nil nil] (get-in line ["messages" 2 "tool-calls"]))
                      "an echo Run offered a model no tool: none is named, whatever its AgentDef declares")
                  (is (= [{"name" "exact?" "pass" true}] (get line "checks"))
                      "the check the verifier declares public, not the one it derived")
                  (is (= 1.0 (get line "reward")))
                  (is (uuid-string? (get line "experiment")) "an opaque id, not the content id")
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
                    [t] (ops/invoke dmn reader :attempt/export {:room "trajectory-access" :view "full"})
                    detail (ops/invoke dmn reader :attempt/detail (assoc args :view :full))
                    line (j/read-value (j/write-value-as-string t))
                    [e1 e2 e3] (get-in line ["messages" 2 "tool-uses"])]
                (is (= [] (schema-1-problems line)))
                (doseq [x secrets]
                  (is (str/includes? (pr-str t) x) x))
                (testing "tool inputs as the tools got them"
                  (is (= "call" (get e1 "input-basis")))
                  (is (= {:file_path host-path :new_source "INPUT-SECRET" :dry_run true}
                         (tj/decode (get e1 "input")))
                      "the call record keeps what the typed store dropped")
                  (is (= "schema" (get e2 "input-basis")))
                  (let [in (tj/decode (get e2 "input"))]
                    (is (= {:file_path "INPUT-SECRET-2" :inner_name "n"}
                           (assoc (dissoc in :outer_opts) :inner_name (get-in in [:outer_opts :inner_name]))))
                    (is (= #{{:row_id 1} {:row_id 2}} (set (get-in in [:outer_opts :rows])))
                        "nested typed objects under their declared names"))
                  (is (= {"id" "e3" "name" "/home/someone/workspace/leak" "input" {} "input-basis" "stored"} e3)))
                (is (= (str (:experiment/content-id definition)) (get line "experiment-content-id")))
                (is (= ["exact?" "saw-TASK-SECRET"] (mapv #(get % "name") (get line "checks"))))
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
                                    [:attempt/export {:room "trajectory-access" :file "../escape.jsonl"}]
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
                                                 (cond-> {:room "trajectory-access" :file "t.jsonl"} view (assoc :view view))))
                          (str view))))
                  (is (= ["t.jsonl"] (vec (.list (clojure.java.io/file dir "exports")))) "no temporary file left")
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
        (binding [spindel/*world* (:ctx room)]
          (is (nil? (evaluation/validate-evaluation room team :alpha (env 7) exact-evaluator)))
          (doseq [bad ["/home/someone/faults" {:path "x"} 1.5 (inc tj/max-safe-integer) false nil]]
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
      (binding [spindel/*world* (:ctx room)]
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
        f (clojure.java.io/file dir "t.jsonl")
        export! (fn [a]
                  (with-redefs [chat-context/read-messages (fn [_ _] messages)
                                grounds/effect-log (fn [_ _] receipts)
                                run/run (fn [_ _] nil)]
                    (trajectory/write-jsonl! f (trajectory/header [a] {:view :full :observed-at 1})
                                             (trajectory/trajectories {} [a] {:view :full :observed-at 1}))))]
    (try
      (is (= 1 (export! attempt)))
      (let [complete (slurp f)
            ;; an admitted check name that is not well-formed UTF-16
            bad (assoc-in attempt [:attempt/receipt :attempt/checks (keyword (str "x" (char 0xD800)))] true)
            e (try (export! bad) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= ::trajectory/export-failed (:type (ex-data e))))
        (is (= "malformed-text" (:reason (ex-data e))))
        (is (not (str/includes? (ex-message e) (str dir))) "names no path")
        (is (= complete (slurp f)) "the earlier export is as it was")
        (is (= ["t.jsonl"] (vec (.list dir))) "no temporary file left"))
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
    (is (= {"id" "workflow/task"} (get narrow "environment")))
    (is (not (str/includes? (j/write-value-as-string narrow) (name id))))
    (is (= (subs (str id) 1) (get-in full ["environment" "id"]))))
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
            inputs #(with-redefs [grounds/effect-log (fn [_ _] nil) run/run (fn [_ _] nil)]
                      (mapv (fn [m] (get-in m ["tool-uses" 0]))
                            (get (j/read-value (j/write-value-as-string
                                                (trajectory/trajectory room attempt {:view :full})))
                                 "messages")))]
        (record {} {:path "second.txt" :legacy true})
        (is (= ["schema" "schema"] (mapv #(get % "input-basis") (inputs))) "ambiguous: no exact claim")
        (record {:tool-call/message-id (:message/id m2) :tool-call/position 0} {:path "second.txt" :exact true})
        (let [[i1 i2] (inputs)]
          (is (= "schema" (get i1 "input-basis")))
          (is (= ["call" {:path "second.txt" :exact true}] [(get i2 "input-basis") (tj/decode (get i2 "input"))]))
          (is (not= (:message/id m1) (:message/id m2)))))
      (finally (d/close-room! room)))))

(defn- full-tool-uses
  "The full trajectory's tool uses of `attempt` in `room`, per message."
  [room]
  (with-redefs [grounds/effect-log (fn [_ _] nil) run/run (fn [_ _] nil)]
    (mapv #(get % "tool-uses")
          (get (j/read-value (j/write-value-as-string (trajectory/trajectory room attempt {:view :full})))
               "messages"))))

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
          (is (not= "call" (get u1 "input-basis")) "the first use has no record: no exact claim")
          (is (= "first.txt" (get (tj/decode (get u1 "input")) :path)))
          (is (= ["call" {:path "second.txt"}] [(get u2 "input-basis") (tj/decode (get u2 "input"))]))))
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
      ;; written as before tool uses kept their place
      (dh/transact conn [[:db.fn/call chat-schema/assign-message-seq entity]])
      (#'chat-agent/record-tool-call-start! conn {:name "read_file" :input {:path "second.txt"} :tool-use-id "dup"
                                                  :run-id run-id :started-at 0
                                                  :message-id (:message/id entity) :position 1})
      (is (= [["schema" "schema"]] (mapv #(mapv (fn [u] (get u "input-basis")) %) (full-tool-uses room)))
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
        (is (= ["call" input] [(get u "input-basis") (tj/decode (get u "input"))])))
      (testing "the stored raw input too"
        (dh/transact conn [[:db/retractEntity (dh/q '[:find ?c . :where [?c :tool-call/tool-use-id "t1"]] @conn)]])
        (let [[[u]] (full-tool-uses room)]
          (is (= ["stored" input] [(get u "input-basis") (tj/decode (get u "input"))]))))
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
      (is (= [["unreadable" nil] ["unreadable" nil]]
             (mapv (fn [[u]] [(get u "input-basis") (get u "input")]) (full-tool-uses room)))
          "unreadable, and a print cut short by *print-length*: neither is {}, nor the input")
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
      (binding [spindel/*world* (:ctx room)]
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
        key-of #(:experiment-key (#'evaluation/cell-metrics % {:experiment-content-id cid :experiment-candidate :alpha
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
        "a record of another type names nothing")))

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
    (is (= {:context-id nil :inputs-id nil :drift false} (:startup t)))))

(def ^:private owned-env
  (environment-def/make-environment
   {:id :trajectory-test/owned :task "t"
    :verifier {:id :trajectory-test/exact :version 1 :basis "trajectory-test:v1"}
    :world {:isolation :ctx :settlement :discard}}))

(deftest only-their-owners-set-the-owned-metrics
  (testing "an evaluation's host metrics set none of them"
    (let [team (-> (roster/make-roster {:id :trajectory-test/owned-team})
                   (roster/make-agent {:id :alpha :program {:kind :echo}}))
          room (d/make-room {:id :trajectory-owned :ctx (rctx/world) :store (memory/make)})
          refused (fn [opts] (try (evaluation/validate-evaluation room team :alpha owned-env exact-evaluator opts) nil
                                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
      (try
        (binding [spindel/*world* (:ctx room)]
          (is (nil? (refused {:metrics {:host-note "fine"}})))
          (doseq [k [:experiment-key :experiment-repetition :experiment-content-id :experiment-candidate
                     :context-id :inputs-id :inputs-drifted? :offered-tools]]
            (is (= ::evaluation/owned-metrics (refused {:metrics {k "a host's label"}})) (str k)))
          (is (nil? (refused {:experiment-cell {:experiment-content-id (random-uuid) :experiment-candidate :alpha
                                                :experiment-repetition 0}})))
          (doseq [cell [{:experiment-content-id (random-uuid) :experiment-candidate :alpha :experiment-repetition {:a 1}}
                        {:experiment-content-id "id" :experiment-candidate :alpha :experiment-repetition 0}
                        {:experiment-content-id (random-uuid) :experiment-candidate :alpha :experiment-repetition 0
                         :experiment-key (random-uuid)}]]
            (is (= ::evaluation/invalid-experiment-cell (refused {:experiment-cell cell})) (pr-str cell))))
        (finally (d/close-room! room)))))
  (testing "a receipt refuses an owned metric of another type"
    (let [receipt #(environment-def/make-attempt-receipt
                    owned-env {:run-id (random-uuid) :provider :dvergr :model "echo" :status :completed
                               :started-at 1 :elapsed-ms 1 :metrics % :checks {:ok? true} :reward 1.0})]
      (is (some? (receipt {:experiment-key (random-uuid) :experiment-repetition 3})))
      (doseq [m [{:experiment-key "descriptive"} {:experiment-repetition {:a 1}} {:context-id "x"}
                 {:offered-tools #{"a"}}]]
        (is (= ::environment-def/invalid-owned-metric
               (try (receipt m) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
            (pr-str m))))))
