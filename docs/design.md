# Application Design: Canoe — Local Groovy LLM Chat, Status Dashboard & Model Launcher

**Status**: Approved Design (`MODE: PLAN`) | **Date**: 2026-12-14 | **Inputs**: `docs/meta-prompt.md`, `docs/research/01..05`, `docs/innovate/01-design-innovations.md`, `docs/research/decision-log.md`

---

## 1. System Overview & Architectural Goals

**Canoe** is a local-only JVM web server and workbench written in **Groovy** on **Javalin 6.7.0** with **SQLite (WAL + FTS5)** and a zero-build **Bulma + htmx + Server-Sent Events (SSE)** interface. It unifies three workflows found across `repos/strata` and `repos/ai-worklog-scaleup` into one cohesive local application:

1. **Multi-Profile & Project-Scoped LLM Chat** — Profiles isolate user workspaces; within each Profile, users create **Projects** equipped with an ordered stack of **Meta-Prompts** in Project Settings, alongside zero-friction **Standalone ("Quick") Chats** outside any project.
2. **Operational LLM & Hardware Status Dashboard** — Real-time view of connected LLM engine/provider health, loaded LM Studio model state, active generation phase (`Idle`, `Reading`, `Thinking`, `Generating`, `Loading`, `Error`), post-TTFT decode speed (`tok/s`), prefill speed, TTFT latency, context window fill, host CPU/RAM/Disk and optional GPU/VRAM telemetry, server-rendered SVG sparklines, and request/token ledgers — every reading tagged with its REA provenance (`Measured`, `Reported`, `Estimated`, `Unavailable`).
3. **Model Launcher & Multi-Provider Settings** — Connects initially to local **LM Studio** (`http://127.0.0.1:1234/v1` + `lms` CLI bridge) with two-step resource estimation and model load/switch/unload controls, while allowing users to add and manage API keys and models for **Google Gemini**, **OpenAI**, **Anthropic**, **Moonshot AI · Kimi (including Kimi K3.1 Pro)**, **DeepSeek**, **OpenRouter**, and custom OpenAI-compatible servers.

---

## 2. Layered System Architecture (REA Inward Dependency Rule)

Dependencies flow strictly inward (`domain` has zero dependencies on HTTP, SQLite, or CLI processes; `composition` in `CanoeMain` wires adapters together):

```mermaid
flowchart TB
  subgraph Browser["Local Browser (127.0.0.1:8787)"]
    Nav["Sticky Top Bar: Profile Switcher | Chat | Dashboard | Models & Providers | Live LLM Pill"]
    MainView["#main-view (htmx swap target + persistent SSE /events)"]
  end

  subgraph Edge["Edge & Presentation Layer (canoe.server, canoe.views, canoe.events, canoe.markdown)"]
    Srv["CanoeServer (Javalin 6.7.0, Virtual Threads, CSP, Host 421, CSRF 403)"]
    Routes["ChatRoutes | ProjectRoutes | DashboardRoutes | ModelRoutes | ProfileRoutes"]
    Views["ShellViews | ChatViews | ProjectViews | DashboardViews | ModelViews | SvgSparklines"]
    Md["MarkdownRenderer (XSS-safe HTML + &#10; code newline preservation)"]
    Hub["EventHub (SSE broadcast + 50 ms stream coalescer + 15 s heartbeat)"]
  end

  subgraph App["Application Services Layer (canoe.service)"]
    ChatSvc["ChatService (turn orchestration, active stream abort registry)"]
    PromptSvc["PromptAssembler (Profile rules + Project meta-prompts + token estimator)"]
    ModelSvc["ModelRegistryService (catalog, discovery, active model resolution)"]
    LaunchSvc["LmStudioLifecycleService (plan-review-execute load/unload/server control)"]
    DashSvc["TelemetryService (rolling 60-sample ring buffer + request totals)"]
  end

  subgraph Infra["Infrastructure & Adapter Layer (canoe.db, canoe.secrets, canoe.providers, canoe.lmstudio, canoe.telemetry)"]
    Db["SqliteStore + Repositories (canoe.sqlite WAL + FTS5)"]
    Vault["SecretVault (.canoe/secrets/providers.secrets.json, ACL/0600)"]
    OaiChat["OpenAiChatAdapter (LM Studio, Gemini, Kimi K3.1 Pro, DeepSeek, OpenRouter, Custom)"]
    OaiResp["OpenAiResponsesAdapter (OpenAI /v1/responses)"]
    Anth["AnthropicMessagesAdapter (Anthropic /v1/messages)"]
    LmsCli["LmStudioCli (ProcessBuilder lms.exe + REST /api/v0/models)"]
    Hw["HostHardwareProbe (JVM MXBean CPU/RAM/Disk + optional nvidia-smi)"]
  end

  subgraph Domain["Core Domain Layer (canoe.domain)"]
    Entities["Profile | Project | MetaPrompt | Chat | ChatMessage | ProviderConnection | ModelSpec | TelemetrySample | Provenance"]
  end

  Browser <-->|"HTTP + SSE"| Edge
  Edge --> App
  App --> Domain
  App --> Infra
  Infra --> Domain
```

