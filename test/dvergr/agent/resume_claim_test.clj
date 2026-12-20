(ns dvergr.agent.resume-claim-test
  "Claim-first resume (port step 7, C3, design §3.3): the chain is followed
   to its tail; one transaction admits the successor and moves the
   checkpoint; a refused claim changes nothing; a successor that fails after
   its claim holds the checkpoint and is resumed in turn; a child Run resumes
   only under its live, admitting parent. Interleavings are forced with
   latches at the claim and the preflight, never with sleeps."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.providers :as providers]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.test-support :as ts]
            [kontor.governance :as kontor-governance]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.agent.wait-support :refer [await! await-latch!]]))

(def ^:private team
  (roster/make-agent
   (roster/make-roster {:id :resume-claim-team})
   {:id :worker :tools #{} :model-policy {:provider :test :model "resume-test"}
    :program {:kind :llm :max-model-steps 8 :auto-compact? false}}))

(defn- room-with-ledger [id]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title (name id)})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      [(d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)}) conn])))

(defn- close! [room conn]
  (kontor-governance/ungovern! conn)
  (d/close-room! room)
  (dh/release conn))

(defn- md [n] {resource/microdollars n})

(defn- say [chat-ctx content]
  (chat-context/add-message! chat-ctx {:role :assistant :content content}))

(defn- in-world [room f] (spindel/with-world (:ctx room) (f)))

