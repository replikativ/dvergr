(ns dvergr.agent.run-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.run :as run]
            [dvergr.chat.context :as chat-ctx]
            [dvergr.discourse :as d]
            [dvergr.room.store :as store]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel]))

(defn- run-room [id]
  (let [st (memory/make)]
    [(d/make-room {:id id :ctx (rctx/world) :store st}) st]))

(defn- live-ctx []
  (chat-ctx/create-chat-context {:budget-dollars 0.01 :with-sci? false
                                 :execution-context (rctx/world)}))

(defn- controlled-run-store [delegate receipts?]
  (reify store/PRoomStore
    (-store-room! [_ room-id metadata]
      (store/-store-room! delegate room-id metadata))
    (-load-room [_ id-or-slug]
      (store/-load-room delegate id-or-slug))
    (-delete-room! [_ room-id]
      (store/-delete-room! delegate room-id))
    (-list-rooms [_]
      (store/-list-rooms delegate))
    (-store-message! [_ room-id message]
      (store/-store-message! delegate room-id message))
    (-message-thread-root [_ room-id message-id]
      (store/-message-thread-root delegate room-id message-id))
    (-list-messages [_ room-id opts]
      (store/-list-messages delegate room-id opts))
    (-store-run! [_ room-id run]
      (when @receipts?
        (store/-store-run! delegate room-id run)))
    (-load-run [_ room-id run-id]
      (store/-load-run delegate room-id run-id))
    (-list-runs [_ room-id opts]
      (store/-list-runs delegate room-id opts))))

