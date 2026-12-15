# Application Specification: Canoe Local LLM Server, Chat & Dashboard

**Feature ID**: `001-canoe-llm-workbench`
**Created**: 2026-12-14
**Status**: Approved Specification (`MODE: PLAN`)
**Input**: `docs/meta-prompt.md` and user request to create intermediate research/innovation artifacts plus `design.md`, `specification.md`, and all engineering specifications needed to build Canoe.

---

## 1. User Scenarios & Acceptance Testing

### User Story 1 — Multi-Profile Isolation & Switching (Priority: P1)

As a user working across distinct roles (e.g., personal exploration, work engineering, client research), I can create and switch between Profiles from the top bar so my projects, meta-prompts, chat histories, profile rules, and default model selection stay cleanly separated.

**Why this priority**: Profiles are the root organizational boundary in `docs/meta-prompt.md` item 1b.

**Independent Test**: Create two profiles (`Alpha`, `Beta`), add a project and chat in `Alpha`, switch to `Beta`, verify `Alpha`'s projects and chats do not appear in `Beta`, switch back to `Alpha`, and verify full state restoration.

**Acceptance Scenarios**:
1. **Given** a fresh Canoe database, **When** the server starts for the first time, **Then** a `Default` profile exists and is active.
2. **Given** the top navigation bar on any tab, **When** the user creates profile `Engineering` with custom global rules, **Then** `Engineering` becomes active and its global rules apply only to chats inside `Engineering`.
3. **Given** two profiles with different default models, **When** the user switches profiles, **Then** the sidebar projects, quick chats, and default composer model update within 100 ms without dropping the SSE connection.
4. **Given** only one remaining profile exists, **When** the user attempts to delete it, **Then** the system refuses deletion with a clear notice so at least one profile always exists.

---

### User Story 2 — Projects with Composable Meta-Prompts in Project Settings (Priority: P1)

As a user inside a Profile, I can create Projects and configure an ordered stack of Meta-Prompts in each Project's Settings so every chat inside that project automatically inherits those structured instructions.

**Why this priority**: Core requirement of `docs/meta-prompt.md` items 1c–1d.

**Independent Test**: Create a project `Groovy-API`, add two meta-prompts (`Persona` and `Output Format`), disable one, inspect the Effective Prompt Preview, send a chat message against a recorded stub LLM server, and verify the outbound system prompt contains only the enabled meta-prompt in order.

**Acceptance Scenarios**:
1. **Given** an active profile, **When** the user creates project `Backend`, **Then** `Backend` appears in the Chat sidebar with a `New chat in Backend` button and a `Project Settings` trigger.
2. **Given** `Backend` Project Settings is open, **When** the user adds meta-prompts M1 (position 1) and M2 (position 2), **Then** both persist in SQLite and the live Effective Prompt Preview displays `[Profile Global Rules]` + `M1` + `M2` with byte count and estimated token count.
3. **Given** meta-prompts M1 and M2 exist, **When** the user reorders M2 above M1 or toggles M1 off, **Then** subsequent turns in `Backend` chats send the updated prompt stack immediately.
4. **Given** two browser tabs open the same meta-prompt at revision `R1`, **When** tab A saves (`R1 -> R2`) and tab B attempts to save with stale `R1`, **Then** tab B receives a `409 Conflict` notice without overwriting tab A's edit.

---

### User Story 3 — Standalone ("Quick") Chats Outside Projects & Full Streaming Chat UX (Priority: P1)

As a user, I can start standalone chats outside of any Project just like standard chatbots — as well as chats inside a Project — and receive live streaming Markdown and thinking/reasoning output with instant Stop control.

**Why this priority**: Core requirement of `docs/meta-prompt.md` items 1a, 1e, and 4a.

**Independent Test**: Click `New Quick Chat`, verify `project_id` is null and no project meta-prompts are injected, send a prompt to an SSE stream emitting reasoning + fenced code blocks, verify newlines inside `<pre><code>` remain intact, and test `Stop` mid-stream.

