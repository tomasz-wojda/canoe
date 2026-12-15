# Research: Baseline Groovy Chat, Dashboard and Model Settings Mapping

Input: `docs/meta-prompt.md` items 1–4, cross-referenced against `01-rea-architecture.md`, `02-strata-architecture.md`, and `03-worklog-dashboard-architecture.md`. Mode: RESEARCH (factual extraction and architectural correspondence observations only).

## 1. Requirement decomposition from `docs/meta-prompt.md`

| Ref | Statement in `docs/meta-prompt.md` | Observed domain entities & surfaces |
|---|---|---|
| MP-1a | "create a server (local) kind of dashboard with chat for llm" | Local HTTP + SSE web service bound to `127.0.0.1` serving both an interactive LLM chat interface and an operational dashboard. |
| MP-1b | "we need to have profile" | Top-level `Profile` entity isolating user workspaces, projects, standalone chats, default model preference, and profile-wide rules. |
| MP-1c | "and within a profile create a project" | `Project` entity owned by one `Profile` (`Profile 1 ── * Project`). |
| MP-1d | "that project's settings would have a space to add meta-prompts" | Project settings view storing one or more `MetaPrompt` blocks attached to the project's chats. |
| MP-1e | "but also outside of project new chats just like all the chatbots" | `Chat` entity owned by a `Profile` with optional `project_id = NULL` (standalone/general chat) or `project_id = <Project>` (project-scoped chat). |
| MP-2 | "reverse engineer repos/strata using repos/rea" | Evidence-classified reverse engineering of Strata (`02-strata-architecture.md`) using REA rules (`01-rea-architecture.md`). |
| MP-3 | "we need it in groovy let's say just like we have dashboard in repos/ai-worklog-scaleup" | Groovy + Gradle + Javalin 6.7.0 + `sqlite-jdbc` + vendored Bulma / htmx / SSE / Bootstrap Icons (`03-worklog-dashboard-architecture.md`). |
| MP-4a | "design of the chat in groovy with profiles and on top possibility to switch to dashboard so we could se status of the llm" | Persistent top navigation bar containing the active Profile selector, a live LLM status indicator, and top-level view switching between **Chat** and **Dashboard**. |
| MP-4b | "also we need a third tab to be able to do the settings for launching a different model (we connect initially to lm-studio)" | Third top-level tab (**Models / Settings**) seeded with local LM Studio (`http://127.0.0.1:1234/v1` + local `lms.exe` lifecycle control) to inspect, load, switch, and unload local models. |
| MP-4c | "possibility to add lets say Google API key or openai / anthropic ones or kimi k 3.1pro and maybe a deepseek on" | Multi-provider API connection manager supporting Google Gemini, OpenAI, Anthropic, Moonshot AI (Kimi, including `kimi-k3.1-pro`), and DeepSeek API keys and endpoints. |

## 2. Structural correspondence across reference repositories

```mermaid
flowchart TB
  subgraph TopBar["Top Navigation Bar (always visible)"]
    PS["Profile Switcher"]
    T1["Tab 1: Chat"]
    T2["Tab 2: Dashboard (LLM Status)"]
    T3["Tab 3: Models & Providers"]
    ST["Live Model & Phase Badge"]
  end

  subgraph Tab1Surface["Tab 1: Chat Surface"]
    SB["Sidebar: New Quick Chat (no project) + Projects List + Project Settings (Meta-Prompts)"]
    TR["Conversation Transcript + Streaming Reply + Metrics"]
    CP["Composer + Model Override Picker + Stop"]
  end

  subgraph Tab2Surface["Tab 2: Dashboard Surface"]
    MS["Active Model State, Phase & Load Status"]
    TM["Throughput (Decode/Prefill tok/s, TTFT), Context & Host Hardware"]
    RQ["Recent Requests & Per-Provider Token Totals"]
  end

  subgraph Tab3Surface["Tab 3: Models & Providers Surface"]
    LMS["LM Studio Local Launcher (lms ls / ps / load / unload / server)"]
    API["API Connections (Google, OpenAI, Anthropic, Kimi K3.1 Pro, DeepSeek, Custom)"]
  end

  T1 --> Tab1Surface
  T2 --> Tab2Surface
  T3 --> Tab3Surface
```

## 3. Baseline observations mapping Strata capabilities to the Groovy stack

