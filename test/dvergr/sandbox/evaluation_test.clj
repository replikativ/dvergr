(ns dvergr.sandbox.evaluation-test
  "`clojure_eval`'s evaluation (K4): inline host
   work of the caller's task, in the room's world, with a deadline and a
   cancellation that stop the work it awaits."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.process :as proc]
            [dvergr.chat.context :as cc]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox :as sandbox]
            [dvergr.tools :as tools]
            [org.replikativ.spindel.core :as spindel]
            [org.replikativ.spindel.host :as host]
            [sci.core :as sci]))

(def ^:private prelude
  "(require '[org.replikativ.spindel.core :refer [task await sleep]]) ")

(defn- ev [interpreter code & opts]
  (apply sandbox/eval-code interpreter (str prelude code) opts))

(defmacro with-interpreter [[w i] & body]
  `(let [~w (rctx/world)
         ~i (sandbox/fork-for-session ~w)]
     (try ~@body
          (finally (spindel/release-world! ~w)))))

(defn- outcome [h]
  (try [:value (spindel/value h 2000 ::timeout)]
       (catch clojure.lang.ExceptionInfo e
         (if (spindel/cancelled? e) [:cancelled] [:failed (ex-message e)]))))

(deftest code-acts-in-the-interpreters-world
  (with-interpreter [w i]
    (is (= {:value 3 :success true} (select-keys (ev i "@(task (+ 1 2))") [:value :success])))
    (is (= 5 (:value (ev i "@(task (await (task 5)))"))))
    (let [h (:value (ev i "(task (sleep 5) :background)"))]
      (is (= [:value :background] (outcome h)) "a task the code starts runs in the room's world"))))

(deftest retired-spellings-fail-before-any-form-runs
  (with-interpreter [_ i]
    (doseq [[code use] [["(require '[org.replikativ.spindel.spin.cps :refer [spin]]) @(spin 1)"
                         "org.replikativ.spindel.core/task"]
                        ["@(org.replikativ.spindel.effects.await/await 1)"
                         "org.replikativ.spindel.core/await"]
                        ["@(spindel.comb/sleep 5 :woke)" "spindel.comb/timer"]
                        ["(require '[spindel.comb :as c]) @(c/sleep 5 :woke)" "spindel.comb/timer"]
                        ["(require '[spindel.comb :refer [timeout sleep]]) @(sleep 5)" "spindel.comb/timer"]]]
      (let [r (sandbox/eval-code i (str "(def ran :yes) " code))]
        (is (false? (:success r)) code)
        (is (str/includes? (get-in r [:error :message]) (str "use " use)) code)
        (is (nil? (:value (sandbox/eval-code i "(resolve 'ran)")))
            (str "nothing of the program ran: " code))))
    (testing "the check reads long literals (a regex recursing per character would overflow)"
      (let [text (apply str (repeat 20000 "x\"\n"))]
        (is (= (count text) (:value (sandbox/eval-code i (str "(count " (pr-str text) ")")))))))
    (sandbox/eval-code i "(def ran :yes) :current")
    (is (some? (:value (sandbox/eval-code i "(resolve 'ran)"))) "the probe sees a definition that ran")))

(deftest a-deadline-stops-the-task-the-code-awaits
  (with-interpreter [w i]
    (let [r (ev i "(def unwound (atom false))
                   (def t (task (try (sleep 60000) (finally (reset! unwound true)))))
                   @t" :timeout-ms 1500)
          h (:value (ev i "t"))]
      (is (= "TimeoutException" (get-in r [:error :type])) (pr-str r))
      (is (true? (:partial? r)))
      (is (= [:cancelled] (outcome h)) "the awaited task was cancelled")
      (is (true? (:value (ev i "@unwound"))) "and unwound"))))

(deftest a-cancel-stops-the-task-the-code-awaits
  (with-interpreter [w i]
    ;; Reading an in-progress SCI def can see an unbound var. Wait for
    ;; the host to subscribe to this exact task before requesting cancellation.
    (let [target (atom nil)
          waiting (promise)
          cancel? (atom false)
          subscribe spindel/value-async]
      (sci/intern i (sci/create-ns 'user nil) 'remember #(reset! target %))
      (with-redefs [spindel/value-async
                    (fn [h callback]
                      (let [withdraw (subscribe h callback)]
                        (when (identical? h @target) (deliver waiting true))
                        withdraw))]
        (let [f (future (ev i "(def t (task (sleep 60000))) (remember t) @t"
                            :cancel? #(deref cancel?)))]
          (is (true? (deref waiting 5000 false)))
          (reset! cancel? true)
          (let [r (deref f 5000 ::stuck)]
            (is (= "CancellationException" (get-in r [:error :type])) (pr-str r))
            (is (= [:cancelled] (some-> @target outcome)))))))))

(deftest an-interrupted-evaluation-stays-interrupted-and-cancels-what-it-awaits
  ;; the caller's task was cancelled (its offload interrupted): the
  ;; evaluation ends with the interruption, also when the code catches it
  (with-interpreter [w i]
    (let [started (promise)
          thread (promise)
          _ (sci/intern i (sci/create-ns 'user nil) 'started #(deliver started true))
          f (future (deliver thread (Thread/currentThread))
                    (try (ev i "(defn g [] 1)
                                (def t (task (sleep 60000)))
                                (try (do (started) @t) (catch Exception _ :swallowed))
                                (loop [] (g) (recur))")
                         (catch InterruptedException _ :interrupted)))]
      (is (true? (deref started 5000 false)))
      (Thread/sleep 50)
      (.interrupt ^Thread @thread)
      (is (= :interrupted (deref f 5000 ::stuck)))
      (is (= [:cancelled] (outcome (:value (ev i "t"))))))))

(deftest a-detached-task-outlives-the-evaluation
  (with-interpreter [w i]
    (let [r (ev i "(def bg (task (sleep 200) :done)) :returned" :timeout-ms 5000)]
      (is (= :returned (:value r)))
      (is (= [:value :done] (outcome (:value (ev i "bg"))))))))

(deftest a-deadline-stops-a-loop-and-a-blocking-host-call
  (with-interpreter [w i]
    (sci/add-namespace! i 'host {'block (fn [] (Thread/sleep 60000))})
    (let [t0 (System/nanoTime)
          r (ev i "(defn f [] 1) (loop [] (f) (recur))" :timeout-ms 200)]
      (is (= "TimeoutException" (get-in r [:error :type])) (pr-str r))
      (is (< (- (System/nanoTime) t0) 5e9)))
    (let [t0 (System/nanoTime)
          r (ev i "(host/block)" :timeout-ms 200)]
      (is (= "TimeoutException" (get-in r [:error :type])) (pr-str r))
      (is (< (- (System/nanoTime) t0) 5e9) "the owned timer interrupted the host call")
      (is (not (.isInterrupted (Thread/currentThread))) "its interrupt does not leak to the caller"))))

(deftest evaluation-is-refused-inside-a-body
  (with-interpreter [w i]
    (let [t (spindel/with-world w (spindel/task (sandbox/eval-code i "1")))]
      (is (re-find #"host work" (second (outcome t)))))))

(deftest result-maps-keep-their-shape
  (let [interpreter (sandbox/create-base-ctx)]
    (doseq [options [[] [:timeout-ms 30000]]]
      (is (= {:value 42 :stdout "" :stderr "" :success true}
             (dissoc (apply sandbox/eval-code interpreter "(+ 20 22)" options) :meter)))
      (is (= {:value "42" :stdout "" :stderr "" :success true}
             (dissoc (apply sandbox/eval-code interpreter "(+ 20 22)" (concat options [:realize? true])) :meter))))))

(deftest output-and-the-printed-value-are-bounded
  (let [r (sandbox/eval-code (sandbox/create-base-ctx) "(println \"abcdefghijklmnop\") (range 20)"
                             :realize? true :output-limit 8 :timeout-ms 30000)]
    (is (:success r))
    (is (= "abcdefgh" (:stdout r)))
    (is (:stdout-truncated? r))
    (is (:value-truncated? r))
    (is (= "(0 1 2 3" (:value r)))))

(deftest a-timed-deref-does-not-cancel-detached-work
  (with-interpreter [w i]
    (let [r (ev i "(def t (task (sleep 60000))) (deref t 10 :later)" :timeout-ms 30000)
          h (:value (ev i "t"))]
      (is (= :later (:value r)) (pr-str r))
      (is (= ::pending (spindel/value h 100 ::pending)) "the task still runs"))))

(deftest clojure-eval-is-a-process-an-abort-directive-stops
  (let [w (rctx/world)
        c (cc/create-chat-context {:execution-context w :db-conn nil})
        i (cc/sci-context-in c w)
        started (promise)
        _ (sci/intern i (sci/create-ns 'user nil) 'started #(deliver started true))
        f (future ((:execute (tools/get-tool "clojure_eval"))
                   {:code (str prelude "(def t (task (sleep 60000))) (started) @t")}
                   {:sci-ctx i :chat-ctx c :isolation :sci :execution-ctx w}))]
    (try
      (is (true? (deref started 5000 false)))
      (let [running #(first (filter (comp #{:running} :status) (proc/list-processes c)))]
        (is (some? (running)))
        (let [pid (:id (running))]
          (is (= :delivered (proc/directive! c pid {:type :abort :reason "enough"})))
          (let [r (deref f 5000 ::stuck)]
            (is (= :error (:type r)) (pr-str r))
            (is (re-find #"cancelled" (:content r)))
            (is (= [:cancelled] (outcome (:value (ev i "t")))) "the awaited task stopped with it"))))
      (finally
        (cc/close-chat! c)
        (spindel/release-world! w)))))

(deftest clojure-eval-keeps-its-callers-interruption
  ;; the tool's caller (a turn's host work) is interrupted when its task is
  ;; cancelled: the tool call ends with that interruption, not a tool result
  (let [w (rctx/world)
        c (cc/create-chat-context {:execution-context w :db-conn nil})
        i (cc/sci-context-in c w)
        started (promise)
        thread (promise)
        _ (sci/intern i (sci/create-ns 'user nil) 'started #(deliver started true))
        f (future (deliver thread (Thread/currentThread))
                  (let [r (try (tools/execute "clojure_eval" {:code "(defn g [] 1) (started) (loop [] (g) (recur))"}
                                              {:sci-ctx i :chat-ctx c :isolation :sci :execution-ctx w :actor :probe})
                               (catch InterruptedException _ ::interrupted))]
                    [r (Thread/interrupted)]))]
    (try
      (is (true? (deref started 10000 false)))
      (.interrupt ^Thread @thread)
      (is (= [::interrupted true] (deref f 10000 ::stuck)))
      (finally
        (cc/close-chat! c)
        (spindel/release-world! w)))))

(deftest only-the-deadline-timers-interrupt-is-cleared
  ;; a blocking host call that ignores interrupts outlives the deadline; the
  ;; caller's task is cancelled meanwhile: its interruption stays
  (with-interpreter [w i]
    (let [release (promise)
          thread (promise)
          timer-fired (promise)
          _ (sci/add-namespace! i 'host {'block (fn []
                                                  (loop []
                                                    (when (.isInterrupted (Thread/currentThread))
                                                      (deliver timer-fired true))
                                                    (when-not (realized? release) (recur))))})
          cancelled (atom false)
          f (future (deliver thread (Thread/currentThread))
                    (let [r (try (ev i "(host/block)" :timeout-ms 200 :caller-cancelled? #(deref cancelled))
                                 (catch InterruptedException _ ::interrupted))]
                      [(if (map? r) (get-in r [:error :type]) r) (Thread/interrupted)]))]
      (is (true? (deref timer-fired 5000 false)) "the timer interrupted the host call")
      (reset! cancelled true)
      (.interrupt ^Thread @thread)                ; the caller's task is cancelled
      (Thread/sleep 50)
      (deliver release true)
      (let [[r flag] (deref f 5000 ::stuck)]
        (is (contains? #{"TimeoutException" ::interrupted} r))
        (is (true? flag) "the caller's interruption is not cleared with the timer's")))))

;; ---------------------------------------------------------------------------
;; Evaluation threads run no foreign slices (D, spec Z#79) and own their
;; thread state (S); review 6b probes 2 and 5

(deftest an-interrupt-of-an-evaluation-never-lands-in-a-detached-tasks-slice
  (with-interpreter [w i]
    (let [d (spindel/with-world w (spindel/deferred))
          user (sci/create-ns 'user nil)
          bg-started (promise)
          thread (promise)]
      (sci/intern i user 'd d)
      (sci/intern i user 'bg-started #(deliver bg-started (Thread/currentThread)))
      (sci/intern i user 'release #(spindel/deliver! d 1))
      (let [bg (:value (ev i "(defn g [] 1)
                              (def bg (task (await d) (bg-started)
                                            (loop [n 0] (g) (if (< n 2000000) (recur (inc n)) :bg-done))))
                              bg"))
            f (future (deliver thread (Thread/currentThread))
                      (try (let [r (ev i "(release) (loop [n 0] (g) (if (< n 50000000) (recur (inc n)) :eval-finished))"
                                       :timeout-ms 30000)]
                             [:returned (:value r)])
                           (catch InterruptedException _ :interrupted)))]
        (is (some? (deref bg-started 10000 nil)))
        (is (not (identical? @bg-started @thread)) "the detached task's slice ran off the evaluating thread")
        (.interrupt ^Thread @thread)
        (is (= :interrupted (deref f 20000 ::stuck)) "the evaluation saw its interruption")
        (is (= [:value :bg-done] (try [:value (spindel/value bg 20000 ::timeout)]
                                      (catch Throwable t [:failed (ex-message t)])))
            "the detached task was not failed by it")))))

(deftest a-later-evaluations-deadline-neither-kills-nor-charges-a-detached-task
  (with-interpreter [w i]
    (let [d (spindel/with-world w (spindel/deferred))
          user (sci/create-ns 'user nil)]
      (sci/intern i user 'd d)
      (sci/intern i user 'release #(spindel/deliver! d 1))
      (let [bg (:value (ev i "(defn g [] 1)
                              (def bg (task (await d) (loop [n 0] (g) (if (< n 3000000) (recur (inc n)) :bg-done))))
                              bg"))
            r (ev i "(release) (loop [] (g) (recur))" :timeout-ms 300)]
        (is (= "TimeoutException" (get-in r [:error :type])) (pr-str r))
        (is (= :bg-done (try (spindel/value bg 30000 ::timeout) (catch Throwable t (ex-message t)))))))))

;; ---------------------------------------------------------------------------
;; The evaluation's deadline is a host timer (A2): it stops an evaluation
;; that waits behind a world another slice holds

(deftest the-deadline-stops-an-evaluation-waiting-behind-a-busy-world
  (do
    (with-interpreter [w i]
      (let [started (promise)]
        (sci/intern i (sci/create-ns 'user nil) 'hc #(spindel/get-in-world w [:x]))
        (sci/intern i (sci/create-ns 'user nil) 'started #(deliver started true))
        ;; the host call is queued behind the loop only once the loop runs
        (sci/intern i (sci/create-ns 'user nil) 'wait-started #(deref started 5000 nil)))
      (let [t0 (System/nanoTime)
            r (ev i "(defn g [] 1) (def t (task (started) (loop [] (g) (recur)))) (wait-started) (hc) :after"
                  :timeout-ms 1000)
            ms (quot (- (System/nanoTime) t0) 1000000)]
        (is (= "TimeoutException" (get-in r [:error :type])) (pr-str r))
        (is (< ms 3000) "returned at its deadline, not when the loop ended")
        (spindel/cancel-task! (:value (ev i "t")))))))

(deftest a-deadline-during-watcher-registration-retires-the-late-watcher
  (with-interpreter [w i]
    (let [busy (promise)
          unblock (promise)
          gate (future (spindel/host-call! w #(do (deliver busy true) @unblock)))
          watching (promise)
          timer (promise)
          caller (promise)
          host-call! spindel/host-call!
          on-joined spindel/on-joined]
      (try
        (is (true? (deref busy 5000 false)))
        (with-redefs [host/schedule! (fn [_ callback] (deliver timer callback) nil)
                      spindel/host-call! (fn [world f]
                                           (deliver caller (Thread/currentThread))
                                           (host-call! world f))
                      spindel/on-joined (fn [task callback]
                                          (deliver watching task)
                                          (on-joined task callback))]
          (let [f (future (try (ev i ":unexpected" :timeout-ms 20000)
                               (catch InterruptedException _ ::interrupted)))
                thread (deref caller 5000 nil)
                expire! (deref timer 5000 nil)]
            (is (some? expire!))
            (when thread
              (loop [remaining 500]
                (when (and (pos? remaining) (not= Thread$State/WAITING (.getState ^Thread thread)))
                  (Thread/sleep 10)
                  (recur (dec remaining)))))
            (is (and thread (= Thread$State/WAITING (.getState ^Thread thread))))
            (when expire! (expire!))
            (let [r (deref f 5000 ::stuck)]
              (is (= :timeout (get-in r [:error :data :cause])) (pr-str r))
              (is (false? (:partial? r))))
            (deliver unblock true)
            (is (true? (deref gate 5000 false)))
            (let [task (deref watching 5000 nil)]
              (is (some? task))
              (when task
                (is (true? (spindel/await-joined task 5000 false)))))))
        (finally (deliver unblock true))))))

(deftest a-released-world-stops-the-evaluation
  (let [w (rctx/world)
        i (sandbox/fork-for-session w)
        started (promise)
        _ (sci/intern i (sci/create-ns 'user nil) 'started #(deliver started true))
        f (future (ev i "(defn g [] 1) (started) (loop [] (g) (recur))" :timeout-ms 30000))]
    (is (true? (deref started 10000 false)))
    (spindel/release-world! w)
    (let [r (deref f 10000 ::stuck)]
      (is (= "CancellationException" (get-in r [:error :type])) (pr-str r))
      (is (= :released (get-in r [:error :data :cause]))))))

(deftest a-release-queued-ahead-of-the-watcher-still-stops-the-evaluation
  ;; the world is busy, so its release is queued; the evaluation's watcher
  ;; registration comes after it. A refused registration is the release.
  (let [w (rctx/world)
        i (sandbox/fork-for-session w)
        busy (promise)
        _ (future (spindel/host-call! w #(do (deliver busy true) (Thread/sleep 300))))
        _ (is (true? (deref busy 5000 false)))
        _ (spindel/release-world! w)
        t0 (System/nanoTime)
        r (ev i "(defn g [] 1) (loop [] (g) (recur))" :timeout-ms 20000)
        ms (quot (- (System/nanoTime) t0) 1000000)]
    (is (= "CancellationException" (get-in r [:error :type])) (pr-str r))
    (is (= :released (get-in r [:error :data :cause])))
    (is (< ms 10000) "stopped by the release, not by its own deadline")))

;; ---------------------------------------------------------------------------
;; The hard slice budget (spec Z#80): an effect-free SCI task loop no longer
;; wedges its world

(deftest an-effect-free-task-loop-fails-its-budget-and-the-world-completes
  (binding [sandbox/*slice-budget-ms* 500]
    (let [w (rctx/world)
          i (sandbox/fork-for-session w)
          t0 (System/nanoTime)
          r (ev i "(defn g [] 1) (def t (task (loop [] (g) (recur)))) (loop [] (g) (recur))" :timeout-ms 300)
          ms (quot (- (System/nanoTime) t0) 1000000)
          t (:value (ev i "t"))]
      (is (= "TimeoutException" (get-in r [:error :type])) (pr-str r))
      (is (< ms 3000) "the evaluation returned at its deadline")
      (is (= {:type :org.replikativ.spindel.sci/budget-exceeded :hard true}
             (try (spindel/value t 10000 ::timeout) nil
                  (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:type :hard]))))
          "the looping task failed with the budget error")
      (spindel/release-world! w)
      (is (not= ::timeout (spindel/await-complete w 10000 ::timeout)) "the world completes"))))
