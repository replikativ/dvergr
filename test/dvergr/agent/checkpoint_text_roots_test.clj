(ns dvergr.agent.checkpoint-text-roots-test
  "The text roots of a checkpoint (`:run/conversation-text-refs`) on the
   Datahike Room store: exact replacement at each write, skips the
   transaction must confirm, the move by a resume's claim, the release, plain
   Run writes, the loader's check, and real collection before and after each
   move. Storage-boundary fixtures only: no Run executes."
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [datahike.gc-guard :as gc-guard]
            [datahike.store :as ds]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
            [dvergr.artifact :as artifact]
            [dvergr.chat.schema :as schema]
            [dvergr.discourse :as discourse]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as native-store]
            [dvergr.runtime.ctx :as rctx]
            [konserve.core :as k]))

(defn- with-store [f]
  ;; A FILE store: 1910's real mark needs flushed index addresses.
  (let [cfg {:store {:backend :file :id (random-uuid)
                     :path (str (java.nio.file.Files/createTempDirectory
                                 "checkpoint-text-roots-" (make-array java.nio.file.attribute.FileAttribute 0)) "/db")}
             :keep-history? false :commit-graph? false :schema-flexibility :write
             :writer {:backend :self :writer-ownership :exclusive}}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (schema/ensure-full-schema! conn)
      (let [s (native-store/make conn)
            room (discourse/make-room {:id (keyword (str "text-roots-" (random-uuid))) :ctx (rctx/world) :store s})]
        (try (f {:room room :conn conn :store s :artifacts (:artifacts s)})
             (finally
               (discourse/close-room! room)
               (d/release conn)
               (d/delete-database cfg)))))))

(defn- text
  "A distinct text of `n` UTF-8 bytes, externalized by any capture."
  [tag n]
  (let [head (str "[" tag "] ")]
    (str head (apply str (repeat (- n (count head)) \x)))))

(defn- message [content]
  {:message/id (random-uuid) :message/role :user :message/content content
   :message/created-at (java.util.Date.) :message/compacted? false})

(defn- row [room & {:as extra}]
  (let [now (java.util.Date.)]
    (merge {:run/id (random-uuid) :run/kind :agent-task :run/room (:id room)
            :run/actor :worker :run/trigger (random-uuid) :run/status :running
            :run/created-at now :run/started-at now :run/updated-at now}
           extra)))

(defn- running! [{:keys [room store]} & extra]
  (let [run (apply row room extra)]
    (store/-store-run! store (:id room) run)
    run))

(defn- row-of [{:keys [room store]} run-id] (store/-load-run store (:id room) run-id))

(defn- stop! [{:keys [room store] :as fixture} run-id status]
  (store/-store-run! store (:id room)
                     (cond-> (assoc (row-of fixture run-id) :run/status status :run/updated-at (java.util.Date.))
                       (store/terminal-run-statuses status) (assoc :run/ended-at (java.util.Date.)))))

(defn- held-id [fixture run-id]
  (:checkpoint/id (checkpoint/run-record (row-of fixture run-id))))

