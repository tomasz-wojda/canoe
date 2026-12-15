# Research: ai-worklog-scaleup Architecture (reverse engineered)

Repository: `repos/ai-worklog-scaleup` (Groovy + Javalin local dashboard). Mode: RESEARCH. Method: REA evidence classes (`01-rea-architecture.md`): **O** = observed, **D** = derived, **I** = inferred, **U** = unknown.

## 1. Build, runtime and host toolchain comparison

| # | Fact | Class | Source |
|---|---|---|---|
| W-01 | Single Gradle project (`rootProject.name = 'ai-worklog-scaleup'`) applying plugins `groovy` and `application` against `mavenCentral()`. | O | `repos/ai-worklog-scaleup/settings.gradle:1`, `build.gradle:1-8` |
| W-02 | Groovy runtime JARs come from `GROOVY_HOME/lib` (default `/opt/groovy/current/lib`), matching `groovy-(\d.*\|json-.*\|sql-.*\|nio-.*\|datetime-.*\|dateutil-.*)\.jar`. | O | `build.gradle:10-16` |
| W-03 | External Maven coordinates are minimal: `io.javalin:javalin:6.7.0`, `org.xerial:sqlite-jdbc:3.45.1.0`, `org.slf4j:slf4j-nop:2.0.16`. No Jackson, Gson or template engine is added. | O | `build.gradle:18-24` |
| W-04 | JVM launch flags: `-XX:TieredStopAtLevel=1` (fast C1 startup), `-XX:+UseSerialGC` (small memory footprint), `--enable-native-access=ALL-UNNAMED` (for `sqlite-jdbc` native library access). | O | `build.gradle:26-29` |
| W-05 | Custom Gradle task `checkVendor` runs before `processResources`. It verifies every file listed in `src/main/resources/public/vendor/SHA256SUMS` by SHA-256 and fails the build if any `.css`, `.html` or template file contains remote `http://`, `https://` or protocol-relative `//` URLs. | O | `build.gradle:53-101` |
| W-06 | Custom Gradle task `runtimeClasspathFile` writes `build/ai-worklog-scaleup.classpath` using `File.pathSeparator` so CLI scripts start the JVM directly without Gradle overhead. | O | `build.gradle:40-51,103-105` |
| W-07 | Although `docs/specs/001-ticket-scaleup/plan.md:13` mentions `@CompileStatic` on hot paths, zero `@CompileStatic` annotations exist across the 27 production Groovy files. | O | `src/main/groovy/**/*.groovy` audit |
| W-08 | On this Windows host (`c:\workspace\canoe`), `repos/ai-worklog-scaleup/build/classes/groovy/main` already contains 190 compiled `.class` files built with Gradle 9.2.0 (`~/.gradle/wrapper/dists` holds `gradle-9.2.0-bin` and `gradle-9.7.1-bin`). | O | workspace probe 2026-12-14 |
| W-09 | Host Java is Oracle JDK `26.0.2.1` (`C:\software\java\bin\java.exe`). Two Groovy installations exist: `GROOVY_HOME=c:\software\groovy\groovy-4.0.24` and `C:\software\opt\groovy\groovy-6.0.0-beta-2` (`groovy --version` reports `6.0.0-beta-2`). | O | workspace probe 2026-12-14 |
| W-10 | LM Studio is installed at `C:\software\LM Studio` and its CLI `lms.exe` is installed at `%USERPROFILE%\.lmstudio\bin\lms.exe` supporting `ls --llm --json`, `ps --json`, `load` (with `--estimate-only`, `--gpu`, `-c/--context-length`, `--parallel`, `--ttl`, `--speculative-draft-mtp`, `--identifier`, `-y`), `unload` (`--all` or identifier), and `server start|stop|status --json`. | O | workspace probe 2026-12-14 |

## 2. Server, security and routing (`server/`)

