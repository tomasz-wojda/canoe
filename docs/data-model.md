# Data Model: Canoe Local Storage, Relational Schema & State Machines

**Status**: Approved (`MODE: PLAN`) | **Date**: 2026-12-14 | **Spec**: [specification.md](specification.md)

---

## 1. On-Disk Storage Layout

All runtime state resides inside `<workspace>/.canoe/` (or `CANOE_DATA_DIR` override), keeping user files local and self-contained:

| Path | Format | Permissions | Owner Class | Purpose |
|---|---|---|---|---|
| `.canoe/canoe.sqlite` (+ `-wal`, `-shm`) | SQLite 3 (`WAL`, `foreign_keys=ON`, `busy_timeout=3000`) | Owner read/write | `canoe.db.SqliteDatabase` | Relational store for profiles, projects, meta-prompts, provider metadata, chats, messages, FTS5 search, telemetry, and audit logs. Contains **zero** API keys. |
| `.canoe/secrets/providers.secrets.json` | UTF-8 JSON object (`credential_ref -> api_key`) | POSIX `0600` / Windows current-user Protected ACL | `canoe.secrets.SecretVault` | Host-only secret vault written via `AtomicFiles.writeAtomic`. Never exported or queried by views. |
| `.canoe/server.json` | UTF-8 JSON (`pid`, `host`, `port`, `started_at`) | POSIX `0600` / Windows ACL | `canoe.server.CanoeMain` | Singleton instance discovery and status probe file; removed on clean shutdown if `pid` matches. |
| `.canoe/logs/canoe-actions.jsonl` | Append-only UTF-8 JSON Lines (redacted) | Owner read/write | `canoe.db.AuditRepository` | Redacted operational audit trail for model launches, provider edits, and errors. |

### Universal Identifier Rule
All entity primary keys (`id`) use URL-safe lowercase identifiers matching `^[a-z0-9][a-z0-9_-]{1,63}$` (e.g., `prof_default`, `proj_a1b2c3d4`, `mp_9f8e7d6c`, `chat_3c4d5e6f`, `msg_7a8b9c0d`, `conn_lmstudio`), excluding Windows reserved device names (`con`, `prn`, `aux`, `nul`, `com1..9`, `lpt1..9`).

---

## 2. Entity-Relationship Model

```mermaid
erDiagram
  PROFILES ||--o{ PROJECTS : "owns (CASCADE)"
  PROFILES ||--o{ CHATS : "owns (CASCADE)"
  PROJECTS ||--o{ META_PROMPTS : "stacks (CASCADE)"
  PROJECTS |o--o{ CHATS : "scopes optional (SET NULL / CASCADE)"
  CHATS ||--o{ CHAT_MESSAGES : "contains (CASCADE)"
  PROVIDER_CONNECTIONS ||--o{ PROVIDER_MODELS : "lists (CASCADE)"
  PROFILES }o--o| PROVIDER_MODELS : "defaults to"
  PROJECTS }o--o| PROVIDER_MODELS : "overrides with"
  CHATS }o--o| PROVIDER_MODELS : "selects"
  CHATS ||--o{ REQUEST_TELEMETRY : "records"
```

---

## 3. SQLite Relational Tables (`schema_version = 2`)

### 3.1 `schema_meta`
Startup migrates v1 in one SQLite transaction. Existing provider IDs remain valid references to legacy vault entries. Back up the data directory before upgrading. Older builds cannot open v2 databases.

Guards database forward compatibility (`FR-030`). If `schema_version > 2`, Canoe refuses startup with an explicit upgrade message without modifying the file.

| Column | SQLite Type | Constraints | Description |
|---|---|---|---|
| `singleton` | `INTEGER` | `PRIMARY KEY CHECK (singleton = 1)` | Single-row lock key (`1`). |
| `schema_version` | `INTEGER` | `NOT NULL` | Current schema version (`2`). |
| `created_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |
| `updated_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |

