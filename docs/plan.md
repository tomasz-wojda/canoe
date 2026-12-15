# Implementation Plan: Canoe Local Groovy LLM Server, Chat & Dashboard (`MODE: PLAN`)

**Feature ID**: `001-canoe-llm-workbench` | **Date**: 2026-12-14 | **Spec**: [specification.md](specification.md) | **Design**: [design.md](design.md)

**Governing Contracts**: [data-model.md](data-model.md), [contracts/http-and-sse.md](contracts/http-and-sse.md), [contracts/providers-and-lmstudio.md](contracts/providers-and-lmstudio.md), [contracts/ui-and-accessibility.md](contracts/ui-and-accessibility.md), [constitution.md](constitution.md)

---

## 1. Technical Context

- **Language & JVM**: Groovy 5/6 on JDK 26+ (compatible with JDK 21+; host verified on Oracle JDK `26.0.2.1` and local Groovy `6.0.0-beta-2` at `C:\software\opt\groovy\groovy-6.0.0-beta-2` with Maven Central `org.apache.groovy:groovy-*` fallback).
- **Primary Dependencies**: `io.javalin:javalin:6.7.0`, `org.xerial:sqlite-jdbc:3.45.1.0`, `org.slf4j:slf4j-nop:2.0.16`, `junit:junit:4.13.2` (test). Zero vendor LLM SDKs; zero template engines; zero frontend build tools.
- **Vendored Browser Assets**: Bulma `1.0.4`, htmx `2.0.11`, htmx SSE extension `2.2.4`, Bootstrap Icons `1.13.2` copied from `repos/ai-worklog-scaleup/src/main/resources/public/vendor/` with `SHA256SUMS` enforced by Gradle task `checkVendor`.
- **Persistence**: `.canoe/canoe.sqlite` (SQLite WAL mode + foreign keys + `FTS5` search, schema version `1`), `.canoe/secrets/providers.secrets.json` (OS-restricted host-only secret vault), `.canoe/server.json` (singleton instance record), `.canoe/logs/canoe-actions.jsonl` (redacted audit log), and `prompt.log` at workspace root.
- **Target Platforms**: Windows 10/11 (primary verified host) and POSIX (macOS/Linux).
- **Performance Targets**: `< 50 ms` p95 for local HTTP GET/POST/tab switches; `< 200 ms` SSE streaming delta delivery at `<= 20 fps` coalescing; `>= 4.5:1` WCAG AA contrast across all UI token pairs.

---

## 2. Constitution Check

| Principle | Verification Against Plan | Result |
|---|---|---|
| I. Local-Only & Secret Isolation | `CanoeServer` binds `127.0.0.1`; `SecurityGuards` enforces `Host` (`421`), loopback + `Origin`/`X-Canoe` (`403`), and strict `'self'` CSP; `checkVendor` verifies SHA-256; `SecretVault` isolates keys outside SQLite; `LlmHttpClient` sets `Redirect.NEVER`. | Pass |
| II. Scoped Profile, Project & Chat Isolation | `ProfileRepository`, `ProjectRepository`, `MetaPromptRepository`, and `ChatRepository` enforce `profile_id` scoping with nullable `project_id` for standalone Quick Chats. | Pass |
| III. Evidence Honesty | `Provenance` enum (`measured`, `reported`, `estimated`, `unavailable`) attaches to every `TelemetrySnapshot` and `ChatMessage` metric; `SpeedMath` computes decode speed strictly post-TTFT. | Pass |
| IV. Plan-Before-Mutate Lifecycle | `BoundedProcessRunner` executes `lms` via `ProcessBuilder` argv lists; `LoadReviewStore` issues 90 s single-use review tokens from `--estimate-only`; `ifRevision` guards settings and meta-prompts (`409`). | Pass |
| V. Protocol Parity Without Bloat | `OpenAiChatAdapter`, `OpenAiResponsesAdapter`, and `AnthropicMessagesAdapter` cover LM Studio, Google Gemini, OpenAI, Anthropic, Moonshot Kimi (`kimi-k3.1-pro`), DeepSeek, OpenRouter, and Custom endpoints over JDK `HttpClient`. | Pass |
| VI. Calm High-Contrast UI | Sticky top bar (`Profile Switcher` + `Chat` / `Dashboard` / `Models & Providers` + `Live LLM Status Pill`), `17px` base typography, `tabular-nums`, inline `<svg>` sparklines, WCAG AA `>= 4.5:1` verified by automated test. | Pass |
| VII. Modular Code & Documentation | 13 single-purpose packages flowing inward; mandatory file-header, function-header, non-obvious inline, and external-call comments in every file; STE summaries on all docs. | Pass |

---

## 3. Mandatory Code Documentation & Modularity Standards

