(ns dvergr.sandbox.interpreters-test
  "The interpreter registry (port step 6b, option A): which interpreter a
   world runs an agent's code in, who owns it, when it is retired."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.sci :as spindel-sci]
            [sci.core :as sci]))

(def ^:private prelude
  "(require '[org.replikativ.spindel.core :refer [task await sleep]]) ")

(defn- ev [w interpreter source]
  (spindel-sci/eval-string w interpreter (str prelude source)))

(defn- wait-until [f]
  (loop [n 0] (cond (f) true (> n 400) false :else (do (Thread/sleep 5) (recur (inc n))))))

(defn- retired? [interpreter]
  (try (sci/eval-string* interpreter "1") false
       (catch Throwable _ true)))

(deftest own-is-exact-resolve-reads-through-to-the-nearest-ancestor
  (let [w (rctx/world)
        managed (rctx/fork-world! w)
        unmanaged (spindel/fork! w)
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
        (doseq [x [unmanaged managed fresh w]] (spindel/release-world! x))))))

(deftest a-parked-task-resumes-against-the-interpreter-of-its-world
  ;; R4 through the registry: one parked SCI task, resumed in its world and
  ;; in a fork that has its own interpreter, against two diverging heaps
  (let [w (rctx/world)
        d (binding [spindel/*world* w] (spindel/deferred))
        p (interpreters/register! (sandbox/create-interpreter) w)
        _ (sci/intern p (sci/create-ns 'user nil) 'd d)
        t (ev w p "(def seen (atom [])) (task (let [x (await d)] (swap! seen conj x) @seen))")
        child (rctx/fork-world! w)
        c (interpreters/register! (sci/fork p) child)]
    (try
      (spindel/deliver! (spindel/in-world child d) :child)
      (spindel/deliver! d :parent)
      (is (= [:child] (spindel/value (spindel/in-world child t) 2000 ::timeout)))
      (is (= [:parent] (spindel/value t 2000 ::timeout)))
      (is (= [:child] (sci/eval-string* c "@seen")))
      (is (= [:parent] (sci/eval-string* p "@seen")))
      (finally
        (spindel/release-world! child)
        (spindel/release-world! w)))))

(deftest release-retires-and-a-released-interpreter-refuses-to-resume
  (let [w (rctx/world)
        d (binding [spindel/*world* w] (spindel/deferred))
        p (interpreters/register! (sandbox/create-interpreter) w)
        k (interpreters/key-of p)
        _ (sci/intern p (sci/create-ns 'user nil) 'd d)
        t (ev w p "(task (await d))")]
    (try
      (is (identical? p (interpreters/release! k w)))
      (is (nil? (interpreters/own k w)))
      (is (wait-until #(retired? p)))
      (spindel/deliver! d :late)
      (is (= ::spindel-sci/no-interpreter
             (try (spindel/value t 2000 ::timeout) (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
          "the parked task fails instead of running against a released heap")
      (finally (spindel/release-world! w)))))

(deftest an-interpreter-is-retired-with-its-world
  (let [w (rctx/world)
        p (interpreters/register! (sandbox/create-interpreter) w)
        k (interpreters/key-of p)]
    (spindel/release-world! w)
    (is (not= ::timeout (spindel/await-complete w 2000 ::timeout)))
    (is (wait-until #(nil? (interpreters/own k w))))
    (is (wait-until #(retired? p)))))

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
      (is (wait-until #(retired? p)))
      (finally
        (when-not (d/room-closed? fork) (d/discard fork))
        (d/close-room! parent)))))

;; ---------------------------------------------------------------------------
;; Q-6c-1 (port step 6c): a Run or attempt world is an SCI boundary

(deftest an-sci-boundary-stops-the-read-through
  (let [w (rctx/world)
        run-world (rctx/mark-sci-boundary! (rctx/fork-world! w))
        particle (spindel/fork! run-world)
        p (interpreters/register! (sandbox/create-interpreter) w)
        r (interpreters/register! (sandbox/create-interpreter) run-world)
        k (interpreters/key-of p)]
    (try
      (is (nil? (interpreters/resolve k run-world p)) "the parent's code is refused in the boundary world")
      (is (nil? (interpreters/resolve k particle p)) "and in its unmanaged forks")
      (is (identical? r (interpreters/resolve (interpreters/key-of r) particle r))
          "the boundary world's own code reads through to its particles")
      (finally
        (doseq [x [particle run-world w]] (spindel/release-world! x))))))

(deftest a-top-level-task-inherited-by-a-boundary-world-leaves-the-parent-heap-alone
  ;; probe P1 (port step 6c): without the boundary the copy ticked into the
  ;; parent's heap from the fork
  (let [w (rctx/world)
        p (sandbox/fork-for-session w)]
    (try
      (ev w p "(def hits (atom [])) (def t (task (loop [n 0] (sleep 50) (swap! hits conj n) (recur (inc n)))))")
      (is (wait-until #(seq (ev w p "@hits"))))
      (let [run-world (rctx/mark-sci-boundary! (rctx/fork-world! w))]
        (try
          (Thread/sleep 600)
          (let [hs (ev w p "@hits")]
            (is (seq hs))
            (is (= (count hs) (count (distinct hs))) "no tick ran twice: the copy did not write the parent's heap"))
          (finally (spindel/release-world! run-world))))
      (finally (spindel/release-world! w)))))

(deftest a-run-world-is-an-sci-boundary
  (let [parent (d/make-room {:id (keyword (str "boundary-" (random-uuid))) :ctx (rctx/world)
                             :store ((requiring-resolve 'dvergr.room.store.memory/make))})
        run-world ((requiring-resolve 'dvergr.agent.world/open!) parent (random-uuid) :discard)
        w (:ctx (:work run-world))]
    (try
      (is (contains? (rctx/sci-boundaries w) (rctx/world-token w)))
      (finally
        ((requiring-resolve 'dvergr.agent.world/settle!) run-world :failed)
        (d/close-room! parent)))))

(deftest code-captured-while-an-evaluation-runs-resolves-to-its-interpreter
  ;; SCI binds an `assoc`ed context map while it evaluates; a body created
  ;; then (an inference model a particle runs in a fresh world) captured it
  (let [w (rctx/world)
        fresh (rctx/world)
        p (interpreters/register! (sandbox/create-interpreter) w)
        k (interpreters/key-of p)]
    (try
      (is (identical? p (interpreters/resolve k fresh (assoc p :bindings {}))))
      (is (nil? (interpreters/resolve k fresh (sci/fork p))) "a fork is another interpreter")
      (finally
        (doseq [x [fresh w]] (spindel/release-world! x))))))

;; ---------------------------------------------------------------------------
;; Q-6c-10 (port step 6c): a staged extension install publishes a fork of
;; the world's interpreter in its place

(deftest a-replacement-takes-the-worlds-place-and-retires-the-old-one
  (let [w (rctx/world)
        p (sandbox/fork-for-session w)
        k (interpreters/key-of p)]
    (try
      (ev w p "(def kept 41)")
      (let [staged (sci/fork p)]
        (sci/eval-string* staged "(ns staged.extension) (def installed :yes)")
        (is (identical? staged (interpreters/replace! p staged w)))
        (is (identical? staged (interpreters/own k w)) "the world runs its agent code in the fork now")
        (is (wait-until #(retired? p)) "the old interpreter retires")
        (is (= [41 :yes] (ev w staged "(require '[staged.extension]) [kept staged.extension/installed]"))
            "the heap carried over, the extension is installed")
        (is (thrown? clojure.lang.ExceptionInfo (interpreters/replace! p (sci/fork staged) w))
            "a stale replacement is refused")
        (spindel/release-world! w)
        (is (wait-until #(retired? staged)) "the replacement retires with its world"))
      (finally (spindel/release-world! w)))))

;; ---------------------------------------------------------------------------
;; 6d slice 1: capture leases and off-gate, single-claim retirement

(deftest a-capture-lease-holds-a-heap-through-replacement
  (let [w (rctx/world)
        p (interpreters/register! (sandbox/create-interpreter) w {:policy :copy})
        k (interpreters/key-of p)
        rev (interpreters/entry-rev k w)]
    (try
      (let [lease (random-uuid)]
        (is (= [[k p]] (interpreters/select-and-lease! w lease [[k rev]])))
        (interpreters/replace! p (sci/fork p) w)
        (Thread/sleep 100)
        (is (not (retired? p)) "a leased heap is not retired by its replacement")
        (is (thrown? clojure.lang.ExceptionInfo (interpreters/select-and-lease! w (random-uuid) [[k rev]]))
            "a pin of the replaced revision no longer holds")
        (interpreters/release-lease! lease)
        (is (wait-until #(retired? p)) "retired once the lease is released"))
      (finally (spindel/release-world! w)))))

(deftest racing-drains-retire-a-queued-heap-once
  ;; eight drainers keep draining until the queued heap has left the queue,
  ;; so all of them are draining while its (slow) retirement runs; the
  ;; lease's own drain is deferred to the host executor. Exactly one claim
  ;; retires it.
  (let [w (rctx/world)
        i (interpreters/register! (sandbox/create-interpreter) w)
        k (interpreters/key-of i)
        calls (atom 0)
        retire! sci/retire!
        queued? #(some (fn [r] (identical? i (:interp r))) (vals (:retire @@#'interpreters/registry)))
        start (java.util.concurrent.CountDownLatch. 1)]
    (try
      (with-redefs [sci/retire! (fn [x] (if (identical? x i)
                                          (do (swap! calls inc) (Thread/sleep 50) (retire! x))
                                          (retire! x)))]
        (interpreters/select-and-lease! w :hold [[k (interpreters/entry-rev k w)]])
        (interpreters/release! k w)
        (Thread/sleep 100)
        (is (= 0 @calls) "a leased heap waits in the queue")
        (let [deadline (+ (System/nanoTime) 10000000000)
              racers (doall (for [_ (range 8)]
                              (future (.await start)
                                      (loop []
                                        (interpreters/drain-retirements!)
                                        (when (and (queued?) (< (System/nanoTime) deadline)) (recur))))))]
          (.countDown start)
          (interpreters/release-lease! :hold)
          (run! #(deref % 15000 ::timeout) racers)))
      (is (not (queued?)))
      (is (= 1 @calls) "one claim retired it")
      (is (retired? i))
      (finally (spindel/release-world! w)))))

;; ---------------------------------------------------------------------------
;; 6d slice 1 review: a world's key never waits; revisions never repeat;
;; cleanup runs on the host executor

(deftest a-tokenless-worlds-key-never-waits-for-it
  (let [other (rctx/world)
        w (spindel/world)
        i (sandbox/fork-for-session w)
        k (interpreters/key-of i)]
    (try
      (is (nil? (spindel/host-call! other #(rctx/world-token w)))
          "from another world's item: no token, no host call into w (B7)")
      (spindel/release-world! w)
      (is (not= ::timeout (spindel/await-complete w 5000 ::timeout)))
      (is (nil? (rctx/world-token w)) "a released raw world has no token")
      (is (wait-until #(nil? (interpreters/own k w))) "its completion released its entry")
      (is (wait-until #(not (contains? (:worlds @@#'interpreters/registry) w)))
          "and its completion subscription")
      (is (wait-until #(retired? i)))
      (finally (spindel/release-world! other)))))

(deftest revisions-and-share-generations-never-repeat
  (testing "a revision pin does not hold across release and re-registration"
    (let [w (rctx/world)
          p (interpreters/register! (sandbox/create-interpreter) w {:policy :copy})
          k (interpreters/key-of p)
          rev (interpreters/entry-rev k w)
          q (sci/fork p)]
      (try
        (interpreters/release! k w)
        (interpreters/register! q w {:policy :copy})
        (is (thrown? clojure.lang.ExceptionInfo (interpreters/select-and-lease! w (random-uuid) [[k rev]]))
            "the old pin names the released heap, not its successor")
        (finally (spindel/release-world! w)))))
  (testing "a revoked share stays revoked after release and re-registration"
    (let [p (rctx/world)
          s (sandbox/fork-for-session p {:share-into-forks? true})
          k (interpreters/key-of s)
          c (rctx/fork-world! p)
          t (rctx/world-token c)
          s2 (sci/fork s)]
      (try
        (interpreters/register-batch! t [] (interpreters/share-plan p))
        (is (identical? s (interpreters/resolve k c s)))
        (interpreters/revoke-share! k p)
        (is (nil? (interpreters/resolve k c s)))
        (interpreters/release! k p)
        (interpreters/register! s2 p {:policy :share})
        (is (nil? (interpreters/resolve k c s)) "the old pointer does not reach the new heap")
        (finally
          (interpreters/drop-batch! t)
          (spindel/release-world! c) (spindel/release-world! p)))))
  (testing "a revoked pointer is not inherited"
    (let [p (rctx/world)
          s (sandbox/fork-for-session p {:share-into-forks? true})
          k (interpreters/key-of s)
          c (rctx/fork-world! p)
          t (rctx/world-token c)]
      (try
        (interpreters/register-batch! t [] (interpreters/share-plan p))
        (interpreters/attach-batch! t c)
        (is (= [k] (map first (interpreters/share-plan c))) "a live pointer is inherited")
        (interpreters/revoke-share! k c)
        (is (nil? (interpreters/resolve k c s)) "the revoked pointer refuses where it is held")
        (is (empty? (interpreters/share-plan c)) "and is not inherited")
        (finally
          (spindel/release-world! c) (spindel/release-world! p))))))

(deftest cleanup-runs-on-the-host-executor
  (let [w (rctx/world)
        i (interpreters/register! (sandbox/create-interpreter) w)
        k (interpreters/key-of i)
        retired-on (promise)
        cleaned-on (promise)
        retire! sci/retire!
        owner @@#'interpreters/cleanup-owner]
    (interpreters/set-cleanup-owner! (fn [x] (when (identical? x w) (deliver cleaned-on (.getName (Thread/currentThread))))
                                       (owner x)))
    (try
      (with-redefs [sci/retire! (fn [x] (when (identical? x i) (deliver retired-on (.getName (Thread/currentThread))))
                                  (retire! x))]
        ;; released inside a world item: the retirement is deferred off-gate
        (spindel/host-call! w #(interpreters/release! k w))
        (is (re-find #"^dvergr-host-" (str (deref retired-on 5000 ::timeout)))))
      (interpreters/register! (sandbox/create-interpreter) w)
      (spindel/release-world! w)
      (is (re-find #"^dvergr-host-" (str (deref cleaned-on 5000 ::timeout)))
          "a world's completion cleanup is host work, not the engine timer's")
      (finally
        (interpreters/set-cleanup-owner! owner)
        (spindel/release-world! w)))))

(deftest a-release-from-any-thread-retires-on-the-host-executor
  ;; also off every gate (an engine callback thread holds none): the
  ;; releasing thread never runs `sci/retire!`
  (let [w (rctx/world)
        i (interpreters/register! (sandbox/create-interpreter) w)
        k (interpreters/key-of i)
        retired-on (promise)
        retire! sci/retire!]
    (try
      (with-redefs [sci/retire! (fn [x] (when (identical? x i) (deliver retired-on (Thread/currentThread)))
                                  (retire! x))]
        (interpreters/release! k w)
        (let [t (deref retired-on 5000 ::timeout)]
          (is (not (identical? (Thread/currentThread) t)) "not on the releasing thread")
          (is (re-find #"^dvergr-host-" (str (when (instance? Thread t) (.getName ^Thread t)))))))
      (finally (spindel/release-world! w)))))

(deftest watching-a-completed-world-leaves-no-subscription
  ;; a complete world's completion fires at once; here the subscription
  ;; returns only after that cleanup ran, which removed the world's slot
  (let [w (rctx/world)
        wk (rctx/world-token w)
        cleaned (promise)
        owner @@#'interpreters/cleanup-owner
        on-complete spindel/on-complete]
    (spindel/release-world! w)
    (is (not= ::timeout (spindel/await-complete w 5000 ::timeout)))
    (interpreters/set-cleanup-owner! (fn [x] (owner x) (when (identical? x w) (deliver cleaned true))))
    (try
      (let [i (with-redefs [spindel/on-complete (fn [x cb]
                                                  (let [withdraw (on-complete x cb)]
                                                    (when (identical? x w) (deref cleaned 5000 nil))
                                                    withdraw))]
                (interpreters/register! (sandbox/create-interpreter) w))]
        (is (true? (deref cleaned 0 false)) "the completion cleanup ran during the subscription")
        (is (nil? (interpreters/own (interpreters/key-of i) w)) "it released the entry")
        (is (not (contains? (:worlds @@#'interpreters/registry) wk)) "and left no subscription behind"))
      (finally (interpreters/set-cleanup-owner! owner)))))

(deftest resolve-refuses-where-the-lineage-is-unknown
  ;; never the captured interpreter for a lineage that cannot be read here
  (let [w (rctx/world)
        other (rctx/world)
        foreign (spindel/fork! w)
        p (interpreters/register! (sandbox/create-interpreter) w)
        k (interpreters/key-of p)]
    (try
      (is (identical? p (interpreters/resolve k foreign p)) "read from a host thread: the ancestor's")
      (is (nil? (spindel/host-call! other #(interpreters/resolve k foreign p)))
          "unknown from another world's item: refused")
      (finally (run! spindel/release-world! [foreign other w])))))
