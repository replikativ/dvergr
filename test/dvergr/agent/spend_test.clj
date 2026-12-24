(ns dvergr.agent.spend-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.agent.spend :as spend]
            [dvergr.chat.accounting :as acct]))

(def ^:private priced-model
  ;; a registry model with a price
  (let [id "claude-sonnet-4-5"]
    (assert (acct/get-model-pricing id) "the test model has a registry price")
    id))

(deftest partially-reported-run-usage-stays-unknown-in-the-scorecard-projection
  (let [result (spend/of-budget "claude-code-haiku"
                                {:used 0 :by-type {:input-tokens 10 :output-tokens 2}
                                 :unreported-types #{:input-tokens}})
        measured (spend/measurements [result])]
    (is (nil? (get-in result [:tokens :input])))
    (is (= 2 (get-in result [:tokens :output])))
    (is (false? (:usage-reported? measured)))
    (is (nil? (:notional-microdollars measured)))))

(deftest presentation-measurements-never-divide-partial-cost-or-usage-totals
  (let [known {:microdollars 0 :notional-microdollars 25 :priced? true :tokens {:input 10 :output 0 :cache-read 2}}
        unknown {:microdollars 0 :priced? false :tokens {}}
        measured (spend/measurements [known unknown])]
    (is (nil? (:microdollars measured)))
    (is (nil? (:notional-microdollars measured)))
    (is (false? (:priced? measured)))
    (is (= 1 (:unpriced-attempts measured)))
    (is (false? (:usage-reported? measured)))
    (is (= 1 (:unreported-attempts measured)))
    (is (= {} (:tokens measured)))
    (is (= {:input 10 :output 0 :cache-read 2} (:tokens (spend/measurements [known]))))
    (is (= 0 (:microdollars (spend/measurements [known]))))
    (is (= 25 (:notional-microdollars (spend/measurements [known]))))
    (testing "unknown price does not erase actually reported tokens"
      (let [m (spend/measurements [(assoc unknown :tokens {:input 9 :output 1})])]
        (is (nil? (:microdollars m)))
        (is (true? (:usage-reported? m)))
        (is (= {:input 9 :output 1} (:tokens m)))))
    (testing "dimensions and billed/list-price completeness are independent"
      (let [m (spend/measurements [{:notional-microdollars 17 :tokens {:input 8}}])]
        (is (nil? (:microdollars m)))
        (is (= 17 (:notional-microdollars m)))
        (is (= {:input 8} (:tokens m)))))
    (is (nil? (:microdollars (spend/measurements [nil]))))
    (is (nil? (:microdollars (spend/measurements [{}]))))))

(deftest a-provider-usage-record-is-priced-with-the-registry
  (let [usage {:input-tokens 1000 :output-tokens 100 :cache-read-tokens 10}
        s (spend/of-usage priced-model usage)]
    (is (= {:input 1000 :output 100 :cache-read 10} (:tokens s)))
    (is (true? (:priced? s)))
    (is (= (+ (acct/calculate-cost :input-tokens 990 {:model priced-model})
              (acct/calculate-cost :output-tokens 100 {:model priced-model})
              (acct/calculate-cost :cache-read-tokens 10 {:model priced-model}))
           (:microdollars s))
        "the 10 cached of the 1000 input tokens at the cache rate, once")
    (is (= (:microdollars s) (get-in s [:by-model priced-model :microdollars])))))

(deftest cached-input-is-billed-at-the-cache-rate
  ;; a BIRD attempt of Luna: 12012 input tokens, 7424 of them cached; billed
  ;; at the full input rate it cost 2949 μ$ at list price
  (let [{:keys [input cache-read output]} (acct/get-model-pricing "gpt-5.6-luna")
        usage {:input-tokens 12012 :cache-read-tokens 7424 :output-tokens 456}
        s (spend/of-usage "codex-subscription-luna" usage)]
    (is (< cache-read input) "the registry discounts cached input")
    (is (= (Math/round (+ (* 4588 input) (* 7424 cache-read) (* 456 output)))
           (:notional-microdollars s)))
    (is (= {:input 12012 :cache-read 7424 :output 456} (:tokens s)) "input counts every input token"))
  (testing "a chat budget accounts the cached part apart; its spend is the same"
    (let [b (spend/of-budget "codex-subscription-luna"
                             {:used 0 :by-type {:input-tokens 4588 :cache-read-tokens 7424 :output-tokens 456}})]
      (is (= (:notional-microdollars (spend/of-usage "codex-subscription-luna"
                                                     {:input-tokens 12012 :cache-read-tokens 7424 :output-tokens 456}))
             (:notional-microdollars b)))
      (is (= {:input 12012 :cache-read 7424 :output 456} (:tokens b)))))
  (testing "writing the cache is billed at its own rate"
    (is (= (acct/calculate-cost :cache-creation-tokens 100 {:model priced-model})
           (:microdollars (spend/of-usage priced-model {:input-tokens 100 :cache-creation-tokens 100}))))))

(deftest an-unknown-model-is-counted-but-not-priced
  (let [s (spend/of-usage "no-such-model" {:input-tokens 5 :output-tokens 5})]
    (is (= {:input 5 :output 5} (:tokens s)))
    (is (= 0 (:microdollars s)))
    (is (false? (:priced? s)) "no invented price")))

(deftest a-chat-budget-is-taken-as-accounted
  (let [s (spend/of-budget priced-model {:used 4200 :by-type {:input-tokens 300 :output-tokens 40}})]
    (is (= 4200 (:microdollars s)))
    (is (= {:input 300 :output 40} (:tokens s)))
    (is (true? (:priced? s)))))

(deftest roles-fold-and-an-unpriced-role-marks-the-total
  (let [s (spend/of-roles {:agent priced-model}
                          {:agent {:used 1000 :by-type {:input-tokens 100}}
                           :customer {:input-tokens 50 :output-tokens 5}})]
    (is (= 1000 (:microdollars s)) "the customer's model is unknown: counted, not priced")
    (is (= {:input 150 :output 5} (:tokens s)))
    (is (false? (:priced? s)))
    (is (= #{priced-model} (set (keys (:by-model s)))))))

(deftest totals-fold-and-nil-is-nothing
  (let [a (spend/of-budget priced-model {:used 10 :by-type {:input-tokens 1}})
        b (spend/of-budget priced-model {:used 20 :by-type {:input-tokens 2}})
        t (spend/total [a nil b])]
    (is (= 30 (:microdollars t)))
    (is (= {:input 3} (:tokens t)))
    (is (= 30 (get-in t [:by-model priced-model :microdollars])))
    (is (= spend/zero (spend/total [])))))

(deftest a-subscription-call-is-free-and-worth-its-list-price
  (let [usage {:input-tokens 6511 :output-tokens 23298}
        ;; the CLI candidate is worth the API model it pins
        paid (spend/of-usage "claude-haiku-5-5" usage)
        sub (spend/of-usage "claude-code-haiku" usage)]
    (is (= 0 (:microdollars sub)) "the bill is what was paid")
    (is (true? (:priced? sub)))
    (is (pos? (:notional-microdollars sub)))
    (is (= (:microdollars paid) (:notional-microdollars sub) (spend/notional-microdollars sub))
        "worth what the API model would have cost")
    (is (= (:microdollars paid) (spend/notional-microdollars paid)) "a paid call is worth its cost")
    (is (not (contains? paid :notional-microdollars)))
    (testing "a budget already accounted, too"
      (let [b (spend/of-budget "codex-subscription-luna" {:used 0 :by-type usage})]
        (is (= 0 (:microdollars b)))
        (is (= (:microdollars (spend/of-usage "gpt-5.6-luna" usage)) (:notional-microdollars b)))))))

(deftest folding-keeps-old-spends-as-they-were
  (let [paid (spend/of-usage "claude-haiku-5-5" {:input-tokens 1000 :output-tokens 100})
        sub (spend/of-usage "claude-code-haiku" {:input-tokens 1000 :output-tokens 100})]
    (is (not (contains? (spend/total [paid paid]) :notional-microdollars))
        "spends recorded before notional costs fold exactly as before")
    (is (= (* 2 (:microdollars paid)) (:notional-microdollars (spend/total [paid sub])))
        "a mixed fold is worth the paid cost plus the subscription's list price")
    (is (= (:microdollars paid) (:microdollars (spend/total [paid sub]))))))

(deftest what-other-models-cost-is-part-of-the-spend
  (let [usage {:input-tokens 1000 :output-tokens 100 :other-models-microdollars 500}
        alone (dissoc usage :other-models-microdollars)
        cost #(:microdollars (spend/of-usage "claude-haiku-5-5" %))
        sub (spend/of-usage "claude-code-haiku" usage)]
    (is (= (+ 500 (cost alone)) (cost usage)))
    (is (= [0 (cost usage)] ((juxt :microdollars :notional-microdollars) sub)))
    (testing "also from a budget's natural units"
      (is (= (cost usage) (:notional-microdollars (spend/of-budget "claude-code-haiku" {:used 0 :by-type usage})))))))

(deftest a-price-band-goes-by-one-request
  ;; Haiku 5.5 costs five times as much above 100,000 input tokens
  (let [usage {:input-tokens 150000 :output-tokens 0}]
    (is (= 75000 (:microdollars (spend/of-usage "claude-haiku-5-5" usage))))
    (is (= 15000 (:microdollars (spend/of-usage "claude-haiku-5-5" (assoc usage :largest-request-tokens 60000))))
        "three requests of 50,000")
    (testing "a chat's steps are priced one by one, not by their sum"
      (is (= 15000 (:notional-microdollars
                    (spend/of-budget "claude-code-haiku"
                                     {:used 0 :by-type usage
                                      :by-model {"claude-code-haiku" {:used 0 :by-type usage :list-microdollars 15000}}})))))))