---

## 3. Package & File Modularity Map

Every package has a single bounded responsibility (`D-23`):

| Package | Responsibility | Core Files |
|---|---|---|
| `canoe.config` | Runtime paths, CLI flag parsing, environment & OS detection | `CanoeConfig.groovy`, `PlatformPaths.groovy` |
| `canoe.domain` | Pure immutable/typed value objects, enums, provenance algebra, validation | `Ids.groovy`, `Provenance.groovy`, `Profile.groovy`, `Project.groovy`, `MetaPrompt.groovy`, `Chat.groovy`, `ChatMessage.groovy`, `ProviderCatalog.groovy`, `ProviderConnection.groovy`, `LlmStreamFrame.groovy`, `TelemetrySnapshot.groovy` |
| `canoe.db` | SQLite WAL connection management, schema migrations, repositories, FTS5 search | `SqliteDatabase.groovy`, `SchemaMigrator.groovy`, `ProfileRepository.groovy`, `ProjectRepository.groovy`, `MetaPromptRepository.groovy`, `ChatRepository.groovy`, `ProviderRepository.groovy`, `TelemetryRepository.groovy`, `AuditRepository.groovy` |
| `canoe.secrets` | Atomic file I/O, Windows/POSIX private ACLs, host-only API key vault, log redaction | `AtomicFiles.groovy`, `SecretVault.groovy`, `Redactor.groovy` |
| `canoe.providers` | Outbound JDK `HttpClient` (`Redirect.NEVER`), SSE line framing, 3 wire protocol adapters | `LlmHttpClient.groovy`, `SseLineReader.groovy`, `ProviderGateway.groovy`, `OpenAiChatAdapter.groovy`, `OpenAiResponsesAdapter.groovy`, `AnthropicMessagesAdapter.groovy` |
| `canoe.lmstudio` | Supervised `lms` CLI execution (`ProcessBuilder`), `/api/v0/models` enrichment, review tokens | `BoundedProcessRunner.groovy`, `LmStudioCli.groovy`, `LmStudioRestClient.groovy`, `LoadReviewStore.groovy` |
| `canoe.telemetry` | Rolling ring buffer, TTFT/decode speed math, JVM + optional GPU sensor polling | `SpeedMath.groovy`, `HostHardwareProbe.groovy`, `TelemetryCollector.groovy` |
| `canoe.markdown` | Safe pure-Groovy Markdown-to-HTML renderer with `&#10;` preformatted newline encoding | `HtmlEscaper.groovy`, `MarkdownRenderer.groovy` |
| `canoe.service` | Orchestration across repositories, prompt assembly, streaming turns, model switching | `PromptAssembler.groovy`, `ProfileService.groovy`, `ProjectService.groovy`, `ChatService.groovy`, `ProviderService.groovy`, `LmStudioLifecycleService.groovy` |
| `canoe.events` | Javalin SSE hub, 15 s heartbeat, 50 ms per-message stream coalescer | `EventHub.groovy`, `StreamCoalescer.groovy` |
| `canoe.views` | Escaped HTML layout shell, 3 tab views, modals/drawers, inline SVG sparklines | `LayoutViews.groovy`, `ChatViews.groovy`, `ProjectSettingsViews.groovy`, `DashboardViews.groovy`, `ModelSettingsViews.groovy`, `SvgSparklines.groovy` |
| `canoe.server` | Main entrypoint, singleton session guard, Javalin security filter, route controllers | `CanoeMain.groovy`, `SecurityGuards.groovy`, `CanoeServer.groovy`, `PageController.groovy`, `ChatController.groovy`, `ProjectController.groovy`, `ProviderController.groovy`, `LmStudioController.groovy` |
| `canoe.ste` | ASD-STE100 summary quality evaluator | `SteChecker.groovy`, `SteMain.groovy` |

