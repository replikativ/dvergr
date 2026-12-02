(ns dvergr.agent.trajectory-test
  "The shape of an exported trajectory (`attempt_export`), schema 1: the keys
   of one JSON line and their types. A change here is a change of the schema:
   bump `trajectory/schema` and doc/evaluation-model.md with it."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.grounds :as grounds]
            [dvergr.agent.trajectory :as trajectory]
            [dvergr.chat.context :as chat-context]
            [jsonista.core :as j]))

(def ^:private run-id #uuid "5b8a3f0e-4c1d-4b6e-9a51-3f2d9c0e7a11")

(def ^:private attempt
  ;; a certified Attempt as the store keeps it, every exported value present
  {:attempt/id run-id
   :attempt/run-id run-id
   :attempt/agent {:agent/id :workflow/claude-haiku-4-5-0}
   :attempt/environment {:environment/id :room-workflow/competitors
                         :environment/metadata {:bundle #uuid "0f6b7c3a-1d2e-4f5a-8b9c-0d1e2f3a4b5c"
                                                :case "c1"}}
   :attempt/receipt
   {:attempt/environment {:environment/id :room-workflow/competitors
                          :environment/version 1
                          :environment/content-id #uuid "2d2a0cc2-c10c-55fa-9ec6-51632e72be2b"
                          :environment/task "Write the competitors to /out/list.md."}
    :attempt/model "claude-haiku-4-5"
    :attempt/status :completed
    :attempt/reward 1.0
    :attempt/checks {:all? true :completed? true}
    :attempt/metrics
    {:verifier-trust :room
     :inputs-id #uuid "7e0c2a9b-3f4d-4e5a-b6c7-d8e9f0a1b2c3"
     :spend {:microdollars 1200
             :tokens {:input 900 :output 55}
             :by-model {"claude-haiku-4-5" {:microdollars 1200 :tokens {:input 900 :output 55}}}
             :priced? true}
     :judge-spend {:microdollars 300
                   :tokens {:input 200 :output 10}
                   :by-model {"claude-haiku-4-5" {:microdollars 300 :tokens {:input 200 :output 10}}}
                   :priced? true
                   :notional-microdollars 300}
     :effects {:log "a1b2"}}}})

(def ^:private messages
  [{:message/role :assistant :message/content "" :message/turn-number 1
    :message/tool-uses [{:id "w1" :name "write_file" :input {:path "/out/list.md" :content "Wato"}}]}
   {:message/role :tool-result :message/content "ok" :message/tool-use-id "w1" :message/turn-number 1}])

(def ^:private receipts
  [{:effect :fs/write :resource {:path "/out/list.md"} :decision :allow :by :world
    :idempotency :idempotent :digest "d1" :ms 3}])

(defn- exported-line
  "`attempt` written as `attempt_export` writes it, read back as JSON."
  []
  (with-redefs [chat-context/load-messages (fn [_ _] messages)
                grounds/effect-log (fn [_ _] receipts)]
    (let [f (java.io.File/createTempFile "trajectory" ".jsonl")]
      (try
        (trajectory/write-jsonl! (str f) [(trajectory/trajectory {} attempt)])
        (j/read-value (first (line-seq (io/reader f))))
        (finally (.delete f))))))

(defn- uuid-string? [x] (and (string? x) (some? (parse-uuid x))))
(defn- spend? [x]
  (and (map? x)
       (= #{"microdollars" "tokens" "by-model" "priced?"} (disj (set (keys x)) "notional-microdollars"))
       (integer? (get x "microdollars"))
       (every? integer? (vals (get x "tokens")))
       (every? #(integer? (get % "microdollars")) (vals (get x "by-model")))
       (boolean? (get x "priced?"))
       (or (not (contains? x "notional-microdollars")) (integer? (get x "notional-microdollars")))))

(deftest one-exported-line-has-schema-1-s-keys-and-types
  (let [t (exported-line)]
    (is (= #{"schema" "attempt" "environment" "bundle" "candidate" "model" "inputs-id"
             "status" "reward" "checks" "verifier-trust" "spend-microdollars" "spend"
             "judge-spend" "messages" "effects"}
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
      (is (string? (get t "status")))
      (is (number? (get t "reward")))
      (is (every? boolean? (vals (get t "checks"))))
      (is (string? (get t "verifier-trust")))
      (is (integer? (get t "spend-microdollars")))
      (is (spend? (get t "spend")))
      (is (spend? (get t "judge-spend")))
      (is (= (get t "spend-microdollars") (get-in t ["spend" "microdollars"]))))
    (testing "a message: role and content, its tool calls when it has them"
      (is (= 2 (count (get t "messages"))))
      (doseq [m (get t "messages")]
        (is (every? #{"role" "content" "tool-uses" "tool-use-id" "turn"} (keys m)))
        (is (string? (get m "role")))
        (is (string? (get m "content"))))
      (is (= "write_file" (get-in t ["messages" 0 "tool-uses" 0 "name"]))))
    (testing "an effect: its receipt, no body"
      (let [e (first (get t "effects"))]
        (is (every? #{"effect" "resource" "decision" "by" "idempotency" "digest" "ms" "error"} (keys e)))
        (is (= "fs/write" (get e "effect")))))))

(deftest absent-values-are-null-not-missing
  (let [bare (-> attempt
                 (update :attempt/environment dissoc :environment/metadata)
                 (update-in [:attempt/receipt :attempt/metrics] dissoc :inputs-id :judge-spend))
        t (with-redefs [chat-context/load-messages (fn [_ _] [])
                        grounds/effect-log (fn [_ _] nil)]
            (j/read-value (j/write-value-as-string (trajectory/trajectory {} bare))))]
    (is (contains? t "bundle"))
    (is (nil? (get t "bundle")))
    (is (nil? (get t "inputs-id")) "a deterministic program has none")
    (is (nil? (get t "judge-spend")) "nothing was judged by a model")
    (is (= [] (get t "messages") (get t "effects")))))
