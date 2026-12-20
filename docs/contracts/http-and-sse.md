# Contract: Local HTTP API & Server-Sent Events (SSE)

**Status**: Approved (`MODE: PLAN`) | **Date**: 2026-12-14 | **Spec**: [specification.md](../specification.md)

---

## 1. Network Binding & Mandatory Security Headers

- **Bind Address**: `127.0.0.1` (configurable port, default `8787` via `--port` or `CANOE_PORT`).
- **Response Headers on All Dynamic Routes**:
  - `Content-Security-Policy`: `default-src 'self'; connect-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'`
  - `X-Content-Type-Options`: `nosniff`
  - `Referrer-Policy`: `no-referrer`
  - `Cache-Control`: `no-store` (`no-cache` on classpath `/vendor/*` and `/app.css`, `/canoe.js`)
- **Pre-Route Guards (`SecurityGuards`)**:
  1. **DNS Rebinding Guard**: `Host` header MUST equal `127.0.0.1:<port>` or `localhost:<port>`. Any other value immediately returns `421 Misdirected Request`.
  2. **CSRF & Loopback Guard**: Every `POST`, `PUT`, `PATCH`, or `DELETE` request MUST originate from loopback (`127.0.0.1`, `::1`, `0:0:0:0:0:0:0:1`) AND carry either `Origin` equal to `http://127.0.0.1:<port>` / `http://localhost:<port>` OR header `X-Canoe: 1` (when `Origin` is absent, e.g., local CLI calls). Violations immediately return `403 Forbidden`.

---

## 2. HTTP Route Table

### 2.1 Shell, Top Tabs & Health

| Method & Path | Query / Form Params | Response | Behavior |
|---|---|---|---|
| `GET /` | `chatId?` | `200 text/html` | Full HTML shell opening Tab 1 (**Chat**) for active Profile. |
| `GET /chat` | `chatId?` | `200 text/html` | Alias for `GET /`; if `HX-Request: true`, returns `#main-view` Chat fragment only. |
| `GET /dashboard` | `limit?` (`25` or `100`) | `200 text/html` | Full HTML shell on Tab 2 (**Dashboard**); if `HX-Request: true`, returns `#main-view` Dashboard fragment. |
| `GET /models` | `editConnId?` | `200 text/html` | Full HTML shell on Tab 3 (**Models & Providers**); if `HX-Request: true`, returns `#main-view` Models fragment. |
| `GET /healthz` | none | `200 application/json` | `{status:"ok", pid, port, uptime_s, active_profile_id, sse_clients, active_streams, lmstudio_status}` (used by `canoe status|stop`). |
| `SSE /events` | none | `200 text/event-stream` | Registers `SseClient` with `keepAlive()` in `EventHub`; emits `: hb` every 15 s. |

### 2.2 Profiles

| Method & Path | Form Params | Response | SSE Broadcasts |
|---|---|---|---|
| `GET /profiles/drawer` | `profileId?` | `200 text/html` | Opens Profile create/edit panel in `#modal-slot`. |
| `POST /profiles` | `name`, `description`, `globalRules`, `defaultModelRef` | `200 text/html` (`#main-view` + `HX-Trigger` shell header update) | `top-profile`, `top-status`, `notice` |
| `POST /profiles/{id}/activate` | `currentTab` | `200 text/html` (`#main-view` for newly active Profile) | `top-profile`, `top-status` |
| `POST /profiles/{id}/update` | `name`, `description`, `globalRules`, `defaultModelRef`, `defaultThinking`, `ifRevision` | `200 text/html` (`#notice`; `409` notice on stale `ifRevision`) | `top-profile`, `notice` |
| `POST /profiles/{id}/delete` | none | `200 text/html` (`#main-view`; refuses if last profile) | `top-profile`, `notice` |

### 2.3 Projects & Meta-Prompts (Project Settings)