---

## 4. User Interface & Interaction Design

### 4.1 Persistent Top Navigation Bar (Present on Every Screen)

```text
+----------------------------------------------------------------------------------------------------------+
| [Canoe]  Profile: [ Work-Dev v ] [+]  |  [1. Chat]  [2. Dashboard]  [3. Models & Providers]  |  * Ready  |
|                                       |                                                      | Qwen 28t/s|
+----------------------------------------------------------------------------------------------------------+
| #notice (sticky aria-live banner for action outcomes & warnings, calm auto-clear / dismiss)              |
+----------------------------------------------------------------------------------------------------------+
```

- **Profile Switcher (left)**: Dropdown listing all profiles (`Default`, `Work`, `Research`, etc.) + `+` button opening inline Profile creation/settings drawer (profile name, global system rules, default model selection). Selecting a profile posts `POST /profiles/{id}/activate`, updating the session cookie/active state and swapping `#main-view` to that profile's workspace.
- **Three Primary Tabs (center)**:
  1. **Chat** (`GET /` or `GET /tab/chat`, shortcut `Alt+1`)
  2. **Dashboard** (`GET /dashboard` or `GET /tab/dashboard`, shortcut `Alt+2`)
  3. **Models & Providers** (`GET /models` or `GET /tab/models`, shortcut `Alt+3`)
  Tabs use `hx-get="/tab/{name}" hx-target="#main-view" hx-push-url="..."` so switching tabs takes `< 15 ms` and keeps the `/events` SSE stream open while background LLM turns continue uninterrupted.
- **Live LLM Status Pill (right, `id="top-status" sse-swap="top-status"`)**: Displays a semantic status dot (`Ready` green, `Reading/Thinking/Generating/Loading` blue pulse, `Offline/No Model` amber, `Error` red), active model short name (e.g. `LM Studio · qwen3-32b` or `Kimi · kimi-k3.1-pro`), and latest decode `tok/s`. Clicking it opens **Dashboard**.

---

### 4.2 Tab 1: Chat Workspace (Profiles, Projects, Meta-Prompts & Standalone Chats)

```text
+-------------------------------+--------------------------------------------------------------------------+
| [+ New Quick Chat] (no proj)  | Chat: API Refactor Plan               [Project: Payments] [Prompt (3):v] |
| [Search chats...         (/)] | Effective Prompt Disclosure (collapsed: 3 layers · ~410 est. tokens)     |
+-------------------------------+--------------------------------------------------------------------------+
| QUICK CHATS (Outside Project) | [User]                                                          22:14:02 |
|  * General SQL question   2m  | Design idempotent retry handling for webhook ingestion.                  |
|    Regex scratchpad       1h  |                                                                          |
|                               | [Assistant · LM Studio / qwen3-32b]                             22:14:09 |
| PROJECTS          [+ Project] | +----------------------------------------------------------------------+ |
| v [Payments]          [Gear]  | | > Thought for 3.4 s (click to expand reasoning)                      | |
|    + New chat in Payments     | +----------------------------------------------------------------------+ |
|    * API Refactor Plan   now  | Use an inbox table keyed by `(provider, event_id)` with `UNIQUE`...      |
|      Webhook retry spec   1d  | +----------------------------------------------------------------------+ |
| > [K8s Migration]     [Gear]  | | sql                                                           [Copy] | |
|                               | | CREATE TABLE webhook_inbox (...);                                    | |
| ----------------------------- | +----------------------------------------------------------------------+ |
| Profile Rules         [Edit]  | 184 in · 312 out (reported) · TTFT 420 ms · 38.4 tok/s · 8.5 s  [Branch] |
+-------------------------------+--------------------------------------------------------------------------+
| Model: [LM Studio · qwen3-32b v]  Thinking: [Auto v]                  Context: 1,420 / 32,768 tok (4.3%) |
| [ Ask anything... (Enter to send, Shift+Enter for newline)                            ] [Send] / [Stop]  |
+----------------------------------------------------------------------------------------------------------+
```

#### Key Chat & Meta-Prompt Mechanics
1. **Two First-Class Chat Scopes**:
   - **Quick Chats (`project_id = NULL`)**: Created via `+ New Quick Chat` at top of sidebar. Behave identically to standard chatbots — no project required.
   - **Project Chats (`project_id = <id>`)**: Grouped under expandable project folders in the sidebar. Created via `+ New chat in <Project>`.
   - Any chat can be **Pinned**, **Renamed**, **Moved** between Quick Chats and any Project within the active Profile, **Branched** from any message, **Exported** (Markdown/JSON), or **Deleted**.