(deftest lifecycle-is-durable-observable-and-handle-free
  (let [[room st] (run-room :run-lifecycle)
        trigger (d/message :alice :researcher "investigate")
        cctx (live-ctx)
        events (atom [])
        watch-key (random-uuid)]
    (try
      (run/watch-runs! watch-key #(swap! events conj %))
      (let [started (run/start! room :researcher trigger cctx
                                {:id (random-uuid)
                                 :now (java.util.Date. 1000)})
            run-id (:run/id started)]
        (is (= :runs/snapshot (:type (first @events))))
        (is (= :run/started (:type (second @events))))
        (is (= [started] (run/active-runs :run-lifecycle)))
        (is (not-any? #(contains? started %)
                      [:chat-ctx :sci-ctx :spindel-ctx :cancel!]))
        (is (= started (store/-load-run st :run-lifecycle run-id)))
        (let [finished (run/finish! run-id :completed
                                    {:now (java.util.Date. 2000)})]
          (is (= :completed (:run/status finished)))
          (is (= (java.util.Date. 2000) (:run/ended-at finished)))
          (is (empty? (run/active-runs :run-lifecycle)))
          (is (= finished (store/-load-run st :run-lifecycle run-id)))
          (is (= :run/finished (:type (last @events))))))
      (finally
        (run/unwatch-runs! watch-key)
        (d/close-room! room)))))

(deftest room-cancellation-that-races-a-finish-keeps-the-original-owner
  (let [[room _] (run-room :finishing-owner)
        [successor-room _] (run-room :successor-owner)
        id (:run/id (run/start! room :agent (random-uuid) nil))
        key (random-uuid)]
    (try
      (run/watch-runs!
       key (fn [{:keys [type run]}]
             (when (and (= :run/cancel-requested type) (= id (:run/id run)))
               (run/finish! id :completed)
               (run/start! successor-room :agent (random-uuid) nil {:id id}))))
      (is (= 1 (run/cancel-room-runs! (:id room))))
      (is (= :completed (:run/status (store/-load-run (:store room) (:id room) id))))
      (is (= [id] (mapv :run/id (run/active-runs (:id successor-room)))))
      (is (false? (run/cancel-requested? id)))
      (finally
        (run/unwatch-runs! key)
        (run/finish! id :completed)
        (d/close-room! successor-room)
        (d/close-room! room)))))

(deftest targeted-cancel-does-not-touch-a-peer-run
  (let [[room _st] (run-room :targeted-cancel)
        a-ctx (live-ctx)
        b-ctx (live-ctx)
        a (run/start! room :a (d/message :alice :a "a") a-ctx)
        b (run/start! room :b (d/message :alice :b "b") b-ctx)]
    (try
      (is (true? (run/cancel-run! (:run/id a))))
      (is (= :active (chat-ctx/get-status a-ctx))
          "targeted cancellation does not poison the reusable ChatContext")
      (is (= :active (chat-ctx/get-status b-ctx)))
      (is (= :cancelling (:run/status
                          (first (filter #(= (:run/id a) (:run/id %))
                                         (run/active-runs :targeted-cancel))))))
      (is (false? (run/cancel-run! (random-uuid))))
      (finally
        (run/finish! (:run/id a) :cancelled)
        (run/finish! (:run/id b) :completed)
        (d/close-room! room)))))

(deftest room-wide-cancel-and-old-turn-api-remain-compatible
  (testing "room cancellation signals every run but no other room"
    (let [a (live-ctx)
          b (live-ctx)
          other (live-ctx)
          a-id (run/register-live! :same-room :a a)
          b-id (run/register-live! :same-room :b b)
          other-id (run/register-live! :other-room :c other)]
      (try
        (is (= 2 (run/cancel-room-runs! :same-room)))
        (is (run/cancel-requested? a-id))
        (is (run/cancel-requested? b-id))
        (is (= :active (chat-ctx/get-status a)))
        (is (= :active (chat-ctx/get-status b)))
        (is (= :active (chat-ctx/get-status other)))
        (finally
          (run/unregister-live! a-id)
          (run/unregister-live! b-id)
          (run/unregister-live! other-id))))))

(deftest precise-unregister-does-not-remove-a-newer-run
  (let [old-id (run/register-live! :aba :agent (live-ctx))
        new-id (run/register-live! :aba :agent (live-ctx))]
    (try
      (run/unregister-live! old-id)
      (is (= [new-id] (mapv :run/id (run/active-runs :aba))))
      (finally
        (run/unregister-live! new-id)))))

(deftest parent-is-explicit-structure-not-message-causality
  (let [[room _st] (run-room :explicit-parent)
        causal-run-id (random-uuid)
        structural-parent-id (:run/id (run/start! room :orchestrator (random-uuid) nil))
        trigger (assoc (d/message :upstream :agent "handoff")
                       :metadata {:run-id causal-run-id})
        causal-only (run/start! room :agent trigger (live-ctx))
        explicit (run/start! room :agent trigger (live-ctx)
                             {:parent structural-parent-id})]
    (try
      (is (nil? (:run/parent causal-only))
          "the triggering message carries causality without becoming containment")
      (is (= structural-parent-id (:run/parent explicit)))
      (finally
        (run/finish! (:run/id causal-only) :completed)
        (run/finish! (:run/id explicit) :completed)
        (run/finish! structural-parent-id :completed)
        (d/close-room! room)))))

(deftest resolved-run-inputs-are-durable-causality-not-structure
  (let [[room st] (run-room :explicit-causality)
        parent (run/start! room :orchestrator (random-uuid) (live-ctx))
        child (run/start! room :specialist (random-uuid) (live-ctx)
                          {:parent (:run/id parent)})]
    (try
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"has not resolved"
           (run/record-cause! (:run/id parent) (:run/id child))))
      (run/finish! (:run/id child) :completed)
      (let [updated (run/record-cause! (:run/id parent) (:run/id child))]
        (is (= #{(:run/id child)} (:run/caused-by updated)))
        (is (= #{(:run/id child)}
               (:run/caused-by
                (store/-load-run st :explicit-causality (:run/id parent)))))
        (is (= (:run/id parent) (:run/parent child))
            "containment remains on the child, causality on the consumer"))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"not durable"
           (run/record-cause! (:run/id parent) (random-uuid))))
      (finally
        (run/finish! (:run/id parent) :completed)
        (d/close-room! room)))))

(deftest storeless-runs-cannot-claim-durable-causality
  (let [room (d/make-room {:id :storeless-causality :ctx (rctx/world)})
        parent (run/start! room :orchestrator (random-uuid) (live-ctx))]
    (try
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"requires a Room store"
           (run/record-cause! (:run/id parent) (random-uuid))))
      (is (nil? (:run/caused-by
                 (first (run/active-runs :storeless-causality)))))
      (finally
        (run/finish! (:run/id parent) :completed)
        (d/close-room! room)))))

