/*
 * File: src/main/groovy/canoe/db/ProviderRepository.groovy
 * Purpose: Persists non-secret LLM provider endpoint configurations and enabled model lists
 *          in SQLite while coupling secret-presence flags exclusively via SecretVault.hasKey.
 */
package canoe.db

import canoe.domain.ConflictException
import canoe.domain.Ids
import canoe.domain.ProviderCatalog
import canoe.domain.ProviderConnection
import canoe.domain.ValidationException
import canoe.secrets.SecretVault
import groovy.sql.GroovyRowResult
import groovy.sql.Sql
import java.time.Instant

class ProviderRepository {
    private final SqliteDatabase db

    /**
     * Initializes ProviderRepository over the shared SqliteDatabase.
     * Inputs: db (SqliteDatabase instance).
     * Output: ProviderRepository.
     */
    ProviderRepository(SqliteDatabase db) {
        this.db = db
    }

    /**
     * Lists all configured ProviderConnections (with seeded local LM Studio first) and their models.
     * Inputs: vault (SecretVault used only to populate boolean apiKeySet).
     * Output: List<ProviderConnection>.
     */
    List<ProviderConnection> listAll(SecretVault vault) {
        return db.withSql { Sql sql ->
            List<GroovyRowResult> connRows = sql.rows('''
                SELECT * FROM provider_connections
                ORDER BY CASE WHEN kind = 'local_lmstudio' THEN 0 ELSE 1 END ASC, created_at ASC, name ASC
            ''')
            List<GroovyRowResult> modelRows = sql.rows('''
                SELECT * FROM provider_models
                ORDER BY display_name ASC, model_id ASC
            ''')
            Map<String, List<Map<String, Object>>> modelsByConn = [:].withDefault { [] }
            for (GroovyRowResult m : modelRows) {
                modelsByConn[m.connection_id.toString()] << mapModelRow(m)
            }
            return connRows.collect { GroovyRowResult r ->
                String cid = r.id.toString()
                // SecretVault.hasKey(String) returns boolean true if a secret exists without returning the secret
                boolean keyPresent = vault != null ? vault.hasKey(r.credential_ref) : false
                // ProviderConnection.fromRow builds a non-secret domain projection
                return ProviderConnection.fromRow(r, keyPresent, modelsByConn[cid])
            }
        }
    }

    /**
     * Finds a single ProviderConnection and its associated models by primary key.
     * Inputs: id (String connection ID), vault (SecretVault for apiKeySet check).
     * Output: ProviderConnection or null when absent.
     */
    ProviderConnection findById(String id, SecretVault vault) {
        if (!id) {
            return null
        }
        return db.withSql { Sql sql ->
            GroovyRowResult row = sql.firstRow('SELECT * FROM provider_connections WHERE id = ?', [id])
            if (row == null) {
                return null
            }
            List<Map<String, Object>> models = sql.rows(
                'SELECT * FROM provider_models WHERE connection_id = ? ORDER BY display_name ASC, model_id ASC',
                [id]
            ).collect { GroovyRowResult m -> mapModelRow(m) }
            boolean keyPresent = vault != null ? vault.hasKey(row.credential_ref) : false
            return ProviderConnection.fromRow(row, keyPresent, models)
        }
    }

