# Canoe quickstart and validation

## 1. Prerequisites

Use JDK 21 or newer. The checkout uses Gradle 9.7.1 and Groovy 5.0.6. For an explicit local override only, set `CANOE_GROOVY_HOME` to a Groovy 5 or 6 installation. Leave it unset for release builds. The wrapper downloads dependencies on the first run.

## 2. Build and launch

1. **Build and run all verification gates** (runs `checkVendor`, compiles Groovy, executes unit/protocol/accessibility/latency tests, and writes `build/libs/canoe.jar` + `build/canoe.classpath`):
   - Windows PowerShell: `.\gradlew.bat check jar`
   - macOS / Linux: `./gradlew check jar`
2. **Start Canoe local server** (binds `http://127.0.0.1:8787`, creates `.canoe/canoe.sqlite` and `.canoe/server.json`, and opens browser unless `--no-open` is passed):
   - Windows PowerShell: `.\bin\canoe.ps1 start` (or `.\bin\canoe.bat start --port 8787`)
   - macOS / Linux: `./bin/canoe start`
3. **Check running server status**:
   - Windows PowerShell: `.\bin\canoe.ps1 status`
   - macOS / Linux: `./bin/canoe status`
4. **Open UI in default browser**:
   - Windows PowerShell: `.\bin\canoe.ps1 open`
5. **Stop running server cleanly**:
   - Windows PowerShell: `.\bin\canoe.ps1 stop`

---

## 3. Runtime Files & Logs

| Path | Description |
|---|---|
| `.canoe/canoe.sqlite` | SQLite WAL database holding profiles, projects, meta-prompts, chats, FTS5 index, and request telemetry |
| `.canoe/secrets/providers.secrets.json` | Owner-only host file holding provider API keys (never stored in SQLite) |
| `.canoe/server.json` | Running server `{pid, host, port, started_at}` record |
| `.canoe/logs/canoe-actions.jsonl` | Redacted operational audit log |
| `.canoe/server.lock` | Exclusive process lock. The file may remain after shutdown. |

---

### Packaged deployment

Run `gradlew.bat check distZip` on Windows or `./gradlew check distZip` on POSIX. Extract `build/distributions/canoe.zip` and keep its `bin` and `lib` together. Use the packaged launcher with `start --no-open` from a private working directory. Keep the same data path for start, status and stop. Set `CANOE_DATA_DIR` to an absolute path for a stable location across upgrades. Set `CANOE_PORT` or pass `--port` to change the default 8787. Port 0 asks the OS for a free port.

Before migration, stop the application and back up the **entire** data directory to a private location. Keep the database and vault from the same backup. For rollback, stop the new build and point the old build at a separate copy of the pre-upgrade backup. Keep the newer directory until restoration is verified. Chats created since the backup will remain in the newer directory.

### Remote LM Studio

The local preset uses `http://127.0.0.1:1234/v1`. The remote preset's private IP is an example. Replace it with the intended server's OpenAI-compatible base URL, check the connection, and choose a discovered or manual model. Use authenticated HTTPS when crossing a network. HTTP carries prompts and any supplied key in clear text. The local launcher controls the local host only. Changing a destination or protocol requires re-entering any needed key.

Profiles share one local application. Keep it on loopback. Do not expose it through a public proxy. The workspace's tracked `prompt.log` is a development record. Do not put keys or private transcripts there.

## 4. End-to-End Validation Matrix (`V1`–`V15`)

