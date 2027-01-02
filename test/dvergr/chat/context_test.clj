(ns dvergr.chat.context-test
  "Integration tests for ChatContext budget tracking."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.chat.context :as ctx]
            [dvergr.chat.persist :as persist]
            [datahike.api :as dh]
            [dvergr.agent.room-context :as rc]
            [dvergr.discourse :as d]
            [dvergr.test-support :as ts]
            [dvergr.runtime.ctx :as runtime-ctx]
            [dvergr.sandbox :as sandbox]
            [org.replikativ.spindel.core :as spindel]))

(deftest ambient-selection-only-refines-into-descendants
  (let [parent (runtime-ctx/world)
        owner (runtime-ctx/fork-world! parent)
        sibling (runtime-ctx/fork-world! parent)
        descendant (runtime-ctx/fork-world! owner)]
    (try
      (is (identical? owner (runtime-ctx/selected-world owner)))
      (spindel/with-world parent
        (is (identical? owner (runtime-ctx/selected-world owner))))
      (spindel/with-world sibling
        (is (identical? owner (runtime-ctx/selected-world owner))))
      (spindel/with-world descendant
        (is (identical? descendant (runtime-ctx/selected-world owner))))
      (finally
        (spindel/release-world! descendant)
        (spindel/release-world! sibling)
        (spindel/release-world! owner)
        (spindel/release-world! parent)))))

