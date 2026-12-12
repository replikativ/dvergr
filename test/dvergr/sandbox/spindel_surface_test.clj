(ns dvergr.sandbox.spindel-surface-test
  "The spindel coordination surface of agent SCI code on Spindel (port
   step 6c): `sync`, `spindel.comb`, `spindel.sig` and `spindel.work`."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.ns.data :as data-ns]
            [dvergr.sandbox.work :as sandbox-work]
            [org.replikativ.spindel.core :as spindel]
            [sci.core :as sci]))

(def ^:private prelude
  "(require '[org.replikativ.spindel.core :refer [task spin await track take! acquire! sleep]]
            '[sync] '[spindel.comb :as comb] '[spindel.sig :as sig] '[spindel.work :as work]) ")

(defn- with-room* [opts f]
  (let [room (d/make-room {:id (keyword (str "spindel-surface-" (random-uuid))) :ctx (rctx/world)
                           :store (memory/make)})
        i (sandbox/fork-for-session (:ctx room))]
    (try
      (data-ns/add-spindel-extras-ns! i (:ctx room) (merge {:room-id (:id room)
                                                            :room-incarnation (:incarnation room)}
                                                           opts))
      (f room #(let [r (sandbox/eval-code i (str prelude %) :timeout-ms 20000)]
                 (if (:success r) (:value r) [:error (get-in r [:error :message])])))
      (finally (d/close-room! room)))))

