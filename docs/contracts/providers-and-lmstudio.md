# Contract: Outbound LLM Protocols, Secret Vault & LM Studio CLI Bridge

**Status**: Approved (`MODE: PLAN`) | **Date**: 2026-12-14 | **Spec**: [specification.md](../specification.md)

---

## 1. Built-In Provider Preset Catalog (`ProviderCatalog`)

| Preset Key | Display Name | Default Base URL | Protocol | Default Reasoning Format | Pre-Suggested Quick-Add Model IDs |
|---|---|---|---|---|---|
| `lmstudio` | `LM Studio (Local)` | `http://127.0.0.1:1234/v1` | `openai-chat` | `auto` | Auto-discovered from `GET /v1/models` and `lms ps --json` |
| `google` | `Google Gemini` | `https://generativelanguage.googleapis.com/v1beta/openai` | `openai-chat` | `effort` | `gemini-2.5-pro`, `gemini-2.5-flash`, `gemini-2.5-flash-lite` |
| `openai` | `OpenAI` | `https://api.openai.com/v1` | `openai-responses` | `effort` | `gpt-4.1`, `gpt-4.1-mini`, `o3`, `o4-mini` |
| `anthropic` | `Anthropic` | `https://api.anthropic.com/v1` | `anthropic` | `default` | `claude-sonnet-4-5`, `claude-opus-4-5`, `claude-haiku-3-5` |
| `moonshotai` | `Moonshot AI · Kimi` | `https://api.moonshot.ai/v1` | `openai-chat` | `auto` | **`kimi-k3.1-pro`**, `kimi-k2-0905-preview`, `moonshot-v1-128k` |
| `deepseek` | `DeepSeek` | `https://api.deepseek.com` | `openai-chat` | `deepseek` | `deepseek-chat`, `deepseek-reasoner` |
| `openrouter` | `OpenRouter` | `https://openrouter.ai/api/v1` | `openai-chat` | `openrouter` | `openai/gpt-4.1`, `anthropic/claude-sonnet-4-5`, `moonshotai/kimi-k3.1-pro` |
| `custom` | `Custom OpenAI-Compatible` | *(user-supplied)* | `openai-chat` | `auto` | *(discovered or user-entered, e.g., Ollama `:11434/v1`, llama.cpp `:8080/v1`)* |

### Base URL Normalization Rules
1. Scheme MUST be `http` or `https`.
2. URL MUST NOT contain embedded userinfo (`user:pass@`), query parameters (`?...`), or fragment (`#...`).
3. URL MUST NOT end with `/chat/completions`, `/responses`, `/messages`, or `/models` (rejected with a plain instruction to enter the base prefix only, e.g., `.../v1`).
4. Trailing `/` characters are stripped before storage.

### Non-Chat Model Filter (Discovery Default)
During model discovery on OpenAI-compatible servers, model IDs matching `(?i)(embed|rerank|(^|[/:_-])bge-|(^|[/:_-])e5-|whisper|(^|[/:_-])tts)` are flagged non-chat and excluded from default selection (`Strata S-12`).

---

## 2. Three Outbound Wire Protocol Adapters (`ProviderGateway`)

All outbound calls use `java.net.http.HttpClient` configured with `followRedirects(HttpClient.Redirect.NEVER)`, `connectTimeout(10 s)`, discovery read timeout `20 s`, and streaming turn deadline `10 minutes`. Inbound SSE line buffering caps single-event accumulation at `4 MiB`.

Discovery accepts up to 8 MiB of JSON. A turn accepts up to 4,194,304 characters of combined answer and reasoning. Stop cancels a pending HTTP request or closes the live body. A user stop saves partial output as cancelled. A deadline or malformed stream records an error. OpenAI Chat requires a finish reason or `[DONE]`, Responses requires `response.completed`, and Anthropic requires `message_stop`. Responses marked incomplete retain partial text with an error. A terminal event ends reading even when the connection stays open.

### 2.1 Protocol 1: `openai-chat` (LM Studio, Google Gemini, Moonshot Kimi, DeepSeek, OpenRouter, Custom)
- **Headers**: `Content-Type: application/json`, plus `Authorization: Bearer <apiKey>` when `apiKey` is non-empty.
- **Discovery**: `GET {baseUrl}/models` -> expects JSON `{ data: [ { id, ... } ] }`.
- **Streaming Endpoint**: `POST {baseUrl}/chat/completions`
- **Request JSON Shape**:
  - `model`: `<model_id>`
  - `stream`: `true`
  - `stream_options`: `{ "include_usage": true }` (included for `openai`, `google`, `moonshotai`, `deepseek`, `openrouter`, and `lmstudio`; retried without `stream_options` only if a custom server rejects unknown field with HTTP `400`)
  - `messages`: optional `{ "role": "system", "content": "<effectivePrompt>" }` (omitted if empty), followed by up to 40 prior `user`/`assistant` turns, followed by current `user` turn
  - Optional project sampling overrides (`temperature`, `top_p`, `max_tokens`)
  - Optional reasoning controls when `thinking_effort != 'auto'`:
    - `reasoning_format == 'deepseek'`: `"thinking": { "type": "enabled" | "disabled" }`
    - `reasoning_format == 'openrouter'`: `"reasoning": { "effort": "low" | "medium" | "high" }`
    - `reasoning_format == 'effort'`: `"reasoning_effort": "low" | "medium" | "high"`