Every source and test file created in `MODE: EXECUTE` MUST enforce all five engineering rules without exception:
1. **File Comment Block**: Top-of-file comment explaining the file's purpose, architectural layer, and role within Canoe.
2. **Function Comment Block**: Every method/function preceded by a comment describing its single responsibility, every input parameter, and its return value / side effects.
3. **Non-Obvious Inline Comments**: Inline explanations on concurrency guards, SSE newline escaping, Windows retry loops, luminance math, and protocol edge cases.
4. **External Call Annotations**: Every call to a function defined outside the current file annotated with a concise comment stating inputs, outputs, and purpose.
5. **Single-Purpose Modularity**: Distinct responsibilities isolated into dedicated black-box files as mapped in Section 4.

---

## 4. Complete File & Function Specification

### 4.1 Build, Wrapper & Launchers (Repository Root)

- **`settings.gradle`**: Sets root project name to `canoe`.
- **`build.gradle`**:
  - Applies `groovy` and `application` plugins (`mainClass = 'canoe.server.CanoeMain'`, JVM args `-XX:TieredStopAtLevel=1`, `-XX:+UseSerialGC`, `--enable-native-access=ALL-UNNAMED`).
  - Resolves Groovy runtime JARs: inspects `CANOE_GROOVY_HOME`, then `C:\software\opt\groovy\groovy-6.0.0-beta-2`, then `/opt/groovy/current`, falling back to Maven Central `org.apache.groovy:groovy`, `groovy-json`, `groovy-sql`, `groovy-nio`, `groovy-datetime` (`5.0.0`) when a Groovy 5/6 local installation directory is absent; declares `io.javalin:javalin:6.7.0`, `org.xerial:sqlite-jdbc:3.45.1.0`, `org.slf4j:slf4j-nop:2.0.16`, and `testImplementation 'junit:junit:4.13.2'`.
  - Registers task `checkVendor` (verifies `src/main/resources/public/vendor/SHA256SUMS` by SHA-256 and fails on any `http://`, `https://`, or `//` URL inside `src/main/resources/public/`), wired as dependency of `processResources`.
  - Registers task `runtimeClasspathFile` writing `build/canoe.classpath` finalized after `jar` (`archiveFileName = 'canoe.jar'`).
- **`gradle/wrapper/gradle-wrapper.properties`**, **`gradlew`**, **`gradlew.bat`**: Standard Gradle 9.2.0 wrapper pointing to the distribution already cached on host (`~/.gradle/wrapper/dists/gradle-9.2.0-bin`).
- **`bin/canoe.bat`**, **`bin/canoe.ps1`**, **`bin/canoe`**: Cross-platform CLI launchers reading `build/canoe.classpath` and invoking `canoe.server.CanoeMain` with subcommands `start`, `stop`, `status`, `open`.

---

### 4.2 Configuration Layer (`src/main/groovy/canoe/config/`)

1. **`PlatformPaths.groovy`**:
   - `isWindows() -> boolean`: Detects Windows OS via `os.name`.
   - `resolveDataDir(File workspace, Map<String, String> env) -> File`: Resolves `CANOE_DATA_DIR` or `<workspace>/.canoe`.
   - `resolveLmsBinary(Map<String, String> env) -> File`: Searches `CANOE_LMS_BIN`, `%USERPROFILE%\.lmstudio\bin\lms.exe`, `C:\software\LM Studio\resources\app\.webpack\lms.exe`, `~/.lmstudio/bin/lms`, and `PATH`; returns `File` or `null`.
   - `resolveNvidiaSmi(Map<String, String> env) -> File`: Locates `nvidia-smi` executable on `PATH` or standard Windows/Linux driver path; returns `File` or `null`.
2. **`CanoeConfig.groovy`**:
   - Holds `File workspace`, `File dataDir`, `String host = '127.0.0.1'`, `int port = 8787`, `boolean autoOpenBrowser = true`, `File lmsBinary`, `File nvidiaSmiBinary`.
   - Path accessors: `sqliteFile()`, `secretsFile()`, `serverSessionFile()`, `logsDir()`, `auditLogFile()`.
   - `fromArgsAndEnv(File workspace, List<String> args, Map<String, String> env) -> CanoeConfig`: Parses `--port`, `--data-dir`, `--no-open`, and subcommand (`start|stop|status|open`).

---

### 4.3 Core Domain Layer (`src/main/groovy/canoe/domain/`)

1. **`Ids.groovy`**:
   - `newId(String prefix) -> String`: Generates `<prefix>_<12 lowercase hex chars from SecureRandom>`.
   - `isValidId(String id) -> boolean`: Validates `^[a-z0-9][a-z0-9_-]{1,63}$` and rejects Windows device names.
   - `isValidModelKey(String key) -> boolean`: Validates `^[A-Za-z0-9][A-Za-z0-9._:/@-]{0,255}$` (rejects leading `-` and control chars).
