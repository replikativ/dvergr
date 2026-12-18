(ns dvergr.benchmarks.live-test
  "`live/model-generate`, the model call of a protocol's driver or reference
   candidate, charges a call once: an answer its dispatch already settled
   (`:usage-settled`, a money-governed Run) is recorded, not charged again."
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [dvergr.benchmarks.live :as live]
            [dvergr.model.api.openai :as openai]
            [dvergr.model.gateway :as gateway]
            [dvergr.model.money-governed-test :as governed]
            [dvergr.model.pricing :as pricing]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.resource :as resource])
  (:import [java.io ByteArrayInputStream]))

(use-fixtures :each
  (fn [f]
    (with-redefs-fn {#'registry/registry (atom registry/default-models)
                     #'registry/aliases (atom @registry/aliases)
                     #'registry/defaults (atom @registry/defaults)
                     #'registry/models-loaded? (atom false)}
      #(do (registry/load-models-resource!)
           (reset! @#'registry/models-loaded? true)
           (f)))))

(def ^:private with-run @#'governed/with-run)

(def ^:private openai-sse
  (str "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}\n\n"
       "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
       "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10}}\n\n"
       "data: [DONE]\n\n"))

(deftest a-settled-answer-is-charged-once-by-model-generate
  (with-run {resource/microdollars 10000000M} {:money-governed? true}
    (fn [room run-id]
      (let [model "gpt-5.6-luna"
            cost (bigdec (:microdollars (pricing/priced-usage model {:input-tokens 100 :output-tokens 10})))]
        (binding [gateway/*request-fn*
                  (fn [_] {:status 200 :body (ByteArrayInputStream. (.getBytes ^String openai-sse "UTF-8"))})]
          (with-redefs-fn {#'providers/get-provider!
                           (constantly (openai/create {:api-key "test" :base-url "https://model.test"}))
                           #'providers/ensure-initialized! (constantly nil)}
            #(let [generate (live/model-generate {:model model :max-tokens 100})]
               (is (= "hi" (:content (generate {:system "s" :messages [{:role :user :content "hello"}]}))))
               (is (= (- 10000000M cost) (resource/wallet-microdollars room run-id))
                   "paid once, by the dispatch's settlement")
               (is (= 1 (count @(:calls resource/*spend-wallet*))) "and recorded once"))))))))
