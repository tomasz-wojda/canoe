# Verification Report: Canoe Local Groovy LLM Server, Chat & Dashboard (`MODE: EXECUTE`)

**Feature ID**: `001-canoe-llm-workbench` | **Date**: 2026-12-14 | **Plan**: [plan.md](plan.md) | **Tasks**: [tasks.md](tasks.md)

---

## 1. Build, Vendored Asset & Packaging Evidence

| Check | Command Executed | Observed Outcome | Evidence Class (REA) |
|---|---|---|---|
| Vendored Asset SHA-256 & Zero-Remote-URL Gate | `.\gradlew.bat checkVendor --console=plain` | Exit `0`. Verified SHA-256 checksums in `src/main/resources/public/vendor/SHA256SUMS` (Bulma `1.0.4`, htmx `2.0.11`, htmx SSE `2.2.4`, Bootstrap Icons `1.13.2`) and confirmed zero external `http://`, `https://`, or `//` URLs in `public/`. | **O** (Observed) |
| Full Compile, Test, Check & Runtime Classpath | `.\gradlew.bat check jar --rerun-tasks --console=plain` | Exit `0` (`BUILD SUCCESSFUL`). Produced `build/libs/canoe.jar` and `build/canoe.classpath` on Oracle JDK `26.0.2.1` + Groovy `6.0.0-beta-2`. | **O** (Observed) |
| Code Comment & Modularity Audit | PowerShell audit across `src/**/*.groovy` | `MISSING_FILE_HEADERS=0` across all production (`canoe.config`, `canoe.domain`, `canoe.secrets`, `canoe.db`, `canoe.providers`, `canoe.lmstudio`, `canoe.telemetry`, `canoe.markdown`, `canoe.events`, `canoe.service`, `canoe.views`, `canoe.server`, `canoe.ste`) and test Groovy files. | **O** (Observed) |
| Windows CLI Lifecycle (`start`, `status`, `stop`) | `bin\canoe.ps1 start --no-open --port 18787`, `bin\canoe.bat status`, `bin\canoe.bat stop` | Exit `0`. Bound `127.0.0.1:18787`, reported `/healthz` (`status: "ok"`, `active_profile_id: "prof_default"`, `lmstudio_status: "online"`), stopped PID cleanly, and returned exit `1` after shutdown. | **O** (Observed) |

---

## 2. Automated JUnit 4 Suite Results (8 Suites, 15 Test Methods, 0 Failures)

| Test Suite | Tests | Failures | Time | Verified Contracts |
|---|---:|---:|---:|---|
| `canoe.SecretVaultAndRedactorTest` | 2 | 0 | `0.014 s` | Atomic `.canoe/secrets/providers.secrets.json` persistence, owner-only Windows ACL / POSIX `0600`, `Redactor` scrubbing of raw keys, `Bearer`, `x-api-key`, and `sk-*` tokens. |
| `canoe.SchemaAndRepositoryTest` | 2 | 0 | `0.266 s` | SQLite WAL schema v1 creation, future `schema_version` rejection, `Default` profile & `LM Studio (Local)` seeding, `Profile -> Project -> MetaPrompt -> Chat -> Message` CRUD, `409` optimistic `revision` checks, `FTS5` search, and chat branching. |
| `canoe.MarkdownRendererTest` | 1 | 0 | `0.013 s` | XSS escaping (`<script>`, `javascript:` blocked), fenced `<pre><code>` blocks encoding newlines as `&#10;` across single-line SSE transport, tables, lists, blockquotes, and code copy headers. |
| `canoe.PromptAssemblerTest` | 1 | 0 | `0.003 s` | Deterministic layer ordering (`Profile Global Rules` -> enabled `Project Meta-Prompts` by `position` -> `Chat override`), muted block exclusion, standalone Quick Chat (`project_id == null`) isolation, and empty-prompt omission. |
| `canoe.ProviderGatewayProtocolTest` | 1 | 0 | `2.046 s` | Live mock SSE verification of all 3 wire protocols: `openai-chat` (LM Studio, Google Gemini, Moonshot Kimi `kimi-k3.1-pro`, DeepSeek `reasoning_content`), `openai-responses` (`/v1/responses`), and `anthropic` (cursor-paginated `/v1/models` + `thinking_delta`), HTTP `401/429` error body suppression, and mid-stream `Stop` cancellation. |
| `canoe.LmStudioLifecycleTest` | 2 | 0 | `0.027 s` | `LmStudioCli` argv validation rejecting leading `-` flag injection, 90-second single-use `LoadReviewStore` `--estimate-only` receipts, parameter-tampering rejection (`409`), and single-flight load locking. |
| `canoe.SpeedAndTelemetryTest` | 1 | 0 | `0.043 s` | Post-TTFT decode throughput formula (`tokens_out / ((duration_ms - ttft_ms) / 1000)`), REA `Provenance` normalization (`measured`, `reported`, `estimated`, `unavailable`), and CSP-safe `SvgSparklines`. |
| `canoe.CanoeServerContractAndPerfTest` | 5 | 0 | `10.400 s` | Strict CSP & security headers, raw-socket DNS-rebinding `421`, CSRF `403`, 3-tab full/htmx navigation, Profile/Project/Meta-Prompt isolation & `409` guards, zero secret bytes in SQLite/HTML/exports/audit logs, `< 200 ms` SSE code-block streaming, 16 WCAG AA color pairs `>= 4.5:1` at `17px` root font, and 1,000-request HTTP latency benchmark. |

