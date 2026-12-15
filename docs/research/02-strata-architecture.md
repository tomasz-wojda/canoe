# Research: Strata Architecture (reverse engineered)

Repository: `repos/strata` (app 0.2.31, engine 0.1.74/0.1.80, MIT). Method: REA evidence classes (see `01-rea-architecture.md`). **O** observed, **D** derived, **I** inferred, **U** unknown.

## 1. Subsystems

| # | Fact | Class | Source |
|---|---|---|---|
| S-01 | Three parts: the app (`app/desktop` Tauri shell + `app/host` Node host and web UI), the Terminal (`strata` CLI, `strata_cli/`, `strata_control/`), and the engine plus server (`engine/` C++/CUDA/HIP/SYCL/Metal, `terminal/serve/` Python server with OpenAI- and Anthropic-compatible API). | O | `strata/AGENTS.md:12-24` |
| S-02 | `app/host` = Node ≥ 24.12 host (`server/*.mjs`, ~100 modules, entry `server/index.mjs`, 3,157 lines) + React 19 / Vite 6 UI (`src/`). No runtime dependencies on the server side. | O | `app/host/package.json:28-48`, `server/index.mjs:36-44` |
| S-03 | Host binds `STRATA_BIND ?? 127.0.0.1`, port `STRATA_PORT ?? 8791`; `--dist` serves the built UI on the same port. | O | `server/index.mjs:118-124` |
| S-04 | Desktop shell: Tauri 2 (Rust) with tray, notifications, updater, single-instance plugins. On Linux a shell process supervises the host and a separate window process; on window crash it falls back to "browser mode" and keeps the host running. | O | `app/desktop/src-tauri/Cargo.toml:22-30`, `src/supervisor.rs:1-18` |
| S-05 | The shell finds a running instance via `~/.strata/app-session.json` (pid, port, token, mode; mode 0600) and checks that the answer on the port is the App Host before reuse. | O | `supervisor.rs:86-160` |
| S-06 | Engine: one CMake project builds CUDA/HIP/CPU backends, C++20, sm_80+ guard, ggml vendored. MoE experts split across VRAM (hot cache), RAM (all experts, CPU computes misses) and SSD (n-gram table); MTP draft tokens verified by the big model. | O | `engine/CMakeLists.txt:1-147`, `docs/HOW_IT_WORKS.md:12-53` |
| S-07 | The engine is not relevant to Canoe: Canoe connects to LM Studio and remote APIs and does not ship an inference engine. | D | `docs/meta-prompt.md:8` |

```mermaid
flowchart TB
  UI["React UI (src/)"] -- "HTTP /api/*, SSE" --> H["Node host (server/*.mjs)"]
  H -- "OpenAI chat SSE" --> W["Python worker serve/ :8095"]
  W --> E["C++ engine"]
  H -- "OpenAI / Anthropic / Responses SSE" --> R["Remote API connections"]
  H -- "probe /v1/models" --> L["LM Studio :1234 / Ollama :11434 / llama.cpp :8080"]
  T["Tauri shell"] -- "spawn + supervise" --> H
  H -- "one-shot JSON stdin/stdout" --> C["strata_control.management"]
```

## 2. Inference routing

| # | Fact | Class | Source |
|---|---|---|---|
| S-10 | Backend preference: (1) Strata worker `http://127.0.0.1:8095/v1` confirmed by `GET /v1/status` with `service: "strata"`, (2) supervised llama.cpp, (3) an identified OpenAI-compatible local server, (4) demo engine only in dev builds. | O | `server/inference.mjs:1-14,94-168` |
| S-11 | Local candidates probed: llama.cpp `:8080/v1`, Ollama `:11434/v1`, **LM Studio `http://127.0.0.1:1234/v1`**; adopted only when `GET /models` lists a chat model. | O | `inference.mjs:24-28,122-141` |
| S-12 | Non-chat models are filtered by regex `/embed|rerank|bge-|e5-|whisper|tts/i`. | O | `inference.mjs:31-36` |
| S-13 | Packaged builds never simulate output; a missing engine is a typed error, not demo text. | O | `inference.mjs:41-52,143-155` |
| S-14 | Stream: POST `{baseUrl}/chat/completions` with `stream: true`, `stream_options.include_usage: true`; parser splits on `\n`, reads `data:` lines, ignores `[DONE]`, emits frames `start`, `reasoning` (`delta.reasoning_content`), `delta` (`delta.content`), `stats`, `done`. | O | `inference.mjs:252-377` |
| S-15 | Speed = output tokens ÷ (now − first token time), never over the whole wall time; TTFT reported separately; `usageSource ∈ {reported, unavailable, demo, estimated}`. | O | `inference.mjs:294-299,369-375`, `model-providers.mjs:36-44` |
| S-16 | Abort: the upstream reader is cancelled when the client leaves (`cancelOnAbort`). | O | `inference.mjs:284` |

## 3. Remote provider connections

