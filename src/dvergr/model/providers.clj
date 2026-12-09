(ns dvergr.model.providers
  "Provider registry for managing LLM provider instances.

   Providers are registered at startup and looked up by keyword ID."
  (:require [dvergr.model.registry :as registry]
            [dvergr.model.api.anthropic :as anthropic]
            [dvergr.model.api.openai :as openai]
            [dvergr.model.api.claude-code :as claude-code]
            [dvergr.model.api.codex-subscription :as codex-subscription]
            [dvergr.model.fake :as fake]
            [taoensso.telemere :as tel]))

;; ============================================================================
;; Provider Registry
;; ============================================================================

(defonce ^{:doc "Atom holding registered provider instances."}
  providers (atom {}))

(defn register!
  "Register a provider instance.

   Args:
     provider-key - Keyword identifier (e.g. :anthropic)
     provider     - Provider instance implementing LLMProvider protocol"
  [provider-key provider]
  (swap! providers assoc provider-key provider)
  provider)

(defn unregister!
  "Remove a provider from the registry."
  [provider-key]
  (swap! providers dissoc provider-key))

(def ^:private built-in
  "Providers that need no credentials, so they are there whatever was
   registered, and that registration cannot replace: the deterministic fakes
   (`dvergr.model.fake`), which refuse to run unless enabled. Not candidates
   for `default-spec`."
  {:fake fake/provider})

(defn get-provider
  "Get a provider instance by key. Returns nil if not found."
  [provider-key]
  (or (get built-in provider-key) (get @providers provider-key)))

(defn get-provider!
  "Get a provider instance by key. Throws if not found."
  [provider-key]
  (or (get-provider provider-key)
      (throw (ex-info "Provider not registered"
                      {:provider provider-key
                       :available (keys @providers)}))))

(defn list-providers
  "List all registered provider keys."
  []
  (keys @providers))

(defn registered?
  "Check if a provider is registered (a built-in one always is)."
  [provider-key]
  (some? (get-provider provider-key)))

;; ============================================================================
;; Provider Resolution
;; ============================================================================

(defn provider-for-model
  "Get the provider instance for a model ID.
   Looks up the model's provider in the registry and returns the provider instance."
  [model-id]
  (let [model-def (registry/get-model model-id)
        provider-key (:provider model-def)]
    (get-provider provider-key)))

(defn provider-for-model!
  "Get the provider instance for a model ID. Throws if not found."
  [model-id]
  (or (provider-for-model model-id)
      (let [model-def (registry/get-model model-id)]
        (throw (ex-info "Provider for model not registered"
                        {:model-id model-id
                         :provider (:provider model-def)
                         :available (keys @providers)})))))

;; ============================================================================
;; Initialization
;; ============================================================================