- **Stream Parsing**:
  - `data: [DONE]` marks normal stream completion.
  - `choices[0].delta.reasoning_content` or `choices[0].delta.reasoning` -> emits `LlmStreamFrame(kind='reasoning')`.
  - `choices[0].delta.content` or `choices[0].delta.refusal` -> emits `LlmStreamFrame(kind='delta')`.
  - `usage.prompt_tokens`, `usage.completion_tokens`, `usage.prompt_tokens_details.cached_tokens` -> updates `reported` token counters.
  - `timings.prompt_per_second`, `timings.predicted_per_second` (when sent by LM Studio / llama.cpp) -> records `prefill_tps` and engine `decode_tps`.
  - `choices[0].finish_reason` -> marks stream finished (`stop`, `length`, etc.).

### 2.2 Protocol 2: `openai-responses` (OpenAI `/v1/responses`)
- **Headers**: `Content-Type: application/json`, `Authorization: Bearer <apiKey>`.
- **Discovery**: `GET {baseUrl}/models`.
- **Streaming Endpoint**: `POST {baseUrl}/responses`
- **Request JSON Shape**: `model`, `input` (array of `{role, content}` user/assistant turns), `instructions` (effective system prompt, omitted when blank), `stream: true`, `store: false`, plus optional `reasoning: { effort }` when `thinking_effort` is `low|medium|high`.
- **Stream Parsing**:
  - `type == "response.reasoning_summary_text.delta"` -> `reasoning` frame (`delta`).
  - `type in ["response.output_text.delta", "response.refusal.delta"]` -> `delta` frame (`delta`).
  - `type == "response.completed"` -> extracts `response.usage.input_tokens` and `response.usage.output_tokens`, marks stream finished.
  - `type in ["error", "response.failed", "response.incomplete"]` -> preserves partial output and records protocol error.

### 2.3 Protocol 3: `anthropic` (Anthropic `/v1/messages`)
- **Headers**: `Content-Type: application/json`, `anthropic-version: 2023-06-01`, `x-api-key: <apiKey>`.
- **Discovery**: `GET {baseUrl}/models?limit=100` (iterating cursor `after_id=<last_id>` while `has_more == true`, up to 20 pages).
- **Streaming Endpoint**: `POST {baseUrl}/messages`
- **Request JSON Shape**: `model`, `max_tokens` (project override or `8192`), `messages` (`user`/`assistant` turns), optional `system` (omitted when blank), `stream: true`, plus optional `thinking: { type: "enabled", budget_tokens: N }` when user selects `low` (`2048`), `medium` (`4096`), or `high` (`8192`) thinking on a reasoning-capable Claude model.
- **Stream Parsing**:
  - `type == "message_start"` -> extracts `message.usage.input_tokens`.
  - `type == "content_block_delta"` -> `delta.text` emits `delta` frame; `delta.thinking` emits `reasoning` frame.
  - `type == "message_delta"` -> updates `usage.output_tokens` and `delta.stop_reason`.
  - `type == "message_stop"` -> marks stream finished.

### 2.4 Sanitized Error Mapping (Credential Echo Prevention)
Upstream non-2xx HTTP error response bodies MUST be drained/closed and NEVER echoed verbatim to HTML or logs:
- `401` / `403` -> `auth_error`: `"The provider rejected the API credentials. Verify the API key."`
- `404` -> `not_found`: `"The provider endpoint or model ID was not found. Check Base URL and Model ID."`
- `429` -> `rate_limited`: `"The provider rate-limited the request or quota is exhausted."`
- `400` / `422` -> `invalid_request`: `"The provider rejected the request parameters (HTTP <code>)."`
- `5xx` -> `upstream_error`: `"The provider returned server error HTTP <code>."`
- Connect/timeout -> `unreachable`: `"Could not reach the model endpoint. Verify the address and server status."`

---

## 3. Host Secret Vault Contract (`SecretVault`)

1. Storage file: `.canoe/secrets/providers.secrets.json`, UTF-8 JSON `{ "version": 1, "keys": { "<credential_ref>": "<secret>" } }`.
2. Permissions applied on directory and file creation/rename:
   - POSIX (`PosixFileAttributeView`): directory `rwx------` (`0700`), file `rw-------` (`0600`).
   - Windows (`AclFileAttributeView`): replaces DACL with a single `ALLOW` ACE for `Files.getOwner(path)` (`UserPrincipal`) granting full file access, clearing inherited group entries (best-effort wrapped with warning log if filesystem lacks ACL support).
