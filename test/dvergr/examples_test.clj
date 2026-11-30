(ns dvergr.examples-test
  "The standalone examples (`examples/`, the `:examples` alias) load and run:
   each scenario's `run` against its own room and world, checked for the
   behavior it demonstrates, under one deadline. The examples are not on the
   test classpath; they load from their files (the suite runs from the
   repository root)."
  (:require [clojure.test :refer [deftest is testing]]))

(def ^:private deadline-ms 60000)

(defn- run-example
  "Load `examples/<file>` and call its `sym` (a var of the example's
   namespace) with `args`, within the deadline: its value, or ::timeout."
  [file sym & args]
  (load-file (str "examples/" file))
  (let [f (resolve sym)
        run (future (apply f args))]
    (deref run deadline-ms ::timeout)))

(deftest the-auditor-sees-escalations-through-its-tag-subscription
  (let [{:keys [seen escalations inboxed] :as result}
        (run-example "scenario_auditor.clj" 'scenario-auditor/run)]
    (is (not= ::timeout result))
    (is (= 2 escalations))
    (is (= 1 inboxed))
    (is (= #{[:worker-a :manager false] [:worker-b :manager false]}
           (into #{} (comp (filter #(= :escalation/budget (:type %)))
                           (map (juxt :from :to :as-inbox)))
                 seen))
        "the escalations are addressed elsewhere: only the tag subscription delivers them")))

(deftest an-escalation-is-answered-by-a-bus-level-reader
  (let [{:keys [budget log] :as result}
        (run-example "scenario_manager_escalation.clj" 'scenario-manager-escalation/run)
        types (mapv (juxt :from :to :type) log)]
    (is (not= ::timeout result))
    (is (= 70 budget) "50, less 40, raised by 100, less 40")
    (is (some #{[:alice nil :escalation/budget]} types))
    (is (some #{[:policy-bot :alice :directive/raise-budget]} types))
    (is (= 2 (count (filter #(and (= :alice (:from %)) (= :user (:to %))) log))))))

(deftest the-audit-reader-is-lossless-and-the-ui-reader-keeps-the-latest
  (let [n 50
        {:keys [audit ui log-size] :as result}
        (run-example "scenario_streaming_partial.clj" 'scenario-streaming-partial/run n)]
    (is (not= ::timeout result))
    (is (= (range n) audit) "every token, in order")
    (is (= (dec n) (peek ui)) "the latest-value projection ends at the newest token")
    (is (and (seq ui) (apply < ui)) "it only ever moves forward")
    (is (<= (count ui) n))
    (is (= n log-size))))

(deftest humans-and-agents-demos-run
  (load-file "examples/humans_and_agents.clj")
  (let [demo #(deref (future ((resolve %))) deadline-ms ::timeout)]
    (testing "addressed replies reach each human"
      (let [{:keys [alice-received bob-received]} (demo 'humans-and-agents/demo-1-humans-and-agents)]
        (is (= [{:from :sage :content "The weather is fine." :notification nil}] alice-received))
        (is (= [{:from :sage :content "Cardinality is 3." :notification nil}] bob-received))))
    (testing "a background task notifies"
      (let [received (demo 'humans-and-agents/demo-2-background-with-notification)]
        (is (= [:task-complete] (keep :notification received)))))
    (testing "a proposal from a fork merges"
      (let [{:keys [proposal-note pending-before parent-log-size]} (demo 'humans-and-agents/demo-3-propose-accept)]
        (is (= "Proposed: add :feature/x with default {}" proposal-note))
        (is (= 1 pending-before))
        (is (pos? parent-log-size))))
    (testing "a discarded fork leaves the parent's log"
      (let [{:keys [proposal-note log-before parent-log-size]} (demo 'humans-and-agents/demo-4-propose-reject)]
        (is (= "Proposed: rename :feature/x to :feature/y" proposal-note))
        (is (= log-before parent-log-size))))
    (testing "a :ctx fork's store write reaches the parent only on merge"
      (let [{:keys [parent-notes-before parent-notes-after]} (demo 'humans-and-agents/demo-5-substrate-fork)]
        (is (= 0 parent-notes-before))
        (is (= 1 parent-notes-after))))))
