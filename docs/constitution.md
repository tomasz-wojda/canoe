<!--
Sync Impact Report
- Version change: none -> 1.0.0 (initial ratification)
- Added sections: Core Principles I-VII; Technology and Modularity Constraints; Workflow and Quality Gates; Governance
-->
# Canoe Constitution

## Core Principles

### I. Local-Only Boundary and Secret Isolation

- The Canoe HTTP and SSE server MUST bind exclusively to `127.0.0.1` by default and MUST enforce `Host` header validation (`421 Misdirected Request`), loopback + `Origin` / `X-Canoe: 1` validation (`403 Forbidden`), and a strict Content-Security-Policy allowing zero external browser assets (`default-src 'self'; connect-src 'self'`).
- All browser assets (Bulma, htmx, htmx SSE extension, Bootstrap Icons) MUST be vendored locally and verified by SHA-256 checksums during every Gradle build. No CDN and no remote web fonts are permitted.
- Provider API keys MUST be stored exclusively in an OS-restricted host vault file (`.canoe/secrets/providers.secrets.json`) and MUST NEVER appear in `canoe.sqlite`, HTML pages, SSE events, error banners, or logs. Outbound LLM HTTP calls MUST disable automatic HTTP redirects (`Redirect.NEVER`).

Rationale: Canoe holds cloud API keys and private prompts on a developer workstation; the browser and database must never leak credentials.

### II. Scoped Profile, Project and Chat Isolation

- Every Project and every Chat MUST belong to exactly one `Profile`. Switching profiles MUST scope the visible projects, standalone chats, active chat transcript, and default model selection to that profile.
- Every Project MUST own an ordered stack of composable `MetaPrompt` blocks in its Project Settings.
- Standalone ("Quick") Chats (`project_id IS NULL`) MUST operate directly under a `Profile` without requiring a Project, applying only profile-level global rules (if any).

Rationale: users need both deep domain-prompted project workspaces and zero-friction general-purpose chats without cross-project prompt bleed.

### III. Evidence Honesty in Telemetry and Usage

- Every Dashboard and Chat metric MUST carry its truth provenance (`measured`, `reported`, `estimated`, or `unavailable`), following the REA evidence model.
- Missing sensors (such as GPU temperature when no supported probe exists, or token counts omitted by an upstream stream) MUST be displayed as `Unavailable` and MUST NEVER be fabricated or shown as `0`.
- Decode speed (`tok/s`) MUST be computed over generation time after Time-to-First-Token (`TTFT`), never over total wall time that includes prompt prefill.

Rationale: operators make model-sizing and provider decisions from dashboard telemetry; silent estimates or fake zeroes cause wrong decisions.

### IV. Plan-Before-Mutate Model Lifecycle

- Local model lifecycle mutations against LM Studio (`load`, `switch`, `unload`, `server start/stop`) MUST run exclusively via bounded `ProcessBuilder` argument lists (never shell command strings).
- Loading or switching a local model SHOULD support a read-only resource preflight (`lms load --estimate-only`) backed by a short-lived server-side review token, and revision-checked mutations on settings and meta-prompts MUST reject stale overwrites with HTTP `409 Conflict`.

Rationale: multi-gigabyte model loads can exhaust VRAM or system RAM; reviewing resource impact first prevents host stalls.

### V. Protocol Parity Without Dependency Bloat

- Canoe MUST connect initially to local LM Studio (`http://127.0.0.1:1234/v1`) and MUST support adding cloud and custom endpoints (Google Gemini, OpenAI, Anthropic, Moonshot AI · Kimi including Kimi K3.1 Pro, DeepSeek, OpenRouter, Custom) through three clean native JDK `HttpClient` protocol adapters (`openai-chat`, `openai-responses`, `anthropic`).
- No vendor-specific LLM Java SDKs may be added to the runtime classpath.

Rationale: three standard wire protocols cover the entire local and cloud LLM ecosystem while keeping startup fast and dependencies minimal.

### VI. Calm, High-Contrast Server-Rendered UI

- The interface MUST run as Groovy with Javalin, rendering escaped HTML views and streaming updates over Server-Sent Events (SSE) with htmx — no client SPA framework and no frontend build step.
- Top-level navigation MUST keep three primary views one click or shortcut away at all times: **Chat**, **Dashboard**, and **Models & Providers**, alongside the **Profile Switcher** and **Live LLM Status Pill**.
- All foreground/background color pairs MUST meet WCAG AA contrast (`>= 4.5:1`) with `17px` base typography, `tabular-nums` for telemetry, and calm updates free of layout jumps.

Rationale: long prompt-engineering and debugging sessions demand fast, legible, low-fatigue screens.

### VII. Modular Code, Full Documentation and Plain Summaries

- Dependencies MUST flow inward (`domain` -> `db/secrets/providers/lmstudio/telemetry/markdown` -> `application services` -> `views/events/server`).
- Every source file MUST begin with a file-purpose comment block; every function MUST have a comment block documenting purpose, inputs, and outputs; non-obvious logic and external function calls MUST carry explanatory inline comments.
- Every project document under `docs/` MUST conclude with an ASD-STE100 `## Summary (STE)` section and a `**Remaining 20% (not STE100):**` disclosure line.

Rationale: modular black-box files and explicit contracts keep the system maintainable across human and AI contributors.

## Technology and Modularity Constraints

- Runtime: JDK 26+ (compatible with JDK 21+), Groovy 5/6 (with local `C:\software\opt\groovy` / `GROOVY_HOME` detection and Maven Central fallback), Gradle, Javalin `6.7.0`, `sqlite-jdbc:3.45.1.0`, `slf4j-nop:2.0.16`.
- Target platforms: Windows 10/11 (primary verified host) and POSIX (macOS / Linux) with cross-platform path, ACL, and launcher handling.
- All project documentation lives under `docs/`. Every chat prompt input and output is logged to `prompt.log` at workspace root.

## Workflow and Quality Gates

- All codebase work follows the four-mode protocol: `RESEARCH`, `INNOVATE`, `PLAN`, `EXECUTE`, transitioning only on explicit `MODE:` instructions.
- `checkVendor` MUST pass before resources compile.
- Unit and in-process HTTP/SSE contract tests (including security header, DNS-rebinding `421`, CSRF `403`, secret-masking, WCAG contrast `>= 4.5`, and `< 50 ms` p95 latency tests) MUST pass before completion.

## Governance

- This constitution governs all specifications, designs, plans, and implementations in the `canoe` workspace.
- Every implementation plan MUST include a Constitution Check table against Principles I–VII.

**Version**: 1.0.0 | **Ratified**: 2026-12-14 | **Last Amended**: 2026-12-14

## Summary (STE)

This constitution sets seven core rules for Canoe. The server stays on the local machine and keeps API keys in a private host file. Profiles own projects with meta-prompts and also standalone quick chats. Dashboard numbers always state their true source. Model loads use safe process lists and preflight checks. Three HTTP protocols connect LM Studio and cloud LLMs without vendor libraries. Every file is modular, documented and tested.

**Remaining 20% (not STE100):** product, library, header and protocol names; the words "provenance", "preflight", "loopback", "composable" and "telemetry"; the MUST/SHOULD keywords.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