(deftest sci-interpreter-is-selected-by-world
  (testing "one stable ChatContext ref resolves independent SCI heaps after fork"
    (let [parent (runtime-ctx/world)
          room (d/room (keyword (str (random-uuid))) parent)]
      (try
        (let [chat (rc/ensure-ctx! room :agent {})
              ref (:sci-component chat)
              parent-sci (ctx/sci-context-in chat parent)
              ;; the eval's meter (CPU and wall time) is not part of what it returned
              eval-in (fn [world interpreter source]
                        (dissoc (sandbox/eval-code interpreter source
                                                   :execution-context world)
                                :meter))]
          (is (some? ref))
          ;; Exercise the interpreter agents actually receive, not only the
          ;; bare Spindel macro context. Every injected capability must either
          ;; be world-relative or declare its ambient sharing policy.
          (sandbox/setup-agent-namespaces! parent-sci parent)
          (is (= {:value [:parent] :stdout "" :stderr "" :success true}
                 (eval-in
                  parent parent-sci
                  "(def observations (atom [:parent])) @observations")))
          (let [fork (d/fork-room room {:isolation :ctx})
                child (:ctx fork)]
            (try
              (let [child-sci (ctx/sci-context-in chat child)]
                (is (not (identical? parent-sci child-sci)))
                (is (= [:parent :child]
                       (:value (eval-in
                                child child-sci
                                "(swap! observations conj :child)"))))
                (is (= [:parent]
                       (:value (eval-in parent parent-sci "@observations"))))
                (is (= [:parent :child]
                       (:value (eval-in child child-sci "@observations"))))
                (let [result
                      (eval-in
                       child child-sci
                       "(ns child-only-test
                          (:require [clojure.test :refer [deftest is run-tests]]))
                        (deftest child-proof (is (= 3 (+ 1 2))))
                        (run-tests 'child-only-test)")]
                  (is (:success result))
                  (is (= {:test 1 :pass 1 :fail 0 :error 0}
                         (select-keys (:value result)
                                      [:test :pass :fail :error])))
                  (is (false?
                       (:value
                        (eval-in
                         parent parent-sci
                         "(boolean (find-ns 'child-only-test))"))))))
              (ctx/release-sci-in! chat child)
              (is (nil? (ctx/sci-context-in chat child)))
              (is (identical? parent-sci (ctx/sci-context-in chat parent))
                  "releasing a child interpreter preserves its parent")
              (finally
                (d/discard fork)))))
        (finally
          (d/close-room! room))))))

(defmacro ^:private with-chat [[chat opts] & body]
  `(ts/with-room-world [world#]
     (let [id# (random-uuid)]
       (try
         (let [~chat (ctx/create-chat-context
                      (assoc ~opts :chat-id id# :execution-context world#))]
           (try ~@body (finally (ctx/close-chat! ~chat))))
         (finally (dh/delete-database {:store {:backend :memory :id id#}}))))))

(deftest create-chat-context-test
  (testing "Create chat with dollar budget"
    (with-chat [chat {:title "Test"
                      :budget-dollars 1.0
                      :with-sci? false}]
      (is (some? chat))
      (is (= "Test" (:title chat)))
      (let [budget (ctx/get-budget chat)]
        (is (= 1000000 (:total budget)))
        (is (= 0 (:used budget)))))))

(deftest account-usage-test
  (testing "Basic token accounting"
    (with-chat [chat {:budget-dollars 0.01 :with-sci? false}]
      ;; Account for 1000 input tokens (Claude Sonnet: 3 microdollars per token)
      (ctx/account-usage! chat :input-tokens 1000
                          :model "claude-sonnet-4-5")
      (let [budget (ctx/get-budget chat)]
        (is (= 3000 (:used budget)))
        (is (= 1000 (get-in budget [:by-type :input-tokens]))))))

  (testing "Multiple accountings accumulate"
    (with-chat [chat {:budget-dollars 0.01 :with-sci? false}]
      (ctx/account-usage! chat :input-tokens 500
                          :model "claude-sonnet-4-5")
      (ctx/account-usage! chat :output-tokens 300
                          :model "claude-sonnet-4-5")
      (let [budget (ctx/get-budget chat)]
        ;; 500 * 3 + 300 * 15 = 1500 + 4500 = 6000
        (is (= 6000 (:used budget)))
        (is (= 500 (get-in budget [:by-type :input-tokens])))
        (is (= 300 (get-in budget [:by-type :output-tokens])))))))

(deftest threshold-crossing-test
  (testing "50% threshold crossing"
    (with-chat [chat {:budget-dollars 0.01 :with-sci? false}]
      ;; Cross 50% (need 5000 microdollars, 1667 tokens @ $3/MTok)
      (let [result (ctx/account-usage! chat :input-tokens 1667
                                       :model "claude-sonnet-4-5")]
        (is (:threshold-crossed? result))
        (is (= :info (:threshold-level result)))
        (is (= "Budget: 50% used" (:threshold-message result)))
        ;; Check crossed-thresholds set
        (is (contains? (:crossed-thresholds (ctx/get-budget chat)) 0.5)))))

  (testing "Multiple threshold crossings"
    (with-chat [chat {:budget-dollars 0.01 :with-sci? false}]
      ;; Cross 50%
      (ctx/account-usage! chat :input-tokens 1667
                          :model "claude-sonnet-4-5")
      ;; Cross 75%
      (let [result (ctx/account-usage! chat :input-tokens 833
                                       :model "claude-sonnet-4-5")]
        (is (:threshold-crossed? result))
        (is (= :notice (:threshold-level result))))
      ;; Check both thresholds recorded
      (let [crossed (:crossed-thresholds (ctx/get-budget chat))]
        (is (contains? crossed 0.5))
        (is (contains? crossed 0.75)))))

  (testing "Same threshold doesn't trigger twice"
    (with-chat [chat {:budget-dollars 0.01 :with-sci? false}]
      ;; Cross 50%
      (ctx/account-usage! chat :input-tokens 1667
                          :model "claude-sonnet-4-5")
      ;; Try to cross 50% again - should not trigger
      (let [result (ctx/account-usage! chat :input-tokens 50
                                       :model "claude-sonnet-4-5")]
        (is (not (:threshold-crossed? result)))))))

(deftest budget-checking-test
  (testing "Budget remaining calculation"
    (with-chat [chat {:budget-dollars 1.0 :with-sci? false}]
      (is (= 1000000 (ctx/budget-remaining chat)))
      (ctx/account-usage! chat :input-tokens 1000
                          :model "claude-sonnet-4-5")
      (is (= 997000 (ctx/budget-remaining chat)))))

  (testing "Budget exceeded detection"
    (with-chat [chat {:budget-dollars 0.001 :with-sci? false}]
      (is (not (ctx/budget-exceeded? chat)))
      ;; Use more than budget (1000 microdollars)
      (ctx/account-usage! chat :input-tokens 500
                          :model "claude-sonnet-4-5")  ; 1500 microdollars
      (is (ctx/budget-exceeded? chat)))))

(deftest add-message-test
  (testing "Message addition"
    (with-chat [chat {:budget-dollars 1.0 :with-sci? false}]
      (ctx/add-message! chat {:role :user :content "Hello"})
      (let [messages (ctx/get-messages chat)]
        (is (= 1 (count messages)))
        (is (= :user (:message/role (first messages))))
        (is (= "Hello" (:message/content (first messages)))))))

  (testing "Important messages marked"
    (with-chat [chat {:budget-dollars 1.0 :with-sci? false}]
      (ctx/add-message! chat {:role :system
                              :content "Important!"
                              :important? true})
      (let [msg (first (ctx/get-messages chat))]
        (is (:message/important? msg))))))

(deftest initial-exchange-retries-together-without-copying-earlier-messages
  (with-chat [chat {:with-sci? false}]
    (let [conn (:db-conn chat)
          earlier {:message/id (random-uuid) :message/role :assistant :message/content "previous"}
          write dh/transact
          writes (atom [])]
      (with-redefs [dh/transact (fn [c tx]
                                  (let [report (write c tx)]
                                    (when (and (identical? c conn) (:message/id (first tx))
                                               (= 1 (count (swap! writes conj tx))))
                                      (throw (ex-info "lost acknowledgement" {})))
                                    report))]
        (ctx/add-initial-messages! chat {:role :system :content "instructions"}
                                   [earlier] {:role :user :content "continue"}))
      (let [[system previous user :as visible] (ctx/get-messages chat)]
        (is (= 3 (count visible)))
        (is (= earlier previous))
        (is (= [[system user] [system user]] @writes))
        (is (= (mapv :message/id [system user])
               (mapv :message/id (ctx/load-messages conn (:chat-id chat)))))))))

(deftest initial-exchange-respects-the-message-durability-policy
  (with-chat [chat {:with-sci? false}]
    (let [write dh/transact
          start! #(ctx/add-initial-messages! % {:role :system :content "instructions"}
                                             [] {:role :user :content "task"})
          attempts (atom 0)]
      (with-redefs [persist/dead-letters (atom [])
                    dh/transact (fn [c tx]
                                  (if (identical? c (:db-conn chat))
                                    (do (swap! attempts inc)
                                        (throw (ex-info "writer unavailable" {})))
                                    (write c tx)))]
        (start! (assoc chat :durable? false))
        (is (zero? @attempts))
        (is (= [:system :user] (mapv :message/role (ctx/get-messages chat))))
        (ctx/replace-messages! chat [])
        (start! chat)
        (is (= 2 @attempts))
        (is (= [(ctx/get-messages chat)] (mapv :tx-data @persist/dead-letters)))))))

(deftest status-management-test
  (testing "Initial status is active"
    (with-chat [chat {:budget-dollars 1.0 :with-sci? false}]
      (is (= :active (ctx/get-status chat)))))

  (testing "Status can be changed"
    (with-chat [chat {:budget-dollars 1.0 :with-sci? false}]
      (ctx/set-status! chat :paused)
      (is (= :paused (ctx/get-status chat)))
      (ctx/set-status! chat :completed)
      (is (= :completed (ctx/get-status chat))))))

(deftest add-system-note-test
  (testing "add-system-note! is the single seam for out-of-band notes: an
            :system message, optionally protected from pruning"
    (with-chat [chat {:budget-dollars 1.0 :with-sci? false}]
      (ctx/add-system-note! chat "plain")
      (ctx/add-system-note! chat "urgent" :important? true)
      (let [[m1 m2] (ctx/get-messages chat)]
        (is (= :system (:message/role m1)))
        (is (= "plain" (:message/content m1)))
        (is (not (:message/important? m1)))
        (is (= :system (:message/role m2)))
        (is (= "urgent" (:message/content m2)))
        (is (true? (:message/important? m2)))))))