3. Canoe writes new keys to fresh vault entries before committing the destination, model list and credential reference together in SQLite. An unsuccessful edit leaves the previous reference in place. Cleanup removes superseded or rejected entries. A process crash or failed cleanup can leave an unreferenced entry in the private vault.
4. Update semantics on `ProviderService.saveConnection(...)`:
   - `clearKey == true` -> disconnects the credential and retires the old vault entry.
   - Non-blank `apiKey` (validated free of `\r` or `\n`, max `4096` chars) -> writes updated secret.
   - Blank `apiKey` on existing connection -> retains existing secret **if and only if** `existing.base_url == new.base_url` AND `existing.protocol == new.protocol`; if either changed, deletes old secret and requires a new key for `catalog_provider` connections.

---

## 4. LM Studio CLI & REST Bridge Contract (`LmStudioCli`, `LmStudioRestClient`)

### 4.1 Executable Discovery Order (`PlatformPaths.resolveLmsBinary()`)
1. Explicit env var `CANOE_LMS_BIN` (verified `isFile()`).
2. Windows default `%USERPROFILE%\.lmstudio\bin\lms.exe`, or `C:\software\LM Studio\resources\app\.webpack\lms.exe`.
3. POSIX default `~/.lmstudio/bin/lms`.
4. `PATH` lookup (`lms.exe` on Windows, `lms` on POSIX).
If none exists, `lmsAvailable = false`; HTTP `/v1` inference and `/api/v0/models` inspection continue to work while CLI launch buttons render disabled with an explanatory badge.

### 4.2 Bounded `ProcessBuilder` Operations (Zero Shell Usage)

| Operation | Exact `ProcessBuilder` Argv List | Timeout | Output Limit | Notes |
|---|---|---|---|---|
| Server status | `[lmsBin, 'server', 'status', '--json']` | `5 s` | `64 KiB` | Parses `{ running: boolean, port?: number }`. |
| Server start | `[lmsBin, 'server', 'start', '--port', String.valueOf(port)]` | `15 s` | `64 KiB` | Port validated `1024..65535`. |
| Server stop | `[lmsBin, 'server', 'stop']` | `15 s` | `64 KiB` | Stops local LM Studio HTTP server. |
| Disk inventory | `[lmsBin, 'ls', '--llm', '--json']` | `10 s` | `2 MiB` | Lists downloaded LLM variants on disk. |
| Loaded models | `[lmsBin, 'ps', '--json']` | `5 s` | `256 KiB` | Lists resident loaded models and identifiers. |
| Estimate load (Plan) | `[lmsBin, 'load', modelKey, '--estimate-only', ...validatedFlags]` | `15 s` | `128 KiB` | Read-only preflight; creates 90 s single-use `LoadReview`. |
| Execute load | `[lmsBin, 'load', modelKey, '-y', ...validatedFlags]` | `180 s` | `256 KiB` | Guarded by single-flight `AtomicBoolean` lock. |
| Unload one | `[lmsBin, 'unload', identifier]` | `20 s` | `64 KiB` | `identifier` validated `^[A-Za-z0-9._:/-]{1,160}$` (no leading `-`). |
| Unload all | `[lmsBin, 'unload', '--all']` | `20 s` | `64 KiB` | Unloads all resident models. |

### 4.3 Validated Launch Flags (`...validatedFlags`)
- `modelKey`: MUST match `^[A-Za-z0-9][A-Za-z0-9._:/@-]{0,255}$` (no leading `-`, preventing option injection).
- `contextLength` (`4096..262144`): adds `['-c', String.valueOf(contextLength)]`.
- `gpuOffload`: `'max'`, `'off'`, or decimal `'0.05'..'1.00'` -> adds `['--gpu', gpuOffload]`; `'auto'` -> omits `--gpu`.
- `parallel` (`1..16`): adds `['--parallel', String.valueOf(parallel)]`.
- `ttlSeconds` (`60..86400`): adds `['--ttl', String.valueOf(ttlSeconds)]` when enabled.
- `speculativeDraftMtp == true`: adds `['--speculative-draft-mtp']`.
- `identifier` (optional, `^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`): adds `['--identifier', identifier]`.

### 4.4 LM Studio Native Metadata Enrichment
When `http://127.0.0.1:1234` is reachable, `LmStudioRestClient` also queries `GET http://127.0.0.1:1234/api/v0/models` (`1.5 s` timeout) to enrich models with `arch`, `quantization`, `max_context_length`, `loaded_context_length`, and `state` (`loaded` vs `not-loaded`), falling back gracefully to `GET /v1/models` if `/api/v0/models` returns `404`.

## Summary (STE)

This contract specifies all external connections from Canoe to local and cloud LLMs. Eight built-in presets cover LM Studio, Google Gemini, OpenAI, Anthropic, Moonshot Kimi with `kimi-k3.1-pro`, DeepSeek, OpenRouter and custom servers through three streaming protocols. A private host file holds API keys, while the HTTP client blocks redirects and drops upstream error bodies. All `lms` command calls use strict argument lists, regex checks, output limits and timeouts.

**Remaining 20% (not STE100):** product, protocol, endpoint, flag and regex names; the words "normalization", "pagination", "preflight" and "redacted"; the tables.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