| ID | Scenario | Expected Result | Spec Ref | Automated Test |
|---|---|---|---|---|
| V1 | First boot on empty `.canoe/` | `Default` profile and `LM Studio (Local)` (`http://127.0.0.1:1234/v1`) are seeded; `GET /healthz` returns `status: "ok"`. | FR-001, FR-019 | `SchemaAndRepositoryTest` |
| V2 | Profile isolation | Creating profile `Work` and switching between `Default` and `Work` isolates projects, quick chats, and default models completely. | US1, FR-002 | `CanoeServerContractAndPerfTest` |
| V3 | Project meta-prompt stack | Adding 3 meta-prompts in Project Settings, disabling 1, and reordering updates the Effective Prompt Preview and outbound `system` message in exact `position` order. | US2, FR-004..007 | `PromptAssemblerTest` |
| V4 | Optimistic concurrency on meta-prompt | Saving a meta-prompt with a stale `ifRevision` returns a `409 Conflict` notice without overwriting newer content. | US2, FR-005 | `SchemaAndRepositoryTest` |
| V5 | Standalone Quick Chat outside projects | Clicking `+ New Quick Chat` creates a chat with `project_id = NULL` and sends zero project meta-prompts upstream. | US3, FR-008 | `CanoeServerContractAndPerfTest` |
| V6 | Streaming Markdown, reasoning & code newlines | Streamed `reasoning_content` / `thinking` renders in `<details>` and multi-line `<pre><code>` blocks retain 100% of newlines across single-line SSE updates. | US3, FR-010..012 | `MarkdownRendererTest`, `CanoeServerContractAndPerfTest` |
| V7 | Mid-stream `Stop` cancellation | Clicking `Stop` closes upstream HTTP stream within 250 ms, retains partial text, and sets `finish_reason = cancelled`. | US3, FR-013 | `ProviderGatewayProtocolTest` |
| V8 | Top-bar 3-tab navigation | Switching among `Chat`, `Dashboard`, and `Models & Providers` swaps `#main-view` in `< 50 ms` without closing `/events`. | US4, FR-015..016 | `CanoeServerContractAndPerfTest` |
| V9 | Dashboard telemetry & REA provenance | Dashboard renders active model state, post-TTFT Decode `tok/s`, TTFT, inline `<svg>` sparklines, request ledger, and `Unavailable` (never `0`) for missing sensors. | US4, FR-017..018 | `SpeedAndTelemetryTest` |
| V10 | LM Studio two-step model launch | `Estimate Resources` runs `lms load --estimate-only` issuing a 90 s review token; `Launch Model` executes `lms load -y` via `ProcessBuilder` argv list. | US5, FR-020..022 | `LmStudioLifecycleTest` |
| V11 | Cloud provider protocol parity | Mock SSE tests pass for Google Gemini, Moonshot Kimi (`kimi-k3.1-pro`), DeepSeek (`deepseek-reasoner`), OpenAI (`/v1/responses`), and Anthropic (`/v1/messages`). | US6, FR-023..025 | `ProviderGatewayProtocolTest` |
| V12 | Secret zero-leakage & URL-change guard | API keys appear only in `providers.secrets.json`; changing `baseUrl` clears retained key; `401/404/429` upstream bodies are discarded. | US6, FR-026 | `SecretVaultAndRedactorTest`, `ProviderGatewayProtocolTest` |
| V13 | Local security perimeter | Non-local `Host` returns `421`; `POST` without local `Origin` or `X-Canoe: 1` returns `403`; `checkVendor` rejects remote URLs; strict CSP header is present on all routes. | FR-027..028, SC-001 | `CanoeServerContractAndPerfTest` |
| V14 | WCAG AA contrast & `17px` readability | All 13+ foreground/background CSS token pairs measure `>= 4.5:1` relative luminance contrast at `17px` root font size. | FR-029, SC-007 | `CanoeServerContractAndPerfTest` |
| V15 | Local HTTP p95 latency benchmark | 1,000 requests after 200 warmup requests complete with `p95 < 50 ms` on `127.0.0.1`. | SC-002 | `CanoeServerContractAndPerfTest` |

## Summary (STE)

This quickstart explains the prerequisites, build commands, start and stop commands, runtime files and fifteen validation checks for Canoe. One Gradle command verifies local vendor files, compiles the Groovy server and runs all tests. See the verification report for measured results and checks that still need other hosts.

**Remaining 20% (not STE100):** file, path, command, class and model names; the words "prerequisites", "telemetry", "provenance", "concurrency" and "luminance"; the tables.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