**Acceptance Scenarios**:
1. **Given** an active profile, **When** the user clicks `New Quick Chat`, **Then** a new chat opens under `Quick Chats` with `project_id = NULL` and zero project meta-prompts attached.
2. **Given** a chat turn is submitted, **When** the LLM streams reasoning deltas followed by answer deltas, **Then** reasoning renders inside a collapsible `<details>` block with elapsed thinking time and answer Markdown streams smoothly via SSE without flattening code-block newlines.
3. **Given** an assistant response is actively streaming, **When** the user clicks `Stop`, **Then** the server aborts the upstream HTTP stream within 250 ms, keeps all partial text received so far, and marks the message `cancelled`.
4. **Given** existing chats across projects and quick chats, **When** the user types a query in sidebar search, **Then** SQLite `FTS5` returns matching chats by title or message text within 50 ms.
5. **Given** a standalone Quick Chat, **When** the user chooses `Move to Project`, **Then** the chat moves under the target project in the same profile and future turns use that project's meta-prompts.

---

### User Story 4 — Top-Bar Switch to Operational LLM Status Dashboard (Priority: P1)

As a user, I can switch to the **Dashboard** tab from the top bar at any time to inspect live LLM status, loaded model details, decode/prefill speed, TTFT, context window fill, host hardware readings, and recent request/token totals.

**Why this priority**: Core requirement of `docs/meta-prompt.md` item 4a ("on top possibility to switch to dashboard so we could se status of the llm").

**Independent Test**: Run one chat completion and open `Dashboard`; verify phase transitions (`Idle -> Reading/Generating -> Idle`), post-TTFT decode `tok/s`, TTFT `ms`, inline SVG sparklines, provenance badges, and the new row in Recent Requests.

**Acceptance Scenarios**:
1. **Given** any screen in Canoe, **When** the user clicks the top `Dashboard` tab (or presses `Alt+2` or clicks the top-right status pill), **Then** `#main-view` switches to the Dashboard in under 50 ms without closing `/events`.
2. **Given** LM Studio is running with a loaded model, **When** the Dashboard renders, **Then** it displays server status, loaded model ID, context length, current phase, decode `tok/s`, TTFT, CPU/RAM usage, and recent requests.
3. **Given** a hardware sensor (such as `nvidia-smi` on a non-NVIDIA machine) or upstream token count is unavailable, **When** the Dashboard renders, **Then** that metric displays `Unavailable` with provenance `unavailable` and never displays `0`.

---

### User Story 5 — Third Tab: Local LM Studio Model Launcher & Lifecycle Settings (Priority: P1)

As a user connecting initially to local LM Studio, I can open the third top tab (**Models & Providers**) to inspect downloaded local models, estimate memory requirements, launch/switch a different model with custom context length and GPU offload settings, unload models, and start/stop the LM Studio local server.

**Why this priority**: Core requirement of `docs/meta-prompt.md` item 4b ("third tab to be able to do the settings for launching a different model (we connect initially to lm-studio)").

**Independent Test**: With stubbed `lms` CLI JSON outputs (`ls`, `ps`, `load --estimate-only`, `load -y`, `unload`), verify inventory listing, two-step estimate-then-load execution, argument-list safety, and live active-model update.

**Acceptance Scenarios**:
1. **Given** first startup of Canoe, **When** `Models & Providers` opens, **Then** `LM Studio (Local)` (`http://127.0.0.1:1234/v1`) is pre-configured and displays current server status and any loaded models.
2. **Given** `lms` CLI is available on the host, **When** the user clicks `Refresh Inventory`, **Then** downloaded LLM models from `lms ls --llm --json` appear (excluding embedding/reranker models) alongside currently loaded models from `lms ps --json`.
3. **Given** the user selects a downloaded model and sets `contextLength = 32768` and `gpuOffload = max`, **When** they click `Estimate Resources`, **Then** Canoe runs `lms load <key> --estimate-only ...` and shows the resource review card with a 90-second review token.
4. **Given** a valid review (or explicit confirmation), **When** the user clicks `Launch Model`, **Then** Canoe optionally unloads prior models if requested, runs `lms load <key> -y ...`, updates the loaded model list, and makes the model selectable in Chat.

