# Research: Consolidated REA Findings & Residual Unknowns Ledger

Mode: RESEARCH. Consolidates key cross-repository evidence records and tracks residual unknowns per REA (`repos/rea/src/domain/residualUnknown.ts` and `evidenceCompletionLedger.ts`).

## 1. Cross-Repository Evidence Summary

| Ledger ID | Domain | Fact Class | Claim | Primary Evidence |
|---|---|---|---|---|
| EV-01 | Method | Observed | REA directs source-tree investigations to use standard repository inspection while preserving observed/derived/inferred/unknown provenance and non-pass semantics for `unknown/unsupported/truncated`. | `repos/rea/.agents/skills/reverse-engineer-anything/SKILL.md:10-14`, `src/domain/evidenceCompletionLedger.ts:15-21,62-78` |
| EV-02 | Architecture | Observed | REA enforces inward dependency flow (`domain -> providers -> application -> adapters`) and single-owner boundary parsing. | `repos/rea/AGENTS.md:23-27,33` |
| EV-03 | Supervision | Observed | REA bounds child-process output and refuses PID-only process signaling without ownership proof. | `repos/rea/AGENTS.md:25`, `src/process/ProcessOwnership.ts:41-78` |
| EV-04 | Stack | Observed | `ai-worklog-scaleup` runs Javalin `6.7.0` (virtual threads, `127.0.0.1`), `sqlite-jdbc:3.45.1.0`, `slf4j-nop:2.0.16`, pure Groovy HTML views (`Views.groovy`), Bulma `1.0.4`, htmx `2.0.11`, SSE `2.2.4`, and Bootstrap Icons `1.13.2`. | `repos/ai-worklog-scaleup/build.gradle:18-29`, `DashboardServer.groovy:35-46`, `vendor/SHA256SUMS:1-9` |
| EV-05 | Security | Observed | `ai-worklog-scaleup` enforces five local defenses: loopback bind, `Host` check (`421`), `Origin` / custom header check (`403`), strict `'self'` CSP + `htmx-config` `includeIndicatorStyles:false`, and build-time `checkVendor` SHA-256 + remote-URL rejection. | `DashboardServer.groovy:27-59,128-148`, `Views.groovy:6-7,34`, `build.gradle:53-101` |
| EV-06 | SSE Framing | Derived | `EventHub.broadcast` collapses `\r?\n` to spaces for single-line SSE frames; preformatted code blocks in chat fragments require newline preservation (`&#10;` or multi-line `data:` framing). | `repos/ai-worklog-scaleup/src/main/groovy/ai/worklog/scaleup/events/EventHub.groovy:30-35` |
| EV-07 | Host Toolchain | Observed | Target Windows host has Java `26.0.2.1`, Groovy `6.0.0-beta-2` (`C:\software\opt\groovy\groovy-6.0.0-beta-2`) and `4.0.24` (`GROOVY_HOME=c:\software\groovy\groovy-4.0.24`), Gradle `9.2.0` and `9.7.1` in `~/.gradle/wrapper/dists`, and LM Studio + `%USERPROFILE%\.lmstudio\bin\lms.exe`. | Host probe 2026-12-14 |
| EV-08 | Local LLM | Observed | `lms.exe` natively exposes `ls --llm --json`, `ps --json`, `server start|stop|status --json`, `load` (`--estimate-only`, `-c`, `--gpu`, `--parallel`, `--ttl`, `--speculative-draft-mtp`, `--identifier`, `-y`), and `unload` (`--all` or id). | `lms.exe --help` probe 2026-12-14 |
| EV-09 | Cloud LLMs | Observed | Strata covers OpenAI, Anthropic, Google Gemini, Moonshot AI (Kimi), DeepSeek, OpenRouter, and local LM Studio `:1234/v1` with just three wire protocols (`openai-chat`, `openai-responses`, `anthropic`). | `repos/strata/app/host/server/model-providers.mjs:11-33`, `inference.mjs:24-28` |
| EV-10 | Secret Safety | Observed | Strata stores API keys only on disk (`0600`), exposes only `apiKeySet: boolean` to the browser, refuses HTTP redirects (`redirect: 'error'`), suppresses raw upstream error bodies, and clears stored keys if `baseUrl` or `protocol` changes on edit. | `repos/strata/app/host/server/model-providers.mjs:52,129-133,164-173` |
| EV-11 | Speed Metrics | Observed | Strata calculates decode speed strictly after first token arrival (`tokensOut / ((durationMs - ttftMs) / 1000)`), tracks TTFT separately, and labels every telemetry value with its source (`reported/measured/estimated/unavailable`). | `repos/strata/app/host/server/model-providers.mjs:39-44`, `Monitor.tsx:26` |
| EV-12 | Mutations | Observed | Strata's management protocol requires two-phase `plan -> execute` reviews carrying optimistic preconditions (`revision`, instance identity) for engine and profile mutations. | `repos/strata/docs/MANAGEMENT_PROTOCOL.md:13-53` |