(defn init-defaults!
  "Initialize default providers from environment variables.
   Only registers providers that have API keys available."
  ([]
   (init-defaults! #(System/getenv %)))
  ([env-lookup]
   ;; Anthropic
   (when-let [provider (anthropic/create-if-available {})]
     (register! :anthropic provider)
     (tel/log! {:id :providers/registered :data {:provider :anthropic}} "Registered provider"))

   ;; OpenAI
   (when-let [provider (openai/create-if-available {} env-lookup)]
     (register! :openai provider)
     (tel/log! {:id :providers/registered :data {:provider :openai}} "Registered provider"))

   ;; Fireworks
   (when-let [provider (openai/create-fireworks-if-available {} env-lookup)]
     (register! :fireworks provider)
     (tel/log! {:id :providers/registered :data {:provider :fireworks}} "Registered provider"))

   ;; Claude Code CLI
   (when-let [provider (claude-code/create-if-available {})]
     (register! :claude-code provider)
     (tel/log! {:id :providers/registered :data {:provider :claude-code}} "Registered provider"))

   ;; Native OpenAI Codex Responses transport via a file-backed ChatGPT login.
   (when-let [provider (codex-subscription/create-if-available {})]
     (register! :codex-subscription provider)
     (tel/log! {:id :providers/registered :data {:provider :codex-subscription}}
               "Registered provider"))

   ;; Compatibility path for keyring-only logins or upstream wire changes.
   (when-let [provider (codex-subscription/create-cli-if-available {})]
     (register! :codex-subscription-cli provider)
     (tel/log! {:id :providers/registered :data {:provider :codex-subscription-cli}}
               "Registered provider"))

   ;; Load extra models from resources/models.edn
   (try
     (when-let [n (registry/load-models-resource!)]
       (tel/log! {:id :providers/models-loaded :data {:count n}} "Loaded models"))
     (catch Exception e
       (tel/log! {:level :warn :id :providers/models-load-failed :data {:error (.getMessage e)}}
                 "Failed to load models.edn")))

   ;; Loud boot warning when NOTHING registered — the common fresh-machine failure
   ;; is a missing API key, which otherwise only surfaces later as every turn
   ;; failing with a confusing model/provider error.
   (when (empty? @providers)
     (tel/log! {:level :warn :id :providers/none-registered :data {}}
               (str "No LLM providers registered — set ANTHROPIC_API_KEY, "
                    "OPENAI_API_KEY, or FIREWORKS_API_KEY, or sign in with "
                    "the Claude Code or Codex CLI.")))

   (tel/log! {:id :providers/init-complete :data {:count (count @providers)}} "Providers ready")))

(defonce ^:private init-lock (Object.))
(defonce ^:private initialized? (atom false))

(defn clear-all!
  "Clear all registered providers. The next `ensure-initialized!` initializes
   again."
  []
  (locking init-lock
    (clojure.core/reset! initialized? false)
    (clojure.core/reset! providers {})))

(defn ensure-initialized!
  "Ensure providers are initialized. Safe to call multiple times, and from
   several threads at once: a caller waits for an initialization in progress.
   (Checking only that the registry is non-empty let a second caller through
   while the first was still registering providers one by one; it then saw a
   partial registry, e.g. only :openai, and its model call failed with
   \"Provider not registered\". Parallel attempts hit it.)"
  ([]
   (ensure-initialized! #(System/getenv %)))
  ([env-lookup]
   ;; `initialized?` flips only after `init-defaults!` returned, so a caller
   ;; that arrives mid-initialization takes the lock and waits, rather than
   ;; reading the half-filled registry. An empty registry (`clear-all!`) is
   ;; initialized again; a registry filled by hand (tests) is left alone.
   (when-not (and @initialized? (seq @providers))
     (locking init-lock
       (when (empty? @providers)
         (init-defaults! env-lookup))
       (reset! initialized? true)))))

(def ^:private preferred-default-model
  "Best default model per provider for auto-config. Fireworks ids must exist in
   resources/models.edn; the others are passed through to the provider."
  {:anthropic   "claude-sonnet-4-6"
   :fireworks   "accounts/fireworks/models/minimax-m3"
   ;; GPT-5.5 is documented independently with medium reasoning by default and
   ;; supports function calling on Chat Completions. Unlike GPT-5.6, it does not
   ;; carry :chat-tools-need-effort-none?; that absence is not itself evidence
   ;; of reasoning behavior — the explicit registry default is.
   :openai      "gpt-5.5"
   :claude-code "claude-code-sonnet"
   :codex-subscription "codex-subscription"
   :codex-subscription-cli "codex-subscription-cli"})

(def ^:private provider-preference
  "Order in which to pick a default provider when one isn't specified."
  [:anthropic :fireworks :openai :codex-subscription
   :codex-subscription-cli :claude-code])

(defn default-spec
  "`{:provider :model}` for the best AVAILABLE (registered) provider, by
   preference — or nil if none are registered. This is the auto-config the system
   uses when an agent/persona doesn't pin a provider: `init-defaults!` only
   registers providers whose API key (or CLI) is present, so the registry already
   encodes \"what this machine can actually run\". Lets a coder default to
   Anthropic where ANTHROPIC_API_KEY is set and Fireworks where it isn't, with no
   hardcoded provider in the persona."
  ([]
   (default-spec #(System/getenv %)))
  ([env-lookup]
   (ensure-initialized! env-lookup)
   (let [available (set (keys @providers))]
     (when-let [p (some available provider-preference)]
       {:provider p :model (preferred-default-model p)}))))

;; ============================================================================
;; Custom Provider Registration
;; ============================================================================

(defn register-anthropic!
  "Register an Anthropic provider with custom config."
  [config]
  (register! :anthropic (anthropic/create config)))

(defn register-openai!
  "Register an OpenAI provider with custom config."
  [config]
  (register! :openai (openai/create config)))

(defn register-fireworks!
  "Register a Fireworks provider with custom config."
  [config]
  (register! :fireworks (openai/create-fireworks config)))

(defn register-claude-code!
  "Register a Claude Code CLI provider."
  [config]
  (register! :claude-code (claude-code/create config)))

(defn register-codex-subscription!
  "Register the native Codex Responses provider backed by a ChatGPT subscription."
  [config]
  (register! :codex-subscription (codex-subscription/create config)))

(defn register-codex-subscription-cli!
  "Register the isolated Codex CLI compatibility provider."
  [config]
  (register! :codex-subscription-cli (codex-subscription/create-cli config)))

(defn register-openai-compatible!
  "Register a custom OpenAI-compatible provider.

   Args:
     provider-key - Keyword identifier for this provider
     config       - Config map with :api-key, :base-url, etc."
  [provider-key config]
  (register! provider-key (openai/create (assoc config :provider-id provider-key))))