---

### User Story 6 — Cloud & Custom API Provider Connections (Google, OpenAI, Anthropic, Kimi K3.1 Pro, DeepSeek) (Priority: P1)

As a user, I can add API keys and endpoints in **Models & Providers** for Google Gemini, OpenAI, Anthropic, Moonshot AI · Kimi (including `kimi-k3.1-pro`), DeepSeek, OpenRouter, or custom servers, discover or manually add models, and switch any chat or project to use them.

**Why this priority**: Core requirement of `docs/meta-prompt.md` item 4c.

**Independent Test**: Add connections for Google (`openai-chat`), OpenAI (`openai-responses`), Anthropic (`anthropic`), Moonshot Kimi (`kimi-k3.1-pro`, `openai-chat`), and DeepSeek (`deepseek-reasoner`, `openai-chat`) against local mock HTTP servers; verify secret storage in `.canoe/secrets/providers.secrets.json`, absence of keys in HTML/SQLite, model discovery, and streaming chat across all three protocols.

**Acceptance Scenarios**:
1. **Given** the `Models & Providers` tab, **When** the user selects preset `Moonshot AI · Kimi`, enters an API key, and clicks quick-add `kimi-k3.1-pro` (or fetches `/models`), **Then** the key is stored in `providers.secrets.json` (never in `canoe.sqlite` or HTML), `apiKeySet` shows `Saved`, and `kimi-k3.1-pro` appears in the Chat model picker.
2. **Given** configured connections for Google Gemini, OpenAI, Anthropic, Kimi, and DeepSeek, **When** the user selects any of those models in Chat and sends a message, **Then** Canoe formats headers and payloads per the connection's protocol (`openai-chat`, `openai-responses`, or `anthropic`) and streams the reply and reasoning tokens identically.
3. **Given** an existing connection with a saved API key, **When** the user edits the connection and changes `baseUrl` or `protocol` without supplying a new key, **Then** the saved key is cleared/refused so the old key is never sent to a changed host.
4. **Given** an upstream API returns HTTP `401`, `404`, or `429` with an error body echoing request headers, **When** Canoe handles the failure, **Then** Canoe discards the raw body and displays a clean status message without exposing secrets.

---

### User Story 7 — Chat Organization, Export & Hygiene (Priority: P2)

As a user accumulating many sessions, I can pin, rename, archive, branch, move, search, and export chats as clean Markdown or JSON files.

**Independent Test**: Create a chat with 4 messages, branch from message 2, export as Markdown, and verify all messages, model metadata, and active meta-prompt titles appear with zero API keys.

**Acceptance Scenarios**:
1. **Given** a chat transcript, **When** the user selects `Export Markdown` or `Export JSON`, **Then** Canoe downloads a complete local file containing messages and timing metadata and zero secret values.
2. **Given** any assistant message in a chat, **When** the user clicks `Branch from here`, **Then** a new chat is created in the same Profile and Project copying messages up to that point.

---

### Edge Cases

