/*
 * File: src/main/groovy/canoe/db/MetaPromptRepository.groovy
 * Purpose: Persists, orders, toggles, and revision-checks composable Meta-Prompt blocks
 *          belonging to a Project's Settings in SQLite.
 */
package canoe.db

import canoe.domain.ConflictException
import canoe.domain.Ids
import canoe.domain.MetaPrompt
import canoe.domain.ValidationException
import groovy.sql.GroovyRowResult
import groovy.sql.Sql
import java.nio.charset.StandardCharsets
import java.time.Instant

class MetaPromptRepository {
    private final SqliteDatabase db

    /**
     * Initializes MetaPromptRepository bound to the shared SqliteDatabase.
     * Inputs: db (SqliteDatabase instance).
     * Output: MetaPromptRepository.
     */
    MetaPromptRepository(SqliteDatabase db) {
        this.db = db
    }

    /**
     * Lists all MetaPrompt blocks for a Project ordered deterministically by position ASC, created_at ASC.
     * Inputs: projectId (String).
     * Output: List<MetaPrompt>.
     */
    List<MetaPrompt> listByProject(String projectId) {
        return db.withSql { Sql sql ->
            // MetaPrompt.fromRow maps each SQLite row to a MetaPrompt instance
            return sql.rows(
                'SELECT * FROM meta_prompts WHERE project_id = ? ORDER BY position ASC, created_at ASC, id ASC',
                [projectId]
            ).collect { GroovyRowResult r -> MetaPrompt.fromRow(r) }
        }
    }

    /**
     * Finds a single MetaPrompt by primary key.
     * Inputs: id (String meta-prompt ID).
     * Output: MetaPrompt or null when absent.
     */
    MetaPrompt findById(String id) {
        if (!id) {
            return null
        }
        return db.withSql { Sql sql ->
            return MetaPrompt.fromRow(sql.firstRow('SELECT * FROM meta_prompts WHERE id = ?', [id]))
        }
    }

    /**
     * Appends a new enabled MetaPrompt block at the end of a Project's prompt stack.
     * Inputs: projectId (String), title (String), category (String), content (String).
     * Output: Newly created MetaPrompt.
     */
    MetaPrompt create(String projectId, String title, String category, String content) {
        String cleanTitle = validateTitle(title)
        String cleanContent = validateContent(content)
        // MetaPrompt.normalizeCategory maps category strings into the 5 allowed categories
        String cleanCategory = MetaPrompt.normalizeCategory(category)
        // Ids.newId('mp') generates a unique mp_<12hex> identifier
        String id = Ids.newId('mp')
        String now = Instant.now().toString()

        db.withTransaction { Sql sql ->
            GroovyRowResult maxPos = sql.firstRow(
                'SELECT COALESCE(MAX(position), 0) AS max_pos FROM meta_prompts WHERE project_id = ?',
                [projectId]
            )
            int nextPos = ((maxPos?.max_pos ?: 0) as int) + 1
            sql.executeInsert('''
                INSERT INTO meta_prompts (
                    id, project_id, title, category, content, position, enabled, revision, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, 1, 1, ?, ?)
            ''', [id, projectId, cleanTitle, cleanCategory, cleanContent, nextPos, now, now])
            touchProject(sql, projectId, now)
        }
        return findById(id)
    }

    /**
     * Updates a MetaPrompt's title, category, and content with optimistic revision checking (HTTP 409 on conflict).
     * Inputs: id (String), title (String), category (String), content (String), expectedRevision (int).
     * Output: Updated MetaPrompt.
     */
    MetaPrompt update(String id, String title, String category, String content, int expectedRevision) {
        String cleanTitle = validateTitle(title)
        String cleanContent = validateContent(content)
        String cleanCategory = MetaPrompt.normalizeCategory(category)
        String now = Instant.now().toString()

        db.withTransaction { Sql sql ->
            GroovyRowResult current = sql.firstRow('SELECT project_id, revision FROM meta_prompts WHERE id = ?', [id])
            if (current == null) {
                throw new ValidationException('Meta-prompt not found.')
            }
            if ((current.revision as int) != expectedRevision) {
                throw new ConflictException('Meta-prompt was edited in another tab (revision mismatch). Reload to see the latest version.')
            }
            sql.executeUpdate('''
                UPDATE meta_prompts
                SET title = ?, category = ?, content = ?, revision = revision + 1, updated_at = ?
                WHERE id = ? AND revision = ?
            ''', [cleanTitle, cleanCategory, cleanContent, now, id, expectedRevision])
            touchProject(sql, current.project_id.toString(), now)
        }
        return findById(id)
    }

