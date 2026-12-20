# Canoe repository gap analysis

**Overall assessment** — Canoe has a substantial working implementation of a local LLM workbench. Its architecture is well separated, but several reliability, privacy, and functional gaps remain before I would consider it production-ready.

I reviewed the tracked source code at `b1bbdc5` against the specification, architecture, contracts, and verification documents. I excluded the untracked reference repositories under `repos/`.

## 1. Current health

| Area | Assessment |
|---|---|
| Build | 🟢 Passing |
| Automated tests | 🟢 22/22 passing |
| Architecture and modularity | 🟢 Good |
| SQLite persistence | 🟢 Implemented |
| Provider integration | 🟡 Partial verification |
| Streaming reliability | 🔴 Significant gaps |
| Profile isolation | 🟢 Independent browser sessions tested |
| Credential protection | 🟢 Versioned vault references tested |
| Cross-platform support | 🟡 Incomplete |
| Repository hygiene | 🟢 Local state ignored |
| Documentation | 🟡 Extensive but inconsistent |
| CI/CD | 🔴 Missing |

## 2. Critical and high-priority gaps

### P0 — Phase 1 implemented

| ID | Original finding | Change and evidence |
|---|---|---|
| G01 | Local files could be staged accidentally | [Ignore rules](../.gitignore) cover the default data directory, vault, SQLite files, logs, Gradle output, editor files and reference repositories. Git confirmed all five previously untracked directories are ignored. |
| G02 | Switching the active profile affected every browser | [ProfileSession](../src/main/groovy/canoe/server/ProfileSession.groovy) pins the active profile per request and stores the selection in the browser session. SQLite supplies the initial selection for new sessions. |
| G03 | All clients received profile-specific events | [EventHub](../src/main/groovy/canoe/events/EventHub.groovy) filters message, sidebar and dashboard events by profile. Notices and profile controls target the initiating session. A two-client test switches profiles while both streams remain open. Dashboard queries and turn metrics are scoped by profile. |
| G04 | Missing selections could send chats to another provider | [ChatService](../src/main/groovy/canoe/service/ChatService.groovy#L224) validates the first configured target before writing or sending. The composer requires a selection if none is valid. Deleting a provider leaves its selections unavailable until replaced. Mock-provider tests verify blocked turns and explicit reselection. |
| G05 | A failed edit could pair a new endpoint with an old secret | [ProviderService](../src/main/groovy/canoe/service/ProviderService.groovy) stages new keys under unique vault references. SQLite commits the destination, model list and reference together. Tests cover a failed vault write, stale revision, rotation, invalidation and migration. |

**Verification** — The offline Windows build passed all 22 tests in nine suites, the vendor check and JAR packaging. Six tests were added in [CanoeServerContractAndPerfTest](../src/test/groovy/canoe/CanoeServerContractAndPerfTest.groovy) and [ProviderConsistencyTest](../src/test/groovy/canoe/ProviderConsistencyTest.groovy).

~~~cmd
gradlew.bat check jar --offline --rerun-tasks
git check-ignore -v .canoe/secrets/providers.secrets.json .canoe/canoe.sqlite .gradle/foo build/canoe.classpath .vscode/settings.json repos/test
~~~

**Upgrade and recovery** — Back up the entire data directory with Canoe stopped before the first launch. [Schema v2](data-model.md) migrates existing provider IDs as vault references. Older builds cannot open a migrated database. The tests used temporary databases. If a crash or file error interrupts vault cleanup, an unused key may remain in the private file. The committed reference determines which key Canoe uses.

**Scope** — Tabs sharing a session share a profile. Profiles organize work within one local application. They do not authenticate users. Provider settings and hardware remain shared. Ignore rules do not remove previously tracked data or rewrite Git history.

### P1 — Streaming and reliability

| ID | Gap | Recommended correction |
|---|---|---|
| G06 | Cancellation only sets an atomic flag | Actively close the upstream response stream and cancel pending requests. |
| G07 | Unexpected stream termination can appear successful | Require protocol-specific completion evidence. |
| G08 | Stream size enforcement occurs after reading a complete line | Enforce bounds during reading. |
| G09 | Generation cleanup depends on successful persistence | Guarantee lock release and latch completion through independent cleanup. |
| G10 | Disabled individual models | Addressed alongside G04 through the shared enabled-model filter. |

The most visible issue is **Stop generation**. If a provider stalls, the reader can remain blocked waiting for another line before observing cancellation. This conflicts with FR-013.

There is also a concrete completion-handling defect in [OpenAiChatAdapter.groovy](../src/main/groovy/canoe/providers/OpenAiChatAdapter.groovy#L202).

```groovy
finishReason: finishReason ?: (sawDone ? 'stop' : 'stop')
```

Both branches return `stop`. An interrupted response can therefore be recorded as successfully completed.

Related files include [SseLineReader.groovy](../src/main/groovy/canoe/providers/SseLineReader.groovy#L34) and [ChatService.groovy](../src/main/groovy/canoe/service/ChatService.groovy#L654).

## 3. Specification compliance gaps

Against [specification.md](specification.md), I identified the following discrepancies.

| Requirement | Expected behavior | Current assessment |
|---|---|---|
| FR-001 | Active profile per browser session | 🟢 Session selection tested |
| FR-010 | Reliable coalesced SSE delivery | 🟢 Profile routing tested |
| FR-013 | Immediate upstream cancellation | 🔴 Cooperative cancellation only |
| FR-014 | Chat archiving | 🔴 Database field exists, archive operation missing |
| FR-024 | Three streaming provider protocols | 🟡 Implemented, incomplete termination handling |
| FR-026 | Credential invalidation on destination change | 🟢 Vault references and invalidation tested |
| FR-028 | Complete offline asset enforcement | 🟡 CSS protocol-relative URL checks incomplete |
| FR-029 | Accessibility and keyboard operation | 🟡 Limited automated verification |

Chat archiving is a particularly straightforward functional gap. The repository already supports filtering archived chats, but the service and HTTP controller lack a corresponding archive operation.

See [ChatController.groovy](../src/main/groovy/canoe/server/ChatController.groovy#L44) and [ChatRepository.groovy](../src/main/groovy/canoe/db/ChatRepository.groovy#L35).

## 4. Testing gaps

The existing tests provide a useful foundation, especially for database operations, protocol parsing, prompt assembly, and HTTP contracts. Phase 1 added six tests. The remaining coverage gaps follow.

| Test scenario | Priority |
|---|---|
| Cancellation while upstream is stalled | P1 |
| Truncated SSE responses across all three protocols | P1 |
| Database failure during generation completion | P1 |
| Concurrent generation and chat deletion | P1 |
| Chat archive and restore lifecycle | P1 |
| Browser-based navigation and streaming tests | P1 |
| Linux and macOS launcher execution | P2 |
| Long-running memory and streaming tests | P2 |

There is also no tracked CI workflow enforcing these checks on subsequent commits.

## 5. Build and portability gaps

| Finding | Evidence |
|---|---|
| POSIX launchers lack executable permissions | Git records both `gradlew` and `bin/canoe` as `100644`. |
| Build reproducibility varies by machine | Local Groovy installations take precedence over Maven dependencies. |
| Developer-specific paths | [build.gradle](../build.gradle) contains a hardcoded Windows Groovy installation path. |
| Gradle version documentation is stale | Quickstart specifies 9.2.0, while the current wrapper uses 9.7.1. |
| Cross-platform verification is incomplete | Existing verification documents acknowledge Windows-only execution. |
| No automated build matrix | No tracked CI configuration. |

## 6. Documentation gaps

The documentation directory is extensive, but onboarding is weak.

- The root [README.md](../README.md) contains only a quoted project heading.
- [verification.md](verification.md) reports 15 tests, while the current suite contains 22.
- [quickstart.md](quickstart.md) contains outdated build information.
- Previously recorded verification results need reconciliation with the implementation gaps above.
- The recent remote LM Studio configuration changes need corresponding operational and privacy documentation.

## 7. Architectural strengths worth preserving

The repository already has several good foundations.

- Clear separation between domain, persistence, services, controllers, views, and provider adapters.
- SQLite WAL persistence and full-text search.
- Deterministic system prompt assembly.
- A dedicated credential vault and redaction layer.
- Native JDK HTTP client with redirects disabled.
- Locally vendored frontend dependencies.
- Revision-based optimistic concurrency.
- Resource estimation before LM Studio model loading.
- Explicit telemetry provenance.

I would retain the existing Groovy, Javalin, SQLite, and htmx architecture. The identified gaps can be addressed incrementally.

## 8. Recommended remediation roadmap

| Phase | Focus | Deliverables |
|---|---|---|
| **1** (complete) | Privacy and repository safety | `.gitignore`, session-scoped profiles, scoped SSE, explicit provider selection, credential consistency |
| **2** | Streaming reliability | Immediate cancellation, termination validation, bounded reading, guaranteed cleanup |
| **3** | Functional completeness | Chat archive and restore, specification reconciliation |
| **4** | Quality engineering | Regression tests, browser integration tests, CI build matrix |
| **5** | Distribution and onboarding | Reproducible builds, executable launchers, README, updated verification report |

**Next priority** — Phase 2 covers G06–G09. Start with a stalled upstream and a truncated response to reproduce cancellation and completion errors before changing the adapters.

**Review limits** — The tests used local mock providers and HTTP clients on Windows. Live commercial providers, browser interactions, POSIX launchers and abrupt process termination during a vault update remain unverified.

## Summary (STE)

All 22 tests passed. Each browser session keeps its selected profile. Canoe checks the selected model before it sends a message. The database stores a reference to each private key. The next work will improve how Canoe stops a reply and detects an incomplete reply.

**Remaining 20% (not STE100):** Product names, protocol names, source references, code, tables, and technical terms in the review.

Created using an AI assistant. Internal only until a person has reviewed and verified it.