- **LM Studio stopped or absent at boot**: Canoe starts normally, marks LM Studio `Offline / Stopped`, allows cloud API chats immediately, and offers `Start Server` when `lms` CLI is found.
- **Concurrent model load clicks**: Single-flight lock rejects overlapping `lms load` operations with `409 Conflict ("Model load already in progress")`.
- **Stream disconnect or tab switch mid-generation**: Generation continues in background virtual thread and saves to SQLite; switching back to `Chat` shows the up-to-date message immediately. Clicking `Stop` explicitly aborts generation.
- **Large code blocks over single-line SSE**: Newlines inside `<pre><code>` are encoded as `&#10;` prior to SSE single-line normalization so indentation is preserved byte-for-byte.
- **Port conflict on default `8787`**: CLI flag `--port <N>` or env `CANOE_PORT` selects an alternate loopback port; singleton `.canoe/server.json` detects an already-running Canoe instance.
- **Windows file lock during atomic secret/session save**: `AtomicFiles.writeAtomic` retries `ATOMIC_MOVE` up to 5 times with `40 * attempt` ms backoff on transient Windows `AccessDeniedException` / `FileSystemException`.

---

## 2. Functional Requirements

### Profiles, Projects & Meta-Prompts
- **FR-001**: System MUST seed a `Default` Profile on initial database creation and track the active Profile per browser session (defaulting to the last active Profile).
- **FR-002**: System MUST allow creating, renaming, editing global rules and default model for, switching, and deleting Profiles (preventing deletion of the last remaining Profile).
- **FR-003**: System MUST allow creating, renaming, editing model/sampling defaults for, archiving, and deleting Projects scoped to a single Profile.
- **FR-004**: System MUST provide a Meta-Prompts manager inside Project Settings supporting multiple named blocks per Project with fields `title`, `category`, `content`, `position`, `enabled`, and `revision`.
- **FR-005**: System MUST support reordering, enabling/disabling, editing (with `409` optimistic `revision` check), and deleting Project Meta-Prompts.
- **FR-006**: System MUST assemble the effective system prompt for a turn in deterministic order: Profile `global_rules` (if non-blank) -> enabled Project `MetaPrompt` blocks ordered by `position ASC` (when `chat.project_id` is non-null) -> Chat `system_override` (if non-blank), omitting the system message entirely when all layers are blank.
- **FR-007**: System MUST display a collapsible Effective System Prompt Inspector in the Chat view showing active layer names, total bytes, and estimated token count (`estimated` provenance).

### Chats & Streaming
- **FR-008**: System MUST support creating and running Standalone ("Quick") Chats directly under a Profile with `project_id = NULL`, outside of any Project.
- **FR-009**: System MUST support creating and running Project Chats bound to a `project_id` within the same Profile, plus moving an existing chat between `project_id = NULL` and any Project in that Profile.
- **FR-010**: System MUST stream assistant responses over SSE into stable per-message DOM targets at a coalesced rate of at most 20 updates/second, flushing immediately on completion, cancellation, or error.
- **FR-011**: System MUST extract and render model thinking/reasoning deltas (`reasoning_content`, `reasoning`, `thinking`, `reasoning_summary_text`) inside a collapsible `<details>` block distinct from final answer content, recording thinking duration.
- **FR-012**: System MUST render assistant Markdown server-side into XSS-escaped HTML (headings, lists, tables, blockquotes, inline code, fenced code blocks with copy buttons) while preserving literal newlines inside `<pre><code>` across SSE swaps.
- **FR-013**: System MUST allow cancelling an in-flight chat generation (`POST /chats/{id}/stop`), immediately closing the upstream HTTP stream and saving partial output with `finish_reason = cancelled`.
- **FR-014**: System MUST support pinning, renaming, archiving, branching from a message, deleting, exporting (Markdown and JSON), and full-text searching (`SQLite FTS5`) chats within the active Profile.