    /**
     * Enables or mutes a MetaPrompt block without altering its position or text.
     * Inputs: id (String), enabled (boolean).
     * Output: Updated MetaPrompt.
     */
    MetaPrompt setEnabled(String id, boolean enabled) {
        String now = Instant.now().toString()
        db.withTransaction { Sql sql ->
            GroovyRowResult current = sql.firstRow('SELECT project_id FROM meta_prompts WHERE id = ?', [id])
            if (current == null) {
                throw new ValidationException('Meta-prompt not found.')
            }
            sql.executeUpdate(
                'UPDATE meta_prompts SET enabled = ?, updated_at = ? WHERE id = ?',
                [enabled ? 1 : 0, now, id]
            )
            touchProject(sql, current.project_id.toString(), now)
        }
        return findById(id)
    }

    /**
     * Moves a MetaPrompt one slot 'up' or 'down' within its Project's ordered stack and re-normalizes 1..N positions.
     * Inputs: projectId (String), id (String), direction (String 'up' or 'down').
     * Output: Reordered List<MetaPrompt> for the project.
     */
    List<MetaPrompt> move(String projectId, String id, String direction) {
        String now = Instant.now().toString()
        db.withTransaction { Sql sql ->
            List<GroovyRowResult> rows = sql.rows(
                'SELECT id FROM meta_prompts WHERE project_id = ? ORDER BY position ASC, created_at ASC, id ASC',
                [projectId]
            )
            List<String> orderedIds = rows.collect { it.id.toString() }
            int idx = orderedIds.indexOf(id)
            if (idx < 0) {
                return
            }
            int swapIdx = (direction == 'up') ? (idx - 1) : (idx + 1)
            if (swapIdx >= 0 && swapIdx < orderedIds.size()) {
                Collections.swap(orderedIds, idx, swapIdx)
                orderedIds.eachWithIndex { String itemId, int posZero ->
                    sql.executeUpdate(
                        'UPDATE meta_prompts SET position = ?, updated_at = ? WHERE id = ?',
                        [posZero + 1, now, itemId]
                    )
                }
                touchProject(sql, projectId, now)
            }
        }
        return listByProject(projectId)
    }

    /**
     * Deletes a MetaPrompt block and compacts remaining positions to 1..N.
     * Inputs: id (String meta-prompt ID).
     * Output: void.
     */
    void delete(String id) {
        String now = Instant.now().toString()
        db.withTransaction { Sql sql ->
            GroovyRowResult current = sql.firstRow('SELECT project_id FROM meta_prompts WHERE id = ?', [id])
            if (current == null) {
                return
            }
            String projectId = current.project_id.toString()
            sql.execute('DELETE FROM meta_prompts WHERE id = ?', [id])
            List<GroovyRowResult> remaining = sql.rows(
                'SELECT id FROM meta_prompts WHERE project_id = ? ORDER BY position ASC, created_at ASC, id ASC',
                [projectId]
            )
            remaining.eachWithIndex { GroovyRowResult r, int idx ->
                sql.executeUpdate('UPDATE meta_prompts SET position = ? WHERE id = ?', [idx + 1, r.id])
            }
            touchProject(sql, projectId, now)
        }
    }

    /**
     * Updates the parent project's updated_at timestamp whenever its prompt stack changes.
     * Inputs: sql (Sql), projectId (String), nowIso (String).
     * Output: void.
     */
    private static void touchProject(Sql sql, String projectId, String nowIso) {
        sql.executeUpdate('UPDATE projects SET updated_at = ? WHERE id = ?', [nowIso, projectId])
    }

    /**
     * Validates meta-prompt title bounds (1..120 chars).
     * Inputs: rawTitle (String).
     * Output: Trimmed title String.
     */
    private static String validateTitle(String rawTitle) {
        String clean = (rawTitle ?: '').trim()
        if (clean.isEmpty() || clean.length() > 120) {
            throw new ValidationException('Meta-prompt title must be between 1 and 120 characters.')
        }
        return clean
    }

    /**
     * Normalizes newlines to LF and validates non-empty <= 64 KiB UTF-8 prompt body.
     * Inputs: rawContent (String).
     * Output: Normalized String.
     */
    private static String validateContent(String rawContent) {
        String normalized = (rawContent ?: '').replace('\r\n', '\n').replace('\r', '\n').trim()
        if (normalized.isEmpty()) {
            throw new ValidationException('Meta-prompt content cannot be empty.')
        }
        if (normalized.getBytes(StandardCharsets.UTF_8).length > MetaPrompt.MAX_CONTENT_BYTES) {
            throw new ValidationException('Meta-prompt content must not exceed 64 KB.')
        }
        return normalized
    }
}
