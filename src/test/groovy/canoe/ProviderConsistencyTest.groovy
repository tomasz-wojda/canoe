/*
 * File: src/test/groovy/canoe/ProviderConsistencyTest.groovy
 * Purpose: Exercise provider publication, rollback and legacy vault references.
 */
package canoe

import canoe.db.ProviderRepository
import canoe.db.SchemaMigrator
import canoe.db.SqliteDatabase
import canoe.domain.ConflictException
import canoe.secrets.SecretVault
import canoe.service.ProviderService
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProviderConsistencyTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder()
    SqliteDatabase db
    File file
    SecretVault vault
    ProviderService providers
    Map draft = [kind: 'custom', name: 'Test endpoint', baseUrl: 'http://127.0.0.1:1234/v1',
                 apiKey: 'old-value', models: [[id: 'enabled'], [id: 'disabled', enabled: false]]]

    @Before
    void prepare() {
        db = new SqliteDatabase(new File(folder.root, 'test.sqlite'))
        SchemaMigrator.migrateAndSeed(db)
        file = new File(folder.root, 'vault.json')
        vault = new SecretVault(file)
        providers = new ProviderService(new ProviderRepository(db), vault, null, null)
    }

    @Test
    void discoveryPreservesManualAndDisabledSelectionsAcrossRefreshes() {
        def saved = providers.saveConnection(draft + [models: [
            [id:'manual', name:'My label'], [id:'disabled', source:'discovered', enabled:false]
        ]])
        def repo = new ProviderRepository(db)
        repo.replaceDiscoveredModels(saved.id, [[id:'manual'], [id:'disabled'], [id:'old']])
        repo.replaceDiscoveredModels(saved.id, [[id:'manual'], [id:'new']])
        repo.replaceDiscoveredModels(saved.id, [[id:'manual'], [id:'disabled'], [id:'new']])
        def models = providers.findConnection(saved.id).models
        assert models.find { it.id == 'manual' }.name == 'My label'
        assert !models.find { it.id == 'disabled' }.enabled
        assert providers.listSelectableModels()*.modelId.sort() == ['manual','new']
    }

    @Test
    void failedVaultWriteLeavesOriginalDestinationAndKey() {
        def saved = providers.saveConnection(draft)
        // Force a real filesystem error by making the parent a regular file.
        SecretVault blocked = new SecretVault(new File(file, 'blocked.json'))
        ProviderService service = new ProviderService(new ProviderRepository(db), blocked, null, null)
        try {
            service.saveConnection(draft + [id: saved.id, apiKey: 'new-value', baseUrl: 'http://localhost:9000/v1'])
            assert false : 'Expected vault I/O failure'
        } catch (IOException expected) {
            assert blocked.allSecretsForRedaction().empty
        }
        def current = providers.findConnection(saved.id)
        assert current.baseUrl == saved.baseUrl
        assert current.revision == saved.revision
        assert new SecretVault(file).getKey(current.credentialRef) == 'old-value'
    }

    @Test
    void staleRevisionDiscardsStagedEntryAndRotationRetiresOldKey() {
        def saved = providers.saveConnection(draft)
        assert providers.listSelectableModels()*.modelId == ['enabled']
        Map edit = draft + [id: saved.id, apiKey: 'new-value', baseUrl: 'http://localhost:9000/v1']
        try {
            providers.saveConnection(edit + [ifRevision: 99])
            assert false : 'Expected stale edit rejection'
        } catch (ConflictException expected) {
            assert new SecretVault(file).allSecretsForRedaction() == ['old-value']
            assert providers.findConnection(saved.id).baseUrl == saved.baseUrl
        }
        def changed = providers.saveConnection(edit + [ifRevision: saved.revision])
        assert changed.credentialRef != saved.credentialRef
        assert !vault.hasKey(saved.credentialRef)
        assert new SecretVault(file).getKey(changed.credentialRef) == 'new-value'
        assert providers.saveConnection(edit + [apiKey: '']).apiKeySet
        assert !providers.saveConnection(edit + [apiKey: '', protocol: 'anthropic']).apiKeySet
        assert new SecretVault(file).allSecretsForRedaction().empty
    }

    @Test
    void migratesVersionOneWithoutCopyingOrRewritingLegacySecret() {
        vault.putKey('conn_lmstudio', 'legacy-value')
        db.withTransaction { sql ->
            sql.execute('ALTER TABLE provider_connections DROP COLUMN credential_ref')
            sql.executeUpdate('UPDATE schema_meta SET schema_version = 1')
        }
        SchemaMigrator.migrateAndSeed(db)
        SchemaMigrator.migrateAndSeed(db)
        def local = providers.findConnection('conn_lmstudio')
        assert local.apiKeySet
        assert vault.getKey(local.credentialRef) == 'legacy-value'
        assert db.withSql { it.firstRow('SELECT schema_version FROM schema_meta').schema_version } == 2
        assert !providers.saveConnection([id: local.id, kind: local.kind, name: local.name,
            baseUrl: 'http://localhost:1234/v1']).apiKeySet
        assert new SecretVault(file).allSecretsForRedaction().empty
    }
}