| # | Fact | Class | Source |
|---|---|---|---|
| S-20 | Provider catalog with base URL and protocol: OpenAI (`openai-responses`), Anthropic (`anthropic`), DeepSeek `https://api.deepseek.com`, Google Gemini `https://generativelanguage.googleapis.com/v1beta/openai`, Moonshot AI · Kimi `https://api.moonshot.ai/v1`, OpenRouter, Groq, Mistral, xAI, Z.AI, Together, NVIDIA, Qwen and others (all `openai-chat` unless noted). | O | `server/model-providers.mjs:11-32` |
| S-21 | Protocols: `openai-chat`, `openai-responses`, `anthropic`. Connection kinds: `provider` (from catalog, API key required) and `custom` (any base URL, key optional). | O | `model-providers.mjs:33,116-142` |
| S-22 | Base URL validation: http/https only, no credentials, query or fragment, and must not end in `/chat/completions|/responses|/messages|/models`. | O | `model-providers.mjs:46-51` |
| S-23 | Secrets stay on the host: `model-providers.json` written with temp file + rename, mode 0600, and the UI receives `apiKeySet: boolean` instead of the key. A blank key on edit keeps the old key only when base URL and protocol are unchanged. | O | `model-providers.mjs:1,52,99-115,129-131` |
| S-24 | Model discovery: `GET {base}/models` (Anthropic paginated with `limit`, `after_id`, `has_more`), 20 s timeout, maps `context_length`, `max_output_tokens`, vision and reasoning flags; manual model IDs allowed; max 100 models per connection. | O | `model-providers.mjs:134-140,176-193` |
| S-25 | Auth headers: Anthropic `x-api-key` + `anthropic-version: 2023-06-01`; others `Authorization: Bearer`. Redirects are refused (`redirect: 'error'`). | O | `model-providers.mjs:155-165` |
| S-26 | Error mapping hides provider bodies (they can echo secrets): 401/403 → "rejected the credentials", 404 → "could not find endpoint or model", 429 → "rate limited or out of credit", other → "HTTP N". | O | `model-providers.mjs:169-173` |
| S-27 | Payload per protocol: Anthropic `{model, messages, system, max_tokens: 8192, stream}`; Responses `{model, input, instructions, stream, store: false}`; chat `{model, messages:[system?, …], stream}` (+`stream_options.include_usage` for openai, deepseek, openrouter, google, moonshotai). | O | `model-providers.mjs:202-206` |
| S-28 | Stream events: Anthropic `message_start`/`content_block_delta` (`text`, `thinking`)/`message_delta`/`message_stop`; Responses `response.output_text.delta`, `response.reasoning_summary_text.delta`, `response.completed`, `response.incomplete`; chat `choices[0].delta.content|reasoning_content`, `finish_reason`. Buffer limit 4 MiB; 10 min request timeout; early end is an error and partial output is kept. | O | `model-providers.mjs:227-292` |
| S-29 | History sent to API models: last 40 user/assistant rows; images only for `openai-chat` and at most 4. | O | `model-providers.mjs:61-97` |

## 4. Chat persistence, rules and memory

| # | Fact | Class | Source |
|---|---|---|---|
| S-30 | Chats are one JSON file each: `<data>/chats/<id>.json` = `{v:1, rev, savedAt, session}`, plus derived `index.json`; atomic temp+fsync+rename with Windows retry on EPERM/EBUSY; `baseRev` mismatch keeps the displaced copy in `conflicts/` (max 5). | O | `server/chat-store.mjs:1-17,105-179` |
| S-31 | Chat IDs match `/^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/` and exclude Windows device names. | O | `chat-store.mjs:23-24,40` |
| S-32 | Chats are grouped under **workspaces** (a folder path); sidebar lists chats per workspace, pinned first, then by `updatedAt`; actions rename, pin, move, delete, archive (auto-removed after 7 days). | O | `src/app/Sidebar.tsx:131-192`, `src/lib/types.ts:437-444,489-522` |
| S-33 | Session shape: `id, title, createdAt, updatedAt, messages[], workspace, tokensIn, tokensOut, pinned, archived, lastReadAt, preferences{thinking, mode, remoteModel{connectionId, modelId}}`. | O | `types.ts:489-522` |
| S-34 | Message shape: `id, role, content, at, reasoning, tokens, tps, promptTps, durationMs, ttftMs, model, remoteModel, usageSource, error, errorCode, errorDetail, inputTokens, contextUsed`. | O | `types.ts:331-387` |
| S-35 | User rules ("Your rules") = one global `AGENTS.md` file (max 64 KiB) prepended as `The person you are helping set these rules for every answer:\n<text>`; empty rules add nothing; saves carry a revision hash and conflicting saves get 409. | O | `server/user-rules.mjs:1-67` |
| S-36 | No per-project meta-prompt concept exists in Strata; the closest are global rules (S-35), skills (per workspace via `onlyIn`), and per-chat preferences. | D | S-32..S-35, `types.ts:524-542` |
| S-37 | Optional cognitive memory: `node:sqlite` with WAL, FTS5 + 256-dim int8 hashed embeddings, RRF fusion, scope `workspace|global`. | O | `server/cognitive-memory.mjs:1-236` |
| S-38 | Host state: one `state.json` under `~/.strata/data` (fallback `./.strata`), shallow-merged defaults. | O | `server/store.mjs:15-61` |

