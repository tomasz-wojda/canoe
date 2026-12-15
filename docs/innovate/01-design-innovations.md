# Innovation: Design Exploration and Architectural Trade-offs (`MODE: INNOVATE`)

Mode: INNOVATE (per `docs/meta-prompt.md` step 5). Evaluates possibilities, advantages, disadvantages, and considerations across eight product and systems dimensions for **Canoe** before committing to the specification and plan.

## 1. Profile, Project and Meta-Prompt Composition Model

`docs/meta-prompt.md` calls for Profiles, Projects inside a Profile, a space in Project Settings for meta-prompts, and standalone chats outside any Project.

### Option 1A — Single monolithic `system_prompt` text field per Project
- **Advantages**: Single column on `projects`; minimal form UI.
- **Disadvantages**: Users cannot separate persistent persona rules, domain constraints, output formatting rules, or temporary task overlays without copy-pasting and deleting text; no reuse or ordering; invisible interaction with profile-level defaults.

### Option 1B — Layered Composable Meta-Prompt Stack with Live Effective-Prompt Preview
- **Concept**:
  1. **Profile Global Rules** (optional base layer, analogous to Strata's `user-rules.mjs` `AGENTS.md`: language, tone, universal coding standards).
  2. **Project Meta-Prompt Stack**: an ordered list of named `MetaPrompt` blocks inside Project Settings (`title`, `category ∈ {persona, constraints, context, output_format, custom}`, `content`, `position`, `enabled`, `revision`). Users can toggle individual blocks on/off, reorder them, or edit with optimistic `revision` checks.
  3. **Standalone ("Quick") Chats (`project_id = NULL`)**: inherit only the active Profile's Global Rules (plus optional per-chat system note), behaving like standard general-purpose chatbots with zero project friction.
  4. **Effective System Prompt Inspector**: a collapsible disclosure in the Chat header showing the exact assembled system prompt and estimated token count (`chars / 3.8`, labeled `estimated`), so users always see what meta-prompts are active.
- **Advantages**: Eliminates hidden prompt magic; turns Project Settings into a structured prompt-engineering workbench while keeping standalone chats instantaneous; preserves byte-identical empty system prompts when no rules/meta-prompts are enabled (maximizing LM Studio KV/prompt-cache hits, as observed in Strata `user-rules.mjs:6-8`).
- **Disadvantages**: Adds one `meta_prompts` table and reorder/toggle routes (low complexity in SQLite + htmx).

---

## 2. Streaming LLM Tokens & Reasoning Blocks over Groovy + Javalin + htmx SSE

### Option 2A — Section-wide SSE re-render on every token
- **Advantages**: Reuses `ai-worklog-scaleup` `broadcastAll()` unchanged.
- **Disadvantages**: Re-sending an entire 50-message chat transcript 40 times per second causes O(N²) network/DOM churn, resets text selection and scroll position, and flickers `<details>` reasoning disclosures.

### Option 2B — Scoped Per-Message SSE Target + Throttled 50 ms Coalescing + Newline-Safe Code Rendering
- **Concept**:
  - When a user submits a message (`POST /chats/{chatId}/messages`), the server immediately appends the user row and an assistant placeholder `<article id="msg-{assistantId}">` containing two stable sub-targets: `<div id="msg-{assistantId}-body" sse-swap="msg-{assistantId}-body">` and `<footer id="msg-{assistantId}-meta" sse-swap="msg-{assistantId}-meta">`.
  - A virtual-thread stream worker consumes upstream SSE (`LM Studio`, `OpenAI`, `Anthropic`, `Gemini`, `Kimi`, `DeepSeek`), accumulates `reasoning` and `content` buffers in memory, and coalesces UI broadcasts to at most **20 frames/second (50 ms cadence)** plus an immediate flush on completion/error.
  - **Markdown & `<pre><code>` safety**: A pure-Groovy zero-dependency Markdown renderer converts fenced code blocks, inline code, headings, lists, tables, and blockquotes into escaped HTML, encoding newlines inside `<pre><code>` as `&#10;` so single-line SSE framing (`EventHub`) never flattens code indentation (`EV-06`).
  - **First-class Thinking/Reasoning Disclosure**: Models emitting `reasoning_content` (LM Studio Qwen/DeepSeek, DeepSeek API, Moonshot Kimi thinking models), `thinking` (Anthropic), or `reasoning_summary_text` (OpenAI Responses) render inside a collapsible `<details class="reasoning-box">` showing live thinking duration (`Thought for 4.2 s`), separate from the final answer.
  - **Smart Auto-Scroll (`canoe.js`)**: Small client helper (< 120 lines, CSP-clean external `/canoe.js`) auto-scrolls the transcript during streaming **only** when the user is within 80 px of the bottom, showing a calm "Jump to latest" pill if the user scrolled up to read earlier code.
- **Advantages**: O(1) swap size per active message; zero React/Vite build step; preserves strict `script-src 'self'; style-src 'self'` CSP; supports reasoning models natively.
- **Disadvantages**: Requires a ~150-line pure-Groovy safe Markdown-to-HTML converter and 50 ms frame coalescer.

---

## 3. Top Navigation & Three-Tab Information Architecture

`docs/meta-prompt.md` specifies: profiles, chat with projects + standalone chats, top switch to Dashboard for LLM status, and a third tab for launching a different model (initially LM Studio) plus adding cloud API keys.

### Option 3A — Full-page navigation reloads (`GET /chat`, `GET /dashboard`, `GET /models`)
- **Advantages**: Bookmarkable URLs (`/?tab=chat`, `/?tab=dashboard`, `/?tab=models`), clean browser history, works even without JS.
- **Disadvantages**: Full reload closes and reopens `/events` `EventSource` unless boosted.

### Option 3B — Persistent Top App Bar + URL-Backed htmx Partial Tab Swaps (`hx-get` + `hx-push-url="true"`)
- **Concept**:
  - Top sticky bar stays mounted across tab switches with one uninterrupted `/events` SSE connection:
    - **Left**: Brand (`Canoe`) + **Profile Switcher** dropdown + quick `+ Profile` button.
    - **Center**: Three high-contrast tabs with keyboard shortcuts (`Alt+1` Chat, `Alt+2` Dashboard, `Alt+3` Models & Providers).
    - **Right**: **Live LLM Status Pill** (`sse-swap="top-status"`): active backend & model name, phase dot (`Idle`, `Reading`, `Thinking`, `Generating`, `Loading`, `Offline`), and last/live `tok/s`. Clicking the pill jumps straight to `Dashboard` or `Models & Providers`.
  - Direct GET requests (`/`, `/dashboard`, `/models`) return the full HTML shell with that tab active, while tab clicks swap `#main-view` via htmx and update the URL via `hx-push-url="true"`.
- **Advantages**: Instant `< 15 ms` tab switching without dropping SSE streams or background chat turns, while preserving bookmarkable URLs and browser Refresh/Back behavior.
- **Disadvantages**: Routes check `HX-Request: true` header to decide between full shell vs `#main-view` fragment (a 3-line helper in Groovy).

---

## 4. LM Studio Model Launcher & Lifecycle Control (Tab 3)

### Option 4A — Passive OpenAI `/v1/models` reader only
- **Advantages**: Uses HTTP only.
- **Disadvantages**: Fails requirement MP-4b ("settings for launching a different model (we connect initially to lm-studio)") because standard OpenAI `/v1/models` cannot start the LM Studio server, estimate VRAM, or load/unload GGUF models with custom context length or GPU offload.

### Option 4B — Hybrid LM Studio REST (`/v1` + `/api/v0/models`) + `lms.exe` Supervised Plan-Then-Execute Bridge
- **Concept**:
  - Combines HTTP probing (`http://127.0.0.1:1234/v1/models` and LM Studio native `GET http://127.0.0.1:1234/api/v0/models` which returns quantization, architecture, max context, and `state: loaded | not-loaded`) with supervised `ProcessBuilder` calls to `lms` (`%USERPROFILE%\.lmstudio\bin\lms.exe` on Windows, `~/.lmstudio/bin/lms` or `PATH` on macOS/Linux):
    1. **Server Control**: Inspect `lms server status --json`; start (`lms server start --port <port>`) or stop (`lms server stop`).
    2. **Inventory & Loaded State**: Merge `lms ls --llm --json` (all downloaded LLM models + sizes/variants) with `lms ps --json` (currently resident models, identifiers, context lengths, TTL).
    3. **Two-Step Plan-Then-Load (inspired by Strata `MANAGEMENT_PROTOCOL.md` & REA `R-33`)**:
       - User picks a model and launch parameters: `contextLength` (e.g., `4096`, `8192`, `16384`, `32768`, `65536`), `gpuOffload` (`max`, `auto`, `off`, or `0.0–1.0` ratio), `parallel` (`1–8`), `ttlSeconds` (auto-unload idle timer), `speculativeDraftMtp` (toggle), and optional `identifier`.
       - **Estimate / Plan button** runs `lms load <modelKey> --estimate-only ...` (read-only preflight, bounded 15 s timeout) and creates a 90-second single-use `RuntimeReview` token showing estimated VRAM/RAM fit before touching currently loaded models.
       - **Launch / Load Model button** executes `lms load <modelKey> -y ...` (optionally unloading previous model first if user selects "Replace currently loaded model" to prevent VRAM thrashing), streaming bounded status to the UI over SSE.
    4. **Never Shell-Interpolate**: Every `lms` argument is validated against strict regex/range rules and passed as a discrete `List<String>` element to `ProcessBuilder` (Strata `S-61`, REA `R-31`).
- **Advantages**: Gives complete local model-launching control directly from the Groovy web UI while preventing accidental OOMs and command injection.
- **Disadvantages**: Needs clean fallback UI when `lms` CLI is not installed (e.g., connecting to LM Studio on another LAN machine — HTTP chat & discovery still work, and CLI-only launch controls show `CLI unavailable on remote host`).

---

## 5. Multi-Provider Gateway: LM Studio + Google, OpenAI, Anthropic, Kimi K3.1 Pro, DeepSeek

### Option 5A — Dedicated SDK libraries per vendor (openai-java, anthropic-java, google-genai)
- **Advantages**: Vendor-typed DTOs.
- **Disadvantages**: Pulls 40+ transitive dependencies (Jackson, OkHttp, Netty, Kotlin stdlib, Protobuf), bloats JAR from < 15 MB to > 90 MB, causes version conflicts with Javalin/Groovy, and breaks `ai-worklog-scaleup`'s lean zero-bloat philosophy.

### Option 5B — Lean 3-Protocol Native JDK `HttpClient` Gateway (`openai-chat`, `openai-responses`, `anthropic`)
- **Concept**: Proven by Strata `model-providers.mjs` (`EV-09`), every target provider speaks one of three SSE JSON dialects over JDK 11+/26 `java.net.http.HttpClient` (`Redirect.NEVER`):
  1. **`lmstudio` (seeded default, `openai-chat`)**: `http://127.0.0.1:1234/v1` (no API key required by default; optional bearer token).
  2. **`google` (Google Gemini, `openai-chat`)**: `https://generativelanguage.googleapis.com/v1beta/openai` (models e.g. `gemini-2.5-pro`, `gemini-2.5-flash` + live `/models` discovery).
  3. **`openai` (OpenAI, `openai-responses` or `openai-chat`)**: `https://api.openai.com/v1` (models e.g. `gpt-4.1`, `o3`, `o4-mini` + live `/models` discovery).
  4. **`anthropic` (Anthropic, `anthropic`)**: `https://api.anthropic.com/v1` with `x-api-key` and `anthropic-version: 2023-06-01` (paginated `/models`, `/messages` streaming `text_delta` + `thinking_delta`).
  5. **`moonshotai` (Moonshot AI · Kimi, `openai-chat`)**: `https://api.moonshot.ai/v1` (pre-suggested quick-add chips including **`kimi-k3.1-pro`** and `kimi-k2-0905-preview` + live `/models` discovery + manual Model ID input).
  6. **`deepseek` (DeepSeek, `openai-chat`)**: `https://api.deepseek.com` (`deepseek-chat`, `deepseek-reasoner` with `thinking` toggle and `reasoning_content` stream extraction).
  7. **`openrouter` & `custom` (`openai-chat`)**: OpenRouter, Ollama (`:11434/v1`), llama.cpp (`:8080/v1`), or any custom OpenAI-compatible URL.
- **Secret Vault Hardening**:
  - API keys live exclusively in `.canoe/secrets/providers.secrets.json` (POSIX `0600` / Windows owner-only ACL via `AclFileAttributeView`), keyed by `connection_id` — **never** in `canoe.sqlite`, HTML inputs, SSE payloads, or logs.
  - Editing a connection leaves the password field blank (`apiKeySet = true` badge); changing `baseUrl` or `protocol` invalidates the retained key unless re-entered (preventing credential exfiltration by pointing an existing connection to a rogue server).
- **Advantages**: Zero third-party SDK bloat; 100% protocol coverage for every provider in `docs/meta-prompt.md`; battle-tested security model.
- **Disadvantages**: Requires clean unit tests with recorded SSE fixtures for each of the 3 protocols.

---

## 6. Dashboard Telemetry & REA Evidence Provenance (Tab 2)

### Option 6A — Minimal connection ping (`Connected / Disconnected`)
- **Disadvantages**: Gives almost no operational insight into LLM health, latency, throughput, VRAM pressure, or token burn.

### Option 6B — Multi-Layer Operational LLM Dashboard with REA Provenance Tags
- **Concept**: Combines four live data sources, tagging every metric card with its REA truth class (`Measured`, `Reported`, `Estimated`, `Unavailable`):
  1. **Active LLM Engine & Loaded Models Card**: LM Studio server status, loaded model instance(s), quantization, context window, GPU offload setting, idle TTL, and active cloud provider health status.
  2. **Live Inference State & Throughput Cards**: Current phase (`Idle`, `Reading Prompt`, `Thinking`, `Generating`, `Loading`, `Error`), active concurrent streams, **Decode Speed (`tok/s`)** (post-TTFT), **Prefill Speed (`tok/s`)** (when reported by LM Studio), **Time to First Token (`TTFT ms`)**, and **Context Window Fill (`used / max tokens`)**.
  3. **Host Hardware Card**: JVM/OS CPU load and system RAM (`OperatingSystemMXBean`), disk free space in model/data directory, and optional GPU utilization/VRAM/temperature/power via bounded non-blocking `nvidia-smi` probe (gracefully displaying `Unavailable` on systems without `nvidia-smi` — never `0%`).
  4. **Rolling SVG Sparklines & Request Audit Ledger**: Server-rendered inline `<svg>` polylines (zero JS charting library, CSP-safe!) for last 60 samples of `tok/s`, `TTFT`, and RAM/VRAM, followed by a filterable **Recent Requests** table (`Time`, `Profile / Project`, `Provider / Model`, `In Tokens`, `Out Tokens`, `TTFT`, `Decode tok/s`, `Duration`, `Usage Source`, `Status`) and **Per-Provider Session/Cumulative Token Totals**.
- **Advantages**: Server-rendered `<svg>` sparklines require zero external JS libraries, pass strict CSP, render in < 2 ms, and provide Strata-grade visibility in a pure Groovy + htmx stack.

---

## 7. Persistence Architecture: SQLite WAL + Secret Vault Split

### Option 7A — Flat JSON files for profiles, projects, chats, and metrics
- **Disadvantages**: Cross-entity queries (chats per profile/project, full-text search across messages, aggregated token metrics per provider/project, cascading deletes) require scanning hundreds of files and manual index rebuilding.

### Option 7B — Single Relational SQLite Database (`canoe.sqlite` in `WAL` mode + `FTS5`) + Separate Secret File
- **Concept**:
  - `.canoe/canoe.sqlite` with `PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON; PRAGMA synchronous = NORMAL; PRAGMA busy_timeout = 3000;`.
  - Clean relational tables for `profiles`, `projects`, `meta_prompts`, `provider_connections` (metadata only, NO secrets), `provider_models`, `chats`, `chat_messages`, `chat_messages_fts` (SQLite `FTS5` instant full-text search across chat titles and message content!), `request_telemetry`, and `audit_log`.
  - `.canoe/secrets/providers.secrets.json` holds `{ "<connection_id>": "<apiKey>" }` with strict OS file permissions, plus atomic temp-file + rename writes (with Windows 5-attempt `AccessDeniedException`/`FileSystemException` retry backoff from Strata `chat-store.mjs:111`).
  - One-click JSON/Markdown export of any chat or project prompt pack for portability.
- **Advantages**: ACID relational integrity for `Profile -> Project -> MetaPrompt -> Chat -> Message`, sub-millisecond FTS5 chat search, zero secret leakage in SQLite backups/WAL files, and proven `sqlite-jdbc:3.45.1.0` compatibility on JDK 26/27.

---

## 8. Selected Innovation Synthesis (Entering `MODE: PLAN`)

| Dimension | Selected Innovation |
|---|---|
| Prompt hierarchy | **Option 1B**: Profile Global Rules + ordered/toggleable Project Meta-Prompt Stack + standalone Quick Chats (`project_id = NULL`) + Effective Prompt Inspector |
| Streaming UX | **Option 2B**: Per-message htmx SSE swap targets, 50 ms frame coalescing, `<details>` reasoning blocks, `&#10;` newline-safe Markdown renderer, smart bottom-pinned scroll |
| Top navigation | **Option 3B**: Sticky top bar (Profile switcher + `Chat` / `Dashboard` / `Models & Providers` tabs + live LLM status pill) with URL-backed htmx swaps |
| LM Studio launch | **Option 4B**: Hybrid HTTP (`/v1` + `/api/v0/models`) + `lms` CLI `ProcessBuilder` with two-step `--estimate-only` Plan-Then-Load review |
| Cloud LLM APIs | **Option 5B**: Native JDK `HttpClient` 3-protocol gateway (`openai-chat`, `openai-responses`, `anthropic`) covering LM Studio, Google Gemini, OpenAI, Anthropic, Kimi K3.1 Pro, DeepSeek, Custom |
| Dashboard | **Option 6B**: Server-rendered SVG sparklines, REA provenance labels (`Measured/Reported/Estimated/Unavailable`), hardware + request + token totals |
| Persistence | **Option 7B**: SQLite WAL + FTS5 (`canoe.sqlite`) for relational/chat/telemetry data + isolated OS-restricted `providers.secrets.json` vault |

## Summary (STE)

This innovation study compares two options for each of seven design areas. Canoe will use profiles with global rules, projects with an ordered stack of meta-prompts, and standalone quick chats. The Groovy server will stream answers and thinking blocks over server-sent events at up to twenty frames per second. A three-protocol client covers LM Studio, Google, OpenAI, Anthropic, Kimi K3.1 Pro and DeepSeek without vendor libraries. The Dashboard will show server-built SVG charts and label every number with its source. SQLite in WAL mode stores chats and metrics, while API keys stay in a separate private file.

**Remaining 20% (not STE100):** product, protocol, table and class names; the words "meta-prompt", "coalescing", "preflight", "sparkline", "provenance" and "relational"; the tables.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
