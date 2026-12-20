/*
 * File: src/main/groovy/canoe/service/ProviderService.groovy
 * Purpose: Manages local and cloud LLM provider connections (LM Studio, Google Gemini,
 *          OpenAI, Anthropic, Moonshot AI Kimi including kimi-k3.1-pro, DeepSeek,
 *          OpenRouter, and Custom), live /models discovery, SSRF-safe API key updates
 *          in SecretVault, and aggregated selectable model lists for Chat.
 */
package canoe.service

import canoe.db.AuditRepository
import canoe.db.ProviderRepository
import canoe.domain.Ids
import canoe.domain.ProviderCatalog
import canoe.domain.ProviderConnection
import canoe.domain.ValidationException
import canoe.providers.ProviderGateway
import canoe.secrets.SecretVault

class ProviderService {
    private final ProviderRepository providerRepo
    private final SecretVault secretVault
    private final ProviderGateway gateway
    private final AuditRepository auditRepo

    /**
     * Constructs ProviderService over ProviderRepository, SecretVault, ProviderGateway, and AuditRepository.
     * Inputs: providerRepo (ProviderRepository), secretVault (SecretVault),
     *         gateway (ProviderGateway), auditRepo (AuditRepository).
     * Output: ProviderService.
     */
    ProviderService(
        ProviderRepository providerRepo,
        SecretVault secretVault,
        ProviderGateway gateway,
        AuditRepository auditRepo
    ) {
        this.providerRepo = providerRepo
        this.secretVault = secretVault
        this.gateway = gateway
        this.auditRepo = auditRepo
    }

    /**
     * Lists all configured ProviderConnections with boolean apiKeySet flags (never raw keys).
     * Inputs: none.
     * Output: List<ProviderConnection>.
     */
    List<ProviderConnection> listConnections() {
        return providerRepo.listAll(secretVault)
    }

    /**
     * Finds one ProviderConnection by ID.
     * Inputs: id (String).
     * Output: ProviderConnection or null.
     */
    ProviderConnection findConnection(String id) {
        return providerRepo.findById(id, secretVault)
    }

    /**
     * Returns the built-in catalog presets for Tab 3 (Models & Providers).
     * Inputs: none.
     * Output: List<Map<String, Object>>.
     */
    List<Map<String, Object>> presets() {
        return ProviderCatalog.PRESETS
    }

    /**
     * Builds a flat list of selectable chat models across all enabled ProviderConnections,
     * optionally merging currently loaded LM Studio runtime models so local models are selectable immediately.
     * Inputs: liveLmStudioModels (List<Map> optional loaded models from LmStudioLifecycleService).
     * Output: List<Map<String, Object>> model options with composite 'ref' ('<connId>::<modelId>').
     */
    List<Map<String, Object>> listSelectableModels(List<Map> liveLmStudioModels = []) {
        return modelsForConnections(listConnections().findAll { it.enabled }, liveLmStudioModels)
    }

    // Render and submit against the same selection rules and provider snapshot.
    static List<Map<String, Object>> modelsForConnections(List<ProviderConnection> connections, List<Map> liveLmStudioModels) {
        List<Map<String, Object>> options = []
        Set<String> seenRefs = new HashSet<>()

        for (ProviderConnection conn : connections) {
            if (conn.id == 'conn_lmstudio' && conn.kind == 'local_lmstudio' && liveLmStudioModels) {
                for (Map live : liveLmStudioModels) {
                    String mid = (live.identifier ?: live.id ?: live.modelKey ?: '').toString().trim()
                    if (!mid || conn.models?.any { it.id == mid && it.enabled == false }) {
                        continue
                    }
                    String ref = "${conn.id}::${mid}"
                    if (seenRefs.add(ref)) {
                        options << [
                            ref: ref,
                            connectionId: conn.id,
                            providerName: conn.name,
                            modelId: mid,
                            displayName: "${mid} (${conn.name} · loaded)",
                            contextMax: live.contextLength ?: live.loadedContextLength ?: live.maxContextLength
                        ]
                    }
                }
            }
            for (Map m : (conn.models ?: [])) {
                if (m.enabled == false) {
                    continue
                }
                String mid = m.id?.toString()
                if (!mid) {
                    continue
                }
                String ref = "${conn.id}::${mid}"
                if (seenRefs.add(ref)) {
                    options << [
                        ref: ref,
                        connectionId: conn.id,
                        providerName: conn.name,
                        modelId: mid,
                        displayName: "${m.name ?: mid} (${conn.name})",
                        contextMax: m.contextMax
                    ]
                }
            }
        }
        return options
    }

