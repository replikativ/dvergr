(ns dvergr.sandbox.uri-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.sandbox :as sandbox]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.agent.room-context :as room-context]
            [dvergr.chat.context :as cc]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.room.store.memory :as memory]
            [org.replikativ.spindel.core :as spindel]
            [sci.core :as sci]))

(def references
  [["feed.xml" "https://example.org/blog/feed.xml"]
   ["../feed.xml" "https://example.org/feed.xml"]
   ["/feed.xml" "https://example.org/feed.xml"]
   ["//feeds.example.net/rss" "https://feeds.example.net/rss"]
   ["https://elsewhere.example/rss?q=1" "https://elsewhere.example/rss?q=1"]
   ["./rss?q=1" "https://example.org/blog/rss?q=1"]])

(defn check-uri [interpreter runtime]
  (doseq [[reference expected] references]
    (let [r (sandbox/eval-code
             interpreter
             (str "(str (.resolve (java.net.URI. \"https://example.org/blog/\") "
                  (pr-str reference) "))")
             :execution-context runtime)]
      (is (:success r))
      (is (= expected (:value r))))))

(deftest uri-in-session-and-managed-world
  (let [runtime (rctx/world)]
    (try
      (testing "ordinary session uses the same class surface"
        (check-uri (sandbox/fork-for-session runtime) runtime))
      (finally (spindel/release-world! runtime))))
  (testing "an agent's working context, and its :ctx fork (the real fork path)"
    (let [room (d/make-room {:id (keyword (str "uri-room-" (random-uuid))) :ctx (rctx/world)
                             :store (memory/make)})]
      (try
        (binding [spindel/*world* (:ctx room)]
          (d/join room (llm/llm-agent {:id :agent :spec {:provider :mock :model "mock"}
                                       :run-turn-fn (fn [_ _] :complete)})))
        (let [working (room-context/ensure-ctx! room :agent {:budget-dollars 1.0})
              interpreter (cc/sci-context-in working (:ctx room))]
          (check-uri interpreter (:ctx room))
          (is (:success (sandbox/eval-code
                         interpreter
                         "(def location (atom (java.net.URI. \"https://example.org/blog/\")))"
                         :execution-context (:ctx room))))
          (let [fork (d/fork-room room {:isolation :ctx})
                child-sci (cc/sci-context-in (room-context/lookup (:id fork) :agent) (:ctx fork))]
            (check-uri child-sci (:ctx fork))
            (is (= "https://example.org/blog/feed.xml"
                   (:value (sandbox/eval-code
                            child-sci
                            "(swap! location #(.resolve % \"feed.xml\")) (str @location)"
                            :execution-context (:ctx fork)))))
            (is (= "https://example.org/blog/"
                   (:value (sandbox/eval-code interpreter "(str @location)"
                                              :execution-context (:ctx room)))))
            (d/discard fork)))
        (finally (d/close-room! room))))))

(deftest uri-does-not-enable-url-or-jvm-authority
  (let [runtime (rctx/world)
        ref (sandbox/register-interpreter! runtime)
        interpreter (sandbox/sci-context-in runtime ref)]
    (try
      (sandbox/setup-agent-namespaces! interpreter runtime)
      ;; Harmless probes: no network requests or process operations performed.
      (doseq [form ["(java.net.URL. \"https://example.invalid\")"
                    "(.toURL (java.net.URI. \"https://example.invalid\"))"
                    "(.getProtocol (.toURL (java.net.URI. \"https://example.invalid\")))"
                    "(System/getProperty \"java.version\")"
                    "(Class/forName \"java.lang.System\")"]]
        (is (false? (:success (sandbox/eval-code interpreter form
                                                 :execution-context runtime))) form))
      (finally (spindel/release-world! runtime)))))
