# Canoe release verification

**Target** — Local single-user deployment on Windows. The source change addresses [G01–G10](gaps.md). The [quickstart](quickstart.md) covers deployment and rollback.

## Observed checks

| Check | Result |
|---|---|
| Windows, JDK 26.0.2.1, Gradle 9.7.1, Groovy 5.0.6 | Build, vendor checks, tests, JAR, installed distribution and ZIP completed |
| JUnit | 35 tests in 10 suites, zero skipped, failures or errors |
| HTTP performance | 200 warmups and 1,000 loopback requests across chat, dashboard, models and health. Median 4.72 ms, p95 8.34 ms, p99 11.61 ms. The test requires p95 below 50 ms. |
| Provider protocols | Local HTTP fixtures covered Chat Completions, Responses and Anthropic. Malformed or truncated replies failed. Interrupted generation retained partial text. |
| Stream boundaries | Pending headers and stalled body cancellation, deadline closure, oversized input and 100,000 UTF-8 events with CRLF delimiters |
| Storage faults | Forced failures of message insertion, finalization and telemetry updates. Verified rollback, retry, active count, latch cleanup and repeatable recovery of interrupted rows. |
| Heap-limited stream | `streamSoak` processed 5,000,000 events (360,000,000 input bytes) in a separate JVM with a 64 MiB heap. |
| Browser | Three consecutive passes in headless Chrome 158 with a temporary data directory and a loopback provider. Navigation, search focus, Shift+Enter, Ctrl+Enter, Enter, stalled partial reply, Escape, archive and restore. |
| Packaging | Extracted `build/distributions/canoe.zip` into a new directory. Windows launcher started on a free port, status matched, duplicate start reused the PID, stop succeeded and subsequent status returned 1. |
| Asset gate | A separate fixture with a protocol-relative CSS import and an unlisted vendor script failed for both expected reasons. |

The ZIP built on this host has SHA-256 `18B1CF6C3F36A5211EA2279577B87E480D40E4DFA24D115A758EA77C7302FFB7`. The main class targets Java 21 (class major version 65). Tests ran on Java 26.

The browser check detected two timing problems during development. A fast provider could publish a token before the browser installed its SSE targets. The message route now recovers partial and final output. A completed turn could still hold the chat while its dashboard refreshed. The service now releases the turn before sending the final display update.

## Repeat the checks

From the repository root in Windows CMD, use JDK 21 or newer, Node.js 22 or newer and installed Google Chrome. The browser test driver is isolated under `build/browser`. Production does not require Node.

```cmd
gradlew.bat check streamSoak jar installDist distZip --rerun-tasks
npm install --prefix build/browser --ignore-scripts --no-save --no-audit --no-fund playwright-core@1.58.2
node src/test/browser/smoke.cjs
```

Use `./gradlew` on macOS and Linux. Once Gradle dependencies are cached, `--offline` can be used. The JUnit report is under `build/reports/tests/test/index.html`. Browser fixtures use fresh directories under `build/browser/`. To remove generated outputs use the Gradle clean task with the development server stopped.

## Release boundaries

- The [CI workflow](../.github/workflows/check.yml) covers Windows, Linux and macOS with JDK 21 and 26. The hosted jobs have not run in this workspace. Check the target combinations before publishing.
- Use a non-sensitive test prompt and a dedicated test credential to verify each intended live provider. Local fixtures do not establish paid service availability, billing behavior or remote model compatibility.
- The high-volume parser test measures correctness over many events. It does not measure long-duration heap growth. Run a soak test for the expected workload and a screen-reader review before wider deployment.
- Keep the server on loopback. Profiles share application settings. Back up the database and vault together before upgrading. An abrupt interruption during credential cleanup can leave an unused entry in the private vault.

## Summary (STE)

The local checks passed on Windows. The application can stop a reply, keep partial text and restore an archived chat. Check each target system and model provider before release.

**Remaining 20% (not STE100):** Tool names, product names, measured values, commands, protocol terms and test identifiers.

Created using an AI assistant. Internal only until a person has reviewed and verified it.