    /**
     * Discovers live models from an unsaved or existing connection draft via ProviderGateway.
     * Reuses the saved SecretVault key only when editing an existing connection whose baseUrl and protocol did not change.
     * Inputs: draft (Map with id?, kind, providerKey?, baseUrl, protocol, apiKey?).
     * Output: List<Map<String, Object>> discovered models.
     */
    List<Map<String, Object>> discoverModelsForDraft(Map draft) {
        // ProviderCatalog.normalizeBaseUrl validates URL syntax and strips trailing slashes
        String baseUrl = ProviderCatalog.normalizeBaseUrl(draft.baseUrl?.toString())
        String protocol = (draft.protocol ?: 'openai-chat').toString().trim()
        String draftId = draft.id?.toString()?.trim()
        String submittedKey = (draft.apiKey ?: '').toString().trim()
        String effectiveKey = resolveEffectiveKeyForDraft(draftId, baseUrl, protocol, submittedKey, false)

        ProviderConnection tempConn = new ProviderConnection(
            id: draftId ?: 'conn_draft',
            kind: (draft.kind ?: 'catalog_provider').toString(),
            providerKey: draft.providerKey?.toString(),
            name: (draft.name ?: 'Draft').toString(),
            baseUrl: baseUrl,
            protocol: protocol
        )
        // ProviderGateway.discoverModels dispatches GET /models according to protocol
        return gateway.discoverModels(tempConn, effectiveKey)
    }

    /**
     * Saves a new or edited ProviderConnection and updates SecretVault atomically while enforcing
     * Strata's destination-change key invalidation rule (preventing SSRF credential theft).
     * Inputs: form (Map connection fields, apiKey, clearKey, models, expectedRevision).
     * Output: Saved ProviderConnection.
     */
    synchronized ProviderConnection saveConnection(Map form) {
        String existingId = form.id?.toString()?.trim() ?: null
        // Ids.newId('conn') generates a conn_<12hex> identifier when creating a new connection
        String targetId = existingId ?: Ids.newId('conn')
        String kind = (form.kind ?: 'catalog_provider').toString().trim()
        String providerKey = form.providerKey?.toString()?.trim() ?: null
        Map preset = providerKey ? ProviderCatalog.findPreset(providerKey) : null

        String name = (form.name ?: preset?.name ?: '').toString().trim()
        String baseUrl = ProviderCatalog.normalizeBaseUrl((form.baseUrl ?: preset?.baseUrl ?: '').toString())
        String protocol = (form.protocol ?: preset?.protocol ?: 'openai-chat').toString().trim()
        String reasoningFormat = (form.reasoningFormat ?: preset?.reasoningFormat ?: 'auto').toString().trim()
        boolean clearKey = Boolean.TRUE == form.clearKey || form.clearKey?.toString() == '1'
        String submittedKey = (form.apiKey ?: '').toString().trim()

        String effectiveKey = resolveEffectiveKeyForDraft(existingId, baseUrl, protocol, submittedKey, clearKey)
        if (kind == 'catalog_provider' && (preset?.requiresApiKey != false) && effectiveKey.isEmpty()) {
            throw new ValidationException("Enter an API key for ${name ?: 'this provider'}.")
        }

        List<Map> models = (form.models instanceof List) ? (List<Map>) form.models : []
        Integer expectedRev = (form.ifRevision != null && form.ifRevision.toString().isInteger())
            ? Integer.parseInt(form.ifRevision.toString())
            : null

        ProviderConnection previous = findConnection(existingId)
        if (existingId && !previous) throw new ValidationException('Provider connection not found.')

        // Stage a fresh entry before publishing its reference. A crash can leave an
        // unreachable entry, but cannot associate a key with the wrong destination.
        String ref = effectiveKey ? previous?.credentialRef : null
        if (effectiveKey && (submittedKey || !ref)) {
            ref = 'key_' + UUID.randomUUID().toString()
            secretVault.putKey(ref, effectiveKey)
        }
        ProviderConnection saved
        try {
            saved = providerRepo.saveConnection([
                id: targetId, kind: kind, providerKey: providerKey, name: name,
                baseUrl: baseUrl, protocol: protocol, reasoningFormat: reasoningFormat,
                credentialRef: ref, enabled: form.enabled == null ? true : (form.enabled as boolean)
            ], models, expectedRev, secretVault)
        } finally {
            // Re-read the committed pointer even if the post-commit read failed.
            String committed = findConnection(targetId)?.credentialRef
            if (ref && ref != committed) secretVault.removeKey(ref)
            if (previous?.credentialRef && previous.credentialRef != committed) {
                secretVault.removeKey(previous.credentialRef)
            }
        }

        auditRepo?.append('provider.save', saved.id, true, "Saved connection '${saved.name}' (${saved.protocol}, ${saved.models.size()} models)")
        return saved
    }