    /**
     * Creates or updates a ProviderConnection and atomically replaces its enabled model list.
     * Inputs: connData (Map connection fields), models (List<Map> selected models),
     *         expectedRevision (Integer optimistic revision when updating), vault (SecretVault).
     * Output: Saved ProviderConnection.
     */
    ProviderConnection saveConnection(
        Map connData,
        List<Map> models,
        Integer expectedRevision,
        SecretVault vault
    ) {
        String existingId = connData.id?.toString()?.trim()
        // Ids.newId('conn') generates a conn_<12hex> identifier for new connections
        String id = existingId ?: Ids.newId('conn')
        if (!Ids.isValidId(id)) {
            throw new ValidationException("Invalid connection ID: ${id}")
        }
        String kind = (connData.kind ?: 'catalog_provider').toString().trim()
        if (!ProviderCatalog.KINDS.contains(kind)) {
            throw new ValidationException("Invalid connection kind: ${kind}")
        }
        String providerKey = connData.providerKey?.toString()?.trim() ?: null
        String name = (connData.name ?: '').toString().trim()
        if (name.isEmpty() || name.length() > 100) {
            throw new ValidationException('Connection display name must be between 1 and 100 characters.')
        }
        // ProviderCatalog.normalizeBaseUrl validates scheme/host and strips trailing slashes
        String baseUrl = ProviderCatalog.normalizeBaseUrl(connData.baseUrl?.toString())
        String protocol = (connData.protocol ?: 'openai-chat').toString().trim()
        if (!ProviderCatalog.PROTOCOLS.contains(protocol)) {
            throw new ValidationException("Unsupported API protocol: ${protocol}")
        }
        String reasoningFormat = (connData.reasoningFormat ?: 'auto').toString().trim()
        if (!ProviderCatalog.REASONING_FORMATS.contains(reasoningFormat)) {
            reasoningFormat = 'auto'
        }
        boolean enabled = connData.enabled == null ? true : (connData.enabled as boolean)
        List<Map> validatedModels = validateModels(models)
        if (kind != 'local_lmstudio' && validatedModels.isEmpty()) {
            throw new ValidationException('Select or add at least one model ID for this connection.')
        }
        String now = Instant.now().toString()

        db.withTransaction { Sql sql ->
            GroovyRowResult existing = sql.firstRow('SELECT * FROM provider_connections WHERE id = ?', [id])
            GroovyRowResult dupName = sql.firstRow(
                'SELECT id FROM provider_connections WHERE LOWER(name) = LOWER(?) AND id <> ?',
                [name, id]
            )
            if (dupName != null) {
                throw new ValidationException("A provider connection named '${name}' already exists.")
            }

            if (existing == null) {
                sql.executeInsert('''
                    INSERT INTO provider_connections (
                        id, kind, provider_key, name, base_url, protocol, reasoning_format,
                        enabled, last_check_status, last_check_message, revision, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'unknown', '', 1, ?, ?)
                ''', [id, kind, providerKey, name, baseUrl, protocol, reasoningFormat, enabled ? 1 : 0, now, now])
            } else {
                if (expectedRevision != null && (existing.revision as int) != expectedRevision) {
                    throw new ConflictException('Connection was updated in another window. Reload before saving.')
                }
                sql.executeUpdate('''
                    UPDATE provider_connections
                    SET kind = ?, provider_key = ?, name = ?, base_url = ?, protocol = ?,
                        reasoning_format = ?, enabled = ?, revision = revision + 1, updated_at = ?
                    WHERE id = ?
                ''', [kind, providerKey, name, baseUrl, protocol, reasoningFormat, enabled ? 1 : 0, now, id])
            }

            // The endpoint, credential reference and inventory commit together.
            sql.executeUpdate('UPDATE provider_connections SET credential_ref = ? WHERE id = ?', [connData.credentialRef, id])
            sql.execute('DELETE FROM provider_models WHERE connection_id = ?', [id])
            for (Map m : validatedModels) {
                sql.executeInsert('''
                    INSERT INTO provider_models (
                        connection_id, model_id, display_name, context_max, max_output,
                        supports_vision, supports_reasoning, source, enabled
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ''', [
                    id, m.id, m.name, m.contextMax, m.maxOutput,
                    m.supportsVision, m.supportsReasoning, m.source, m.enabled ? 1 : 0
                ])
            }
        }
        return findById(id, vault)
    }

    /**
     * Synchronizes discovered models for an existing connection (primarily local LM Studio inventory refreshes).
     * Inputs: connectionId (String), models (List<Map> discovered models).
     * Output: void.
     */
    void replaceDiscoveredModels(String connectionId, List<Map> models) {
        List<Map> validated = validateModels(models)
        db.withTransaction { Sql sql ->
            // Refresh inventory without overwriting manual labels or reviving disabled IDs.
            sql.execute("DELETE FROM provider_models WHERE connection_id = ? AND source = 'discovered' AND enabled = 1", [connectionId])
            for (Map m : validated) {
                sql.execute('''
                    INSERT INTO provider_models (
                        connection_id, model_id, display_name, context_max, max_output,
                        supports_vision, supports_reasoning, source, enabled
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, 'discovered', 1)
                    ON CONFLICT(connection_id, model_id) DO NOTHING
                ''', [
                    connectionId, m.id, m.name, m.contextMax, m.maxOutput,
                    m.supportsVision, m.supportsReasoning
                ])
            }
        }
    }