### Top Navigation & Operational Dashboard
- **FR-015**: System MUST render a persistent top navigation bar on every view containing the Profile Switcher, three primary tabs (**Chat**, **Dashboard**, **Models & Providers**), and a live SSE-updated LLM Status Pill.
- **FR-016**: System MUST support switching among the three primary tabs via htmx partial swaps (`< 50 ms` p95) with bookmarkable URLs (`/` or `/chat`, `/dashboard`, `/models`).
- **FR-017**: The Dashboard tab MUST display active local LM Studio server/model status, configured cloud provider status, current inference phase, post-TTFT Decode `tok/s`, Prefill `tok/s`, `TTFT ms`, context window usage, host CPU/RAM/Disk metrics, optional GPU/VRAM metrics, inline server-rendered `<svg>` history sparklines, per-provider token/request rollups, and recent requests.
- **FR-018**: System MUST compute Decode `tok/s` strictly over post-TTFT decode time (`duration_ms - ttft_ms` when `>= 250 ms`) and MUST label every Dashboard and message metric with its REA provenance (`measured`, `reported`, `estimated`, or `unavailable`).

### LM Studio Launcher & Multi-Provider Settings
- **FR-019**: System MUST seed an initial `LM Studio (Local)` provider connection (`http://127.0.0.1:1234/v1`, protocol `openai-chat`) on first run.
- **FR-020**: In the **Models & Providers** tab, when `lms` CLI is present on the host, System MUST allow checking LM Studio server status, starting/stopping the server, listing downloaded LLM models (`lms ls --llm --json`, excluding embedding/reranker models), and listing loaded models (`lms ps --json` enriched with `/api/v0/models` when reachable).
- **FR-021**: System MUST support launching/switching a local LM Studio model with configurable `contextLength`, `gpuOffload`, `parallel`, `ttlSeconds`, `speculativeDraftMtp`, `replaceLoaded`, and `identifier` via a two-step `Estimate Resources` (`--estimate-only` review token) and `Launch Model` (`lms load -y`) workflow, plus unloading (`lms unload`).
- **FR-022**: System MUST execute all external CLI calls (`lms`, optional `nvidia-smi`) exclusively via `ProcessBuilder` argument lists with explicit timeouts and bounded output buffers — never via shell string interpolation.
- **FR-023**: System MUST provide built-in provider catalog presets for **LM Studio**, **Google Gemini**, **OpenAI**, **Anthropic**, **Moonshot AI · Kimi** (with quick-add suggestion for **`kimi-k3.1-pro`**), **DeepSeek**, **OpenRouter**, and **Custom OpenAI-Compatible** endpoints.
- **FR-024**: System MUST implement three outbound streaming/discovery protocol adapters over native JDK `HttpClient` (`Redirect.NEVER`): `openai-chat`, `openai-responses`, and `anthropic`.
- **FR-025**: System MUST support both live `GET /models` discovery (including Anthropic cursor pagination) and manual arbitrary Model ID + Display Name addition on every provider connection.
- **FR-026**: System MUST store API keys exclusively in `.canoe/secrets/providers.secrets.json` with owner-only file permissions, expose only `apiKeySet: boolean` to views/JSON, invalidate retained keys when `baseUrl` or `protocol` is modified during edit, and redact credentials from all error messages and logs.

### Security, Accessibility & Operations
- **FR-027**: Server MUST bind to `127.0.0.1` only, validate `Host` (`421` on mismatch), validate loopback + `Origin` or `X-Canoe: 1` on mutating requests (`403` on mismatch), and send strict `'self'` CSP, `X-Content-Type-Options: nosniff`, and `Referrer-Policy: no-referrer` headers on all responses.
- **FR-028**: Gradle build MUST enforce a `checkVendor` task verifying SHA-256 digests of all vendored assets (`Bulma 1.0.4`, `htmx 2.0.11`, `sse 2.2.4`, `Bootstrap Icons 1.13.2`) and failing on any external URL in CSS/HTML.
- **FR-029**: UI MUST enforce light high-contrast styling (`17px` base font, `tabular-nums`, WCAG AA `>= 4.5:1` contrast across all semantic token pairs) and keyboard shortcuts (`Alt+1/2/3` tabs, `/` chat search, `Ctrl+Enter`/`Enter` send, `Escape` stop/close).
- **FR-030**: Database MUST record `schema_version` in `schema_meta` and refuse startup with an actionable message if an unknown newer schema version is encountered.