2. **`Provenance.groovy`**:
   - Constants and validation for REA truth classes: `MEASURED = 'measured'`, `REPORTED = 'reported'`, `ESTIMATED = 'estimated'`, `UNAVAILABLE = 'unavailable'`, plus `badgeLabel(String source) -> String`.
3. **`Profile.groovy`**: Value class holding all `profiles` fields (`id`, `name`, `description`, `globalRules`, `defaultConnectionId`, `defaultModelId`, `defaultThinking`, `active`, `revision`, `createdAt`, `updatedAt`).
4. **`Project.groovy`**: Value class holding all `projects` fields (`id`, `profileId`, `name`, `description`, `connectionId`, `modelId`, `temperature`, `topP`, `maxOutputTokens`, `archived`, `revision`, `createdAt`, `updatedAt`).
5. **`MetaPrompt.groovy`**: Value class holding `id`, `projectId`, `title`, `category`, `content`, `position`, `enabled`, `revision`, `createdAt`, `updatedAt`, plus `CATEGORIES` validation (`persona`, `constraints`, `context`, `output_format`, `custom`).
6. **`Chat.groovy`** & **`ChatMessage.groovy`**: Value classes mirroring `chats` and `chat_messages` columns with `isQuickChat() -> boolean` (`projectId == null`).
7. **`ProviderCatalog.groovy`**:
   - Defines immutable preset list (`lmstudio`, `google`, `openai`, `anthropic`, `moonshotai` including `kimi-k3.1-pro`, `deepseek`, `openrouter`, `custom`) per `contracts/providers-and-lmstudio.md` §1.
   - `findPreset(String key) -> Map`, `normalizeBaseUrl(String rawUrl) -> String` (enforces scheme, strips trailing slash, rejects credentials/query/fragment and endpoint suffixes), `isChatCapableModelId(String modelId) -> boolean` (filters embedding/reranker/audio IDs).
8. **`ProviderConnection.groovy`**: Value class holding connection metadata, `boolean apiKeySet` (never the secret!), and `List<Map> models`.
9. **`LlmStreamFrame.groovy`**: Typed stream event object (`kind ∈ {start, reasoning, delta, usage, done, error}`, `text`, `tokensIn`, `tokensOut`, `cachedTokens`, `prefillTps`, `decodeTps`, `finishReason`, `errorCode`, `errorMessage`).
10. **`TelemetrySnapshot.groovy`**: Immutable dashboard snapshot combining engine state, latest & 60-sample rolling `List<Map> history`, hardware metrics with `Provenance`, per-provider rollups, and recent requests.
11. **`ConflictException.groovy`** & **`ValidationException.groovy`**: Domain exceptions mapped cleanly to `409` and `400` UI notices.

---

### 4.4 Secret Vault & Atomic I/O Layer (`src/main/groovy/canoe/secrets/`)

1. **`AtomicFiles.groovy`**:
   - `restrictToOwner(Path path) -> void`: Sets `0700`/`0600` via `PosixFileAttributeView` on POSIX or single-owner `ALLOW` DACL via `AclFileAttributeView` on Windows.
   - `writeAtomic(File target, String utf8Content, boolean ownerOnly) -> void`: Writes temp sibling file, applies `restrictToOwner` when `ownerOnly == true`, and executes `Files.move` with `ATOMIC_MOVE` + 5-attempt Windows transient lock backoff (`40 * attempt` ms) and `REPLACE_EXISTING` fallback.
   - `readText(File target, String fallback) -> String`: Fault-tolerant UTF-8 reader.
2. **`Redactor.groovy`**:
   - `redact(String text, Collection<String> knownSecrets) -> String`: Scrubs exact known secret values (length `>= 6`) plus `Bearer <token>`, `x-api-key: <token>`, `sk-[A-Za-z0-9_-]+`, and `api_key=...` patterns before any log or notice write.
3. **`SecretVault.groovy`**:
   - `hasKey(String connectionId) -> boolean`: Checks non-blank stored key without returning it.
   - `getKey(String connectionId) -> String`: Package/gateway-only retrieval of raw key (`''` if unset).
   - `putKey(String connectionId, String apiKey) -> void`: Validates no `\r`/`\n` and `<= 4096` chars, updates map under `synchronized` lock, persists via `AtomicFiles.writeAtomic(..., true)`.
   - `removeKey(String connectionId) -> void`: Removes entry and persists atomically.
   - `allSecretsForRedaction() -> List<String>`: Returns active secret values solely to `Redactor`.

---

### 4.5 SQLite Persistence Layer (`src/main/groovy/canoe/db/`)

1. **`SqliteDatabase.groovy`**:
   - `withSql(Closure<T> work) -> T` and `withTransaction(Closure<T> work) -> T`: Opens JDBC connection (`jdbc:sqlite:<path>`), executes `PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON; PRAGMA synchronous = NORMAL; PRAGMA busy_timeout = 3000;`, runs closure, commits/rolls back, and closes cleanly.