    /**
     * Records the latest connection health check outcome without storing raw upstream response text.
     * Inputs: id (String connection ID), status (String ok|offline|auth_error|error), message (String sanitized note).
     * Output: void.
     */
    void updateHealth(String id, String status, String message) {
        String now = Instant.now().toString()
        db.withTransaction { Sql sql ->
            sql.executeUpdate('''
                UPDATE provider_connections
                SET last_check_status = ?, last_check_message = ?, last_checked_at = ?
                WHERE id = ?
            ''', [status ?: 'unknown', (message ?: '').take(240), now, id])
        }
    }

    /**
     * Deletes a non-seeded ProviderConnection (refusing deletion of 'conn_lmstudio').
     * Inputs: id (String connection ID).
     * Output: void.
     */
    void delete(String id) {
        if (id == 'conn_lmstudio') {
            throw new ValidationException('The built-in LM Studio (Local) connection cannot be deleted; edit or disable it instead.')
        }
        db.withTransaction { Sql sql ->
            // Keep selection IDs as unavailable so deletion cannot redirect a conversation.
            sql.execute('DELETE FROM provider_connections WHERE id = ?', [id])
        }
    }

    /**
     * Loads the persisted local LM Studio launcher configuration from SQLite, returning defaults when unset.
     * Inputs: none.
     * Output: Map<String, Object> containing modelKey, contextLength, gpuOffload, parallel, ttlSeconds,
     *         speculativeDraftMtp, replaceLoaded, identifier, and serverPort.
     */
    Map<String, Object> loadLmStudioLaunchConfig() {
        return db.withSql { Sql sql ->
            GroovyRowResult row = sql.firstRow('SELECT * FROM lmstudio_launch_config WHERE singleton = 1')
            if (row == null) {
                return [
                    modelKey: '',
                    contextLength: 32768,
                    gpuOffload: 'auto',
                    parallel: 1,
                    ttlSeconds: 0,
                    speculativeDraftMtp: false,
                    replaceLoaded: true,
                    identifier: '',
                    serverPort: 1234
                ]
            }
            return [
                modelKey: (row.model_key ?: '').toString(),
                contextLength: (row.context_length != null ? (row.context_length as int) : 32768),
                gpuOffload: (row.gpu_offload ?: 'auto').toString(),
                parallel: (row.parallel != null ? (row.parallel as int) : 1),
                ttlSeconds: (row.ttl_seconds != null ? (row.ttl_seconds as int) : 0),
                speculativeDraftMtp: ((row.speculative_draft_mtp ?: 0) as int) == 1,
                replaceLoaded: ((row.replace_loaded != null ? row.replace_loaded : 1) as int) == 1,
                identifier: (row.identifier ?: '').toString(),
                serverPort: (row.server_port != null ? (row.server_port as int) : 1234)
            ]
        }
    }