### 3.2 `profiles`
Top-level user workspace boundary (`FR-001`, `FR-002`). Seeded on first boot with `id = 'prof_default'`, `name = 'Default'`.

| Column | SQLite Type | Constraints | Description |
|---|---|---|---|
| `id` | `TEXT` | `PRIMARY KEY` | Profile identifier (`prof_*`). |
| `name` | `TEXT` | `NOT NULL UNIQUE` | Display name (`1..80` chars, trimmed). |
| `description` | `TEXT` | `NOT NULL DEFAULT ''` | Short profile note (`0..240` chars). |
| `global_rules` | `TEXT` | `NOT NULL DEFAULT ''` | Optional profile-wide base instructions (`<= 65536` UTF-8 bytes). |
| `default_connection_id` | `TEXT` | `NULL` | Default `provider_connections.id` for new chats in this profile. |
| `default_model_id` | `TEXT` | `NULL` | Default model identifier within `default_connection_id`. |
| `default_thinking` | `TEXT` | `NOT NULL DEFAULT 'auto'` | Default reasoning effort (`off`, `auto`, `low`, `medium`, `high`). |
| `is_active` | `INTEGER` | `NOT NULL DEFAULT 0` | `1` for the last selection used to initialize a new browser session (`0` otherwise). |
| `revision` | `INTEGER` | `NOT NULL DEFAULT 1` | Incremented on every update for `409` optimistic concurrency. |
| `created_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |
| `updated_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |

### 3.3 `projects`
Project workspace inside a Profile (`FR-003`).

| Column | SQLite Type | Constraints | Description |
|---|---|---|---|
| `id` | `TEXT` | `PRIMARY KEY` | Project identifier (`proj_*`). |
| `profile_id` | `TEXT` | `NOT NULL REFERENCES profiles(id) ON DELETE CASCADE` | Owning profile. |
| `name` | `TEXT` | `NOT NULL` | Project name (`1..100` chars), `UNIQUE(profile_id, name)`. |
| `description` | `TEXT` | `NOT NULL DEFAULT ''` | Project summary (`0..500` chars). |
| `connection_id` | `TEXT` | `NULL` | Optional project-level provider override (`NULL` inherits profile). |
| `model_id` | `TEXT` | `NULL` | Optional project-level model override. |
| `temperature` | `REAL` | `NULL` | Optional sampling temperature (`0.0..2.0`, `NULL` uses provider default). |
| `top_p` | `REAL` | `NULL` | Optional nucleus sampling (`0.0..1.0`). |
| `max_output_tokens` | `INTEGER` | `NULL` | Optional max completion tokens (`64..131072`). |
| `archived` | `INTEGER` | `NOT NULL DEFAULT 0` | `1` when archived from active project accordion. |
| `revision` | `INTEGER` | `NOT NULL DEFAULT 1` | Optimistic concurrency counter. |
| `created_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |
| `updated_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |

Index: `idx_projects_profile (profile_id, archived, updated_at DESC)`.

### 3.4 `meta_prompts`
Ordered stack of composable instruction blocks inside a Project's Settings (`FR-004`, `FR-005`).

| Column | SQLite Type | Constraints | Description |
|---|---|---|---|
| `id` | `TEXT` | `PRIMARY KEY` | Meta-prompt identifier (`mp_*`). |
| `project_id` | `TEXT` | `NOT NULL REFERENCES projects(id) ON DELETE CASCADE` | Owning project. |
| `title` | `TEXT` | `NOT NULL` | Block title (`1..120` chars, e.g., `Groovy Coding Standards`). |
| `category` | `TEXT` | `NOT NULL DEFAULT 'custom'` | Enum: `persona`, `constraints`, `context`, `output_format`, `custom`. |
| `content` | `TEXT` | `NOT NULL` | Prompt body (`1..65536` UTF-8 bytes, normalized LF newlines). |
| `position` | `INTEGER` | `NOT NULL` | 1-based sort order within `project_id`. |
| `enabled` | `INTEGER` | `NOT NULL DEFAULT 1` | `1` = active in prompt assembly, `0` = muted without deleting. |
| `revision` | `INTEGER` | `NOT NULL DEFAULT 1` | Optimistic concurrency version; mismatched `if_revision` returns HTTP `409`. |
| `created_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |
| `updated_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |

