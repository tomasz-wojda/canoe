# Canoe release verification

**Target** — Local single-user deployment on Windows. The source change addresses [G01–G10](gaps.md). The [quickstart](quickstart.md) covers deployment and rollback.

## Observed checks

| Check | Result |
|---|---|
| Windows, JDK 26.0.2.1, Gradle 9.7.1, Groovy 5.0.6 | Build, vendor checks, tests, JAR, installed distribution and ZIP completed |
| JUnit | 40 tests in 10 suites, zero skipped, failures or errors |
| HTTP performance | 200 warmups and 1,000 loopback requests across chat, dashboard, models and health. Median 4.29 ms, p95 7.44 ms, p99 10.20 ms. The test requires p95 below 50 ms. |
| Provider protocols | Local HTTP fixtures covered Chat Completions, Responses and Anthropic. Malformed or truncated replies failed. Interrupted generation retained partial text. |
| Stream boundaries | Pending headers and stalled body cancellation, deadline closure, oversized input and 100,000 UTF-8 events with CRLF delimiters |
| Storage faults | Forced failures of message insertion, finalization and telemetry updates. Verified rollback, retry, active count, latch cleanup and repeatable recovery of interrupted rows. |
| Heap-limited stream | `streamSoak` processed 5,000,000 events (360,000,000 input bytes) in a separate JVM with a 64 MiB heap. |
| Browser | Three consecutive passes in headless Chrome 158.0.8127.108 against the installed distribution with a temporary data directory and a loopback provider. Navigation, search focus, Shift+Enter, Ctrl+Enter, Enter, stalled partial reply, Escape, archive and restore. axe-core checked selected views against automated WCAG 2.0 and 2.1 A/AA rules. |
| LM Studio | A synthetic prompt through the packaged Windows app returned a nonempty reply with a 512-token limit. JSON export confirmed completion. A 64-token trial ended without visible text. The UI now explains this limit. |
| Packaging | Extracted `build/distributions/canoe.zip` into a new directory. Windows launcher started on a free port, status matched, duplicate start reused the PID, stop succeeded and subsequent status returned 1. |
| Asset gate | A separate fixture with a protocol-relative CSS import and an unlisted vendor script failed for both expected reasons. |

The ZIP built on this host has SHA-256 `8C6EB0A2329E3A8D5B77AD27AC8C0EA3D9AD4916DD8E3FA4BA7B3A6E3725BCF6`. The main class targets Java 21 (class major version 65). Tests ran on Java 26.

The browser check detected two timing problems during development. A fast provider could publish a token before the browser installed its SSE targets. The message route now recovers partial and final output. A completed turn could still hold the chat while its dashboard refreshed. The service now releases the turn before sending the final display update.

## Repeat the checks

From the repository root in Windows CMD, use JDK 21 or newer, Node.js 24 and installed Google Chrome. The browser test driver is isolated under `build/browser`. Production does not require Node.

```cmd
gradlew.bat check streamSoak jar installDist distZip --rerun-tasks
npm install --prefix build/browser --ignore-scripts --no-save --no-audit --no-fund playwright-core@1.58.2 axe-core@4.10.3
node src/test/browser/smoke.cjs
```

Use `./gradlew` on macOS and Linux. Once Gradle dependencies are cached, `--offline` can be used. The JUnit report is under `build/reports/tests/test/index.html`. Browser fixtures use fresh directories under `build/browser/`. To remove generated outputs use the Gradle clean task with the development server stopped.

## Sustained workload

Use Node.js 24 and a JDK with `java` and `jcmd` on PATH. The [driver](../src/test/workload/soak.cjs) uses the built-in `node:sqlite` module, which can print an experimental feature warning. Run from Windows CMD at the repository root.

```cmd
gradlew.bat installDist
node src/test/workload/soak.cjs 600
```

The argument is the duration in seconds. Use `3600` for an hour. Each run starts a separate JVM with a 128 MiB heap, an ephemeral loopback port and a fresh `build/workload-*` directory. Leave the build directory intact during the run. The local fixture supplies synthetic replies. The driver preloads 5,000 telemetry rows, sends up to two turns per second, stalls every fifth reply for cancellation and starts a fresh chat after ten turns. It checks JSON exports, opens chat and dashboard views and probes health without cookies.

Every minute and at completion the driver checks the ledger, message count, search index, database integrity and foreign keys in a fresh read-only transaction. Reusing an observer connection under Node 24.13.1 (SQLite 3.51.2) produced false FTS5 integrity errors after external writes. A separate two-connection fixture reproduced the error. Fresh snapshots and independent searches passed. A live `jcmd GC.class_histogram` forces collection and measures Java objects. This excludes native memory. A single browser cookie should retain one profile session. Output includes cumulative request and turn counts and the p95 HTTP latency for the latest interval. This mixed workload includes writes. The separate 50 ms performance gate applies to the warmed read benchmark.

### Windows results

The first successful run started with an empty ledger after the session and writer fixes. In 600 seconds it processed 6,102 HTTP requests and 1,177 turns, including 235 intentional cancellations. All 1,177 replies were searchable and had matching terminal telemetry. Live Java objects occupied 37.84 MiB at minute one and 29.84 MiB at minute ten.

The final ZIP ran for 600 seconds with all three fixes and the ledger prefilled. The driver made 6,111 HTTP requests across 1,176 turns. All 941 completed replies and 235 intentionally cancelled partial replies matched their telemetry records and search index entries. Each of the ten checkpoints showed 5,000 telemetry rows, one browser session and 29.28–30.98 MiB of live Java objects. The final sample was 30.09 MiB. Per-minute HTTP p95 ranged from 51.63 to 57.49 ms. SQLite integrity and foreign-key checks passed. The two runs overlapped on the same host, which limits comparisons between timings.

## Release boundaries

- The [CI workflow](../.github/workflows/check.yml) covers Windows, Linux and macOS with JDK 21 and 26. [All six jobs passed before the rewrite on the same tree as `8e3ee98`](https://github.com/tomasz-wojda/canoe/actions/runs/50659951307). The workload changes were tested locally on Windows.
- Use a non-sensitive test prompt and a dedicated test credential to verify each intended live provider. Local fixtures do not establish paid service availability, billing behavior or remote model compatibility.
- The local workload covers short synthetic replies and one browser session. Repeat with representative duration and message sizes and complete a screen-reader review before wider deployment.
- Keep the server on loopback. Profiles share application settings. Back up the database and vault together before upgrading. An abrupt interruption during credential cleanup can leave an unused entry in the private vault.

## Summary (STE)

The local checks passed on Windows. The application can stop a reply, keep partial text and restore an archived chat. Check each target system and model provider before release.

**Remaining 20% (not STE100):** Tool names, product names, measured values, commands, protocol terms and test identifiers.

Created using an AI assistant. Internal only until a person has reviewed and verified it.