---

## 3. Key Entities

- **Profile**: Isolated user workspace owning projects, quick chats, global prompt rules, and default model selection.
- **Project**: Domain workspace inside a Profile owning default model/sampling overrides, an ordered stack of Meta-Prompts, and project chats.
- **MetaPrompt**: Named, categorized, toggleable, ordered prompt block belonging to a Project, versioned by `revision`.
- **Chat**: Conversation thread belonging to a Profile and optionally to a Project (`project_id` nullable), holding per-chat model/thinking preferences and token totals.
- **ChatMessage**: Single `user` or `assistant` turn record holding Markdown content, optional reasoning trace, model identity, token usage, `usage_source`, `ttft_ms`, `decode_tps`, and `finish_reason`.
- **ProviderConnection**: Configured local or remote LLM API endpoint (`kind`, `provider_id`, `name`, `base_url`, `protocol`, `reasoning_format`) linked by ID to `SecretVault` and owning `ProviderModel` rows.
- **LoadReview**: Ephemeral 90-second server-side preflight receipt binding reviewed LM Studio model launch parameters and `--estimate-only` output prior to `lms load`.
- **RequestTelemetry**: Audit record of one LLM request's latency, throughput, token counts, provenance, and outcome powering the Dashboard.

---

## 4. Measurable Success Criteria

- **SC-001 (Local Isolation)**: Browser makes zero network requests to non-loopback hosts; `checkVendor` and CSP header contract tests pass 100%.
- **SC-002 (UI Responsiveness)**: Local GET/POST/tab-switch endpoints respond in `< 50 ms` at p95 under a 1,000-request in-process benchmark.
- **SC-003 (Live Streaming Latency)**: Streamed LLM deltas and status transitions appear on SSE subscribers within `< 200 ms` of upstream arrival while preserving 100% of `<pre><code>` newlines.
- **SC-004 (Prompt Composition Accuracy)**: Project chats assemble Profile global rules + enabled Project meta-prompts in exact `position` order; standalone Quick Chats include zero project meta-prompts.
- **SC-005 (Multi-Provider Protocol Parity)**: Automated contract tests against mock SSE servers pass for LM Studio (`openai-chat`), Google Gemini (`openai-chat`), Moonshot Kimi `kimi-k3.1-pro` (`openai-chat`), DeepSeek `deepseek-reasoner` (`openai-chat` with reasoning), OpenAI (`openai-responses`), and Anthropic (`anthropic` with thinking).
- **SC-006 (Secret Zero-Leakage)**: Automated tests confirm API keys never appear in `canoe.sqlite`, any HTTP/SSE response body, exported chat files, or log outputs, and changing `baseUrl` clears retained credentials.
- **SC-007 (Accessibility & Readability)**: Automated WCAG relative-luminance test confirms `>= 4.5:1` contrast across all primary, muted, badge, button, and alert color pairs at `>= 17px` root font size.
- **SC-008 (Documentation Quality)**: Every Markdown document under `docs/` carries a valid STE summary scoring `>= 80%` on `SteChecker` with a `Remaining 20%` disclosure line.

## Summary (STE)

This specification defines seven user stories, thirty functional rules and eight test targets for Canoe. Users work inside profiles that hold projects with ordered meta-prompts and standalone quick chats. A top bar switches in under fifty milliseconds between Chat, the LLM status Dashboard and the Models tab. Canoe connects first to local LM Studio with safe model-launch controls and also connects to Google, OpenAI, Anthropic, Kimi K3.1 Pro and DeepSeek. API keys stay in a private host file and never appear in the browser or database.

**Remaining 20% (not STE100):** product, table, field and protocol names; the words "meta-prompt", "provenance", "optimistic", "loopback" and "luminance"; the MUST keywords.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
