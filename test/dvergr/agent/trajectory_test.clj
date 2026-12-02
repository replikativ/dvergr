(ns dvergr.agent.trajectory-test
  "The shape of an exported trajectory (`attempt_export`), schema 1: the keys
   of one JSON line and their types. A change here is a change of the schema:
   bump `trajectory/schema` and doc/evaluation-model.md with it."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.run :as run]
            [dvergr.agent.trajectory :as trajectory]
            [dvergr.chat.context :as chat-context]
            [jsonista.core :as j]))

(def ^:private run-id #uuid "5b8a3f0e-4c1d-4b6e-9a51-3f2d9c0e7a11")

(def ^:private haiku
  ;; one model's part of a spend, as `dvergr.agent.spend/of-budget` makes it
  {:microdollars 1200 :tokens {:input 900 :output 55 :cache-read 400} :priced? true})

(def ^:private subscription
  ;; a subscription model's part: nothing paid, worth its list price
  {:microdollars 0 :tokens {:input 200 :output 10} :priced? true :notional-microdollars 300})

(def ^:private attempt
  ;; a certified Attempt as the store keeps it, every exported value present
  {:attempt/id run-id
   :attempt/run-id run-id
   :attempt/agent {:agent/id :workflow/claude-haiku-4-5-0}
   :attempt/environment {:environment/id :room-workflow/competitors
                         :environment/world {:isolation :ctx :settlement :discard
                                             :effects {:faults {:seed 7 :rate 0.1}}}
                         :environment/metadata {:bundle #uuid "0f6b7c3a-1d2e-4f5a-8b9c-0d1e2f3a4b5c"
                                                :case "c1"}}
   :attempt/receipt
   {:attempt/environment {:environment/id :room-workflow/competitors
                          :environment/version 1
                          :environment/content-id #uuid "2d2a0cc2-c10c-55fa-9ec6-51632e72be2b"
                          :environment/task "Write the competitors to /out/list.md."}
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
  [{:db/id 11 :message/role :assistant :message/content "" :message/turn-number 1
    :message/tokens 55 :message/created-at (java.util.Date. 1796213027700)
    :message/tool-uses [{:db/id 12 :tool-use/id "w1" :tool-use/name "write_file"
                         :tool-use/input {:db/id 13 :tool-input.raw/tool-name "write_file"
                                          :tool-input.raw/content "{:path \"/out/list.md\" :content \"Wato\"}"}}]}
   {:db/id 14 :message/role :tool-result :message/content "ok" :message/tool-use-id "w1"
    :message/turn-number 1 :message/created-at (java.util.Date. 1796213027705)}])

(def ^:private receipts
  [{:effect :fs/write :resource {:path "/out/list.md"} :decision :allow :by :world
    :idempotency :idempotent :digest "d1" :ms 3}])

(defn- exported-line
  "`attempt` written as `attempt_export` writes it, read back as JSON."
  [attempt]
  (with-redefs [chat-context/load-messages (fn [_ _] messages)
                grounds/effect-log (fn [_ _] receipts)
                run/run (fn [_ _] {:run/id run-id :run/parent #uuid "99999999-8888-4777-8666-555555555555"
                                   :run/settlement-status :discarded})]
    (let [f (java.io.File/createTempFile "trajectory" ".jsonl")]
      (try
        (trajectory/write-jsonl! (str f) [(trajectory/trajectory {} attempt)])
        (j/read-value (first (line-seq (io/reader f))))
        (finally (.delete f))))))

(defn- uuid-string? [x] (and (string? x) (some? (parse-uuid x))))
(defn- integer-or-nil? [x] (or (nil? x) (integer? x)))

(def ^:private spend-keys #{"microdollars" "tokens" "priced?" "notional-microdollars"})
(def ^:private token-keys #{"input" "output" "cache-read" "cache-write" "reasoning"})

(defn- spend-part? [x]
  (and (= spend-keys (set (keys x)))
       (integer? (get x "microdollars"))
       (= token-keys (set (keys (get x "tokens"))))
       (every? integer-or-nil? (vals (get x "tokens")))
       (boolean? (get x "priced?"))
       (integer? (get x "notional-microdollars"))))

(defn- spend? [x]
  (and (map? x)
       (= (conj spend-keys "by-model") (set (keys x)))
       (spend-part? (dissoc x "by-model"))
       (every? string? (keys (get x "by-model")))
       (every? spend-part? (vals (get x "by-model")))))

(deftest one-exported-line-has-schema-1-s-keys-and-types
  (let [t (exported-line attempt)]
    (is (= #{"schema" "attempt" "environment" "bundle" "candidate" "model" "inputs-id" "context"
             "experiment" "repetition" "parent-run" "seed"
             "status" "reward" "checks" "verification" "failure" "timed-out?" "verifier-trust"
             "started-at" "elapsed-ms" "settlement"
             "spend-microdollars" "spend" "judge-spend" "messages" "effects"}
           (set (keys t)))
        "a key added, removed or renamed is a new schema")
    (is (= 1 (get t "schema") trajectory/schema))
    (testing "types"
      (is (uuid-string? (get t "attempt")))
      (is (= #{"id" "content-id" "task"} (set (keys (get t "environment")))))
      (is (string? (get-in t ["environment" "id"])))
      (is (uuid-string? (get-in t ["environment" "content-id"])))
      (is (uuid-string? (get t "bundle")))
      (is (string? (get t "candidate")))
      (is (string? (get t "model")))
      (is (uuid-string? (get t "inputs-id")))
      (is (= #{"id" "ref"} (set (keys (get t "context")))))
      (is (uuid-string? (get-in t ["context" "id"])))
      (is (string? (get-in t ["context" "ref"])))
      (is (uuid-string? (get t "experiment")))
      (is (= 2 (get t "repetition")))
      (is (uuid-string? (get t "parent-run")))
      (is (= 7 (get t "seed")))
      (is (= "failed" (get t "status")))
      (is (= 0.0 (get t "reward")) "the scalar reward, whole")
      (is (= {"all?" false "completed?" false} (get t "checks")) "per criterion, whole")
      (is (map? (get t "verification")))
      (is (= {"kind" "model" "cause" "timed out after 60000 ms"} (get t "failure")))
      (is (true? (get t "timed-out?")))
      (is (string? (get t "verifier-trust")))
      (is (= 1796213027672 (get t "started-at")))
      (is (= 39 (get t "elapsed-ms")))
      (is (= "discarded" (get t "settlement")))
      (is (integer? (get t "spend-microdollars")))
      (is (= (get t "spend-microdollars") (get-in t ["spend" "microdollars"]))))
    (testing "spends: fixed keys, a closed token set, per-model parts, notional always"
      (is (spend? (get t "spend")))
      (is (spend? (get t "judge-spend")))
      (is (= 1200 (get-in t ["spend" "notional-microdollars"])) "no list price: the cost")
      (is (nil? (get-in t ["spend" "tokens" "reasoning"])) "not reported is null, not 0")
      (is (= ["claude-code-haiku"] (keys (get-in t ["judge-spend" "by-model"])))
          "a keyword model id as the export spells keywords")
      (is (= 300 (get-in t ["judge-spend" "by-model" "claude-code-haiku" "notional-microdollars"]))))
    (testing "messages: every key, the tool calls as the model made them"
      (let [[call result] (get t "messages")]
        (doseq [m (get t "messages")]
          (is (= #{"role" "content" "turn" "tool-uses" "tool-use-id" "output-tokens" "created-at"}
                 (set (keys m))))
          (is (string? (get m "role")))
          (is (string? (get m "content")))
          (is (integer? (get m "turn")))
          (is (vector? (get m "tool-uses")))
          (is (integer? (get m "created-at"))))
        (is (= [{"id" "w1" "name" "write_file" "input" {"path" "/out/list.md" "content" "Wato"}}]
               (get call "tool-uses")))
        (is (nil? (get call "tool-use-id")))
        (is (= 55 (get call "output-tokens")))
        (is (= [] (get result "tool-uses")))
        (is (= "w1" (get result "tool-use-id")))
        (is (nil? (get result "output-tokens")))))
    (testing "effects: every key of the receipt, no body"
      (let [e (first (get t "effects"))]
        (is (= #{"effect" "resource" "decision" "by" "idempotency" "digest" "ms" "error"} (set (keys e))))
        (is (= ["fs/write" "allow" "world" "idempotent"]
               (mapv #(get e %) ["effect" "decision" "by" "idempotency"])))
        (is (nil? (get e "error")))))))

(deftest absent-values-are-null-not-missing
  (let [bare (-> attempt
                 (update :attempt/environment dissoc :environment/metadata :environment/world)
                 (update-in [:attempt/receipt :attempt/metrics] dissoc
                            :inputs-id :context-id :context-ref :judge-spend :failure :timed-out? :verification
                            :experiment-content-id :experiment-repetition))
        t (with-redefs [chat-context/load-messages (fn [_ _] [])
                        grounds/effect-log (fn [_ _] nil)
                        run/run (fn [_ _] nil)]
            (j/read-value (j/write-value-as-string (trajectory/trajectory {} bare))))]
    (doseq [k ["bundle" "inputs-id" "context" "experiment" "repetition" "parent-run" "seed"
               "verification" "failure" "settlement" "judge-spend"]]
      (is (contains? t k) k)
      (is (nil? (get t k)) k))
    (is (false? (get t "timed-out?")))
    (is (= [] (get t "messages") (get t "effects")))))

(deftest a-large-verification-is-bounded
  (let [big (assoc-in attempt [:attempt/receipt :attempt/metrics :verification]
                      {:rows (vec (range 10000))})
        t (with-redefs [chat-context/load-messages (fn [_ _] [])
                        grounds/effect-log (fn [_ _] nil)
                        run/run (fn [_ _] nil)]
            (j/read-value (j/write-value-as-string (trajectory/trajectory {} big))))]
    (is (= true (get-in t ["verification" "truncated"])))
    (is (< 16384 (get-in t ["verification" "chars"])))
    (is (= 0.0 (get t "reward")) "the reward is not part of the bound")
    (is (= {"all?" false "completed?" false} (get t "checks")) "nor are the checks")))

(deftest a-verdict-always-carries-its-reward-and-checks
  ;; whatever the verifier measured beside them, and however much
  (doseq [v [nil {} {:cells 3} {:rows (vec (range 100000))}]]
    (let [a (assoc-in attempt [:attempt/receipt :attempt/metrics :verification] v)
          t (with-redefs [chat-context/load-messages (fn [_ _] [])
                          grounds/effect-log (fn [_ _] nil)
                          run/run (fn [_ _] nil)]
              (j/read-value (j/write-value-as-string (trajectory/trajectory {} a))))]
      (is (number? (get t "reward")))
      (is (map? (get t "checks")))
      (is (every? boolean? (vals (get t "checks")))))))