2. **`SchemaMigrator.groovy`**:
   - `migrateAndSeed(SqliteDatabase db) -> void`: Creates all tables, indexes, and `chat_search_fts` from `data-model.md` §3; verifies `schema_meta.schema_version == 1` (throwing `IllegalStateException` if `> 1`); seeds `prof_default` (`Default` profile, `is_active = 1`) and `conn_lmstudio` (`LM Studio (Local)`, `http://127.0.0.1:1234/v1`) when empty.
3. **`ProfileRepository.groovy`**: `listAll()`, `findById(String id)`, `findActive()`, `create(...)`, `update(..., int expectedRevision)`, `setActive(String id)`, `delete(String id)`.
4. **`ProjectRepository.groovy`**: `listByProfile(String profileId, boolean includeArchived)`, `findById(String id)`, `create(...)`, `update(..., int expectedRevision)`, `setArchived(String id, boolean archived)`, `delete(String id, boolean deleteChats)`.
5. **`MetaPromptRepository.groovy`**: `listByProject(String projectId)`, `findById(String id)`, `create(String projectId, String title, String category, String content)`, `update(String id, String title, String category, String content, int expectedRevision)`, `setEnabled(String id, boolean enabled)`, `move(String projectId, String id, String direction)`, `delete(String id)`.
6. **`ProviderRepository.groovy`**: `listAll(SecretVault vault)`, `findById(String id, SecretVault vault)`, `saveConnection(Map conn, List<Map> models, Integer expectedRevision)`, `updateHealth(String id, String status, String message)`, `replaceDiscoveredModels(String id, List<Map> models)`, `delete(String id)`.
7. **`ChatRepository.groovy`**: `listByProfile(String profileId, boolean includeArchived)`, `searchFts(String profileId, String query)`, `findById(String chatId)`, `listMessages(String chatId)`, `createChat(String profileId, String projectId, String title, String connId, String modelId, String thinking)`, `appendMessage(Map msg)`, `finalizeAssistantMessage(String msgId, Map outcome)`, `renameChat(String chatId, String title, boolean custom)`, `setPinned(String chatId, boolean pinned)`, `moveChat(String chatId, String projectId)`, `branchChat(String sourceChatId, String upToMessageId)`, `deleteChat(String chatId)`.
8. **`TelemetryRepository.groovy`**: `recordStart(Map req)`, `recordFinish(String reqId, Map outcome)`, `listRecent(int limit)`, `summarizeByProvider()`, `pruneOldest(int keepMax)`.
9. **`AuditRepository.groovy`**: `append(String action, String target, boolean ok, String detail)` -> writes redacted JSONL line to `.canoe/logs/canoe-actions.jsonl` and keeps 50 latest entries in memory.

---

### 4.6 Outbound LLM Protocol Gateway (`src/main/groovy/canoe/providers/`)

1. **`LlmHttpClient.groovy`**:
   - Wraps a shared `java.net.http.HttpClient` (`Redirect.NEVER`, `connectTimeout = 10 s`, virtual-thread executor).
   - `sendJsonGet(URI uri, Map<String, String> headers, Duration timeout) -> Map`: Performs GET, classifies non-2xx via `classifyHttpError(int status)` after closing body without echoing it, parses JSON via `JsonSlurper`.
   - `openSsePost(URI uri, Map<String, String> headers, String jsonBody, Duration timeout) -> HttpResponse<InputStream>`: Opens streaming POST, classifies non-2xx errors safely, returns response stream for `SseLineReader`.
   - `classifyHttpError(int status) -> Map`: Maps `401/403`, `404`, `429`, `400/422`, `5xx` per `contracts/providers-and-lmstudio.md` §2.4.
2. **`SseLineReader.groovy`**:
   - `readEvents(InputStream stream, AtomicBoolean cancelled, Closure onEvent) -> void`: Reads UTF-8 lines with a `4 MiB` single-event buffer cap, accumulates `event:` and multi-line `data:` fields, closes `stream` immediately when `cancelled.get()` becomes `true`, and invokes `onEvent(String eventType, String dataPayload)`.
3. **`OpenAiChatAdapter.groovy`**:
   - `discoverModels(ProviderConnection conn, String apiKey) -> List<Map>`
   - `streamChat(ProviderConnection conn, String apiKey, Map request, AtomicBoolean cancelled, Closure<Void> onFrame) -> void`: Implements `openai-chat` (`LM Studio`, `Google Gemini`, `Moonshot Kimi / kimi-k3.1-pro`, `DeepSeek`, `OpenRouter`, `Custom`) including `stream_options.include_usage` (with automatic 400 fallback for strict custom servers) and `reasoning_content` / `reasoning` extraction.
