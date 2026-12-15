/*
 * File: src/main/groovy/canoe/db/AuditRepository.groovy
 * Purpose: Appends redacted operational action entries to .canoe/logs/canoe-actions.jsonl
 *          and retains a bounded 50-item in-memory ring for fast diagnostic inspection.
 */
package canoe.db

import canoe.secrets.Redactor
import canoe.secrets.SecretVault
import groovy.json.JsonOutput
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.Instant

class AuditRepository {
    private static final int MAX_MEMORY_ENTRIES = 50

    private final File logFile
    private final SecretVault vault
    private final LinkedList<Map<String, Object>> recent = new LinkedList<>()

    /**
     * Initializes AuditRepository writing to logFile and scrubbing against SecretVault.
     * Inputs: logFile (File JSONL destination), vault (SecretVault for active secret redaction).
     * Output: AuditRepository.
     */
    AuditRepository(File logFile, SecretVault vault) {
        this.logFile = logFile
        this.vault = vault
    }

    /**
     * Appends one redacted operational audit event to memory and .canoe/logs/canoe-actions.jsonl.
     * Inputs: action (String operation name), target (String entity/model ref), ok (boolean), detail (String note).
     * Output: Recorded Map<String, Object>.
     */
    synchronized Map<String, Object> append(String action, String target, boolean ok, String detail = '') {
        // SecretVault.allSecretsForRedaction provides current keys exclusively to Redactor
        List<String> secrets = vault != null ? vault.allSecretsForRedaction() : []
        // Redactor.redact removes raw API keys and auth tokens from free-form text
        String cleanDetail = Redactor.redact(detail ?: '', secrets).take(400)
        String cleanTarget = Redactor.redact(target ?: '', secrets).take(160)

        Map<String, Object> entry = [
            at: Instant.now().toString(),
            action: (action ?: 'unknown').take(80),
            target: cleanTarget,
            ok: ok,
            detail: cleanDetail
        ]

        recent.addFirst(entry)
        while (recent.size() > MAX_MEMORY_ENTRIES) {
            recent.removeLast()
        }

        if (logFile != null) {
            try {
                logFile.parentFile?.mkdirs()
                // JsonOutput.toJson serializes the entry Map to a single-line JSON string
                String line = JsonOutput.toJson(entry) + '\n'
                Files.writeString(
                    logFile.toPath(),
                    line,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
                )
            } catch (Exception ignored) {
                // Non-fatal audit write failure; in-memory ring preserves recent operational history
            }
        }
        return entry
    }

    /**
     * Returns up to count newest audit entries from memory.
     * Inputs: count (int maximum rows).
     * Output: List<Map<String, Object>>.
     */
    synchronized List<Map<String, Object>> latest(int count = 20) {
        int limit = Math.max(1, Math.min(MAX_MEMORY_ENTRIES, count))
        return new ArrayList<Map<String, Object>>(recent.take(limit))
    }
}
