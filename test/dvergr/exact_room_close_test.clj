(ns dvergr.exact-room-close-test
  "Room close: a room is a world whose scope owns everything it runs. Close
   joins all of it against one deadline (a stuck close reports what is open
   and keeps the room reachable), nothing outlives a closed room, and the
   registry slot is reserved for exactly the registered incarnation."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as discourse]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.memory :as memory]
            [dvergr.rooms.facts :as facts]
            [dvergr.rooms.messages :as msgs]
            [dvergr.rooms.scheduler :as rsched]
            [dvergr.rooms.tree :as tree]
            [dvergr.runtime.bus :as bus]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [dvergr.runtime.room-scope :as room-scope]
            [dvergr.rooms :as rooms]
            [dvergr.rooms.forks :as forks]
            [dvergr.substrate.geschichte :as geschichte]
            [dvergr.test-support :as test-support]
            [geschichte.repo :as repo]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.rooms.settlement :as settlement]
            [dvergr.test-world :as tw])
  (:import [java.util.concurrent CountDownLatch]))

(defn- failure [f] (try (f) nil (catch Throwable error error)))

(defn- fixture [f]
  (let [owned (atom [])
        make! (fn [id]
                (let [room (discourse/make-room {:id id :ctx (rctx/world) :store (memory/make)})]
                  (swap! owned conj room) room))]
    (try (f make!)
         (finally
           (doseq [room (reverse @owned)
                   :when (or (identical? room (registry/lookup (:id room)))
                             (get-in @(:meta room) [:dvergr/fork-transfer-state :registry-removed?]))]
             (discourse/close-room! room))))))

(defn- admission [room]
  (run/admission room))

(defn- await-uninterruptibly! [^CountDownLatch gate interrupted]
  (loop []
    (when-not (try (.await gate) true
                   (catch InterruptedException _ (deliver interrupted true) false))
      (recur))))

