(ns dvergr.agent.workflow-settlement-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.workflow :as workflow]
            [dvergr.agent.review :as review]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.test-support :as ts]
            [dvergr.jobs :as jobs]
            [dvergr.ops :as ops]
            [dvergr.principal :as principal]
            [dvergr.resource :as resource]
            [dvergr.room.registry :as rreg]
            [dvergr.room.store.memory :as memory]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.runtime.ctx :as rctx]))

(defn- echo-candidates [_]
  {:team (roster/make-agent (roster/make-roster {:id :settlement/test})
                            {:id :echo :prompt "Echo" :tools #{}
                             :program {:kind :echo}})
   :ids [:echo]})

(defmacro with-room [[room] & body]
  `(let [~room (d/make-room {:id (keyword (str "settlement-" (random-uuid)))
                             :ctx (rctx/world) :store (memory/make)})]
     (try
       (spindel/with-world (:ctx ~room) (rreg/register! ~room))
       (with-redefs [workflow/candidates echo-candidates] ~@body)
       (finally
         ;; :propose keeps review worlds alive. The fixture owns the whole
         ;; computation, not authority to invent a semantic settlement for them.
         (ts/close-registered-rooms!)))))

(defn- opts [room]
  {:task "prepare" :attempts 1 :principal (assoc principal/local-principal
                                                 :principal/delegation "test-grant"
                                                 :principal/delegation-scope {:paths ["wiki/"]})
   :daemon {:execution-ctx (:ctx room)}
   :workflow/writes {:repo ["wiki/"]}
   :review {:review/checks [] :review/on-pass :propose}})

(defn- results [started]
  (spindel/value (:task started)))

(deftest hostile-policy-cannot-grant-merge-or-remove-host-checks
  (with-room [room]
    (let [caller {:principal/id :restricted :principal/kind :human
                  :principal/delegation "unscoped-grant"}
          daemon {:execution-ctx (:ctx room)
                  :config {:auth {:authorize (fn [_ request] (not= :merge (:action request)))}}}
          [row] (workflow/attempt! room (assoc (opts room) :principal caller :daemon daemon
                                               :workflow/writes nil
                                               :review {:review/checks [] :review/on-pass :merge
                                                        :review/on-fail :discard}))
          [rv] (review/reviews room)
          policy (:review/effective-policy rv)]
      (is (= :escalated (:review/decision rv)))
      (is (= :propose (:review/on-pass policy)))
      (is (= [:fork/review-tier [:diff/only-paths []]] (:review/checks policy)))
      (is (= 2 (count (:review/downgrades policy))))
      (is (some? (spindel/with-world (:ctx room) (rreg/lookup (:world row)))))
      (is (= 1 (count (filter #(= :review/escalated (get-in % [:metadata :kind])) (d/messages room))))))))

(deftest reviewer-uses-caller-model-admission-and-budget
  (with-room [room]
    (let [caller {:principal/id :restricted :principal/kind :human
                  :principal/models #{"claude-haiku-4-5"} :principal/budget-dollars 0.03
                  :principal/run (random-uuid)}
          options (assoc (opts room) :principal caller :budget-dollars 0.02)
          policy {:review/reviewer {:model "claude-haiku-4-5" :instructions "Check" :budget-dollars 10}}
          seen (atom [])]
      (with-redefs [resource/wallet-microdollars (fn [_ payer]
                                                   (is (= (:principal/run caller) payer)) 10000M)]
        (is (= 0.01 (get-in (workflow/bounded-reviewer-spec room options policy)
                            [:review/reviewer :budget-dollars]))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Model outside caller policy"
                            (workflow/bounded-reviewer-spec room options
                                                            (assoc-in policy [:review/reviewer :model] "claude-sonnet-4-5"))))
      ;; review 3: the reviewer's constructor is also told who pays (the
      ;; workflow's job, else the caller's own Run): one more argument
      (with-redefs [review/model-reviewer (fn [_ _ _ spec p payer]
                                            (swap! seen conj [spec p payer])
                                            (constantly {:review/verdict :approve}))
                    resource/wallet-microdollars (fn [_ _] 10000M)]
        (workflow/attempt! room (assoc options :review policy)))
      (is (= 0.01 (get-in @seen [0 0 :review/reviewer :budget-dollars])))
      (is (= caller (get-in @seen [0 1])))
      (is (= (:principal/run caller) (get-in @seen [0 2])) "no job: the caller's own Run pays its review")
      (is (= 0.01 (get-in (first (review/reviews room))
                          [:review/effective-policy :review/reviewer :budget-dollars]))))))

;; Review 3, finding 4: the automatic review of an attempt is paid work. A
;; model reviewer's grant for every attempt is in what the workflow may cost
;; (`:review-dollars`, part of `:total-dollars`) and is taken from the
;; funding source with the attempts' grants; without a source nothing starts.
(deftest a-model-reviewers-grants-are-part-of-what-the-workflow-may-cost
  (with-room [room]
    (let [reviewed (fn [opts] (assoc-in opts [:review :review/reviewer] {:model "claude-haiku-4-5" :instructions "Check"}))
          plan (fn [opts] (:funding (workflow/start room (assoc opts :validate-only? true))))
          no-source? (fn [opts] (= :dvergr.agent.experiment.funding/no-source
                                   (try (plan opts) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))]
      (testing "free attempts and no model reviewer cost nothing and need no source"
        (is (= {:total-dollars 0.0 :attempts 3} (plan (assoc (opts room) :attempts 3)))))
      (testing "a model reviewer: one grant of $0.50 for every attempt, from the source"
        (is (= {:total-dollars 1.5 :review-dollars 1.5 :attempts 3 :source "development" :amount-dollars 2.0}
               (plan (-> (opts room) reviewed (assoc :attempts 3 :source :development :amount-dollars 2.0)))))
        (is (no-source? (-> (opts room) reviewed (assoc :attempts 3))) "no source: nothing starts")
        (is (no-source? (-> (opts room) reviewed (assoc :attempts 3 :source :development))) "nor without an amount"))
      (testing "the reviewer's own budget and the caller's cap bound the grant"
        (is (= 0.25 (:review-dollars (plan (-> (opts room) reviewed
                                               (assoc-in [:review :review/reviewer :budget-dollars] 0.25)
                                               (assoc :source :development :amount-dollars 1.0))))))
        (is (= 0.125 (:review-dollars (plan (-> (opts room) reviewed
                                                (assoc :budget-dollars 0.125 :source :development :amount-dollars 1.0)))))))
      (testing "a host reviewer function is not paid by dvergr"
        (is (= {:total-dollars 0.0 :attempts 1}
               (plan (-> (opts room) reviewed (assoc :reviewer (constantly {:review/verdict :approve})))))))
      (testing "a job is told to pay its reviews from its own wallet, whoever the caller is"
        (let [caller-run (random-uuid)
              job (random-uuid)
              called (-> (opts room) reviewed (assoc-in [:principal :principal/run] caller-run))]
          (is (= caller-run (workflow/reviewer-payer called)) "no job: the caller's own Run pays")
          (is (= {:total-dollars 0.5 :review-dollars 0.5 :attempts 1} (plan called))
              "its cost is named, and it takes nothing from a funding source")
          (is (= job (workflow/reviewer-payer (assoc called :parent-run job))))
          (is (no-source? (assoc called :job? true)) "a job's reviews come from the job's funding"))))))

(deftest construction-failure-escalates-and-next-attempt-is-settled
  (with-room [room]
    (let [calls (atom 0)]
      (with-redefs [review/model-reviewer
                    (fn [& _]
                      (if (= 1 (swap! calls inc))
                        (throw (ex-info "broken constructor" {}))
                        (constantly {:review/verdict :approve})))]
        ;; review 3: a model reviewer's grants are part of what the
        ;; workflow may cost and need a funding source, which this storeless
        ;; room has none of. The caller is a Run's here (`:principal/run`),
        ;; whose wallet pays its reviews: the subject is the constructor's
        ;; failure, and without a payer nothing would start.
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"names no funding source"
                              (workflow/attempt! room
                                                 (-> (opts room) (assoc :attempts 2)
                                                     (assoc-in [:review :review/reviewer]
                                                               {:model "claude-haiku-4-5" :instructions "Check"})))))
        (is (zero? @calls) "nothing started")
        (is (= 2 (count (with-redefs [resource/wallet-microdollars (fn [_ _] 1000000M)]
                          (workflow/attempt! room
                                             (-> (opts room) (assoc :attempts 2)
                                                 (assoc-in [:principal :principal/run] (random-uuid))
                                                 (assoc-in [:review :review/reviewer]
                                                           {:model "claude-haiku-4-5" :instructions "Check"}))))))))
      (let [records (review/reviews room)]
        (is (= 2 @calls))
        (is (= 2 (count records)))
        (is (every? #(= :escalated (:review/decision %)) records))
        (is (some #(re-find #"broken constructor" (str (:review/reasons %))) records))
        (is (= 2 (count (filter #(= :review/escalated (get-in % [:metadata :kind])) (d/messages room)))))))))

(deftest repeated-and-concurrent-finish-review-once
  (with-room [room]
    (let [entered (promise) release (promise) calls (atom 0)
          started (workflow/start room (-> (opts room)
                                           (assoc-in [:review :review/reviewer] {:instructions "Check"})
                                           (assoc :reviewer (fn [_]
                                                              (swap! calls inc)
                                                              (deliver entered true)
                                                              @release
                                                              {:review/verdict :approve}))))
          rs (results started)
          a (future ((:finish started) rs))]
      (is (= true (deref entered 5000 :timeout)))
      (let [b (future ((:finish started) rs))]
        (deliver release true)
        (is (= @a @b))
        (is (= @a ((:finish started) rs))))
      (is (= 1 @calls))
      (is (= 1 (count (review/reviews room)))))))

(deftest job-cancellation-stops-settlement-before-merge
  (with-room [room]
    (let [entered (promise) release (promise) started (promise)
          merge-calls (atom 0)
          invoke ops/invoke
          job (spindel/with-world (:ctx room)
                (jobs/start! room {:kind :workflow}
                             (fn [id]
                               (let [s (workflow/start room
                                                       (-> (opts room) (assoc :parent-run id :attempts 4)
                                                           (assoc-in [:review :review/on-pass] :merge)
                                                           (assoc-in [:review :review/reviewer] {:instructions "Check"})
                                                           (assoc :reviewer (fn [_]
                                                                              (deliver entered true)
                                                                              (try @release (catch InterruptedException _ nil))
                                                                              {:review/verdict :approve}))))]
                                 (deliver started s) (:task s)))
                             :finish #((:finish @started) %)))]
      (with-redefs [ops/invoke (fn [& args]
                                 (when (= :room/merge (nth args 2)) (swap! merge-calls inc))
                                 (apply invoke args))]
        (is (= true (deref entered 5000 :timeout)))
        (let [cancelled (spindel/with-world (:ctx room) (jobs/cancel! (:id job)))]
          (deliver release true)
          (is (= :cancelled (:status cancelled)) (pr-str cancelled))))
      (is (zero? @merge-calls))
      (is (= 4 (count (review/reviews room))))
      (is (every? #(= :escalated (:review/decision %)) (review/reviews room)))
      (is (= 4 (count (filter #(= :review/escalated (get-in % [:metadata :kind])) (d/messages room)))))
      (is (empty? (filter #(= :settlement (:run/kind %)) (run/active-runs (:id room))))))))

(deftest host-scope-is-independent-of-bundle-checks-and-actions
  (let [policy (workflow/effective-policy
                {:principal {:principal/delegation "grant"
                             :principal/delegation-scope {:paths ["wiki/"] :kb {:knowledge #{:wiki/atom}}}}
                 :workflow/writes {:repo ["wiki/"] :kb {:knowledge #{:wiki/atom}}}
                 :review {:review/checks [] :review/on-pass :merge :review/on-fail :discard}}
                {:merge? true :discard? false})]
    (is (= [:fork/review-tier [:diff/only-paths ["wiki/"]]
            [:diff/only-kb-pages {:system :knowledge :kinds #{:wiki/atom}}]]
           (:review/checks policy)))
    (is (= :merge (:review/on-pass policy)))
    (is (= :escalate (:review/on-fail policy)))
    (is (= :review/on-fail (:key (first (:review/downgrades policy))))))
  (is (= :propose (:review/on-pass (workflow/effective-policy
                                    {:review {:review/on-pass :merge}} {:merge? true})))))

(deftest review-boundary-failure-does-not-abort-subsequent-attempts
  (with-room [room]
    (let [calls (atom 0) review! review/review!]
      (with-redefs [review/review! (fn [& args]
                                     (if (= 1 (swap! calls inc))
                                       (throw (ex-info "review boundary failed" {}))
                                       (apply review! args)))]
        (is (= 2 (count (workflow/attempt! room (assoc (opts room) :attempts 2))))))
      (is (= 2 @calls))
      (is (= 2 (count (review/reviews room))))
      (is (some #(re-find #"review boundary failed" (str (:review/reasons %))) (review/reviews room))))))

(deftest delegated-reviewer-cannot-use-standing-agent-authority
  (with-room [room]
    (let [caller {:principal/id :restricted :principal/kind :human
                  :principal/delegation "unscoped-grant"}
          daemon {:execution-ctx (:ctx room)
                  :config {:auth {:authorize (fn [p request]
                                               (or (= :agent (:principal/kind p))
                                                   (not= :merge (:action request))))}}}]
      (workflow/attempt! room (assoc (opts room) :principal caller :daemon daemon
                                     :review {:review/checks [] :review/on-pass :merge}))
      (is (= :escalated (:review/decision (first (review/reviews room)))))
      (is (= :propose (get-in (first (review/reviews room)) [:review/effective-policy :review/on-pass]))))))

(deftest room-teardown-waits-for-settlement-worker-quiescence
  (let [room (d/make-room {:id (keyword (str "settlement-drain-" (random-uuid))) :ctx (rctx/world) :store (memory/make)})
        entered (promise) release (promise)]
    (try
      (spindel/with-world (:ctx room) (rreg/register! room))
      (with-redefs [workflow/candidates echo-candidates]
        (let [work (future
                     (try
                       (workflow/attempt! room
                                          (-> (opts room)
                                              (assoc-in [:review :review/on-pass] :merge)
                                              (assoc-in [:review :review/reviewer] {:instructions "Check"})
                                              (assoc :reviewer
                                                     (fn [_]
                                                       (deliver entered true)
                                                       (loop []
                                                         (when-not (try (deref release 50 false)
                                                                        (catch InterruptedException _ false))
                                                           (recur)))
                                                       {:review/verdict :approve}))))
                       (catch Throwable _ :stopped)))]
          (is (= true (deref entered 5000 :timeout)))
          (let [closing (future (d/close-room! room {:close-context? false}))]
            (Thread/sleep 100)
            (is (not (realized? closing)))
            (deliver release true)
            (is (not= :timeout (deref closing 5000 :timeout)))
            (is (not= :timeout (deref work 5000 :timeout)))
            (is (empty? (run/active-runs (:id room)))))))
      (finally
        (deliver release true)
        (ts/close-registered-rooms!)))))

(deftest scope-intersection-attenuates-paths-and-kb-kinds
  (let [declared {:repo ["/" "" "docs/"]
                  :kb {:knowledge #{:wiki/atom :wiki/index} :other #{:wiki/atom}}}
        delegated {:paths ["wiki/"] :kb {:knowledge #{:wiki/atom :wiki/overview}}}
        policy (workflow/effective-policy
                {:principal {:principal/delegation "grant" :principal/delegation-scope delegated}
                 :workflow/writes declared :review {:review/on-pass :merge}}
                {:merge? true})]
    (is (= {:paths ["wiki/"] :kb {:knowledge #{:wiki/atom}}} (:review/write-scope policy)))
    (is (= declared (:review/declared-writes policy)))
    (is (= delegated (:review/delegation-scope policy)))
    (is (= :merge (:review/on-pass policy))))
  (let [policy (workflow/effective-policy
                {:principal {:principal/delegation "grant" :principal/delegation-scope {:paths ["wiki/"]}}
                 :workflow/writes {:repo ["docs/"]} :review {:review/on-pass :merge}}
                {:merge? true})]
    (is (= :propose (:review/on-pass policy)))
    (is (= {:paths [] :kb {}} (:review/write-scope policy)))))
