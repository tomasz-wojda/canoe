/*
 * File: src/main/groovy/canoe/db/SchemaMigrator.groovy
 * Purpose: Initializes and validates SQLite schema version 2 (all 9 relational tables,
 *          indexes, and FTS5 virtual search index) and seeds the Default Profile and
 *          LM Studio (Local) provider connection on first boot.
 */
package canoe.db

import groovy.sql.GroovyRowResult
import groovy.sql.Sql
import java.time.Instant

class SchemaMigrator {
    static final int CURRENT_SCHEMA_VERSION = 2

    /**
     * Creates missing schema v2 tables/indexes, verifies schema compatibility, and seeds initial defaults.
     * Inputs: db (SqliteDatabase instance).
     * Output: void; throws IllegalStateException if database carries an unknown newer schema_version.
     */
    static void migrateAndSeed(SqliteDatabase db) {
        // SqliteDatabase.withTransaction runs DDL and seed inserts atomically under one transaction
        db.withTransaction { Sql sql ->
            createTablesAndIndexes(sql)
            verifyOrInitSchemaVersion(sql)
            seedDefaultsIfEmpty(sql)
        }
    }

    /**
     * Executes idempotent CREATE TABLE, CREATE INDEX, and FTS5 virtual table DDL statements.
     * Inputs: sql (groovy.sql.Sql active transaction connection).
     * Output: void.
     */
    private static void createTablesAndIndexes(Sql sql) {
        sql.execute('''
            CREATE TABLE IF NOT EXISTS schema_meta (
                singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
                schema_version INTEGER NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
        ''')

        sql.execute('''
            CREATE TABLE IF NOT EXISTS profiles (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL UNIQUE,
                description TEXT NOT NULL DEFAULT '',
                global_rules TEXT NOT NULL DEFAULT '',
                default_connection_id TEXT NULL,
                default_model_id TEXT NULL,
                default_thinking TEXT NOT NULL DEFAULT 'auto',
                is_active INTEGER NOT NULL DEFAULT 0,
                revision INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
        ''')

        sql.execute('''
            CREATE TABLE IF NOT EXISTS projects (
                id TEXT PRIMARY KEY,
                profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
                name TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                connection_id TEXT NULL,
                model_id TEXT NULL,
                temperature REAL NULL,
                top_p REAL NULL,
                max_output_tokens INTEGER NULL,
                archived INTEGER NOT NULL DEFAULT 0,
                revision INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                UNIQUE(profile_id, name)
            )
        ''')
        sql.execute('CREATE INDEX IF NOT EXISTS idx_projects_profile ON projects(profile_id, archived, updated_at DESC)')

        sql.execute('''
            CREATE TABLE IF NOT EXISTS meta_prompts (
                id TEXT PRIMARY KEY,
                project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                title TEXT NOT NULL,
                category TEXT NOT NULL DEFAULT 'custom',
                content TEXT NOT NULL,
                position INTEGER NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                revision INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
        ''')
        sql.execute('CREATE INDEX IF NOT EXISTS idx_meta_prompts_project_pos ON meta_prompts(project_id, position ASC)')

        sql.execute('''
            CREATE TABLE IF NOT EXISTS provider_connections (
                id TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                provider_key TEXT NULL,
                name TEXT NOT NULL UNIQUE,
                base_url TEXT NOT NULL,
                protocol TEXT NOT NULL,
                reasoning_format TEXT NOT NULL DEFAULT 'auto',
                credential_ref TEXT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                last_check_status TEXT NOT NULL DEFAULT 'unknown',
                last_check_message TEXT NOT NULL DEFAULT '',
                last_checked_at TEXT NULL,
                revision INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
        ''')

        sql.execute('''
            CREATE TABLE IF NOT EXISTS provider_models (
                connection_id TEXT NOT NULL REFERENCES provider_connections(id) ON DELETE CASCADE,
                model_id TEXT NOT NULL,
                display_name TEXT NOT NULL,
                context_max INTEGER NULL,
                max_output INTEGER NULL,
                supports_vision INTEGER NULL,
                supports_reasoning INTEGER NULL,
                source TEXT NOT NULL DEFAULT 'discovered',
                enabled INTEGER NOT NULL DEFAULT 1,
                PRIMARY KEY (connection_id, model_id)
            )
        ''')

        sql.execute('''
            CREATE TABLE IF NOT EXISTS chats (
                id TEXT PRIMARY KEY,
                profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
                project_id TEXT NULL REFERENCES projects(id) ON DELETE SET NULL,
                title TEXT NOT NULL,
                title_custom INTEGER NOT NULL DEFAULT 0,
                system_override TEXT NOT NULL DEFAULT '',
                connection_id TEXT NULL,
                model_id TEXT NULL,
                thinking_effort TEXT NOT NULL DEFAULT 'auto',
                pinned INTEGER NOT NULL DEFAULT 0,
                archived INTEGER NOT NULL DEFAULT 0,
                branched_from_chat_id TEXT NULL,
                branched_from_msg_id TEXT NULL,
                total_tokens_in INTEGER NOT NULL DEFAULT 0,
                total_tokens_out INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
        ''')
        sql.execute('CREATE INDEX IF NOT EXISTS idx_chats_profile_proj ON chats(profile_id, project_id, archived, pinned DESC, updated_at DESC)')

        sql.execute('''
            CREATE TABLE IF NOT EXISTS chat_messages (
                id TEXT PRIMARY KEY,
                chat_id TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
                seq INTEGER NOT NULL,
                role TEXT NOT NULL,
                state TEXT NOT NULL,
                content TEXT NOT NULL DEFAULT '',
                reasoning TEXT NOT NULL DEFAULT '',
                reasoning_ms INTEGER NULL,
                connection_id TEXT NULL,
                provider_name TEXT NULL,
                model_id TEXT NULL,
                tokens_in INTEGER NULL,
                tokens_out INTEGER NULL,
                cached_tokens INTEGER NULL,
                usage_source TEXT NOT NULL DEFAULT 'unavailable',
                ttft_ms INTEGER NULL,
                duration_ms INTEGER NULL,
                decode_tps REAL NULL,
                prefill_tps REAL NULL,
                finish_reason TEXT NULL,
                error_code TEXT NULL,
                error_message TEXT NULL,
                effective_prompt_digest TEXT NULL,
                created_at TEXT NOT NULL,
                UNIQUE(chat_id, seq)
            )
        ''')

        sql.execute('''
            CREATE VIRTUAL TABLE IF NOT EXISTS chat_search_fts USING fts5(
                chat_id UNINDEXED,
                message_id UNINDEXED,
                profile_id UNINDEXED,
                title,
                content
            )
        ''')

        sql.execute('''
            CREATE TABLE IF NOT EXISTS request_telemetry (
                id TEXT PRIMARY KEY,
                started_at TEXT NOT NULL,
                finished_at TEXT NULL,
                profile_id TEXT NULL,
                project_id TEXT NULL,
                chat_id TEXT NULL,
                connection_id TEXT NOT NULL,
                provider_name TEXT NOT NULL,
                protocol TEXT NOT NULL,
                model_id TEXT NOT NULL,
                state TEXT NOT NULL,
                tokens_in INTEGER NULL,
                tokens_out INTEGER NULL,
                cached_tokens INTEGER NULL,
                usage_source TEXT NOT NULL,
                ttft_ms INTEGER NULL,
                duration_ms INTEGER NULL,
                decode_tps REAL NULL,
                prefill_tps REAL NULL,
                finish_reason TEXT NULL
            )
        ''')
        sql.execute('CREATE INDEX IF NOT EXISTS idx_telemetry_started ON request_telemetry(started_at DESC)')
        sql.execute('CREATE INDEX IF NOT EXISTS idx_telemetry_conn ON request_telemetry(connection_id, started_at DESC)')

        // Singleton table persisting the user's preferred local LM Studio launcher options
        sql.execute('''
            CREATE TABLE IF NOT EXISTS lmstudio_launch_config (
                singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
                model_key TEXT NOT NULL DEFAULT '',
                context_length INTEGER NOT NULL DEFAULT 32768,
                gpu_offload TEXT NOT NULL DEFAULT 'auto',
                parallel INTEGER NOT NULL DEFAULT 1,
                ttl_seconds INTEGER NOT NULL DEFAULT 0,
                speculative_draft_mtp INTEGER NOT NULL DEFAULT 0,
                replace_loaded INTEGER NOT NULL DEFAULT 1,
                identifier TEXT NOT NULL DEFAULT '',
                server_port INTEGER NOT NULL DEFAULT 1234,
                updated_at TEXT NOT NULL
            )
        ''')
    }

