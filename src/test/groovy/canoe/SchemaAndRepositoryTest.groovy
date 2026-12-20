/*
 * File: src/test/groovy/canoe/SchemaAndRepositoryTest.groovy
 * Purpose: Verifies SQLite WAL schema initialization, default seeding, forward-version guard,
 *          Profile -> Project -> MetaPrompt -> Chat -> ChatMessage CRUD, optimistic revision
 *          409 conflicts, FTS5 full-text search, standalone Quick Chats, and chat branching.
 */
package canoe

import canoe.db.ChatRepository
import canoe.db.MetaPromptRepository
import canoe.db.ProfileRepository
import canoe.db.ProjectRepository
import canoe.db.ProviderRepository
import canoe.db.SchemaMigrator
import canoe.db.SqliteDatabase
import canoe.db.TelemetryRepository
import canoe.domain.Chat
import canoe.domain.ChatMessage
import canoe.domain.ConflictException
import canoe.domain.MetaPrompt
import canoe.domain.Profile
import canoe.domain.Project
import canoe.domain.Provenance
import canoe.domain.ProviderConnection
import canoe.secrets.SecretVault
import groovy.sql.Sql
import java.nio.file.Files
import org.junit.Assert
import org.junit.Test

class SchemaAndRepositoryTest {

    @Test
    void writeTransactionReservesWriterBeforeReadingWhileAllowingReaders() {
        File dir = Files.createTempDirectory('canoe-wal-test').toFile()
        try {
            SqliteDatabase db = new SqliteDatabase(new File(dir, 'canoe.sqlite'))
            db.withSql { Sql sql ->
                sql.execute('CREATE TABLE counter (value INTEGER)')
                sql.execute('INSERT INTO counter VALUES (0)')
            }
            db.withTransaction { Sql writer ->
                assert writer.firstRow('SELECT value FROM counter').value == 0
                db.withSql { Sql other ->
                    assert other.firstRow('SELECT value FROM counter').value == 0
                    other.execute('PRAGMA busy_timeout = 0')
                    // A competing sampler must not invalidate the first writer's snapshot.
                    def busy = Assert.assertThrows(java.sql.SQLException) {
                        other.executeUpdate('UPDATE counter SET value = value + 1')
                    }
                    assert busy.errorCode == 5 // SQLITE_BUSY
                }
                writer.executeUpdate('UPDATE counter SET value = value + 1')
            }
            db.withTransaction { Sql next ->
                assert next.firstRow('SELECT value FROM counter').value == 1
                next.executeUpdate('UPDATE counter SET value = value + 1')
            }
            db.withSql { Sql sql -> assert sql.firstRow('SELECT value FROM counter').value == 2 }
        } finally {
            dir.deleteDir()
        }
    }