| Method & Path | Form Params | Response | SSE Broadcasts |
|---|---|---|---|
| `POST /projects` | `name`, `description` | `200 text/html` (Project Settings view in `#chat-stage`) | `sidebar-chats`, `notice` |
| `GET /projects/{projectId}/settings` | none | `200 text/html` (Project Settings + Meta-Prompts stack + Live Effective Prompt Preview in `#chat-stage`) | none |
| `POST /projects/{projectId}/update` | `name`, `description`, `modelRef`, `temperature`, `topP`, `maxOutputTokens`, `ifRevision` | `200 text/html` (updated Project Settings fragment) | `sidebar-chats`, `notice` |
| `POST /projects/{projectId}/archive` | `archived` (`0` or `1`) | `200 text/html` (`#sidebar-chats`) | `sidebar-chats`, `notice` |
| `POST /projects/{projectId}/delete` | `chatAction` (`detach` to Quick Chats or `delete`) | `200 text/html` (`#main-view`) | `sidebar-chats`, `notice` |
| `POST /projects/{projectId}/meta-prompts` | `title`, `category`, `content` | `200 text/html` (updated `#project-metaprompts` + `#effective-prompt-preview`) | `notice` |
| `POST /projects/{projectId}/meta-prompts/{mpId}/update` | `title`, `category`, `content`, `ifRevision` | `200 text/html` (updated stack + preview; `409` notice if revision stale) | `notice` |
| `POST /projects/{projectId}/meta-prompts/{mpId}/toggle` | `enabled` (`0` or `1`) | `200 text/html` (updated stack + preview) | none |
| `POST /projects/{projectId}/meta-prompts/{mpId}/move` | `direction` (`up` or `down`) | `200 text/html` (reordered stack + preview) | none |
| `POST /projects/{projectId}/meta-prompts/{mpId}/delete` | none | `200 text/html` (updated stack + preview) | `notice` |

### 2.4 Chats (Standalone Quick Chats & Project Chats)

| Method & Path | Query / Form Params | Response | SSE Broadcasts |
|---|---|---|---|
| `POST /chats` | `projectId?` (empty/omitted = Quick Chat) | `200 text/html` (new empty Chat stage in `#chat-stage` + `HX-Push-Url: /chat?chatId={id}`) | `sidebar-chats` |
| `GET /chats/search` | `q` | `200 text/html` (filtered `#sidebar-chats` via SQLite `FTS5`) | none |
| `GET /chats/archived` | none | Restore controls for the current profile | none |
| `POST /chats/{chatId}/archive` | `archived` (1 archive, 0 restore) | Updated workspace. Active turns return 409. Archived chats are hidden from search and must be restored before sending. | sidebar-chats |
| `GET /chats/{chatId}/messages/{messageId}` | none | Current message fragment for the owning profile. Returns 204 while waiting for the first token. Used to recover missed stream events. | none |
| `GET /chats/{chatId}` | none | `200 text/html` (`#chat-stage` transcript + composer + Effective Prompt Inspector) | none |
| `POST /chats/{chatId}/messages` | `content`, `modelRef?`, `thinkingEffort?` | `200 text/html` (appended user message + streaming assistant placeholder `<article id="msg-{aid}">`) | `msg-{aid}-body`, `msg-{aid}-meta`, `top-status`, `sidebar-chats`, `dash-*` |
| `POST /chats/{chatId}/stop` | none | `200 text/html` (`#notice` `"Generation stopped"`) | `msg-{aid}-body`, `msg-{aid}-meta`, `top-status`, `dash-*` |
| `POST /chats/{chatId}/rename` | `title` | `200 text/html` (`#chat-header`) | `sidebar-chats` |
| `POST /chats/{chatId}/pin` | `pinned` (`0` or `1`) | `200 text/html` (`#sidebar-chats`) | `sidebar-chats` |
| `POST /chats/{chatId}/move` | `projectId?` (blank moves to Quick Chats) | `200 text/html` (`#chat-stage` with updated Effective Prompt Inspector) | `sidebar-chats`, `notice` |
| `POST /chats/{chatId}/branch` | `messageId` | `200 text/html` (`#chat-stage` for newly branched chat) | `sidebar-chats`, `notice` |
| `GET /chats/{chatId}/export` | `format` (`md` or `json`) | `200 text/markdown` or `application/json` (`Content-Disposition: attachment`) | none |
| `POST /chats/{chatId}/delete` | none | `200 text/html` (`#main-view`) | `sidebar-chats`, `notice` |

### 2.5 LM Studio Local Launcher & Server Controls (Tab 3)

| Method & Path | Form Params | Response | SSE Broadcasts |
|---|---|---|---|
| `POST /lmstudio/refresh` | none | `200 text/html` (`#lmstudio-panel` refreshed via `lms server status`, `lms ls`, `lms ps`, `/api/v0/models`) | `lms-panel`, `top-status`, `dash-engines` |
| `POST /lmstudio/server` | `action` (`start` or `stop`), `port?` | `200 text/html` (`#lmstudio-panel` + `#notice`) | `lms-panel`, `top-status`, `dash-engines`, `notice` |
| `POST /lmstudio/load-plan` | `modelKey`, `contextLength`, `gpuOffload`, `parallel`, `ttlSeconds`, `speculativeDraftMtp`, `replaceLoaded`, `identifier?` | `200 text/html` (`#lmstudio-review-slot` displaying `--estimate-only` review card + 90 s `reviewId`) | none |
| `POST /lmstudio/load` | `reviewId?`, `directConfirm?`, plus launch params | `200 text/html` (`#notice` + async load progress; `409` if load already running or review expired) | `lms-panel`, `top-status`, `dash-engines`, `notice` |
| `POST /lmstudio/unload` | `identifier` (or `__all__`) | `200 text/html` (`#lmstudio-panel`) | `lms-panel`, `top-status`, `dash-engines`, `notice` |