    /**
     * Checks schema_meta.schema_version, initializing row 1 on empty DB and failing fast on newer unknown schemas.
     * Inputs: sql (groovy.sql.Sql active connection).
     * Output: void.
     */
    private static void verifyOrInitSchemaVersion(Sql sql) {
        // Instant.now().toString() returns ISO-8601 UTC timestamp string
        String now = Instant.now().toString()
        GroovyRowResult row = sql.firstRow('SELECT schema_version FROM schema_meta WHERE singleton = 1')
        if (row == null) {
            sql.executeInsert(
                'INSERT INTO schema_meta (singleton, schema_version, created_at, updated_at) VALUES (1, ?, ?, ?)',
                [CURRENT_SCHEMA_VERSION, now, now]
            )
            return
        }
        int foundVersion = row.schema_version as int
        if (foundVersion == 1) {
            // Legacy vault entries used the provider ID. Never copy their contents into SQLite.
            sql.execute('ALTER TABLE provider_connections ADD COLUMN credential_ref TEXT')
            sql.executeUpdate('UPDATE provider_connections SET credential_ref = id')
            sql.executeUpdate('UPDATE schema_meta SET schema_version = 2, updated_at = ? WHERE singleton = 1', [now])
            return
        }
        if (foundVersion != CURRENT_SCHEMA_VERSION) {
            throw new IllegalStateException(
                "Unsupported Canoe database schema_version ${foundVersion} (expected ${CURRENT_SCHEMA_VERSION}). Upgrade Canoe before opening this database."
            )
        }
    }

