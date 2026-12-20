(ns dvergr.agent.run-resume-test
  "Resuming a stopped Run from its checkpoint (port step 7, C3): each gap
   between model steps is checkpointed on the Run; a new Run continues from
   the latest one, caused by the old, which it resumes once. Ported from the
   savepoint-era tests onto claim-first resume and the seal model: the old
   wallet sealed at its end, the successor is granted its return again."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.program :as program]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.world :as world]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.context :as chat-context]
            [dvergr.chat.schema :as chat-schema]
            [dvergr.discourse :as d]
            [dvergr.model.providers :as providers]
            [dvergr.resource :as resource]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.registry :as registry]
            [dvergr.room.store :as room-store]
            [dvergr.room.store.datahike :as datahike-store]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox]
            [dvergr.test-support :as ts]
            [kontor.governance :as kontor-governance]
            [org.replikativ.spindel.core :as spindel]))

(defn- durable-room [id]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? false :schema-flexibility :write}]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)}))))

(def ^:private team
  (roster/make-agent
   (roster/make-roster {:id :resume-team})
   {:id :worker
    :tools #{:clojure_eval}
    :model-policy {:provider :codex-subscription :model "codex-subscription-sol"}
    :program {:kind :llm :max-model-steps 6 :auto-compact? false}}))

(defn- tool-step! [chat-ctx n]
  (chat-context/add-message! chat-ctx {:role :assistant :content ""
                                       :tool-uses [{:tool-use/id (str "call-" n)
                                                    :tool-use/name "clojure_eval"
                                                    :tool-use/input {:code "(+ 1 1)"}}]})
  (chat-context/add-message! chat-ctx {:role :tool-result :tool-use-id (str "call-" n) :content "=> 2"})
  :continue)

(defn- answer! [chat-ctx]
  (chat-context/add-message! chat-ctx {:role :assistant :content "The result is 2."})
  :complete)

(defn- in-world [room f] (spindel/with-world (:ctx room) (f)))

