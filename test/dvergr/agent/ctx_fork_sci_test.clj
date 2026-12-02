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
            [org.replikativ.spindel.core :as spindel]
            [sci.core :as sci]))

(defn- room [id]
  (d/make-room {:id (keyword (str (name id) "-" (random-uuid))) :slug (name id)
                :ctx (rctx/world) :store (memory/make)}))

(defn- with-agent
  "A room with one SCI participant `:agent` and its working context."
  [id opts f]
  (let [r (room id)]
    (try
      (binding [spindel/*world* (:ctx r)]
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
        (ev child-i (:ctx fork) "(require '[org.replikativ.spindel.core :refer [task sleep]])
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
        (let [fork (binding [spindel/*world* (:ctx r)] (dvergr.room.registry/lookup (:id view)))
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

(deftest a-refused-merge-restarts-the-fork-and-keeps-its-heap
  ;; R2: F5 stops the fork's runtime for the merge, the precheck refuses, the
  ;; runtime restarts; the heap is the world's and the working context's
  (with-agent :fork-f5 {}
    (fn [r _working _parent-i]
      (let [fork (d/fork-room r {:isolation :ctx})
            child-i #(cc/sci-context-in (room-context/lookup (:id fork) :agent) (:ctx fork))]
        (ev (child-i) (:ctx fork) "(def mine :child-def)")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused for the test"
                              (d/merge-room r fork {:precheck #(throw (ex-info "refused for the test" {}))})))
        (is (= :child-def (ev (child-i) (:ctx fork) "mine")))
        (d/discard fork)))))

(deftest an-inherited-background-task-runs-against-the-child-heap
  ;; R4: a parent task the fork inherited resumes in the child's interpreter
  (with-agent :fork-r4 {}
    (fn [r _working parent-i]
      (ev parent-i (:ctx r) "(require '[org.replikativ.spindel.core :refer [task sleep]])
                             (def ticks (atom 0)) (def bg (task (loop [] (sleep 20) (swap! ticks inc) (recur)))) :ok")
      (Thread/sleep 200)
      (let [fork (d/fork-room r {:isolation :ctx})
            child-i (cc/sci-context-in (room-context/lookup (:id fork) :agent) (:ctx fork))]
        (spindel/cancel-task! (ev parent-i (:ctx r) "bg"))
        (Thread/sleep 200)
        (let [p1 (ev parent-i (:ctx r) "@ticks") c1 (ev child-i (:ctx fork) "@ticks")]
          (Thread/sleep 300)
          (is (= p1 (ev parent-i (:ctx r) "@ticks")) "the parent's task stopped: its heap stays")
          (is (< c1 (ev child-i (:ctx fork) "@ticks")) "the child's copy ticks in the child heap"))
        (d/discard fork)))))

(deftest the-mailbox-in-a-fork-is-the-forks
  (with-agent :fork-mail {}
    (fn [r _working parent-i]
      ((requiring-resolve 'dvergr.test-support/register-datahike!) (:ctx r) "mail" :mail)
      (sandbox/setup-agent-namespaces! parent-i (:ctx r) :room-id (:id r))
      (let [fork (d/fork-room r {:isolation :ctx})
            child-i (cc/sci-context-in (room-context/lookup (:id fork) :agent) (:ctx fork))
            q "(count (datahike.api/q '[:find ?t :where [_ :datum/text ?t]] @(dvergr.mail/inbox)))"]
        (ev child-i (:ctx fork) "(datahike.api/transact (dvergr.mail/inbox) [{:datum/text \"in-fork\"}])")
        (is (= 1 (ev child-i (:ctx fork) q)) "the fork's mailbox has the write")
        (is (= 0 (ev parent-i (:ctx r) q)) "the parent's does not")
        (d/discard fork)))))
