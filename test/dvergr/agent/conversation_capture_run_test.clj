(ns dvergr.agent.conversation-capture-run-test
  "Provider-free real Run boundaries of the captured conversation (port step
   7, C3; ported from the savepoint era): a resume restores the frozen
   prefix, never later edits; the gap's capture is host work that leaves the
   Run world's engine free and is owned through cancellation; an invalid
   artifact refuses a resume before anything is claimed, opened or granted."
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.program :as program]
            [dvergr.agent.run :as run]
            [dvergr.agent.run-checkpoint-prefix-test :as prefix]
            [dvergr.agent.world :as world]
            [dvergr.chat.agent :as agent]
            [dvergr.chat.context :as chat]
            [dvergr.discourse :as discourse]
            [dvergr.model.providers :as providers]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.store :as store]
            [dvergr.test-support :as ts]
            [konserve.core :as k]
            [org.replikativ.spindel.core :as spindel]
            [dvergr.agent.wait-support :refer [await!]]))

(deftest partial-next-step-input-does-not-replace-the-completed-prefix
  (let [phase (atom :initial) expected (atom nil) actual (atom nil)
        partial-id (atom nil)]
    (with-redefs [providers/ensure-initialized! (constantly nil)
                  agent/run-agent-turn!
                  (fn [ctx opts]
                    (case [@phase (:turn-number opts)]
                      [:initial 0]
                      (do (chat/add-message! ctx {:role :assistant :content "completed boundary"}) :continue)
                      [:initial 1]
                      (do
                        (reset! expected (chat/get-messages ctx))
                        ;; A real incomplete tool step mutates working/durable
                        ;; input, then fails BEFORE its next checkpoint gap.
                        (chat/add-message! ctx {:role :assistant :content "partial uncompleted step"
                                                :tool-uses [{:tool-use/id "unfinished"
                                                             :tool-use/name "not-executed"}]})
                        (reset! partial-id (:message/id (last (chat/get-messages ctx))))
                        (throw (ex-info "stopped during an incomplete tool step" {})))
                      [:resumed 1]
                      (do (reset! actual (chat/get-messages ctx))
                          (chat/add-message! ctx {:role :assistant :content "completed after resume"})
                          :complete)
                      (throw (ex-info "Unexpected partial-step boundary" {}))))]
      (#'prefix/with-owned-room
       (fn [room conn]
         (let [handle (program/hire! room @#'prefix/team :worker {:task "partial step"})
               result (deref handle 60000 ::timeout)
               id (program/run-id handle)
               old (run/run room id)
               record-edn (:run/checkpoint old)
               live (chat/load-messages conn (:run/chat-id old))]
           (is (= :failed (:run/status result)))
           (is (empty? (run/active-runs (:id room))))
           (is (= 0 (:checkpoint/step (checkpoint/run-record old))))
           (is (uuid? @partial-id))
           (is (some #(= @partial-id (:message/id %)) live))
           (is (not-any? #(= @partial-id (:message/id %)) @expected))
           ;; Also edit/delete actual original rows after the completed capture.
           (d/transact conn [{:db/id [:message/id (:message/id (first @expected))]
                              :message/content "later edited system prompt"}
                             [:db/retractEntity [:message/id (:message/id (second @expected))]]])
           (is (= record-edn (:run/checkpoint (run/run room id))))
           (reset! phase :resumed)
           (let [successor (program/resume! room room id)]
             (is (= :completed (:run/status (deref successor 60000 ::timeout))))
             (is (= @expected @actual) "Full model-input values, including IDs/order, are frozen")
             (is (not-any? #(= @partial-id (:message/id %)) @actual))
             (is (empty? (run/active-runs (:id room)))))))))))

(deftest a-held-capture-is-host-work-and-owned-through-cancellation
  (let [write! checkpoint/write!
        entered (promise) engine-progress (promise) work-room (promise)
        release (java.util.concurrent.CountDownLatch. 1)
        exited (java.util.concurrent.CountDownLatch. 1)]
    (with-redefs [providers/ensure-initialized! (constantly nil)
                  agent/run-agent-turn!
                  (fn [ctx opts]
                    (deliver work-room (get-in opts [:tool-ctx :room]))
                    (chat/add-message! ctx {:role :assistant :content "completed"}) :continue)
                  checkpoint/write!
                  (fn [& args]
                    ;; the gap's own write, held: it runs as host work, off
                    ;; the engine
                    (deliver entered {:in-run? (spindel/in-run?)})
                    (try
                      (let [interrupted? (volatile! false)]
                        ;; held until the test releases it; an interrupt (the
                        ;; Run's cancellation) does not end the hold
                        (loop []
                          (case (try (if (.await release 60 java.util.concurrent.TimeUnit/SECONDS) :released :timed-out)
                                     (catch InterruptedException _
                                       (vreset! interrupted? true) :interrupted))
                            :released nil
                            :interrupted (recur)
                            :timed-out (throw (ex-info "The held capture was never released" {}))))
                        (when @interrupted? (.interrupt (Thread/currentThread)))
                        (apply write! args))
                      (finally (.countDown exited))))]
      (#'prefix/with-owned-room
       (fn [room _]
         (let [handle (program/hire! room @#'prefix/team :worker {:task "held capture"})
               id (program/run-id handle)]
           (try
             (let [entry (deref entered 30000 ::timeout)]
               (is (map? entry))
               (is (false? (:in-run? entry)) "the capture is host work, not engine work")
               (discourse/spawn-in! (await! work-room 1000 "the Run's work room")
                                    #(spindel/task (deliver engine-progress :ran))))
             (is (= :ran (deref engine-progress 30000 ::timeout))
                 "The Run world's engine remains available while the capture is held")
             (program/cancel! handle)
             (is (some #(= id (:run/id %)) (run/active-runs (:id room))))
             (is (not (contains? store/terminal-run-statuses (:run/status (run/run room id)))))
             (is (= 1 (.getCount exited)) "Cancellation does not end the held write")
             (finally
               (.countDown release)
               ;; Real RunHandle completion: the Run ends once its task joined.
               (is (not= ::timeout (deref handle 60000 ::timeout)) "the Run ended")))
           (is (zero? (.getCount exited)))
           (is (= :cancelled (:run/status (run/run room id))))
           (is (contains? #{nil 0} (:checkpoint/step (checkpoint/run-record (run/run room id))))
               "the held write committed before the terminal write or not at all")
           (is (empty? (run/active-runs (:id room))))))))))

(deftest invalid-actual-artifact-refuses-before-any-successor-or-wallet-claim
  (with-redefs [providers/ensure-initialized! (constantly nil)
                agent/run-agent-turn!
                (fn [ctx opts]
                  (if (zero? (:turn-number opts))
                    (do (chat/add-message! ctx {:role :assistant :content "captured"}) :continue)
                    (throw (ex-info "intentional stopped Run" {}))))]
    (#'prefix/with-owned-room
     (fn [room conn]
       (let [chat-id (d/q '[:find ?id . :in $ ?slug
                            :where [?c :room/slug ?slug] [?c :chat/id ?id]]
                          @conn (store/room-id->slug (:id room)))]
         (resource/install-connection! conn (:id room) chat-id)
         (ts/mint! room {:id (random-uuid) :resources {resource/microdollars 1000000M}})
         (let [handle (program/hire! room @#'prefix/team :worker
                                     {:task "invalid retained bytes"
                                      :resources {resource/microdollars 100000M}})
               result (deref handle 60000 ::timeout)
               id (program/run-id handle)
               _ (lifecycle/await-closed! room (resource/run-wallet-id id) 10000)
               old (run/run room id)
               ref (:run/conversation-ref old)
               room-balance (resource/balance room)
               calls (atom {})
               entered! (fn [boundary]
                          (fn [& _] (swap! calls update boundary (fnil inc 0))
                            (throw (ex-info "Forbidden pre-validation step" {:boundary boundary}))))]
           (is (= :failed (:run/status result)))
           (is (uuid? ref))
           (is (= {resource/microdollars 1000000M} room-balance) "the wallet returned its grant at its seal")
           ;; Real same-store corruption, not a mocked loader exception.
           (k/bassoc (:store @conn) ref (.getBytes "{}" "UTF-8") {:sync? true})
           (let [before (set (d/datoms @conn :eavt))]
             (with-redefs [checkpoint/preflight! (entered! :preflight)
                           world/open! (entered! :world)
                           run/start! (entered! :claim)
                           resource/allocate-run! (entered! :allocation)]
               (is (thrown? Exception (program/resume! room room id))))
             (is (empty? @calls))
             (is (= before (set (d/datoms @conn :eavt))))
             (is (= old (run/run room id)))
             (is (= room-balance (resource/balance room)))
             (is (nil? (:run/resumed-by (run/run room id))))
             (is (empty? (run/active-runs (:id room)))))))))))