## 2. Residual Unknowns Ledger

Statuses follow `residualUnknown.ts`: `open`, `investigating`, `blocked`, `contradicted`, `resolved`. No `open` item is counted as verified.

| Unknown ID | Domain | Severity | Status | Question | Impact on Design / Plan | Recommended Probe (in `MODE: EXECUTE`) |
|---|---|---|---|---|---|---|
| UNK-01 | `lmstudio-runtime` | medium | `open` | Is the LM Studio local HTTP server currently running on `127.0.0.1:1234` with at least one downloaded GGUF model on this host? | Design MUST degrade gracefully when LM Studio is stopped or has zero loaded models, surfacing explicit status (`Server stopped` / `No model loaded`) and a `Start Server` / `Load Model` control rather than failing startup. | Run `lms server status --json` and `lms ls --llm --json` during integration verification (`quickstart.md` V3). |
| UNK-02 | `provider-catalog` | low | `open` | What exact model identifier string does Moonshot AI advertise on `/v1/models` for "kimi k 3.1pro" (`kimi-k3.1-pro` vs regional alias)? | Provider model configuration MUST allow both live `GET /models` discovery AND manual arbitrary Model ID entry + pre-seeded editable suggested IDs (`kimi-k3.1-pro`, `kimi-k2-0905-preview`) so model-ID naming changes never block usage. | Live `POST /providers/discover` with a valid Moonshot API key (`quickstart.md` V9). |
| UNK-03 | `host-groovy-build` | medium | `resolved` | Why does `GROOVY_HOME` point to `groovy-4.0.24` while `groovy --version` reports `6.0.0-beta-2` on `PATH`, and does `groovy-4.0.24/lib` contain `junit-4*.jar`? | Verified during host probe: `C:\software\opt\groovy\groovy-6.0.0-beta-2` is on `PATH` while `GROOVY_HOME` points to `groovy-4.0.24`. Relying purely on `GROOVY_HOME/lib` for `junit-4*.jar` is brittle on Windows/Java 26 (`groovy-4.0.24` bytecode targets older JDKs than JDK 26). `build.gradle` MUST resolve Groovy 5/6 (`C:\software\opt\groovy\groovy-6.0.0-beta-2` or Maven Central fallback `org.apache.groovy:groovy-*`) and explicit Maven `junit:junit:4.13.2` for deterministic builds on JDK 26. | Verified via `Get-ChildItem c:\software\opt\groovy` and `java -version` (EV-07). |
| UNK-04 | `gpu-telemetry` | low | `open` | Which GPU vendor (NVIDIA vs AMD vs Intel) is installed on this Windows host, and is `nvidia-smi` on `PATH`? | Hardware monitor MUST probe `nvidia-smi` optionally with a 1.5 s timeout and mark unavailable GPU sensors as `unavailable` (never `0` or fake numbers), while always reporting JVM `OperatingSystemMXBean` CPU/RAM and LM Studio model telemetry. | Probe `nvidia-smi --query-gpu=...` in `HardwareMonitorTest` with stubbed and live modes (`quickstart.md` V7). |

## Summary (STE)

Twelve evidence records summarize the facts from all three repositories and the local Windows machine. Three open unknowns remain: live LM Studio server state, Moonshot's exact model ID string for Kimi K3.1 Pro, and the local GPU vendor. Host probes resolve one build unknown about `GROOVY_HOME` on JDK 26. The design handles every open unknown without guesswork or fake values.

**Remaining 20% (not STE100):** product, file, flag and class names; the words "provenance", "semantics", "precondition", "telemetry" and "fallback"; the tables.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
