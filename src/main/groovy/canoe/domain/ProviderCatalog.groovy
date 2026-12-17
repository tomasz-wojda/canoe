/*
 * File: src/main/groovy/canoe/domain/ProviderCatalog.groovy
 * Purpose: Defines the built-in LLM provider preset catalog (LM Studio, Google Gemini,
 *          OpenAI, Anthropic, Moonshot AI Kimi including kimi-k3.1-pro, DeepSeek,
 *          OpenRouter, and Custom), base-URL normalization, and chat-model filtering rules.
 */
package canoe.domain

class ProviderCatalog {
    static final List<String> PROTOCOLS = ['openai-chat', 'openai-responses', 'anthropic'].asImmutable()
    static final List<String> REASONING_FORMATS = ['auto', 'default', 'deepseek', 'effort', 'openrouter'].asImmutable()
    static final List<String> KINDS = ['local_lmstudio', 'catalog_provider', 'custom'].asImmutable()

    // Excludes embedding, reranker, whisper, and TTS artifacts from default chat model discovery
    private static final java.util.regex.Pattern NON_CHAT_MODEL_PATTERN =
        ~/(?i)(embed|rerank|(^|[\/:_-])bge-|(^|[\/:_-])e5-|whisper|(^|[\/:_-])tts)/

    private static final java.util.regex.Pattern FORBIDDEN_ENDPOINT_SUFFIX =
        ~/(?i)\/(chat\/completions|responses|messages|models)\/?$/

    static final List<Map<String, Object>> PRESETS = [
        [
            key: 'lmstudio',
            kind: 'local_lmstudio',
            name: 'LM Studio (Local)',
            baseUrl: 'http://127.0.0.1:1234/v1',
            protocol: 'openai-chat',
            reasoningFormat: 'auto',
            requiresApiKey: false,
            suggestedModels: []
        ],
        [
            key: 'lmstudio_remote',
            kind: 'custom',
            name: 'LM Studio (Remote)',
            baseUrl: 'http://192.168.1.100:1234/v1',
            protocol: 'openai-chat',
            reasoningFormat: 'auto',
            requiresApiKey: false,
            suggestedModels: []
        ],
        [
            key: 'google',
            kind: 'catalog_provider',
            name: 'Google Gemini',
            baseUrl: 'https://generativelanguage.googleapis.com/v1beta/openai',
            protocol: 'openai-chat',
            reasoningFormat: 'effort',
            requiresApiKey: true,
            suggestedModels: [
                [id: 'gemini-2.5-pro', name: 'Gemini 2.5 Pro'],
                [id: 'gemini-2.5-flash', name: 'Gemini 2.5 Flash'],
                [id: 'gemini-2.5-flash-lite', name: 'Gemini 2.5 Flash-Lite']
            ]
        ],
        [
            key: 'openai',
            kind: 'catalog_provider',
            name: 'OpenAI',
            baseUrl: 'https://api.openai.com/v1',
            protocol: 'openai-responses',
            reasoningFormat: 'effort',
            requiresApiKey: true,
            suggestedModels: [
                [id: 'gpt-4.1', name: 'GPT-4.1'],
                [id: 'gpt-4.1-mini', name: 'GPT-4.1 Mini'],
                [id: 'o3', name: 'o3'],
                [id: 'o4-mini', name: 'o4-mini']
            ]
        ],
        [
            key: 'anthropic',
            kind: 'catalog_provider',
            name: 'Anthropic',
            baseUrl: 'https://api.anthropic.com/v1',
            protocol: 'anthropic',
            reasoningFormat: 'default',
            requiresApiKey: true,
            suggestedModels: [
                [id: 'claude-sonnet-4-5', name: 'Claude Sonnet 4.5'],
                [id: 'claude-opus-4-5', name: 'Claude Opus 4.5'],
                [id: 'claude-haiku-3-5', name: 'Claude Haiku 3.5']
            ]
        ],
        [
            key: 'moonshotai',
            kind: 'catalog_provider',
            name: 'Moonshot AI · Kimi',
            baseUrl: 'https://api.moonshot.ai/v1',
            protocol: 'openai-chat',
            reasoningFormat: 'auto',
            requiresApiKey: true,
            suggestedModels: [
                [id: 'kimi-k3.1-pro', name: 'Kimi K3.1 Pro'],
                [id: 'kimi-k2-0905-preview', name: 'Kimi K2 Preview'],
                [id: 'moonshot-v1-128k', name: 'Moonshot v1 128K']
            ]
        ],
        [
            key: 'deepseek',
            kind: 'catalog_provider',
            name: 'DeepSeek',
            baseUrl: 'https://api.deepseek.com',
            protocol: 'openai-chat',
            reasoningFormat: 'deepseek',
            requiresApiKey: true,
            suggestedModels: [
                [id: 'deepseek-chat', name: 'DeepSeek Chat (V3)'],
                [id: 'deepseek-reasoner', name: 'DeepSeek Reasoner (R1)']
            ]
        ],
        [
            key: 'openrouter',
            kind: 'catalog_provider',
            name: 'OpenRouter',
            baseUrl: 'https://openrouter.ai/api/v1',
            protocol: 'openai-chat',
            reasoningFormat: 'openrouter',
            requiresApiKey: true,
            suggestedModels: [
                [id: 'moonshotai/kimi-k3.1-pro', name: 'Kimi K3.1 Pro (OpenRouter)'],
                [id: 'anthropic/claude-sonnet-4-5', name: 'Claude Sonnet 4.5 (OpenRouter)'],
                [id: 'openai/gpt-4.1', name: 'GPT-4.1 (OpenRouter)']
            ]
        ],
        [
            key: 'custom',
            kind: 'custom',
            name: 'Custom OpenAI-Compatible',
            baseUrl: 'http://127.0.0.1:11434/v1',
            protocol: 'openai-chat',
            reasoningFormat: 'auto',
            requiresApiKey: false,
            suggestedModels: []
        ]
    ].asImmutable()