4. **`OpenAiResponsesAdapter.groovy`**:
   - `discoverModels(...)` and `streamChat(...)` for `openai-responses` (`/v1/responses`, `response.output_text.delta`, `response.reasoning_summary_text.delta`, `response.completed`).
5. **`AnthropicMessagesAdapter.groovy`**:
   - `discoverModels(...)` (cursor pagination via `after_id` & `has_more`) and `streamChat(...)` for `anthropic` (`/v1/messages`, `x-api-key`, `anthropic-version: 2023-06-01`, `text_delta`, `thinking_delta`).
6. **`ProviderGateway.groovy`**:
   - Routes `discoverModels`, `testConnection`, and `streamChat` to the matching protocol adapter based on `conn.protocol`.

---

### 4.7 LM Studio CLI & REST Lifecycle Layer (`src/main/groovy/canoe/lmstudio/`)

1. **`BoundedProcessRunner.groovy`**:
   - `run(List<String> argv, Duration timeout, int maxBytes) -> Map`: Executes `ProcessBuilder(argv)` (`redirectErrorStream = false`, no shell), reads stdout/stderr concurrently up to `maxBytes`, enforces `process.waitFor(timeout)`, calls `destroyForcibly()` on timeout (`timedOut: true`), and returns `[exitCode, stdout, stderr, timedOut, truncated]`.
2. **`LmStudioRestClient.groovy`**:
   - `fetchNativeModels(String baseUrl) -> List<Map>`: Queries `GET <host>/api/v0/models` (`1.5 s` timeout) returning enriched architecture/quantization/context/state maps, falling back to `GET <baseUrl>/models` when `/api/v0/models` is absent.
3. **`LmStudioCli.groovy`**:
   - `isAvailable() -> boolean`, `binaryPath() -> String`
   - `serverStatus() -> Map`, `startServer(int port) -> Map`, `stopServer() -> Map`
   - `listDownloadedModels() -> List<Map>` (`lms ls --llm --json` filtered by `ProviderCatalog.isChatCapableModelId`)
   - `listLoadedModels() -> List<Map>` (`lms ps --json`)
   - `buildLoadArgv(Map params, boolean estimateOnly) -> List<String>`: Validates all parameters against `contracts/providers-and-lmstudio.md` §4.3.
   - `estimateLoad(Map params) -> Map`, `loadModel(Map params) -> Map`, `unloadModel(String identifierOrAll) -> Map`.
4. **`LoadReviewStore.groovy`**:
   - Thread-safe `ConcurrentHashMap` holding 90-second single-use `LoadReview` records (`reviewId`, `paramsSignature`, `estimateOutput`, `expiresAtMillis`), pruning expired entries automatically.

---

### 4.8 Markdown, Telemetry, Events & Services (`canoe.markdown`, `canoe.telemetry`, `canoe.events`, `canoe.service`)

1. **`HtmlEscaper.groovy`**:
   - `esc(Object val) -> String` (`&`, `<`, `>`, `"`, `'`), `clip(Object val, int max) -> String`.
2. **`MarkdownRenderer.groovy`**:
   - `render(String markdown) -> String`: Parses fenced code blocks (` ```lang ... ``` `) first, escaping code content, encoding every internal newline inside `<pre><code>` as `&#10;` (so single-line SSE transport preserves indentation), and wrapping with header bar (`lang` label + `<button type="button" data-copy-code>`). Converts remaining prose blocks safely (escaped inline `` `code` ``, `#..####` headings, `**bold**`, `*italic*`, `[label](http(s)://...)` links, bullet/numbered lists, `>` blockquotes, and pipe tables).
3. **`SpeedMath.groovy`**:
   - `computeDecodeTps(Integer tokensOut, Long durationMs, Long ttftMs) -> Double`: Implements post-TTFT decode formula (`data-model.md` §4.3).
   - `estimateTokens(String text) -> int`: Returns `Math.max(1, (int) Math.ceil(text.length() / 3.8d))` when non-empty (`0` when empty).
4. **`HostHardwareProbe.groovy`**:
   - `sample() -> Map`: Reads JVM/OS `com.sun.management.OperatingSystemMXBean` CPU load & physical RAM (`Provenance.MEASURED`), workspace `File.usableSpace` / `totalSpace` (`Provenance.MEASURED`), and runs bounded `1.5 s` `nvidia-smi --query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu,power.draw,power.limit --format=csv,noheader,nounits` when `nvidiaSmiBinary != null` (marking GPU fields `Provenance.UNAVAILABLE` when absent or failed).
5. **`TelemetryCollector.groovy`**:
   - Maintains active inference state (`phase`, `activeModelLabel`, `liveDecodeTps`, `activeStreams`), a 60-element rolling history ring buffer sampled every `5 s`, and builds `TelemetrySnapshot` merging `HostHardwareProbe`, `LmStudioCli`/`LmStudioRestClient` status, and `TelemetryRepository` aggregates.
