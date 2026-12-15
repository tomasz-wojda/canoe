/*
 * File: src/main/groovy/canoe/db/ProfileRepository.groovy
 * Purpose: Persists and queries Profile workspace records in SQLite, enforcing unique names,
 *          optimistic revision checks, active-profile switching, and last-profile deletion protection.
 */
package canoe.db

import canoe.domain.ConflictException
import canoe.domain.Ids
import canoe.domain.Profile
import canoe.domain.ValidationException
import groovy.sql.GroovyRowResult
import groovy.sql.Sql
import java.nio.charset.StandardCharsets
import java.time.Instant

class ProfileRepository {
    private final SqliteDatabase db

    /**
     * Initializes ProfileRepository over the shared SqliteDatabase.
     * Inputs: db (SqliteDatabase instance).
     * Output: ProfileRepository.
     */
    ProfileRepository(SqliteDatabase db) {
        this.db = db
    }

    /**
     * Lists all Profiles ordered with Default/oldest first and alphabetical tie-break.
     * Inputs: none.
     * Output: List<Profile>.
     */
    List<Profile> listAll() {
        return db.withSql { Sql sql ->
            // Profile.fromRow(Map) converts each GroovyRowResult into a typed Profile domain entity
            return sql.rows('SELECT * FROM profiles ORDER BY created_at ASC, name ASC').collect { GroovyRowResult r ->
                Profile.fromRow(r)
            }
        }
    }

    /**
     * Finds a single Profile by primary key.
     * Inputs: id (String profile identifier).
     * Output: Profile or null when absent.
     */
    Profile findById(String id) {
        if (!id) {
            return null
        }
        return db.withSql { Sql sql ->
            GroovyRowResult row = sql.firstRow('SELECT * FROM profiles WHERE id = ?', [id])
            return Profile.fromRow(row)
        }
    }

    /**
     * Returns the currently active Profile, activating the first available Profile if none is flagged active.
     * Inputs: none.
     * Output: Active Profile instance.
     */
    Profile findActive() {
        return db.withTransaction { Sql sql ->
            GroovyRowResult row = sql.firstRow('SELECT * FROM profiles WHERE is_active = 1 ORDER BY updated_at DESC LIMIT 1')
            if (row != null) {
                return Profile.fromRow(row)
            }
            GroovyRowResult fallback = sql.firstRow('SELECT * FROM profiles ORDER BY created_at ASC LIMIT 1')
            if (fallback != null) {
                sql.executeUpdate('UPDATE profiles SET is_active = 1 WHERE id = ?', [fallback.id])
                fallback.is_active = 1
                return Profile.fromRow(fallback)
            }
            return null
        }
    }

    /**
     * Creates a new Profile and optionally activates it.
     * Inputs: name (String), description (String), globalRules (String), defaultConnId (String),
     *         defaultModelId (String), defaultThinking (String), activate (boolean).
     * Output: Newly persisted Profile.
     */
    Profile create(
        String name,
        String description = '',
        String globalRules = '',
        String defaultConnId = null,
        String defaultModelId = null,
        String defaultThinking = 'auto',
        boolean activate = true
    ) {
        String cleanName = validateName(name)
        String cleanRules = normalizeRules(globalRules)
        // Profile.normalizeThinking normalizes thinking effort strings
        String thinking = Profile.normalizeThinking(defaultThinking)
        // Ids.newId('prof') creates a random prof_<12hex> identifier
        String id = Ids.newId('prof')
        String now = Instant.now().toString()

        db.withTransaction { Sql sql ->
            GroovyRowResult dup = sql.firstRow('SELECT id FROM profiles WHERE LOWER(name) = LOWER(?)', [cleanName])
            if (dup != null) {
                throw new ValidationException("A profile named '${cleanName}' already exists.")
            }
            if (activate) {
                sql.executeUpdate('UPDATE profiles SET is_active = 0 WHERE is_active = 1')
            }
            sql.executeInsert('''
                INSERT INTO profiles (
                    id, name, description, global_rules, default_connection_id, default_model_id,
                    default_thinking, is_active, revision, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
            ''', [
                id, cleanName, (description ?: '').trim().take(240), cleanRules,
                defaultConnId ?: null, defaultModelId ?: null, thinking, activate ? 1 : 0, now, now
            ])
        }
        return findById(id)
    }

