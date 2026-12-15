/*
 * File: src/main/groovy/canoe/domain/Project.groovy
 * Purpose: Represents a Project workspace inside a Profile, holding sampling/model overrides
 *          and owning an ordered stack of composable MetaPrompt blocks.
 */
package canoe.domain

class Project {
    String id
    String profileId
    String name
    String description = ''
    String connectionId
    String modelId
    Double temperature
    Double topP
    Integer maxOutputTokens
    boolean archived = false
    int revision = 1
    String createdAt
    String updatedAt

    /**
     * Hydrates a Project domain entity from a SQLite query row Map.
     * Inputs: row (Map of column names to SQLite values).
     * Output: Populated Project instance, or null when row is null.
     */
    static Project fromRow(Map row) {
        if (row == null) {
            return null
        }
        return new Project(
            id: row.id?.toString(),
            profileId: row.profile_id?.toString(),
            name: (row.name ?: '').toString(),
            description: (row.description ?: '').toString(),
            connectionId: row.connection_id?.toString(),
            modelId: row.model_id?.toString(),
            temperature: row.temperature != null ? (row.temperature as double) : null,
            topP: row.top_p != null ? (row.top_p as double) : null,
            maxOutputTokens: row.max_output_tokens != null ? (row.max_output_tokens as int) : null,
            archived: ((row.archived ?: 0) as int) == 1,
            revision: (row.revision ?: 1) as int,
            createdAt: row.created_at?.toString(),
            updatedAt: row.updated_at?.toString()
        )
    }

    /**
     * Returns the project-level model override reference ('<connectionId>::<modelId>') or empty string if inheriting Profile.
     * Inputs: none.
     * Output: String model reference token.
     */
    String modelRef() {
        return (connectionId && modelId) ? "${connectionId}::${modelId}" : ''
    }
}
