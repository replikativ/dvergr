(ns dvergr.benchmarks.tau2-provider-test
  "tau2 on the generic evaluation path: the grader behind the evaluator
   boundary, the conversation hosted by the Run in a forked world that is
   discarded after certification, experiments through `experiment/run` with
   resume. Scripted models replay the gold actions."
  (:require [dvergr.test-model :as test-model]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.test-support :as support]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.agent.episode :as attempts]
            [dvergr.agent.evaluation :as evaluation]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.agent.room-context :as room-context]
            [dvergr.benchmarks.tau2.core :as t2]
            [dvergr.benchmarks.tau2.episode :as episode]
            [dvergr.benchmarks.tau2.experiment :as tx]
            [dvergr.benchmarks.tau2.provider :as provider]
            [dvergr.discourse :as d]
            [dvergr.model.chat :as model-chat]
            [dvergr.room.registry :as registry]
            [dvergr.runtime.preparation :as preparation]
            [org.replikativ.spindel.core :as spindel]))

(use-fixtures :each test-model/with-scripted-model)

(def ^:private checkout?
  (.exists (io/file t2/default-root "data/tau2/domains/telecom/db.toml")))

(defn- without-nl [domain]
  (update domain :tasks
          (fn [tasks] (into (array-map)
                            (map (fn [[k t]] [k (update-in t ["evaluation_criteria" "reward_basis"]
                                                           #(vec (remove #{"NL_ASSERTION"} %)))]))
                            tasks))))

(defn- gold-pair
  "Scripted candidate and customer sharing one cursor over the task's gold
   actions: whichever side owns the next action performs it."
  []
  (let [cursors (atom {})
        cursor (fn [task] (or (get @cursors (get task "id"))
                              (get (swap! cursors assoc (get task "id") (atom 0)) (get task "id"))))
        actions #(vec (get-in % ["evaluation_criteria" "actions"]))
        user? #(= "user" (get % "requestor"))
        emit (fn [task]
               (let [c (cursor task)
                     {:strs [name arguments action_id]} (nth (actions task) @c)]
                 (swap! c inc)
                 {:tool-calls [{:id (or action_id (str "a" @c)) :name name :arguments arguments}]}))]
    {:agent-generate
     (fn [task]
       (fn [_]
         (let [a (get (actions task) @(cursor task))]
           (cond (nil? a) {:content (str "All done. "
                                         (str/join " " (get-in task ["evaluation_criteria" "communicate_info"]))
                                         " ###STOP###")}
                 (user? a) {:content "Please go ahead on your side."}
                 :else (emit task)))))
     :user-fn-for
     (fn [task]
       (fn [_]
         (let [a (get (actions task) @(cursor task))]
           (if (and a (user? a)) (emit task) {:content "Done on my side."}))))}))

;; Every candidate here names a model, so each of its cells runs on a grant
;; (`evaluation/evaluate` refuses one without): the rooms keep a ledger
;; (`support/ledger-store`), and a test pays the grant in as an operator
;; would (`support/granted`, `support/funded-plan`).
(defn- team []
  (tx/candidate-roster [{:id :gold :harness :reference :model test-model/scripted-model}]))

(deftest retail-gold-through-evaluate
  (if-not checkout?
    (support/skip! "retail-gold-through-evaluate: no ../tau2-bench checkout")
    (let [dom (without-nl (t2/load-domain "retail"))
          task (get-in dom [:tasks "0"])
          {:keys [agent-generate user-fn-for]} (gold-pair)
          caps (provider/capabilities dom {:user-fn (user-fn-for task)
                                           :agent-generate agent-generate})
          env (provider/environment-def dom "0" caps {:timeout-ms 60000})
          room (d/make-room {:ctx (rctx/world) :id :tau2/provider-retail :store (support/ledger-store :tau2/provider-retail)})]
      (try
        (spindel/with-world (:ctx room)
          (let [result @(evaluation/evaluate room (team) :gold env (:evaluator caps)
                                             (support/granted room (team) :gold env
                                                              {:world-setup (:world-setup caps)
                                                               :protocol (:protocol caps)}))
                receipt (:attempt-receipt result)
                attempt (first (attempts/attempts room {:limit 10}))]
            (is (= 1.0 (:attempt/reward receipt)))
            (is (= :completed (:attempt/status receipt)))
            (is (= :trusted (get-in receipt [:attempt/metrics :verifier-trust])))
            (is (true? (get-in receipt [:attempt/checks :db])))
            (testing "the certified Attempt is durable and carries the graded log"
              (is (= (:attempt/id receipt) (:attempt/id attempt)))
              (is (seq (get-in attempt [:attempt/evidence :trajectory])))
              (is (= :agent-stop (get-in attempt [:attempt/evidence :result :termination]))))
            (testing "the episode ran in a forked world that was discarded"
              (is (= :discarded (:run/settlement-status (run/run room (:run/id result)))))
              (let [world-id (get-in result [:run/result :run/world])]
                (is (some? world-id))
                (is (nil? (registry/lookup world-id)))))
            (testing "no Run is left alive"
              (is (empty? (run/active-runs (:id room)))))))
        (finally (d/close-room! room))))))

(deftest the-judge-s-answers-are-evidence
  (if-not checkout?
    (support/skip! "the-judge-s-answers-are-evidence: no ../tau2-bench checkout")
    (let [dom (t2/load-domain "retail")
          task (get-in dom [:tasks "108"])
          {:keys [agent-generate user-fn-for]} (gold-pair)
          asked (atom 0)
          verdict (atom true)
          judge (fn [{:keys [messages]}]
                  (swap! asked inc)
                  (is (str/includes? (:content (first messages)) "expectedOutcomes"))
                  {:content (str "{\"results\": ["
                                 (str/join ", " (for [a (get-in task ["evaluation_criteria" "nl_assertions"])]
                                                  (str "{\"expectedOutcome\": " (pr-str a)
                                                       ", \"reasoning\": \"seen\", \"metExpectation\": " @verdict "}")))
                                 "]}")})
          caps (provider/capabilities dom {:user-fn (user-fn-for task)
                                           :agent-generate agent-generate
                                           :judge-fn judge})
          env (provider/environment-def dom "108" caps {:timeout-ms 60000})
          room (d/make-room {:ctx (rctx/world) :id :tau2/provider-judge :store (support/ledger-store :tau2/provider-judge)})]
      (is (some #{"NL_ASSERTION"} (get-in task ["evaluation_criteria" "reward_basis"])))
      (try
        (spindel/with-world (:ctx room)
          (let [result @(evaluation/evaluate room (team) :gold env (:evaluator caps)
                                             (support/granted room (team) :gold env
                                                              {:world-setup (:world-setup caps)
                                                               :protocol (:protocol caps)}))
                receipt (:attempt-receipt result)
                evidence (:attempt/evidence (first (attempts/attempts room {:limit 10})))]
            (is (= 1.0 (:attempt/reward receipt)))
            (is (true? (get-in receipt [:attempt/checks :nl-assertion])))
            (is (= 1 @asked) "the judge was asked once, when the Attempt was observed")
            (testing "its answers are kept in the evidence"
              (is (= [{:assertion (first (get-in task ["evaluation_criteria" "nl_assertions"]))
                       :met true :justification "seen"}]
                     (:nl-assertions evidence))))
            (testing "the certified Attempt re-verifies from its evidence alone"
              (reset! verdict false)
              (let [again ((:verify (:evaluator caps)) env evidence)]
                (is (= 1 @asked) "no model call")
                (is (= (:attempt/reward receipt) (:reward again)))
                (is (= (:attempt/checks receipt) (:checks again)))))))
        (finally (d/close-room! room))))))

(deftest telecom-experiment-resumes
  (if-not checkout?
    (support/skip! "telecom-experiment-resumes: no ../tau2-bench checkout")
    (let [dom (without-nl (t2/load-domain "telecom"))
          ids (->> (get-in dom [:splits "base"])
                   (filter #(some (fn [a] (= "user" (get a "requestor")))
                                  (get-in dom [:tasks % "evaluation_criteria" "actions"])))
                   (take 2) vec)
          {:keys [agent-generate user-fn-for]} (gold-pair)
          caps (provider/capabilities dom {:user-generate user-fn-for
                                           :agent-generate agent-generate})
          envs (mapv #(provider/environment-def dom % caps {:timeout-ms 60000}) ids)
          team (team)
          exp (experiment/make-experiment
               {:id :tau2/provider-telecom
                :dataset (experiment/make-dataset {:id :tau2.telecom/two :environments envs})
                :candidates (roster/agents team)
                :repetitions 1})
          run-exp (fn [room]
                    (spindel/with-world (:ctx room)
                      @(experiment/run room team exp
                                       {(evaluation/evaluator-ref (:evaluator caps)) (:evaluator caps)}
                                       {:world-setups {(evaluation/world-setup-ref (:world-setup caps)) (:world-setup caps)}
                                        :protocols {(evaluation/protocol-ref (:protocol caps)) (:protocol caps)}
                                        :funding (support/funded-plan room team exp)
                                        :resume? true})))
          room (d/make-room {:ctx (rctx/world) :id :tau2/provider-telecom :store (support/ledger-store :tau2/provider-telecom)})]
      (try
        (let [first-run (run-exp room)]
          (is (= 2 (count (:attempts first-run))))
          (is (every? #(= 1.0 (get-in % [:attempt/receipt :attempt/reward])) (:attempts first-run)))
          (is (every? #(true? (get-in % [:attempt/receipt :attempt/checks :env-assertion]))
                      (:attempts first-run))
              "graded by the domain's environment assertions")
          (testing "a second run of the same ExperimentDef resumes: nothing is re-run"
            (let [second-run (run-exp room)]
              (is (every? :resumed? (:results second-run)))
              (is (= (set (map :attempt/id (:attempts first-run)))
                     (set (map :attempt/id (:attempts second-run)))))
              (is (= 2 (count (attempts/attempts room {:limit 100})))))))
        (finally (d/close-room! room))))))

(def ^:private usage {:input-tokens 1 :output-tokens 1})

(defn- scripted-chat [responses]
  (let [n (atom -1)]
    (fn [_ _] (nth responses (min (swap! n inc) (dec (count responses)))))))

(deftest dvergr-candidates-through-evaluate
  (if-not checkout?
    (support/skip! "dvergr-candidates-through-evaluate: no ../tau2-bench checkout")
    (let [dom (without-nl (t2/load-domain "retail"))
          gold (get-in dom [:tasks "0" "evaluation_criteria" "actions"])
          tool-responses (conj (mapv (fn [{:strs [name arguments action_id]}]
                                       {:content "" :usage usage
                                        :tool-calls [{:id action_id :name name :input arguments}]})
                                     gold)
                               {:content "Done. ###STOP###" :usage usage})
          code (str "(doseq [[n a] " (pr-str (mapv (fn [{:strs [name arguments]}] [name arguments]) gold))
                    "] ((ns-resolve 'tau2 (symbol n)) a))")
          repl-responses [{:content "" :usage usage
                           :tool-calls [{:id "e1" :name "clojure_eval" :input {:code code}}]}
                          {:content "Done. ###STOP###" :usage usage}]]
      (doseq [[action-space responses] [[:tools tool-responses] [:repl repl-responses]]]
        (testing (str action-space)
          (let [caps (provider/capabilities dom {:user-fn (constantly {:content "I need help with an exchange."})})
                env (provider/environment-def dom "0" caps {:timeout-ms 120000})
                team (tx/candidate-roster [{:id :dv :harness :dvergr :action-space action-space
                                            :model test-model/scripted-model}] dom)
                room-id (keyword "tau2" (str "provider-dv-" (name action-space)))
                room (d/make-room {:ctx (rctx/world) :id room-id :store (support/ledger-store room-id)})]
            (try
              (with-redefs [model-chat/chat (scripted-chat responses)]
                (spindel/with-world (:ctx room)
                  (let [result @(evaluation/evaluate room team :dv env (:evaluator caps)
                                                     (support/granted room team :dv env
                                                                      {:world-setup (:world-setup caps)
                                                                       :protocol (:protocol caps)}))
                        receipt (:attempt-receipt result)
                        attempt (first (attempts/attempts room {:limit 10}))]
                    (is (= :completed (:attempt/status receipt)) (pr-str (:run/result result)))
                    (is (= 1.0 (:attempt/reward receipt)))
                    (is (= (count gold)
                           (count (filter #(= :tool (:kind %))
                                          (get-in attempt [:attempt/evidence :trajectory]))))
                        "every tool call, including those made inside clojure_eval, is in the graded log")
                    (is (empty? (run/active-runs (:id room)))))))
              (finally (d/close-room! room)))))))))

(deftest the-greeting-phase-does-not-race-the-agent-s-first-preparation
  ;; The customer answers the greeting at once, and the agent prepares its
  ;; working context for that turn under a room lease. The interleaving held
  ;; open deterministically: the episode's greeting phase runs while that
  ;; first preparation holds its lease, and the preparation finishes only
  ;; once the greeting phase is over. Reaching for the agent's context in the
  ;; greeting phase faulted the episode here ("live participant
  ;; preparation"); the REPL's namespace is installed by the first turn, so
  ;; every tool call still reaches the graded log, and the first model call
  ;; sees the greeting and the customer's plain reply, once each.
  (if-not checkout?
    (support/skip! "the-greeting-phase-does-not-race-the-agent-s-first-preparation: no ../tau2-bench checkout")
    (let [dom (without-nl (t2/load-domain "retail"))
          gold (get-in dom [:tasks "0" "evaluation_criteria" "actions"])
          code (str "(doseq [[n a] " (pr-str (mapv (fn [{:strs [name arguments]}] [name arguments]) gold))
                    "] ((ns-resolve 'tau2 (symbol n)) a))")
          responses [{:content "" :usage usage
                      :tool-calls [{:id "e1" :name "clojure_eval" :input {:code code}}]}
                     {:content "Done. ###STOP###" :usage usage}]]
      (doseq [action-space [:tools :repl]]
        (testing (str action-space)
          (let [responses (if (= :repl action-space)
                            responses
                            (conj (mapv (fn [{:strs [name arguments action_id]}]
                                          {:content "" :usage usage
                                           :tool-calls [{:id action_id :name name :input arguments}]})
                                        gold)
                                  {:content "Done. ###STOP###" :usage usage}))
                caps (provider/capabilities dom {:user-fn (constantly {:content "I need help with an exchange."})})
                env (provider/environment-def dom "0" caps {:timeout-ms 120000})
                team (tx/candidate-roster [{:id :dv :harness :dvergr :action-space action-space
                                            :model test-model/scripted-model}] dom)
                room-id (keyword "tau2" (str "greeting-race-" (name action-space)))
                room (d/make-room {:ctx (rctx/world) :id room-id :store (support/ledger-store room-id)})
                preparing (promise)
                greeted (promise)
                ;; what each side saw when it stopped waiting for the other
                lease-open-at-greeting (promise)
                staged-after-greeting (promise)
                first? (atom true)
                seen (atom [])
                chat (scripted-chat responses)
                stage room-context/stage-ctx!
                attach @#'episode/attach!]
            (try
              (with-redefs-fn
                {#'model-chat/chat (fn [messages opts] (swap! seen conj messages) (chat messages opts))
                 ;; the agent's first preparation, inside its lease: wait for
                 ;; the greeting phase to be over
                 #'room-context/stage-ctx!
                 (fn [room agent-id & args]
                   (when (and (= :agent agent-id) (compare-and-set! first? true false))
                     (deliver preparing true)
                     (deliver staged-after-greeting (deref greeted 30000 false)))
                   (apply stage room agent-id args))
                 ;; the greeting phase, once that preparation holds its lease
                 #'episode/attach!
                 (fn [episode & args]
                   (let [candidate (apply attach episode args)]
                     (update candidate :after-greeting
                             (fn [after-greeting]
                               (fn []
                                 (deliver lease-open-at-greeting
                                          (and (deref preparing 30000 false)
                                               (boolean (seq (preparation/open-leases (:room episode))))))
                                 (try (after-greeting) (finally (deliver greeted true))))))))}
                (fn []
                  (spindel/with-world (:ctx room)
                    (let [result @(evaluation/evaluate room team :dv env (:evaluator caps)
                                                       (support/granted room team :dv env
                                                                        {:world-setup (:world-setup caps)
                                                                         :protocol (:protocol caps)}))
                          receipt (:attempt-receipt result)
                          attempt (first (attempts/attempts room {:limit 10}))]
                      (is (true? (deref lease-open-at-greeting 0 nil))
                          "the greeting phase ran while the first preparation held its lease")
                      (is (true? (deref staged-after-greeting 0 nil))
                          "the first preparation finished only after the greeting phase")
                      (is (= :completed (:attempt/status receipt)) (pr-str (:run/result result)))
                      (is (= 1.0 (:attempt/reward receipt)))
                      (is (= (count gold)
                             (count (filter #(= :tool (:kind %))
                                            (get-in attempt [:attempt/evidence :trajectory]))))
                          "every tool call reached the graded log")
                      (testing "the first model call sees the greeting and the plain reply, once each"
                        (let [texts (mapv #(str (:content %)) (first @seen))]
                          (is (= 1 (count (filter #{t2/first-agent-message} texts))) (pr-str texts))
                          (is (= 1 (count (filter #{"I need help with an exchange."} texts))) (pr-str texts))))))))
              (finally
                (deliver greeted true)
                (d/close-room! room)))))))))

(deftest dvergr-candidate-provider-failure-is-a-fault
  ;; The candidate's provider fails; the customer is scripted and fine. The
  ;; episode must fault (re-run), not be graded as the model's failure.
  (if-not checkout?
    (support/skip! "dvergr-candidate-provider-failure-is-a-fault: no ../tau2-bench checkout")
    (let [dom (without-nl (t2/load-domain "retail"))
          caps (provider/capabilities dom {:user-fn (constantly {:content "I need help with an exchange."})})
          env (provider/environment-def dom "0" caps {:timeout-ms 120000})
          team (tx/candidate-roster [{:id :dv :harness :dvergr :model test-model/scripted-model}] dom)
          room (d/make-room {:ctx (rctx/world) :id :tau2/provider-dv-outage :store (support/ledger-store :tau2/provider-dv-outage)})]
      (try
        (with-redefs [model-chat/chat (fn [_ _] (throw (ex-info "HTTP 503 unavailable" {})))]
          (spindel/with-world (:ctx room)
            (let [result @(evaluation/evaluate room team :dv env (:evaluator caps)
                                               (support/granted room team :dv env
                                                                {:world-setup (:world-setup caps)
                                                                 :protocol (:protocol caps)}))
                  attempt (first (attempts/attempts room {:limit 10}))]
              (is (not (experiment/verdict? attempt))
                  (pr-str (select-keys (:attempt/receipt attempt)
                                       [:attempt/status :attempt/reward])))
              (is (empty? (run/active-runs (:id room))))
              (is (some? result)))))
        (finally (d/close-room! room))))))

(deftest dvergr-repl-setup-failure-is-a-fault
  ;; The first turn installs the REPL's `tau2` namespace; that failing is the
  ;; harness's, not the model's: the episode faults (re-run), and the model is
  ;; never called.
  (if-not checkout?
    (support/skip! "dvergr-repl-setup-failure-is-a-fault: no ../tau2-bench checkout")
    (let [dom (without-nl (t2/load-domain "retail"))
          caps (provider/capabilities dom {:user-fn (constantly {:content "I need help with an exchange."})})
          env (provider/environment-def dom "0" caps {:timeout-ms 120000})
          team (tx/candidate-roster [{:id :dv :harness :dvergr :action-space :repl :model test-model/scripted-model}] dom)
          room (d/make-room {:ctx (rctx/world) :id :tau2/provider-dv-repl-setup :store (support/ledger-store :tau2/provider-dv-repl-setup)})
          calls (atom 0)]
      (try
        (with-redefs [episode/install-tau2-fns! (fn [& _] (throw (ex-info "SCI namespace install failed" {})))
                      model-chat/chat (fn [_ _] (swap! calls inc) {:content "Done. ###STOP###" :usage usage})]
          (spindel/with-world (:ctx room)
            (let [result @(evaluation/evaluate room team :dv env (:evaluator caps)
                                               (support/granted room team :dv env
                                                                {:world-setup (:world-setup caps)
                                                                 :protocol (:protocol caps)}))
                  attempt (first (attempts/attempts room {:limit 10}))]
              (is (not (experiment/verdict? attempt))
                  (pr-str (select-keys (:attempt/receipt attempt)
                                       [:attempt/status :attempt/reward])))
              (is (zero? @calls) "the model is never called")
              (is (empty? (run/active-runs (:id room))))
              (is (some? result)))))
        (finally (d/close-room! room))))))

(deftest repl-guidance-is-part-of-the-candidate
  ;; Specs that differ only in :repl-guidance are distinct AgentDefs (and,
  ;; with a domain, carry distinct system-prompt hashes).
  (let [spec {:harness :dvergr :action-space :repl :model test-model/scripted-model}
        meta-of (fn [team id] (:agent/metadata (roster/agent team id)))
        team (tx/candidate-roster [(assoc spec :id :a :repl-guidance :compute)
                                   (assoc spec :id :b :repl-guidance :inspect)
                                   (assoc spec :id :c)])]
    (is (= :compute (:conversation/repl-guidance (meta-of team :a))))
    (is (= :inspect (:conversation/repl-guidance (meta-of team :b))))
    (is (not (contains? (meta-of team :c) :conversation/repl-guidance)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown :repl-guidance"
                          (tx/candidate-roster [(assoc spec :id :x :repl-guidance :nope)])))
    (when checkout?
      (let [dom (t2/load-domain "retail")
            team (tx/candidate-roster [(assoc spec :id :a :repl-guidance :compute)
                                       (assoc spec :id :b :repl-guidance :inspect)]
                                      dom)]
        (is (not= (:conversation/system-prompt-sha256 (meta-of team :a))
                  (:conversation/system-prompt-sha256 (meta-of team :b))))))))

;; ---------------------------------------------------------------------------
;; The candidate's own step bound

(defn- limited-attempt
  "The certified Attempt of a retail task 0 episode of candidate `spec`
   (`tx/candidate-roster`) in an environment of `env-opts`
   (`provider/environment-def`), the customer asking once, the reference
   candidate's turns from `agent-generate`, the Dvergr candidate's from
   `chat` (`model.chat/chat`); `user-fn` plays the customer instead."
  [spec env-opts {:keys [agent-generate chat user-fn]}]
  (let [dom (without-nl (t2/load-domain "retail"))
        caps (provider/capabilities dom (cond-> {:user-fn (or user-fn (constantly {:content "I need help with an exchange."}))}
                                          agent-generate (assoc :agent-generate (constantly agent-generate))))
        env (provider/environment-def dom "0" caps (merge {:timeout-ms 120000} env-opts))
        team (tx/candidate-roster [(assoc spec :id :limited :model test-model/scripted-model)] dom)
        room-id (keyword "tau2" (str "limited-" (random-uuid)))
        room (d/make-room {:ctx (rctx/world) :id room-id :store (support/ledger-store room-id)})]
    (try
      (with-redefs [model-chat/chat (or chat model-chat/chat)]
        (spindel/with-world (:ctx room)
          @(evaluation/evaluate room team :limited env (:evaluator caps)
                                (support/granted room team :limited env
                                                 {:world-setup (:world-setup caps) :protocol (:protocol caps)}))
          (is (empty? (run/active-runs (:id room))))
          (first (attempts/attempts room {:limit 10}))))
      (finally (d/close-room! room)))))

(deftest a-candidate-stops-at-its-step-bound-in-either-harness
  (if-not checkout?
    (support/skip! "a-candidate-stops-at-its-step-bound-in-either-harness: no ../tau2-bench checkout")
    (let [{tool "name" args "arguments"}
          (first (get-in (t2/load-domain "retail") [:tasks "0" "evaluation_criteria" "actions"]))
          calls (atom 0)
          ;; a tool call every model step, never a reply
          busy (fn [_] (swap! calls inc)
                 {:content "" :usage usage
                  :tool-calls [{:id (str (random-uuid)) :name tool :arguments args}]})
          busy-chat (fn [_ _] (swap! calls inc)
                      {:content "" :usage usage
                       :tool-calls [{:id (str (random-uuid)) :name tool :input args}]})]
      (doseq [[harness opts] [[:reference {:agent-generate busy}] [:dvergr {:chat busy-chat}]]]
        (testing (str harness ": its bound, the environment's override applied")
          (reset! calls 0)
          (let [a (limited-attempt {:harness harness :max-model-steps 50} {:max-model-steps 2} opts)
                r (:attempt/receipt a)
                m (:attempt/metrics r)]
            (is (= :failed (:attempt/status r)) (pr-str (:failure m)))
            (is (= :model-steps (:stopped-by m)))
            (is (= {:kind :model :cause "model-step bound reached" :limit :max-model-steps} (:failure m)))
            (is (= :max-model-steps (get-in a [:attempt/evidence :result :termination])))
            (is (= 2 @calls) "two model steps: the third is not made")
            (is (experiment/verdict? a) "a verdict, by default")))
        (testing (str harness ": under :on-limit :fault, a fault")
          (let [a (limited-attempt {:harness harness :max-model-steps 2} {:on-limit :fault} opts)]
            (is (= :model-steps (get-in a [:attempt/receipt :attempt/metrics :stopped-by])))
            (is (not (experiment/verdict? a))))))
      (testing "tau2's own :max-steps ends the episode, not the candidate"
        (let [a (limited-attempt {:harness :reference :max-model-steps 50} {:max-steps 4} {:agent-generate busy})
              r (:attempt/receipt a)]
          (is (= :completed (:attempt/status r)))
          (is (= :max-steps (get-in a [:attempt/evidence :result :termination])))
          (is (not (contains? (:attempt/metrics r) :stopped-by))))))))

;; Review 3, finding 14: a model call of the conversation that the Run's
;; wallet does not cover is refused before it starts
;; (`dispatch/insufficient-funds?`). The candidate's calls and the customer's
;; are both the Run's, so either refusal is the Run's budget stop: a verdict
;; that names the limit, as an LLM program's is. It was: the episode ended as
;; an infrastructure fault and its cell ran again.
(deftest a-model-call-the-wallet-does-not-cover-is-a-budget-stop-for-both-participants
  (if-not checkout?
    (support/skip! "a-model-call-the-wallet-does-not-cover-is-a-budget-stop-for-both-participants: no ../tau2-bench checkout")
    (let [refused (fn [& _]
                    (throw (ex-info "The Run's wallet does not cover the dispatch's bound"
                                    {:type :dvergr.resource.dispatch/insufficient-funds :bound 4197M})))
          {tool "name" args "arguments"}
          (first (get-in (t2/load-domain "retail") [:tasks "0" "evaluation_criteria" "actions"]))
          answering (fn [_] {:content "How can I help?" :usage usage})
          budget-stop (fn [a]
                        (let [r (:attempt/receipt a)
                              m (:attempt/metrics r)]
                          (is (= :failed (:attempt/status r)) (pr-str (:failure m)))
                          (is (= :budget (:stopped-by m)))
                          (is (= {:kind :model :cause "budget exhausted" :limit :budget-dollars} (:failure m)))
                          (is (experiment/verdict? a) "a verdict: the cell does not run again")))]
      (testing "the reference candidate's call is refused"
        (budget-stop (limited-attempt {:harness :reference} {} {:agent-generate refused})))
      (testing "the Dvergr candidate's call is refused"
        (budget-stop (limited-attempt {:harness :dvergr} {} {:chat refused})))
      (testing "the customer's call is refused"
        (budget-stop (limited-attempt {:harness :reference} {} {:agent-generate answering :user-fn refused})))
      (testing "the customer's call is refused while the Dvergr candidate is fine"
        (budget-stop (limited-attempt {:harness :dvergr} {}
                                      {:chat (fn [_ _] {:content "How can I help?" :usage usage})
                                       :user-fn (let [n (atom 0)]
                                                  (fn [request]
                                                    (if (= 1 (swap! n inc))
                                                      {:content "I need help with an exchange."}
                                                      (refused request))))})))
      (testing "any other failure of a participant's call stays a fault"
        (let [a (limited-attempt {:harness :reference} {}
                                 {:agent-generate (fn [_] (throw (ex-info "HTTP 503 unavailable" {})))})]
          (is (not (experiment/verdict? a)))
          (is (not= :budget (get-in a [:attempt/receipt :attempt/metrics :stopped-by]))))))))

(deftest the-experiment-refuses-a-retired-limit
  ;; the environment's limits are projected from the experiment's: the retired
  ;; :on-timeout was dropped there, and a timeout certified by the default
  ;; (no checkout needed: the refusal comes before any task is read)
  (let [e (try (tx/run! {:domain {:domain "retail"} :task-ids ["0"] :candidates []
                         :user-fn (constantly {:content "hi"})
                         :limits {:max-steps 200 :max-errors 10 :on-timeout :verdict}})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= :dvergr.agent.environment/retired-limit (:type (ex-data e))) (ex-message e))))

(deftest tau2-handler-throw-is-a-fault-not-a-timeout
  ;; The customer's handler throws outside its generation: the episode ends at
  ;; once as a fault naming that cause, not at its timeout as `:timeout`.
  (if-not checkout?
    (support/skip! "tau2-handler-throw-is-a-fault-not-a-timeout: no ../tau2-bench checkout")
    (let [dom (without-nl (t2/load-domain "retail"))
          task (get-in dom [:tasks "0"])
          {:keys [agent-generate user-fn-for]} (gold-pair)
          caps (provider/capabilities dom {:user-fn (user-fn-for task)
                                           :agent-generate agent-generate})
          env (provider/environment-def dom "0" caps {:timeout-ms 120000})
          room (d/make-room {:ctx (rctx/world) :id :tau2/provider-handler-throw :store (support/ledger-store :tau2/provider-handler-throw)})
          started (System/nanoTime)]
      (try
        (with-redefs-fn {#'episode/bound-exceeded! (fn [& _] (throw (ex-info "handler bug" {:where :customer})))}
          #(spindel/with-world (:ctx room)
             (let [result @(evaluation/evaluate room (team) :gold env (:evaluator caps)
                                                (support/granted room (team) :gold env
                                                                 {:world-setup (:world-setup caps)
                                                                  :protocol (:protocol caps)}))
                   attempt (first (attempts/attempts room {:limit 10}))
                   evidence (:attempt/evidence attempt)]
               (is (< (/ (- (System/nanoTime) started) 1e9) 60) "not at the episode's timeout")
               (is (= :infrastructure-error (get-in evidence [:result :termination])) (pr-str (:result evidence)))
               (is (re-find #"customer-handler.*handler bug" (str (get-in evidence [:failure :message])))
                   "the fault names its source and cause")
               (is (not (experiment/verdict? attempt)))
               (is (some? result)))))
        (finally (d/close-room! room))))))

(deftest the-experiment-funds-its-model-judge
  (let [opts {:domain {:domain "retail"} :task-ids [] :candidates []
              :user-fn (constantly {:content "hi"})
              :judge {:model test-model/scripted-model :max-tokens 137}}]
    (with-redefs [runner/run! identity]
      (is (= {:model test-model/scripted-model :requests 1 :max-output-tokens 137}
             (:judge (tx/run! opts))))
      (is (nil? (:judge (tx/run! (assoc opts :judge-fn (constantly true)))))))))
