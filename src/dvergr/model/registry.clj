(ns dvergr.model.registry
  "Model registry with capabilities, pricing, and quirks.

   Separates model metadata from provider implementation logic.
   Models can be loaded from EDN for runtime configuration."
  (:require [clojure.edn :as edn]
            [replikativ.logging :as log]
            [clojure.java.io :as io]
            [jsonista.core :as json]))

;; ============================================================================
;; Capabilities
;; ============================================================================

(def capabilities
  "Set of known model capabilities."
  #{:tools           ; Function/tool calling
    :vision          ; Image input
    :thinking        ; Extended thinking/reasoning
    :streaming       ; SSE streaming
    :system-prompt   ; Product/provider instructions (wire role may be developer)
    :cache-control   ; Prompt caching
    :json-mode})     ; Structured JSON output

;; ============================================================================
;; Default Models
;; ============================================================================

(def ^:private astra-image-bounds
  ;; 32px patches at 1.2 tokens each. Allow headroom above the low
  ;; (512x512), high (2,500 patches) and original/auto (30,000) limits.
  ;; https://developers.openai.com/api/docs/guides/images-vision
  {"low" 1024 "high" 4096 :default 40000})

(def default-models
  "Built-in model definitions — current-generation only.

   Hardcoded set is intentionally lean. To pick up new model releases
   without recompiling, call `(registry/refresh-from-models-dev!)`,
   which overlays current pricing/context from <https://models.dev>.

   Pricing keys:
     :input         — base input $/MTok
     :output        — output $/MTok
     :cache-read    — prompt-cache hit (0.1× input)
     :cache-write   — 5-minute prompt-cache write (1.25× input)
     :cache-write-1h— 1-hour prompt-cache write (2× input), where available

   Anthropic prices: claude.com/pricing. OpenAI identities, limits, reasoning
   levels, capabilities, and rate fields checked 2026-08-28 against OpenAI model
   documentation and <https://models.dev/api.json>.
   Base rates exclude long-context, service-tier, and account-specific billing.

   `refresh-from-models-dev!` reads models.dev live."
  {;; ── Claude Opus 4.x ──────────────────────────────────────────────
   "claude-opus-4-7"
   {:id "claude-opus-4-7"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Opus 4.7"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1000000
    :max-output 8192
    :pricing {:input 5.0 :output 25.0 :cache-read 0.50 :cache-write 6.25 :cache-write-1h 10.0}
    :quirks {:thinking-budget? true}}

   "claude-opus-4-6"
   {:id "claude-opus-4-6"
    :reasoning-efforts ["low" "medium" "high" "max"]
    :name "Claude Opus 4.6"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1000000
    :max-output 8192
    :pricing {:input 5.0 :output 25.0 :cache-read 0.50 :cache-write 6.25 :cache-write-1h 10.0}
    :quirks {:thinking-budget? true}}

   "claude-opus-4-5"
   {:id "claude-opus-4-5"
    :reasoning-efforts ["low" "medium" "high"]
    :name "Claude Opus 4.5"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 200000
    :max-output 8192
    :pricing {:input 5.0 :output 25.0 :cache-read 0.50 :cache-write 6.25 :cache-write-1h 10.0}
    :quirks {:thinking-budget? true}}

   ;; ── Claude Sonnet 4.x ────────────────────────────────────────────
   "claude-sonnet-4-6"
   {:id "claude-sonnet-4-6"
    :reasoning-efforts ["low" "medium" "high" "max"]
    :name "Claude Sonnet 4.6"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1000000
    :max-output 8192
    :pricing {:input 3.0 :output 15.0 :cache-read 0.30 :cache-write 3.75 :cache-write-1h 6.0}
    :quirks {:thinking-budget? true}}

   "claude-sonnet-4-5"
   {:id "claude-sonnet-4-5"
    :name "Claude Sonnet 4.5"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 200000
    :max-output 8192
    :pricing {:input 3.0 :output 15.0 :cache-read 0.30 :cache-write 3.75 :cache-write-1h 6.0}
    :quirks {:thinking-budget? true}}

   ;; ── Claude Haiku 4.x ─────────────────────────────────────────────
   "claude-haiku-4-5"
   {:id "claude-haiku-4-5"
    :name "Claude Haiku 4.5"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :streaming :system-prompt :cache-control}
    :context 200000
    :max-output 8192
    :pricing {:input 1.0 :output 5.0 :cache-read 0.10 :cache-write 1.25 :cache-write-1h 2.0}
    :quirks {}}

   ;; ── Claude 5.5 (list prices from platform.claude.com/docs/en/about-claude/pricing, 2026-10-08)
   "claude-haiku-5-5"
   {:id "claude-haiku-5-5"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Haiku 5.5"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :streaming :system-prompt :cache-control}
    :context 200000
    :max-output 64000
    ;; prompts up to 100,000 tokens; over that the long band (2026-12-24)
    :pricing {:input 0.10 :output 0.50 :cache-read 0.01 :cache-write 0.125 :cache-write-1h 0.20}
    :long-context {:above 100000
                   :pricing {:input 0.50 :output 2.50 :cache-read 0.05
                             :cache-write 0.625 :cache-write-1h 1.0}}
    :quirks {}}

   "claude-sonnet-5-5"
   {:id "claude-sonnet-5-5"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Sonnet 5.5"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1000000
    :max-output 128000
    :pricing {:input 2.0 :output 10.0 :cache-read 0.10 :cache-write 2.50 :cache-write-1h 4.0}
    :quirks {}}

   "claude-opus-5-5"
   {:id "claude-opus-5-5"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Opus 5.5"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1000000
    :max-output 128000
    :pricing {:input 4.0 :output 20.0 :cache-read 0.20 :cache-write 5.0 :cache-write-1h 8.0}
    :quirks {}}

   ;; ── Claude 5.6 (list prices as 5.5: platform.claude.com/docs/en/about-claude/pricing, 2026-12-23)
   "claude-sonnet-5-6"
   {:id "claude-sonnet-5-6"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Sonnet 5.6"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1000000
    :max-output 128000
    :pricing {:input 2.0 :output 10.0 :cache-read 0.10 :cache-write 2.50 :cache-write-1h 4.0}
    :quirks {}}

   "claude-opus-5-6"
   {:id "claude-opus-5-6"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Opus 5.6"
    :provider :anthropic
    :api-type :anthropic-messages
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1000000
    :max-output 128000
    :pricing {:input 4.0 :output 20.0 :cache-read 0.20 :cache-write 5.0 :cache-write-1h 8.0}
    :quirks {}}

;; Claude Code CLI models (via subscription)
   "claude-code-sonnet"
   {:id "claude-code-sonnet"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Sonnet 5.5 (Code CLI)"
    :provider :claude-code
    :api-type :claude-code-cli
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 200000
    :max-output 32000
    :pricing {:input 0 :output 0}  ;; subscription-based
    :list-price-of "claude-sonnet-5-5"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "claude-code-opus"
   {:id "claude-code-opus"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Opus 5.5 (Code CLI)"
    :provider :claude-code
    :api-type :claude-code-cli
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 200000
    :max-output 32000
    :pricing {:input 0 :output 0}
    :list-price-of "claude-opus-5-5"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "claude-code-haiku"
   {:id "claude-code-haiku"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Haiku 5.5 (Code CLI)"
    :provider :claude-code
    :api-type :claude-code-cli
    :capabilities #{:tools :vision :system-prompt :streaming}
    :context 200000
    :max-output 32000
    :pricing {:input 0 :output 0}
    :list-price-of "claude-haiku-5-5"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "claude-code-sonnet-5-6"
   {:id "claude-code-sonnet-5-6"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Sonnet 5.6 (Code CLI)"
    :provider :claude-code
    :api-type :claude-code-cli
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 200000
    :max-output 32000
    :pricing {:input 0 :output 0}  ;; subscription-based
    :list-price-of "claude-sonnet-5-6"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "claude-code-opus-5-6"
   {:id "claude-code-opus-5-6"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Claude Opus 5.6 (Code CLI)"
    :provider :claude-code
    :api-type :claude-code-cli
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 200000
    :max-output 32000
    :pricing {:input 0 :output 0}
    :list-price-of "claude-opus-5-6"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   ;; ── OpenAI GPT-5.6 ───────────────────────────────────────────────
   ;; The whole 5.6 line carries :chat-tools-need-effort-none? — on
   ;; /v1/chat/completions these models refuse function tools unless
   ;; reasoning_effort is "none" ("To use function tools, use /v1/responses
   ;; or set reasoning_effort to 'none'"). The openai adapter sends it for
   ;; them whenever tools are present, which trades server-side reasoning
   ;; for tool use. An agent that needs BOTH wants the Responses API, which
   ;; this provider does not speak yet — pick gpt-5.5 until it does.
   "gpt-5.6-sol"
   {:id "gpt-5.6-sol"
    :name "GPT-5.6 Sol"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1050000
    :max-output 128000
    :reasoning-efforts ["none" "low" "medium" "high" "xhigh" "max"]
    :default-reasoning-effort "medium"
    :instruction-role :developer
    :pricing {:input 4.0 :output 20.0 :cache-read 0.40 :cache-write 5.0}
    :quirks {:chat-tools-need-effort-none? true}}

   "gpt-5.6-terra"
   {:id "gpt-5.6-terra"
    :name "GPT-5.6 Terra"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1050000
    :max-output 128000
    :reasoning-efforts ["none" "low" "medium" "high" "xhigh" "max"]
    :default-reasoning-effort "medium"
    :instruction-role :developer
    :pricing {:input 2.0 :output 12.0 :cache-read 0.20 :cache-write 2.50}
    :quirks {:chat-tools-need-effort-none? true}}

   "gpt-5.6-luna"
   {:id "gpt-5.6-luna"
    :name "GPT-5.6 Luna"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1050000
    :max-output 128000
    :reasoning-efforts ["none" "low" "medium" "high" "xhigh" "max"]
    :default-reasoning-effort "medium"
    :instruction-role :developer
    :pricing {:input 0.20 :output 1.20 :cache-read 0.02 :cache-write 0.25}
    :quirks {:chat-tools-need-effort-none? true}}

   ;; ── OpenAI GPT-6 / 6.1 ──────────────────────────────────────────
   ;; List prices (developers.openai.com/api/docs/pricing, 2026-10-08,
   ;; standard tier up to 272K input); the Codex subscription candidates
   ;; below are priced at them. Context and default effort as Codex's model
   ;; list gives them. Not yet exercised through the API provider.
   "gpt-6.1-sol"
   {:id "gpt-6.1-sol"
    :name "GPT-6.1 Sol"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 272000
    :max-output 128000
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :default-reasoning-effort "low"
    :instruction-role :developer
    :pricing {:input 2.0 :output 10.0 :cache-read 0.10 :cache-write 2.50}
    :quirks {}}

   "gpt-6-sol"
   {:id "gpt-6-sol"
    :name "GPT-6 Sol"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 272000
    :max-output 128000
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :default-reasoning-effort "medium"
    :instruction-role :developer
    :pricing {:input 2.0 :output 10.0 :cache-read 0.20 :cache-write 2.50}
    :quirks {}}

   "gpt-6-luna"
   {:id "gpt-6-luna"
    :name "GPT-6 Luna"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 272000
    :max-output 128000
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :default-reasoning-effort "medium"
    :instruction-role :developer
    :pricing {:input 0.10 :output 0.50 :cache-read 0.01 :cache-write 0.125}
    :quirks {}}

   "gpt-6-astra"
   {:id "gpt-6-astra"
    :image-token-bound astra-image-bounds
    :name "GPT-6 Astra"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 272000
    :max-output 128000
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :default-reasoning-effort "medium"
    :instruction-role :developer
    :pricing {:input 10.0 :output 50.0 :cache-read 1.0 :cache-write 12.50}
    :quirks {}}

   ;; GPT-6.2 on 2026-12-24: Sol from the same page, Astra from models.dev. The
   ;; page's standard table has moved on to Astra 6.3; its priority price for 6.2
   ;; is three times this one, as for Sol.
   "gpt-6.2-sol"
   {:id "gpt-6.2-sol"
    :name "GPT-6.2 Sol"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 272000
    :max-output 128000
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :default-reasoning-effort "low"
    :instruction-role :developer
    :pricing {:input 2.0 :output 10.0 :cache-read 0.10 :cache-write 2.50}
    :quirks {}}

   "gpt-6.2-astra"
   {:id "gpt-6.2-astra"
    :image-token-bound astra-image-bounds
    :name "GPT-6.2 Astra"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 272000
    :max-output 128000
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :default-reasoning-effort "medium"
    :instruction-role :developer
    :pricing {:input 8.0 :output 40.0 :cache-read 0.40 :cache-write 10.0}
    :quirks {}}

   "gpt-6.3-astra"
   {:id "gpt-6.3-astra"
    :image-token-bound astra-image-bounds
    :name "GPT-6.3 Astra"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1050000
    :max-output 128000
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :default-reasoning-effort "medium"
    :instruction-role :developer
    :pricing {:input 8.0 :output 40.0 :cache-read 0.40 :cache-write 10.0}
    :long-context {:above 272000
                   :pricing {:input 16.0 :output 60.0 :cache-read 0.80 :cache-write 20.0}}
    :quirks {}}

   ;; ── OpenAI GPT-5.5 / 5.4 ─────────────────────────────────────────
   ;; GPT-5.5 has its own documented reasoning contract: medium is the default
   ;; and max is not supported. It does not inherit the GPT-5.6 Chat tool quirk.
   "gpt-5.5"
   {:id "gpt-5.5"
    :name "GPT-5.5"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 1050000
    :max-output 128000
    :reasoning-efforts ["none" "low" "medium" "high" "xhigh"]
    :default-reasoning-effort "medium"
    :instruction-role :developer
    :pricing {:input 5.0 :output 30.0 :cache-read 0.50}
    :quirks {}}

   "gpt-5.4-mini"
   {:id "gpt-5.4-mini"
    :name "GPT-5.4 mini"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :thinking :streaming :system-prompt :cache-control}
    :context 400000
    :max-output 128000
    :reasoning-efforts ["none" "low" "medium" "high" "xhigh"]
    :default-reasoning-effort "none"
    :instruction-role :developer
    :pricing {:input 0.75 :output 4.50 :cache-read 0.075}
    :quirks {}}

   ;; ── OpenAI GPT-4.1 ────────────────────────────────────────────────
   ;; Non-reasoning. Registered because tau2-bench's published results use
   ;; gpt-4.1 (temperature 0) as the user simulator and NL-assertion judge.
   "gpt-4.1"
   {:id "gpt-4.1"
    :name "GPT-4.1"
    :provider :openai
    :api-type :openai-chat
    :capabilities #{:tools :vision :streaming :system-prompt :cache-control}
    :context 1047576
    :max-output 32768
    :instruction-role :system
    :pricing {:input 2.0 :output 8.0 :cache-read 0.50}
    :quirks {}}

   ;; Native Codex Responses models (via an existing ChatGPT subscription). These ids are
   ;; deliberately distinct from the OpenAI API models so both providers can be
   ;; configured at once.
   "codex-subscription"
   {:id "codex-subscription"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex GPT-5.6 Sol (subscription default)"
    :provider :codex-subscription
    :api-type :openai-responses
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-5.6-sol"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "codex-subscription-sol"
   {:id "codex-subscription-sol"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex GPT-5.6 Sol (subscription)"
    :provider :codex-subscription
    :api-type :openai-responses
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-5.6-sol"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "codex-subscription-terra"
   {:id "codex-subscription-terra"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex GPT-5.6 Terra (subscription)"
    :provider :codex-subscription
    :api-type :openai-responses
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-5.6-terra"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "codex-subscription-luna"
   {:id "codex-subscription-luna"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex GPT-5.6 Luna (subscription)"
    :provider :codex-subscription
    :api-type :openai-responses
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-5.6-luna"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "codex-subscription-sol-6.1"
   {:id "codex-subscription-sol-6.1"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex GPT-6.1 Sol (subscription)"
    :provider :codex-subscription
    :api-type :openai-responses
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-6.1-sol"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "codex-subscription-sol-6.2"
   {:id "codex-subscription-sol-6.2"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex GPT-6.2 Sol (subscription)"
    :provider :codex-subscription
    :api-type :openai-responses
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-6.2-sol"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "codex-subscription-astra-6.2"
   {:id "codex-subscription-astra-6.2"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex GPT-6.2 Astra (subscription)"
    :provider :codex-subscription
    :api-type :openai-responses
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-6.2-astra"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "codex-subscription-astra-6.3"
   {:id "codex-subscription-astra-6.3"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex GPT-6.3 Astra (subscription)"
    :provider :codex-subscription
    :api-type :openai-responses
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-6.3-astra"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "codex-subscription-luna-6"
   {:id "codex-subscription-luna-6"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex GPT-6 Luna (subscription)"
    :provider :codex-subscription
    :api-type :openai-responses
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-6-luna"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "codex-subscription-astra-6"
   {:id "codex-subscription-astra-6"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex GPT-6 Astra (subscription)"
    :provider :codex-subscription
    :api-type :openai-responses
    :capabilities #{:tools :vision :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-6-astra"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   "codex-subscription-cli"
   {:id "codex-subscription-cli"
    :reasoning-efforts ["low" "medium" "high" "xhigh" "max"]
    :name "Codex subscription (CLI fallback)"
    :provider :codex-subscription-cli
    :api-type :codex-cli
    :capabilities #{:tools :system-prompt :thinking :streaming}
    :context 272000
    :max-output 128000
    :pricing {:input 0 :output 0}
    :list-price-of "gpt-5.6-sol"  ;; the API model its tokens are worth (notional cost)
    :quirks {}}

   ;; Deterministic fakes (`dvergr.model.fake`): free, and refused unless the
   ;; config or the home enables them. `fake/replay` plays the script
   ;; installed in the world it works in; `fake/judge` answers a bundle's
   ;; judge requests from recorded judgements.
   "fake/replay"
   {:id "fake/replay"
    :name "Fake replay (scripted candidate)"
    :provider :fake
    :api-type :fake
    :capabilities #{:tools :system-prompt}
    :context 1000000
    :max-output 100000
    :pricing {:input 0 :output 0}
    :fake? true
    :quirks {}}

   "fake/judge"
   {:id "fake/judge"
    :name "Fake judge (recorded judgements)"
    :provider :fake
    :api-type :fake
    :capabilities #{:system-prompt}
    :context 1000000
    :max-output 100000
    :pricing {:input 0 :output 0}
    :fake? true
    :quirks {}}})

;; ============================================================================
;; Registry State
;; ============================================================================

(defonce ^{:doc "Atom holding the model registry map."}
  registry (atom default-models))

;; ============================================================================
;; Registry Operations
;; ============================================================================

(defn register-model!
  "Register a model definition in the registry."
  [model-def]
  (when-not (:id model-def)
    (throw (ex-info "Model definition must have :id" {:model model-def})))
  (swap! registry assoc (:id model-def) model-def)
  model-def)

(defn unregister-model!
  "Remove a model from the registry."
  [model-id]
  (swap! registry dissoc model-id))

(defn- effort-parts [model-id]
  (when (string? model-id)
    (next (re-matches #"([^@]+)@([^@]+)" model-id))))

(defn get-model
  "Get a registered model or a derived `model@effort` candidate. Derived
   candidates retain base pricing/capabilities and never enter registry state.
   Returns nil for an unknown base; rejects undeclared reasoning levels."
  [model-id]
  (or (get @registry model-id)
      (when-let [[base effort] (effort-parts model-id)]
        (when-let [model (get @registry base)]
          (let [supported (:reasoning-efforts model)]
            (when-not (some #{effort} supported)
              (throw (ex-info "Unsupported model reasoning effort"
                              {:model-id base :effort effort :supported (vec supported)})))
            (assoc model :id model-id :base-model base :effort effort
                   :reasoning-efforts (vec supported)
                   :name (str (:name model) " (" effort " effort)")))))))

(declare ensure-models-loaded!)

(defn get-model!
  "Get model definition by ID, loading models.edn (the Fireworks models)
   before giving up on one. Throws if not found."
  [model-id]
  (or (get-model model-id)
      (do (ensure-models-loaded!) (get-model model-id))
      (throw (ex-info "Model not found in registry"
                      {:model-id model-id
                       :available (keys @registry)}))))

(defn list-models
  "List all registered models."
  []
  (vals @registry))

(defn models-for-provider
  "Get all models for a specific provider."
  [provider]
  (->> @registry
       vals
       (filter #(= provider (:provider %)))))

;; ============================================================================
;; Capability Checking
;; ============================================================================

(defn supports?
  "Check if a model supports a specific capability."
  [model-id capability]
  (if-let [model (get-model model-id)]
    (contains? (:capabilities model) capability)
    false))

(defn capabilities-of
  "Get the capabilities set for a model."
  [model-id]
  (or (:capabilities (get-model model-id)) #{}))

(defn assert-capability!
  "Assert that a model supports a capability. Throws if not."
  [model-id capability]
  (when-not (supports? model-id capability)
    (throw (ex-info (str "Model does not support " capability)
                    {:model-id model-id
                     :capability capability
                     :supported (capabilities-of model-id)}))))

;; ============================================================================
;; Quirk Access
;; ============================================================================

(defn get-quirk
  "Get a specific quirk value for a model. Returns nil if not set."
  [model-id quirk-key]
  (get-in (get-model model-id) [:quirks quirk-key]))

(defn has-quirk?
  "Check if a model has a specific quirk enabled."
  [model-id quirk-key]
  (boolean (get-quirk model-id quirk-key)))

;; ============================================================================
;; Provider/API Type Resolution
;; ============================================================================

(defn provider-of
  "Get the provider for a model."
  [model-id]
  (:provider (get-model model-id)))

;; ============================================================================
;; Pricing
;; ============================================================================

(defn pricing-of
  "Get pricing info for a model."
  [model-id]
  (:pricing (get-model model-id)))

(defn long-context-pricing
  "The rates a request with `prompt-tokens` of input (cached ones included)
   is billed at when that is above the model's `:long-context` threshold: the
   long band applies to the whole request. nil otherwise."
  [model-id prompt-tokens]
  (when-let [{:keys [above pricing]} (and model-id prompt-tokens (:long-context (get-model model-id)))]
    (when (> prompt-tokens above) pricing)))

(defn highest-pricing
  "The highest rate of each kind a model may bill at, over its bands."
  [model-def]
  (merge-with max (:pricing model-def) (get-in model-def [:long-context :pricing])))

(defn context-window
  "Get the context window size for a model."
  [model-id]
  (:context (get-model model-id)))

(defn max-output
  "Get the max output tokens for a model."
  [model-id]
  (:max-output (get-model model-id)))

(defn reasoning-efforts
  "Get the supported reasoning_effort values for a model."
  [model-id]
  (or (:reasoning-efforts (get-model model-id)) []))

(defn default-reasoning-effort
  "Get the documented default reasoning_effort for a model."
  [model-id]
  (:default-reasoning-effort (get-model model-id)))

(defn instruction-role
  "Get the provider-native role used for product instructions."
  [model-id]
  (or (:instruction-role (get-model model-id)) :system))

;; ============================================================================
;; EDN Loading
;; ============================================================================

(defonce ^{:doc "Configurable defaults loaded from models.edn."}
  defaults (atom {}))

(defn get-default
  "Get a default config value (e.g., :compaction-model, :primary-model)."
  [k]
  (get @defaults k))

;; Forward declare for use in load-models-from-edn
(declare register-alias!)

(defn- read-models-edn [source]
  (if (string? source)
    (edn/read-string (slurp source))
    (edn/read-string (slurp (io/reader source)))))

(defn- models-edn-loaded? [models]
  (true? (::models-edn (meta models))))

(defn- install-models!
  "Install `data` (models.edn's shape) into `registry-atom`: aliases and
   defaults first, then every model in one swap that, with `mark?`, also marks
   the map as holding models.edn. A reader that sees the mark sees all of it."
  [registry-atom data mark?]
  (let [models (for [[id model-def] (:models data)]
                 [(name id) (assoc model-def :id (name id))])]
    (doseq [[alias-name model-id] (:aliases data)]
      (register-alias! alias-name model-id))
    (when-let [edn-defaults (:defaults data)]
      (swap! defaults merge edn-defaults))
    (swap! registry-atom
           (fn [m] (cond-> (into m models)
                     mark? (vary-meta assoc ::models-edn true))))
    (count models)))

(defn load-models-from-edn
  "Load model definitions, aliases, and defaults from an EDN file or resource.
   Merges with existing registry."
  [source]
  (install-models! registry (read-models-edn source) false))

(defonce ^:private models-lock (Object.))

(defn- load-models-into!
  "Load models.edn (the classpath resource, else resources/models.edn) into
   `registry-atom` and mark it loaded. Returns the number of models, or nil
   when there is no models.edn (the registry is marked all the same: there is
   nothing to load)."
  [registry-atom]
  (locking models-lock
    (if-let [source (or (io/resource "models.edn")
                        (let [f (io/file "resources/models.edn")]
                          (when (.exists f) (.getPath f))))]
      (install-models! registry-atom (read-models-edn source) true)
      (do (swap! registry-atom vary-meta assoc ::models-edn true) nil))))

(defn load-models-resource!
  "Load models.edn from classpath resources or fallback to file path."
  []
  (load-models-into! registry))

(defn models-loaded?
  "Whether the registry holds models.edn. The mark is metadata of the
   registry's map, so it travels with the models: a copy of the registry
   (`(atom @registry)`) is loaded exactly when the registry was, and a map
   without the models (`default-models`, `reset-to-defaults!`) is not."
  []
  (models-edn-loaded? @registry))

(defn ensure-models-loaded!
  "Idempotently load models.edn into the registry. Model pickers and pricing read from the registry, which otherwise holds only the
   built-in `default-models` — so without this the UI would offer the wrong
   models (the Anthropic defaults) rather than the configured Fireworks set.
   Cheap + safe to call on every dropdown render. A caller returns only once
   the models, aliases and defaults are all in (a concurrent first caller
   waits for the load): an experiment's prediction of a Run's inputs and the
   Run itself must read the same registry. A load that fails is tried again
   by the next caller.

   Whether it is loaded is read from, and the models are loaded into, the one
   registry atom this call found, so the mark and the models cannot end up in
   different maps (a test redefining `registry` meanwhile only changes which
   atom a later call finds)."
  []
  (let [registry-atom registry]
    (when-not (models-edn-loaded? @registry-atom)
      (locking models-lock
        (when-not (models-edn-loaded? @registry-atom)
          (try (load-models-into! registry-atom)
               (catch Throwable _ nil)))))))

(defn reset-to-defaults!
  "Reset the registry to default models only (no models.edn: the next
   `ensure-models-loaded!` loads it again)."
  []
  (reset! registry default-models))

;; ============================================================================
;; Refresh from models.dev (opt-in, network)
;; ============================================================================

(def ^:private models-dev-url "https://models.dev/api.json")

(defn- models-dev-fetch
  "Fetch + parse models.dev/api.json. Returns nil on network failure."
  []
  (try
    (let [json-read json/read-value
          mapper-fn json/object-mapper
          mapper    (mapper-fn {:decode-key-fn true})
          s         (slurp models-dev-url)]
      (json-read s mapper))
    (catch Throwable t
      (log/warn ::models-dev-fetch-failed "models.dev fetch failed" {:error (.getMessage t)})
      nil)))

(defn- models-dev-id
  "The model id of a decoded JSON key. A Fireworks id is a path, of which
   `name` would keep only what follows the first slash."
  [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

(defn- models-dev-rates [cost]
  (into {} (keep (fn [[k from]] (when-some [v (get cost from)] [k (double v)])))
        {:input :input :output :output :cache-read :cache_read :cache-write :cache_write}))

(defn- models-dev-band
  "The `:long-context` band of a models.dev cost, or nil. The registry holds one
   band, so several are taken as the first threshold at the highest rates: a
   request may then be priced too high, never too low."
  [cost]
  (when-let [tiers (seq (filter #(and (= "context" (get-in % [:tier :type]))
                                      (number? (get-in % [:tier :size])))
                                (:tiers cost)))]
    {:above (apply min (map #(get-in % [:tier :size]) tiers))
     :pricing (apply merge-with max (map models-dev-rates tiers))}))

(defn- overlay-prices
  "`entry` with the prices `existing` has where models.dev lists none. A
   built-in long band never ends up below the refreshed base rates."
  [existing {:keys [pricing long-context] :as entry}]
  (let [known (:pricing existing)
        same? (= pricing (select-keys known (keys pricing)))
        priced? (and (:input pricing) (:output pricing))
        ;; Unchanged rates keep what only the registry declares, such as the
        ;; one for an hour-long cache write.
        pricing (if (and known (or same? (not priced?))) known pricing)
        band (or long-context
                 (some-> (:long-context existing) (update :pricing #(merge-with max pricing %))))]
    (cond-> (assoc entry :pricing pricing) band (assoc :long-context band))))

(defn- coerce-models-dev-model
  "Translate one models.dev model entry into the dvergr registry shape."
  [provider-id mid m]
  (let [cost  (:cost m)
        limit (:limit m)
        reasoning-efforts (some (fn [option]
                                  (when (= "effort" (:type option))
                                    (vec (:values option))))
                                (:reasoning_options m))
        caps  (cond-> #{:streaming}
                (:tool_call m)       (conj :tools)
                (:reasoning m)       (conj :thinking)
                (some #(= "image" %) (get-in m [:modalities :input] []))
                (conj :vision)
                true                 (conj :system-prompt)
                (some? (:cache_read cost)) (conj :cache-control))]
    (cond-> {:id (models-dev-id mid)
             :name (or (:name m) (models-dev-id mid))
             :provider provider-id
             :api-type (case provider-id
                         :anthropic :anthropic-messages
                         :openai    :openai-chat
                         :openai-chat)
             :capabilities caps
             :context (:context limit)
             :max-output (:output limit)
             :pricing (models-dev-rates cost)}
      (models-dev-band cost) (assoc :long-context (models-dev-band cost))
      (seq reasoning-efforts) (assoc :reasoning-efforts reasoning-efforts))))

(def ^:private models-dev-providers
  "dvergr provider → its key in models.dev."
  {:anthropic :anthropic :openai :openai :fireworks :fireworks-ai})

(defn refresh-from-models-dev!
  "Fetch <https://models.dev/api.json> and overlay all entries from the
   given dvergr providers (`:anthropic`, `:openai`, `:fireworks`) into the
   registry. Default: :anthropic and :openai.

   Hardcoded `default-models` is the offline fallback. Calling this
   updates pricing, long-context bands included, and adds any newer models
   that have shipped since the last release. A price models.dev does not list
   stays as it was.

   Returns the number of models registered (or nil on network failure)."
  ([] (refresh-from-models-dev! #{:anthropic :openai}))
  ([providers]
   (when-let [data (models-dev-fetch)]
     (let [n (atom 0)]
       (doseq [prov-key providers
               :let [prov (get data (get models-dev-providers prov-key prov-key))
                     models (:models prov)]
               :when (some? prov)
               [mid m] models]
         (let [entry (coerce-models-dev-model prov-key mid m)]
           ;; NATIVE CONTRACT SURVIVES THE OVERLAY. models.dev carries live
           ;; limits, rates, and reasoning options, but not dvergr's Chat
           ;; compatibility quirks, the official default effort, or the
           ;; o1-and-newer instruction role. Dropping those built-in fields
           ;; would silently change the wire payload after a metadata refresh.
           (swap! registry update (:id entry)
                  (fn [existing]
                    (merge (select-keys existing
                                        [:retired :successor :quirks :reasoning-efforts
                                         :default-reasoning-effort :instruction-role])
                           (overlay-prices existing entry))))
           (swap! n inc)))
       @n))))

(defn refresh-prices-from-models-dev!
  "Take only the prices, long-context bands included, of the models the
   registry already holds from <https://models.dev/api.json>. Limits,
   capabilities and the set of models stay as declared, so a host can bill
   current list prices without offering models nobody here has tried.

   Returns the ids whose price changed (or nil on network failure)."
  ([] (refresh-prices-from-models-dev! (set (keys models-dev-providers))))
  ([providers]
   (when-let [data (models-dev-fetch)]
     (let [listed (into {} (for [provider providers
                                 [mid m] (get-in data [(models-dev-providers provider) :models])]
                             [[provider (models-dev-id mid)] (select-keys (coerce-models-dev-model provider mid m)
                                                                          [:pricing :long-context])]))
           reprice (fn [{:keys [id provider] :as model}]
                     (if-let [entry (listed [provider id])]
                       (merge model (overlay-prices model entry))
                       model))
           [before after] (swap-vals! registry (fn [models]
                                                 (into (empty models) (map (fn [[id m]] [id (reprice m)])) models)))
           prices (juxt :pricing :long-context)]
       (set (for [[id m] after :when (not= (prices m) (prices (get before id)))] id))))))

;; ============================================================================
;; Aliases (convenience names)
;; ============================================================================

(defonce ^{:doc "Atom holding model aliases."}
  aliases (atom {"sonnet" "claude-sonnet-4-6"
                 "opus"   "claude-opus-4-7"
                 "haiku"  "claude-haiku-4-5"
                 ;; Official OpenAI family alias: routes to GPT-5.6 Sol.
                 "gpt-5.6"  "gpt-5.6-sol"
                 "gpt"      "gpt-5.5"
                 "gpt-mini" "gpt-5.4-mini"
                 "sol"      "gpt-5.6-sol"
                 "terra"    "gpt-5.6-terra"
                 "luna"     "gpt-5.6-luna"
                 "opus-4-6" "claude-opus-4-6"
                 "opus-4-5" "claude-opus-4-5"
                 "sonnet-4-5" "claude-sonnet-4-5"
                 "cc-sonnet" "claude-code-sonnet"
                 "cc-opus" "claude-code-opus"
                 "cc-haiku" "claude-code-haiku"
                 "codex" "codex-subscription"
                 "codex-sol" "codex-subscription-sol"
                 "codex-terra" "codex-subscription-terra"
                 "codex-luna" "codex-subscription-luna"
                 "codex-sol-6.1" "codex-subscription-sol-6.1"
                 "codex-sol-6.2" "codex-subscription-sol-6.2"
                 "codex-astra-6.3" "codex-subscription-astra-6.3"
                 "codex-astra-6.2" "codex-subscription-astra-6.2"
                 "codex-luna-6" "codex-subscription-luna-6"
                 "codex-astra-6" "codex-subscription-astra-6"}))

(defn register-alias!
  "Register an alias for a model ID."
  [alias-name model-id]
  (swap! aliases assoc alias-name model-id))

(defn- resolve-base-alias
  "Resolve aliases and retired ids to a current model, warning once per resolution."
  [model-id-or-alias]
  (ensure-models-loaded!)
  (let [id (get @aliases model-id-or-alias model-id-or-alias)
        resolved (loop [id id seen #{}]
                   (when (contains? seen id)
                     (throw (ex-info "Cyclic model successors" {:model-id id})))
                   (let [model (get-model id)]
                     (if (:retired model)
                       (if-let [successor (:successor model)]
                         (do (get-model! successor)
                             (recur successor (conj seen id)))
                         (throw (ex-info "Retired model has no successor" {:model-id id})))
                       id)))]
    (when (not= id resolved)
      (log/warn ::retired-model (str "Retired model " id " resolves to " resolved) {:model id :successor resolved}))
    resolved))

(defn resolve-alias
  "Resolve aliases and retired ids, preserving and validating @effort."
  [model-id-or-alias]
  (ensure-models-loaded!)
  (let [id (get @aliases model-id-or-alias model-id-or-alias)]
    (if-let [[base effort] (and (not (contains? @registry id)) (effort-parts id))]
      (let [candidate (str (resolve-base-alias base) "@" effort)]
        (get-model! candidate)
        candidate)
      (resolve-base-alias id))))

(defn resolve-candidate
  "Resolve an id and optional explicit effort into one candidate identity.
   A fixed-effort id cannot be silently overridden by a different effort."
  [model-id effort]
  (let [id (resolve-alias model-id)]
    (if (nil? effort)
      id
      (let [effort (name effort)
            model (get-model! id)]
        (when (and (:effort model) (not= effort (:effort model)))
          (throw (ex-info "Conflicting model reasoning efforts"
                          {:model-id id :effort effort :fixed-effort (:effort model)})))
        (resolve-alias (str (or (:base-model model) id) "@" effort))))))