2. **Project Settings & Composable Meta-Prompt Editor (`[Gear]` on any Project)**:
   - Opens the **Project Settings Panel** (`GET /projects/{id}/settings` swapped into `#chat-stage`):
     - Project metadata: `Name`, `Description`, `Default Model Override` (optional; inherits Profile default when unset), `Temperature / Top-P / Max Output Tokens` overrides.
     - **Meta-Prompts Stack**:
       - Ordered list of cards, each with `Title`, `Category` badge (`Persona`, `Constraints`, `Domain Context`, `Output Format`, `Custom`), `Enabled` toggle switch, `Move Up` / `Move Down` buttons, `Edit` textarea (with optimistic `revision` hidden input returning `409` on concurrent edit), and `Delete`.
       - `+ Add Meta-Prompt` form with quick templates or blank block.
       - **Live Assembled Prompt Preview**: Shows exact concatenated text (`Profile Global Rules` + enabled `Project Meta-Prompts` in `position` order) and byte/estimated-token budget.
3. **Prompt Assembly Pipeline**:

```mermaid
flowchart LR
  PR["Profile.global_rules (optional)"] --> PA["PromptAssembler.assemble()"]
  MP["Enabled Project MetaPrompts (ordered by position ASC, if project_id != null)"] --> PA
  CO["Chat.system_override (optional)"] --> PA
  PA -->|"Empty -> omit system block; Non-empty -> join with double newline"| GW["ProviderGateway (openai-chat | openai-responses | anthropic)"]
```

4. **Live Streaming Sequence**:

```mermaid
sequenceDiagram
  participant U as Browser (htmx + SSE)
  participant S as CanoeServer / ChatService
  participant DB as SQLite (canoe.sqlite)
  participant G as ProviderGateway
  participant L as LM Studio / Cloud LLM API

  U->>S: POST /chats/{id}/messages (content, modelSelection, thinking)
  S->>DB: Insert user message + assistant placeholder (state=streaming)
  S-->>U: 200 HTML fragment (user bubble + assistant article#msg-{aid} with sse-swap targets)
  S->>G: Async Virtual Thread: streamChat(effectiveSystemPrompt, history,AbortHandle)
  G->>L: POST /chat/completions | /responses | /messages (stream=true)
  loop Upstream SSE chunks
    L-->>G: delta (reasoning_content / thinking / content / usage)
    G->>S: LlmStreamFrame (start | reasoning | delta | usage | done)
    S->>U: Coalesced (<=20 fps) SSE event "msg-{aid}-body" (Markdown HTML, &#10; in <pre>)
  end
  S->>DB: Persist final content, reasoning, tokens, ttft_ms, decode_tps, usage_source
  S->>U: Final SSE "msg-{aid}-body", "msg-{aid}-meta", "top-status", "dashboard-summary"
```

---

### 4.3 Tab 2: Dashboard (Live LLM & Host Status)

Designed by combining Strata's `Monitor.tsx` (`02-strata-architecture.md` §5) with `ai-worklog-scaleup`'s calm high-contrast card grid (`03-worklog-dashboard-architecture.md` §3):

1. **Row 1 — Engine & Active Connections Strip (`id="dash-engines" sse-swap="dash-engines"`)**:
   - **Local LM Studio Card**: Server reachability (`http://127.0.0.1:1234`), `lms` CLI availability, loaded model(s) list (`identifier`, quantization, context length, GPU offload, idle TTL), active phase badge (`Idle`, `Reading Prompt`, `Thinking`, `Generating`, `Loading`, `Stopped`), and quick link to `Models & Providers`.
   - **Configured Cloud Providers Summary Card**: Count of configured connections (`Google`, `OpenAI`, `Anthropic`, `Kimi`, `DeepSeek`, etc.), key status (`API key saved`), last health check result, and active default model indicator.
