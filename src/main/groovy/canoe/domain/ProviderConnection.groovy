/*
 * File: src/main/groovy/canoe/domain/ProviderConnection.groovy
 * Purpose: Represents a non-secret LLM provider endpoint configuration and its enabled
 *          models. Carries only a boolean apiKeySet flag so raw API keys never enter views.
 */
package canoe.domain

class ProviderConnection {
    String id
    String kind = 'catalog_provider'
    String providerKey
    String name
    String baseUrl
    String protocol = 'openai-chat'
    String reasoningFormat = 'auto'
    boolean enabled = true
    String credentialRef // Opaque vault entry ID, never a secret
    boolean apiKeySet = false
    String lastCheckStatus = 'unknown'
    String lastCheckMessage = ''
    String lastCheckedAt
    int revision = 1
    String createdAt
    String updatedAt
    List<Map<String, Object>> models = []

    /**
     * Hydrates a ProviderConnection domain entity from a SQLite row Map, paired with a boolean secret-presence flag.
     * Inputs: row (Map SQLite columns), hasKey (boolean from SecretVault.hasKey), modelRows (List<Map> enabled models).
     * Output: Populated ProviderConnection instance safe for UI rendering.
     */
    static ProviderConnection fromRow(Map row, boolean hasKey, List<Map<String, Object>> modelRows = []) {
        if (row == null) {
            return null
        }
        return new ProviderConnection(
            id: row.id?.toString(),
            kind: (row.kind ?: 'catalog_provider').toString(),
            providerKey: row.provider_key?.toString(),
            name: (row.name ?: '').toString(),
            baseUrl: (row.base_url ?: '').toString(),
            protocol: (row.protocol ?: 'openai-chat').toString(),
            reasoningFormat: (row.reasoning_format ?: 'auto').toString(),
            enabled: ((row.enabled != null ? row.enabled : 1) as int) == 1,
            credentialRef: row.containsKey("credential_ref") ? row.credential_ref : null,
            apiKeySet: hasKey,
            lastCheckStatus: (row.last_check_status ?: 'unknown').toString(),
            lastCheckMessage: (row.last_check_message ?: '').toString(),
            lastCheckedAt: row.last_checked_at?.toString(),
            revision: (row.revision ?: 1) as int,
            createdAt: row.created_at?.toString(),
            updatedAt: row.updated_at?.toString(),
            models: modelRows ?: []
        )
    }
}
