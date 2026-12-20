# Canoe repository gap analysis

The original review covered `bd899b0`. Phase 1 landed in `e246e40`. All ten findings now have code changes and regression checks. Scope is the local, single-user application. The [verification report](verification.md) separates Windows results from outstanding release checks.

## 1. Release status

| Phase | Implementation | Evidence |
|---|---|---|
| 1. Privacy and repository safety | G01–G05 | Ignore checks, session and event isolation, provider selection and credential failure tests |
| 2. Streaming reliability | G06–G09 | Stalled HTTP requests, interrupted frames, read bounds, forced SQLite failures, restart and retry |
| 3. Functional coverage | G10, chat archive and restore, keyboard handling | Model rejection at submission, HTTP ownership and search tests, Chrome |
| 4. Regression automation | JUnit, Chrome, [CI matrix](../.github/workflows/check.yml) | Local Windows runs passed. [All six jobs passed before the rewrite on the same tree as `8e3ee98`](https://github.com/tomasz-wojda/canoe/actions/runs/50659951307). The workload changes below were tested locally on Windows. |
| 5. Packaging and onboarding | Pinned dependencies, executable POSIX launchers, [quickstart](quickstart.md) | ZIP extracted on Windows. CI ran the installed app on Linux and macOS. |

## 2. Critical and high-priority gaps

### P0 — Phase 1 implemented

| ID | Original finding | Change and evidence |
|---|---|---|
| G01 | Local files could be staged accidentally | [Ignore rules](../.gitignore) cover the default data directory, vault, SQLite files, logs, Gradle output, editor files and reference repositories. Git confirmed all five previously untracked directories are ignored. |
| G02 | Switching the active profile affected every browser | [ProfileSession](../src/main/groovy/canoe/server/ProfileSession.groovy) pins the active profile per request and stores the selection in the browser session. SQLite supplies the initial selection for new sessions. |
| G03 | All clients received profile-specific events | [EventHub](../src/main/groovy/canoe/events/EventHub.groovy) filters message, sidebar and dashboard events by profile. Notices and profile controls target the initiating session. A two-client test switches profiles while both streams remain open. Dashboard queries and turn metrics are scoped by profile. |
| G04 | Missing selections could send chats to another provider | [ChatService](../src/main/groovy/canoe/service/ChatService.groovy) validates the first configured target before writing or sending. The composer requires a selection if none is valid. Deleting a provider leaves its selections unavailable until replaced. Mock-provider tests verify blocked turns and explicit reselection. |
| G05 | A failed edit could pair a new endpoint with an old secret | [ProviderService](../src/main/groovy/canoe/service/ProviderService.groovy) stages new keys under unique vault references. SQLite commits the destination, model list and reference together. Tests cover a failed vault write, stale revision, rotation, invalidation and migration. |

**Phase 1 baseline** — The offline Windows build passed all 22 tests in nine suites, the vendor check and JAR packaging. Six tests were added in [CanoeServerContractAndPerfTest](../src/test/groovy/canoe/CanoeServerContractAndPerfTest.groovy) and [ProviderConsistencyTest](../src/test/groovy/canoe/ProviderConsistencyTest.groovy).

~~~cmd
gradlew.bat check jar --offline --rerun-tasks
git check-ignore -v .canoe/secrets/providers.secrets.json .canoe/canoe.sqlite .gradle/foo build/canoe.classpath .vscode/settings.json repos/test
~~~

**Upgrade and recovery** — Back up the entire data directory with Canoe stopped before the first launch. [Schema v2](data-model.md) migrates existing provider IDs as vault references. Older builds cannot open a migrated database. The tests used temporary databases. If a crash or file error interrupts vault cleanup, an unused key may remain in the private file. The committed reference determines which key Canoe uses.

**Scope** — Tabs sharing a session share a profile. Profiles organize work within one local application. They do not authenticate users. Provider settings and hardware remain shared. Ignore rules do not remove previously tracked data or rewrite Git history.

### Phases 2 and 3 — Streaming and model selection

| ID | Change | Regression evidence |
|---|---|---|
| G06 | [StreamControl](../src/main/groovy/canoe/providers/StreamControl.groovy) cancels requests before headers and closes blocked response bodies. Cancellation stores partial output. | Both stalls must finish within two seconds of Stop. A separate test deletes a chat during generation. |
| G07 | OpenAI Chat requires a finish reason or `[DONE]`. Responses requires `response.completed`. Anthropic requires `message_stop`. Invalid and truncated streams retain partial text with error status. | All three adapters reject premature EOF and malformed frames. The chat test checks persisted content and error code. |
| G08 | [SseLineReader](../src/main/groovy/canoe/providers/SseLineReader.groovy) bounds each event while reading, before parsing JSON. Response accumulation and discovery also have limits. | Tests reject long unterminated lines, repeated data fields and oversized comments. A 100,000-event test checks Unicode and CRLF handling. The [heap-limited stream test](../src/test/groovy/canoe/StreamSoak.groovy) processed five million events in a 64 MiB JVM. |
| G09 | Turn cleanup runs independently of message and telemetry persistence. User message, initial title and assistant placeholder commit together. Startup repairs interrupted rows under a workspace lock. | SQLite triggers reject inserts and updates. Tests verify rollback, no stuck turn, zero active streams and successful retry. Recovery runs twice to check repeatability. |
| G10 | Disabled models are excluded from both the picker and submission. Discovery preserves disabled entries and manual labels. | A regression test refreshes the model list. An HTTP test submits a disabled ID directly and checks for zero persisted messages and zero upstream requests. |

### Additional specification work

- **FR-014** — Archived chats disappear from normal lists and full-text results. Restore preserves the conversation. The server checks ownership and blocks generation in archived chats.
- **FR-028** — The vendor task checks the manifest in both directions and rejects protocol-relative CSS imports and URLs. Git preserves vendor bytes and POSIX script line endings.
- **FR-029** — The [Chrome test](../src/test/browser/smoke.cjs) covers tab shortcuts, search focus, Shift+Enter, Ctrl+Enter, Enter, Escape, streaming, archive and restore. The suite checks contrast and typography and runs axe-core on the installed distribution. Full assistive-technology testing remains open.
- **FR-010** — When a reply arrives before htmx has mounted the message targets, the browser can recover partial or final content from a profile-checked message route.

### Sustained workload follow-up

| Symptom | Fix | Regression evidence |
|---|---|---|
| Anonymous health checks retained one profile session per request. | [ProfileSession](../src/main/groovy/canoe/server/ProfileSession.groovy) reuses an existing browser session for `/healthz` and reads the default selection without creating a session for a monitor. | After 5,000 cookie-free probes the live JVM histogram showed 5,000 profile sessions before the change and zero afterward. [HTTP tests](../src/test/groovy/canoe/CanoeServerContractAndPerfTest.groovy) check cookies and profile selection. |
| The first mixed run lost a reply on turn 71 with `SQLITE_BUSY` during finalization. | [SqliteDatabase](../src/main/groovy/canoe/db/SqliteDatabase.groovy) starts explicit transactions in `IMMEDIATE` mode so another writer cannot invalidate the initial read snapshot. | A [two-connection test](../src/test/groovy/canoe/SchemaAndRepositoryTest.groovy) checks concurrent reads, writer exclusion and successful writes after commit. |
| Finishing request 5,001 raised `SQLITE_MISMATCH` and rolled back the telemetry update. | [TelemetryRepository](../src/main/groovy/canoe/db/TelemetryRepository.groovy) now removes only the excess oldest rows in the insert transaction. The 5,000-row cap is shared by all profiles. | A [capacity test](../src/test/groovy/canoe/SpeedAndTelemetryTest.groovy) fills the table across two profiles with tied timestamps and checks FIFO eviction and completion. |

Two 10-minute Windows runs passed with a 128 MiB Java heap per process. The empty-ledger run verified 1,177 turns. The final ZIP started with 5,000 telemetry rows and verified 1,176 turns, including 235 cancellations. All ten snapshots kept the ledger at 5,000 rows and retained one browser session. Live Java objects ranged from 29.28 to 30.98 MiB in the final run.

See the [workload procedure and measurements](verification.md#sustained-workload) for the duration, observed memory and test limits.

### Release checks beyond G01–G10

A packaged Windows smoke test verified an LM Studio reply and JSON export. A regression test covers the output-limit notice. Verify other intended providers with non-sensitive prompts and repeat the workload for the intended deployment duration before broad rollout. A local mock process cannot verify paid endpoint behavior. No public hosting or multi-user access controls are provided.

## Summary (STE)

All ten findings have fixes and checks. The Windows build and browser tests passed. Check the target operating system and model provider before release. Back up the data directory before an upgrade.

**Remaining 20% (not STE100):** Product names, protocol names, source references, code, tables, and technical terms in the review.

Created using an AI assistant. Internal only until a person has reviewed and verified it.