Index: `idx_meta_prompts_project_pos (project_id, position ASC)`.

### 3.5 `provider_connections`
Non-secret configuration of local and remote LLM API endpoints (`FR-019`, `FR-023`, `FR-024`). Seeded on first boot with `id = 'conn_lmstudio'`, `kind = 'local_lmstudio'`, `provider_key = 'lmstudio'`, `name = 'LM Studio (Local)'`, `base_url = 'http://127.0.0.1:1234/v1'`, `protocol = 'openai-chat'`.

| Column | SQLite Type | Constraints | Description |
|---|---|---|---|
| `id` | `TEXT` | `PRIMARY KEY` | Connection identifier (`conn_*`). |
| `kind` | `TEXT` | `NOT NULL` | Enum: `local_lmstudio`, `catalog_provider`, `custom`. |
| `provider_key` | `TEXT` | `NULL` | Catalog preset ID (`lmstudio`, `google`, `openai`, `anthropic`, `moonshotai`, `deepseek`, `openrouter`, or `NULL` for custom). |
| `name` | `TEXT` | `NOT NULL UNIQUE` | Display name (`1..100` chars). |
| `base_url` | `TEXT` | `NOT NULL` | Normalized HTTP/HTTPS base URL without trailing slash or endpoint suffix. |
| `protocol` | `TEXT` | `NOT NULL` | Enum: `openai-chat`, `openai-responses`, `anthropic`. |
| `credential_ref` | `TEXT` | `NULL` | Opaque reference to a private vault entry. No API key is stored here. |
| `reasoning_format` | `TEXT` | `NOT NULL DEFAULT 'auto'` | Enum: `auto`, `default`, `deepseek`, `effort`, `openrouter`. |
| `enabled` | `INTEGER` | `NOT NULL DEFAULT 1` | `1` = selectable in chat model picker. |
| `last_check_status` | `TEXT` | `NOT NULL DEFAULT 'unknown'` | Enum: `ok`, `offline`, `auth_error`, `error`, `unknown`. |
| `last_check_message` | `TEXT` | `NOT NULL DEFAULT ''` | Redacted plain-text status summary. |
| `last_checked_at` | `TEXT` | `NULL` | ISO-8601 UTC timestamp of last probe. |
| `revision` | `INTEGER` | `NOT NULL DEFAULT 1` | Optimistic concurrency version. |
| `created_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |
| `updated_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |

### 3.6 `provider_models`
Models enabled on a `ProviderConnection` (`FR-025`).

| Column | SQLite Type | Constraints | Description |
|---|---|---|---|
| `connection_id` | `TEXT` | `NOT NULL REFERENCES provider_connections(id) ON DELETE CASCADE` | Owning connection. |
| `model_id` | `TEXT` | `NOT NULL` | Exact wire model identifier (e.g., `kimi-k3.1-pro`, `deepseek-reasoner`, `gemini-2.5-pro`). |
| `display_name` | `TEXT` | `NOT NULL` | Human label shown in Chat picker. |
| `context_max` | `INTEGER` | `NULL` | Reported or configured max context window tokens (`NULL` = unknown). |
| `max_output` | `INTEGER` | `NULL` | Reported or configured max output tokens (`NULL` = unknown). |
| `supports_vision` | `INTEGER` | `NULL` | `1` true, `0` false, `NULL` unknown. |
| `supports_reasoning` | `INTEGER` | `NULL` | `1` true, `0` false, `NULL` unknown. |
| `source` | `TEXT` | `NOT NULL DEFAULT 'discovered'` | Enum: `discovered`, `manual`, `suggested`. |
| `enabled` | `INTEGER` | `NOT NULL DEFAULT 1` | `1` = shown in Chat model picker. |

