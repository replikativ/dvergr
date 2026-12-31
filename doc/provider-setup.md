# Provider & model setup

dvergr talks to LLMs through pluggable **providers**, each resolved from a
**model registry**. The [review tutorial](getting-started.md) starts without
a provider. For a hosted model, configure a provider and choose a model
from its registry entries. See [who runs the tool loop](agent-harness.md#who-runs-the-tool-loop)
for the difference between API calls and CLI harnesses. Provider
credentials are injected by the trusted in-process gateway only after the
configured upstream origin has been validated. Credential-free local providers
use the same boundary with an explicitly unauthenticated, origin-confined
capability.

## Supported providers

| Provider key  | API type            | Default endpoint                          | Source |
|---------------|---------------------|-------------------------------------------|--------|
| `:anthropic`  | `:anthropic-messages` | `https://api.anthropic.com/v1`          | `model/api/anthropic.clj` |
| `:openai`     | `:openai-chat`      | `https://api.openai.com/v1`               | `model/api/openai.clj` |
| `:fireworks`  | `:openai-chat`      | `https://api.fireworks.ai/inference/v1`   | `model/api/openai.clj` (OpenAI-compatible) |
| `:claude-code`| `:claude-code-cli`  | local `claude -p` CLI (subscription)      | `model/api/claude_code.clj` |
| `:codex-subscription` | `:openai-responses` | native ChatGPT Codex Responses transport | `model/api/codex_subscription.clj` |
| `:codex-subscription-cli` | `:codex-cli` | isolated `codex exec` compatibility path | `model/api/codex_subscription.clj` |

Providers self-register at startup (`providers/init-defaults!`) **only when
their key is available** — so a missing key just means that provider is absent,
not an error. If *nothing* registers, you get a loud boot warning.

## Verify a provider from the REPL

Start dvergr with the environment and CLI login you intend to use already in
place, then inspect the registry before creating an agent:

```clojure
(require '[dvergr.model.chat :as chat]
         '[dvergr.model.providers :as providers]
         '[dvergr.model.registry :as registry])

(providers/ensure-initialized!)
(vec (providers/list-providers))
(providers/default-spec)                    ; selection for an unpinned agent
(mapv :id (registry/models-for-provider :codex-subscription))

;; Exercise only the model transport, without constructing a room:
(chat/quick-chat "Reply with DVERGR_OK" "codex")
```

Provider discovery is cached for the life of the process. Restart the REPL after
changing an environment variable or logging a CLI in. An application may call
`providers/clear-all!` followed by `providers/ensure-initialized!` during a
controlled reconfiguration, but should not do that while turns are active.

## Codex subscription quickstart

OpenAI documents two distinct local Codex sign-in modes: ChatGPT subscription
access and usage-based API-key access. Dvergr's `:codex-subscription` providers
require the former.

1. Install the Codex CLI and run `codex login`.
2. Choose **Sign in with ChatGPT** and finish the browser flow.
3. Confirm `codex login status` reports a ChatGPT login.
4. Start dvergr, call `providers/ensure-initialized!`, and inspect
   `providers/list-providers` as shown above.
5. Use the native model alias `"codex"`, or pin an agent explicitly:

```clojure
{:agents
 {:var {:provider :codex-subscription
        :model "codex-subscription"}}}
```

The explicit native model choices are `"codex-subscription-sol"`,
`"codex-subscription-terra"`, and `"codex-subscription-luna"` (GPT-5.6), and
`"codex-subscription-sol-6.1"`, `"codex-subscription-luna-6"`,
`"codex-subscription-astra-6"`, `"codex-subscription-sol-6.2"`,
`"codex-subscription-astra-6.2"` and `"codex-subscription-astra-6.3"`. Their short aliases are
`"codex-sol"`, `"codex-terra"`, `"codex-luna"`, `"codex-sol-6.1"`,
`"codex-luna-6"`, `"codex-astra-6"`, `"codex-sol-6.2"`, `"codex-astra-6.2"` and `"codex-astra-6.3"`.

The native transport reads `$CODEX_HOME/auth.json`, falling back to
`~/.codex/auth.json`. If you have configured
`cli_auth_credentials_store = "keyring"` or `"auto"` and no file is present,
dvergr cannot read the keyring directly. You have two options:

- Select `:codex-subscription-cli` with model `"codex-subscription-cli"`. This
  starts a locked-down, ephemeral `codex exec` for each turn.
- Set `cli_auth_credentials_store = "file"` in `~/.codex/config.toml`, then run
  `codex login` again to create the file needed by the native transport.

Both providers leave agent state, context, tools, effects, and sandbox semantics
in dvergr. The CLI path is compatibility isolation, not delegation of the agent
runtime to Codex. Dvergr does not switch paths automatically: replaying a request
after streaming or a tool call has begun could duplicate effects.

The native Codex subscription and Claude Code transports accept user message
content as an ordered vector of `{:type "text" :text "…"}` and
`{:type "image_url" :image_url {:url "data:image/png;base64,…"}}` parts.
Codex sends native Responses image parts; Claude uses one structured stdin
message with its existing native-tool restrictions unchanged. Inline PNG,
JPEG, WebP and GIF data is accepted, with at most sixteen images and 20 MiB of
encoded image URLs per message. This path never fetches URLs or reads local
image paths. The Codex CLI compatibility transport remains text-only. Image
input does not grant computer-control tools or permissions.

### Inspect an image

For an ordinary inspection, call `vision/describe` directly at the detail
you need. This example uses Astra 6.3 on the native Codex subscription.

```clojure
(def opts {:model "codex-astra-6.3@high" :detail "high" :max-tokens 1024
           :prompt "Count the straps and point out any break."})
(vision/describe "pallet.png" opts)
```

For a batch, an expensive inspection or a tight budget, you can compare
estimates in one evaluation before choosing a view. Use the same file and
options for the chosen call.

```clojure
(mapv (fn [detail]
        [detail (vision/estimate "pallet.png" (assoc opts :detail detail))])
      ["low" "high" "original"])
```

The estimate sends nothing and holds no funds. A supported HTTP call reports
`:reservation-microdollars` for one dispatch. A Run with a paying wallet also
sees `:wallet-microdollars` and `:fits-wallet?` before any top-up. An unknown
bound or a direct transport gives nil. A program must name a granted model.
The call still checks its grant and balance. The reservation covers the worst
case, including reasoning. Check `:max-output-tokens` and `:output-limit-source`
to see whether the limit comes from the request or the model.

Native Codex sends an explicit `:max-tokens` as `max_output_tokens` (minimum
16). `vision/describe` defaults to 1,024. An uncapped Codex chat still
reserves the model's full output capacity at list prices. When the provider
cuts an answer short and reports both token counts, Dvergr settles those
counts and discards interrupted tool calls. An uncertain outcome without
final usage still costs the full reservation.

Use a small overview to locate a feature. For fine print, crop that region
at the original pixel scale or inspect the full image when context matters.
Pass a supported `:detail` string on OpenAI and native Codex requests. The
Astra allowance depends on explicit detail. Low and high have smaller
bounds. Automatic and original use the largest. Two crops at the same
detail can have the same reservation and different actual costs. See the
[vision guide](https://developers.openai.com/api/docs/guides/images-vision)
and [Astra pricing](https://developers.openai.com/api/docs/models/gpt-6.3-astra).

### Local transcription

Local Whisper uses `DVERGR_WHISPER_PYTHON` when configured, otherwise `python3`
on the server's PATH. Install faster-whisper in that interpreter's environment,
not merely in an interactive shell environment. Trusted host callers can bind
`dvergr.audio.stt/*python-executable*` for an individual call. The existing
`DVERGR_WHISPER_SCRIPT` and `DVERGR_WHISPER_MODEL` settings select the script
and model; no interpreter is installed automatically.

Never copy `auth.json` into a project or container image. Dvergr injects its
tokens only after validating the exact `https://chatgpt.com` origin, refreshes
expiring tokens in the host process, and persists rotations back to the auth
file with owner-only permissions where the filesystem supports them.

The native route targets the private endpoint used by the open-source Codex
client, not the stable public OpenAI API. Treat it as experimental compatibility
machinery and keep the explicit CLI path available across upgrades.

Official setup references: [Codex CLI](https://learn.chatgpt.com/docs/codex/cli),
[authentication](https://learn.chatgpt.com/docs/auth), and the
[`cli_auth_credentials_store` configuration](https://learn.chatgpt.com/docs/config-file/config-reference#configtoml).

## API keys (env vars)

Keys are read from environment variables (or passed in a config map to the
`register-*!` fns):

```bash
export ANTHROPIC_API_KEY=sk-ant-…     # enables :anthropic
export OPENAI_API_KEY=sk-…            # enables :openai
export FIREWORKS_API_KEY=fw-…         # enables :fireworks
export OPENAI_BASE_URL=https://api.openai.com/v1               # optional
export FIREWORKS_BASE_URL=https://api.fireworks.ai/inference/v1 # optional
```

- **OpenAI and Fireworks keys.** OpenAI reads `OPENAI_API_KEY` /
  `OPENAI_BASE_URL`; Fireworks reads `FIREWORKS_API_KEY` / `FIREWORKS_BASE_URL`,
  and falls back to `OPENAI_API_KEY` when `OPENAI_BASE_URL` points at
  `fireworks.ai` (`fireworks-key` in `model/api/openai.clj`), the
  OpenAI-compatible setup many tools share. In that setup `:openai` registers
  too, with the Fireworks base URL. The Fireworks models are in
  `resources/models.edn`.
- **The model an unpinned agent gets.** `providers/default-spec` picks the
  first registered provider in the order Anthropic, Fireworks, OpenAI, Codex
  subscription, Codex CLI, Claude Code, with that provider's preferred model:
  for Fireworks that is `accounts/fireworks/models/minimax-m3`
  (`preferred-default-model` in `model/providers.clj`). The registry's
  `:defaults` in `resources/models.edn` name `minimax-m3` for compaction, and
  the alias `minimax` also resolves to m3.
- **Claude Code** has **no API key** — it auto-detects by running `claude --version`.
  If the CLI exits 0, `:claude-code` registers and bills against your Claude
  subscription (model pricing is `0`). Reports still price subscription models
  at list price: each one's registry entry names the API model its tokens are
  worth (`:list-price-of`, e.g. `claude-code-sonnet` → `claude-sonnet-5-5`), so a
  subscription run compares with a paid one. Ids name exact models:
  `claude-code-haiku`, `-sonnet` and `-opus` are the 5.5 models,
  `claude-code-sonnet-5-6` and `claude-code-opus-5-6` the 5.6 ones. Where
  tools are text, a stop sequence ends a response that goes on to invent a
  tool's result, and the model's summary of its thinking is kept as the
  message's reasoning. Text calls keep what they write to the prompt cache for an
  hour (dvergr sets `CLAUDE_CODE_PROMPT_CACHE_TTL` for the CLI process, which
  needs Claude Code 2.1.242 or later): see
  [Explicit Claude text execution](runs.md#explicit-claude-text-execution).
- **Codex subscription** has **no API key**. Run `codex login` and choose
  **Sign in with ChatGPT**. For the default file-backed login, dvergr refreshes
  OAuth credentials inside its trusted host boundary and sends dvergr-owned
  history and native tool definitions directly to the ChatGPT Codex Responses
  endpoint. The token is not placed in provider request maps or exposed to SCI.
  A keyring-only login registers `:codex-subscription-cli` as a compatibility
  path. Subscription model pricing is recorded as `0`, while normal plan limits
  still apply.

The subscription endpoint is an upstream Codex compatibility surface rather
than the public OpenAI API. Keep `:codex-subscription-cli` available when
upgrading Codex/dvergr so an upstream wire or authentication change has an
immediate fallback.

Pin an agent to the native subscription model with:

```clojure
:agents {:var {:provider :codex-subscription
               :model "codex-subscription"}}
```

The optional aliases `codex-sol`, `codex-terra`, `codex-luna`,
`codex-sol-6.1`, `codex-luna-6`, `codex-astra-6`, `codex-sol-6.2`,
`codex-astra-6.2` and `codex-astra-6.3` select an explicit
subscription model. To force the compatibility path, use provider and
model `:codex-subscription-cli` / `"codex-subscription-cli"`.

### Provider recipes

| You have | Setup | Provider / bundled model |
|----------|-------|--------------------------|
| Anthropic API account | `ANTHROPIC_API_KEY` | `:anthropic` / `"claude-sonnet-4-6"` |
| Claude Code subscription | Logged-in `claude` on `PATH` | `:claude-code` / `"claude-code-sonnet"` |
| ChatGPT Codex subscription | `codex login` with ChatGPT | `:codex-subscription` / `"codex-subscription"` |
| Keyring-only Codex login | Logged-in `codex` on `PATH` | `:codex-subscription-cli` / `"codex-subscription-cli"` |
| Fireworks account | `FIREWORKS_API_KEY` | `:fireworks` / `"accounts/fireworks/models/minimax-m3"` |
| OpenAI API account | `OPENAI_API_KEY`, plus an OpenAI registry entry | `:openai` / the registered model id |

The built-in registry carries Anthropic, Claude Code, Codex subscription, five
native OpenAI Chat models, and the curated Fireworks registry in
`resources/models.edn`. `OPENAI_API_KEY` can therefore run one of the built-in
OpenAI models immediately. `(registry/refresh-from-models-dev! #{:openai})` is
an opt-in runtime overlay: it can add current models and replace its mapped
limits/rates in this process, but does not rewrite a resource or source file.
Declare a model in `resources/models.edn` when it is a dvergr-maintained
configuration rather than a live overlay.

For a custom or local OpenAI-compatible endpoint, register both its credentials
and at least one model. A credential-free local endpoint still receives an
origin-confined capability, so it cannot accidentally acquire another
provider's authorization header:

```clojure
(require '[dvergr.model.gateway :as gateway])

(providers/register-openai-compatible!
 :ollama
 {:base-url "http://localhost:11434/v1"
  :credentials (gateway/unauthenticated-credentials
                #{"http://localhost:11434"})})

(registry/register-model!
 {:id "qwen3:8b"
  :name "Qwen 3 8B (local)"
  :provider :ollama
  :api-type :openai-chat
  :capabilities #{:tools :streaming :system-prompt}
  :context 32768
  :max-output 8192
  :pricing {:input 0 :output 0}
  :quirks {}})

(chat/quick-chat "Reply with LOCAL_OK" "qwen3:8b")
```

> Provider keys are *not* in `config.local.edn` — they come from the env. Other
> secrets (Telegram, GitHub, …) live in config; see `doc/configuration.md`.

## The model registry — `resources/models.edn`

Edit this file to add/change models without touching source. It's loaded at
startup and is also re-loadable via `(registry/load-models-resource!)`. Shape:

```clojure
{:models
 {"accounts/fireworks/models/minimax-m3"       ; map key = the model :id
  {:name "MiniMax M3"
   :provider :fireworks                         ; must match a provider key
   :api-type :openai-chat
   :capabilities #{:tools :streaming}           ; :tools :vision :thinking :streaming
                                                ; :system-prompt :cache-control :json-mode
   :context 512000                              ; context window (tokens)
   :max-output 16384
   :pricing {:input 0.30 :cache-read 0.06 :output 1.20}  ; $/MTok
   :quirks {}}}                                 ; e.g. :default-top-p, :tool-id-in-every-chunk?

 :aliases  {"minimax" "accounts/fireworks/models/minimax-m3"}  ; short names

 :defaults {:primary-model    "accounts/fireworks/models/minimax-m3"
            :compaction-model "accounts/fireworks/models/minimax-m3"
            :summary-model    "accounts/fireworks/models/gpt-oss-20b"}}
```

**To add a model:** add an entry under `:models` keyed by its provider-side id,
set `:provider` to a registered provider, list `:capabilities`, and (optionally)
an alias. EDN entries merge over the built-in `default-models` (current Claude
Opus/Sonnet/Haiku plus Claude-Code and Codex-subscription models, defined in
`model/registry.clj`).

`(registry/refresh-from-models-dev! #{:anthropic …})` is an opt-in, network call
that overlays live pricing/context from <https://models.dev> into process state
only. It is not a build or release generator and does not persist a downloaded
snapshot. Built-in OpenAI rate fields are a separately documented dated
snapshot in `model/registry.clj`; `resources/models.edn` is a distinct curated
registry.

`(registry/refresh-prices-from-models-dev!)` takes only the prices, for models the
registry already holds. Both refreshes take a model's higher rates for long
prompts too, and keep a declared price that models.dev doesn't list.

**Vision models** carry `:vision` in `:capabilities`. Fireworks Kimi K3 and
GLM 5.3 Flash accept image input. `dvergr.media.vision` (image describe/extract)
selects per-call `:model`, then `DVERGR_VISION_MODEL`, then
`:defaults {:vision-model "…"}` in models.edn, in that order. The bundled default
is `accounts/fireworks/models/kimi-k3`. It works with `FIREWORKS_API_KEY`, or
`OPENAI_API_KEY` plus `OPENAI_BASE_URL=https://api.fireworks.ai/inference/v1`.
Explicit configuration overrides the default. For example, `gpt-5.4-mini` needs
an OpenAI provider with `OPENAI_API_KEY` and an OpenAI endpoint. Missing providers
and known provider/endpoint mismatches fail before HTTP with an actionable error
naming `:vision-model` and `DVERGR_VISION_MODEL`. Unknown custom proxy URLs must
serve the selected model; they cannot be validated locally. `LLM_CALL_MODEL`
defaults to Fireworks `accounts/fireworks/models/minimax-m3`.

Retired ids remain in the registry with `:retired true` and `:successor`.
Alias resolution follows successors and emits one warning naming the retired
id and the resolved id per resolution. Kimi K2.6 and K2.5 resolve to image-capable
Kimi K3, GLM 5.2 to GLM 5.3, and MiniMax M2.7 to MiniMax M3. A provider's 404
"Model not found" error names the resolved model and its source config key
(`:model` for direct calls). `vision/describe` throws on failed, truncated or empty
descriptions so screen intake can report a failure instead of silently dropping
a frame. Provider errors carry `:status` (HTTP status), `:message` (the provider's
message), and `:model` in ex-data, including after retry exhaustion.

Some Fireworks models leak their tool-call envelope into content (Kimi, GLM);
their `:quirks` (`:kimi-tool-id-format?`, `:glm-tool-format?`) turn on the
recovery/scrub in the OpenAI adapter, so you rarely touch them by hand.

## How a model is selected

Per request (`model/chat.clj`), resolution is:

1. `:model` opt is **required** (an id or an alias). Aliases resolve first via
   `registry/resolve-alias`.
2. The id is looked up with `registry/get-model!` — **throws** if absent.
3. Provider = `(:provider opts)` if given, else `(:provider model-def)` from the
   registry entry, then `providers/get-provider!` (throws if that provider isn't
   registered, i.e. no key).
4. Capabilities are checked — e.g. requesting tools on a non-`:tools` model throws.
   `:thinking` and quirk defaults (like Kimi's `top_p`) are applied automatically.

Agents carry `:provider` / `:model` in their config (`config.local.edn :agents`,
materialised into Datahike actor rows). Of the registry's `:defaults`,
`:compaction-model` (an agent's compaction) and `:summary-model` (room
summaries in `orchestration/stats.clj`) are read via `registry/get-default`;
nothing reads `:primary-model`: an unpinned agent's model comes from
`providers/default-spec` (above).

```clojure
:agents {:var {:provider :fireworks
               :model    "accounts/fireworks/models/minimax-m3"
               :tags     #{:secretary}}}
```