### 2.6 Cloud & Custom Provider Connections (Tab 3)

| Method & Path | Form Params | Response | SSE Broadcasts |
|---|---|---|---|
| `GET /providers/editor` | `id?`, `preset?` | `200 text/html` (`#provider-editor-slot` pre-filled from catalog preset or existing connection with `apiKey = ""` and `apiKeySet` badge) | none |
| `POST /providers/discover` | `id?`, `kind`, `providerKey?`, `baseUrl`, `protocol`, `apiKey?` | `200 text/html` (`#provider-discovered-models` checkbox list or sanitized error banner) | none |
| `POST /providers/save` | `id?`, `kind`, `providerKey?`, `name`, `baseUrl`, `protocol`, `reasoningFormat`, `apiKey?`, `clearKey?`, `selectedModelsJson`, `manualModelId?`, `manualModelName?`, `ifRevision?` | `200 text/html` (`#providers-panel`) | `top-status`, `dash-engines`, `notice` |
| `POST /providers/{id}/test` | none | `200 text/html` (updated connection card health badge) | `dash-engines`, `notice` |
| `POST /providers/{id}/delete` | none | `200 text/html` (`#providers-panel`; refuses deleting seeded `conn_lmstudio`, allowing disable/edit instead) | `top-status`, `dash-engines`, `notice` |

---

## 3. Server-Sent Events (SSE) Framing Contract (`/events`)

Clients must keep the same session cookie across HTTP requests and the event stream. A new session starts with the last selected profile. Tabs in a session share a selection. Switching profiles changes event routing on existing connections. Chat fragments, sidebars and dashboard data go to the matching profile. Notices, the profile switcher and launcher panel updates go to the initiating session. Provider configuration and hardware remain host-wide. Profiles are workspaces within a local application and do not provide user authentication.

| Event Name | Swap Target | Cadence | Payload Contract |
|---|---|---|---|
| `: hb` (comment) | none (keep-alive) | Every 15 s | Comment frame maintaining socket liveness. |
| `top-status` | `#top-status` | On phase/model/speed change | Status dot + model label + phase/speed pill HTML. |
| `top-profile` | `#top-profile` | On profile create/rename/switch | Profile selector dropdown HTML. |
| `notice` | `#notice` | On async job completion or warning | Dismissible Bulma `.notification` banner HTML. |
| `sidebar-chats` | `#sidebar-chats` | On chat/project create/rename/pin/move | Sidebar Quick Chats + Projects accordion HTML. |
| `msg-{id}-body` | `#msg-{id}-body` | Coalesced `<= 20 fps` (50 ms) during stream + immediate final | Rendered `<details>` reasoning + Markdown HTML. Literal newlines inside `<pre><code>` MUST be encoded as `&#10;` before single-line `\r?\n -> ' '` normalization. |
| `msg-{id}-meta` | `#msg-{id}-meta` | On stream start, 500 ms live stats, and stream end | Token counts, provenance badge, TTFT, live/final `tok/s`, duration, and action buttons (`Stop` while streaming; `Copy`, `Branch` when done). |
| `lms-panel` | `#lmstudio-panel` | On LM Studio server/model state change | Loaded models and server status HTML. |
| `dash-engines` | `#dash-engines` | Every 5 s while active or on state change | Engine and provider health cards HTML. |
| `dash-metrics` | `#dash-metrics` | Every 3 s during active generation, 10 s idle | Four primary metric cards + inline `<svg>` sparklines HTML. |
| `dash-requests` | `#dash-requests` | On request start/finish | Per-provider totals + recent requests table HTML. |

## Summary (STE)

This contract defines every HTTP route, security header and server-sent event in Canoe. The server accepts traffic only on `127.0.0.1` and blocks foreign `Host` and `Origin` headers with `421` and `403`. Partial HTML responses switch the three top tabs and stream chat answers at up to twenty frames per second. Newlines inside code blocks use `&#10;` so single-line events keep exact code layout.

**Remaining 20% (not STE100):** HTTP methods, status codes, paths, header names and event IDs; the words "loopback", "rebinding", "coalesced" and "sparklines"; the tables.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