Primary key: `PRIMARY KEY (connection_id, model_id)`.

### 3.7 `chats`
Conversation threads belonging to a Profile, either inside a Project (`project_id IS NOT NULL`) or standalone (`project_id IS NULL`) (`FR-008`, `FR-009`, `FR-014`).

| Column | SQLite Type | Constraints | Description |
|---|---|---|---|
| `id` | `TEXT` | `PRIMARY KEY` | Chat identifier (`chat_*`). |
| `profile_id` | `TEXT` | `NOT NULL REFERENCES profiles(id) ON DELETE CASCADE` | Owning profile. |
| `project_id` | `TEXT` | `NULL REFERENCES projects(id) ON DELETE SET NULL` | `NULL` for standalone Quick Chats; project ID for Project Chats. |
| `title` | `TEXT` | `NOT NULL` | Chat title (`1..200` chars; auto-derived from first user turn until manually renamed). |
| `title_custom` | `INTEGER` | `NOT NULL DEFAULT 0` | `1` once manually renamed by user. |
| `system_override` | `TEXT` | `NOT NULL DEFAULT ''` | Optional chat-specific prompt note appended after project meta-prompts. |
| `connection_id` | `TEXT` | `NULL` | Per-chat provider selection (`NULL` inherits Project -> Profile -> explicit selection required). |
| `model_id` | `TEXT` | `NULL` | Per-chat model selection. |
| `thinking_effort` | `TEXT` | `NOT NULL DEFAULT 'auto'` | Enum: `off`, `auto`, `low`, `medium`, `high`. |
| `pinned` | `INTEGER` | `NOT NULL DEFAULT 0` | `1` sorts to top of its Quick Chats or Project list. |
| `archived` | `INTEGER` | `NOT NULL DEFAULT 0` | `1` hidden from default sidebar list unless searching or viewing archived. |
| `branched_from_chat_id` | `TEXT` | `NULL` | Parent chat ID when created via `Branch from here`. |
| `branched_from_msg_id` | `TEXT` | `NULL` | Parent message ID when branched. |
| `total_tokens_in` | `INTEGER` | `NOT NULL DEFAULT 0` | Cumulative reported input tokens across completed turns. |
| `total_tokens_out` | `INTEGER` | `NOT NULL DEFAULT 0` | Cumulative reported output tokens across completed turns. |
| `created_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |
| `updated_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |

Indexes: `idx_chats_profile_proj (profile_id, project_id, archived, pinned DESC, updated_at DESC)`.

### 3.8 `chat_messages` & `chat_search_fts`
Individual turns within a Chat (`FR-010`–`FR-014`).