6. **`EventHub.groovy`** & **`StreamCoalescer.groovy`**:
   - `EventHub`: Manages `CopyOnWriteArrayList<SseClient>`, 15 s `: hb` daemon heartbeat, and `broadcast(String eventName, String htmlFragment)` normalizing outer `\r?\n` to spaces while keeping `&#10;` entities intact.
   - `StreamCoalescer`: Buffers rapid token updates per `messageId`, pushing `msg-{id}-body` at most once every `50 ms` and `msg-{id}-meta` every `400 ms`, with synchronous `flushNow()` on stream finish/cancel/error.
7. **`PromptAssembler.groovy`**:
   - `assemble(Profile profile, Project project, List<MetaPrompt> metaPrompts, Chat chat) -> Map`: Returns `[systemPrompt: String, layers: List<Map>, byteCount: int, estimatedTokens: int, digest: String, provenance: Provenance.ESTIMATED]` per `data-model.md` §4.2.
8. **`ProfileService.groovy`**, **`ProjectService.groovy`**, **`ProviderService.groovy`**, **`LmStudioLifecycleService.groovy`**, **`ChatService.groovy`**:
   - Application orchestrators enforcing validation, model resolution precedence (`data-model.md` §4.1), active stream abort registry (`ConcurrentHashMap<String, Runnable> activeAborts` keyed by `chatId`), auto-titling of new chats from the first user prompt, single-flight `AtomicBoolean` lock on `lms load`, and `AuditRepository` logging.

---

### 4.9 Views, Server & STE Checker (`canoe.views`, `canoe.server`, `canoe.ste`)

1. **`SvgSparklines.groovy`**:
   - `renderSparkline(String label, List<Number> values, Number maxVal, String unit) -> String`: Renders accessible inline `<svg viewBox="0 0 240 48">` polyline + shaded polygon (or empty-state baseline when all samples are `null`).
2. **`LayoutViews.groovy`**, **`ChatViews.groovy`**, **`ProjectSettingsViews.groovy`**, **`DashboardViews.groovy`**, **`ModelSettingsViews.groovy`**:
   - Pure Groovy escaped HTML view builders implementing the exact top navigation bar, Tab 1 Chat + Quick Chats + Projects + Meta-Prompt Editor + Effective Prompt Inspector, Tab 2 Dashboard cards + provenance badges + sparklines + request tables, and Tab 3 LM Studio Launcher + Cloud Provider Editor per `design.md` §4 and `contracts/ui-and-accessibility.md`.
3. **`SecurityGuards.groovy`**:
   - `securityHeaders() -> Map<String, String>`, `isLoopback(Context ctx) -> boolean`, `isHostAllowed(Context ctx, int port) -> boolean`, `isSameOriginAllowed(Context ctx, int port) -> boolean`.
4. **`CanoeServer.groovy`** & Controllers (`PageController`, `ChatController`, `ProjectController`, `ProviderController`, `LmStudioController`):
   - Configures Javalin `6.7.0` (`useVirtualThreads = true`, `defaultHost = '127.0.0.1'`, classpath `/public` static files), registers `before` security filter (`421` / `403`), and binds all routes in `contracts/http-and-sse.md` §2.
5. **`CanoeMain.groovy`**:
   - CLI entrypoint supporting `start` (checks singleton `.canoe/server.json` via `ProcessHandle.of(pid)`, runs `SchemaMigrator`, starts `TelemetryCollector` and `CanoeServer`, opens browser via `Desktop.getDesktop().browse(...)` unless `--no-open`), `status` (queries `/healthz`), `open`, and `stop` (graceful shutdown).
6. **`SteChecker.groovy`** & **`SteMain.groovy`**:
   - Evaluates STE100 sentence rules and outputs `{text, ste_percent, remaining}` JSON for summary verification.
7. **Static Assets (`src/main/resources/public/`)**:
   - `vendor/` (`bulma/`, `htmx/`, `bootstrap-icons/`, `SHA256SUMS`), `app.css` (WCAG AA palette from `contracts/ui-and-accessibility.md` §2), `canoe.js` (keyboard shortcuts, smart scroll, code copy from `contracts/ui-and-accessibility.md` §4).

---

### 4.10 Automated Test Suite (`src/test/groovy/canoe/`)

