(ns dvergr.test-model
  "A model for tests whose answers are scripted by redefining
   `dvergr.model.chat/chat`. It needs no CLI, API key or subscription, so a
   test that uses it runs the same on every machine.

   A `claude-code-*` model does not: the agent formats its messages through
   the model's registered provider (`dvergr.chat.agent/messages->api-format`),
   the provider registry holds `:claude-code` only where the `claude` CLI is
   installed, and the experiment runner refuses to start when a candidate's
   model is on `:claude-code` and the CLI is not runnable."
  (:require [dvergr.model.api.claude-code :as claude-code]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]))

(def scripted-model
  "The model id. Registered by `with-scripted-model` on a provider key of its
   own."
  "test-scripted-model")

(def ^:private provider-key :test-scripted)

(defn with-scripted-model
  "Fixture: call `f` with `scripted-model` registered, in model and provider
   registries isolated from the host's. Its provider is a Claude Code
   provider instance used only to format messages (its CLI is never called:
   the test redefines `dvergr.model.chat/chat`)."
  [f]
  (with-redefs-fn {#'registry/registry (atom @registry/registry)
                   #'providers/providers (atom @providers/providers)}
    (fn []
      ;; priced at zero: a candidate that names it runs on a grant as any
      ;; model candidate does, and a grant needs a model whose call can be
      ;; bounded (`dvergr.agent.experiment.funding/unboundable`); its
      ;; scripted answers cost nothing
      (registry/register-model! {:id scripted-model :provider provider-key
                                 :pricing {:input 0.0 :output 0.0}})
      (providers/register! provider-key (claude-code/create {}))
      (f))))