(deftest provenance-cannot-override-core-run-identity
  (let [[room _st] (run-room :provenance-boundary)
        trigger (d/message :alice :agent "work")]
    (try
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"may not override causal identity"
           (run/start! room :agent trigger (live-ctx)
                       {:provenance {:run/room :other-room}})))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (d/close-room! room)))))

(deftest closing-admission-is-a-run-start-fence
  (let [[room _st] (run-room :admission-fence)
        trigger (d/message :alice :agent "too late")]
    (try
      (is (empty? (run/close-room-admission! room)))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"admission is closed"
           (run/start! room :agent trigger (live-ctx))))
      (is (empty? (run/active-runs (:id room))))
      (finally
        (d/close-room! room)))))

(deftest recovery-reopens-only-the-exact-room-fence
  (let [[room _st] (run-room :admission-recovery)
        meta (:meta room)
        old-token (random-uuid)
        newer-token (random-uuid)
        trigger (d/message :alice :agent "work")]
    (try
      (run/close-room-admission! room)
      (swap! meta assoc :test/fence {:token newer-token})
      (is (nil?
           (run/recover-room-admission!
            room
            (fn []
              (locking meta
                (when (= old-token (get-in @meta [:test/fence :token]))
                  (swap! meta dissoc :test/fence)
                  true))))))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"admission is closed"
           (run/start! room :agent trigger (live-ctx)))
          "stale recovery cannot reopen admission beneath a newer fence")
      (is (true?
           (run/recover-room-admission!
            room
            (fn []
              (locking meta
                (when (= newer-token (get-in @meta [:test/fence :token]))
                  (swap! meta dissoc :test/fence)
                  true))))))
      (let [started (run/start! room :agent trigger (live-ctx))]
        (is (nil? (:test/fence @meta)))
        (run/finish! (:run/id started) :completed))
      (finally
        (d/close-room! room)))))

