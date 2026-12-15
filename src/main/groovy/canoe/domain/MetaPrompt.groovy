/*
 * File: src/main/groovy/canoe/domain/MetaPrompt.groovy
 * Purpose: Represents one ordered, categorized, toggleable Meta-Prompt instruction block
 *          configured inside a Project's Settings in Canoe.
 */
package canoe.domain

class MetaPrompt {
    static final int MAX_CONTENT_BYTES = 65536
    static final List<String> CATEGORIES = ['persona', 'constraints', 'context', 'output_format', 'custom'].asImmutable()

    String id
    String projectId
    String title
    String category = 'custom'
    String content
    int position = 1
    boolean enabled = true
    int revision = 1
    String createdAt
    String updatedAt

    /**
     * Hydrates a MetaPrompt domain entity from a SQLite query row Map.
     * Inputs: row (Map of column names to SQLite values).
     * Output: Populated MetaPrompt instance, or null when row is null.
     */
    static MetaPrompt fromRow(Map row) {
        if (row == null) {
            return null
        }
        return new MetaPrompt(
            id: row.id?.toString(),
            projectId: row.project_id?.toString(),
            title: (row.title ?: '').toString(),
            category: normalizeCategory(row.category?.toString()),
            content: (row.content ?: '').toString(),
            position: (row.position ?: 1) as int,
            enabled: ((row.enabled != null ? row.enabled : 1) as int) == 1,
            revision: (row.revision ?: 1) as int,
            createdAt: row.created_at?.toString(),
            updatedAt: row.updated_at?.toString()
        )
    }

    /**
     * Normalizes a meta-prompt category token into one of the five supported categories.
     * Inputs: rawCategory (String candidate category).
     * Output: Canonical category string ('custom' fallback).
     */
    static String normalizeCategory(String rawCategory) {
        String key = (rawCategory ?: 'custom').trim().toLowerCase(Locale.ROOT)
        return CATEGORIES.contains(key) ? key : 'custom'
    }

    /**
     * Returns a human-readable UI badge label for this meta-prompt's category.
     * Inputs: none.
     * Output: Capitalized English category label.
     */
    String categoryLabel() {
        switch (normalizeCategory(category)) {
            case 'persona': return 'Persona'
            case 'constraints': return 'Constraints'
            case 'context': return 'Domain Context'
            case 'output_format': return 'Output Format'
            default: return 'Custom'
        }
    }
}