## 5. UI structure

| # | Fact | Class | Source |
|---|---|---|---|
| S-40 | Screens: Chat, Models, ModelRun, Monitor, Serving, Settings, Setup, Skills, Tasks, Tuning. | O | `src/screens/` listing |
| S-41 | Sidebar: New chat, workspace groups, search, engine chip (model name + state `Ready/Loading/Reading prompt/Thinking/Generating/Error`), Tasks, Monitor, More menu. | O | `Sidebar.tsx:110-186` |
| S-42 | Chat model picker lists local instances, downloaded local models and every API connection's models; "Manage API models" opens Settings → Models. | O | `src/components/ChatModelPicker.tsx:14-101` |
| S-43 | Settings panels: Appearance, Models (API connections), Context and memory, Tools, Storage, About; searchable fields with label, hint, aliases, advanced flag. | O | `src/screens/Settings.tsx:27-75` |
| S-44 | Settings → Models editor: kind (API provider / Custom model API), provider select, display name, base URL, protocol, reasoning format, API key (password field, "Saved on the host, never in browser storage"), "Fetch available models", filter, checkbox selection, manual model ID, Apply, Remove. | O | `src/components/SettingsModels.tsx:106-172` |
| S-45 | Monitor: model state badge, progress bar, metric cards (Speed decode/prefill, GPU load, VRAM, GPU temp, power, PCIe), sparklines, request table, readings strip; every reading labeled `Measured`/`Estimated`/`Illustrative`/`Unavailable`. Polls `/api/monitor` every 10 s while visible. | O | `src/screens/Monitor.tsx:24-200` |
| S-46 | Monitor data shape: `phase`, `prompt{done,total,pct}`, `outputTps`, `promptTps`, `queue{running,waiting}`, `context{usedTokens,maxTokens}`, `hardware{gpuLoad,vramUsedGb,ramUsedGb,cpuLoad,…}`, `history[]`, `requests[]`, `totals{requests,tokensIn,tokensOut,avgTps,ttftMs,since}`. | O | `src/lib/types.ts:207-329` |
| S-47 | Host sensor fallback (nvidia-smi, amdgpu sysfs, Windows GPU counters) fills values the engine does not report; missing sensors stay null, never invented. | O | `server/monitor-dashboard.mjs:2-23` |

## 6. Management and safety patterns

| # | Fact | Class | Source |
|---|---|---|---|
| S-50 | Python worker accepts several API keys, checks Host against DNS rebinding (IPs, `localhost`, `*.localhost`, allowed names pass). | O | `terminal/serve/server_parts/http_api.py:146-220` |
| S-60 | Management bridge = one-shot process IPC: one JSON object on stdin → one on stdout, 64 KiB input limit, `schema_version: 1`, exact `params` keys, unknown fields rejected. Mutations use **plan → execute** with preconditions (`if_profile_revision`, `if_owner_id`, `if_instance_id`); stale reviews are refused; interrupted mutations are "uncertain" until status is re-read. | O | `docs/MANAGEMENT_PROTOCOL.md:3-62` |
| S-61 | Host never builds shell command strings from browser content. | O | `MANAGEMENT_PROTOCOL.md:66` |

## 7. Transfer to Canoe

| Strata pattern | Canoe decision input |
|---|---|
| S-11 LM Studio at `:1234/v1` | Default seeded connection "LM Studio (local)". |
| S-20/S-21 catalog + protocols | Same three protocols; catalog subset: LM Studio, OpenAI, Anthropic, Google Gemini, DeepSeek, Moonshot Kimi, OpenRouter, Custom. |
| S-23 secret handling | Keys never sent to browser; `apiKeySet` flag only. |
| S-14/S-28 stream parsing | One Groovy adapter per protocol, frames `start/reasoning/delta/usage/done/error`. |
| S-15 speed rules | Request log stores TTFT, decode tok/s, duration, usage source. |
| S-30 atomic writes + revision | SQLite transactions with `rev` column for optimistic concurrency on prompts and settings. |
| S-35 global rules | Profile system prompt; extended by project meta-prompts (new). |
| S-45/S-46 monitor | Dashboard tab with labeled readings. |
| S-60 plan → execute | LM Studio load/unload/server start/stop with a review step. |

## Summary (STE)

Strata is a local AI app with a Node host, a React page, a Tauri shell and its own engine. The host sends chats to its own engine, to a local server such as LM Studio, or to a remote API. API keys stay on the host. Chats are saved as one file each with safe writes. The Monitor shows speed, memory and requests, and labels each value as measured or unavailable. Model changes use a plan step and an apply step. Canoe takes these patterns but not the engine.

**Remaining 20% (not STE100):** product, file, protocol and field names; the words "host", "shell", "engine", "endpoint", "sparkline", "telemetry" and "rebinding"; the tables and the diagram.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
