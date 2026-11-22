(ns dvergr.agent.ctx-fork-sci-test
  "`:ctx` forks of rooms with SCI participants (port step 6d): the forked
   heap, its lifetime, merge and discard, the agent's own forks, F5."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.room-context :as room-context]
            [dvergr.chat.context :as cc]
            [dvergr.discourse :as d]
            [dvergr.discourse.llm :as llm]
            [dvergr.room.registry]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [org.replikativ.spindel.v2.core :as v2]
            [sci.core :as sci]))

(defn- room [id]
  (d/make-room {:id (keyword (str (name id) "-" (random-uuid))) :slug (name id)
                :ctx (rctx/world) :store (memory/make)}))

(defn- with-agent
  "A room with one SCI participant `:agent` and its working context."
  [id opts f]
  (let [r (room id)]
    (try
      (binding [v2/*world* (:ctx r)]
        (d/join r (llm/llm-agent {:id :agent :spec {:provider :mock :model "mock"}
                                  :run-turn-fn (fn [_ _] :complete)})))
      (let [working (room-context/ensure-ctx! r :agent (merge {:budget-dollars 1.0} opts))]
        (f r working (cc/sci-context-in working (:ctx r))))
      (finally (d/close-room! r)))))

(defn- ev [i w code] (let [x (sandbox/eval-code i code :execution-context w :timeout-ms 30000)]
                       (if (:success x) (:value x) [:error (get-in x [:error :message])])))

(deftest a-fork-copies-the-heap-and-each-side-keeps-its-own
  (with-agent :fork-heap {}
    (fn [r working parent-i]
      (ev parent-i (:ctx r) "(def kept (atom [:before]))")
      (let [fork (d/fork-room r {:isolation :ctx})
            child-i (cc/sci-context-in (room-context/lookup (:id fork) :agent) (:ctx fork))]
        (ev parent-i (:ctx r) "(swap! kept conj :parent-after)")
        (is (some? child-i))
        (is (not (identical? parent-i child-i)))
        (is (= [:before] (ev child-i (:ctx fork) "@kept")) "R1: the heap as of the fork")
        (ev child-i (:ctx fork) "(swap! kept conj :child)")
        (is (= [:before :parent-after] (ev parent-i (:ctx r) "@kept")) "then they diverge")
        (testing "merge keeps the parent's heap; the child's interpreter retires"
          (d/merge-room r fork)
          (is (= [:before :parent-after] (ev parent-i (:ctx r) "@kept")))
          (is (nil? (interpreters/own (interpreters/key-of parent-i) (:ctx fork)))))))))

(deftest a-discarded-fork-retires-only-its-interpreter-and-joins-its-tasks
  (with-agent :fork-discard {}
    (fn [r _working parent-i]
      (let [fork (d/fork-room r {:isolation :ctx})
            child-i (cc/sci-context-in (room-context/lookup (:id fork) :agent) (:ctx fork))
            stopped (promise)]
        (sci/intern child-i (sci/create-ns 'user nil) 'stopped! #(deliver stopped true))
        (ev child-i (:ctx fork) "(require '[org.replikativ.spindel.v2.core :refer [task sleep]])
                                 (def bg (task (try (sleep 60000) (finally (stopped!))))) :ok")
        (d/discard fork)
        (is (true? (deref stopped 5000 false)) "the fork's SCI task was joined (its finally ran)")
        (is (nil? (interpreters/own (interpreters/key-of parent-i) (:ctx fork))) "the child interpreter is gone")
        (is (= 2 (ev parent-i (:ctx r) "(+ 1 1)")) "the parent's still works")))))

(deftest an-agent-forks-its-own-room-from-its-evaluation
  (with-agent :own-fork {}
    (fn [r working parent-i]
      (sandbox/setup-agent-namespaces! parent-i (:ctx r) :room-id (:id r))
      (let [view (ev parent-i (:ctx r) (str "(def mine :parent-def) (dvergr.room/fork! " (pr-str (:id r)) ")"))]
        (is (:fork? view) (pr-str view))
        (let [fork (binding [v2/*world* (:ctx r)] (dvergr.room.registry/lookup (:id view)))
              child-i (cc/sci-context-in (room-context/lookup (:id view) :agent) (:ctx fork))]
          (is (= :parent-def (ev child-i (:ctx fork) "mine")) "the fork's heap has the agent's defs")
          (is (map? (ev parent-i (:ctx r) (str "(dvergr.room/discard! " (pr-str (:id view)) ")")))))))))

(deftest a-forks-foerster-jobs-are-its-own
  (with-agent :fork-foerster {:sandbox #{:foerster/inference}}
    (fn [r _working parent-i]
      (let [sessions @#'dvergr.sandbox.ns.data/foerster-sessions
            fork (d/fork-room r {:isolation :ctx})
            child-i (cc/sci-context-in (room-context/lookup (:id fork) :agent) (:ctx fork))]
        (is (some? (.get sessions (:env parent-i))))
        (is (some? (.get sessions (:env child-i))) "the child interpreter has a job session of its own")
        (d/discard fork)))))