(defn- roots [{:keys [conn]} run-id]
  (into #{} (map :v) (d/datoms @conn :eavt [:run/id run-id] :run/conversation-text-refs)))

(defn- record!
  "Record a checkpoint of `messages` at `step` on running `run-id`; returns
   the prepared capture."
  [{:keys [room store] :as fixture} run-id step messages]
  (let [prepared (capture/prepare messages)
        record (checkpoint/make-record {:run run-id :control-room (:run/room (row-of fixture run-id)) :step step
                                        :agent {:agent/id :worker} :task "fixture"
                                        :conversation (capture/manifest prepared) :bases {}})]
    (store/-record-run-checkpoint! store (:id room) run-id (held-id fixture run-id) record prepared)
    prepared))

(defn- loaded [{:keys [room store]} run-id]
  (store/-load-run-checkpoint store (:id room) run-id))

(defn- sweep!
  "A real collection at min-age 0; returns the swept keys."
  [{:keys [conn]}]
  (set @(d/gc-storage conn (java.util.Date. (inc (System/currentTimeMillis))) {:min-age-ms 0})))

(defn- present? [{:keys [artifacts]} {:keys [ref size]}]
  (some? (artifact/get-bounded-bytes artifacts ref size size)))

(defn- by-text [prepared s] (first (filter #(= s (:text %)) (:texts prepared))))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (or (:type (ex-data e)) :refused))))

(defn- successor [room predecessor-id]
  (row room :run/caused-by #{predecessor-id} :run/resumes predecessor-id))

(defn- admit! [{:keys [room store]} run predecessor-id checkpoint-id]
  (store/-admit-resumed-run! store (:id room) run predecessor-id checkpoint-id))

(deftest a-write-replaces-the-roots-exactly-and-the-pruned-text-is-collected
  (with-store
    (fn [fixture]
      (let [run (running! fixture)
            [t1 t2 t3] (map #(text % 6000) ["one" "two" "three"])
            a (record! fixture (:run/id run) 0 [(message "system") (message t1) (message t2)])
            a1 (by-text a t1) a2 (by-text a t2)]
        (is (= #{(:ref a1) (:ref a2)} (roots fixture (:run/id run)) (capture/text-refs a)))
        (let [b-messages [(message "system") (message t2) (message t3)]
              b (record! fixture (:run/id run) 1 b-messages)
              b3 (by-text b t3)]
          (is (= #{(:ref a2) (:ref b3)} (roots fixture (:run/id run))) "A's pruned text is no longer rooted")
          (let [swept (sweep! fixture)]
            (is (contains? swept (:ref a1)))
            (is (not-any? swept [(:ref a2) (:ref b3) (:ref b)])))
          (is (not (present? fixture a1)))
          (is (= b-messages (:messages (loaded fixture (:run/id run))))))))))

(deftest a-rooted-text-is-not-rewritten-and-a-stale-skip-republishes
  (with-store
    (fn [{:keys [conn] :as fixture}]
      (let [run (running! fixture)
            id (:run/id run)
            [t1 t2 t3] (map #(text % 6000) ["one" "two" "three"])
            a (record! fixture id 0 [(message t1) (message t2)])
            writes (atom [])
            bassoc k/bassoc
            counting (fn [store key value opts] (swap! writes conj key) (bassoc store key value opts))]
        (testing "a text the row roots is skipped"
          (let [b (with-redefs [k/bassoc counting]
                    (record! fixture id 1 [(message t1) (message t2) (message t3)]))]
            (is (= #{(:ref b) (:ref (by-text b t3))} (set @writes))
                "the envelope and the new text only")
            (is (= (capture/text-refs b) (roots fixture id)))))
        (testing "a root gone at the transaction refuses the skip; the write is published again in full"
          (reset! writes [])
          (let [transact d/transact
                tampered? (atom false)
                c-messages [(message t2) (message t3)]
                t2-ref (:ref (by-text a t2))
                c (with-redefs [k/bassoc counting
                                d/transact (fn [c tx]
                                             ;; a concurrent change of the holder's set, between the
                                             ;; writer's lookup and its transaction
                                             (when (compare-and-set! tampered? false true)
                                               (transact c [[:db/retract [:run/id id] :run/conversation-text-refs t2-ref]]))
                                             (transact c tx))]
                    (record! fixture id 2 c-messages))]
            (is @tampered?)
            (is (= 1 (count (filter #{t2-ref} @writes))) "skipped, refused, then written once")
            (is (= (capture/text-refs c) (roots fixture id)))
            (is (= c-messages (:messages (loaded fixture id))))))
        (testing "the transaction itself refuses a skip of a text the row does not root"
          (let [record (checkpoint/run-record (row-of fixture id))
                chat-id (d/q '[:find ?c . :in $ ?r :where [?e :run/id ?r] [?e :run/chat ?x] [?x :chat/id ?c]] @conn id)
                foreign (random-uuid)
                error (try (native-store/record-run-checkpoint-tx
                            @conn chat-id (:id (:room fixture)) id (:checkpoint/id record)
                            (checkpoint/encode (checkpoint/make-record
                                                {:run id :control-room (:checkpoint/control-room record)
                                                 :step 9 :agent {:agent/id :worker} :task "fixture"
                                                 :conversation (:checkpoint/conversation record) :bases {}}))
                            (get-in record [:checkpoint/conversation :ref])
                            #{foreign} #{foreign})
                           nil
                           (catch clojure.lang.ExceptionInfo e (ex-data e)))]
            (is (= :skip-not-held (:reason error)))))))))

(deftest a-claim-moves-the-roots-and-collection-follows-them
  (with-store
    (fn [fixture]
      (let [run (running! fixture)
            t (:run/id run)
            [t1 t2] (map #(text % 6000) ["kept" "later"])
            a (record! fixture t 0 [(message t1)])
            a1 (by-text a t1)
            record (checkpoint/run-record (row-of fixture t))]
        (stop! fixture t :failed)
        (testing "before the claim: the stopped holder roots its texts"
          (is (= #{(:ref a1)} (roots fixture t)))
          (is (not (contains? (sweep! fixture) (:ref a1))))
          (is (present? fixture a1)))
        (testing "a failed claim leaves the predecessor's set"
          (is (some? (refusal #(admit! fixture (successor (:room fixture) t) t (random-uuid)))))
          (is (= #{(:ref a1)} (roots fixture t))))
        (let [s (successor (:room fixture) t)
              _ (admit! fixture s t (:checkpoint/id record))
              sid (:run/id s)]
          (testing "the claim moves the whole set"
            (is (= #{(:ref a1)} (roots fixture sid)))
            (is (empty? (roots fixture t))))
          (testing "between the claim and the successor's first checkpoint"
            (is (not (contains? (sweep! fixture) (:ref a1))))
            (is (= [t1] (mapv :message/content (:messages (loaded fixture sid))))))
          (testing "the successor's first checkpoint replaces the moved set"
            (let [b (record! fixture sid 1 [(message t2)])
                  b2 (by-text b t2)]
              (is (= #{(:ref b2)} (roots fixture sid)))
              (is (contains? (sweep! fixture) (:ref a1)))
              (is (present? fixture b2))
              (testing "after the release"
                (stop! fixture sid :cancelled)
                (store/-release-run-checkpoint! (:store fixture) (:id (:room fixture)) sid (held-id fixture sid))
                (is (empty? (roots fixture sid)))
                (is (contains? (sweep! fixture) (:ref b2)))
                (is (not (present? fixture b2)))))))))))

(deftest completion-releases-and-plain-run-writes-cannot-touch-the-roots
  (with-store
    (fn [{:keys [room store] :as fixture}]
      (testing ":completed and :waiting retract the set in the stopping write"
        (doseq [status [:completed :waiting]]
          (let [run (running! fixture)
                t1 (text (name status) 6000)
                a1 (by-text (record! fixture (:run/id run) 0 [(message t1)]) t1)]
            (stop! fixture (:run/id run) status)
            (is (empty? (roots fixture (:run/id run))) (name status))
            (is (contains? (sweep! fixture) (:ref a1)) (name status)))))
      (testing "a plain write keeps the set; a plain write that names it is refused"
        (let [run (running! fixture)
              t1 (text "plain" 6000)
              a1 (by-text (record! fixture (:run/id run) 0 [(message t1)]) t1)]
          (is (some? (refusal #(store/-store-run! store (:id room)
                                                  (assoc (row-of fixture (:run/id run))
                                                         :run/conversation-text-refs #{(random-uuid)})))))
          (store/-store-run! store (:id room) (assoc (row-of fixture (:run/id run)) :run/reason :plain-write))
          (stop! fixture (:run/id run) :failed)
          (is (= #{(:ref a1)} (roots fixture (:run/id run))))
          (is (not (contains? (sweep! fixture) (:ref a1)))))))))

(deftest the-loader-requires-the-roots-to-be-the-envelope's-texts
  (with-store
    (fn [{:keys [conn] :as fixture}]
      (let [run (running! fixture)
            id (:run/id run)
            t1 (text "loaded" 6000)
            messages [(message t1)]
            prepared (record! fixture id 0 messages)
            ref (:ref (by-text prepared t1))]
        (is (= messages (:messages (loaded fixture id))))
        (d/transact conn [[:db/add [:run/id id] :run/conversation-text-refs (random-uuid)]])
        (is (= ::capture/invalid-conversation (refusal #(loaded fixture id))) "an extra root")
        (d/transact conn [[:db/retract [:run/id id] :run/conversation-text-refs ref]])
        (is (= ::capture/invalid-conversation (refusal #(loaded fixture id))) "a missing root")))))

(deftest a-v1-checkpoint-still-loads-moves-and-is-superseded-by-v2
  (with-store
    (fn [{:keys [conn artifacts] :as fixture}]
      (let [run (running! fixture)
            id (:run/id run)
            ;; a checkpoint as the v1 writer left it: every string inline
            messages [(message "v1 system") (message (text "inline-v1" 6000))]
            v1 (artifact/prepare-value {:version 1 :messages messages :tool-schemas {}})
            manifest {:version 1 :codec :edn-v1 :ref (:ref v1) :bytes (:size v1) :messages (count messages)}
            record (checkpoint/make-record {:run id :control-room (:run/room run) :step 0
                                            :agent {:agent/id :worker} :task "fixture"
                                            :conversation manifest :bases {}})]
        (artifact/publish-value! artifacts (:value v1)
                                 (fn [ref]
                                   (d/transact conn [{:db/id [:run/id id] :run/checkpoint (checkpoint/encode record)
                                                      :run/conversation-ref ref}])))
        (is (= messages (:messages (loaded fixture id))))
        (stop! fixture id :failed)
        (let [s (successor (:room fixture) id)
              _ (admit! fixture s id (:checkpoint/id record))
              sid (:run/id s)]
          (is (= messages (:messages (loaded fixture sid))) "a claim moves a v1 record")
          (is (empty? (roots fixture sid)))
          (let [t2 (text "v2" 6000)
                next-messages (conj messages (message t2))
                v2 (record! fixture sid 1 next-messages)]
            (is (= 2 (get-in (checkpoint/run-record (row-of fixture sid)) [:checkpoint/conversation :version])))
            (is (= (capture/text-refs v2) (roots fixture sid)))
            (is (= next-messages (:messages (loaded fixture sid))))
            (is (contains? (sweep! fixture) (:ref v1)) "the superseded v1 envelope is collected")))))))

(defn- until [pred]
  (loop [n 0]
    (cond (pred) true
          (< n 1000) (do (Thread/sleep 10) (recur (inc n)))
          :else false)))

(deftest an-interrupted-publication-stays-guarded-until-the-writer-decides
  (with-store
    (fn [{:keys [conn room store] :as fixture}]
      (let [run (running! fixture)
            id (:run/id run)
            t1 (text "held" 6000)
            store-id (ds/canonical-store-id (:store @conn) (get-in @conn [:config :store]))
            transact d/transact
            gate (promise)
            held (promise)
            captured (promise)
            outcome (promise)
            ;; The caller captures on its own thread, as a gap's host work
            ;; does: the envelope's identity is its `pr-str` bytes, which
            ;; depend on that thread's printer bindings, and the store
            ;; prepares it again on the same thread.
            caller (Thread. #(deliver outcome
                                      (try (let [prepared (capture/prepare [(message t1)])
                                                 record (checkpoint/make-record
                                                         {:run id :control-room (:run/room run) :step 0
                                                          :agent {:agent/id :worker} :task "fixture"
                                                          :conversation (capture/manifest prepared) :bases {}})]
                                             (deliver captured prepared)
                                             (store/-record-run-checkpoint! store (:id room) id nil record prepared))
                                           (catch Throwable t t))))]
        (try
          (with-redefs [d/transact (fn [c tx]
                                     (when (identical? native-store/record-run-checkpoint-tx
                                                       (second (first tx)))
                                       (deliver held true)
                                       (deref gate 60000 nil))
                                     (transact c tx))]
            (.start caller)
            (is (true? (deref held 30000 false)) "the record transaction is held at the writer")
            (.interrupt caller)
            (let [error (deref outcome 30000 nil)]
              (is (= ::native-store/checkpoint-unacknowledged (:type (ex-data error)))
                  (str "the interrupted caller stops waiting: " (ex-message error))))
            (is (gc-guard/in-flight? store-id) "the publication is still guarded")
            (let [a1 (by-text (deref captured 0 nil) t1)]
              (is (not (contains? (sweep! fixture) (:ref a1))) "a sweep meanwhile spares its writes")
              (is (present? fixture a1))
              (deliver gate true)
              (is (until #(= #{(:ref a1)} (roots fixture id))) "the writer committed"))
            (is (until #(not (gc-guard/in-flight? store-id))) "and the guard closed after")
            (is (= [t1] (mapv :message/content (:messages (loaded fixture id))))))
          (finally (deliver gate true)))))))

(def ^:private hostile-printers
  "Printer bindings a REPL or a conveyed host frame may carry: each would
   truncate, decorate or reshape a plain `pr-str` of an envelope or record."
  [{#'*print-length* 2 #'*print-level* 2 #'*print-meta* true #'*print-namespace-maps* true}
   {#'*print-length* 1 #'*print-level* 1 #'*print-dup* true #'*print-readably* nil
    #'*print-namespace-maps* false}])

(defn- on-thread
  "`f`'s value (or throwable), run on a fresh thread with `bindings`."
  [bindings f]
  (let [p (promise)]
    (doto (Thread. #(deliver p (try (with-bindings bindings (f)) (catch Throwable t t)))) .start)
    (deref p 30000 ::timeout)))

(deftest printer-bindings-do-not-change-what-a-checkpoint-is
  (with-store
    (fn [{:keys [room store] :as fixture}]
      (let [[capturing recording] hostile-printers
            run (running! fixture)
            id (:run/id run)
            messages [(message (text "document" 6000))
                      (assoc (message "a short note") :message/reasoning "why it matters")]
            plain (capture/prepare messages)
            captured
            (on-thread capturing
                       #(let [prepared (capture/prepare messages)]
                          [prepared (checkpoint/make-record
                                     {:run id :control-room (:run/room run) :step 0
                                      :agent {:agent/id :worker :agent/tags #{:a :b :c}} :task "fixture"
                                      :conversation (capture/manifest prepared) :bases {}})]))
            [prepared record] (when (vector? captured) captured)]
        (is (vector? captured) (str "captured under hostile printer bindings: " captured))
        (is (= (:ref plain) (:ref prepared)) "the envelope's id does not depend on the printer")
        (is (= (vec (:bytes plain)) (vec (:bytes prepared))) "nor do its bytes")
        (is (= (:value plain) (edn/read-string (String. ^bytes (:bytes prepared) "UTF-8")))
            "its bytes read back exactly")
        (let [written (on-thread recording
                                 #(store/-record-run-checkpoint! store (:id room) id nil record prepared))]
          (is (not (instance? Throwable written)) (str "recorded on another thread: " written)))
        (is (= (:checkpoint/id record) (held-id fixture id)))
        (is (= record (checkpoint/run-record (row-of fixture id))) "the stored record reads back exactly")
        (is (= messages (:messages (on-thread recording #(loaded fixture id)))) "restored exactly")
        (is (= messages (:messages (loaded fixture id))))))))
