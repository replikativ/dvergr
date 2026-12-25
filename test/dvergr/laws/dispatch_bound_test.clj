(ns dvergr.laws.dispatch-bound-test
  "Law of the money path (D3): a dispatch's reservation is tight and still a
   bound. `dvergr.resource.dispatch/dispatch-bound` prices a request's bytes
   as input tokens and its output limit at the rates the request can incur,
   and what the provider can then bill (`dvergr.model.pricing/priced-usage`
   of any usage the request allows) never exceeds it, for every priced model
   of the registry at its own output limit."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.registry :as registry]
            [dvergr.resource.dispatch :as dispatch]))

(defn- priced-models []
  (registry/ensure-models-loaded!)
  (filter (fn [m] (and (number? (get-in m [:pricing :input])) (number? (get-in m [:pricing :output]))
                       (some pos? (vals (registry/highest-pricing m)))))
          (vals @@#'registry/registry)))

(defn- worst-usages
  "The usages a request of at most `in` input tokens and `out` output tokens
   can report, each the dearest of its kind: all input uncached, all read
   from a cache, all written to one (for five minutes, for an hour)."
  [in out writes]
  (cond-> [{:input-tokens in :output-tokens out}
           {:input-tokens in :output-tokens out :cache-read-tokens in}]
    (contains? writes :cache-write)
    (conj {:input-tokens in :output-tokens out :cache-creation-tokens in})
    (contains? writes :cache-write-1h)
    (conj {:input-tokens in :output-tokens out :cache-creation-tokens in :cache-write-1h-tokens in})))

(def ^:private cached-body
  "A request that asks for cache writes of both lifetimes."
  {:system [{:type "text" :text "s" :cache_control {:type "ephemeral" :ttl "1h"}}]
   :messages [{:role "user" :content [{:type "text" :text "m" :cache_control {:type "ephemeral"}}]}]})

(deftest the-bound-covers-what-any-priced-model-can-bill
  (let [models (priced-models)]
    (is (< 20 (count models)) "the registry's priced models")
    (doseq [m models
            bytes [1000 40000 600000]
            [body writes] [[{:messages []} (dispatch/incurred-cache-writes (:provider m) {:messages []})]
                           [cached-body (dispatch/incurred-cache-writes (:provider m) cached-body)]]
            :let [out (or (:max-output m) 8192)
                  bound (dispatch/dispatch-bound m body bytes out)
                  in (+ bytes dispatch/dispatch-overhead-tokens)]]
      (is (some? bound) (:id m))
      (doseq [usage (worst-usages in out writes)
              :let [cost (:microdollars (pricing/priced-usage (:id m) usage))]]
        (is (<= cost bound) (pr-str (:id m) bytes usage))))))

(deftest the-bound-is-the-request-s-own-worst-case
  (let [opus (registry/get-model! "claude-opus-5-5")
        bound #(dispatch/dispatch-bound opus %1 40000 8192)]
    (testing "a 40 KB request to Opus with 8192 output tokens: its bytes at the input rate, its output limit at the output rate"
      ;; (40000 + 4096) x $4 + 8192 x $20 per million; it was $1.033216: every
      ;; request at the hour-long cache-write rate, and doubled
      (is (= 340224M (bound {:messages []}))))
    (testing "a request that asks for cache writes is bounded at their rate"
      (is (= (+ (* 44096 5M) (* 8192 20M))
             (bound {:messages [{:role "user" :content [{:type "text" :text "m" :cache_control {:type "ephemeral"}}]}]})))
      (is (= (+ (* 44096 8M) (* 8192 20M)) (bound cached-body))))
    (testing "a provider that writes caches on its own is bounded at the five-minute rate, the Claude Code CLI at the hour's it asks for"
      (is (= (+ (* 44096 5M) (* 8192 20M))
             (dispatch/dispatch-bound opus {:prompt "p"} 40000 8192 {:provider :codex-subscription})))
      (is (= (+ (* 44096 8M) (* 8192 20M))
             (dispatch/dispatch-bound opus {:prompt "p"} 40000 8192 {:provider :claude-code}))))
    (testing "a service tier the registry does not price doubles it"
      (is (= (* 2 340224M) (bound {:messages [] :service_tier "priority"})))
      (is (= 340224M (bound {:messages [] :service_tier "standard_only"}))))
    (testing "the long band counts only when the request can reach it"
      (let [haiku (registry/get-model! "claude-haiku-5-5")
            above (get-in haiku [:long-context :above])]
        ;; rounded up to a whole microdollar
        (is (= 8506M (dispatch/dispatch-bound haiku {:messages []} 40000 8192))
            "(40000 + 4096) x $0.10 + 8192 x $0.50 per million")
        (is (= (+ (* (+ above 4096) 0.5M) (* 8192 2.5M))
               (dispatch/dispatch-bound haiku {:messages []} above 8192)))))))

;; Review 2, finding 13: the long band is billed alone (`pricing/rates`), so
;; a cache rate it does not list is its own default (an hour's write at twice
;; its input rate), also where the base band lists that rate lower.
(deftest a-long-band-s-missing-cache-rate-is-bounded-at-its-own-default
  (with-redefs-fn {#'registry/registry (atom @@#'registry/registry)}
    (fn []
      (registry/register-model!
       {:id "law-bound-long" :provider :anthropic
        :pricing {:input 1.0 :output 2.0 :cache-read 0.1 :cache-write 1.25 :cache-write-1h 1.5}
        :long-context {:above 1000 :pricing {:input 3.0 :output 6.0}}})
      (let [m (registry/get-model! "law-bound-long")
            bytes 40000 out 1000
            in (+ bytes dispatch/dispatch-overhead-tokens)
            bound (dispatch/dispatch-bound m cached-body bytes out)]
        (is (== (+ (* in 6) (* out 6)) bound)
            "an hour's write in the long band: twice its input rate, $6, not the base band's $1.50")
        (doseq [usage (worst-usages in out #{:cache-write :cache-write-1h})
                :let [cost (:microdollars (pricing/priced-usage "law-bound-long" usage))]]
          (is (<= cost bound) (pr-str usage)))))))

(deftest image-tiles-and-thinking-within-the-output-limit
  (let [m (registry/get-model! "claude-opus-5-5")
        body {:messages [{:role "user" :content [{:type "image" :source {:type "base64" :data "AA=="}}
                                                 {"type" "input_image" "image_url" "data:image/png;base64,AA=="}]}]
              :thinking {:type "enabled" :budget_tokens 6000}}
        out 8192
        in (+ 1000 dispatch/dispatch-overhead-tokens (* 2 dispatch/image-tokens))
        cost (pricing/priced-usage (:id m) {:input-tokens in :output-tokens out :reasoning-tokens 6000})]
    (is (= (+ (* in 4M) (* out 20M)) (dispatch/dispatch-bound m body 1000 out)))
    (is (<= (:microdollars cost) (dispatch/dispatch-bound m body 1000 out)))))