| Subsystem | Observed in `repos/strata` | Observed in `repos/ai-worklog-scaleup` | Baseline Groovy Synthesis Observation |
|---|---|---|---|
| Web transport & UI rendering | Node `http` + React 19 SPA (`app/host`) | Javalin 6.7.0 (`useVirtualThreads = true`) + server-rendered `Views.groovy` + htmx 2.0.11 + SSE 2.2.4 | Top tabs (`Chat`, `Dashboard`, `Models & Providers`) map to server-rendered views/fragments swapped via htmx with SSE live updates over `/events`. |
| Hierarchy & prompt scoping | `Workspace` folder grouping + global `AGENTS.md` (`user-rules.mjs`); no `Profile -> Project -> MetaPrompt` hierarchy | Single-engineer workspace config (`Config.groovy`) | Requires a relational hierarchy in SQLite: `Profile` -> optional `Project` (with project settings & `MetaPrompt` records) -> `Chat` -> `ChatMessage`, where standalone chats belong directly to `Profile` (`project_id IS NULL`). |
| Initial local LLM backend | Probes `http://127.0.0.1:1234/v1/models` for LM Studio (`inference.mjs:27`); filters embedding/reranker/audio IDs (`inference.mjs:31`) | External CLI runner via `ProcessBuilder` argument lists (`CliRunner.groovy`) | Initial connection talks HTTP/SSE to LM Studio `http://127.0.0.1:1234/v1` (`java.net.http.HttpClient`) and uses `ProcessBuilder` against `%USERPROFILE%\.lmstudio\bin\lms.exe` to list on-disk models, estimate resources, load/switch models, and unload models. |
| Cloud LLM providers | `PROVIDER_CATALOG` (`model-providers.mjs:11-32`) covers OpenAI (`openai-responses`), Anthropic (`anthropic`), Google Gemini (`openai-chat`), Moonshot AI · Kimi (`openai-chat`), DeepSeek (`openai-chat`) | None (no LLM HTTP client in `ai-worklog-scaleup`) | Three protocol adapters in Groovy (`openai-chat`, `openai-responses`, `anthropic`) cover LM Studio plus all five named cloud providers (`Google`, `OpenAI`, `Anthropic`, `Moonshot Kimi K3.1 Pro`, `DeepSeek`). |
| Secret storage | `model-providers.json` mode `0600` on host; browser receives `apiKeySet: boolean`; blank key on edit preserves key only if `baseUrl` + `protocol` unchanged (`model-providers.mjs:52,129-131`) | Principle V: credentials never appear in UI, logs, state files, or documents (`constitution.md:52`) | Host-only private credentials file outside SQLite chat tables, masked to `apiKeySet` boolean in Groovy view models and redacted in logs. |
| LLM status dashboard | `Monitor.tsx` + `monitor-dashboard.mjs`: phase (`idle/reading/thinking/generating/loading/error`), decode tok/s, prefill tok/s, TTFT, context tokens, GPU/VRAM/CPU/RAM, request log, provenance tags (`Measured/Estimated/Unavailable`) | `Views.groovy` calm cards + `EventHub` 15 s heartbeat + `< 1 s` SSE fragment push | Dashboard tab subscribes to SSE events (`llm-status`, `telemetry`, `requests`) and renders provenance-tagged metric cards and recent request history without layout jumps. |

## 4. Open design dimensions entering `MODE: INNOVATE`

The baseline research establishes all factual building blocks and leaves six design spaces for `MODE: INNOVATE` exploration (without committing prematurely in RESEARCH mode):

1. **Meta-prompt structure within a Project**: single text block vs ordered, toggleable, role-tagged meta-prompt layers with profile inheritance and token-budget visibility.
2. **Real-time token streaming over Groovy + Javalin + htmx SSE**: token-delta append strategy that preserves Markdown formatting, code-block newlines (`&#10;`), and thinking/reasoning blocks (`reasoning_content` / `thinking`) under strict `script-src 'self'; style-src 'self'` CSP.
3. **LM Studio model-launch safety and UX**: direct immediate load vs Strata/REA two-step resource preflight (`lms load --estimate-only`) before unloading/loading multi-gigabyte models.
4. **Provider protocol normalization**: handling `kimi-k3.1-pro` and newer model IDs when provider `/models` endpoints omit or paginate entries, plus reasoning-effort mapping across DeepSeek, Kimi, OpenAI, Anthropic, and Gemini.
5. **Persistence split**: pure SQLite WAL database vs hybrid SQLite + private credential store + exportable Markdown/JSON transcripts.
6. **Host hardware & LM Studio telemetry fusion**: combining LM Studio REST (`/api/v0/models`, `/v1/models`), `lms ps --json`, stream timing measurements, and Windows/POSIX GPU (`nvidia-smi`) / JVM OS sensors under REA Evidence Honesty rules.

## Summary (STE)

This document maps the ten requirements in `docs/meta-prompt.md` to facts from `strata` and `ai-worklog-scaleup`. The app needs profiles, projects with meta-prompts, standalone chats, and three top tabs: Chat, Dashboard and Models. Groovy with Javalin, SQLite, Bulma and htmx provides the local server and UI. Three protocol adapters cover LM Studio, Google, OpenAI, Anthropic, Kimi and DeepSeek. Six open design topics move next to the innovation phase.

**Remaining 20% (not STE100):** product, file, class and protocol names; the words "meta-prompt", "hierarchy", "adapter", "telemetry", "preflight" and "provenance"; the tables and the diagram.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