(defmacro ^:private with-lost-removal-ack
  "Run `body` while the registry removal of `id` commits but its
   acknowledgement throws (once): a state watch that fails after the commit."
  [id & body]
  `(let [lost?# (atom false) key# (gensym "lost-ack")]
     (add-watch @#'registry/registry key#
                (fn [_# _# old# new#]
                  (when (and (get-in old# [:rooms ~id]) (nil? (get-in new# [:rooms ~id]))
                             (compare-and-set! lost?# false true))
                    (throw (ex-info "Removal committed; ACK lost" {})))))
     (try ~@body (finally (remove-watch @#'registry/registry key#)))
     @lost?#))

;; ---------------------------------------------------------------------------
;; The contract: close joins everything the room ran

(deftest close-joins-everything-the-room-ran
  (fixture
   (fn [make!]
     (let [room (make! (keyword (str "joins-" (random-uuid))))
           handler-started (promise) handler-interrupted (promise)
           listener-started (promise) listener-interrupted (promise)
           host-task-started (promise)
           gate (CountDownLatch. 1)
           blocker (fn [started interrupted]
                     (deliver started true)
                     (try (.await gate) (catch InterruptedException _ (deliver interrupted true))))]
       ;; a participant whose handler is in a blocking call
       (discourse/join room (discourse/participant
                             {:id :worker
                              :on-message (fn [_ _]
                                            (spindel/blocking #(blocker handler-started handler-interrupted)))}))
       ;; a listener whose callback is running
       (discourse/on-each-message room (fn [_] (blocker listener-started listener-interrupted)))
       ;; a task the room runs on its own
       (let [task (discourse/spawn-in! room #(spindel/task (deliver host-task-started true) (spindel/sleep 600000)))]
         (discourse/post! room (discourse/message :human :worker "work" nil))
         (is (true? (deref handler-started 3000 ::timeout)))
         (is (true? (deref listener-started 3000 ::timeout)))
         (is (true? (deref host-task-started 3000 ::timeout)))
         (let [t0 (System/nanoTime)]
           (is (nil? (discourse/close-room! room)) "the close completed")
           (is (< (/ (- (System/nanoTime) t0) 1e6) 5000.0) "cancellation, not waiting out the work"))
         (testing "everything it ran was cancelled and has physically exited"
           (is (true? (deref handler-interrupted 0 ::not-interrupted)))
           (is (true? (deref listener-interrupted 0 ::not-interrupted)))
           (is (true? (spindel/await-joined task 0 false)))
           (is (spindel/complete? (:ctx room)) "the room's world is complete")))
       (testing "nothing outlives a closed room"
         (is (nil? (registry/lookup (:id room))))
         (is (discourse/room-closed? room))
         (is (some? (failure #(discourse/post! room (discourse/message :human nil "late" nil)))))
         (is (some? (failure #(discourse/spawn-in! room (fn [] (spindel/task nil)))))
             "the released world admits no new work"))))))

(deftest a-stuck-close-reports-what-is-open-and-keeps-the-room-reachable
  (fixture
   (fn [make!]
     (let [room (make! (keyword (str "stuck-" (random-uuid))))
           gate (CountDownLatch. 1) entered (promise) interrupted (promise)]
       ;; host work that ignores interruption
       (discourse/on-each-message room (fn [_] (deliver entered true) (await-uninterruptibly! gate interrupted)))
       (discourse/post! room (discourse/message :human nil "block" nil))
       (is (true? (deref entered 3000 ::timeout)))
       (let [result (discourse/close-room! room {:deadline-ms 200})]
         (is (= :stuck (:status result)))
         (is (= (:id room) (:room-id result)))
         (is (= {:world :running} (:open result)) "what is still open")
         (is (true? (deref interrupted 1000 ::timeout)) "it was asked to stop"))
       (testing "the room stays registered, fenced and reachable"
         (is (identical? room (registry/lookup (:id room))))
         (is (= :stuck (get-in @(:meta room) [:dvergr/fork-transfer-state :state])))
         (is (not (spindel/complete? (:ctx room))))
         (is (some? (failure #(discourse/post! room (discourse/message :human nil "late" nil))))))
       (testing "a later close joins it"
         (.countDown gate)
         (is (nil? (discourse/close-room! room {:deadline-ms 5000})))
         (is (spindel/complete? (:ctx room)))
         (is (nil? (registry/lookup (:id room))))
         (is (discourse/room-closed? room)))))))

(deftest a-stuck-host-operation-is-reported-open
  (fixture
   (fn [make!]
     (let [room (make! (keyword (str "stuck-host-" (random-uuid))))
           gate (CountDownLatch. 1) entered (promise) interrupted (promise)
           op (future ((requiring-resolve 'dvergr.runtime.preparation/with-host-operation!)
                       room (fn [_] (deliver entered true) (await-uninterruptibly! gate interrupted))))]
       (is (true? (deref entered 3000 ::timeout)))
       (let [{:keys [status open]} (discourse/close-room! room {:deadline-ms 200})]
         (is (= :stuck status))
         (is (= [:host-operation] (mapv :kind (:host-operations open)))))
       (.countDown gate)
       (deref op 3000 nil)
       (is (nil? (discourse/close-room! room)))))))

(deftest closing-a-room-closes-the-none-forks-in-its-world
  (fixture
   (fn [make!]
     (let [parent (make! (keyword (str "parent-" (random-uuid))))
           _ (discourse/join parent (discourse/echo :echo))
           fork (discourse/fork-room parent {:isolation :none})]
       (is (some? (:scope fork)) "a :none fork runs under an owner in its parent's world")
       (is (identical? (:ctx parent) (:ctx fork)))
       (discourse/post! fork (discourse/message :human :echo "in fork" nil))
       (is (nil? (discourse/close-room! parent)))
       (is (nil? (registry/lookup (:id fork))))
       (is (discourse/room-closed? fork))
       (is (room-scope/joined? (:scope fork)))
       (is (spindel/complete? (:ctx parent)))))))

(deftest closing-a-none-fork-leaves-its-parent-running
  (fixture
   (fn [make!]
     (let [parent (make! (keyword (str "parent-" (random-uuid))))
           _ (discourse/join parent (discourse/echo :echo))
           fork (discourse/fork-room parent {:isolation :none})
           replies #(->> (discourse/log %) (map :content) (filter #{"echo: x"}) count)]
       (discourse/post! fork (discourse/message :human :echo "x" nil))
       (is (nil? (discourse/close-room! fork)))
       (is (room-scope/joined? (:scope fork)) "the fork's owner and its work are joined")
       (is (not (spindel/complete? (:ctx parent))))
       (discourse/post! parent (discourse/message :human :echo "x" nil))
       (let [deadline (+ (System/currentTimeMillis) 3000)]
         (while (and (zero? (replies parent)) (< (System/currentTimeMillis) deadline))
           (Thread/sleep 10)))
       (is (= 1 (replies parent)) "the parent's participant still answers")))))

;; K3: host work a body runs (`blocking`, the `offload` effect) is a resource
;; of its task, so closing a `:none` fork (cancel + join of its owner) waits
;; for it; with the engine's `blocking` computation the owner reported joined
;; while the work still ran (review item 1).
(deftest closing-a-none-fork-joins-its-reply-blocked-in-host-work
  (fixture
   (fn [make!]
     (let [parent (make! (keyword (str "parent-" (random-uuid))))
           fork (discourse/fork-room parent {:isolation :none})
           gate (CountDownLatch. 1) entered (promise) interrupted (promise) exited (promise)
           prober (discourse/participant
                   {:id :prober
                    :on-message
                    (fn [p _]
                      ;; the reply's emission callback is host work that
                      ;; ignores interruption
                      (let [token (discourse/reply-obligation!
                                   p {:on-emitted (fn [_]
                                                    (deliver entered true)
                                                    (try (await-uninterruptibly! gate interrupted)
                                                         (finally (deliver exited true))))})]
                        (spindel/task (discourse/carry-obligation {:content "r"} token))))})]
       (discourse/join fork prober)
       (discourse/post! fork (discourse/message :human :prober "x" nil))
       (is (true? (deref entered 3000 ::timeout)))
       (testing "while the work runs the close is stuck"
         (let [result (discourse/close-room! fork {:deadline-ms 200})]
           (is (= :stuck (:status result)))
           (is (= :fork-owner-running (get-in result [:open :world])))
           (is (true? (deref interrupted 1000 ::timeout)) "it was asked to stop")
           (is (not (realized? exited)))
           (is (not (room-scope/joined? (:scope fork) 100)))))
       (testing "a close returns only after the work exited"
         (future (Thread/sleep 300) (.countDown gate))
         (is (nil? (discourse/close-room! fork {:deadline-ms 5000})))
         (is (realized? exited) "the host work exited before the close returned")
         (is (room-scope/joined? (:scope fork))))
       (is (not (spindel/complete? (:ctx parent))) "the parent runs on")))))

(deftest replies-are-admitted-while-tearing-down-and-refused-once-stuck
  ;; M10, Q11: a reply to a message admitted before the fence is admitted
  ;; until the close joins; once the close is stuck, replies are refused
  (fixture
   (fn [make!]
     (let [parent (make! (keyword (str "replies-" (random-uuid))))
           gate (spindel/deferred (:ctx parent))
           entered (promise)
           bot (discourse/join parent (discourse/participant
                                       {:id :bot
                                        :on-message (fn [_ _]
                                                      (spindel/task (deliver entered true)
                                                                    (spindel/await gate)
                                                                    {:content "late reply"}))}))
           ;; a fork in the parent's world whose close is held by host work
           ;; that ignores interruption: the parent's close stays fenced
           ;; (tearing down) while it closes the fork
           fork (discourse/fork-room parent {:isolation :none :clone-participants? false})
           fork-gate (CountDownLatch. 1) fork-entered (promise) fork-interrupted (promise)
           tearing-down (promise)]
       (discourse/on-each-message fork (fn [_] (deliver fork-entered true) (await-uninterruptibly! fork-gate fork-interrupted)))
       (discourse/post! fork (discourse/message :human nil "hold" nil))
       (is (true? (deref fork-entered 3000 ::timeout)))
       (discourse/post! parent (discourse/message :human :bot "go" nil))
       (is (true? (deref entered 3000 ::timeout)))
       (add-watch (:meta parent) ::tearing-down
                  (fn [_ _ _ m] (when (= :tearing-down (get-in m [:dvergr/fork-transfer-state :state]))
                                  (deliver tearing-down true))))
       (let [pos (bus/tail-position (:bus parent))
             closing (future (discourse/close-room! parent {:deadline-ms 1500}))]
         (is (true? (deref tearing-down 3000 ::timeout)))
         (spindel/deliver! gate true)
         (let [[reply] (spindel/value pos 3000 nil)]
           (is (= "late reply" (:content reply)) "the reply is admitted while the room tears down"))
         (is (= :stuck (:status (deref closing 5000 ::timeout)))))
       (remove-watch (:meta parent) ::tearing-down)
       (testing "after :stuck replies are refused, also when the close resumes"
         (let [refused #(:type (ex-data (failure (fn [] (#'discourse/emit-reply! parent bot {:content "after"} nil)))))]
           (is (= ::discourse/reply-refused (refused)))
           (.countDown fork-gate)
           (is (nil? (discourse/close-room! parent {:deadline-ms 5000})))
           (is (= ::discourse/reply-refused (refused)) "a closed room admits no reply")))))))

(deftest post-batch-goes-through-the-room-admission
  ;; M8, M10: thread root and :type are stamped at the room boundary, a
  ;; fenced room refuses the batch, and a body cannot call it
  (fixture
   (fn [make!]
     (let [room (make! (keyword (str "batch-" (random-uuid))))
           root (discourse/message :human :x "root" nil)
           child (discourse/message :human :x "child" (:id root))
           [r c] (discourse/post-batch! room [root child])]
       (is (= :user/message (:type r) (:type c)))
       (is (= (:id root) (:thread-root-id c)) "the child takes its parent's root from the same batch")
       (is (= [(:id root) (:id root)] (mapv :thread-root-id (filter #(#{(:id root) (:id child)} (:id %)) (discourse/log room)))))
       (is (= ::discourse/post-in-body
              (:type (ex-data (failure #(spindel/value (spindel/with-world (:ctx room)
                                                         (spindel/task (discourse/post-batch! room [(discourse/message :human :x "b" nil)])))
                                                       3000 nil))))))
       (is (nil? (discourse/close-room! room)))
       (is (some? (failure #(discourse/post-batch! room [(discourse/message :human :x "late" nil)]))))))))

(deftest a-parent-close-reports-its-stuck-forks-and-keeps-them
  ;; L3, L8 (review item 9): a fork whose close is stuck (here a host
  ;; operation that ignores interruption, outside the world) is closed again
  ;; after the parent's join; still stuck, it is reported in the parent's
  ;; :open and both stay registered. A later close resumes both.
  (fixture
   (fn [make!]
     (let [parent (make! (keyword (str "parent-" (random-uuid))))
           fork (discourse/fork-room parent {:isolation :none})
           gate (CountDownLatch. 1) entered (promise) interrupted (promise)
           op (future ((requiring-resolve 'dvergr.runtime.preparation/with-host-operation!)
                       fork (fn [_] (deliver entered true) (await-uninterruptibly! gate interrupted))))]
       (is (true? (deref entered 3000 ::timeout)))
       (let [{:keys [status open]} (discourse/close-room! parent {:deadline-ms 300})]
         (is (= :stuck status))
         (is (= [:host-operation] (mapv :kind (get-in open [:forks (:id fork) :host-operations])))
             "the stuck fork is reported in the parent's :open")
         (is (spindel/complete? (:ctx parent)) "the parent's own world joined"))
       (is (identical? parent (registry/lookup (:id parent))))
       (is (identical? fork (registry/lookup (:id fork))) "the fork stays registered, not orphaned")
       (.countDown gate)
       (deref op 3000 nil)
       (is (nil? (discourse/close-room! parent {:deadline-ms 5000})))
       (is (nil? (registry/lookup (:id fork))))
       (is (discourse/room-closed? fork))
       (is (nil? (registry/lookup (:id parent))))))))

(deftest host-operations-refuse-inside-a-body
  ;; H2, O1 (review item 11): from a body the work would become a child of
  ;; the caller's run, possibly in another world
  (fixture
   (fn [make!]
     (let [room (make! (keyword (str "host-only-" (random-uuid))))
           in-body (fn [f] (:type (ex-data (failure #(spindel/value (spindel/with-world (:ctx room)
                                                                      (spindel/task (f)))
                                                                    3000 nil)))))]
       (is (= ::host/requires-host (in-body #(room-scope/spawn! (:ctx room) nil (fn [] (spindel/task nil))))))
       (is (= ::host/requires-host (in-body #(discourse/join room (discourse/echo :bot)))))
       (is (= ::host/requires-host (in-body #(discourse/on-each-message room identity))))
       (is (= ::host/requires-host (in-body #(bus/post! (:bus room) {:to nil :content "x"}))))
       (is (= ::host/requires-host (in-body #(discourse/leave room :nobody))))
       (is (empty? @(:participants room)) "nothing was joined")))))

(defn- host-records
  "What the per-room host registries hold for `room-id`."
  [room-id]
  {:messages (get @@#'msgs/room-signals room-id)
   :facts (get @@#'facts/feeds room-id)
   :scheduler (get @@#'rsched/room-schedulers room-id)
   :tree (get @@#'tree/watched room-id)})

(deftest per-room-host-registries-end-with-the-incarnation
  ;; §12, L4, L8 (review item 8)
  (fixture
   (fn [make!]
     (testing "a replacement incarnation's records outlive its predecessor's end"
       (let [id (keyword (str "replaced-" (random-uuid)))
             room (make! id)
             signal (msgs/messages-signal room)
             _ (registry/unregister! id)
             replacement (make! id)
             current #(into {} (map (fn [[k v]] [k (:incarnation v)])) (dissoc (host-records id) :tree))
             mine {:messages (:incarnation replacement) :facts (:incarnation replacement)
                   :scheduler [(:incarnation replacement) (spindel/world-id (:ctx replacement))]}]
         (is (not (identical? signal (msgs/messages-signal replacement))))
         (is (= mine (current)))
         (spindel/release-world! (:ctx room))
         (is (true? (spindel/await-complete (:ctx room) 3000 false)))
         (is (= mine (current)) "the predecessor's end drops nothing of the replacement's")))
     (testing "a stuck room's records go when its world completes, before any unregister"
       (let [room (make! (keyword (str "stuck-records-" (random-uuid))))
             ;; the transcript fold starts when a frontend first asks for it
             _ (msgs/messages-signal room)
             gate (CountDownLatch. 1) entered (promise) interrupted (promise)]
         (is (every? some? (vals (host-records (:id room)))) "registration and the transcript request made them")
         (discourse/on-each-message room (fn [_] (deliver entered true) (await-uninterruptibly! gate interrupted)))
         (discourse/post! room (discourse/message :human nil "block" nil))
         (is (true? (deref entered 3000 ::timeout)))
         (is (= :stuck (:status (discourse/close-room! room {:deadline-ms 200}))))
         (.countDown gate)
         (is (true? (spindel/await-complete (:ctx room) 3000 false)))
         (is (identical? room (registry/lookup (:id room))) "still registered: no unregister hook ran")
         (is (= {:messages nil :facts nil :scheduler nil} (dissoc (host-records (:id room)) :tree)))
         (is (some? (get (.getWatches ^clojure.lang.IRef (:meta room)) :dvergr.rooms.tree/tree)))
         (is (nil? (discourse/close-room! room)))
         (is (nil? (:tree (host-records (:id room)))))
         (is (nil? (get (.getWatches ^clojure.lang.IRef (:meta room)) :dvergr.rooms.tree/tree))
             "the tree's watches go with the unregister"))))))

(deftest a-spawn-request-to-a-joined-owner-fails-at-once
  ;; K5, review item 4: no hard deref timeout and no lost wakeup
  (let [w (rctx/world) owner (room-scope/start! w)]
    (try
      (is (some? (room-scope/spawn! w owner #(spindel/task nil))) "a running owner runs the request")
      (is (true? (room-scope/close! owner 2000)))
      (let [t0 (System/nanoTime)
            error (failure #(room-scope/spawn! w owner (fn [] (spindel/task nil))))]
        (is (= ::room-scope/closed (:type (ex-data error))))
        (is (< (/ (- (System/nanoTime) t0) 1e6) 1000.0) "it fails at once, not after a timeout"))
      (finally (spindel/release-world! w)))))

(deftest leave-joins-the-host-work-it-cancels
  (fixture
   (fn [make!]
     (let [room (make! (keyword (str "leave-" (random-uuid))))
           gate (CountDownLatch. 1) entered (promise) interrupted (promise) exited (promise)
           joined (discourse/join
                   room (discourse/participant
                         {:id :worker
                          :on-message (fn [_ _]
                                        (spindel/task
                                         (host/blocking
                                          (deliver entered true)
                                          (try (await-uninterruptibly! gate interrupted)
                                               (finally (deliver exited true))))))}))]
       (discourse/post! room (discourse/message :human :worker "work" nil))
       (is (true? (deref entered 3000 ::timeout)))
       (future (Thread/sleep 300) (.countDown gate))
       (is (nil? (discourse/leave room :worker)))
       (is (true? (deref interrupted 0 ::not-interrupted)) "the work was interrupted")
       (is (realized? exited) "leave returned after the work exited")
       (is (true? (spindel/await-joined (:process joined) 5000 false)) "the participant is joined")))))

;; ---------------------------------------------------------------------------
;; The registry slot: exactly the registered incarnation

(deftest stale-close-cannot-fence-a-replacement-before-reporting-staleness
  (fixture
   (fn [make!]
     (let [id (keyword (str "stale-" (random-uuid))) old (make! id)]
       (registry/unregister! id)
       (let [replacement (make! id) metadata @(:meta old)
             error (failure #(discourse/close-room! old))]
         (is (= ::registry/stale-incarnation (:type (ex-data error))))
         (is (= :open (admission replacement)))
         (is (= :open (admission old)) "the stale close fenced nothing")
         (is (identical? replacement (registry/lookup id)))
         (is (= metadata @(:meta old))))))))

(deftest entire-close-reserves-only-its-slot-without-holding-the-global-monitor
  (fixture
   (fn [make!]
     (let [id (keyword (str "closing-" (random-uuid))) room (make! id)
           entered (promise) release (promise) join @#'discourse/join-room!]
       (with-redefs-fn
         {#'discourse/join-room!
          (fn [r & args]
            (when (identical? room r)
              (deliver entered true)
              (when (= ::timeout (deref release 5000 ::timeout)) (throw (ex-info "Test latch timed out" {}))))
            (apply join r args))}
         (fn []
           (let [closing (future (discourse/close-room! room))]
             (try
               (is (true? (deref entered 5000 ::timeout)))
               (is (= ::registry/lifecycle-in-progress
                      (:type (ex-data (failure #(registry/register! (assoc room :incarnation (random-uuid))))))))
               (is (= ::registry/lifecycle-in-progress
                      (:type (ex-data (failure #(registry/unregister! id))))))
               (let [other (make! (keyword (str "unrelated-" (random-uuid))))]
                 (is (identical? other (registry/lookup (:id other))))
                 (is (nil? (discourse/close-room! other))))
               (finally (deliver release true)))
             (is (nil? (deref closing 5000 ::timeout)))
             (is (nil? (registry/lookup id))))))))))

(deftest close-capability-cannot-escape-its-thread-or-dynamic-extent
  (fixture
   (fn [make!]
     (let [room (make! (keyword (str "extent-" (random-uuid))))
           expired (registry/with-close-reservation!
                     room :registered
                     (fn [cap]
                       (is (= ::registry/invalid-close-extent
                              (:type (ex-data @(future (failure (:unregister! cap)))))))
                       cap))]
       (is (= ::registry/invalid-close-extent (:type (ex-data (failure (:unregister! expired))))))
       (is (= ::registry/invalid-close-extent (:type (ex-data (failure (:removed? expired))))))
       (is (identical? room (registry/lookup (:id room))))))))

(deftest a-resumed-close-reserves-its-slot-until-joined
  (fixture
   (fn [make!]
     (let [id (keyword (str "resumed-" (random-uuid))) room (make! id)
           gate (CountDownLatch. 1) entered (promise)]
       (discourse/on-each-message room (fn [_] (deliver entered true) (await-uninterruptibly! gate (promise))))
       (discourse/post! room (discourse/message :human nil "block" nil))
       (is (true? (deref entered 3000 ::timeout)))
       (is (= :stuck (:status (discourse/close-room! room {:deadline-ms 100}))))
       (let [joining (promise) release (promise) join @#'discourse/join-room!]
         (with-redefs-fn
           {#'discourse/join-room!
            (fn [r & args]
              (when (identical? room r)
                (deliver joining true)
                (when (= ::timeout (deref release 5000 ::timeout)) (throw (ex-info "Test latch timed out" {}))))
              (apply join r args))}
           (fn []
             (let [retry (future (discourse/close-room! room))]
               (try
                 (is (true? (deref joining 5000 ::timeout)))
                 (is (= ::registry/lifecycle-in-progress
                        (:type (ex-data (failure #(registry/register! (assoc room :incarnation (random-uuid))))))))
                 (is (= ::registry/lifecycle-in-progress
                        (:type (ex-data (failure #(discourse/close-room! room))))))
                 (finally (.countDown gate) (deliver release true)))
               (is (nil? (deref retry 5000 ::timeout)))))))
       (is (discourse/room-closed? room))))))

(deftest a-failed-join-releases-the-reservation-and-keeps-the-recovery-owner
  (fixture
   (fn [make!]
     (let [room (make! (keyword (str "failed-join-" (random-uuid))))
           join @#'discourse/join-room!]
       (with-redefs-fn {#'discourse/join-room!
                        (fn [& args] (apply join args) (throw (ex-info "Join ACK failed" {})))}
         #(is (some? (failure (fn [] (discourse/close-room! room))))))
       (is (identical? room (registry/lookup (:id room))))
       (is (= :recovery-required (get-in @(:meta room) [:dvergr/fork-transfer-state :state])))
       (is (nil? (discourse/close-room! room)))
       (is (discourse/room-closed? room))))))

(deftest committed-registry-removal-with-lost-ack-only-records-the-close-on-retry
  (fixture
   (fn [make!]
     (let [id (keyword (str "lost-removal-" (random-uuid))) room (make! id)]
       (is (true? (with-lost-removal-ack id
                    (is (some? (failure #(discourse/close-room! room)))))))
       (is (true? (get-in @(:meta room) [:dvergr/fork-transfer-state :registry-removed?])))
       (is (spindel/complete? (:ctx room)) "everything was joined before the removal")
       (is (nil? (discourse/close-room! room)))
       (is (discourse/room-closed? room))
       ;; Post-removal hooks ran despite the lost ACK, so the old sandbox-work
       ;; lifecycle does not block a fresh incarnation.
       (let [replacement (make! id)] (is (identical? replacement (registry/lookup id))))))))

(deftest removed-close-retry-never-adopts-a-replacement
  (fixture
   (fn [make!]
     (let [id (keyword (str "replaced-recovery-" (random-uuid))) old (make! id)]
       (with-lost-removal-ack id (is (some? (failure #(discourse/close-room! old)))))
       (let [replacement (make! id) before @(:meta replacement)
             error (failure #(discourse/close-room! old))]
         (is (= ::registry/stale-incarnation (:type (ex-data error))))
         (is (= before @(:meta replacement)))
         (is (= :open (admission replacement)))
         (is (identical? replacement (registry/lookup id)))
         (is (nil? (discourse/close-room! replacement))))
       ;; the fixture finishes old once the slot is empty
       ))))

(deftest unconfirmed-removal-cannot-report-success
  (fixture
   (fn [make!]
     (let [id (keyword (str "unconfirmed-" (random-uuid))) room (make! id)
           undone? (atom false) key (gensym "undo")]
       ;; the removal is undone right after it commits: no positive ACK
       (add-watch @#'registry/registry key
                  (fn [_ reg old new]
                    (when (and (get-in old [:rooms id]) (nil? (get-in new [:rooms id]))
                               (compare-and-set! undone? false true))
                      (swap! reg assoc-in [:rooms id] room))))
       (let [error (try (failure #(discourse/close-room! room))
                        (finally (remove-watch @#'registry/registry key)))]
         (is (= ::registry/removal-unconfirmed (:type (ex-data error)))))
       (is (identical? room (registry/lookup id)))
       (is (not (get-in @(:meta room) [:dvergr/fork-transfer-state :registry-removed?])))
       (is (not (discourse/room-closed? room)))
       (is (nil? (discourse/close-room! room)))
       (is (discourse/room-closed? room))))))

;; ---------------------------------------------------------------------------
;; `:ctx` forks (port step 5c): closing a fork ends its runtime only (F11),
;; a room's close ends its forks' runtimes and the end of its world discards
;; them, deleting a room with unsettled forks is refused unless asked to
;; discard them (D3), and the room's runtime never runs in a fork (F9)

(defn- commit-in! [room path text]
  (geschichte/edit-workspace!
   (geschichte/current-workspace (:ctx room))
   (fn [conn]
     (repo/write! conn path (.getBytes ^String text "UTF-8"))
     (repo/stage-all! conn)
     (repo/commit! conn {:message (str "Add " path)})
     :committed)))

(defn- await-status
  "`fork`'s settlement status once it is `status` and, when terminal, its
   hooks ran too (the record turns terminal before them; they unregister
   the fork room)."
  [fork status]
  (let [deadline (+ (System/currentTimeMillis) 10000)]
    (while (and (or (not= status (discourse/fork-status fork))
                    (and (#{:merged :discarded} status) (registry/lookup (:id fork))))
                (< (System/currentTimeMillis) deadline))
      (Thread/sleep 20))
    (discourse/fork-status fork)))

(deftest close-keeps-ctx-forks-unsettled-and-reviewable
  (tw/with-room!
    {:id :forked-parent :systems {"room-repo-forked-parent" {:type :repo}}}
    (fn [parent]
      (let [fork (discourse/fork-room parent {:isolation :ctx})]
        (discourse/join fork (discourse/echo :echo))
        (commit-in! fork "work.txt" "reviewed work")
        (let [token (forks/state-token fork)]
          (is (nil? (discourse/close-room! fork)))
          (testing "its runtime ended"
            (is (discourse/room-closed? fork))
            (is (spindel/complete? (:ctx fork)))
            (is (empty? @(:participants fork))))
          (testing "it stays unsettled, registered and reviewable (F11, D3)"
            (is (= :open (discourse/fork-status fork)))
            (is (identical? fork (registry/lookup (:id fork))))
            (is (= [(:id fork)] (mapv :id (discourse/unsettled-forks parent))))
            (is (= token (forks/state-token fork)) "the reviewed state is still readable")
            (is (= :reviewable (:tier (forks/review fork))))
            (is (contains? (forks/fork-diff fork) (str "room-repo-" (name (:id parent))))))
          (testing "and it settles later"
            (is (= {:ok? true :parent-slug (:slug parent) :parent-id (:id parent)}
                   (forks/merge! fork :expect-state token)))
            (is (= "reviewed work"
                   (String. ^bytes (geschichte/read-workspace! (geschichte/current-workspace (:ctx parent)) #(repo/read % "work.txt"))
                            "UTF-8")))
            (is (nil? (registry/lookup (:id fork))) "its settlement unregistered it")))))))

(deftest a-rooms-close-ends-its-forks-runtimes-and-its-worlds-end-discards-them
  (fixture
   (fn [make!]
     (let [parent (make! (keyword (str "parent-" (random-uuid))))
           live (discourse/fork-room parent {:isolation :ctx})
           closed (discourse/fork-room parent {:isolation :ctx})
           discarded (atom #{})]
       (discourse/join live (discourse/echo :echo))
       (is (nil? (discourse/close-room! closed)))
       (registry/add-unregister-hook! ::forks-gone #(swap! discarded conj %))
       (try
         (is (nil? (discourse/close-room! parent)))
         (is (spindel/complete? (:ctx parent)))
         (is (spindel/complete? (:ctx live)) "the close ended the fork's runtime (L2)")
         (testing "the end of the parent's world discards them (F11)"
           (is (= :discarded (await-status live :discarded)))
           (is (= :discarded (await-status closed :discarded)))
           (is (= :parent-ended (:reason (settlement/status (discourse/fork-handle live)))))
           (is (nil? (registry/lookup (:id live))))
           (is (nil? (registry/lookup (:id closed))))
           (is (= #{(:id live) (:id closed)} (into #{} (filter #{(:id live) (:id closed)}) @discarded))))
         (finally (swap! @#'registry/unregister-hooks dissoc ::forks-gone)))))))

(deftest delete-refuses-with-unsettled-forks-unless-discard-forks
  (fixture
   (fn [make!]
     (let [parent (make! (keyword (str "parent-" (random-uuid))))
           open-fork (discourse/fork-room parent {:isolation :ctx})
           closed-fork (discourse/fork-room parent {:isolation :ctx})]
       (is (nil? (discourse/close-room! closed-fork)))
       (let [refusal (rooms/archive-room! parent)]
         (is (false? (:ok? refusal)))
         (is (string? (:error refusal)))
         (is (= #{(:id open-fork) (:id closed-fork)} (set (:forks refusal)))
             "a closed fork is unsettled too")
         (is (identical? parent (registry/lookup (:id parent))) "the room was not closed")
         (is (not (discourse/room-closed? parent)))
         (is (= :open (discourse/fork-status open-fork))))
       (is (= {:ok? true} (rooms/archive-room! parent {:discard-forks? true})))
       (is (= :discarded (discourse/fork-status open-fork)))
       (is (= :discarded (discourse/fork-status closed-fork)))
       (is (nil? (registry/lookup (:id open-fork))))
       (is (discourse/room-closed? parent))))))

(deftest a-rooms-runtime-never-runs-in-a-fork-of-its-world
  ;; F9: the room's runtime is a fork-local subtree (Z#77): retired in every
  ;; fork of the room's world, whoever makes it, without finalizers or timers
  (fixture
   (fn [make!]
     (let [room (make! (keyword (str "runtime-" (random-uuid))))
           finals (atom [])
           ticks (atom [])
           never (spindel/deferred (:ctx room))]
       (is (true? (spindel/fork-local? (:task (discourse/runtime-owner room))))
           "the room's runtime owner is fork-local")
       (discourse/spawn-in! room #(spindel/task (try (spindel/await never)
                                                     (finally (swap! finals conj (spindel/current-world))))))
       (discourse/spawn-in! room #(spindel/task (loop []
                                                  (swap! ticks conj (spindel/current-world))
                                                  (spindel/sleep 10)
                                                  (recur))))
       (Thread/sleep 50)
       (let [fork (discourse/fork-room room {:isolation :ctx})
             ;; a fork the layer and dvergr did not make (foerster's, SCI's)
             foreign (spindel/fork! (:ctx room))
             in (fn [w] (count (filter #(identical? w %) @ticks)))]
         (spindel/swap-world! foreign assoc ::touched true)
         (spindel/with-world foreign (spindel/task :touched))
         (Thread/sleep 200)
         (is (pos? (in (:ctx room))) "the room's runtime runs in its world")
         (is (zero? (in (:ctx fork))) "nor in the fork room's world")
         (is (zero? (in foreign)) "nor in a fork someone else made")
         (discourse/discard fork)
         (spindel/release-world! foreign)
         (is (true? (spindel/await-complete foreign 10000 false)))
         (is (empty? @finals) "no runtime finalizer ran in either fork")
         (is (nil? (discourse/close-room! room)))
         (is (= [(:ctx room)] @finals) "it runs once, in the room's world, at its close"))))))

(deftest shutdown-reports-a-room-already-closing
  (fixture
   (fn [make!]
     (let [room (make! (keyword (str "shutdown-" (random-uuid))))
           started (promise) interrupted (promise)
           gate (CountDownLatch. 1)]
       (discourse/on-each-message room (fn [_]
                                         (deliver started true)
                                         (await-uninterruptibly! gate interrupted)))
       (discourse/post! room (discourse/message :human nil "hold" nil))
       (try
         (is (true? (deref started 5000 false)))
         (let [closing (future (discourse/close-room! room {:deadline-ms 10000}))]
           (try
             (is (true? (deref interrupted 5000 false)))
             (with-redefs [registry/list-rooms (constantly [room])]
               (is (= {:closed [] :stuck {(:id room) {:settling true}}}
                      (discourse/close-registered-rooms! {:deadline-ms 0}))))
             (is (identical? room (registry/lookup (:id room))))
             (finally (.countDown gate)))
           (is (nil? (deref closing 5000 ::timeout)))
           (is (nil? (registry/lookup (:id room)))))
         (finally (.countDown gate)))))))
