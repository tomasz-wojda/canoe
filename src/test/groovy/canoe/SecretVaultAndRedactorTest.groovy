/*
 * File: src/test/groovy/canoe/SecretVaultAndRedactorTest.groovy
 * Purpose: Verifies atomic secret persistence, reload integrity, newline/injection rejection,
 *          boolean-only ProviderConnection exposure, and Redactor credential scrubbing.
 */
package canoe

import canoe.domain.Ids
import canoe.domain.ProviderCatalog
import canoe.domain.ProviderConnection
import canoe.domain.ValidationException
import canoe.secrets.Redactor
import canoe.secrets.SecretVault
import java.nio.file.Files
import org.junit.Assert
import org.junit.Test

class SecretVaultAndRedactorTest {

    /**
     * Verifies SecretVault persists keys across instances, deletes cleanly, rejects CRLF header injection,
     * and keeps raw secrets out of ProviderConnection domain projections.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testSecretVaultLifecycleAndIsolation() {
        // Files.createTempDirectory creates an isolated scratch folder in OS temp storage
        File tempDir = Files.createTempDirectory('canoe-vault-test').toFile()
        try {
            File vaultFile = new File(tempDir, 'secrets/providers.secrets.json')
            SecretVault vault = new SecretVault(vaultFile)

            String connId = 'conn_moonshot01'
            Assert.assertFalse(vault.hasKey(connId))
            Assert.assertEquals('', vault.getKey(connId))

            vault.putKey(connId, 'sk-kimi-secret-key-998877')
            Assert.assertTrue(vault.hasKey(connId))
            Assert.assertEquals('sk-kimi-secret-key-998877', vault.getKey(connId))
            Assert.assertTrue(vaultFile.isFile())

            // Reload a fresh SecretVault instance from disk to verify atomic persistence
            SecretVault reloaded = new SecretVault(vaultFile)
            Assert.assertTrue(reloaded.hasKey(connId))
            Assert.assertEquals('sk-kimi-secret-key-998877', reloaded.getKey(connId))

            // Verify ProviderConnection domain hydration exposes only apiKeySet boolean, never the raw key
            ProviderConnection conn = ProviderConnection.fromRow([
                id: connId,
                kind: 'catalog_provider',
                provider_key: 'moonshotai',
                name: 'Moonshot Kimi',
                base_url: 'https://api.moonshot.ai/v1',
                protocol: 'openai-chat'
            ], reloaded.hasKey(connId), [[id: 'kimi-k3.1-pro', name: 'Kimi K3.1 Pro']])
            Assert.assertTrue(conn.apiKeySet)
            Assert.assertFalse(conn.dump().contains('sk-kimi-secret-key-998877'))

            // Reject newline header injection in API keys
            boolean rejectedNewline = false
            try {
                reloaded.putKey(connId, "bad-key\r\nX-Injected: 1")
            } catch (ValidationException expected) {
                rejectedNewline = true
            }
            Assert.assertTrue(rejectedNewline)

            reloaded.removeKey(connId)
            Assert.assertFalse(reloaded.hasKey(connId))
        } finally {
            tempDir.deleteDir()
        }
    }

    /**
     * Verifies Redactor scrubs exact stored secrets, Bearer tokens, x-api-key headers, and vendor prefixes,
     * and checks ProviderCatalog URL normalization and ID rules.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testRedactorAndCatalogValidation() {
        String customSecret = 'myCustomTopSecretToken42'
        String dirty = "Auth failed: Authorization: Bearer abcdef123456789, x-api-key: anthropic987654321, key=${customSecret}, raw=sk-proj1234567890abcdef"
        // Redactor.redact scrubs known secrets and common auth header formats
        String scrubbed = Redactor.redact(dirty, [customSecret])

        Assert.assertFalse(scrubbed.contains(customSecret))
        Assert.assertFalse(scrubbed.contains('abcdef123456789'))
        Assert.assertFalse(scrubbed.contains('anthropic987654321'))
        Assert.assertFalse(scrubbed.contains('sk-proj1234567890abcdef'))
        Assert.assertTrue(scrubbed.contains('[REDACTED]'))

        // ProviderCatalog.normalizeBaseUrl strips trailing slashes and rejects endpoint suffixes
        Assert.assertEquals('https://api.moonshot.ai/v1', ProviderCatalog.normalizeBaseUrl('https://api.moonshot.ai/v1///'))
        boolean rejectedEndpoint = false
        try {
            ProviderCatalog.normalizeBaseUrl('https://api.openai.com/v1/chat/completions')
        } catch (ValidationException expected) {
            rejectedEndpoint = true
        }
        Assert.assertTrue(rejectedEndpoint)

        // Ids.isValidModelKey blocks option injection starting with '-'
        Assert.assertTrue(Ids.isValidModelKey('kimi-k3.1-pro'))
        Assert.assertFalse(Ids.isValidModelKey('--gpu=max'))
    }
}