| Column | SQLite Type | Constraints | Description |
|---|---|---|---|
| `id` | `TEXT` | `PRIMARY KEY` | Message identifier (`msg_*`). |
| `chat_id` | `TEXT` | `NOT NULL REFERENCES chats(id) ON DELETE CASCADE` | Owning chat. |
| `seq` | `INTEGER` | `NOT NULL` | Monotonic 1-based turn index (`UNIQUE(chat_id, seq)`). |
| `role` | `TEXT` | `NOT NULL` | Enum: `user`, `assistant`. |
| `state` | `TEXT` | `NOT NULL` | Enum: `done`, `streaming`, `cancelled`, `error`. |
| `content` | `TEXT` | `NOT NULL DEFAULT ''` | Raw Markdown text (escaped & rendered to HTML at view time). |
| `reasoning` | `TEXT` | `NOT NULL DEFAULT ''` | Extracted thinking/reasoning trace (`''` when none). |
| `reasoning_ms` | `INTEGER` | `NULL` | Duration spent in thinking phase before answer text began. |
| `connection_id` | `TEXT` | `NULL` | Provider connection used for this assistant turn. |
| `provider_name` | `TEXT` | `NULL` | Snapshot of provider display name at turn time. |
| `model_id` | `TEXT` | `NULL` | Snapshot of model identifier used for this turn. |
| `tokens_in` | `INTEGER` | `NULL` | Input/prompt tokens (`NULL` when not reported). |
| `tokens_out` | `INTEGER` | `NULL` | Output/completion tokens (`NULL` when not reported). |
| `cached_tokens` | `INTEGER` | `NULL` | Prompt-cache hit tokens (`NULL` when not reported). |
| `usage_source` | `TEXT` | `NOT NULL DEFAULT 'unavailable'` | REA provenance: `reported`, `estimated`, `unavailable`. |
| `ttft_ms` | `INTEGER` | `NULL` | Measured Time-to-First-Token in milliseconds. |
| `duration_ms` | `INTEGER` | `NULL` | Total request wall duration in milliseconds. |
| `decode_tps` | `REAL` | `NULL` | Post-TTFT decode tokens/second (`NULL` when unavailable). |
| `prefill_tps` | `REAL` | `NULL` | Prefill tokens/second (`NULL` unless reported by engine). |
| `finish_reason` | `TEXT` | `NULL` | Enum: `stop`, `length`, `cancelled`, `error`, or provider token. |
| `error_code` | `TEXT` | `NULL` | Classified error code (`auth_error`, `not_found`, `rate_limited`, `unreachable`, `protocol_error`). |
| `error_message` | `TEXT` | `NULL` | Redacted user-facing error message. |
| `effective_prompt_digest` | `TEXT` | `NULL` | 16-hex-char SHA-256 prefix of the assembled system prompt used on this turn. |
| `created_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC timestamp. |

Virtual FTS5 table: `chat_search_fts(chat_id UNINDEXED, message_id UNINDEXED, profile_id UNINDEXED, title, content)` synchronized by repository insert/update/delete operations so chat search resolves in `< 10 ms`.

### 3.9 `request_telemetry`
Durable ledger of LLM calls feeding the Dashboard (`FR-017`, `FR-018`). Retains up to 5,000 recent entries (pruned FIFO on insert beyond 5,000).

| Column | SQLite Type | Constraints | Description |
|---|---|---|---|
| `id` | `TEXT` | `PRIMARY KEY` | Request identifier (`req_*`). |
| `started_at` | `TEXT` | `NOT NULL` | ISO-8601 UTC start timestamp. |
| `finished_at` | `TEXT` | `NULL` | ISO-8601 UTC completion timestamp. |
| `profile_id` | `TEXT` | `NULL` | Profile originating the request. |
| `project_id` | `TEXT` | `NULL` | Project originating the request (`NULL` for Quick Chat or health probe). |
| `chat_id` | `TEXT` | `NULL` | Chat ID (`NULL` for test/verify probe). |
| `connection_id` | `TEXT` | `NOT NULL` | Provider connection ID. |
| `provider_name` | `TEXT` | `NOT NULL` | Provider display name. |
| `protocol` | `TEXT` | `NOT NULL` | Wire protocol used. |
| `model_id` | `TEXT` | `NOT NULL` | Model ID invoked. |
| `state` | `TEXT` | `NOT NULL` | Enum: `reading`, `thinking`, `generating`, `done`, `cancelled`, `error`. |
| `tokens_in` | `INTEGER` | `NULL` | Reported prompt tokens. |
| `tokens_out` | `INTEGER` | `NULL` | Reported completion tokens. |
| `cached_tokens` | `INTEGER` | `NULL` | Reported cached prompt tokens. |
| `usage_source` | `TEXT` | `NOT NULL` | `reported`, `estimated`, or `unavailable`. |
| `ttft_ms` | `INTEGER` | `NULL` | Measured TTFT in ms. |
| `duration_ms` | `INTEGER` | `NULL` | Measured total duration in ms. |
| `decode_tps` | `REAL` | `NULL` | Post-TTFT decode speed (`tok/s`). |
| `prefill_tps` | `REAL` | `NULL` | Reported prefill speed (`tok/s`). |
| `finish_reason` | `TEXT` | `NULL` | Terminal reason or error code. |

Index: `idx_telemetry_started (started_at DESC)` and `idx_telemetry_conn (connection_id, started_at DESC)`.

---

## 4. Formulas & State Machines

### 4.1 Model Resolution Precedence
Canoe checks the explicit turn selection, saved chat selection, project override and profile default in that order. The first configured selection must identify an enabled connection and a selectable model. A missing, disabled or deleted selection blocks the turn. Deletion preserves stale selection IDs to prevent silent inheritance. If no selection exists, the user must choose a model. Validation runs before any message is stored or sent.

### 4.2 Effective System Prompt Assembly
Let:
- $G$ = trimmed `profile.global_rules`
- $M_1 \dots M_k$ = trimmed `content` of rows in `meta_prompts` where `project_id = chat.project_id` AND `enabled = 1`, ordered by `position ASC, id ASC` (empty list when `chat.project_id IS NULL`)
- $C$ = trimmed `chat.system_override`

All non-empty strings among $[G, M_1, \dots, M_k, C]$ are joined by `"\n\n"`. If all are empty, the effective system prompt is `""` and **no** system field/role is transmitted upstream. Estimated token count shown in the Prompt Inspector is $\lceil \text{charCount} / 3.8 \rceil$ with provenance `estimated`.

### 4.3 Post-TTFT Decode Speed & Provenance Formula
Given total wall time $D = \text{duration\_ms}$, first-token arrival $F = \text{ttft\_ms}$, and output token count $T_{\text{out}}$:
- When upstream reports `completion_tokens` / `output_tokens`: `usage_source = 'reported'`.
- When upstream omits token counts at stream end but emitted $N_{\text{chars}} > 0$ answer+reasoning characters: `tokens_out` stays `NULL` in `reported` totals while live/estimated display may compute $T_{\text{est}} = \lceil N_{\text{chars}} / 4.0 \rceil$ explicitly labeled `usage_source = 'estimated'`.
- Decode window $W = (F \neq \text{null} \land D - F \ge 250) ? (D - F) : D$.
- When $T_{\text{out}} > 0$ and $W > 0$: $\text{decode\_tps} = \text{round1}\left(\frac{T_{\text{out}}}{W / 1000.0}\right)$.

### 4.4 Inference & LM Studio Lifecycle State Machine

```mermaid
stateDiagram-v2
  [*] --> Idle
  Idle --> Loading : lms load started
  Loading --> Idle : load succeeded
  Loading --> Error : load failed / timeout
  Idle --> Reading : chat request sent
  Reading --> Thinking : first reasoning delta
  Reading --> Generating : first content delta
  Thinking --> Generating : first content delta
  Reading --> Idle : cancelled / empty
  Thinking --> Idle : cancelled / done
  Generating --> Idle : stream [DONE] / message_stop / cancelled
  Reading --> Error : HTTP / stream error
  Thinking --> Error : stream error
  Generating --> Error : premature EOF / error
  Error --> Idle : next probe or turn
```

## Summary (STE)

This data model defines the local files, nine SQLite tables, indexes and formulas for Canoe. SQLite runs in WAL mode with foreign keys and full-text search, and holds zero API keys. API keys live only in a private secret file on the host. Profiles own projects, ordered meta-prompts and both project chats and quick chats. Formulas specify model inheritance, system-prompt order, post-TTFT decode speed and truth provenance states.

**Remaining 20% (not STE100):** table, column, file and enum names; the words "meta-prompt", "provenance", "optimistic", "monotonic" and "telemetry"; the tables, formulas and diagrams.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