```mermaid
flowchart LR
  B["Browser (127.0.0.1)"] -- "GET / , HX-POST (X-Ai-Worklog: 1)" --> J["Javalin 6.7.0 (Virtual Threads)"]
  J -- "SSE /events (HTML fragments)" --> B
  J --> A["Actions + DashboardState (ConcurrentHashMap)"]
  A --> V["Views (escaped GString HTML)"]
  A --> Q["TicketQueue + TicketLock (SQLite)"]
  MP["MtimePoller (250 ms)"] --> A
```

| # | Fact | Class | Source |
|---|---|---|---|
| W-15 | `DashboardServer` configures Javalin with `showJavalinBanner = false`, `useVirtualThreads = true`, `jetty.defaultHost = '127.0.0.1'`, classpath static files from `/public`, and `app.start('127.0.0.1', port)`. | O | `src/main/groovy/ai/worklog/scaleup/server/DashboardServer.groovy:35-46,116` |
| W-16 | Every response carries `Content-Security-Policy` (`default-src 'self'; connect-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'`), `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, and `Cache-Control: no-store` (or `no-cache` on static files). | O | `DashboardServer.groovy:27-33,44,48-49`, `views/Views.groovy:6-7` |
| W-17 | DNS-rebinding defense: `before` filter verifies `Host` equals `127.0.0.1:<port>` or `localhost:<port>`; mismatches return HTTP `421 Misdirected Request`. | O | `DashboardServer.groovy:50-54,133-136` |
| W-18 | CSRF and loopback defense: `POST` requests require remote address in `['127.0.0.1', '0:0:0:0:0:0:0:1', '::1']` and either `Origin` matching `http://127.0.0.1:<port>` / `http://localhost:<port>` or header `X-Ai-Worklog: 1`; violations return HTTP `403 Forbidden`. | O | `DashboardServer.groovy:55-58,128-131,138-148` |
| W-19 | Singleton instance guard: `DashboardMain` writes `.ai-worklog/dashboard.json` with `{pid, port, started_at}` and checks `ProcessHandle.of(pid)` before starting. | O | `server/DashboardMain.groovy:20-55` |

## 3. Views, htmx + SSE and frontend assets (`views/`, `events/`, `public/`)

| # | Fact | Class | Source |
|---|---|---|---|
| W-20 | `Views.groovy` builds all full pages and partial HTML fragments with pure Groovy string interpolation and `StringBuilder` — no external template engine. | O | `views/Views.groovy:27-253` |
| W-21 | `Views.esc(Object)` escapes `&`, `<`, `>`, `"`, `'` on every untrusted dynamic string before HTML interpolation. | O | `Views.groovy:9-16` |
| W-22 | `<meta name="htmx-config">` sets `includeIndicatorStyles:false` (preventing inline `<style>` injection blocked by strict CSP), `allowEval:false`, `allowScriptTags:false`, and `selfRequestsOnly:true`. | O | `Views.groovy:34` |
| W-23 | `<body hx-headers='{"X-Ai-Worklog":"1"}'>` sends the CSRF header on all htmx actions; `<div hx-ext="sse" sse-connect="/events">` opens one persistent `EventSource` connection per browser tab. | O | `Views.groovy:40-41` |
| W-24 | `EventHub` holds `CopyOnWriteArrayList<SseClient>`, sends `: hb` comment every 15 s on a daemon scheduler, evicts broken clients on exception, and collapses newlines (`html.replaceAll(/\r?\n/, ' ')`) before `client.sendEvent(name, single)`. | O | `events/EventHub.groovy:9-53` |
| W-25 | Because `EventHub.broadcast` replaces raw `\r?\n` with spaces, any LLM chat view using `<pre><code>` blocks over single-line SSE swap must encode literal newlines inside code/preformatted blocks as `&#10;` (or send multi-line SSE `data:` frames) so code indentation is preserved. | D | W-24 |
| W-26 | Vendored frontend libraries (`public/vendor/SHA256SUMS`): Bulma `1.0.4`, htmx `2.0.11`, htmx SSE extension `2.2.4`, Bootstrap Icons `1.13.2`. | O | `src/main/resources/public/vendor/SHA256SUMS:1-9` |
| W-27 | `app.css` forces light theme (`data-theme="light"`, `font-size: 17px`, `tabular-nums`), overrides Bulma colors for WCAG AA ≥ 4.5 contrast (`#0b4fb3` accent, `#eef1f4` page, `#ffffff` card, `#1f2328` text), and highlights settled SSE updates via `.htmx-settling` background transition (disabled under `prefers-reduced-motion: reduce`). | O | `src/main/resources/public/app.css:1-139` |
| W-28 | `keys.js` (84 lines, ES5 strict IIFE) provides keyboard navigation (`j`/`k`, `Enter`, `/`, `Escape`), client-side text filtering, and document title updates on `htmx:afterSettle` and `htmx:sseMessage`. | O | `src/main/resources/public/keys.js:1-84` |

