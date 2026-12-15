/*
 * File: src/main/groovy/canoe/db/ProjectRepository.groovy
 * Purpose: Manages CRUD, sampling/model overrides, optimistic revision checks, archiving,
 *          and deletion (with chat detach or cascade options) for Projects within a Profile.
 */
package canoe.db

import canoe.domain.ConflictException
import canoe.domain.Ids
import canoe.domain.Project
import canoe.domain.ValidationException
import groovy.sql.GroovyRowResult
import groovy.sql.Sql
import java.time.Instant

class ProjectRepository {
    private final SqliteDatabase db

    /**
     * Initializes ProjectRepository bound to the shared SqliteDatabase.
     * Inputs: db (SqliteDatabase instance).
     * Output: ProjectRepository.
     */
    ProjectRepository(SqliteDatabase db) {
        this.db = db
    }

    /**
     * Lists Projects belonging to a Profile ordered by archived state and recent update timestamp.
     * Inputs: profileId (String), includeArchived (boolean).
     * Output: List<Project>.
     */
    List<Project> listByProfile(String profileId, boolean includeArchived = false) {
        return db.withSql { Sql sql ->
            String query = includeArchived
                ? 'SELECT * FROM projects WHERE profile_id = ? ORDER BY archived ASC, updated_at DESC, name ASC'
                : 'SELECT * FROM projects WHERE profile_id = ? AND archived = 0 ORDER BY updated_at DESC, name ASC'
            // Project.fromRow hydrates each database row into a Project domain object
            return sql.rows(query, [profileId]).collect { GroovyRowResult r -> Project.fromRow(r) }
        }
    }

    /**
     * Finds a Project by primary key.
     * Inputs: id (String project identifier).
     * Output: Project or null when absent.
     */
    Project findById(String id) {
        if (!id) {
            return null
        }
        return db.withSql { Sql sql ->
            return Project.fromRow(sql.firstRow('SELECT * FROM projects WHERE id = ?', [id]))
        }
    }

    /**
     * Creates a new Project scoped to the given Profile.
     * Inputs: profileId (String), name (String), description (String).
     * Output: Created Project.
     */
    Project create(String profileId, String name, String description = '') {
        String cleanName = validateName(name)
        // Ids.newId('proj') creates a unique proj_<12hex> identifier
        String id = Ids.newId('proj')
        String now = Instant.now().toString()

        db.withTransaction { Sql sql ->
            GroovyRowResult dup = sql.firstRow(
                'SELECT id FROM projects WHERE profile_id = ? AND LOWER(name) = LOWER(?)',
                [profileId, cleanName]
            )
            if (dup != null) {
                throw new ValidationException("A project named '${cleanName}' already exists in this profile.")
            }
            sql.executeInsert('''
                INSERT INTO projects (
                    id, profile_id, name, description, archived, revision, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 0, 1, ?, ?)
            ''', [id, profileId, cleanName, (description ?: '').trim().take(500), now, now])
        }
        return findById(id)
    }

    /**
     * Updates Project metadata and sampling/model overrides with optimistic revision verification.
     * Inputs: id (String), name (String), description (String), connectionId (String), modelId (String),
     *         temperature (Double), topP (Double), maxOutputTokens (Integer), expectedRevision (int).
     * Output: Updated Project.
     */
    Project update(
        String id,
        String name,
        String description,
        String connectionId,
        String modelId,
        Double temperature,
        Double topP,
        Integer maxOutputTokens,
        int expectedRevision
    ) {
        String cleanName = validateName(name)
        if (temperature != null && (temperature < 0.0d || temperature > 2.0d)) {
            throw new ValidationException('Temperature must be between 0.0 and 2.0.')
        }
        if (topP != null && (topP <= 0.0d || topP > 1.0d)) {
            throw new ValidationException('Top-P must be greater than 0.0 and at most 1.0.')
        }
        if (maxOutputTokens != null && (maxOutputTokens < 64 || maxOutputTokens > 131072)) {
            throw new ValidationException('Max output tokens must be between 64 and 131072.')
        }
        String now = Instant.now().toString()

        db.withTransaction { Sql sql ->
            GroovyRowResult current = sql.firstRow('SELECT profile_id, revision FROM projects WHERE id = ?', [id])
            if (current == null) {
                throw new ValidationException('Project not found.')
            }
            if ((current.revision as int) != expectedRevision) {
                throw new ConflictException('Project settings changed in another window. Reload before saving.')
            }
            GroovyRowResult dup = sql.firstRow(
                'SELECT id FROM projects WHERE profile_id = ? AND LOWER(name) = LOWER(?) AND id <> ?',
                [current.profile_id, cleanName, id]
            )
            if (dup != null) {
                throw new ValidationException("Another project named '${cleanName}' already exists in this profile.")
            }
            sql.executeUpdate('''
                UPDATE projects
                SET name = ?, description = ?, connection_id = ?, model_id = ?,
                    temperature = ?, top_p = ?, max_output_tokens = ?,
                    revision = revision + 1, updated_at = ?
                WHERE id = ? AND revision = ?
            ''', [
                cleanName, (description ?: '').trim().take(500),
                connectionId ?: null, modelId ?: null,
                temperature, topP, maxOutputTokens,
                now, id, expectedRevision
            ])
        }
        return findById(id)
    }

    /**
     * Sets or clears the archived flag on a Project.
     * Inputs: id (String), archived (boolean).
     * Output: Updated Project.
     */
    Project setArchived(String id, boolean archived) {
        String now = Instant.now().toString()
        db.withTransaction { Sql sql ->
            sql.executeUpdate(
                'UPDATE projects SET archived = ?, updated_at = ? WHERE id = ?',
                [archived ? 1 : 0, now, id]
            )
        }
        return findById(id)
    }

    /**
     * Deletes a Project and its meta-prompts, either detaching its chats to standalone Quick Chats or deleting them.
     * Inputs: id (String project ID), deleteChats (boolean true to delete project chats, false to detach to Quick Chats).
     * Output: void.
     */
    void delete(String id, boolean deleteChats = false) {
        db.withTransaction { Sql sql ->
            if (deleteChats) {
                List<GroovyRowResult> chatRows = sql.rows('SELECT id FROM chats WHERE project_id = ?', [id])
                for (GroovyRowResult r : chatRows) {
                    sql.execute('DELETE FROM chat_search_fts WHERE chat_id = ?', [r.id])
                }
                sql.execute('DELETE FROM chats WHERE project_id = ?', [id])
            } else {
                sql.executeUpdate('UPDATE chats SET project_id = NULL WHERE project_id = ?', [id])
            }
            sql.execute('DELETE FROM projects WHERE id = ?', [id])
        }
    }

    /**
     * Validates Project name length bounds (1..100 chars).
     * Inputs: rawName (String).
     * Output: Trimmed String.
     */
    private static String validateName(String rawName) {
        String clean = (rawName ?: '').trim()
        if (clean.isEmpty() || clean.length() > 100) {
            throw new ValidationException('Project name must be between 1 and 100 characters.')
        }
        return clean
    }
}