(defn- await-handle [room h] (in-world room #(deref h 60000 ::timeout)))

(defn- resume! [room run-id] (in-world room #(program/resume! room room run-id)))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest a-stopped-run-continues-from-its-last-turn
  (let [room (durable-room :resume-room)
        seen (atom [])
        first-metrics (atom nil)]
    (try
      ;; the first Run: a tool step, then its model call fails (as a process
      ;; that stopped would leave it: failed, holding the gap after step 0)
      (let [first-run
            (with-redefs [providers/ensure-initialized! (constantly nil)
                          dvergr.chat.accounting/calculate-cost (fn [_type amount & _] amount)
                          chat-agent/run-agent-turn!
                          (fn [chat-ctx opts]
                            (if (zero? (:turn-number opts))
                              (do (chat-context/account-usage! chat-ctx :output-tokens 250000)
                                  (tool-step! chat-ctx 0))
                              (throw (ex-info "the process stopped" {}))))]
              (let [h (in-world room #(program/hire! room team :worker {:task "calculate" :role :candidate}))]
                (reset! first-metrics (:run/metrics (await-handle room h)))
                (program/run-id h)))
            old (run/run room first-run)
            record (checkpoint/run-record old)]
        (testing "the failed Run holds the checkpoint of the gap after its completed step"
          (is (= :failed (:run/status old)))
          (is (= 0 (:checkpoint/step record)))
          (is (= first-run (:checkpoint/run record)))
          (is (= record (clojure.edn/read-string (pr-str record))) "plain data"))
        (testing "resuming: a new Run, caused by the old, continuing at step 1 with its conversation"
          (let [second-run
                (with-redefs [providers/ensure-initialized! (constantly nil)
                              ;; the harness prompt changed since the Run stopped
                              dvergr.sandbox/sandbox-prompt-pointer "a newer sandbox prompt"
                              chat-agent/run-agent-turn!
                              (fn [chat-ctx opts]
                                (swap! seen conj {:step (:turn-number opts)
                                                  :budget (:total (chat-context/get-budget chat-ctx))
                                                  :messages (mapv :message/role (chat-context/get-messages chat-ctx))})
                                (if (= 1 (:turn-number opts))
                                  (tool-step! chat-ctx 1)
                                  (answer! chat-ctx)))]
                  (let [h (resume! room first-run)
                        result (await-handle room h)]
                    (is (= :completed (:run/status result)) (pr-str (select-keys result [:run/status :run/error])))
                    (is (= "The result is 2." (:run/value result)))
                    (is (= (select-keys @first-metrics [:prompt-id :inputs-id])
                           (select-keys (:run/metrics result) [:prompt-id :inputs-id]))
                        "it records the system prompt it continues with, the stopped Run's")
                    (program/run-id h)))
                successor (run/run room second-run)]
            (is (= :candidate (:run/role successor)) "the successor plays the part its predecessor did")
            (is (= [[first-run "call-0"] [second-run "call-1"]]
                   (->> (d/messages room)
                        (filter #(= :_activity (:to %)))
                        (mapcat (fn [{:keys [metadata]}]
                                  (map #(vector (:run-id metadata) (:tool-use/id %))
                                       (:tool-uses metadata))))
                        vec))
                "Each Run publishes only the tool work it performed")
            (is (= [1 2] (mapv :step @seen)) "the steps count on from the checkpoint")
            (is (= 1000000 (:budget (first @seen)))
                "unfunded, it gets its configured budget again: the wallet decides (D-7c)")
            (is (= [:system :user :assistant :tool-result] (:messages (first @seen)))
                "the conversation is the old Run's, up to the checkpoint")
            (is (contains? (:run/caused-by successor) first-run))
            (is (= first-run (:run/resumes successor)))
            (is (= second-run (:run/resumed-by (run/run room first-run))))
            (is (nil? (:run/checkpoint (run/run room first-run))) "the claim moved the checkpoint")
            (is (nil? (:run/checkpoint successor)) "and the completed successor released it")
            (testing "and a Run is resumed once: the chain ends at the completed successor"
              (is (= ::program/run-not-stopped (error-type #(resume! room first-run))))))))
      (finally (d/close-room! room)))))

(defn- resource-room [id]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :keep-history? true :schema-flexibility :write}
        chat-id (random-uuid)]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (chat-schema/ensure-full-schema! conn)
      (dh/transact conn [(merge (chat-schema/create-chat-entity {:id chat-id :title (name id)})
                                {:room/slug (room-store/room-id->slug id) :room/type :internal})])
      (resource/install-connection! conn id chat-id)
      [(d/make-room {:id id :ctx (rctx/world) :store (datahike-store/make conn)}) conn])))

(defn- md [n] {resource/microdollars n})

(defn- sealed! [room run-id]
  (is (= :sealed (:state (lifecycle/await-closed! room (resource/run-wallet-id run-id) 10000)))))

(deftest a-failed-resume-before-its-claim-leaves-the-old-run-untouched
  (let [[room conn] (resource-room :resume-failure-room)]
    (try
      (ts/mint! room {:id (random-uuid) :resources (md 10000000M)})
      (let [first-run
            (with-redefs [providers/ensure-initialized! (constantly nil)
                          chat-agent/run-agent-turn!
                          (fn [chat-ctx opts]
                            (if (zero? (:turn-number opts))
                              (tool-step! chat-ctx 0)
                              (throw (ex-info "the process stopped" {}))))]
              (let [h (in-world room #(program/hire! room team :worker
                                                     {:task "calculate" :resources (md 4000000M)}))]
                (await-handle room h)
                (program/run-id h)))
            _ (sealed! room first-run)
            old (run/run room first-run)
            room-balance (resource/balance room)
            runs (count (run/runs room))
            untouched? (fn []
                         (and (= old (run/run room first-run))
                              (= room-balance (resource/balance room))
                              (= runs (count (run/runs room)))
                              (empty? (run/active-runs :resume-failure-room))))]
        (is (= (md 10000000M) room-balance) "the stopped Run's wallet returned its grant at its seal")
        (testing "a world that cannot open"
          (with-redefs [providers/ensure-initialized! (constantly nil)
                        world/open! (fn [& _] (throw (ex-info "no world" {})))]
            (is (thrown-with-msg? Exception #"no world" (resume! room first-run))))
          (is (untouched?) "no claim, no allocation"))
        (testing "a Run that cannot be admitted"
          (with-redefs [providers/ensure-initialized! (constantly nil)
                        run/start! (fn [& _] (throw (ex-info "no admission" {})))]
            (is (thrown-with-msg? Exception #"no admission" (resume! room first-run))))
          (is (untouched?) "no claim, no allocation"))
        (testing "a seal that cannot be read"
          (with-redefs [providers/ensure-initialized! (constantly nil)
                        lifecycle/wallet-seal (fn [& _] (throw (ex-info "store down" {})))]
            (is (thrown-with-msg? Exception #"store down" (resume! room first-run))))
          (is (untouched?) "the resume stops before anything changes"))
        (testing "after its claim a failure leaves the checkpoint on the successor, which resumes in turn"
          (let [allocation-failed
                (with-redefs [providers/ensure-initialized! (constantly nil)
                              resource/allocate-run! (fn [& _] (throw (ex-info "no allocation" {})))]
                  (is (thrown-with-msg? Exception #"no allocation" (resume! room first-run)))
                  (:run/resumed-by (run/run room first-run)))
                s1 (run/run room allocation-failed)]
            (is (= :failed (:run/status s1)))
            (is (= :resource-allocation-failed (:run/reason s1)))
            (is (= first-run (:checkpoint/run (checkpoint/run-record s1))) "it holds the checkpoint")
            (is (= room-balance (resource/balance room)) "the funds stayed at the source")
            (let [spawn-failed
                  (with-redefs [providers/ensure-initialized! (constantly nil)
                                d/spawn-in! (fn [& _] (throw (ex-info "no spawn" {})))]
                    (let [h (resume! room first-run)]
                      (is (= :failed (:run/status (await-handle room h))))
                      (program/run-id h)))
                  s2 (run/run room spawn-failed)]
              (is (= allocation-failed (:run/resumes s2)) "resuming the first Run resumed the chain's tail")
              (is (= :spawn-failed (:run/reason s2)))
              (is (some? (checkpoint/run-record s2)))
              (sealed! room spawn-failed)
              (is (= room-balance (resource/balance room)) "its grant returned at its seal")
              (testing "the chain still resumes, granted what the last allocated Run returned"
                (let [observed (promise)
                      h (with-redefs [providers/ensure-initialized! (constantly nil)
                                      chat-agent/run-agent-turn!
                                      (fn [chat-ctx opts]
                                        (deliver observed (resource/run-balance room (:run-id opts)))
                                        (answer! chat-ctx))]
                          (let [h (resume! room first-run)]
                            (is (= :completed (:run/status (await-handle room h))))
                            h))
                      s3 (program/run-id h)]
                  (is (= (md 4000000M) (deref observed 1000 ::timeout)))
                  (is (= spawn-failed (:run/resumes (run/run room s3))))
                  (sealed! room s3)
                  (is (= room-balance (resource/balance room)) "its remainder returned to the Room")))))))
      (finally
        (kontor-governance/ungovern! conn)
        (d/close-room! room)))))

(deftest a-resumed-run-is-not-charged-again-for-what-was-spent
  (let [[room conn] (resource-room :resume-spend-room)
        seen (atom nil)
        ;; a budget above the wallet: the wallet is what bounds the Run
        team (roster/make-agent
              (roster/make-roster {:id :resume-spend-team})
              {:id :worker
               :tools #{:clojure_eval}
               :model-policy {:provider :codex-subscription :model "codex-subscription-sol"}
               :program {:kind :llm :max-model-steps 6 :auto-compact? false :budget-dollars 5.0}})]
    (try
      (ts/mint! room {:id (random-uuid) :resources (md 10000000M)})
      (let [first-run
            ;; step 0 spends $0.25 from the wallet, then the model call fails
            (with-redefs [providers/ensure-initialized! (constantly nil)
                          dvergr.chat.accounting/calculate-cost (fn [_type amount & _] amount)
                          chat-agent/run-agent-turn!
                          (fn [chat-ctx opts]
                            (if (zero? (:turn-number opts))
                              (do (chat-context/account-usage! chat-ctx :output-tokens 250000)
                                  (tool-step! chat-ctx 0))
                              (throw (ex-info "the process stopped" {}))))]
              (let [h (in-world room #(program/hire! room team :worker
                                                     {:task "calculate" :resources (md 4000000M)}))]
                (await-handle room h)
                (program/run-id h)))]
        (sealed! room first-run)
        (is (= (md 9750000M) (resource/balance room)) "step 0 was paid once; the rest returned at the seal")
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/run-agent-turn!
                      (fn [chat-ctx _opts]
                        (reset! seen (:total (chat-context/get-budget chat-ctx)))
                        (answer! chat-ctx))]
          (let [h (resume! room first-run)]
            (is (= :completed (:run/status (await-handle room h))))
            (sealed! room (program/run-id h))))
        (is (= 3750000 @seen)
            "the resumed Run's budget is what the returned wallet holds: the stopped Run's spend is not taken off it again")
        (is (= (md 9750000M) (resource/balance room)) "the Room paid the $0.25 once, and got the rest back"))
      (finally
        (kontor-governance/ungovern! conn)
        (d/close-room! room)))))

(deftest a-resumed-run-keeps-the-limits-its-original-hire-set
  (let [room (durable-room :resume-limits-room)
        seen (atom [])]
    (try
      (let [first-run
            (with-redefs [providers/ensure-initialized! (constantly nil)
                          chat-agent/run-agent-turn!
                          (fn [chat-ctx opts]
                            (if (zero? (:turn-number opts))
                              (tool-step! chat-ctx 0)
                              (throw (ex-info "the process stopped" {}))))]
              ;; the AgentDef allows 6 steps and $1; this hire allows 3 and $0.5
              (let [h (in-world room #(program/hire! room team :worker
                                                     {:task "calculate"
                                                      :limits {:max-model-steps 3 :budget-dollars 0.5}}))]
                (is (= :failed (:run/status (await-handle room h))))
                (program/run-id h)))]
        (is (= {:max-model-steps 3 :budget-dollars 0.5}
               (:checkpoint/limits (checkpoint/run-record (run/run room first-run))))
            "the checkpoint records the hire's limits")
        (with-redefs [providers/ensure-initialized! (constantly nil)
                      chat-agent/run-agent-turn!
                      (fn [chat-ctx opts]
                        (swap! seen conj {:step (:turn-number opts)
                                          :budget (:total (chat-context/get-budget chat-ctx))})
                        (tool-step! chat-ctx (:turn-number opts)))]
          (let [result (await-handle room (resume! room first-run))]
            (is (= :failed (:run/status result)) "it never completes: it keeps taking steps")
            (is (= [1 2] (mapv :step @seen)) "the step bound counts the chain's steps: 3 in all")
            (is (= 3 (get-in result [:run/metrics :model-steps])))
            (is (= {:limit :max-model-steps :model-step 2}
                   (select-keys (get-in result [:run/metrics :failure]) [:limit :model-step])))
            (is (= 500000 (:budget (first @seen))) "the hire's dollar bound, not the AgentDef's"))))
      (finally (d/close-room! room)))))

(deftest programmed-hire-pauses-and-resumes-at-the-funded-step
  (let [room (durable-room :programmed-hire)
        source (slurp (io/resource "dvergr/room/examples/hire.sci"))
        roster (assoc-in team [:roster/agents :worker :agent/program :speaker-id]
                         (program/speaker-id source))
        seen (atom [])]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [ctx opts]
                      (swap! seen conj [(:turn-number opts) (:total (chat-context/get-budget ctx))])
                      (tool-step! ctx (:turn-number opts)))]
        (let [h (in-world room #(program/hire-in! room room roster :worker
                                                  {:task "calculate"
                                                   :limits {:max-model-steps 3 :budget-dollars 0.5}}
                                                  {:speaker-source source}))
              paused (await-handle room h)
              id (program/run-id h)
              continue! (fn [s] (in-world room #(program/resume! room room id {:speaker-source s})))]
          (is (= [:cancelled :speaker-paused] ((juxt :run/status :run/reason) paused)))
          (is (= [[0 500000]] @seen))
          (is (= 0 (:checkpoint/step (checkpoint/run-record (run/run room id)))))
          (doseq [s [nil (str source " ")]]
            (is (= ::program/invalid-speaker (error-type #(continue! s)))))
          (is (nil? (:run/resumed-by (run/run room id))))
          (let [result (await-handle room (continue! source))]
            (is (= :failed (:run/status result)))
            (is (= :max-model-steps (get-in result [:run/metrics :failure :limit])))
            (is (= [[0 500000] [1 500000] [2 500000]] @seen)))))
      (finally (d/close-room! room)))))

(deftest resuming-a-speaker-does-not-buy-another-output-reminder
  (let [room (durable-room :programmed-reminder)
        source (slurp (io/resource "dvergr/room/examples/hire.sci"))
        roster (assoc-in team [:roster/agents :worker :agent/program :speaker-id]
                         (program/speaker-id source))
        seen (atom [])]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [ctx opts] (swap! seen conj (:turn-number opts)) (answer! ctx))]
        (let [h (in-world room #(program/hire-in! room room roster :worker
                                                  {:task "write" :limits {:required-outputs ["/out/missing"]}}
                                                  {:speaker-source source}))
              id (program/run-id h)]
          (is (= :speaker-paused (:run/reason (await-handle room h))))
          (is (true? (:checkpoint/outputs-nudged? (checkpoint/run-record (run/run room id)))))
          (let [next-h (in-world room #(program/resume! room room id {:speaker-source source}))]
            (is (= :completed (:run/status (await-handle room next-h))))
            (is (= [0 1] @seen)))))
      (finally (d/close-room! room)))))

(deftest a-programmed-pause-cannot-certify-an-evaluation
  (let [room (durable-room :programmed-verdict)
        source (slurp (io/resource "dvergr/room/examples/hire.sci"))
        roster (assoc-in team [:roster/agents :worker :agent/program :speaker-id]
                         (program/speaker-id source))]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn! (fn [ctx opts] (tool-step! ctx (:turn-number opts)))]
        (let [h (in-world room #(program/hire-in! room room roster :worker
                                                  {:task "calculate" :settlement :deferred}
                                                  {:speaker-source source}))
              result (await-handle room h)]
          (try
            (is (= [:failed :speaker-paused] ((juxt :run/status :run/reason) result)))
            (is (= 1 (get-in result [:run/metrics :model-steps])))
            (is (nil? (:run/output result)))
            (finally
              (when-let [fork (registry/lookup (:run/world result))]
                (in-world room #(d/discard-deferred fork)))))))
      (finally (d/close-room! room)))))

(deftest only-explicit-host-resume-can-pass-an-unanswered-gap
  (let [room (durable-room :programmed-gap)
        source "(require '[org.replikativ.spindel.core :as sp]) (sp/task :complete)"
        roster (assoc-in team [:roster/agents :worker :agent/program :speaker-id]
                         (program/speaker-id source))
        seen (atom [])]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/run-agent-turn!
                    (fn [ctx {:keys [turn-number]}]
                      (swap! seen conj turn-number)
                      (if (zero? turn-number) (tool-step! ctx turn-number) (answer! ctx)))]
        (let [h (in-world room #(program/hire-in! room room roster :worker {:task "calculate"}
                                                  {:speaker-source source}))
              result (await-handle room h)
              id (program/run-id h)]
          (is (= :failed (:run/status result)))
          (is (nil? (:run/output result)))
          (is (= [0] @seen))
          (is (= 0 (:checkpoint/step (checkpoint/run-record (run/run room id)))))
          (let [successor (in-world room #(program/resume! room room id {:speaker-source source}))]
            (is (= :completed (:run/status (await-handle room successor))))
            (is (= [0 1] @seen)))))
      (finally (d/close-room! room)))))

(deftest a-delegated-resume-rechecks-the-summary-provider-before-claim
  (let [room (durable-room :delegated-summary)
        source (slurp (io/resource "dvergr/room/examples/hire.sci"))
        roster (update-in team [:roster/agents :worker :agent/program] assoc
                          :auto-compact? true :compaction-model "summary"
                          :speaker-id (program/speaker-id source))
        policy {:providers #{:codex-subscription} :tools #{:clojure_eval} :sandboxes #{#{}}}
        provider (atom :codex-subscription)]
    (try
      (with-redefs [providers/ensure-initialized! (constantly nil)
                    chat-agent/summary-route (fn [_ _] {:model "summary" :provider @provider})
                    chat-agent/run-agent-turn! (fn [ctx opts]
                                                 (if (zero? (:turn-number opts)) (tool-step! ctx 0) (answer! ctx)))]
        (let [h (in-world room #(program/hire-in! room room roster :worker {:task "write"}
                                                  {:speaker-source source :delegation-policy policy}))
              id (program/run-id h)
              resume (fn [] (in-world room #(program/resume! room room id {:speaker-source source})))]
          (is (= :speaker-paused (:run/reason (await-handle room h))))
          (is (= policy (:checkpoint/delegation-policy (checkpoint/run-record (run/run room id)))))
          (reset! provider :other)
          (is (= :dvergr.agent.authority/exceeds-policy (error-type resume)))
          (is (nil? (:run/resumed-by (run/run room id))))
          (reset! provider :codex-subscription)
          (is (= :completed (:run/status (await-handle room (resume)))))))
      (finally (d/close-room! room)))))

(deftest resume-preserves-experiment-capability-scope-and-deadline
  (let [room (durable-room :resume-authority)]
    (try
      (let [deadline-nanos (+ (System/nanoTime) (* 600 1000000000))
            first-run
            (with-redefs [providers/ensure-initialized! (constantly nil)
                          chat-agent/run-agent-turn!
                          (fn [chat-ctx opts]
                            (if (zero? (:turn-number opts))
                              (tool-step! chat-ctx 0)
                              (throw (ex-info "the process stopped" {}))))]
              (let [h (in-world room #(program/hire-prepared-in! room room team :worker {:task "calculate"} nil nil
                                                                 {:experiment-capabilities {}
                                                                  :deadline-nanos deadline-nanos}))]
                (is (= :failed (:run/status (await-handle room h))))
                (program/run-id h)))
            {:keys [capability-refs deadline-at]} (:checkpoint/authority (checkpoint/run-record (run/run room first-run)))
            resume-with #(in-world room (fn [] (program/resume! room room first-run %)))]
        (testing "the checkpoint records the scope's refs and the deadline"
          (is (= {:evaluators #{} :world-setups #{}} capability-refs))
          (is (< (Math/abs (- deadline-at (+ (System/currentTimeMillis) 600000))) 5000)))
        (testing "a successor without a scope, or with a wider one, is refused before its claim"
          (is (= ::program/capabilities-required (error-type #(resume-with {}))))
          (is (= ::program/capabilities-widened
                 (error-type #(resume-with {:experiment-capabilities {:evaluators {{:id :test/judge} :judge}}}))))
          (is (nil? (:run/resumed-by (run/run room first-run)))))
        (testing "the same empty scope resumes, under the predecessor's deadline"
          (let [hosted (atom nil)
                original @#'program/hire-prepared-in!]
            (with-redefs-fn {#'program/hire-prepared-in!
                             (fn [& args] (reset! hosted (last args)) (apply original args))
                             #'providers/ensure-initialized! (constantly nil)
                             #'chat-agent/run-agent-turn! (fn [ctx _] (answer! ctx))}
              (fn []
                (let [result (await-handle room (resume-with {:experiment-capabilities {}
                                                              :deadline-nanos (+ deadline-nanos (* 3600 1000000000))}))]
                  (is (= :completed (:run/status result)))
                  (is (= {} (:experiment-capabilities @hosted)))
                  (is (<= (:deadline-nanos @hosted) (+ deadline-nanos 5000000000))
                      "a later deadline from the caller does not widen the predecessor's")))))))
      (finally (d/close-room! room))))
  (testing "a recorded deadline that passed refuses the resume"
    (is (= ::program/deadline-passed
           (error-type #(#'program/successor-authority (random-uuid) {:deadline-at (- (System/currentTimeMillis) 1000)} {})))))
  (testing "an unscoped predecessor without a deadline leaves the caller's options"
    (is (= {:deadline-nanos 7} (#'program/successor-authority (random-uuid) nil {:deadline-nanos 7})))))