1. **`SchemaAndRepositoryTest.groovy`**: Tests `SchemaMigrator` seeding (`Default` profile, `LM Studio (Local)` connection), unknown `schema_version` rejection, `Profile -> Project -> MetaPrompt -> Chat -> Message` CRUD, optimistic `revision` `409` conflicts, `FTS5` search, and chat branching.
2. **`PromptAssemblerTest.groovy`**: Verifies deterministic layer ordering (`Profile` + enabled `Project MetaPrompts` by `position` + `Chat override`), disabled meta-prompt exclusion, Quick Chat (`project_id == null`) isolation, and empty-prompt omission.
3. **`SecretVaultAndRedactorTest.groovy`**: Verifies atomic storage, zero secret presence in `ProviderConnection` DTOs and SQLite tables, key clearing on `baseUrl`/`protocol` change, Windows/POSIX permissions, and `Redactor` scrubbing.
4. **`MarkdownRendererTest.groovy`**: Verifies XSS escaping (`<script>`, `javascript:` URLs blocked), fenced code blocks preserving `&#10;` across single-line SSE normalization, tables, lists, and headings.
5. **`ProviderGatewayProtocolTest.groovy`**: Runs local JDK `HttpServer` mock SSE endpoints testing all 3 protocols: `openai-chat` (LM Studio, Google Gemini, Moonshot Kimi `kimi-k3.1-pro`, DeepSeek `reasoning_content`), `openai-responses` (OpenAI `response.output_text.delta` + `reasoning_summary_text.delta`), and `anthropic` (cursor-paginated `/models`, `text_delta` + `thinking_delta`), plus `401/404/429` error body suppression and mid-stream `Stop` cancellation.
6. **`LmStudioLifecycleTest.groovy`**: Tests `LmStudioCli` argument-list validation (rejecting leading `-` injection), `--estimate-only` `LoadReviewStore` 90 s token lifecycle, single-flight load lock, and graceful degradation when `lms` is absent or server is stopped.
7. **`SpeedAndTelemetryTest.groovy`**: Verifies post-TTFT decode speed math, REA `Provenance` labeling (`measured/reported/estimated/unavailable`), and `SvgSparklines` rendering.
8. **`CanoeServerContractAndPerfTest.groovy`**: In-process Javalin (`port = 0`) end-to-end test verifying CSP headers, DNS-rebinding `421` via raw `Socket`, CSRF `403` without `Origin`/`X-Canoe`, top-bar 3-tab switching, end-to-end streaming chat over SSE `< 200 ms`, 13+ WCAG AA color pairs `>= 4.5:1` at `>= 17px` root font, and 1,000-request benchmark asserting `p95 < 50 ms`.

---

## 5. Risks & Mitigations

| Risk | Why Accepted | Mitigation |
|---|---|---|
| Host `GROOVY_HOME` points to `groovy-4.0.24` while JDK is `26.0.2.1` | Existing user environment variable on Windows host (`UNK-03`) | `build.gradle` prioritizes `C:\software\opt\groovy\groovy-6.0.0-beta-2` / `CANOE_GROOVY_HOME` and falls back to Maven Central Groovy 5 + explicit `junit:4.13.2`. |
| Single-line SSE collapses `\n` inside `<pre><code>` | Javalin `SseClient.sendEvent` single-line HTML swap pattern (`EV-06`) | `MarkdownRenderer` encodes code newlines as `&#10;` before `EventHub` normalizes outer whitespace; covered by `MarkdownRendererTest`. |
| LM Studio server stopped or no GPU `nvidia-smi` present | Normal workstation state (`UNK-01`, `UNK-04`) | Non-fatal probes with `1.5 s`–`5 s` timeouts; UI shows `Offline` / `Unavailable` honestly and offers `Start Server` when `lms.exe` exists. |
| Provider model list omits new model IDs (e.g., `kimi-k3.1-pro`) | Cloud APIs occasionally lag `/models` listings (`UNK-02`) | Preset quick-add chips (`kimi-k3.1-pro`, `deepseek-reasoner`, `gemini-2.5-pro`, etc.) + arbitrary manual Model ID input alongside `/models` discovery. |

---

## 6. Sequential Implementation Checklist

