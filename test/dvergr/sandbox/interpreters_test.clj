(ns dvergr.sandbox.interpreters-test
  "The interpreter registry (port step 6b, option A): which interpreter a
   world runs an agent's code in, who owns it, when it is retired."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [org.replikativ.spindel.v2.core :as v2]
            [org.replikativ.spindel.v2.sci :as v2sci]
            [sci.core :as sci]))

(def ^:private prelude
  "(require '[org.replikativ.spindel.v2.core :refer [task await]]) ")

(defn- ev [w interpreter source]
  (v2sci/eval-string w interpreter (str prelude source)))

(defn- wait-until [f]
  (loop [n 0] (cond (f) true (> n 400) false :else (do (Thread/sleep 5) (recur (inc n))))))

(defn- retired? [interpreter]
  (try (sci/eval-string* interpreter "1") false
       (catch Throwable _ true)))

(deftest own-is-exact-resolve-reads-through-to-the-nearest-ancestor
  (let [w (rctx/world)
        managed (rctx/fork-world! w)
        unmanaged (v2/fork! w)
        fresh (rctx/world)
        p (interpreters/register! (sandbox/create-interpreter) w)
        k (interpreters/key-of p)]
    (try
      (is (identical? p (interpreters/own k w)))
      (is (nil? (interpreters/own k managed)) "a fork has no interpreter of its own until one is registered")
      (is (identical? p (interpreters/resolve k managed p)) "a managed fork reads through")
      (is (identical? p (interpreters/resolve k unmanaged p)) "an unmanaged fork reads through (D7)")
      (is (identical? p (interpreters/resolve k fresh p))
          "a world outside the lineage runs the code where it was captured")
      (let [c (interpreters/register! (sci/fork p) managed)]
        (is (identical? c (interpreters/own k managed)))
        (is (identical? c (interpreters/resolve k managed p)) "its own interpreter, once it has one")
        (is (identical? p (interpreters/resolve k w c)) "the parent keeps its own"))
      (finally
        (doseq [x [unmanaged managed fresh w]] (v2/release-world! x))))))

(deftest a-parked-task-resumes-against-the-interpreter-of-its-world
  ;; R4 through the registry: one parked SCI task, resumed in its world and
  ;; in a fork that has its own interpreter, against two diverging heaps
  (let [w (rctx/world)
        d (binding [v2/*world* w] (v2/deferred))
        p (interpreters/register! (sandbox/create-interpreter) w)
        _ (sci/intern p (sci/create-ns 'user nil) 'd d)
        t (ev w p "(def seen (atom [])) (task (let [x (await d)] (swap! seen conj x) @seen))")
        child (rctx/fork-world! w)
        c (interpreters/register! (sci/fork p) child)]
    (try
      (v2/deliver! (v2/in-world child d) :child)
      (v2/deliver! d :parent)
      (is (= [:child] (v2/value (v2/in-world child t) 2000 ::timeout)))
      (is (= [:parent] (v2/value t 2000 ::timeout)))
      (is (= [:child] (sci/eval-string* c "@seen")))
      (is (= [:parent] (sci/eval-string* p "@seen")))
      (finally
        (v2/release-world! child)
        (v2/release-world! w)))))

(deftest release-retires-and-a-released-interpreter-refuses-to-resume
  (let [w (rctx/world)
        d (binding [v2/*world* w] (v2/deferred))
        p (interpreters/register! (sandbox/create-interpreter) w)
        k (interpreters/key-of p)
        _ (sci/intern p (sci/create-ns 'user nil) 'd d)
        t (ev w p "(task (await d))")]
    (try
      (is (identical? p (interpreters/release! k w)))
      (is (nil? (interpreters/own k w)))
      (is (retired? p))
      (v2/deliver! d :late)
      (is (= ::v2sci/no-interpreter
             (try (v2/value t 2000 ::timeout) (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
          "the parked task fails instead of running against a released heap")
      (finally (v2/release-world! w)))))

(deftest an-interpreter-is-retired-with-its-world
  (let [w (rctx/world)
        p (interpreters/register! (sandbox/create-interpreter) w)
        k (interpreters/key-of p)]
    (v2/release-world! w)
    (is (not= ::timeout (v2/await-complete w 2000 ::timeout)))
    (is (wait-until #(nil? (interpreters/own k w))))
    (is (retired? p))))

(deftest a-refused-merge-restart-keeps-the-forks-interpreter
  ;; R2/F5: the interpreter belongs to the fork room's world and its working
  ;; context, not to the runtime the stop cancels and the restart rebuilds
  (let [parent (d/room (keyword (str "interp-restart-" (random-uuid))) (rctx/world))
        fork (d/fork-room parent {:isolation :ctx})
        p (interpreters/register! (sandbox/create-interpreter) (:ctx fork))
        k (interpreters/key-of p)]
    (try
      (sci/eval-string* p "(def kept 42)")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused for the test"
                            (d/merge-room parent fork {:precheck #(throw (ex-info "refused for the test" {}))})))
      (is (identical? p (interpreters/own k (:ctx fork))) "still registered after the restart")
      (is (= 42 (sci/eval-string* p "kept")) "and its heap survived")
      (d/discard fork)
      (is (wait-until #(nil? (interpreters/own k (:ctx fork)))) "retired with the discarded fork's world")
      (is (retired? p))
      (finally
        (when-not (d/room-closed? fork) (d/discard fork))
        (d/close-room! parent)))))
