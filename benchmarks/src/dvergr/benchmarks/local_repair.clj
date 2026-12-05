(ns dvergr.benchmarks.local-repair
  "Run the coding-fork experiment with an installed model on a local Ollama server."
  (:require [clojure.string :as str]
            [dvergr.benchmarks.coding-foerster :as coding]
            [jsonista.core :as json])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Duration]))

(defn proposer
  "A host-side proposer. Usage comes from the local inference server.
   The port selects a loopback server. It never pulls a model."
  [model port]
  (let [client (HttpClient/newHttpClient)
        uri (URI/create (str "http://127.0.0.1:" (int port) "/api/chat"))]
    (fn [{:keys [strategy stage task observation]}]
      (let [prompt (str task "\nCurrent source and observed example: " (pr-str observation)
                        "\nCurrent stage: " (name (or stage :exact)) ". Approach: " (name strategy) "."
                        "\nReturn only the expression, without Markdown, a function definition or explanation.")
            payload {:model model :stream false
                     :messages [{:role "user" :content prompt}]
                     :options {:temperature 0.6 :num_predict 64 :num_ctx 2048 :num_thread 4}}
            request (-> (HttpRequest/newBuilder uri)
                        (.timeout (Duration/ofMinutes 5))
                        (.header "Content-Type" "application/json")
                        (.POST (HttpRequest$BodyPublishers/ofString (json/write-value-as-string payload)))
                        (.build))
            response (.send client request (HttpResponse$BodyHandlers/ofString))]
        (when-not (= 200 (.statusCode response))
          (throw (ex-info "Local model request failed"
                          {:model model :status (.statusCode response) :body (.body response)})))
        (let [result (json/read-value (.body response) json/keyword-keys-object-mapper)]
          (when-not (and (:done result) (string? (get-in result [:message :content]))
                         (nat-int? (:prompt_eval_count result)) (nat-int? (:eval_count result)))
            (throw (ex-info "Local model response missing completion or usage" {:model model})))
          {:source (str/trim (get-in result [:message :content]))
           :usage {:model-calls 1 :input-tokens (:prompt_eval_count result)
                   :output-tokens (:eval_count result) :cost-microusd 0}})))))

(defn -main [& [model port method]]
  (when-not (seq model)
    (throw (ex-info "Supply the installed Ollama model name and optionally its port" {})))
  (try
    (let [method (case (or method "enumerate")
                   "enumerate" :enumerate
                   "smc" :smc
                   "independent" :independent
                   (throw (ex-info "Choose enumerate, independent, or smc" {:method method})))
          generate (proposer model (if port (Integer/parseInt port) 11434))]
      (prn (assoc (coding/run! generate method) :model model
                  :generation {:temperature 0.6 :max-output-tokens 64 :context-tokens 2048 :threads 4})))
    (finally (shutdown-agents))))
