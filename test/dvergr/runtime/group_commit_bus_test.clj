(ns dvergr.runtime.group-commit-bus-test
  "Group commit: concurrent posts share one durable write, publish in post
   order, are durable before they are visible, and fail one by one."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.room.store :as rstore]
            [dvergr.room.store.datahike :as dhs]
            [dvergr.runtime.bus :as bus]
            [datahike.api :as dh]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as d]
            [dvergr.room.store.memory :as memory]
            [dvergr.agent.run :as run]
            [dvergr.runtime.bus-test :refer [new-bus]]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.runtime.host :as host]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.util.concurrent CountDownLatch]))

(defn- post-at-once!
  "Post `msgs` from one thread each, released together; the thrown error or
   nil per message."
  [b msgs]
  (let [latch (CountDownLatch. 1)
        fs (mapv (fn [m] (future (.await latch) (try (bus/post! b m) nil (catch Throwable t t)))) msgs)]
    (.countDown latch)
    (mapv deref fs)))

(deftest concurrent-posts-share-durable-writes-in-post-order
  (let [batches (atom [])
        durable (atom [])
        visible-early (atom 0)
        b (atom nil)
        hook (fn [msgs]
               ;; nothing of this batch is on the log yet: durable first
               (swap! visible-early + (count (filter (set (map :id msgs)) (map :id (bus/log @b)))))
               (Thread/sleep 20)
               (swap! batches conj (count msgs))
               (swap! durable into (map :id msgs))
               (mapv (constantly :inserted) msgs))]
    (reset! b (new-bus {:durable-append! (fn [m] (first (hook [m])))
                        :durable-append-batch! hook}))
    (let [msgs (mapv #(hash-map :id (random-uuid) :to :x :content %) (range 96))
          errors (post-at-once! @b msgs)]
      (is (every? nil? errors))
      (is (= 96 (count (bus/log @b))) "every post is on the log once post! returns")
      (is (= @durable (mapv :id (bus/log @b))) "log order is durable order")
      (is (zero? @visible-early) "no message was visible before its durable write")
      (is (< (count @batches) 96) "concurrent posts shared durable writes")
      (is (some #(> % 1) @batches)))))

(deftest a-failing-message-fails-only-its-post
  (let [bad (random-uuid)
        hook1 (fn [m] (if (= bad (:id m)) :failed :inserted))
        b (new-bus {:durable-append! hook1
                    :durable-append-batch! (fn [msgs] (Thread/sleep 20) (mapv hook1 msgs))})
        msgs (into [{:id bad :to :x :content "bad"}]
                   (map #(hash-map :id (random-uuid) :to :x :content %) (range 7)))
        errors (post-at-once! b msgs)]
    (is (instance? Throwable (first errors)) "the bad message's post fails")
    (is (every? nil? (rest errors)) "the others are published")
    (is (= 7 (count (bus/log b))))
    (is (not-any? #(= bad (:id %)) (bus/log b)))))

(deftest quiesce-waits-for-posts-in-flight
  (let [entered (promise) release (promise)
        b (new-bus {:durable-append! (fn [_] (deliver entered true) @release :inserted)})
        posted (future (bus/post! b {:to :x :content "slow"}))]
    (is (true? (deref entered 2000 false)))
    (let [q (future (bus/quiesce! b) (count (bus/log b)))]
      (Thread/sleep 50)
      (is (not (realized? q)) "quiesce! waits while the post is being written")
      (deliver release true)
      @posted
      (is (= 1 (deref q 2000 ::timeout)) "and returns once the post is on the log"))))

(deftest a-store-writes-a-batch-in-one-transaction
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write :keep-history? false}
        _ (dh/create-database cfg)
        conn (dh/connect cfg)
        _ (schema/ensure-full-schema! conn)
        st (dhs/make conn nil)
        room-id :batch-room
        [a b c] (repeatedly 3 random-uuid)
        msg (fn [id] {:id id :from :customer :to :agent :content (str id)})]
    (try
      (rstore/-store-room! st room-id {:slug "batch-room" :title "T"})
      (rstore/-store-message! st room-id (msg a))
      (let [tx (:max-tx @conn)
            prior (rstore/message-id-snapshot st room-id [(msg a) (msg b)])]
        (is (= [:duplicate :inserted :inserted :duplicate]
               (rstore/store-messages! st room-id [(msg a) (msg b) (msg c) (msg b)]))
            "an existing id and a repeated one are duplicates")
        (is (prior a))
        (is (not (prior b)))
        (is (= (inc tx) (:max-tx @conn)) "one transaction for the batch"))
      (is (= #{(str a) (str b) (str c)}
             (set (map :content (rstore/-list-messages st room-id {})))))
      (let [transact dh/transact
            attempts (atom 0)
            fresh (msg (random-uuid))]
        (with-redefs [dh/transact (fn [conn tx]
                                    (let [report (transact conn tx)]
                                      (when (= 1 (swap! attempts inc))
                                        (throw (ex-info "acknowledgement lost" {})))
                                      report))]
          (is (= [:duplicate :inserted]
                 (rstore/store-messages! st room-id [(msg a) fresh])))
          (is (= 2 @attempts))
          (reset! attempts 0)
          (let [single (msg (random-uuid))]
            (is (= :inserted (rstore/-store-message! st room-id single)))
            (is (= 2 @attempts))
            (is (= :duplicate (rstore/-store-message! st room-id single))))))
      (finally (dh/release conn)))))

(deftest an-authoritative-duplicate-wins-over-the-preflight-snapshot
  (let [b (new-bus {:durable-id-snapshot (constantly #{})
                    :durable-append-batch! (constantly [:duplicate :inserted])})
        msgs (mapv #(d/message :human nil %) ["other writer" "ours"])]
    (doseq [done (bus/enqueue-all! b msgs)]
      (bus/await-post! b done))
    (is (= [(:id (second msgs))] (mapv :id (bus/log b))))))

(deftest room-batch-statuses-follow-event-positions
  (let [store (memory/make)
        room (d/make-room {:id :mixed-batch :ctx (rctx/world) :store store})
        {:keys [durable-append! durable-append-batch!]} (:bus room)
        notice {:type :system/notice :id (random-uuid) :content "transient"}
        a (d/message :human nil "first")
        b (d/message :human nil "second")]
    (try
      (is (nil? (durable-append! notice)))
      (is (= [nil :inserted nil :duplicate :inserted nil]
             (durable-append-batch! [notice a notice a b notice])))
      (is (= :duplicate (durable-append! b)))
      (is (= [(:id a) (:id b)] (mapv :id (d/messages room))))
      (finally (d/close-room! room)))))

(deftest lost-acknowledgement-distinguishes-history-from-a-committed-prefix
  (let [room (d/make-room {:id :lost-ack :ctx (rctx/world) :store (memory/make)})
        b (:bus room)
        [prior fresh tail :as msgs] (mapv #(d/message :human nil %) ["old" "new" "tail"])
        write! rstore/store-messages!]
    (try
      (rstore/-store-message! (:store room) (:id room) prior)
      (with-redefs [rstore/store-messages!
                    (fn [store id batch]
                      (write! store id (take 2 batch))
                      (throw (ex-info "lost acknowledgement" {})))]
        (doseq [done (bus/enqueue-all! b msgs)]
          (bus/await-post! b done)))
      (is (= (mapv :id msgs) (mapv :id (d/messages room))))
      (is (= [(:id fresh) (:id tail)] (mapv :id (d/log room))))
      (finally (d/close-room! room)))))

(deftest lost-status-after-a-failed-or-short-reply
  (doseq [mode [:short :failed]]
    (let [room (d/make-room {:id mode :ctx (rctx/world) :store (memory/make)})
          b (:bus room)
          [old fresh :as msgs] (mapv #(d/message :human nil %) ["old" "fresh"])
          write! rstore/store-messages!]
      (try
        (rstore/-store-message! (:store room) mode old)
        (with-redefs [rstore/store-messages!
                      (fn [store id batch]
                        (let [results (write! store id batch)]
                          (case mode
                            :short (pop results)
                            :failed [:failed :failed])))]
          (doseq [done (bus/enqueue-all! b msgs)]
            (bus/await-post! b done)))
        (is (= [(:id fresh)] (mapv :id (d/log room))) (name mode))
        (finally (d/close-room! room))))))

(deftest a-short-status-vector-cannot-publish-an-unwritten-message
  (let [room (d/make-room {:id :short-batch :ctx (rctx/world) :store (memory/make)})
        prior (d/message :human nil "already durable")
        a (d/message :human nil "first")
        b (d/message :human nil "second")
        attempts (atom 0)]
    (try
      (rstore/-store-message! (:store room) (:id room) prior)
      ;; Keep the reported duplicate and insert. Retry only the unreported tail.
      (with-redefs [rstore/store-messages!
                    (fn [store id msgs]
                      (swap! attempts inc)
                      (mapv #(rstore/-store-message! store id %) (take 2 msgs)))]
        (let [bus (:bus room)]
          (doseq [done (bus/enqueue-all! bus [prior a b])]
            (bus/await-post! bus done))))
      (is (= 1 @attempts))
      (is (= [(:id prior) (:id a) (:id b)] (mapv :id (d/messages room))))
      (is (= [(:id a) (:id b)] (mapv :id (d/log room))))
      (finally (d/close-room! room)))))

(defn- held-store
  "A durable hook like a store's (a second write of an id is :duplicate)
   whose first write waits for `release`, so the posts after it queue into
   one batch; `fail?` marks the ids it refuses."
  [entered release fail?]
  (let [written (atom #{}) first? (atom true)
        one (fn [m] (cond (fail? (:id m)) :failed
                          (contains? @written (:id m)) :duplicate
                          :else (do (swap! written conj (:id m)) :inserted)))]
    {:durable-append! (fn [m] (when (compare-and-set! first? true false) (deliver entered true) @release) (one m))
     :durable-append-batch! (fn [msgs] (mapv one msgs))}))

(defn- post-behind-a-held-commit!
  "Post `msgs` while a first post holds the commit, so they share a batch."
  [b entered release msgs]
  (let [first-post (future (bus/post! b {:id (random-uuid) :to :x :content "first"}))]
    (deref entered 2000 nil)
    (let [latch (CountDownLatch. 1)
          fs (mapv (fn [m] (future (.await latch) (try (bus/post! b m) nil (catch Throwable t t)))) msgs)]
      (.countDown latch)
      (Thread/sleep 100)
      (deliver release true)
      @first-post
      (mapv #(deref % 5000 ::hung) fs))))

(deftest a-partly-failed-batch-publishes-what-it-wrote
  ;; the written message must not be written again: a store reads it back as
  ;; a duplicate, and it would never be published
  (let [bad (random-uuid) entered (promise) release (promise)
        b (new-bus (held-store entered release #{bad}))
        good {:id (random-uuid) :to :x :content "good"}
        errors (post-behind-a-held-commit! b entered release [good {:id bad :to :x :content "bad"}])]
    (is (= 1 (count (remove nil? errors))) "only the bad post fails")
    (is (some #(= (:id good) (:id %)) (bus/log b)) "the good message is published")))

(deftest a-failed-publication-answers-every-poster
  (let [entered (promise) release (promise)
        b (new-bus (held-store entered release #{}))
        boom (random-uuid)
        publish @#'bus/publish!]
    (with-redefs [bus/publish! (fn [bus msg] (if (= boom (:id msg)) (throw (ex-info "mailbox down" {})) (publish bus msg)))]
      (let [msgs (into [{:id boom :to :x :content "boom"}] (map #(hash-map :id (random-uuid) :to :x :content %) (range 5)))
            done (future (post-behind-a-held-commit! b entered release msgs))
            errors (deref done 10000 ::hung)]
        (is (not= ::hung errors) "no poster waits forever")
        (is (not-any? #{::hung} (if (vector? errors) errors [])))
        (is (= 1 (count (remove nil? errors))))
        (is (= 6 (count (bus/log b))) "the first post and the five others are published")))))

(deftest a-repeated-id-in-a-batch-is-published-once
  (let [room (d/make-room {:ctx (rctx/world) :id (keyword (str "batch-dup-" (random-uuid))) :store (memory/make)})
        m (d/message :customer :agent "twice" nil {:role :user})]
    (try
      (d/post-batch! room [m m])
      (is (= 1 (count (filter #(= (:id m) (:id %)) (d/log room))))
          "the first occurrence is published, the repeat is not")
      (finally (d/close-room! room)))))

(deftest nested-operations-of-two-runs-refuse-even-on-one-stripe
  (let [call @#'run/call-with-run-lock
        stripe (Object.)
        [x y] (repeatedly 2 random-uuid)]
    (with-redefs-fn {#'run/run-stripe (fn [_] stripe)}
      (fn []
        (is (= :inner (call :room-a x (fn [] (call :room-a x (fn [] :inner)))))
            "the same Run again is reentrant")
        (is (thrown-with-msg? Exception #"nested inside another Run"
                              (call :room-a x (fn [] (call :room-b y (fn [] :inner)))))
            "another Run inside, sharing the stripe, is refused")))))

(deftest a-store-without-batches-keeps-what-it-wrote-before-a-throw
  ;; the per-message fallback: a later message that throws must not cost
  ;; the earlier, written ones their publication
  (let [room (d/make-room {:ctx (rctx/world) :id (keyword (str "fallback-" (random-uuid))) :store (memory/make)})
        good (d/message :customer :agent "good" nil {:role :user})
        bad (d/message :customer :agent "bad" nil {:role :user :not-a-modelled-key true})]
    (try
      (is (thrown? Exception (d/post-batch! room [good bad])))
      (is (= [(:id good)] (mapv :id (filter #(#{(:id good) (:id bad)} (:id %)) (d/log room))))
          "the written message is published, the refused one is not")
      (finally (d/close-room! room)))))

(defrecord HoldingMessageStore [delegate hold? entered release]
  rstore/PRoomStore
  (-store-room! [_ room-id metadata] (rstore/-store-room! delegate room-id metadata))
  (-load-room [_ id] (rstore/-load-room delegate id))
  (-delete-room! [_ room-id] (rstore/-delete-room! delegate room-id))
  (-list-rooms [_] (rstore/-list-rooms delegate))
  (-store-message! [_ room-id msg]
    ;; the message `hold?` picks waits for `release` before it is written
    (when (hold? msg) (deliver entered true) (deref release 15000 :timeout))
    (rstore/-store-message! delegate room-id msg))
  (-message-thread-root [_ room-id message-id] (rstore/-message-thread-root delegate room-id message-id))
  (-list-messages [_ room-id opts] (rstore/-list-messages delegate room-id opts))
  (-store-run! [_ room-id value] (rstore/-store-run! delegate room-id value))
  (-load-run [_ room-id run-id] (rstore/-load-run delegate room-id run-id))
  (-list-runs [_ room-id opts] (rstore/-list-runs delegate room-id opts)))

(deftest admission-starts-a-write-without-a-waiter
  (let [entered (promise) release (promise)
        msg (d/message :customer :agent "first" nil {:role :user})
        room (d/make-room {:ctx (rctx/world) :id (keyword (str "admit-" (random-uuid)))
                           :store (->HoldingMessageStore (memory/make) #(= (:id msg) (:id %)) entered release)})]
    (try
      (let [handle (d/admit-post! room msg)]
        (is (true? (deref entered 5000 false)))
        (is (d/pending-post? room (:id msg)))
        (is (not (realized? handle)))
        (is (not-any? #(= (:id msg) (:id %)) (d/log room)))
        (let [retry (d/admit-post! room msg)
              reply (d/admit-post! room (d/reply :agent :customer "second" msg))]
          (deliver release true)
          (is (= (:id msg) (:thread-root-id @reply)))
          (is (= (:id msg) (:id @handle) (:id @retry)))
          (is (not (d/pending-post? room (:id msg))))
          (is (realized? handle))
          (is (= [(:id msg) (:id @reply)] (mapv :id (take-last 2 (d/log room)))))))
      (finally (deliver release true) (d/close-room! room)))))

(deftest a-failed-admission-releases-the-message-id
  (let [room (d/make-room {:ctx (rctx/world) :id (keyword (str "admit-error-" (random-uuid))) :store (memory/make)})
        bad (d/message :customer :agent "bad" nil {:role :user :not-a-modelled-key true})]
    (try
      (let [handle (d/admit-post! room bad)]
        (is (thrown? Exception @handle))
        (is (not (d/pending-post? room (:id bad))))
        (is (= (:id bad) (:id (d/post! room (assoc bad :metadata {:role :user}))))))
      (finally (d/close-room! room)))))

(deftest a-reply-to-a-parent-still-being-written-finds-its-root
  (let [root (d/message :customer :agent "root" nil {:role :user})
        parent (d/reply :agent :customer "parent" root)
        entered (promise) release (promise)
        room (d/make-room {:ctx (rctx/world) :id (keyword (str "pending-parent-" (random-uuid)))
                           :store (->HoldingMessageStore (memory/make) #(= (:id parent) (:id %)) entered release)})]
    (try
      (d/post! room root)
      (let [posted (future (d/post! room parent))
            _ (is (true? (deref entered 2000 false)) "the parent's write is held")
            ;; names only its immediate parent (the legacy arity takes it for
            ;; the root): the Room derives the real one
            child (d/message :customer :agent "child" (:id parent))
            child-post (future (d/post! room child))]
        (Thread/sleep 100)
        (deliver release true)
        @posted @child-post
        (is (= (:id root)
               (:thread-root-id (some #(when (= (:id child) (:id %)) %) (d/log room))))
            "the child's root is the parent's root, not the parent"))
      (finally (d/close-room! room)))))

(deftest routing-failure-claims-no-prefix
  (let [room (d/make-room {:id :bad-routing :ctx (rctx/world)})
        first-msg (d/message :sender nil "first")
        bad (d/message :sender nil "invalid" nil {:dvergr/recipients #{}})
        later (d/message :sender nil "later")]
    (try
      (doseq [input [[bad first-msg] [first-msg bad] [first-msg bad later]
                     (lazy-cat [first-msg] (throw (ex-info "input failed" {})))]]
        (is (thrown? Exception (d/post-batch! room input)))
        (is (not (d/pending-post? room (:id first-msg)))))
      (d/post! room later)
      (is (= [(:id later)] (mapv :id (d/messages room))))
      (finally (d/close-room! room)))))

(deftest a-prefix-is-invisible-to-the-committer-during-routing
  (let [room (d/make-room {:id :routing-race :ctx (rctx/world)})
        a (d/message :sender nil "a")
        b (d/message :sender nil "b")
        seen (promise)
        messages (lazy-cat [a] (do (deliver seen (d/pending-post? room (:id a))) [b]))]
    (try
      (d/post-batch! room messages)
      (is (false? @seen))
      (finally (d/close-room! room)))))

(deftest batch-replies-use-the-first-authoritative-parent
  (let [room (d/make-room {:id :batch-roots :ctx (rctx/world)})
        a (d/message :s nil "root")
        b (d/message :s nil "child" (:id a))
        c (d/message :s nil "grandchild" (:id b))
        e (d/message :s nil "last" (:id c))]
    (try
      (d/post-batch! room [a b (assoc b :in-reply-to nil) c])
      (d/post-batch! room [(assoc c :in-reply-to nil) e])
      (is (= (mapv :id [a b c e]) (mapv :id (d/messages room))))
      (is (every? #(= (:id a) (d/thread-root-id %)) (d/messages room)))
      (finally (d/close-room! room)))))

(deftest a-failing-batch-leaves-nothing-admitted
  (let [room (d/make-room {:ctx (rctx/world) :id (keyword (str "batch-fail-" (random-uuid))) :store (memory/make)})
        bad (d/message :customer :agent "bad" nil {:role :user :not-a-modelled-key true})
        goods (repeatedly 3 #(d/message :customer :agent "good" nil {:role :user}))]
    (try
      (is (thrown? Exception (d/post-batch! room (into [bad] goods))))
      (is (empty? @(:pending (:bus room))) "no admitted message is left without a committer")
      (is (= (set (map :id goods)) (set (keep #(when ((set (map :id goods)) (:id %)) (:id %)) (d/log room)))))
      (finally (d/close-room! room)))))

(deftest a-message-failed-before-a-written-one-is-not-retried-after-it
  ;; A batch that fails A (transiently) but writes B: retrying A on its own
  ;; would make it durable after B, while the log has A before B. A fails.
  (let [a (random-uuid) bm (random-uuid) durable (atom []) entered (promise) release (promise)
        first? (atom true)
        b (new-bus
           {:durable-append! (fn [m]
                               (when (compare-and-set! first? true false) (deliver entered true) @release)
                               (swap! durable conj (:id m)) :inserted)
            :durable-append-batch! (fn [msgs]
                                     (mapv (fn [m] (if (= a (:id m)) :failed
                                                       (do (swap! durable conj (:id m)) :inserted)))
                                           msgs))})
        first-post (future (bus/post! b {:id (random-uuid) :to :x :content "first"}))
        _ (deref entered 2000 nil)
        ;; admitted together, A before B, behind the held first commit
        dones (bus/enqueue-all! b [{:id a :to :x :content "a"} {:id bm :to :x :content "b"}])
        _ (deliver release true)
        _ @first-post
        errors (mapv (fn [done] (try (bus/await-post! b done) nil (catch Throwable t t))) dones)]
    (is (= (mapv :id (bus/log b)) @durable) "log order is durable order")
    (is (not-any? #(= a (:id %)) (bus/log b)) "A is not made durable after B")
    (is (= 1 (count (remove nil? errors))) "A's post fails, B's succeeds")))

(deftest a-bus-without-a-store-never-waits-on-the-commit-lock
  ;; nothing to make durable: a post (also from the drain thread) is on the
  ;; log at once, whatever another thread holds
  (let [b (new-bus {})
        ^java.util.concurrent.locks.ReentrantLock lock (:commit-lock b)]
    (.lock lock)
    (try
      (let [f (future (bus/post! b {:id (random-uuid) :to :x :content "free"}))]
        (is (not= ::waited (deref f 2000 ::waited)) "the post did not wait on the commit lock")
        (is (= 1 (count (bus/log b)))))
      (finally (.unlock lock)))))

(deftest a-bus-with-only-the-batch-hook-persists-single-posts
  (let [durable (atom [])
        b (new-bus {:durable-append-batch! (fn [msgs] (swap! durable into (map :id msgs))
                                             (mapv (constantly :inserted) msgs))})
        m {:id (random-uuid) :to :x :content "alone"}]
    (bus/post! b m)
    (is (= [(:id m)] @durable) "a single post is written through the batch hook")
    (is (= [(:id m)] (mapv :id (bus/log b))))))

(deftest a-batch-that-threw-publishes-what-it-wrote
  ;; the store committed, then the write threw (a lost acknowledgement): the
  ;; per-message retry reads the messages back as duplicates, which this
  ;; process never put on the log, so they are published (review item 3)
  (let [written (atom #{}) entered (promise) release (promise) first? (atom true)
        one (fn [m] (if (contains? @written (:id m)) :duplicate (do (swap! written conj (:id m)) :inserted)))
        b (new-bus {:durable-id-snapshot (fn [_] @written)
                    :durable-append! (fn [m] (when (compare-and-set! first? true false) (deliver entered true) @release) (one m))
                    :durable-append-batch! (fn [msgs] (run! one msgs) (throw (ex-info "acknowledgement lost" {})))})
        msgs (mapv #(hash-map :id (random-uuid) :to :x :content %) (range 4))
        errors (post-behind-a-held-commit! b entered release msgs)
        log-ids (mapv :id (bus/log b))]
    (is (every? nil? errors) "every post succeeds")
    (is (= (set log-ids) @written) "every durable message is on the log")
    (is (= (count log-ids) (count (set log-ids))) "once")))

(deftest a-cancelled-poster-cannot-interrupt-the-commit
  ;; A body's post waits for the committer; cancelling the body interrupts
  ;; only its wait. Before, the poster's thread ran the commit, and the
  ;; interrupt hit the store write after it had committed (review item 3).
  (let [written (atom []) entered (promise) release (promise) first? (atom true)
        write (fn [msgs]
                (let [statuses (mapv (fn [m] (if (some #{(:id m)} @written)
                                               :duplicate
                                               (do (swap! written conj (:id m)) :inserted)))
                                     msgs)]
                  ;; written; the write returns only on `release`, and an
                  ;; interrupt makes it throw (like an NIO channel)
                  (when (compare-and-set! first? true false) (deliver entered true) @release)
                  statuses))
        b (new-bus {:durable-append! (fn [m] (first (write [m]))) :durable-append-batch! write})
        body-id (random-uuid)
        poster (spindel/with-world (:world b)
                 (spindel/task (host/blocking (bus/post! b {:id body-id :to :x :content "body"}))))]
    (is (true? (deref entered 2000 ::timeout)) "the body's post is being committed")
    (let [others (mapv (fn [i] (future (try (bus/post! b {:id (random-uuid) :to :x :content i}) nil
                                            (catch Throwable t t))))
                       (range 4))]
      (spindel/cancel-task! poster)
      (is (true? (spindel/await-joined poster 2000 false)) "the cancelled poster stopped waiting")
      (deliver release true)
      (is (every? nil? (mapv #(deref % 5000 ::hung) others)) "the other posters succeed")
      (let [log-ids (mapv :id (bus/log b))]
        (is (= @written log-ids) "every durable message is on the log, in durable order")
        (is (some #{body-id} log-ids) "the cancelled poster's message too")
        (is (= (count log-ids) (count (set log-ids))) "once")))))

(deftest a-pending-duplicate-shares-the-store-failure
  (let [write? (atom false)
        b (new-bus {:durable-append! (fn [_] @write?)})
        msg {:id (random-uuid)}]
    (try
      (let [[a retry] (bus/enqueue-all! b [msg msg])]
        (is (identical? a retry))
        (doseq [receipt [a retry]]
          (is (thrown? Exception (bus/await-post! b receipt)))))
      (is (empty? (bus/log b)))
      (reset! write? true)
      (bus/post! b msg)
      (is (= [msg] (bus/log b)))
      (finally (spindel/release-world! (:world b))))))

(deftest ambiguous-batches-reconcile-writes-around-transients-and-duplicates
  (doseq [mode [:short :interior :retry]]
    (let [room (d/make-room {:id mode :ctx (rctx/world) :store (memory/make)})
          b (:bus room)
          old (d/message :human nil "already there")
          fresh (d/message :human nil "first")
          notice {:type :system/notice :id (random-uuid) :content "transient"}
          later (d/message :human nil "last")
          write! rstore/store-messages!]
      (try
        (rstore/-store-message! (:store room) mode old)
        (with-redefs [rstore/store-messages!
                      (fn [store id msgs]
                        (case mode
                          :short (do (write! store id msgs) [])
                          :interior (assoc (write! store id msgs) 0 :failed)
                          :retry [:failed :duplicate]))]
          (doseq [done (bus/enqueue-all! b (case mode
                                             :short [fresh notice]
                                             :interior [fresh notice later]
                                             :retry [fresh notice old]))]
            (bus/await-post! b done)))
        (is (= (cond-> [fresh notice] (= mode :interior) (conj later)) (vec (d/log room))))
        (is (= (mapv :id (cond-> [old fresh] (= mode :interior) (conj later)))
               (mapv :id (d/messages room))))
        (finally (d/close-room! room))))))

(deftest a-batch-only-hook-must-report-one-status-for-a-singleton
  (doseq [statuses [[] [:inserted :inserted]]]
    (let [b (new-bus {:durable-append-batch! (constantly statuses)})]
      (is (thrown? Exception (bus/post! b {:id (random-uuid) :to :x :content "alone"})))
      (is (empty? (bus/log b))))))

(deftest a-failed-snapshot-lookup-does-not-hide-a-reported-insert
  (let [b (new-bus {:durable-id-snapshot (fn [_] (fn [_] (throw (ex-info "lookup failed" {}))))
                    :durable-append-batch! (fn [_] [:failed :inserted])})
        posts (mapv (fn [text] {:id (random-uuid) :to :x :content text}) ["missing" "saved"])
        [failed saved] (bus/enqueue-all! b posts)]
    (is (thrown? Exception (bus/await-post! b failed)))
    (bus/await-post! b saved)
    (is (= [(second posts)] (vec (bus/log b))))))