2. **Row 2 — Four Primary Telemetry Cards with Inline `<svg>` Sparklines (`id="dash-metrics" sse-swap="dash-metrics"`)**:
   - **Speed Card**: Primary figure = **Decode `tok/s`** (live or last request, post-TTFT); secondary figure = **Prefill `tok/s`** & **TTFT (`ms`)**; provenance badge (`Reported` / `Measured` / `Unavailable`); 60-sample inline SVG polyline sparkline.
   - **Context & Token Throughput Card**: Active/last chat context utilization (`used / max tokens` progress bar), session cumulative `Tokens In`, `Tokens Out`, `Cached Tokens`, and total request count.
   - **GPU / Accelerator Card**: GPU name, utilization `%`, VRAM `used / total GiB`, temperature `°C`, power `W` (populated via bounded `nvidia-smi` probe when present; honestly labeled `Unavailable` with zero fabricated numbers when absent, per Constitution Principle III).
   - **System CPU, RAM & Storage Card**: Host CPU load `%`, System RAM `used / total GiB` (`OperatingSystemMXBean`, labeled `Measured`), and free disk space on the Canoe workspace/models volume.
3. **Row 3 — Provider Usage Breakdown & Recent Requests Ledger (`id="dash-requests" sse-swap="dash-requests"`)**:
   - **Per-Provider / Per-Model Rollup Table**: `Provider`, `Model`, `Requests`, `Errors`, `Tokens In`, `Tokens Out`, `Median TTFT`, `Mean Decode tok/s`.
   - **Recent Requests Table (latest 25, expandable to 100)**: `Time`, `Profile / Project`, `Chat`, `Provider · Model`, `State` (`Generating`, `Done`, `Cancelled`, `Max Tokens`, `Error`), `In`, `Out`, `Usage Source`, `TTFT`, `tok/s`, `Duration`.

---

### 4.4 Tab 3: Models & Providers (LM Studio Launcher + Cloud API Keys)

Split cleanly into two side-by-side (or stacked on narrow viewports) operational sections:

#### Section A — Local LM Studio Model Launcher (Initial Default Connection)
- **Server Control Bar**: Shows `http://127.0.0.1:1234/v1` status (`Running` / `Stopped`), `lms.exe` path badge, `Start Server`, `Stop Server`, and `Refresh Inventory` buttons.
- **Currently Loaded in Memory (`lms ps --json` + `/api/v0/models`)**: Table of resident models with `Identifier`, `Architecture / Quant`, `Context Length`, `TTL`, `Set as Default for Profile` button, and `Unload` (`lms unload <id>`) / `Unload All` buttons.
- **Launch / Switch Local Model Form**:
  - **Model Selector**: Populated from `lms ls --llm --json` (filtering out embedding/reranker models per Strata `S-12`), showing model key, parameter size, quantization, and disk size GiB.
  - **Launch Parameters**:
    - `Context Length` (`4096`, `8192`, `16384`, `32768`, `65536`, `131072`, or custom integer)
    - `GPU Offload` (`max` full offload, `auto`, `off` CPU-only, or ratio `0.1`–`0.9`)
    - `Max Parallel Predictions` (`1`–`8`, default `1`)
    - `Idle Auto-Unload TTL` (`off`, `300 s`, `900 s`, `1800 s`, `3600 s`)
    - `Speculative Decoding (Draft MTP)` checkbox (`--speculative-draft-mtp`)
    - `Replace existing loaded model before load` checkbox (runs `lms unload --all` before loading when checked to prevent VRAM overflow)
    - `Custom API Identifier` (optional `--identifier`)
  - **Two-Step Execution**:
    1. **`Estimate Resources (Plan)`** -> executes `lms load <key> --estimate-only ...`, stores a 90 s `LoadReview`, and renders estimated VRAM / total memory fit card.
    2. **`Launch / Load Model`** -> executes `lms load <key> -y ...` under a single-flight lock, updates live status over SSE, and optionally sets the newly loaded model as the active chat model.

