(ns dvergr.tools.llm-call
  "Cheap one-shot LLM call tool for summarization and extraction.

   Exposes a single `llm_call` tool that makes a cheap synchronous LLM call
   without spawning a new agent turn. Useful for:
   - Condensing long web pages / transcripts before they enter context
   - Quick extraction / classification from search results
   - Summarizing content in the middle of an agent sweep

   Also exports `cheap-llm-call` for use from SCI (the 'llm namespace).

   Budget: tokens are accounted to the calling agent's chat-ctx when
   :chat-ctx is present in the tool execution context. Under a Run's grant
   the call reserves its bound from the Run's wallet as every model call
   does; one the wallet does not cover is refused before it starts, and the
   tool's result carries `:budget-refused? true`: the Run's budget is spent,
   and the turn that called the tool ends on it."
  (:require [dvergr.model.chat :as model-chat]
            [dvergr.model.registry :as registry]
            [dvergr.chat.context :as chat-ctx]
            [dvergr.tools :as tools]
            [dvergr.model.provider :as provider]
            [dvergr.resource.dispatch :as dispatch]))

(def ^:private default-model
  "Default cheap model for llm_call. Override with LLM_CALL_MODEL env var."
  (or (System/getenv "LLM_CALL_MODEL")
      "accounts/fireworks/models/minimax-m3"))

(defn cheap-llm-call
  "Make a cheap one-shot LLM call synchronously.
   Returns {:text :usage :model} on success (with `:usage-settled` when its
   settlement already paid it on the ledger), {:error} on failure (with
   `:budget-refused? true` when the call was refused before it started
   because the Run's wallet did not cover it,
   `dvergr.resource.dispatch/insufficient-funds?`).

   opts:
   - :model      — model ID override (default: minimax-m3)
   - :max-tokens — max output tokens (default: 500)
   - :system     — optional system prompt string
   - :cancel?    — optional 0-arity predicate: the call is not dispatched,
                   and its stream is closed, once it holds (a Run's
                   cancellation check, R8)
   - :room-id    — optional id of the room the calling Run works in, named
                   to the provider as an LLM Run's model calls name it
   - :execution-mode, :expected-provider-policy — optional, a Claude Code
                   call's explicit text mode and the policy it is held to
                   (`dvergr.model.api.claude-code/execution-policy`)"
  [prompt content opts]
  (let [uncertain? (volatile! false)]
    (try
      (let [model      (registry/resolve-alias (or (:model opts) default-model))
            max-tokens (or (:max-tokens opts) 500)
            system     (:system opts)
            full-prompt (if (seq content)
                          (str prompt "\n\n" content)
                          prompt)
            result     (model-chat/tracked-chat [{:role "user" :content full-prompt}]
                                                (cond-> {:model model :max-tokens max-tokens
                                                         :model-config-key (if (:model opts) :model "LLM_CALL_MODEL")}
                                                  system (assoc :system system)
                                                  (:cancel? opts) (assoc :cancel? (:cancel? opts))
                                                  (:room-id opts) (assoc :room-id (:room-id opts))
                                                  (:execution-mode opts) (assoc :execution-mode (:execution-mode opts))
                                                  (:expected-provider-policy opts)
                                                  (assoc :expected-provider-policy (:expected-provider-policy opts)))
                                                #(vreset! uncertain? true))]
        (cond-> {:text  (or (:content result) "")
                 :usage (:usage result)
                 :model (or (:model result) model)}
          (provider/incomplete-usage? result) (assoc :usage-incomplete? true)
          (:priced result) (assoc :priced (:priced result))
          (:usage-settled result) (assoc :usage-settled true)))
      (catch Exception e
        (cond-> {:error (.getMessage e)}
          @uncertain? (assoc :usage-incomplete? true)
          (dispatch/insufficient-funds? e) (assoc :budget-refused? true))))))

(defn account-response!
  "Record tool usage through the same accounting path as a chat exchange.
   Older tool adapters use :input and :output for the two counts."
  [chat-ctx {:keys [usage model error] :as response}]
  (when chat-ctx
    (cond
      (and usage (not error))
      (let [{:keys [input-tokens output-tokens input output]} usage
            usage (cond-> usage
                    (and (nil? input-tokens) input) (assoc :input-tokens input)
                    (and (nil? output-tokens) output) (assoc :output-tokens output))]
        (chat-ctx/account-answer! chat-ctx model (assoc response :usage usage)))

      (provider/incomplete-usage? response)
      (chat-ctx/mark-usage-incomplete! chat-ctx nil))))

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
                   (account-response! chat-ctx result)
                   (if (:error result)
                     ;; a call the Run's wallet did not cover was refused
                     ;; before it started: the tool result says so
                     ;; (`:budget-refused?`), and the turn that called the
                     ;; tool ends on its budget (`dvergr.chat.agent`), as it
                     ;; does when its own model call is refused
                     (cond-> {:type :error :error (:error result)}
                       (:budget-refused? result) (assoc :budget-refused? true))
                     {:type :success :content (:text result)})))})
