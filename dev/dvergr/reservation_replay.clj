(ns dvergr.reservation-replay
  "Offline sensitivity analysis of OpenCode HTTP recordings. No provider
   calls. Each request starts with the same hypothetical available balance."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.model.api.anthropic :as anthropic]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.provider :as provider]
            [dvergr.model.registry :as registry]
            [dvergr.resource.dispatch :as dispatch]
            [jsonista.core :as json]))

(defn- parse [s] (json/read-value s json/keyword-keys-object-mapper))

(defn- observed [events]
  (if-let [response (:response (last (filter #(= "response.completed" (:type %)) events)))]
    (let [u (:usage response)]
      {:usage {:input-tokens (:input_tokens u) :output-tokens (:output_tokens u)
               :cache-read-tokens (get-in u [:input_tokens_details :cached_tokens] 0)
               :cache-write-tokens (get-in u [:input_tokens_details :cache_write_tokens] 0)}
       :tool? (boolean (some #(= "function_call" (:type %)) (:output response)))
       :truncated? false})
    (let [adapter (anthropic/create {:credentials ::offline})
          state (reduce #(provider/accumulate-event adapter %1 (:type %2) %2 nil)
                        (provider/create-accumulator adapter nil) events)
          answer (provider/extract-response adapter state)]
      (when-not (:usage-final? answer) (throw (ex-info "No final usage" {})))
      {:usage (:usage answer) :tool? (boolean (seq (:tool-calls answer)))
       :truncated? (= :max_tokens (:stop-reason answer))})))

(defn- sample [{:keys [request response]}]
  (let [raw (:body request)
        body (parse raw)
        model (registry/resolve-alias (case (:model body)
                                        "claude-haiku-4-5-20251001" "claude-haiku-4-5"
                                        (:model body)))
        events (for [line (str/split-lines (:body response))
                     :when (str/starts-with? line "data: {")]
                 (parse (subs line 6)))
        {:keys [usage] :as record} (observed events)
        cap (or (:max_tokens body) (:max_output_tokens body))]
    (when-not (and (= 200 (:status response)) (pos-int? cap)
                   (every? provider/token-count? ((juxt :input-tokens :output-tokens) usage))
                   (<= (:output-tokens usage) cap) (nil? (:previous_response_id body)))
      (throw (ex-info "Unsupported recording" {:model model})))
    (assoc record :model model
           :request {:definition (registry/get-model model) :body body :cap cap
                     :bytes (alength (.getBytes ^String raw "UTF-8"))}
           :cost (:microdollars (pricing/priced-usage model usage)))))

(defn- hold [{:keys [definition body cap bytes]} limit]
  ;; Only the decimal digits of the enforced output limit change.
  (dispatch/dispatch-bound definition body (+ bytes (- (count (str limit)) (count (str cap)))) limit))

(defn- fit
  "Largest affordable enforced limit. Never raise the original cap or
   assume a cache hit. No response data is available to this policy."
  [{:keys [cap] :as request} budget floor]
  (loop [lo (min floor cap) hi cap best nil]
    (if (> lo hi)
      best
      (let [mid (quot (+ lo hi) 2)
            amount (hold request mid)]
        (if (and amount (<= amount budget))
          (recur (inc mid) hi mid)
          (recur lo (dec mid) best))))))

(defn- trial [{:keys [request usage truncated? tool? cost]} budget policy]
  (let [limit (case policy
                :recorded (:cap request)
                :fixed32 (min 32 (:cap request))
                :fixed128 (min 128 (:cap request))
                :fit128 (fit request budget 128))
        amount (when limit (hold request limit))]
    (if (and amount (<= amount budget))
      (let [short? (> (:output-tokens usage) limit)]
        (when-not (and (<= limit (:cap request))
                       (or short? (<= cost amount))
                       (or (not= policy :fit128) (= limit (:cap request))
                           (> (hold request (inc limit)) budget)))
          (throw (ex-info "Invalid replay bound" {:limit limit :budget budget})))
        {:held amount :output-cap-sum limit :admitted 1 :too-short (if short? 1 0)
         :complete-fit (if (or truncated? short?) 0 1)
         :tool-fit (if (and tool? (not short?) (not truncated?)) 1 0)})
      {:denied 1})))

(defn -main [& [root]]
  (let [dirs ["openai-responses" "openai-responses-async-tools"
              "openai-responses-cache" "anthropic-messages-cache"]
        files (for [dir dirs
                    :let [folder (io/file (or root "../opencode/packages/ai/test/fixtures/recordings") dir)]
                    file (or (seq (.listFiles folder)) (throw (ex-info "Missing recordings" {:dir dir})))
                    :when (str/ends-with? (.getName file) ".json")] file)
        rows (mapv sample (mapcat #(:interactions (parse (slurp %))) files))
        priced (filterv :cost rows)]
    (prn {:files (count files) :calls (count rows) :priced (count priced)
          :unpriced (frequencies (map :model (remove :cost rows)))
          :truncated (count (filter :truncated? priced)) :tools (count (filter :tool? priced))
          :catalog-cost (reduce + (map :cost priced))})
    (doseq [{:keys [model usage cost request]} rows
            :when (some pos? (vals (select-keys (pricing/components usage)
                                                [:cache-read :cache-write :cache-write-1h])))]
      (prn {:model model :usage usage :cost cost
            :no-read-cost (:microdollars (pricing/priced-usage model (dissoc usage :cache-read-tokens)))
            :hold (hold request (:cap request))}))
    (doseq [budget [2500 50000 250000 1000000]
            policy [:recorded :fixed32 :fixed128 :fit128]]
      (prn (reduce #(merge-with + %1 (trial %2 budget policy))
                   {:budget budget :policy policy :denied 0 :too-short 0
                    :admitted 0 :complete-fit 0 :held 0M :output-cap-sum 0 :tool-fit 0} priced)))))