#### Section B — Cloud & Custom API Providers Manager
- **Saved Connections List**: Cards for every configured provider (`LM Studio (Local)` seeded by default, plus user-added providers). Each card shows display name, provider badge, base URL, protocol, enabled model count, `API key saved` / `No API key` indicator (never the secret!), `Test Connection`, `Edit`, and `Remove`.
- **Add / Edit Provider Connection Editor**:
  - **Preset Catalog Selector**:
    1. `Google Gemini` (`https://generativelanguage.googleapis.com/v1beta/openai`, `openai-chat`, suggested: `gemini-2.5-pro`, `gemini-2.5-flash`)
    2. `OpenAI` (`https://api.openai.com/v1`, `openai-responses` or `openai-chat`, suggested: `gpt-4.1`, `o3`, `o4-mini`)
    3. `Anthropic` (`https://api.anthropic.com/v1`, `anthropic`, suggested: `claude-sonnet-4-5`, `claude-opus-4-5`, `claude-haiku-3-5`)
    4. `Moonshot AI · Kimi` (`https://api.moonshot.ai/v1`, `openai-chat`, suggested: **`kimi-k3.1-pro`**, `kimi-k2-0905-preview`, `moonshot-v1-128k`)
    5. `DeepSeek` (`https://api.deepseek.com`, `openai-chat`, reasoning format `deepseek`, suggested: `deepseek-chat`, `deepseek-reasoner`)
    6. `OpenRouter` (`https://openrouter.ai/api/v1`, `openai-chat`)
    7. `LM Studio (Local / LAN)` (`http://127.0.0.1:1234/v1`, `openai-chat`, API key optional)
    8. `Custom OpenAI-Compatible` (any `http://` or `https://` base URL, e.g. Ollama `http://127.0.0.1:11434/v1` or llama.cpp `http://127.0.0.1:8080/v1`)
  - **Fields**: `Display Name`, `Base URL` (validated: no credentials/query/fragment, no trailing `/chat/completions`, `/responses`, `/messages`, or `/models`), `Protocol` (`openai-chat`, `openai-responses`, `anthropic`), `Reasoning Format` (`auto`, `default`, `deepseek`, `effort`, `openrouter`), `API Key` (`type="password"`, `autocomplete="new-password"`, stored only in `SecretVault`; leaving blank on edit keeps key only if `baseUrl` and `protocol` did not change; checkbox `Clear saved API key` for custom endpoints).
  - **Model Selection**:
    - **`Fetch Available Models`** button (`POST /providers/discover`, 20 s timeout, paginated for Anthropic) with instant filter box and checkboxes.
    - **Suggested Quick-Add Chips** (e.g. one-click `+ kimi-k3.1-pro`, `+ deepseek-reasoner`, `+ gemini-2.5-pro`) + **Manual Model ID & Display Name** inputs so brand-new or unlisted models can always be added immediately (`UNK-02`).

---

## 5. Security, Error Handling & Resilience Design

1. **Five-Layer Local HTTP Hardening**:
   - Jetty socket bound strictly to `127.0.0.1` (`CanoeConfig.host = '127.0.0.1'`, port `8787`).
   - `Host` allowlist (`127.0.0.1:<port>`, `localhost:<port>`) -> `421 Misdirected Request` on mismatch.
   - Loopback remote IP check + `Origin` allowlist (or `X-Canoe: 1` header) on all mutating verbs -> `403 Forbidden`.
   - Strict CSP (`default-src 'self'; connect-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'`) + `htmx-config` `includeIndicatorStyles:false, allowEval:false, allowScriptTags:false, selfRequestsOnly:true`.
   - Build-time `checkVendor` SHA-256 verification and remote-URL rejection.
2. **Credential Protection**:
   - `SecretVault` isolates API keys in `.canoe/secrets/providers.secrets.json` with POSIX `0600` or Windows current-user-only ACL (`AclFileAttributeView`).
   - Outbound `HttpClient` sets `Redirect.NEVER` so bearer keys never follow 301/302 redirects across origins.
   - Upstream HTTP error bodies are consumed/discarded and mapped to plain status diagnostics (`401/403` invalid key, `404` endpoint/model not found, `429` rate limit/quota, `5xx` upstream failure) so echoed headers or secrets never reach the UI or logs (`Strata S-26`).
3. **Graceful Degradation**:
   - If LM Studio is not running at startup (`UNK-01`), Canoe boots cleanly in `< 1.5 s`, marks `LM Studio (Local)` as `Server stopped` in the top pill and Dashboard, and enables one-click `Start LM Studio Server` in Tab 3 if `lms.exe` is detected.

## Summary (STE)

This design specifies Canoe, a local Groovy server on Javalin with SQLite and server-built HTML. A top bar keeps the profile switcher, the live LLM status badge and three tabs visible at all times: Chat, Dashboard and Models. Within each profile, users create projects with ordered meta-prompts or start standalone quick chats outside any project. The Dashboard shows speed, latency, context, hardware and requests with honest source labels and inline SVG charts. The Models tab controls local LM Studio model launches through a plan-and-load flow and manages API keys for Google, OpenAI, Anthropic, Kimi K3.1 Pro, DeepSeek and custom servers.

**Remaining 20% (not STE100):** product, package, class, protocol and endpoint names; the words "meta-prompt", "sparkline", "provenance", "preflight", "coalescer" and "loopback"; the diagrams and tables.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