    /**
     * Looks up a built-in provider preset Map by preset key.
     * Inputs: key (String preset identifier such as 'moonshotai' or 'google').
     * Output: Map preset entry, or null when key is unknown.
     */
    static Map<String, Object> findPreset(String key) {
        if (!key) {
            return null
        }
        String clean = key.trim().toLowerCase(Locale.ROOT)
        return PRESETS.find { Map<String, Object> p -> p.key == clean }
    }

    /**
     * Validates and normalizes an HTTP/HTTPS API base URL, rejecting credentials, queries,
     * fragments, and endpoint suffixes (/chat/completions, /responses, /messages, /models).
     * Inputs: rawUrl (String user-entered base URL).
     * Output: Normalized base URL string without trailing slash; throws ValidationException on failure.
     */
    static String normalizeBaseUrl(String rawUrl) {
        String candidate = (rawUrl ?: '').trim()
        if (!candidate || candidate.length() > 2048) {
            throw new ValidationException('Enter a valid http:// or https:// API base URL.')
        }
        URI uri
        try {
            // URI.create / new URI(String) parses RFC-2396 components and throws URISyntaxException on malformed text
            uri = new URI(candidate)
        } catch (URISyntaxException ignored) {
            throw new ValidationException('Enter a valid http:// or https:// API base URL.')
        }
        String scheme = uri.scheme?.toLowerCase(Locale.ROOT)
        if (!(scheme in ['http', 'https']) || !uri.host) {
            throw new ValidationException('Base URL must start with http:// or https:// and include a host.')
        }
        if (uri.userInfo || uri.rawQuery || uri.rawFragment) {
            throw new ValidationException('Base URL must not include embedded credentials, query parameters, or fragments.')
        }
        String path = uri.path ?: ''
        if (FORBIDDEN_ENDPOINT_SUFFIX.matcher(path).find()) {
            throw new ValidationException('Enter the API base prefix only (for example .../v1), without /chat/completions, /responses, /messages, or /models.')
        }
        return candidate.replaceAll(/\/+$/, '')
    }

    /**
     * Checks whether a discovered model ID corresponds to a conversational/text LLM rather than an embedding or audio model.
     * Inputs: modelId (String model identifier).
     * Output: boolean true if suitable for chat completion; false if embedding/rerank/audio/empty.
     */
    static boolean isChatCapableModelId(String modelId) {
        if (!modelId || modelId.trim().isEmpty()) {
            return false
        }
        return !NON_CHAT_MODEL_PATTERN.matcher(modelId.trim()).find()
    }
}
