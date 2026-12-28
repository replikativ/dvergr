(ns dvergr.model.pricing-test
  "One price per provider usage record (design v4 §9): settlement prices an
   answer once, its consumers and reports take that price."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.spend :as spend]
            [dvergr.chat.accounting :as acct]
            [dvergr.chat.context :as chat-ctx]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.registry :as registry]
            [dvergr.runtime.ctx :as rctx]))

(def ^:private rates {:input 2.0 :output 10.0 :cache-read 0.5 :cache-write 2.5})

(defmacro ^:private with-rates [& body]
  `(with-redefs [registry/pricing-of (fn [m#] (when (= "m" m#) rates))]
     ~@body))

(deftest reasoning-tokens-are-a-breakdown-of-output
  (with-rates
    (let [usage {:input-tokens 100 :output-tokens 1000 :reasoning-output-tokens 600}
          priced (pricing/priced-usage "m" usage)]
      (is (= (+ 200 10000) (:microdollars priced)) "the 600 reasoning tokens are inside the 1000 output")
      (is (= 10200 (:microdollars (spend/of-usage "m" usage))) "reports price them the same")
      (is (= 1000 (get-in (pricing/normalize-usage {:output-tokens 1000 :reasoning-output-tokens 1500})
                          [:reasoning-output-tokens]))
          "reasoning above output is clamped for reporting"))))

(deftest cache-writes-are-one-thing-under-two-names
  (with-rates
    (testing "the same count under both names counts once"
      (is (= {:input 0 :cache-read 0 :cache-write 200 :cache-write-1h 0 :output 0}
             (pricing/components {:input-tokens 200 :cache-creation-tokens 200 :cache-write-tokens 200}))))
    (testing "two different counts: the larger"
      (is (= 300 (:cache-write (pricing/components {:input-tokens 300 :cache-creation-tokens 300
                                                    :cache-write-tokens 100})))))
    (testing "cached input is inside the input count, billed at its own rate"
      (is (= (+ (* 50 2) (* 30 0.5) (* 20 2.5))
             (double (:microdollars (pricing/priced-usage "m" {:input-tokens 100 :cache-read-tokens 30
                                                               :cache-write-tokens 20}))))))))

(deftest an-unpriced-model-has-no-price
  (with-rates
    (let [priced (pricing/priced-usage "unpriced" {:input-tokens 100 :output-tokens 10})]
      (is (false? (:priced? priced)))
      (is (nil? (:microdollars priced)))
      (is (= 100 (get-in priced [:components :input :tokens])) "the usage is still reported"))
    (is (false? (:priced? (spend/of-usage "unpriced" {:input-tokens 100}))))
    (testing "a rate missing from a model's pricing is not invented"
      (with-redefs [registry/pricing-of (constantly {:input 2.0})]
        (is (nil? (:microdollars (pricing/priced-usage "m" {:input-tokens 1 :output-tokens 1}))))))))

(deftest the-turn-records-the-carried-price-and-an-unpriced-one-as-nil
  (with-rates
    (let [ctx (chat-ctx/create-chat-context {:title "pricing" :with-sci? false
                                             :execution-context (rctx/world)})]
      (try
        (testing "a priced answer: each part at the price it carries"
          (let [priced (pricing/priced-usage "m" {:input-tokens 100 :cache-read-tokens 40 :output-tokens 10})]
            (let [commits (atom 0) conn (:db-conn ctx)]
              (dh/listen conn ::commits (fn [_] (swap! commits inc)))
              (chat-ctx/account-priced-usage! ctx "m" priced {})
              (dh/unlisten conn ::commits)
              (is (= 1 @commits) "one answer is one commit")
              (is (= (:microdollars priced) (acct/get-total-cost conn (:chat-id ctx))
                     (:chat/budget-used (dh/pull @conn [:chat/budget-used] [:chat/id (:chat-id ctx)])))))
            (let [{:keys [used by-type cost-by-type unpriced?]} (chat-ctx/get-budget ctx)]
              (is (= (:microdollars priced) used))
              (is (= {:input-tokens 60 :cache-read-tokens 40 :output-tokens 10} (select-keys by-type [:input-tokens :cache-read-tokens :output-tokens])))
              (is (= {:input-tokens 120 :cache-read-tokens 20 :output-tokens 100}
                     (select-keys cost-by-type [:input-tokens :cache-read-tokens :output-tokens])))
              (is (not unpriced?)))))
        (testing "an unpriced answer adds no invented price"
          (let [before (:used (chat-ctx/get-budget ctx))]
            (chat-ctx/account-priced-usage! ctx "unpriced" (pricing/priced-usage "unpriced" {:input-tokens 1000
                                                                                             :output-tokens 1000})
                                            {})
            (is (= before (:used (chat-ctx/get-budget ctx))))
            (is (true? (:unpriced? (chat-ctx/get-budget ctx))))))
        (testing "the budget breakdown shows dollars from costs, not token counts"
          (let [{:keys [total used cost-by-type by-type]} (chat-ctx/get-budget ctx)
                text (acct/format-detailed-budget (acct/budget-status total used) cost-by-type by-type)]
            (is (re-find #"output-tokens: \$0\.000100 \(1010\)" text) text)))
        (finally (chat-ctx/close-chat! ctx))))))