    /**
     * Seeds 'prof_default' (Default Profile) and 'conn_lmstudio' (LM Studio Local) when tables are empty.
     * Inputs: sql (groovy.sql.Sql active connection).
     * Output: void.
     */
    private static void seedDefaultsIfEmpty(Sql sql) {
        String now = Instant.now().toString()
        GroovyRowResult connCount = sql.firstRow('SELECT COUNT(*) AS cnt FROM provider_connections')
        if (((connCount?.cnt ?: 0) as int) == 0) {
            sql.executeInsert('''
                INSERT INTO provider_connections (
                    id, kind, provider_key, name, base_url, protocol, reasoning_format,
                    enabled, last_check_status, last_check_message, revision, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, 'unknown', '', 1, ?, ?)
            ''', [
                'conn_lmstudio', 'local_lmstudio', 'lmstudio', 'LM Studio (Local)',
                'http://127.0.0.1:1234/v1', 'openai-chat', 'auto', now, now
            ])
        }

        GroovyRowResult profCount = sql.firstRow('SELECT COUNT(*) AS cnt FROM profiles')
        if (((profCount?.cnt ?: 0) as int) == 0) {
            sql.executeInsert('''
                INSERT INTO profiles (
                    id, name, description, global_rules, default_connection_id, default_model_id,
                    default_thinking, is_active, revision, created_at, updated_at
                ) VALUES (?, ?, ?, '', 'conn_lmstudio', NULL, 'auto', 1, 1, ?, ?)
            ''', ['prof_default', 'Default', 'Default local workspace profile', now, now])
        }
    }
}
