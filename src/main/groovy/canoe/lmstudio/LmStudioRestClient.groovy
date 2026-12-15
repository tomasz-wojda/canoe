/*
 * File: src/main/groovy/canoe/lmstudio/LmStudioRestClient.groovy
 * Purpose: Queries LM Studio's native /api/v0/models and OpenAI-compatible /v1/models HTTP
 *          endpoints to inspect live server reachability, architecture, quantization,
 *          context limits, and loaded model state.
 */
package canoe.lmstudio

import canoe.domain.ProviderCatalog
import canoe.providers.LlmHttpClient
import java.net.URI
import java.time.Duration

class LmStudioRestClient {
    private final LlmHttpClient httpClient

    /**
     * Initializes LmStudioRestClient sharing the application's LlmHttpClient.
     * Inputs: httpClient (LlmHttpClient).
     * Output: LmStudioRestClient.
     */
    LmStudioRestClient(LlmHttpClient httpClient = new LlmHttpClient(2)) {
        this.httpClient = httpClient
    }

    /**
     * Probes an LM Studio baseUrl (e.g., http://127.0.0.1:1234/v1) for native /api/v0/models
     * metadata, falling back gracefully to /v1/models when /api/v0/models is unavailable.
     * Inputs: baseUrl (String normalized /v1 URL), apiKey (String optional bearer key).
     * Output: Map with reachable (boolean), models (List<Map>), loadedModels (List<Map>).
     */
    Map<String, Object> inspectServerModels(String baseUrl, String apiKey = '') {
        String cleanBase = (baseUrl ?: 'http://127.0.0.1:1234/v1').replaceAll(/\/+$/, '')
        String rootHost = cleanBase.replaceFirst(/\/v1$/, '')
        Map<String, String> headers = [:]
        if (apiKey?.trim()) {
            headers['Authorization'] = "Bearer ${apiKey.trim()}"
        }

        // 1. Try LM Studio native REST v0 (/api/v0/models) for rich quant/arch/state metadata
        try {
            URI v0Uri = URI.create("${rootHost}/api/v0/models")
            // LlmHttpClient.sendJsonGet performs bounded GET without redirects
            Object parsed = httpClient.sendJsonGet(v0Uri, headers, Duration.ofMillis(1800))
            if (parsed instanceof Map && parsed.data instanceof List) {
                List<Map<String, Object>> normalized = normalizeV0Models((List) parsed.data)
                return [
                    reachable: true,
                    models: normalized,
                    loadedModels: normalized.findAll { Map m -> m.state == 'loaded' }
                ]
            }
        } catch (Exception ignored) {
            // Fall through to standard /v1/models
        }

        // 2. Fallback to standard OpenAI-compatible /v1/models
        try {
            URI v1Uri = URI.create("${cleanBase}/models")
            Object parsed = httpClient.sendJsonGet(v1Uri, headers, Duration.ofMillis(1800))
            if (parsed instanceof Map && parsed.data instanceof List) {
                List<Map<String, Object>> normalized = []
                for (Object item : (List) parsed.data) {
                    if (!(item instanceof Map)) {
                        continue
                    }
                    String id = (((Map) item).id ?: '').toString().trim()
                    // ProviderCatalog.isChatCapableModelId filters out non-chat embedding models
                    if (!ProviderCatalog.isChatCapableModelId(id)) {
                        continue
                    }
                    normalized << [
                        id: id,
                        name: id,
                        state: 'loaded',
                        arch: null,
                        quantization: null,
                        maxContextLength: null,
                        loadedContextLength: null
                    ]
                }
                return [
                    reachable: true,
                    models: normalized,
                    loadedModels: normalized
                ]
            }
        } catch (Exception ignored) {
        }

        return [
            reachable: false,
            models: [],
            loadedModels: []
        ]
    }

    /**
     * Maps LM Studio /api/v0/models items into uniform chat-capable model metadata records.
     * Inputs: rawItems (List).
     * Output: List<Map<String, Object>>.
     */
    private static List<Map<String, Object>> normalizeV0Models(List rawItems) {
        List<Map<String, Object>> out = []
        for (Object item : rawItems) {
            if (!(item instanceof Map)) {
                continue
            }
            Map m = (Map) item
            String type = (m.type ?: 'llm').toString().toLowerCase(Locale.ROOT)
            String id = (m.id ?: '').toString().trim()
            if (type in ['embeddings', 'embedding'] || !ProviderCatalog.isChatCapableModelId(id)) {
                continue
            }
            out << [
                id: id,
                name: id,
                state: (m.state ?: 'unknown').toString(),
                arch: m.arch?.toString(),
                quantization: m.quantization?.toString(),
                maxContextLength: (m.max_context_length instanceof Number) ? ((Number) m.max_context_length).intValue() : null,
                loadedContextLength: (m.loaded_context_length instanceof Number) ? ((Number) m.loaded_context_length).intValue() : null
            ]
        }
        return out
    }
}