    /**
     * Verifies initial seeds, Profile/Project/MetaPrompt ordering & revision conflicts,
     * standalone Quick Chats vs Project Chats, FTS5 search, chat move/branch, and telemetry rollups.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testFullRelationalHierarchyConcurrencyAndSearch() {
        File tempDir = Files.createTempDirectory('canoe-db-test').toFile()
        try {
            SqliteDatabase db = new SqliteDatabase(new File(tempDir, 'canoe.sqlite'))
            SecretVault vault = new SecretVault(new File(tempDir, 'secrets/providers.secrets.json'))
            SchemaMigrator.migrateAndSeed(db)

            ProfileRepository profiles = new ProfileRepository(db)
            ProjectRepository projects = new ProjectRepository(db)
            MetaPromptRepository metaPrompts = new MetaPromptRepository(db)
            ProviderRepository providers = new ProviderRepository(db)
            ChatRepository chats = new ChatRepository(db)
            TelemetryRepository telemetry = new TelemetryRepository(db)

            // 1. Verify default seeds (Default profile + LM Studio Local)
            Profile defProf = profiles.findActive()
            Assert.assertNotNull(defProf)
            Assert.assertEquals('prof_default', defProf.id)
            Assert.assertEquals('Default', defProf.name)

            List<ProviderConnection> seededProviders = providers.listAll(vault)
            Assert.assertEquals(1, seededProviders.size())
            Assert.assertEquals('conn_lmstudio', seededProviders[0].id)
            Assert.assertEquals('http://127.0.0.1:1234/v1', seededProviders[0].baseUrl)

            // 2. Create second Profile and Project with ordered MetaPrompts
            Profile workProf = profiles.create('Engineering', 'Work profile', 'Use strict types.', 'conn_lmstudio', null, 'medium', true)
            Assert.assertEquals(workProf.id, profiles.findActive().id)

            Project proj = projects.create(workProf.id, 'Payments API', 'Idempotent payment service')
            MetaPrompt mp1 = metaPrompts.create(proj.id, 'Persona', 'persona', 'Act as principal JVM architect.')
            MetaPrompt mp2 = metaPrompts.create(proj.id, 'Format', 'output_format', 'Return concise tables.')
            Assert.assertEquals(1, mp1.position)
            Assert.assertEquals(2, mp2.position)

            // Reorder mp2 above mp1
            List<MetaPrompt> reordered = metaPrompts.move(proj.id, mp2.id, 'up')
            Assert.assertEquals(mp2.id, reordered[0].id)
            Assert.assertEquals(1, reordered[0].position)
            Assert.assertEquals(mp1.id, reordered[1].id)
            Assert.assertEquals(2, reordered[1].position)

            // Optimistic revision check (stale revision must throw ConflictException)
            MetaPrompt updatedMp = metaPrompts.update(mp1.id, 'Persona v2', 'persona', 'Act as Staff Groovy Engineer.', mp1.revision)
            Assert.assertEquals(2, updatedMp.revision)
            boolean caughtConflict = false
            try {
                metaPrompts.update(mp1.id, 'Stale write', 'persona', 'Overwrite!', 1)
            } catch (ConflictException expected) {
                caughtConflict = true
            }
            Assert.assertTrue(caughtConflict)

            // 3. Standalone Quick Chat (projectId == null) vs Project Chat
            Chat quickChat = chats.createChat(workProf.id, null, 'Quick Regex Question')
            Assert.assertTrue(quickChat.isQuickChat())

            Chat projectChat = chats.createChat(workProf.id, proj.id, 'Webhook Idempotency')
            Assert.assertFalse(projectChat.isQuickChat())

            ChatMessage u1 = chats.appendMessage([
                chatId: projectChat.id,
                role: 'user',
                content: 'Explain outbox pattern with SQLite WAL locking.'
            ])
            ChatMessage a1 = chats.appendMessage([
                chatId: projectChat.id,
                role: 'assistant',
                state: 'streaming',
                connectionId: 'conn_lmstudio',
                providerName: 'LM Studio (Local)',
                modelId: 'qwen3-32b'
            ])
            chats.finalizeAssistantMessage(a1.id, [
                state: 'done',
                content: 'Use transactional outbox rows polled with monotonic sequence keys.',
                reasoning: 'Checking WAL reader/writer concurrency guarantees.',
                reasoningMs: 950,
                tokensIn: 48,
                tokensOut: 64,
                usageSource: Provenance.REPORTED,
                ttftMs: 310,
                durationMs: 2310,
                decodeTps: 32.0d,
                finishReason: 'stop'
            ])

            // 4. FTS5 search finds projectChat by word inside assistant reply and keeps profile isolation
            List<Chat> hitsInWork = chats.searchFts(workProf.id, 'transactional outbox')
            Assert.assertEquals(1, hitsInWork.size())
            Assert.assertEquals(projectChat.id, hitsInWork[0].id)

            List<Chat> hitsInDefault = chats.searchFts(defProf.id, 'transactional outbox')
            Assert.assertEquals(0, hitsInDefault.size())

            // 5. Branch chat from assistant message a1
            Chat branched = chats.branchChat(projectChat.id, a1.id)
            Assert.assertEquals(2, chats.listMessages(branched.id).size())
            Assert.assertEquals(proj.id, branched.projectId)

            // 6. Move standalone Quick Chat into Project
            Chat moved = chats.moveChat(quickChat.id, proj.id)
            Assert.assertEquals(proj.id, moved.projectId)

            // 7. Telemetry ledger start/finish and rollup
            String reqId = telemetry.recordStart([
                profileId: workProf.id,
                projectId: proj.id,
                chatId: projectChat.id,
                connectionId: 'conn_lmstudio',
                providerName: 'LM Studio (Local)',
                protocol: 'openai-chat',
                modelId: 'qwen3-32b'
            ])
            telemetry.recordFinish(reqId, [
                state: 'done',
                tokensIn: 48,
                tokensOut: 64,
                usageSource: Provenance.REPORTED,
                ttftMs: 310,
                durationMs: 2310,
                decodeTps: 32.0d,
                finishReason: 'stop'
            ])
            Map totals = telemetry.overallTotals()
            Assert.assertEquals(1, totals.requests)
            Assert.assertEquals(48L, totals.tokensIn)
            Assert.assertEquals(64L, totals.tokensOut)

            // 8. Local LM Studio launcher config round-trip persistence
            Map defaultCfg = providers.loadLmStudioLaunchConfig()
            Assert.assertEquals(32768, defaultCfg.contextLength)
            Map savedCfg = providers.saveLmStudioLaunchConfig([
                modelKey: 'qwen3-14b-instruct',
                contextLength: 65536,
                gpuOffload: 'max',
                parallel: 2,
                ttlSeconds: 300,
                speculativeDraftMtp: true,
                replaceLoaded: false,
                identifier: 'qwen-local',
                serverPort: 1235
            ])
            Assert.assertEquals('qwen3-14b-instruct', savedCfg.modelKey)
            Assert.assertEquals(65536, savedCfg.contextLength)
            Assert.assertEquals('max', savedCfg.gpuOffload)
            Assert.assertEquals(2, savedCfg.parallel)
            Assert.assertEquals(300, savedCfg.ttlSeconds)
            Assert.assertTrue(savedCfg.speculativeDraftMtp as boolean)
            Assert.assertFalse(savedCfg.replaceLoaded as boolean)
            Assert.assertEquals('qwen-local', savedCfg.identifier)
            Assert.assertEquals(1235, savedCfg.serverPort)
        } finally {
            tempDir.deleteDir()
        }
    }

    /**
     * Verifies SchemaMigrator refuses startup on an unrecognized higher schema_version without corrupting data.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testUnknownNewerSchemaVersionRefused() {
        File tempDir = Files.createTempDirectory('canoe-schema-guard').toFile()
        try {
            SqliteDatabase db = new SqliteDatabase(new File(tempDir, 'canoe.sqlite'))
            SchemaMigrator.migrateAndSeed(db)
            db.withTransaction { Sql sql ->
                sql.executeUpdate('UPDATE schema_meta SET schema_version = 99 WHERE singleton = 1')
            }
            boolean refused = false
            try {
                SchemaMigrator.migrateAndSeed(db)
            } catch (IllegalStateException expected) {
                refused = expected.message.contains('99')
            }
            Assert.assertTrue(refused)
        } finally {
            tempDir.deleteDir()
        }
    }
}
