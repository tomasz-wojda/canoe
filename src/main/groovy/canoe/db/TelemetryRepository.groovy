/*
 * File: src/main/groovy/canoe/db/TelemetryRepository.groovy
 * Purpose: Records per-request LLM latency, token counts, provenance, and completion status
 *          in SQLite and aggregates recent request lists and per-provider summaries for the Dashboard.
 */
package canoe.db

import canoe.domain.Ids
import canoe.domain.Provenance
import groovy.sql.GroovyRowResult
import groovy.sql.Sql
import java.time.Instant

class TelemetryRepository {
    static final int MAX_RETAINED_ROWS = 5000

    private final SqliteDatabase db

    /**
     * Initializes TelemetryRepository bound to the shared SqliteDatabase.
     * Inputs: db (SqliteDatabase instance).
     * Output: TelemetryRepository.
     */
    TelemetryRepository(SqliteDatabase db) {
        this.db = db
    }

    /**
     * Inserts a new in-flight request_telemetry row when an LLM call begins.
     * Inputs: req (Map with profileId, projectId, chatId, connectionId, providerName, protocol, modelId).
     * Output: Generated request ID String ('req_<12hex>').
     */
    String recordStart(Map req) {
        // Ids.newId('req') creates a random req_<12hex> request identifier
        String reqId = req.id?.toString() ?: Ids.newId('req')
        String now = Instant.now().toString()
        db.withTransaction { Sql sql ->
            sql.executeInsert('''
                INSERT INTO request_telemetry (
                    id, started_at, profile_id, project_id, chat_id,
                    connection_id, provider_name, protocol, model_id,
                    state, usage_source
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'reading', ?)
            ''', [
                reqId, now, req.profileId ?: null, req.projectId ?: null, req.chatId ?: null,
                (req.connectionId ?: 'conn_lmstudio').toString(),
                (req.providerName ?: 'LM Studio').toString(),
                (req.protocol ?: 'openai-chat').toString(),
                (req.modelId ?: 'local').toString(),
                Provenance.UNAVAILABLE
            ])
            pruneOldestInTx(sql, MAX_RETAINED_ROWS)
        }
        return reqId
    }

    /**
     * Updates a request_telemetry row upon stream completion, cancellation, or failure.
     * Inputs: reqId (String), outcome (Map with state, tokensIn, tokensOut, cachedTokens, usageSource,
     *         ttftMs, durationMs, decodeTps, prefillTps, finishReason).
     * Output: void.
     */
    void recordFinish(String reqId, Map outcome) {
        String now = Instant.now().toString()
        // Provenance.normalize converts raw source tags to closed REA provenance constants
        String usageSource = Provenance.normalize(outcome.usageSource?.toString())
        db.withTransaction { Sql sql ->
            sql.executeUpdate('''
                UPDATE request_telemetry
                SET finished_at = ?, state = ?, tokens_in = ?, tokens_out = ?, cached_tokens = ?,
                    usage_source = ?, ttft_ms = ?, duration_ms = ?, decode_tps = ?, prefill_tps = ?,
                    finish_reason = ?
                WHERE id = ?
            ''', [
                now,
                (outcome.state ?: 'done').toString(),
                outcome.tokensIn != null ? (outcome.tokensIn as Integer) : null,
                outcome.tokensOut != null ? (outcome.tokensOut as Integer) : null,
                outcome.cachedTokens != null ? (outcome.cachedTokens as Integer) : null,
                usageSource,
                outcome.ttftMs != null ? (outcome.ttftMs as Integer) : null,
                outcome.durationMs != null ? (outcome.durationMs as Integer) : null,
                outcome.decodeTps != null ? (outcome.decodeTps as Double) : null,
                outcome.prefillTps != null ? (outcome.prefillTps as Double) : null,
                outcome.finishReason?.toString(),
                reqId
            ])
        }
    }

