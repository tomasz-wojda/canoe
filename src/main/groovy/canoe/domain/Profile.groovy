/*
 * File: src/main/groovy/canoe/domain/Profile.groovy
 * Purpose: Represents a top-level user Profile workspace in Canoe, isolating projects,
 *          standalone quick chats, global base prompt rules, and default model preferences.
 */
package canoe.domain

class Profile {
    static final int MAX_GLOBAL_RULES_BYTES = 65536
    static final List<String> THINKING_EFFORTS = ['off', 'auto', 'low', 'medium', 'high'].asImmutable()

    String id
    String name
    String description = ''
    String globalRules = ''
    String defaultConnectionId
    String defaultModelId
    String defaultThinking = 'auto'
    boolean active = false
    int revision = 1
    String createdAt
    String updatedAt

    /**
     * Hydrates a Profile domain object from a database row Map.
     * Inputs: row (Map of column names to SQLite values).
     * Output: Populated Profile instance, or null if row is null.
     */
    static Profile fromRow(Map row) {
        if (row == null) {
            return null
        }
        return new Profile(
            id: row.id?.toString(),
            name: (row.name ?: '').toString(),
            description: (row.description ?: '').toString(),
            globalRules: (row.global_rules ?: '').toString(),
            defaultConnectionId: row.default_connection_id?.toString(),
            defaultModelId: row.default_model_id?.toString(),
            defaultThinking: normalizeThinking(row.default_thinking?.toString()),
            active: ((row.is_active ?: 0) as int) == 1,
            revision: (row.revision ?: 1) as int,
            createdAt: row.created_at?.toString(),
            updatedAt: row.updated_at?.toString()
        )
    }

    /**
     * Normalizes a thinking/reasoning effort preference into the closed set of allowed levels.
     * Inputs: effort (String candidate level).
     * Output: Canonical thinking effort string ('auto' default).
     */
    static String normalizeThinking(String effort) {
        String clean = (effort ?: 'auto').trim().toLowerCase(Locale.ROOT)
        return THINKING_EFFORTS.contains(clean) ? clean : 'auto'
    }

    /**
     * Formats the combined default model reference ('<connectionId>::<modelId>') for HTML select bindings.
     * Inputs: none.
     * Output: String model reference token, or empty string when unset.
     */
    String defaultModelRef() {
        return (defaultConnectionId && defaultModelId) ? "${defaultConnectionId}::${defaultModelId}" : ''
    }
}
