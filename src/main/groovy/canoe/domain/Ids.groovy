/*
 * File: src/main/groovy/canoe/domain/Ids.groovy
 * Purpose: Centralizes cryptographically random entity identifier generation and strict
 *          allowlist validation for primary keys and external CLI model keys in the domain layer.
 */
package canoe.domain

import java.security.SecureRandom

class Ids {
    private static final SecureRandom RNG = new SecureRandom()
    private static final java.util.regex.Pattern ENTITY_ID_PATTERN = ~/^[a-z0-9][a-z0-9_-]{1,63}$/
    private static final java.util.regex.Pattern WINDOWS_RESERVED_PATTERN = ~/(?i)^(con|prn|aux|nul|com[1-9]|lpt[1-9])$/
    // Rejects leading '-' so a model key passed to ProcessBuilder can never be interpreted as a CLI flag
    private static final java.util.regex.Pattern MODEL_KEY_PATTERN = ~/^[A-Za-z0-9][A-Za-z0-9._:\/@-]{0,255}$/
    private static final java.util.regex.Pattern IDENTIFIER_PATTERN = ~/^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/

    /**
     * Generates a collision-resistant lowercase URL-safe entity ID prefixed by domain kind.
     * Inputs: prefix (String domain prefix such as 'prof', 'proj', 'mp', 'chat', 'msg', 'conn', 'req', 'rev').
     * Output: String matching '<prefix>_<12 lowercase hex chars>'.
     */
    static String newId(String prefix) {
        String cleanPrefix = (prefix ?: 'id').toLowerCase(Locale.ROOT).replaceAll(/[^a-z0-9]/, '')
        byte[] randomBytes = new byte[6]
        // SecureRandom.nextBytes(byte[]) fills the byte buffer with cryptographically strong random bytes
        RNG.nextBytes(randomBytes)
        String hex = randomBytes.encodeHex().toString()
        return "${cleanPrefix}_${hex}"
    }

    /**
     * Validates an entity primary key against length, character allowlist, and Windows reserved device names.
     * Inputs: id (String candidate identifier).
     * Output: boolean true if safe for URLs, SQLite keys, and filesystem names; false otherwise.
     */
    static boolean isValidId(String id) {
        if (id == null || id.isEmpty()) {
            return false
        }
        return ENTITY_ID_PATTERN.matcher(id).matches() && !WINDOWS_RESERVED_PATTERN.matcher(id).matches()
    }

    /**
     * Validates an LLM model identifier or GGUF model key so it cannot inject CLI options or newlines.
     * Inputs: key (String candidate model ID or file key).
     * Output: boolean true when non-empty, free of control chars, and not starting with '-'.
     */
    static boolean isValidModelKey(String key) {
        if (key == null || key.isEmpty()) {
            return false
        }
        return MODEL_KEY_PATTERN.matcher(key).matches()
    }

    /**
     * Validates an optional LM Studio runtime instance identifier.
     * Inputs: identifier (String candidate runtime alias).
     * Output: boolean true when matching safe ASCII identifier pattern.
     */
    static boolean isValidRuntimeIdentifier(String identifier) {
        if (identifier == null || identifier.isEmpty()) {
            return false
        }
        return IDENTIFIER_PATTERN.matcher(identifier).matches()
    }
}
