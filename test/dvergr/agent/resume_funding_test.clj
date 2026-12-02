(ns dvergr.agent.resume-funding-test
  "A resumed Run's funding (port step 7, C3, design §3.4), the crash matrix:
   the predecessor's wallet sealed at its end (or at the ledger's recovery)
   and returned what was left to its grant source; the successor is an
   ordinary allocation from that source, by default asking for that return,
   which is a request, not a reservation. Each case checks what reached the
   Room root and the sink. Case (f), a parent Run closing or ended, is
   `resume-claim-test/a-child-run-resumes-under-its-live-parent-only`."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.conversation-capture :as capture]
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
            [dvergr.resource.lifecycle-support :as support]
            [dvergr.resource.recovery :as recovery]
            [dvergr.resource.seal :as seal]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [kontor.governance :as kontor-governance]
            [kontor.resource :as kontor]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.agent.wait-support :refer [await!]]))

(def ^:private team
  (roster/make-agent
   (roster/make-roster {:id :resume-funding-team})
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

(defn- totals
  "What the Room root and the sink hold."
  [room]
  {:root (resource/balance room)
   :sink (resource/balance room kontor/sink-account)})

(defn- say [chat-ctx content]
  (chat-context/add-message! chat-ctx {:role :assistant :content content}))

(defn- in-world [room f] (binding [spindel/*world* (:ctx room)] (f)))

(defn- await-handle [room h] (in-world room #(deref h 60000 ::timeout)))

(defn- resume! [room run-id & [opts]] (in-world room #(program/resume! room room run-id (or opts {}))))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defmacro ^:private with-model [f & body]
  `(with-redefs [providers/ensure-initialized! (constantly nil)
                 chat-agent/run-agent-turn! (fn [c# o#] (~f (:run-id o#) (:turn-number o#) c# o#))]
     ~@body))

(defn- sealed! [room run-id]
  (is (= :sealed (:state (lifecycle/await-closed! room (resource/run-wallet-id run-id) 10000)))))

(defn- stopped-run!
  "A Run granted `grant` that runs `step0` (after which its gap is
   checkpointed) and fails at step 1; its wallet sealed: its id."
  [room grant & [step0]]
  (with-model (fn [run-id step c _]
                (if (zero? step)
                  (do (when step0 (step0 run-id)) (say c "step 0") :continue)
                  (throw (ex-info "the model failed" {}))))
    (let [h (in-world room #(program/hire! room team :worker {:task "fund" :settlement :discard
                                                              :resources grant}))]
      (is (= :failed (:run/status (await-handle room h))))
      (program/run-id h))))

(defn- resumed!
  "Resume `run-id` and let the successor complete: `[successor-id the
   successor's wallet while it ran]`."
  [room run-id & [opts]]
  (let [wallet (promise)]
    (with-model (fn [r _ c _] (deliver wallet (resource/run-balance room r)) (say c "done") :complete)
      (let [h (resume! room run-id opts)]
        (is (= :completed (:run/status (await-handle room h))))
        (sealed! room (program/run-id h))
        [(program/run-id h) (deref wallet 1000 ::none)]))))

(deftest a-an-orphaned-run-sealed-by-recovery-is-resumed-with-its-return-leg
  (let [[room conn] (room-with-ledger :fund-orphan)]
    (try
      (resource/mint! room {:id (random-uuid) :resources (md 1000M)})
      (let [t (random-uuid)
            trigger (d/message :test :_runs "orphan" nil {:role :user})
            agent (roster/agent team :worker)
            messages [{:message/id (random-uuid) :message/role :system :message/content "system"
                       :message/created-at (java.util.Date.) :message/compacted? false}
                      {:message/id (random-uuid) :message/role :user :message/content "fund"
                       :message/created-at (java.util.Date.) :message/compacted? false}]
            prepared (capture/prepare messages)]
        ;; a Run that was running, granted 400, spent 100 and checkpointed
        ;; its gap after step 0 when its process stopped
        (d/post! room trigger)
        (run/start! room :worker trigger nil
                    {:id t :kind :agent-task
                     :provenance {:run/program-kind :llm :run/settlement-policy :discard
                                  :run/chat-id (random-uuid)}})
        (resource/allocate-run! room t nil (md 400M))
        (resource/consume! room t {:id (random-uuid) :resources (md 100M)})
        (room-store/-record-run-checkpoint!
         (:store room) (:id room) t nil
         (checkpoint/make-record {:run t :control-room (:id room) :step 0 :agent agent :task "fund"
                                  :conversation (capture/manifest prepared) :bases {}})
         prepared)
        ;; the process stops: its live Runs and its ledger custody are gone
        (swap! @#'run/active dissoc t)
        (support/restart!)
        ;; the Room reopens: the orphan fails, the ledger recovery seals its wallet
        (is (= [t] (mapv :run/id (run/reconcile-orphaned-runs! room))))
        (recovery/ensure-ledger-recovered! room)
        (is (some? (lifecycle/wallet-seal room (resource/run-wallet-id t))))
        (is (= {:root (md 900M) :sink (md 100M)} (totals room)) "recovery returned the remainder")
        (let [[s wallet] (resumed! room t)]
          (is (= (md 300M) wallet) "the default request is the recovered seal's return leg")
          (is (= t (:run/resumes (run/run room s))))
          (is (= {:root (md 900M) :sink (md 100M)} (totals room)) "root and sink conserved")))
      (finally (close! room conn)))))

(deftest b-an-allocation-whose-acknowledgement-was-lost-is-returned-and-its-seal-is-next
  (let [[room conn] (room-with-ledger :fund-lost-ack)]
    (try
      (resource/mint! room {:id (random-uuid) :resources (md 1000M)})
      (let [t (stopped-run! room (md 400M) #(resource/consume! room % {:id (random-uuid) :resources (md 100M)}))
            _ (sealed! room t)
            allocate! resource/allocate-run!
            s (with-model (fn [_ _ c _] (say c "done") :complete)
                (with-redefs [resource/allocate-run! (fn [& args]
                                                       (apply allocate! args)
                                                       (throw (ex-info "allocation ACK lost" {})))]
                  (is (thrown-with-msg? Exception #"ACK lost" (resume! room t {:resources (md 200M)}))))
                (:run/resumed-by (run/run room t)))]
        (is (= :resource-allocation-failed (:run/reason (run/run room s))))
        (is (some? (checkpoint/run-record (run/run room s))) "the successor holds the checkpoint")
        (is (some? (room-store/-resource-receipt (:store room) (resource/allocation-id s))) "its grant committed")
        (sealed! room s)
        (is (= (md 200M) (:resources (room-store/-resource-receipt (:store room) (seal/return-id s))))
            "its close returned the grant")
        (is (= {:root (md 900M) :sink (md 100M)} (totals room)))
        (let [[s2 wallet] (resumed! room t)]
          (is (= s (:run/resumes (run/run room s2))))
          (is (= (md 200M) wallet) "the next resume asks for the successor's seal, not the older one")
          (is (= {:root (md 900M) :sink (md 100M)} (totals room)))))
      (finally (close! room conn)))))

(deftest c-a-close-still-pending-refuses-before-any-write
  (let [[room conn] (room-with-ledger :fund-pending)
        attempt-seal! @#'lifecycle/attempt-seal!
        gate (promise)
        held (atom nil)]
    (try
      (resource/mint! room {:id (random-uuid) :resources (md 1000M)})
      (with-redefs [lifecycle/*close-await-ms* 300
                    lifecycle/attempt-seal! (fn [ledger wallet]
                                              (when (= wallet @held) (await! gate 60000 "the test's release of the seal"))
                                              (attempt-seal! ledger wallet))]
        (let [t (with-model (fn [r step c _]
                              (reset! held (resource/run-wallet-id r))
                              (if (zero? step) (do (say c "step 0") :continue)
                                  (throw (ex-info "the model failed" {}))))
                  (let [h (in-world room #(program/hire! room team :worker {:task "fund" :settlement :discard
                                                                            :resources (md 400M)}))]
                    (is (= :pending (:run/wallet-closure (await-handle room h))) "the seal is held")
                    (program/run-id h)))
              before (run/run room t)
              n (count (run/runs room))]
          (is (= ::program/wallet-not-sealed (error-type #(resume! room t))))
          (is (= before (run/run room t)) "nothing written")
          (is (= n (count (run/runs room))))
          (deliver gate true)
          (sealed! room t)
          (is (= (md 400M) (second (resumed! room t))) "once sealed, it resumes")))
      (finally (deliver gate true) (close! room conn)))))

(deftest d-a-seal-without-a-return-leg-leaves-nothing-to-request
  (let [[room conn] (room-with-ledger :fund-zero)]
    (try
      (resource/mint! room {:id (random-uuid) :resources (md 1000M)})
      (let [t (stopped-run! room (md 400M) #(resource/consume! room % {:id (random-uuid) :resources (md 400M)}))]
        (sealed! room t)
        (is (nil? (room-store/-resource-receipt (:store room) (seal/return-id t))) "a zero seal has no return leg")
        (is (= ::program/nothing-left (error-type #(resume! room t))))
        (is (nil? (:run/resumed-by (run/run room t))) "nothing written")
        (testing "explicit resources are an ordinary grant"
          (is (= (md 50M) (second (resumed! room t {:resources (md 50M)})))))
        (is (= {:root (md 600M) :sink (md 400M)} (totals room))))
      (finally (close! room conn)))))

(deftest e-a-source-that-spent-the-return-fails-the-successor-until-a-refill
  (let [[room conn] (room-with-ledger :fund-spent)]
    (try
      (resource/mint! room {:id (random-uuid) :resources (md 400M)})
      (let [t (stopped-run! room (md 400M))
            _ (sealed! room t)
            x (random-uuid)
            trigger (d/message :test :_runs "spender" nil {:role :user})]
        (is (= (md 400M) (resource/balance room)))
        ;; another Run spends what returned to the root
        (d/post! room trigger)
        (run/start! room :test trigger nil {:id x :kind :agent-task})
        (resource/allocate-run! room x nil (md 400M))
        (resource/consume! room x {:id (random-uuid) :resources (md 400M)})
        (run/finish! x :completed)
        (let [s (with-model (fn [_ _ c _] (say c "done") :complete)
                  (is (thrown? Exception (resume! room t)))
                  (:run/resumed-by (run/run room t)))]
          (is (= :resource-allocation-failed (:run/reason (run/run room s))))
          (is (some? (checkpoint/run-record (run/run room s))) "the successor holds the checkpoint")
          (is (= {:root {} :sink (md 400M)} (update (totals room) :root #(into {} (filter (comp pos? val)) %))))
          (resource/mint! room {:id (random-uuid) :resources (md 400M)})
          (let [[s2 wallet] (resumed! room t)]
            (is (= s (:run/resumes (run/run room s2))))
            (is (= (md 400M) wallet) "after a refill: the request walked back to the allocated predecessor"))))
      (finally (close! room conn)))))