    /**
     * Lists the most recent request_telemetry entries ordered newest first.
     * Inputs: limit (int max rows, clamped 1..200).
     * Output: List<Map<String, Object>>.
     */
    List<Map<String, Object>> listRecent(int limit = 25, String profileId = null) {
        int safeLimit = Math.max(1, Math.min(200, limit))
        return db.withSql { Sql sql ->
            return sql.rows(
                'SELECT * FROM request_telemetry WHERE (? IS NULL OR profile_id = ?) ORDER BY started_at DESC, rowid DESC LIMIT ?',
                [profileId, profileId, safeLimit]
            ).collect { GroovyRowResult r -> new LinkedHashMap<String, Object>(r) }
        }
    }

    /**
     * Aggregates request count, error count, reported token sums, mean TTFT, and mean decode tok/s per provider and model.
     * Inputs: none.
     * Output: List<Map<String, Object>> grouped by provider_name and model_id.
     */
    List<Map<String, Object>> summarizeByProvider(String profileId = null) {
        return db.withSql { Sql sql ->
            return sql.rows('''
                SELECT
                    provider_name,
                    model_id,
                    COUNT(*) AS request_count,
                    SUM(CASE WHEN state = 'error' THEN 1 ELSE 0 END) AS error_count,
                    COALESCE(SUM(CASE WHEN usage_source = 'reported' THEN tokens_in ELSE 0 END), 0) AS tokens_in_sum,
                    COALESCE(SUM(CASE WHEN usage_source = 'reported' THEN tokens_out ELSE 0 END), 0) AS tokens_out_sum,
                    AVG(ttft_ms) AS avg_ttft_ms,
                    AVG(decode_tps) AS avg_decode_tps
                FROM request_telemetry
                WHERE (? IS NULL OR profile_id = ?)
                GROUP BY provider_name, model_id
                ORDER BY request_count DESC, provider_name ASC
            ''', [profileId, profileId]).collect { GroovyRowResult r -> new LinkedHashMap<String, Object>(r) }
        }
    }

    /**
     * Computes overall request and reported token totals across the telemetry ledger.
     * Inputs: none.
     * Output: Map<String, Object> with requests, errors, tokensIn, tokensOut, cachedTokens.
     */
    Map<String, Object> overallTotals(String profileId = null) {
        return db.withSql { Sql sql ->
            GroovyRowResult r = sql.firstRow('''
                SELECT
                    COUNT(*) AS requests,
                    COALESCE(SUM(CASE WHEN state = 'error' THEN 1 ELSE 0 END), 0) AS errors,
                    COALESCE(SUM(CASE WHEN usage_source = 'reported' THEN tokens_in ELSE 0 END), 0) AS tokens_in,
                    COALESCE(SUM(CASE WHEN usage_source = 'reported' THEN tokens_out ELSE 0 END), 0) AS tokens_out,
                    COALESCE(SUM(CASE WHEN usage_source = 'reported' THEN cached_tokens ELSE 0 END), 0) AS cached_tokens
                FROM request_telemetry
                WHERE (? IS NULL OR profile_id = ?)
            ''', [profileId, profileId])
            return [
                requests: (r?.requests ?: 0) as int,
                errors: (r?.errors ?: 0) as int,
                tokensIn: (r?.tokens_in ?: 0) as long,
                tokensOut: (r?.tokens_out ?: 0) as long,
                cachedTokens: (r?.cached_tokens ?: 0) as long
            ]
        }
    }

    /**
     * Prunes oldest rows beyond keepMax inside an active transaction.
     * Inputs: sql (Sql), keepMax (int).
     * Output: void.
     */
    private static void pruneOldestInTx(Sql sql, int keepMax) {
        GroovyRowResult cnt = sql.firstRow('SELECT COUNT(*) AS total FROM request_telemetry')
        int excess = (cnt.total as int) - keepMax
        if (excess > 0) {
            // One FIFO across profiles. Insertion order also resolves equal timestamps.
            sql.execute('''
                DELETE FROM request_telemetry WHERE rowid IN (
                    SELECT rowid FROM request_telemetry ORDER BY rowid LIMIT ?
                )
            ''', [excess])
        }
    }
}