    /**
     * Updates an existing Profile with optimistic revision checking (throws ConflictException on stale expectedRevision).
     * Inputs: id (String), name (String), description (String), globalRules (String), defaultConnId (String),
     *         defaultModelId (String), defaultThinking (String), expectedRevision (int).
     * Output: Updated Profile.
     */
    Profile update(
        String id,
        String name,
        String description,
        String globalRules,
        String defaultConnId,
        String defaultModelId,
        String defaultThinking,
        int expectedRevision
    ) {
        String cleanName = validateName(name)
        String cleanRules = normalizeRules(globalRules)
        String thinking = Profile.normalizeThinking(defaultThinking)
        String now = Instant.now().toString()

        db.withTransaction { Sql sql ->
            GroovyRowResult current = sql.firstRow('SELECT revision FROM profiles WHERE id = ?', [id])
            if (current == null) {
                throw new ValidationException('Profile not found.')
            }
            if ((current.revision as int) != expectedRevision) {
                throw new ConflictException('Profile was modified in another tab. Reload and apply your changes again.')
            }
            GroovyRowResult dup = sql.firstRow('SELECT id FROM profiles WHERE LOWER(name) = LOWER(?) AND id <> ?', [cleanName, id])
            if (dup != null) {
                throw new ValidationException("Another profile named '${cleanName}' already exists.")
            }
            sql.executeUpdate('''
                UPDATE profiles
                SET name = ?, description = ?, global_rules = ?, default_connection_id = ?,
                    default_model_id = ?, default_thinking = ?, revision = revision + 1, updated_at = ?
                WHERE id = ? AND revision = ?
            ''', [
                cleanName, (description ?: '').trim().take(240), cleanRules,
                defaultConnId ?: null, defaultModelId ?: null, thinking, now, id, expectedRevision
            ])
        }
        return findById(id)
    }

    /**
     * Switches the active Profile flag atomically to the requested profile ID.
     * Inputs: id (String profile identifier).
     * Output: Newly active Profile.
     */
    Profile setActive(String id) {
        db.withTransaction { Sql sql ->
            GroovyRowResult exists = sql.firstRow('SELECT id FROM profiles WHERE id = ?', [id])
            if (exists == null) {
                throw new ValidationException('Selected profile does not exist.')
            }
            sql.executeUpdate('UPDATE profiles SET is_active = CASE WHEN id = ? THEN 1 ELSE 0 END', [id])
        }
        return findById(id)
    }

    /**
     * Deletes a Profile and cascades its projects and chats, refusing deletion if it is the only remaining Profile.
     * Inputs: id (String profile identifier).
     * Output: Active fallback Profile after deletion.
     */
    Profile delete(String id) {
        db.withTransaction { Sql sql ->
            GroovyRowResult cnt = sql.firstRow('SELECT COUNT(*) AS total FROM profiles')
            if (((cnt?.total ?: 0) as int) <= 1) {
                throw new ValidationException('Cannot delete the last remaining profile.')
            }
            sql.execute('DELETE FROM chat_search_fts WHERE profile_id = ?', [id])
            sql.execute('DELETE FROM profiles WHERE id = ?', [id])
        }
        return findActive()
    }

    /**
     * Validates profile display name bounds (1..80 characters).
     * Inputs: rawName (String).
     * Output: Trimmed name String.
     */
    private static String validateName(String rawName) {
        String clean = (rawName ?: '').trim()
        if (clean.isEmpty() || clean.length() > 80) {
            throw new ValidationException('Profile name must be between 1 and 80 characters.')
        }
        return clean
    }

    /**
     * Normalizes CRLF line endings and checks UTF-8 byte budget (64 KiB) for profile global rules.
     * Inputs: rawRules (String).
     * Output: Normalized String.
     */
    private static String normalizeRules(String rawRules) {
        String normalized = (rawRules ?: '').replace('\r\n', '\n').replace('\r', '\n')
        if (normalized.getBytes(StandardCharsets.UTF_8).length > Profile.MAX_GLOBAL_RULES_BYTES) {
            throw new ValidationException('Profile global rules must not exceed 64 KB.')
        }
        return normalized
    }
}