(defn- await-handle [room h] (in-world room #(deref h 60000 ::timeout)))

(defn- resume! [room run-id] (in-world room #(program/resume! room room run-id)))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defmacro ^:private with-model [f & body]
  `(with-redefs [providers/ensure-initialized! (constantly nil)
                 chat-agent/run-agent-turn! (fn [c# o#] (~f (:run-id o#) (:turn-number o#) c# o#))]
     ~@body))

(defn- stopped-run!
  "A Run of `room` that checkpoints the gap after step 0 and fails at step 1:
   its id."
  [room & [opts]]
  (with-model (fn [_ step c _] (if (zero? step) (do (say c "step 0") :continue)
                                   (throw (ex-info "the model failed" {}))))
    (let [h (in-world room #(program/hire! room team :worker (merge {:task "resume" :settlement :discard} opts)))]
      (is (= :failed (:run/status (await-handle room h))))
      (program/run-id h))))

(defn- completes [_ _ c _] (say c "done") :complete)

(deftest resuming-the-first-run-resumes-the-chain-tail-which-loads-the-producers-record
  (let [[room conn] (room-with-ledger :resume-chain)]
    (try
      (ts/mint! room {:id (random-uuid) :resources (md 1000M)})
      (let [a (stopped-run! room {:resources (md 100M)})
            _ (lifecycle/await-closed! room (resource/run-wallet-id a) 10000)
            record (checkpoint/run-record (run/run room a))
            post! d/post!
            b (do (with-redefs [d/post! (fn [r msg & more]
                                          (if (= :resume (:from msg))
                                            (throw (ex-info "the trigger was not posted" {}))
                                            (apply post! r msg more)))]
                    (is (thrown-with-msg? Exception #"not posted" (resume! room a))))
                  (:run/resumed-by (run/run room a)))
            c (do (with-redefs [resource/allocate-run! (fn [& _] (throw (ex-info "no allocation" {})))]
                    (is (thrown-with-msg? Exception #"no allocation" (resume! room a))))
                  (:run/resumed-by (run/run room b)))
            seen (atom nil)
            dh (with-model (fn [run-id step ch _]
                             (reset! seen {:step step
                                           :held (checkpoint/run-record (run/run room run-id))
                                           :loaded (:record (room-store/-load-run-checkpoint
                                                             (:store room) (:id room) run-id))
                                           :wallet (resource/run-balance room run-id)})
                             (completes run-id step ch nil))
                 (let [h (resume! room a)]
                   (is (= :completed (:run/status (await-handle room h))))
                   (program/run-id h)))]
        (testing "B failed at its trigger post, C at its allocation: each held the checkpoint, wrote none"
          (is (= [:trigger-emission-failed :resource-allocation-failed]
                 (mapv #(:run/reason (run/run room %)) [b c])))
          (is (= [a b] (mapv #(:run/resumes (run/run room %)) [b c])))
          (is (= c (:run/resumes (run/run room dh))) "resuming A resumed C, the chain's tail"))
        (testing "D loads A's record: producer A, holder D, at A's step"
          (is (= 1 (:step @seen)))
          (is (= record (:held @seen) (:loaded @seen)))
          (is (= a (:checkpoint/run (:loaded @seen))))
          (is (= (md 100M) (:wallet @seen)) "granted what A's seal returned, the nearest allocated Run")))
      (finally (close! room conn)))))

(def ^:private ^:dynamic *caller* nil)

(deftest two-resumes-of-one-run-claim-once-in-either-order
  (doseq [first-claim [:a :b]]
    (let [[room conn] (room-with-ledger (keyword (str "resume-race-" (name first-claim))))]
      (try
        (let [t (stopped-run! room)
              preflight! checkpoint/preflight!
              admit! @#'run/admit-durable!
              checked (java.util.concurrent.CountDownLatch. 2)
              first-done (promise)
              race (fn [who]
                     (future
                       (binding [*caller* who]
                         (try {:handle (resume! room t)}
                              (catch Throwable e {:error e})))))]
          (with-model completes
            (with-redefs [checkpoint/preflight!
                          (fn [& args]
                            ;; both resumes passed every check before either claims
                            (.countDown checked)
                            (await-latch! checked 30000 "both resumes past their checks")
                            (apply preflight! args))
                          run/admit-durable!
                          (fn [entry r resume]
                            (if (= first-claim *caller*)
                              (try (admit! entry r resume) (finally (deliver first-done true)))
                              (do (await! first-done 30000 "the first claim") (admit! entry r resume))))]
              (let [outcomes {:a (race :a) :b (race :b)}
                    results (update-vals outcomes #(deref % 60000 ::timeout))
                    winner (get results first-claim)
                    loser (get results ({:a :b :b :a} first-claim))]
                (is (some? (:handle winner)) (pr-str winner))
                (is (= ::datahike-store/already-resumed (:type (ex-data (:error loser)))) (pr-str loser))
                (is (= :completed (:run/status (await-handle room (:handle winner)))))
                (is (= (program/run-id (:handle winner)) (:run/resumed-by (run/run room t))))
                (is (= 1 (count (filter #(= t (:run/resumes %)) (run/runs room)))) "one successor")))))
        (finally (close! room conn))))))

(defn- admit-tx? [args]
  (let [tx (second args)]
    (and (sequential? tx) (sequential? (first tx)) (= :db.fn/call (ffirst tx))
         (identical? datahike-store/admit-resumed-run-tx (second (first tx))))))

(deftest a-lost-claim-acknowledgement-orphans-the-successor-until-the-room-reopens
  (let [[room conn] (room-with-ledger :resume-lost-ack)]
    (try
      (let [t (stopped-run! room)
            transact dh/transact]
        (with-redefs [dh/transact (fn [& args]
                                    (let [report (apply transact args)]
                                      (if (admit-tx? args) (throw (ex-info "lost ACK" {})) report)))]
          (is (= ::datahike-store/claim-unacknowledged (error-type #(resume! room t)))))
        (let [s (:run/resumed-by (run/run room t))]
          (is (uuid? s) "the claim committed")
          (is (= :running (:run/status (run/run room s))))
          (is (not (run/live? s)) "but no process owns its successor")
          (is (some? (checkpoint/run-record (run/run room s))) "which holds the checkpoint")
          (is (= ::program/run-not-stopped (error-type #(resume! room t)))
              "until the Room reopens, a resume of the chain is refused")
          (is (= [s] (mapv :run/id (run/reconcile-orphaned-runs! room))) "the Room reopens")
          (with-model completes
            (let [h (resume! room t)]
              (is (= :completed (:run/status (await-handle room h))))
              (is (= s (:run/resumes (run/run room (program/run-id h))))
                  "resuming the original Run resumed the orphaned successor")))))
      (finally (close! room conn)))))

(deftest a-child-run-resumes-under-its-live-parent-only
  (let [[room conn] (room-with-ledger :resume-child)
        parent (atom nil)
        children (atom [])
        work-room (promise)
        hired (promise)
        hold (promise)]
    (try
      (with-model
        (fn [run-id step c opts]
          (compare-and-set! parent nil run-id)
          (cond
            ;; the parent: hires two children that fail after their first
            ;; gap, then holds at its next step
            (= run-id @parent)
            (case step
              0 (do (deliver work-room (get-in opts [:tool-ctx :room]))
                    (dotimes [_ 2]
                      (let [h (in-world room #(program/hire-in! room (get-in opts [:tool-ctx :room]) team :worker
                                                                {:task "child" :parent-run run-id :settlement :discard}))]
                        (in-world room #(await! h 60000 "the child's end"))
                        (swap! children conj (program/run-id h))))
                    (deliver hired true)
                    (say c "hired") :continue)
              (do (await! hold 60000 "the test's release of the parent") (say c "done") :complete))
            ;; a resumed child completes
            (run/run room run-id) (if (:run/resumes (run/run room run-id))
                                    (completes run-id step c opts)
                                    (if (zero? step) (do (say c "child step 0") :continue)
                                        (throw (ex-info "the child failed" {}))))))
        (let [ph (in-world room #(program/hire! room team :worker {:task "parent" :settlement :discard}))
              wp (await! work-room 30000 "the parent's work room")]
          (is (true? (deref hired 60000 false)))
          (let [[c1 c2] @children
                runs #(count (run/runs room))]
            (testing "with its parent live, a child resumes as the parent's child"
              (let [h (in-world room #(program/resume! room wp c1))]
                (is (= :completed (:run/status (await-handle room h))))
                (is (= @parent (:run/parent (run/run room (program/run-id h)))))))
            (testing "with the parent's cancellation requested: refused, nothing written"
              (program/cancel! room @parent)
              (let [n (runs) before (run/run room c2)]
                (is (= ::run/family-sealed (error-type #(in-world room (fn [] (program/resume! room wp c2))))))
                (is (= n (runs)))
                (is (= before (run/run room c2)))))
            (deliver hold true)
            (is (= :cancelled (:run/status (await-handle room ph))))
            (testing "with the parent ended: refused, nothing written"
              (let [n (runs) before (run/run room c2)]
                (is (= ::run/family-owner-unavailable (error-type #(in-world room (fn [] (program/resume! room wp c2))))))
                (is (= n (runs)))
                (is (= before (run/run room c2))))))))
      (finally (deliver hold true) (close! room conn)))))

(deftest runs-that-hold-no-checkpoint-or-are-live-are-refused
  (let [[room conn] (room-with-ledger :resume-refusals)]
    (try
      (testing "a completed Run released its checkpoint"
        (let [id (with-model (fn [r s c o] (if (zero? s) (do (say c "step 0") :continue) (completes r s c o)))
                   (let [h (in-world room #(program/hire! room team :worker {:task "x" :settlement :discard}))]
                     (await-handle room h) (program/run-id h)))]
          (is (= ::program/run-not-stopped (error-type #(resume! room id))))))
      (testing "a waiting Run released its checkpoint"
        (let [checks (atom 0)
              id (with-redefs [chat-context/budget-exceeded? (fn [_] (> (swap! checks inc) 1))]
                   (with-model (fn [_ _ c _] (say c "step") :continue)
                     (let [h (in-world room #(program/hire! room team :worker {:task "x" :settlement :discard}))]
                       (is (= :waiting (:run/status (await-handle room h))))
                       (program/run-id h))))]
          (is (nil? (:run/checkpoint (run/run room id))))
          (is (= ::program/run-not-stopped (error-type #(resume! room id))))))
      (testing "a failed Run without a checkpoint, as a legacy row is"
        (let [id (with-model (fn [_ _ _ _] (throw (ex-info "failed at once" {})))
                   (let [h (in-world room #(program/hire! room team :worker {:task "x" :settlement :discard}))]
                     (await-handle room h) (program/run-id h)))]
          (is (= :failed (:run/status (run/run room id))))
          (is (= ::program/no-checkpoint (error-type #(resume! room id))))))
      (testing "a Run live in this process"
        (let [entered (promise) hold (promise)]
          (with-model (fn [_ s c _] (if (zero? s) (do (say c "step 0") :continue)
                                        (do (deliver entered true) (await! hold 30000 "the test's release") (say c "done") :complete)))
            (let [h (in-world room #(program/hire! room team :worker {:task "x" :settlement :discard}))]
              (is (true? (deref entered 30000 false)))
              (is (= ::program/run-live (error-type #(resume! room (program/run-id h)))))
              (deliver hold true)
              (await-handle room h)))))
      (testing "an unknown Run"
        (is (= ::program/run-not-found (error-type #(resume! room (random-uuid))))))
      (finally (close! room conn)))))
