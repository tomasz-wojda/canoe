---
description: "Phased execution task list for 001-canoe-llm-workbench"
---

# Tasks: Canoe Local Groovy LLM Server, Chat & Dashboard

**Input**: Design and specification artifacts under `docs/` (`constitution.md`, `design.md`, `specification.md`, `data-model.md`, `contracts/*.md`, `plan.md`)

**Format**: `[ID] [P?] [Story?] Description`
- **[P]**: Safe to execute in parallel (disjoint files, no unmet dependency)
- **[Story]**: Mapped User Story (`US1`..`US7` in `specification.md`)

---

## Phase 1: Project Skeleton & Vendored Asset Gate

- [x] T001 Create `settings.gradle`, `build.gradle` (Groovy 5/6 resolution, Javalin 6.7.0, sqlite-jdbc 3.45.1.0, slf4j-nop 2.0.16, JUnit 4.13.2, `checkVendor`, `runtimeClasspathFile`), and Gradle wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.properties`)
- [x] T002 [P] Create source and test directory trees `src/main/groovy/canoe/{config,domain,secrets,db,providers,lmstudio,telemetry,markdown,events,service,views,server,ste}/`, `src/main/resources/public/`, and `src/test/groovy/canoe/`
- [x] T003 [P] Copy verified vendored assets (`bulma 1.0.4`, `htmx 2.0.11`, `sse 2.2.4`, `bootstrap-icons 1.13.2`, `SHA256SUMS`) from `repos/ai-worklog-scaleup/src/main/resources/public/vendor/` into `src/main/resources/public/vendor/`
- [x] T004 Verify `./gradlew.bat checkVendor` passes and fails as expected when a synthetic remote URL is tested

**Checkpoint**: Gradle build initializes cleanly on JDK 26+ and verifies vendored asset SHA-256 checksums.

---

## Phase 2: Foundational Domain, Config, Secret Vault & SQLite Schema

- [x] T005 [P] Implement `src/main/groovy/canoe/config/PlatformPaths.groovy` and `CanoeConfig.groovy` (Windows/POSIX paths, `lms.exe` & `nvidia-smi` lookup, CLI argument parsing)
- [x] T006 [P] Implement domain value types in `src/main/groovy/canoe/domain/`: `Ids.groovy`, `Provenance.groovy`, `ConflictException.groovy`, `ValidationException.groovy`
- [x] T007 [P] Implement domain entities in `src/main/groovy/canoe/domain/`: `Profile.groovy`, `Project.groovy`, `MetaPrompt.groovy`, `Chat.groovy`, `ChatMessage.groovy`, `ProviderCatalog.groovy`, `ProviderConnection.groovy`, `LlmStreamFrame.groovy`, `TelemetrySnapshot.groovy`
- [x] T008 [P] Implement `src/main/groovy/canoe/secrets/AtomicFiles.groovy`, `Redactor.groovy`, and `SecretVault.groovy` with POSIX `0600` / Windows owner-only ACLs and 5-attempt atomic rename retry
- [x] T009 Write and pass `src/test/groovy/canoe/SecretVaultAndRedactorTest.groovy`
- [x] T010 Implement `src/main/groovy/canoe/db/SqliteDatabase.groovy` (`WAL`, `foreign_keys=ON`, `busy_timeout=3000`) and `SchemaMigrator.groovy` (all 9 tables, indexes, `chat_search_fts`, schema version guard, default seeds)
- [x] T011 [P] Implement `ProfileRepository.groovy`, `ProjectRepository.groovy`, and `MetaPromptRepository.groovy` in `src/main/groovy/canoe/db/`
- [x] T012 [P] Implement `ProviderRepository.groovy`, `ChatRepository.groovy`, `TelemetryRepository.groovy`, and `AuditRepository.groovy` in `src/main/groovy/canoe/db/`
- [x] T013 Write and pass `src/test/groovy/canoe/SchemaAndRepositoryTest.groovy`
- [x] T014 [P] Implement `src/main/groovy/canoe/markdown/HtmlEscaper.groovy` and `MarkdownRenderer.groovy` (XSS-safe Markdown + `&#10;` code newline preservation + copy button markup) and pass `src/test/groovy/canoe/MarkdownRendererTest.groovy`
- [x] T015 [P] Implement `src/main/groovy/canoe/events/EventHub.groovy` (15 s heartbeat, single-line SSE dispatch) and `StreamCoalescer.groovy` (50 ms body / 400 ms meta throttling)
- [x] T016 Implement `src/main/groovy/canoe/server/SecurityGuards.groovy` and base `CanoeServer.groovy` skeleton (`/healthz`, `/events`, static `/public`, `127.0.0.1` bind, `Host` `421`, CSRF `403`, strict CSP)

**Checkpoint**: Database, secret vault, Markdown renderer, SSE hub, and hardened Javalin server skeleton pass unit tests.