    /**
     * Runs a live health check on a saved ProviderConnection and persists the sanitized status.
     * Inputs: connectionId (String).
     * Output: Map health result (ok, status, message, modelCount).
     */
    Map<String, Object> testSavedConnection(String connectionId) {
        ProviderConnection conn = findConnection(connectionId)
        if (conn == null) {
            throw new ValidationException('Provider connection not found.')
        }
        String key = secretVault.getKey(conn.credentialRef)
        Map<String, Object> result = gateway.testConnection(conn, key)
        providerRepo.updateHealth(conn.id, result.status.toString(), result.message.toString())
        if (result.ok && conn.kind == 'local_lmstudio' && result.models instanceof List && !((List) result.models).isEmpty()) {
            providerRepo.replaceDiscoveredModels(conn.id, (List<Map>) result.models)
        }
        auditRepo?.append('provider.test', conn.id, result.ok as boolean, result.message.toString())
        return result
    }

    /**
     * Deletes a non-seeded ProviderConnection and purges its API key from SecretVault.
     * Inputs: connectionId (String).
     * Output: void.
     */
    synchronized void deleteConnection(String connectionId) {
        String ref = findConnection(connectionId)?.credentialRef
        providerRepo.delete(connectionId)
        secretVault.removeKey(ref)
        auditRepo?.append('provider.delete', connectionId, true, 'Removed provider connection and associated secret')
    }

    /**
     * Resolves the effective API key for an edit/discovery call, enforcing destination-match protection.
     * Inputs: existingId (String nullable), newBaseUrl (String), newProtocol (String),
     *         submittedKey (String), clearKey (boolean).
     * Output: String effective key ('' when cleared or destination changed without re-entering key).
     */
    private String resolveEffectiveKeyForDraft(
        String existingId,
        String newBaseUrl,
        String newProtocol,
        String submittedKey,
        boolean clearKey
    ) {
        if (clearKey) {
            return ''
        }
        if (submittedKey) {
            return submittedKey
        }
        if (!existingId) {
            return ''
        }
        ProviderConnection existing = providerRepo.findById(existingId, secretVault)
        if (existing == null) {
            return ''
        }
        boolean sameDestination = (existing.baseUrl == newBaseUrl) && (existing.protocol == newProtocol)
        return sameDestination ? secretVault.getKey(existing.credentialRef) : ''
    }
}