(deftest lifecycle-publication-requires-durable-receipts
  (let [base (memory/make)
        receipts? (atom false)
        st (controlled-run-store base receipts?)
        room (d/make-room {:id :durable-admission :ctx (rctx/world) :store st})
        ctx (live-ctx)
        trigger (d/message :alice :agent "work")
        events (atom [])
        watch-key (random-uuid)]
    (try
      (run/watch-runs! watch-key #(swap! events conj %))
      (is (thrown? clojure.lang.ExceptionInfo
                   (run/start! room :agent trigger ctx)))
      (is (empty? (run/active-runs :durable-admission)))
      (is (= [:runs/snapshot] (mapv :type @events))
          "a non-durable start is never published")
      (reset! receipts? true)
      (let [started (run/start! room :agent trigger ctx)
            run-id (:run/id started)]
        (reset! receipts? false)
        (is (thrown? clojure.lang.ExceptionInfo
                     (run/finish! run-id :completed)))
        (is (= :running (:run/status (store/-load-run st :durable-admission run-id))))
        (is (= [run-id] (mapv :run/id (run/active-runs :durable-admission)))
            "a failed terminal write retains a retryable live projection")
        (is (not-any? #(= :run/finished (:type %)) @events))
        (reset! receipts? true)
        (run/finish! run-id :completed)
        (is (= :run/finished (:type (last @events)))))
      (finally
        (run/unwatch-runs! watch-key)
        (d/close-room! room)))))

(deftest retained-finish-keeps-the-drain-lease-until-publication
  (let [[room st] (run-room :retained-finish)
        started (run/start! room :agent (d/message :alice :agent "work") nil)
        run-id (:run/id started)
        cancelled (atom 0)]
    (try
      (run/register-cancel-hook! run-id :probe #(swap! cancelled inc))
      (let [finished (run/retain-finished! run-id :completed)]
        (is (= :completed (:run/status finished)))
        (is (= :completed (:run/status (store/-load-run st :retained-finish run-id))))
        (is (= [run-id] (mapv :run/id (run/active-runs :retained-finish)))
            "durable completion still owns its execution lease")
        (is (true? (run/cancel-run! run-id)))
        (is (zero? @cancelled)
            "teardown waits for publication instead of cancelling a finisher")
        (is (= :completed (:run/status (first (run/active-runs :retained-finish)))))
        (is (= finished (run/release-finished! run-id)))
        (is (empty? (run/active-runs :retained-finish))))
      (finally
        (run/finish! run-id :failed)
        (d/close-room! room)))))

(deftest runs-a-stopped-process-left-running-are-failed-when-the-room-opens
  (let [[room st] (run-room :run-orphans)
        at (java.util.Date. 1000)
        durable (fn [status]
                  (let [r {:run/id (random-uuid) :run/kind :agent-turn :run/room :run-orphans
                           :run/actor :worker :run/trigger (random-uuid) :run/status status
                           :run/created-at at :run/started-at at :run/updated-at at}]
                    (store/-store-run! st :run-orphans r)
                    r))
        orphan (durable :running)
        waiting (durable :waiting)
        live (run/start! room :live (d/message :alice :live "go") (live-ctx))]
    (try
      (let [refusing (reify store/PRoomStore
                       (-list-runs [_ _ _] [orphan])
                       (-store-run! [_ _ _] false))]
        (is (thrown-with-msg? Exception #"not acknowledged"
                              (run/reconcile-orphaned-runs! (assoc room :store refusing)))))
      (let [failed (run/reconcile-orphaned-runs! room)]
        (is (= [(:run/id orphan)] (mapv :run/id failed)) "only the Run nothing owns")
        (let [stored (store/-load-run st :run-orphans (:run/id orphan))]
          (is (= :failed (:run/status stored)))
          (is (= run/orphaned-reason (:run/reason stored)))
          (is (inst? (:run/ended-at stored))))
        (is (= :waiting (:run/status (store/-load-run st :run-orphans (:run/id waiting))))
            "waiting is a state a Run may rest in")
        (is (= :running (:run/status (store/-load-run st :run-orphans (:run/id live))))
            "a Run this process still runs is not an orphan")
        (is (empty? (run/reconcile-orphaned-runs! room)) "idempotent"))
      (finally
        (run/finish! (:run/id live) :completed)
        (d/close-room! room)))))

(defn- lost-receipt-store
  "Stores the first terminal write but reports it refused."
  [delegate]
  (let [lost? (atom false)]
    (reify store/PRoomStore
      (-store-room! [_ room-id metadata] (store/-store-room! delegate room-id metadata))
      (-load-room [_ id-or-slug] (store/-load-room delegate id-or-slug))
      (-delete-room! [_ room-id] (store/-delete-room! delegate room-id))
      (-list-rooms [_] (store/-list-rooms delegate))
      (-store-message! [_ room-id message] (store/-store-message! delegate room-id message))
      (-message-thread-root [_ room-id message-id]
        (store/-message-thread-root delegate room-id message-id))
      (-list-messages [_ room-id opts] (store/-list-messages delegate room-id opts))
      (-store-run! [_ room-id run]
        (let [stored (store/-store-run! delegate room-id run)]
          (if (and (contains? store/terminal-run-statuses (:run/status run))
                   (compare-and-set! lost? false true))
            nil
            stored)))
      (-load-run [_ room-id run-id] (store/-load-run delegate room-id run-id))
      (-list-runs [_ room-id opts] (store/-list-runs delegate room-id opts)))))

(deftest a-finish-stored-but-reported-refused-is-retried-to-the-same-end
  (let [delegate (memory/make)
        room (d/make-room {:id :run-lost-receipt :ctx (rctx/world) :store (lost-receipt-store delegate)})
        r (run/start! room :worker (random-uuid) (live-ctx))]
    (is (nil? (run/finish-durably! (:run/id r) :completed {:reason :silent}))
        "the first write was reported refused")
    (let [stored (store/-load-run delegate (store/conversation-id room) (:run/id r))]
      (is (= :completed (:run/status stored)) "although it was stored")
      (let [deadline (+ (System/currentTimeMillis) 3000)]
        (while (and (seq (run/active-runs :run-lost-receipt))
                    (< (System/currentTimeMillis) deadline))
          (Thread/sleep 10)))
      (is (empty? (run/active-runs :run-lost-receipt))
          "the retry carries the same end, so the store accepts it")
      (is (= (:run/ended-at stored)
             (:run/ended-at (run/run room (:run/id r))))))
    (d/close-room! room)))

;; ---------------------------------------------------------------------------
;; Runs owned by a task (spec-v2 R7, R9, R2)

(defn- await-run-end
  "Wait (a lifecycle watch, not a poll) until Run `run-id` is no longer live."
  [run-id ms]
  (let [ended (promise) key (Object.)]
    (run/watch-runs! key (fn [{:keys [type run runs]}]
                           (when (or (and (= :runs/snapshot type) (not-any? #(= run-id (:run/id %)) runs))
                                     (and (= :run/finished type) (= run-id (:run/id run))))
                             (deliver ended true))))
    (try (deref ended ms false) (finally (run/unwatch-runs! key)))))

(deftest cancelling-an-owned-run-cancels-its-task-and-ends-it-after-the-join
  (let [[room st] (run-room :owned-cancel)
        run-id (:run/id (run/start! room :agent (d/message :alice :agent "work") nil))
        started (promise) exited (atom false) cleanup (atom [])
        h (spindel/with-world (:ctx room)
            (spindel/task (host/blocking (deliver started true)
                                         (try (Thread/sleep 60000)
                                              (finally (Thread/sleep 100) (reset! exited true))))))]
    (try
      (is (true? (run/own! run-id h {:before-finish #(swap! cleanup conj @exited)})))
      (is (identical? h (run/task run-id)))
      (is (true? (deref started 5000 false)))
      (is (true? (run/cancel-run! run-id)) "R7: a request")
      (is (= :cancelling (:run/status (first (run/active-runs :owned-cancel)))))
      (is (true? (await-run-end run-id 5000)))
      (is (true? @exited) "R2: cancelled only after its host work exited")
      (is (= [true] @cleanup) "cleanup ran once after host exit and before the durable end")
      (is (= [:cancelled :cancel-requested]
             ((juxt :run/status :run/reason) (store/-load-run st :owned-cancel run-id))))
      (finally (d/close-room! room)))))

(deftest an-owned-run-ends-with-its-outcome-once-joined
  (let [[room st] (run-room :owned-outcome)
        run-id (:run/id (run/start! room :agent (d/message :alice :agent "work") nil))
        owned (spindel/deferred (:ctx room))
        go (promise)
        ;; own! comes before the work can end: the task waits for it
        h (spindel/with-world (:ctx room)
            (spindel/task (spindel/await owned)
                          (run/settle! run-id :failed {:reason :error :error (ex-info "boom" {})})
                     ;; still running after it settled: the Run stays live
                          (host/blocking (deref go 5000 nil))
                          :done))]
    (try
      (run/own! run-id h)
      (spindel/deliver! owned true)
      (is (false? (await-run-end run-id 200)) "the outcome alone does not end it")
      (deliver go true)
      (is (true? (await-run-end run-id 5000)))
      (is (= [:failed :error "boom"]
             ((juxt :run/status :run/reason :run/error) (store/-load-run st :owned-outcome run-id))))
      (finally (d/close-room! room)))))

(deftest an-owned-run-stopped-without-an-outcome-reads-cancelled
  (let [[room st] (run-room :owned-abandoned)
        run-id (:run/id (run/start! room :agent (d/message :alice :agent "work") nil))
        h (spindel/with-world (:ctx room)
            (spindel/task (spindel/await (spindel/deferred (:ctx room)))))]
    (try
      (run/own! run-id h)
      ;; stopped by its owner, not through the Run
      (spindel/cancel-task! h)
      (is (true? (await-run-end run-id 5000)))
      (is (= [:cancelled :abandoned]
             ((juxt :run/status :run/reason) (store/-load-run st :owned-abandoned run-id))))
      (finally (d/close-room! room)))))

(deftest a-cancel-requested-before-the-task-applies-at-once
  (let [[room st] (run-room :owned-sticky)
        run-id (:run/id (run/start! room :agent (d/message :alice :agent "work") nil))
        _ (run/cancel-run! run-id)
        h (spindel/with-world (:ctx room)
            (spindel/task (spindel/await (spindel/deferred (:ctx room)))))]
    (try
      (run/own! run-id h)
      (is (true? (await-run-end run-id 5000)))
      (is (= :cancelled (:run/status (store/-load-run st :owned-sticky run-id))))
      (finally (d/close-room! room)))))

(deftest temporary-cancel-hook-live-states
  (let [[room _] (run-room :hook-states)
        id (:run/id (run/start! room :agent (random-uuid) nil))
        calls (atom [])]
    (try
      (let [withdraw! (run/register-cancel-hook! id :key #(swap! calls conj :withdrawn))]
        (is (fn? withdraw!))
        (when (fn? withdraw!)
          (is (true? (withdraw!)))
          (is (false? (withdraw!)))))
      (is (run/cancel-run! id))
      (let [withdraw! (run/register-cancel-hook! id :key #(swap! calls conj :sticky))]
        (is (fn? withdraw!))
        (is (= [:sticky] @calls))
        (when (fn? withdraw!)
          (is (false? (withdraw!)))))
      (is (run/cancel-run! id))
      (is (= [:sticky] @calls))
      (run/finish! id :cancelled)
      (is (nil? (run/register-cancel-hook! id :key #(swap! calls conj :dead))))
      (finally
        (run/finish! id :cancelled)
        (d/close-room! room)))))

(deftest claimed-hook-survives-withdrawal-and-a-new-incarnation
  (let [[room _] (run-room :hook-first)
        [replacement _] (run-room :hook-second)
        id (:run/id (run/start! room :agent (random-uuid) nil))
        cancelling (promise)
        allow-callback (promise)
        calls (atom [])
        hook #(swap! calls conj :called)
        watch-key (random-uuid)
        old-withdraw! (run/register-cancel-hook! id :key hook)]
    (try
      (let [superseded! old-withdraw!
            old-withdraw! (run/register-cancel-hook! id :key hook)]
        (is (fn? superseded!))
        (when (fn? superseded!)
          (is (false? (superseded!))))
        (run/watch-runs!
         watch-key (fn [{:keys [type run]}]
                     (when (and (= :run/cancel-requested type) (= id (:run/id run))
                                (= (:id room) (:run/room run)))
                       (run/finish! id :cancelled)
                       (run/start! replacement :agent (random-uuid) nil {:id id})
                       (deliver cancelling (run/register-cancel-hook! id :key hook))
                       (deref allow-callback 5000 ::timeout))))
        (let [request (future (run/cancel-room-run! (:id room) id))]
          (try
            (is (fn? (deref cancelling 5000 ::timeout)))
            (finally (deliver allow-callback true)))
          (is (true? (deref request 5000 ::timeout))))
        (is (fn? old-withdraw!))
        (when (fn? old-withdraw!)
          (is (false? (old-withdraw!))))
        (is (= [:called] @calls))
        (is (run/cancel-room-run! (:id replacement) id))
        (is (= [:called :called] @calls)))
      (finally
        (deliver allow-callback true)
        (run/unwatch-runs! watch-key)
        (run/finish! id :cancelled)
        (d/close-room! replacement)
        (d/close-room! room)))))

(deftest cancellation-claims-hooks-supplied-at-native-admission
  (let [[room _] (run-room :native-admission-hook)
        called (atom 0)
        id (:run/id (run/start! room :agent (random-uuid) nil
                                {:native-controls {:cancel-hooks {:probe #(swap! called inc)}}}))]
    (try
      (is (true? (run/cancel-run! id)))
      (is (true? (run/cancel-run! id)))
      (is (= 1 @called))
      (finally
        (run/finish! id :cancelled)
        (d/close-room! room)))))

(deftest room-effects-require-the-original-admitted-run
  (let [[room _] (run-room :effect-owner)
        id (:run/id (run/start! room :researcher (d/message :alice :researcher "go") nil))]
    (try
      (let [{:keys [actor check!]} (run/effect-owner room id)]
        (is (= :researcher actor))
        (is (nil? (check!)))
        (is (thrown? Exception (run/effect-owner (assoc room :incarnation (random-uuid)) id)))
        (is (thrown? Exception (run/effect-owner (assoc room :store (memory/make)) id)))
        (run/close-room-admission! room)
        (is (thrown? Exception (check!)))
        (run/finish! id :completed)
        (is (thrown? Exception (check!))))
      (finally
        (run/finish! id :completed)
        (d/close-room! room)))))