---

## Phase 3: User Story 1 — Profiles & Workspace Scoping (Priority: P1)

- [x] T017 [US1] Implement `src/main/groovy/canoe/service/ProfileService.groovy` (create, switch active, update global rules & default model with `ifRevision`, delete with last-profile guard)
- [x] T018 [P] [US1] Implement `src/main/groovy/canoe/views/LayoutViews.groovy` (HTML shell, sticky top bar with Profile Switcher, 3 primary tabs `Chat` / `Dashboard` / `Models & Providers`, `#top-status` pill, `#notice` banner, Profile create/edit drawer)
- [x] T019 [US1] Wire Profile and top-tab routes in `src/main/groovy/canoe/server/PageController.groovy`

**Checkpoint**: Users can create, edit, switch, and isolate Profiles and flip among the 3 top tabs in `< 50 ms`.

---

## Phase 4: User Story 2 — Projects & Composable Meta-Prompts (Priority: P1)

- [x] T020 [P] [US2] Implement `src/main/groovy/canoe/service/PromptAssembler.groovy` and pass `src/test/groovy/canoe/PromptAssemblerTest.groovy`
- [x] T021 [US2] Implement `src/main/groovy/canoe/service/ProjectService.groovy` (project CRUD, model/sampling overrides, meta-prompt add/edit/toggle/reorder/delete with `409` revision check)
- [x] T022 [P] [US2] Implement `src/main/groovy/canoe/views/ProjectSettingsViews.groovy` (project settings form, ordered Meta-Prompt cards with category tags/toggles/up-down controls, Live Effective System Prompt Preview)
- [x] T023 [US2] Wire routes in `src/main/groovy/canoe/server/ProjectController.groovy`

**Checkpoint**: Project settings store ordered composable meta-prompts and display accurate effective system prompt previews.

---

## Phase 5: User Story 6 & User Story 5 — Multi-Provider Gateway & LM Studio Launcher (Priority: P1)

- [x] T024 [P] [US6] Implement `src/main/groovy/canoe/providers/LlmHttpClient.groovy` (`Redirect.NEVER`, sanitized HTTP error classifier) and `SseLineReader.groovy` (`4 MiB` cap, instant stream cancel)
- [x] T025 [P] [US6] Implement `OpenAiChatAdapter.groovy` (LM Studio, Google Gemini, Moonshot Kimi `kimi-k3.1-pro`, DeepSeek `reasoning_content`, OpenRouter, Custom)
- [x] T026 [P] [US6] Implement `OpenAiResponsesAdapter.groovy` (OpenAI `/v1/responses`) and `AnthropicMessagesAdapter.groovy` (Anthropic `/v1/messages` + paginated `/v1/models` + `thinking` delta)
- [x] T027 [US6] Implement `ProviderGateway.groovy` and `src/main/groovy/canoe/service/ProviderService.groovy` (preset catalog, `/models` discovery, manual Model ID entry, key-clear-on-URL-change rule, health test)
- [x] T028 [US6] Write and pass `src/test/groovy/canoe/ProviderGatewayProtocolTest.groovy` against in-process mock SSE servers for all 3 protocols and all 6 flagship providers
- [x] T029 [P] [US5] Implement `src/main/groovy/canoe/lmstudio/BoundedProcessRunner.groovy`, `LmStudioRestClient.groovy`, `LmStudioCli.groovy`, and `LoadReviewStore.groovy`
- [x] T030 [US5] Implement `src/main/groovy/canoe/service/LmStudioLifecycleService.groovy` (server start/stop/status, inventory merge, 90 s `--estimate-only` load plan, single-flight `lms load -y`, `lms unload`) and pass `src/test/groovy/canoe/LmStudioLifecycleTest.groovy`
- [x] T031 [P] [US5] [US6] Implement `src/main/groovy/canoe/views/ModelSettingsViews.groovy` (Tab 3: LM Studio Local Launcher + Cloud/Custom API Providers Editor with preset selector and quick-add model chips)
- [x] T032 [US5] [US6] Wire routes in `src/main/groovy/canoe/server/LmStudioController.groovy` and `ProviderController.groovy`

**Checkpoint**: Tab 3 launches/switches local LM Studio models safely and connects/discovers Google, OpenAI, Anthropic, Kimi K3.1 Pro, DeepSeek, and custom models with host-only secret storage.

---

## Phase 6: User Story 3 & User Story 7 — Standalone Quick Chats, Project Chats & Live Streaming (Priority: P1/P2)