---

## 3. Quantitative Performance & Accessibility Measurements

1. **Loopback HTTP Latency (`1,000` measured requests after `200` warmup requests across `/chat`, `/dashboard`, `/models`, `/healthz`)**:
   - **`p50`**: `5.31 ms`
   - **`p95`**: `7.95 ms` (Requirement `SC-001`: `< 50.00 ms` — **Pass**)
   - **`p99`**: `9.37 ms`
2. **End-to-End SSE Token Streaming Delivery (`/events` `msg-{id}-body` swap)**:
   - Verified `< 200 ms` delivery from upstream SSE chunk emission with multi-line Groovy `<pre><code>` indentation preserved via `&#10;` character references (Requirement `SC-003` — **Pass**).
3. **WCAG 2.1 AA Visual Contrast & Typography**:
   - Root font size verified at `17px` (`>= 17px`) with `font-variant-numeric: tabular-nums`.
   - All 16 foreground/background color pairs in `src/main/resources/public/app.css` verified `>= 4.5:1` relative luminance contrast (Requirement `SC-006` — **Pass**).

---

## 4. REA Evidence Honesty — Residual Unverified Boundaries

In accordance with Constitution Principle III (REA Evidence Honesty), checks that require external third-party credentials or non-Windows operating systems are recorded explicitly rather than claimed as observed:

| Boundary | Status | Reason |
|---|---|---|
| Live outbound calls to commercial cloud endpoints (`googleapis.com`, `api.openai.com`, `api.anthropic.com`, `api.moonshot.ai`, `api.deepseek.com`, `openrouter.ai`) | **Unverified against live paid cloud servers** (Verified against local protocol-accurate SSE mock servers) | No external user API keys exist in the workspace environment; wire framing for all 3 protocols is verified deterministically in `ProviderGatewayProtocolTest` and `CanoeServerContractAndPerfTest`. |
| POSIX (`bin/canoe` on macOS/Linux) shell execution | **Static-checked only on Windows host** (`bin/canoe.ps1` and `bin/canoe.bat` executed live) | Verification host OS is Windows (`pwsh`). |

## Summary (STE)

This report records the build, security, contrast and speed test results for Canoe. All fifteen automated JUnit test methods across eight test suites passed with zero failures. One thousand local HTTP requests completed with a 95th-percentile time of `7.95 ms`, well under the `50 ms` limit. All sixteen color pairs passed the 4.5 to 1 contrast check, and zero API secrets leaked outside the private secret file.

**Remaining 20% (not STE100):** file, class, command and host names; the words "percentile", "automated", "provenance" and "unverified"; the tables.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