IMPLEMENTATION CHECKLIST
1. Create `settings.gradle`, `build.gradle` (with cross-platform Groovy 5/6 resolution, Javalin 6.7.0, sqlite-jdbc 3.45.1.0, slf4j-nop 2.0.16, JUnit 4.13.2, `checkVendor`, and `runtimeClasspathFile`), and Gradle wrapper files (`gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.properties`).
2. Copy verified vendored frontend assets (`bulma 1.0.4`, `htmx 2.0.11`, `sse 2.2.4`, `bootstrap-icons 1.13.2`, and `SHA256SUMS`) from `repos/ai-worklog-scaleup/src/main/resources/public/vendor/` into `src/main/resources/public/vendor/` and verify `checkVendor` passes.
3. Implement `canoe.config.PlatformPaths` and `canoe.config.CanoeConfig` for workspace paths, port/CLI flags, Windows/POSIX `lms.exe` discovery, and optional `nvidia-smi` discovery.
4. Implement core domain classes in `canoe.domain`: `Ids`, `Provenance`, `Profile`, `Project`, `MetaPrompt`, `Chat`, `ChatMessage`, `ProviderCatalog`, `ProviderConnection`, `LlmStreamFrame`, `TelemetrySnapshot`, `ConflictException`, and `ValidationException`.
5. Implement `canoe.secrets.AtomicFiles`, `canoe.secrets.Redactor`, and `canoe.secrets.SecretVault` enforcing Windows/POSIX owner-only file permissions, Windows 5-attempt atomic rename retry, and secret scrubbing; verify with `SecretVaultAndRedactorTest`.
6. Implement `canoe.db.SqliteDatabase` and `canoe.db.SchemaMigrator` creating all schema v1 tables, indexes, `FTS5` virtual table `chat_search_fts`, and initial seeds (`Default` profile and `LM Studio (Local)` connection).
7. Implement repositories in `canoe.db`: `ProfileRepository`, `ProjectRepository`, `MetaPromptRepository`, `ProviderRepository`, `ChatRepository`, `TelemetryRepository`, and `AuditRepository`; verify with `SchemaAndRepositoryTest`.
8. Implement `canoe.markdown.HtmlEscaper` and `canoe.markdown.MarkdownRenderer` with XSS escaping, code-copy headers, and `&#10;` newline encoding inside `<pre><code>`; verify with `MarkdownRendererTest`.
9. Implement `canoe.service.PromptAssembler` combining Profile global rules, ordered enabled Project meta-prompts, and Chat overrides with token estimation; verify with `PromptAssemblerTest`.
10. Implement outbound protocol gateway in `canoe.providers`: `LlmHttpClient` (`Redirect.NEVER` + sanitized error mapping), `SseLineReader` (`4 MiB` cap + instant cancel), `OpenAiChatAdapter`, `OpenAiResponsesAdapter`, `AnthropicMessagesAdapter`, and `ProviderGateway`; verify all 3 protocols and `kimi-k3.1-pro` / `deepseek-reasoner` / Gemini / OpenAI / Anthropic flows with `ProviderGatewayProtocolTest`.
11. Implement LM Studio local lifecycle bridge in `canoe.lmstudio`: `BoundedProcessRunner`, `LmStudioRestClient`, `LmStudioCli`, and `LoadReviewStore`; verify argument validation and two-step `--estimate-only` review-then-load flow with `LmStudioLifecycleTest`.
12. Implement telemetry and SSE streaming infrastructure: `canoe.telemetry.SpeedMath`, `HostHardwareProbe`, `TelemetryCollector`, `canoe.events.EventHub`, and `StreamCoalescer`; verify with `SpeedAndTelemetryTest`.
13. Implement application orchestration services in `canoe.service`: `ProfileService`, `ProjectService`, `ProviderService`, `LmStudioLifecycleService`, and `ChatService` (including virtual-thread streaming and instant `Stop` abort registry).
14. Implement high-contrast accessible frontend assets `src/main/resources/public/app.css` and `src/main/resources/public/canoe.js` (`Alt+1/2/3` tab shortcuts, `/` search, `Enter` send, smart scroll, code copy).
15. Implement server-rendered HTML views in `canoe.views`: `SvgSparklines`, `LayoutViews` (sticky top bar with Profile Switcher, 3 primary tabs, and live LLM status pill), `ChatViews`, `ProjectSettingsViews` (ordered Meta-Prompt stack + Effective Prompt Preview), `DashboardViews`, and `ModelSettingsViews` (LM Studio Launcher + Cloud API Provider Editor).
16. Implement HTTP edge in `canoe.server`: `SecurityGuards` (`127.0.0.1`, `Host` `421`, CSRF `403`, strict `'self'` CSP), `CanoeServer`, `PageController`, `ChatController`, `ProjectController`, `ProviderController`, `LmStudioController`, and `CanoeMain`, plus `canoe.ste.SteChecker`, `SteMain`, and cross-platform launchers (`bin/canoe.bat`, `bin/canoe.ps1`, `bin/canoe`).
17. Implement and run `CanoeServerContractAndPerfTest` and full Gradle `check` suite, verifying 100% test pass rate, zero remote URLs, WCAG AA contrast `>= 4.5:1`, SSE streaming `< 200 ms`, and HTTP p95 `< 50 ms`, and record verification evidence in `docs/verification.md` and `prompt.log`.

## Summary (STE)

This plan gives the complete file map, class list, method contracts, test suite and seventeen-step build checklist for Canoe. Thirteen modular Groovy packages isolate domain objects, SQLite storage, the secret file, three LLM protocols, LM Studio, telemetry and HTML views. Every source file and every function must carry full header and inline comments. No creative choices remain open before the execute phase begins.

**Remaining 20% (not STE100):** package, class, method, library and file names; the words "meta-prompts", "telemetry", "coalescer", "sparklines" and "orchestration"; the tables and checklist items.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