- [x] T033 [US3] Implement `src/main/groovy/canoe/service/ChatService.groovy` (Quick Chats `project_id = NULL`, Project Chats, model inheritance resolution, virtual-thread streaming turns, 50 ms coalesced SSE dispatch, instant `Stop` abort handle, auto-title, `FTS5` search, move, pin, branch, Markdown/JSON export)
- [x] T034 [P] [US3] [US7] Implement `src/main/groovy/canoe/views/ChatViews.groovy` (sidebar Quick Chats + Projects accordion + search, chat header + Effective Prompt Inspector, message bubbles with `<details>` reasoning blocks & code copy, composer with model override picker, reasoning effort selector, and `Stop` button)
- [x] T035 [US3] [US7] Wire routes in `src/main/groovy/canoe/server/ChatController.groovy`

**Checkpoint**: Both standalone Quick Chats and meta-prompted Project Chats stream answers and reasoning traces smoothly with instant Stop, FTS5 search, branching, and export.

---

## Phase 7: User Story 4 — Operational LLM & Hardware Status Dashboard (Priority: P1)

- [x] T036 [P] [US4] Implement `src/main/groovy/canoe/telemetry/SpeedMath.groovy`, `HostHardwareProbe.groovy`, and `TelemetryCollector.groovy` (60-sample rolling history, post-TTFT decode speed, JVM CPU/RAM/Disk, optional `nvidia-smi` GPU probe, REA `Provenance` tags)
- [x] T037 [P] [US4] Implement `src/main/groovy/canoe/views/SvgSparklines.groovy` and `DashboardViews.groovy` (Engine & Provider cards, 4 primary metric cards with provenance badges & inline SVG sparklines, per-provider totals, Recent Requests ledger)
- [x] T038 [US4] Write and pass `src/test/groovy/canoe/SpeedAndTelemetryTest.groovy` and wire Dashboard live SSE updates into `TelemetryCollector` and `PageController`

**Checkpoint**: Tab 2 Dashboard displays real-time LLM status, hardware sensors, provenance labels, SVG sparklines, and request/token audit tables.

---

## Phase 8: Styling, Client Ergonomics, CLI Entrypoint & STE Tooling

- [x] T039 [P] Write `src/main/resources/public/app.css` implementing the high-contrast WCAG AA light palette (`17px` base, `tabular-nums`, chat split layout, dashboard cards, calm `.htmx-settling`)
- [x] T040 [P] Write `src/main/resources/public/canoe.js` (`Alt+1/2/3` tab shortcuts, `/` search, `n` new quick chat, IME-safe `Enter` send, `Escape` stop/close, smart 80 px bottom-pinned stream scroll, `[data-copy-code]` clipboard handler)
- [x] T041 [P] Implement `src/main/groovy/canoe/ste/SteChecker.groovy` and `SteMain.groovy`
- [x] T042 Implement `src/main/groovy/canoe/server/CanoeMain.groovy` (`start|status|open|stop`, singleton `.canoe/server.json` PID check, cross-platform `Desktop.browse`) and cross-platform launcher scripts `bin/canoe.bat`, `bin/canoe.ps1`, and `bin/canoe`

**Checkpoint**: Application starts, opens, reports status, and stops cleanly from one command on Windows and POSIX.

---

## Phase 9: End-to-End Verification, Accessibility, Performance & Polish

- [x] T043 Implement and pass `src/test/groovy/canoe/CanoeServerContractAndPerfTest.groovy` (CSP headers, DNS-rebinding `421`, CSRF `403`, zero secret leakage, 3-tab navigation, full streaming chat `< 200 ms`, 13+ WCAG AA color pairs `>= 4.5:1`, 1,000-request benchmark `p95 < 50 ms`)
- [x] T044 Run `SteChecker` across all `docs/**/*.md` summaries ensuring `>= 80%` STE compliance
- [x] T045 Audit every source and test file against the mandatory 5-point comment and modularity standard (file header, function header, inline non-obvious, external call comments, single-responsibility modularity)
- [x] T046 Execute validation scenarios `V1`–`V15` in `docs/quickstart.md` and record measured outcomes in `docs/verification.md` and `prompt.log`

---

## Execution Dependencies

- **Phase 1 -> Phase 2** blocks all user story phases.
- After **Phase 2**, **Phase 3 (US1)**, **Phase 4 (US2)**, and **Phase 5 (US5/US6)** can proceed in parallel.
- **Phase 6 (US3/US7)** integrates Phase 3, Phase 4, and Phase 5.
- **Phase 7 (US4)** and **Phase 8** integrate into **Phase 9** final verification.

## Summary (STE)

This task list breaks the Canoe build into forty-six tasks across nine phases. Phases 1 and 2 set up Gradle, vendored assets, the secret file and the SQLite database. Phases 3 to 7 deliver profiles, project meta-prompts, LM Studio and cloud providers, streaming chats and the LLM status dashboard. Phases 8 and 9 finish keyboard shortcuts, launcher scripts, contrast checks and the 50-millisecond speed test.

**Remaining 20% (not STE100):** file, class, tool and phase names; the words "vendored", "meta-prompts", "telemetry" and "millisecond"; the task list items.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