    /**
     * Upserts the singleton local LM Studio launcher configuration atomically into SQLite.
     * Inputs: cfg (Map normalized launcher configuration fields).
     * Output: Persisted Map<String, Object>.
     */
    Map<String, Object> saveLmStudioLaunchConfig(Map cfg) {
        String now = Instant.now().toString()
        String modelKey = (cfg?.modelKey ?: '').toString().trim()
        int contextLength = (cfg?.contextLength != null && cfg.contextLength.toString().isInteger())
            ? Integer.parseInt(cfg.contextLength.toString())
            : 32768
        String gpuOffload = (cfg?.gpuOffload ?: 'auto').toString().trim()
        int parallel = (cfg?.parallel != null && cfg.parallel.toString().isInteger())
            ? Integer.parseInt(cfg.parallel.toString())
            : 1
        int ttlSeconds = (cfg?.ttlSeconds != null && cfg.ttlSeconds.toString().isInteger())
            ? Integer.parseInt(cfg.ttlSeconds.toString())
            : 0
        boolean speculativeDraftMtp = (Boolean.TRUE == cfg?.speculativeDraftMtp || cfg?.speculativeDraftMtp?.toString() == '1')
        boolean replaceLoaded = (cfg?.replaceLoaded == null)
            ? true
            : (Boolean.TRUE == cfg.replaceLoaded || cfg.replaceLoaded.toString() == '1')
        String identifier = (cfg?.identifier ?: '').toString().trim()
        int serverPort = (cfg?.serverPort != null && cfg.serverPort.toString().isInteger())
            ? Integer.parseInt(cfg.serverPort.toString())
            : 1234

        db.withTransaction { Sql sql ->
            sql.execute('''
                INSERT INTO lmstudio_launch_config (
                    singleton, model_key, context_length, gpu_offload, parallel, ttl_seconds,
                    speculative_draft_mtp, replace_loaded, identifier, server_port, updated_at
                ) VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(singleton) DO UPDATE SET
                    model_key = excluded.model_key,
                    context_length = excluded.context_length,
                    gpu_offload = excluded.gpu_offload,
                    parallel = excluded.parallel,
                    ttl_seconds = excluded.ttl_seconds,
                    speculative_draft_mtp = excluded.speculative_draft_mtp,
                    replace_loaded = excluded.replace_loaded,
                    identifier = excluded.identifier,
                    server_port = excluded.server_port,
                    updated_at = excluded.updated_at
            ''', [
                modelKey, contextLength, gpuOffload, parallel, ttlSeconds,
                speculativeDraftMtp ? 1 : 0, replaceLoaded ? 1 : 0, identifier, serverPort, now
            ])
        }
        return loadLmStudioLaunchConfig()
    }

    /**
     * Validates and deduplicates a list of model Maps (up to 100 per connection).
     * Inputs: rawModels (List<Map>).
     * Output: Validated List<Map>.
     */
    private static List<Map> validateModels(List<Map> rawModels) {
        List<Map> list = rawModels ?: []
        if (list.size() > 100) {
            throw new ValidationException('A single provider connection may list at most 100 models.')
        }
        Map<String, Map> unique = new LinkedHashMap<>()
        for (Map item : list) {
            String mid = (item?.id ?: item?.model_id ?: '').toString().trim()
            if (!mid) {
                continue
            }
            // Ids.isValidModelKey ensures safe model identifiers free of leading '-' or newlines
            if (!Ids.isValidModelKey(mid)) {
                throw new ValidationException("Invalid model ID: ${mid}")
            }
            String display = ((item?.name ?: item?.display_name ?: mid).toString().trim() ?: mid).take(160)
            unique[mid] = [
                id: mid,
                name: display,
                contextMax: item?.contextMax != null ? (item.contextMax as Integer) : null,
                maxOutput: item?.maxOutput != null ? (item.maxOutput as Integer) : null,
                supportsVision: item?.supportsVision == null ? null : ((item.supportsVision as boolean) ? 1 : 0),
                supportsReasoning: item?.supportsReasoning == null ? null : ((item.supportsReasoning as boolean) ? 1 : 0),
                source: (item?.source ?: 'manual').toString(),
                enabled: item?.enabled == null ? true : (item.enabled as boolean)
            ]
        }
        return new ArrayList<Map>(unique.values())
    }

    /**
     * Converts a SQLite provider_models row into a clean Map for UI pickers.
     * Inputs: row (GroovyRowResult).
     * Output: Map<String, Object>.
     */
    private static Map<String, Object> mapModelRow(GroovyRowResult row) {
        return [
            id: row.model_id.toString(),
            name: row.display_name.toString(),
            contextMax: row.context_max != null ? (row.context_max as Integer) : null,
            maxOutput: row.max_output != null ? (row.max_output as Integer) : null,
            supportsVision: row.supports_vision != null ? ((row.supports_vision as int) == 1) : null,
            supportsReasoning: row.supports_reasoning != null ? ((row.supports_reasoning as int) == 1) : null,
            source: (row.source ?: 'discovered').toString(),
            enabled: ((row.enabled != null ? row.enabled : 1) as int) == 1
        ]
    }
}