## 4. Storage, locking and Windows portability findings

| # | Fact | Class | Source |
|---|---|---|---|
| W-30 | `Json.groovy` parses JSON via `JsonSlurper` with fallback values on failure and writes atomically via same-directory temp file + `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` with `REPLACE_EXISTING` fallback. | O | `model/Json.groovy:10-41` |
| W-31 | `TicketLock.groovy` holds a process-scoped OS lock via an uncommitted SQLite `TransactionMode.EXCLUSIVE` connection (`busyTimeout = 0`) plus a `.lease.json` metadata mirror refreshed every 10 s. | O | `lock/TicketLock.groovy:41-95` |
| W-32 | `TicketQueue.groovy` uses short-lived `groovy.sql.Sql` SQLite connections with `PRAGMA busy_timeout = 2000`. | O | `queue/TicketQueue.groovy:22-31` |
| W-33 | Windows portability gaps in `ai-worklog-scaleup` that Canoe must fix from day one: (1) `build.gradle` fallback path `/opt/groovy/current` is POSIX-only; Canoe must detect `GROOVY_HOME` across Windows and POSIX or resolve Maven Central `org.apache.groovy:groovy-*` when `GROOVY_HOME` lacks Groovy 5/6 or JUnit JARs; (2) `DashboardMain` runs macOS `open`; Canoe must support Windows (`Desktop.browse` / `rundll32`) and `--no-open`; (3) CLI scripts in `bin/` were bash-only; Canoe must ship both `.bat`/`.ps1` and POSIX wrappers (or Gradle/Java cross-platform tasks). | D | W-02, W-09, `DashboardMain.groovy:39-44`, `bin/ste-check` |

## 5. Documentation and verification conventions

| # | Fact | Class | Source |
|---|---|---|---|
| W-40 | All project governance, research, specifications, contracts, plans and tasks live under `docs/` (`constitution.md`, `standards/ste100-summaries.md`, `research/`, `specs/NNN-name/`). | O | `docs/README.md:5-44` |
| W-41 | In-process HTTP contract tests (`DashboardServerTest`) run Javalin on port `0` (ephemeral), test DNS-rebinding `421` via raw `Socket`, test SSE `< 1000 ms` delivery, test 13 WCAG AA color pairs `>= 4.5`, and benchmark 1,000 requests asserting `p95 < 50 ms`. | O | `src/test/groovy/ai/worklog/scaleup/DashboardServerTest.groovy:23,118-211,491-508` |
| W-42 | Every document ends with an ASD-STE100 `## Summary (STE)` section and a `**Remaining 20% (not STE100):**` line. | O | `docs/standards/ste100-summaries.md:35-42` |

## Summary (STE)

The `ai-worklog-scaleup` repository runs a local Groovy server on Javalin with SQLite and server-built HTML. All browser files are local and checked by SHA-256 at build time. Five security checks block external hosts and cross-site writes. The server pushes HTML fragments to the browser over server-sent events in under one second. Three macOS-only details need Windows support in Canoe.

**Remaining 20% (not STE100):** product, class, library and header names; the words "checksum", "fragment", "loopback", "portability" and "ephemeral"; the tables and the diagram.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
