(ns dvergr.tools.llm-call
  "Cheap one-shot LLM call tool for summarization and extraction.

   Exposes a single `llm_call` tool that makes a cheap synchronous LLM call
   without spawning a new agent turn. Useful for:
   - Condensing long web pages / transcripts before they enter context
   - Quick extraction / classification from search results
   - Summarizing content in the middle of an agent sweep

   Also exports `cheap-llm-call` for use from SCI (the 'llm namespace).

   Budget: tokens are accounted to the calling agent's chat-ctx when
   :chat-ctx is present in the tool execution context."
  (:require [dvergr.model.chat :as model-chat]
            [dvergr.model.registry :as registry]
            [dvergr.chat.context :as chat-ctx]
            [dvergr.tools :as tools]
            [dvergr.model.pricing :as pricing]))

(def ^:private default-model
  "Default cheap model for llm_call. Override with LLM_CALL_MODEL env var."
  (or (System/getenv "LLM_CALL_MODEL")
      "accounts/fireworks/models/minimax-m3"))

(defn cheap-llm-call
  "Make a cheap one-shot LLM call synchronously.
   Returns {:text :usage :model} on success (with `:usage-settled` when its
   settlement already paid it on the ledger), {:error} on failure.

   opts:
   - :model      — model ID override (default: minimax-m3)
   - :max-tokens — max output tokens (default: 500)
   - :system     — optional system prompt string"
  [prompt content opts]
  (try
    (let [model      (registry/resolve-alias (or (:model opts) default-model))
          max-tokens (or (:max-tokens opts) 500)
          system     (:system opts)
          full-prompt (if (seq content)
                        (str prompt "\n\n" content)
                        prompt)
          result     (model-chat/chat [{:role "user" :content full-prompt}]
                                      (cond-> {:model model :max-tokens max-tokens
                                               :model-config-key (if (:model opts) :model "LLM_CALL_MODEL")}
                                        system (assoc :system system)))]
      (cond-> {:text  (or (:content result) "")
               :usage (:usage result)
               :model (or (:model result) model)}
        (:priced result) (assoc :priced (:priced result))
        (:usage-settled result) (assoc :usage-settled true)))
    (catch Exception e
      {:error (.getMessage e)})))

(defn- account-llm-call! [chat-ctx result]
  (when (and chat-ctx (:usage result) (not (:error result)))
    (let [{:keys [input-tokens output-tokens input output] :as usage} (:usage result)
          usage (cond-> usage
                  (and (nil? input-tokens) input) (assoc :input-tokens input)
                  (and (nil? output-tokens) output) (assoc :output-tokens output))
          model (:model result)
          ;; its one price: carried from its settlement, else priced once
          ;; here (cached input apart, the band of the whole request)
          priced (or (:priced result)
                     (pricing/priced-usage model usage))]
      (chat-ctx/account-priced-usage! chat-ctx model priced
                                      {:usage usage
                                       :settled? (boolean (:usage-settled result))
                                       :prompt-tokens (:input-tokens usage)}))))

(defn account-response!
  "Charge a model response (its :usage, as model.chat returns it) to
   `chat-ctx`: the accounting every sandbox model call shares. A response its
   settlement paid (`:usage-settled`) is recorded, not charged again."
  [chat-ctx response]
  (account-llm-call! chat-ctx (select-keys response [:usage :model :usage-settled :priced])))

(tools/register!
 {:name        "llm_call"
  :effect      (fn [{:keys [model]}] {:effect :model/call :resource {:model (str (or model "cheap"))}})
  :description "Make a cheap one-shot LLM call for summarization, extraction, or classification. Does NOT start a new agent turn — just returns text. Use to condense long content (transcripts, web pages, search results) before it enters your context window. Deducts from the calling agent's budget."
  :parameters  {:type       "object"
                :properties {:prompt     {:type        "string"
                                          :description "Instruction for the LLM (e.g. 'Summarize the key points relevant to Replikativ', 'Extract technical claims', 'Score relevance 1-5 and explain')"}
                             :content    {:type        "string"
                                          :description "Content to process. Appended after the prompt."}
                             :max_tokens {:type        "integer"
                                          :description "Max output tokens (default 500, max 2000)"}
                             :model      {:type        "string"
                                          :description "Model override. Leave blank for default cheap model."}}
                :required   ["prompt"]}
  :execute     (fn [{:keys [prompt content max_tokens model]} {:keys [chat-ctx] :as _ctx}]
                 (when (and chat-ctx (chat-ctx/budget-exceeded? chat-ctx))
                   (throw (ex-info "Budget exceeded — llm_call refused"
                                   {:type :budget-exceeded})))
                 (let [result (cheap-llm-call
                               prompt content
                               {:model      model
                                :max-tokens (min (or max_tokens 500) 2000)})]
                   (account-llm-call! chat-ctx result)
                   (if (:error result)
                     {:type :error :error (:error result)}
                     {:type :success :content (:text result)})))})