(defmacro ^:private with-room [[room ev & [opts]] & body]
  `(with-room* ~opts (fn [~room ~ev] ~@body)))

(deftest sync-primitives-are-v2
  (with-room [_ ev]
    (testing "deferred"
      (is (= 42 (ev "(let [d (sync/deferred)] (sync/deliver! d 42) @(task (await d)))")))
      (is (= 7 (ev "(let [d (sync/deferred) t (task (await d))] (sync/deliver! d 7) @t)"))))
    (testing "mailbox"
      (is (= [1 2] (ev "(let [mb (sync/mailbox {:capacity 2})] (sync/post! mb 1) (sync/post! mb 2) @(task [(take! mb) (take! mb)]))"))))
    (testing "semaphore"
      (is (= [0 1] (ev "(let [s (sync/semaphore 1)] @(task (acquire! s) (let [p (sync/permits s)] (sync/release! s) [p (sync/permits s)])))"))))
    (testing "created in a body"
      (is (= :inner (ev "@(task (let [d (sync/deferred)] (sync/deliver! d :inner) (await d)))"))))))

(deftest combinators-are-v2
  (with-room [_ ev]
    (is (= [1 2] (ev "@(comb/parallel (task 1) (task 2))")))
    (is (= :fast (ev "@(comb/race (task (sleep 2000) :slow) (task :fast))")))
    (is (= :fallback (ev "@(comb/timeout (task (sleep 5000) :late) 50 :fallback)")))
    (is (= :woke (ev "@(comb/timer 10 :woke)")))))

(deftest signals-are-v2
  (with-room [_ ev]
    (is (= [2 20] (ev "(let [s (sig/signal 1) doubled (spin (* 2 (sig/value (track s))))]
                         (let [a @doubled] (sig/write! s 10) [a @doubled]))")))))

(deftest work-serial-runs-in-order-and-completes
  (with-room [_ ev]
    (let [r (ev "(let [seen (atom [])
                       c (work/serial (fn [v] (work/task (swap! seen conj v) v)))]
                   @(task (work/submit! c :first :first)
                          (work/submit! c :second :second)
                          (work/close! c)
                          (await (work/completion c))
                          {:seen @seen :controller-map? (map? c) :state (work/snapshot c)}))")]
      (is (= [:first :second] (:seen r)) (pr-str r))
      (is (false? (:controller-map? r)))
      (is (= 0 (get-in r [:state :work/active])))
      (is (= 0 (get-in r [:state :work/queued])))
      (is (true? (get-in r [:state :terminal?]))))))

(deftest work-strategies
  (with-room [_ ev]
    (testing "latest cancels the running item and runs the newest"
      (is (= {:ran [:newest] :cancelled 1}
             (ev "(let [ran (atom [])
                        c (work/latest (fn [v] (task (sleep (if (= v :first) 5000 1)) (swap! ran conj v))))]
                    (work/submit! c :first)
                    @(task (sleep 100))
                    (work/submit! c :newest)
                    (work/close! c)
                    @(work/completion c)
                    {:ran @ran :cancelled (:work/cancelled (work/snapshot c))})"))))
    (testing "busy drops values while an item runs"
      (is (= {:ran [:a] :dropped 1}
             (ev "(let [ran (atom [])
                        c (work/busy (fn [v] (task (sleep 200) (swap! ran conj v))))]
                    (work/submit! c :a)
                    @(task (sleep 50))
                    (work/submit! c :b)
                    (work/close! c)
                    @(work/completion c)
                    {:ran @ran :dropped (:work/dropped (work/snapshot c))})"))))
    (testing "parallel runs up to its concurrency"
      (is (= 3 (ev "(let [active (atom 0) peak (atom 0)
                          c (work/parallel {:concurrency 3}
                                           (fn [_] (task (swap! active inc) (swap! peak max @active)
                                                         (sleep 100) (swap! active dec))))]
                      (doseq [i (range 6)] (work/submit! c i))
                      (work/close! c)
                      @(work/completion c)
                      @peak)"))))
    (testing "cancel! stops running items"
      (is (= {:terminal? true :cleanup true}
             (ev "(let [cleanup (atom false)
                        c (work/serial (fn [_] (task (try (sleep 60000) (finally (reset! cleanup true))))))]
                    (work/submit! c :x)
                    @(task (sleep 50))
                    (work/cancel! c)
                    @(work/completion c)
                    {:terminal? (:terminal? (work/snapshot c)) :cleanup @cleanup})"))))))

(deftest work-ceilings-and-unported-taps
  (with-room [_ ev {:ceiling {:controllers 1 :concurrency 2 :capacity 4 :ingress-capacity 4 :event-taps 1}}]
    (let [r (ev "(let [too-wide (try (work/parallel {:concurrency 3} (fn [x] (work/task x))) :not-rejected
                                     (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))
                       c (work/serial (fn [x] (work/task x)))
                       second-controller (try (work/serial (fn [x] (work/task x))) :not-rejected
                                              (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))
                       taps (try (work/events c) :not-rejected
                                 (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))]
                   (work/close! c)
                   {:too-wide too-wide :second-controller second-controller :taps taps})")]
      (is (= {:too-wide :dvergr.sandbox.work/ceiling-exceeded
              :second-controller :dvergr.sandbox.work/ceiling-exceeded
              :taps :dvergr.sandbox.work/not-ported}
             r)))))

(deftest a-controller-is-a-host-operation
  (with-room [_ ev]
    (is (re-find #"host operation" (str (ev "@(task (work/serial (fn [x] x)))"))))))

(deftest room-teardown-cancels-and-joins-room-work
  (let [room (d/make-room {:id (keyword (str "spindel-surface-teardown-" (random-uuid))) :ctx (rctx/world)
                           :store (memory/make)})
        fork (d/fork-room room {:isolation :ctx})
        i (sandbox/fork-for-session (:ctx fork))
        cleaned (promise)]
    (try
      (data-ns/add-spindel-extras-ns! i (:ctx fork) {:room-id (:id fork) :room-incarnation (:incarnation fork)})
      (sci/intern i (sci/create-ns 'user nil) 'cleaned! #(deliver cleaned true))
      (let [r (sandbox/eval-code i (str prelude
                                        "(def started (sync/deferred))
                                         (def c (work/serial (fn [_] (task (try (sync/deliver! started true) (await (sync/deferred))
                                                                                (finally (cleaned!)))))))
                                         (work/submit! c :job)
                                         @(task (await started))
                                         c"))]
        (is (:success r) (pr-str (:error r)))
        (d/discard fork)
        (is (true? (deref cleaned 0 false)) "the item's finally ran before the discard returned")
        (is (true? (:terminal? (sandbox-work/snapshot (:value r))))))
      (finally
        (d/close-room! room)))))

(deftest the-sci-work-wrapper-refuses-computations-before-demand
  (with-room [_ ev]
    (is (= [false 0 1]
           (ev "(let [ran? (atom false)
                      c (work/serial (fn [_] (spin (reset! ran? true))))]
                  (work/submit! c :job)
                  (work/close! c)
                  @(work/completion c)
                  [@ran? (:work/completed (work/snapshot c)) (:work/failed (work/snapshot c))])")))))

;; review 6c (probes R-C, R-E): agent fns a combinator calls run in SCI
;; bodies, under the slice budget (Z#80) and the interpreter resolver

(deftest agent-fns-run-under-the-slice-budget
  (binding [sandbox/*slice-budget-ms* 500]
    (with-room [_ ev]
      (testing "a looping work fn is aborted at its budget and fails its item"
        (let [t0 (System/nanoTime)
              r (ev "(let [c (work/serial (fn [_] (loop [n 0] (if (< n 3000000000) (recur (inc n)) n))))]
                       (work/submit! c 1) (work/close! c) @(work/completion c)
                       (select-keys (work/snapshot c) [:work/completed :work/failed]))")]
          (is (= {:work/completed 0 :work/failed 1} r) (pr-str r))
          (is (< (quot (- (System/nanoTime) t0) 1000000) 5000) "not after the loop's natural end")))
      (testing "absolve of a looping agent fn"
        (is (re-find #"budget" (str (ev "@(comb/absolve (task (fn [] (loop [n 0] (if (< n 3000000000) (recur (inc n)) n)))))"))))))))

;; review 6c (probe R-D): a controller acts only from its room's world

(deftest a-controller-acts-only-from-its-room-world
  (let [room (d/make-room {:id (keyword (str "spindel-surface-owner-" (random-uuid))) :ctx (rctx/world)
                           :store (memory/make)})
        i (sandbox/fork-for-session (:ctx room))
        seen (atom [])
        ev (fn [code & opts] (apply sandbox/eval-code i (str prelude "(require '[infer] '[dist]) " code) opts))]
    (try
      (data-ns/add-spindel-extras-ns! i (:ctx room) {:room-id (:id room) :room-incarnation (:incarnation room)})
      (data-ns/add-inference-ns! i)
      (sci/intern i (sci/create-ns 'user nil) 'saw! #(swap! seen conj %))
      (is (:success (ev "(def c (work/serial (fn [v] (saw! v)))) :ok")))
      (testing "a speculative particle cannot start room work"
        (ev "(count (infer/values @(infer/smc-infer (fn [] (task (work/submit! c :from-particle) (infer/sample (dist/normal 0 1)))) 4)))"
            :timeout-ms 20000)
        (Thread/sleep 300)
        (is (= [] @seen)))
      (testing "a fork of the room's world cannot drive its controller"
        (let [fork (rctx/fork-world! (:ctx room))]
          (try
            (is (re-find #"cannot drive it"
                         (str (get-in (ev "(work/submit! c :from-fork)" :execution-context fork) [:error :message]))))
            (finally (spindel/release-world! fork)))))
      (testing "its own world can"
        (is (:success (ev "(work/submit! c :own) (work/close! c) @(work/completion c) :ok")))
        (is (= [:own] @seen)))
      (finally (d/close-room! room)))))
