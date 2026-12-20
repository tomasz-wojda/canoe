/*
 * File: src/main/groovy/canoe/providers/OpenAiChatAdapter.groovy
 * Purpose: Implements the 'openai-chat' discovery and streaming protocol for LM Studio,
 *          Google Gemini, Moonshot AI Kimi (including kimi-k3.1-pro), DeepSeek (thinking /
 *          reasoning_content), OpenRouter, and custom OpenAI-compatible servers.
 */
package canoe.providers

import canoe.domain.LlmStreamFrame
import canoe.domain.ProviderCatalog
import canoe.domain.ProviderConnection
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.InputStream
import java.net.URI
import java.net.http.HttpResponse

class OpenAiChatAdapter {
    private static final Set<String> USAGE_OPTION_PROVIDERS = [
        'lmstudio', 'openai', 'google', 'moonshotai', 'deepseek', 'openrouter'
    ].asImmutable() as Set<String>

    private final LlmHttpClient httpClient

    /**
     * Initializes OpenAiChatAdapter over the shared LlmHttpClient.
     * Inputs: httpClient (LlmHttpClient).
     * Output: OpenAiChatAdapter.
     */
    OpenAiChatAdapter(LlmHttpClient httpClient) {
        this.httpClient = httpClient
    }

    /**
     * Discovers chat-capable models via GET {baseUrl}/models.
     * Inputs: conn (ProviderConnection), apiKey (String nullable bearer secret).
     * Output: List<Map<String, Object>> normalized discovered models.
     */
    List<Map<String, Object>> discoverModels(ProviderConnection conn, String apiKey) {
        URI uri = URI.create("${conn.baseUrl}/models")
        // LlmHttpClient.sendJsonGet executes GET with Redirect.NEVER and returns parsed JSON
        Object parsed = httpClient.sendJsonGet(uri, buildHeaders(apiKey))
        List rawRows = (parsed instanceof Map && parsed.data instanceof List)
            ? (List) parsed.data
            : (parsed instanceof List ? (List) parsed : [])

        List<Map<String, Object>> discovered = []
        for (Object item : rawRows) {
            if (!(item instanceof Map)) {
                continue
            }
            Map m = (Map) item
            String id = (m.id ?: '').toString().trim()
            // ProviderCatalog.isChatCapableModelId filters out embedding, reranker, whisper, and TTS models
            if (!ProviderCatalog.isChatCapableModelId(id)) {
                continue
            }
            discovered << [
                id: id,
                name: (m.display_name ?: m.name ?: id).toString().trim() ?: id,
                contextMax: parsePositiveInt(m.context_length ?: m.max_context_length ?: m.context_window),
                maxOutput: parsePositiveInt(m.max_output_tokens ?: m.max_completion_tokens),
                source: 'discovered'
            ]
        }
        return discovered.sort { Map a, Map b -> a.name.toString() <=> b.name.toString() }
    }

    /**
     * Streams a chat completion via POST {baseUrl}/chat/completions and emits LlmStreamFrame events.
     * Automatically retries without stream_options if a strict custom OpenAI-compatible server returns HTTP 400.
     * Inputs: conn (ProviderConnection), apiKey (String), request (Map with modelId, systemPrompt, history,
     *         userMessage, temperature, topP, maxOutputTokens, thinkingEffort), cancelled (StreamControl), onFrame (Closure).
     * Output: void.
     */
    void streamChat(
        ProviderConnection conn,
        String apiKey,
        Map request,
        StreamControl cancelled,
        Closure onFrame
    ) {
        boolean includeUsage = (conn.providerKey != null && USAGE_OPTION_PROVIDERS.contains(conn.providerKey)) ||
            conn.kind == 'local_lmstudio'
        URI uri = URI.create("${conn.baseUrl}/chat/completions")
        Map<String, String> headers = buildHeaders(apiKey)

        HttpResponse<InputStream> response
        try {
            Map payload = buildPayload(conn, request, includeUsage)
            // JsonOutput.toJson serializes request Map into UTF-8 JSON
            response = httpClient.openSsePost(uri, headers, JsonOutput.toJson(payload), cancelled)
        } catch (LlmHttpClient.ProviderHttpException err) {
            if (err.httpStatus == 400 && includeUsage) {
                // Retry once without stream_options for older/strict custom OpenAI-compatible servers
                Map retryPayload = buildPayload(conn, request, false)
                response = httpClient.openSsePost(uri, headers, JsonOutput.toJson(retryPayload), cancelled)
            } else {
                throw err
            }
        }

        onFrame.call(new LlmStreamFrame(kind: LlmStreamFrame.START))
        JsonSlurper slurper = new JsonSlurper()
        Integer tokensIn = null
        Integer tokensOut = null
        Integer cachedTokens = null
        Double prefillTps = null
        Double decodeTps = null
        String finishReason = null

        // SseLineReader.readEvents reads SSE data frames up to 4 MiB and closes stream when cancelled
        boolean terminal = SseLineReader.readEvents(response.body(), cancelled) { String eventType, String rawData ->
            String trimmed = (rawData ?: '').trim()
            if (!trimmed) {
                return
            }
            if (trimmed == '[DONE]') {
                return true
            }
            Object parsedObj
            try {
                parsedObj = slurper.parseText(trimmed)
            } catch (Exception ignored) {
                throw SseLineReader.incomplete()
            }
            if (!(parsedObj instanceof Map)) throw SseLineReader.incomplete()
            Map data = (Map) parsedObj
            if (data.error) {
                String msg = (data.error instanceof Map ? data.error.message : data.error)?.toString()
                throw new LlmHttpClient.ProviderHttpException(500, 'upstream_error', 'The model API reported an error during generation.')
            }

            if (data.timings instanceof Map) {
                Map t = (Map) data.timings
                if (t.prompt_per_second instanceof Number) {
                    prefillTps = Math.round(((t.prompt_per_second as double) * 10.0d)) / 10.0d
                }
                if (t.predicted_per_second instanceof Number) {
                    decodeTps = Math.round(((t.predicted_per_second as double) * 10.0d)) / 10.0d
                }
            }

            if (data.usage instanceof Map) {
                Map u = (Map) data.usage
                tokensIn = parsePositiveInt(u.prompt_tokens) ?: tokensIn
                tokensOut = parsePositiveInt(u.completion_tokens) ?: tokensOut
                if (u.prompt_tokens_details instanceof Map) {
                    cachedTokens = parsePositiveInt(((Map) u.prompt_tokens_details).cached_tokens) ?: cachedTokens
                }
            }

            if (data.choices instanceof List && !((List) data.choices).isEmpty()) {
                Object c0 = ((List) data.choices)[0]
                if (c0 instanceof Map) {
                    Map choice = (Map) c0
                    if (choice.finish_reason) {
                        finishReason = choice.finish_reason.toString()
                    }
                    if (choice.delta instanceof Map) {
                        Map delta = (Map) choice.delta
                        String reasoningChunk = (delta.reasoning_content ?: delta.reasoning ?: '').toString()
                        if (!reasoningChunk.isEmpty()) {
                            // LlmStreamFrame.textFrame creates a typed REASONING delta frame
                            onFrame.call(LlmStreamFrame.textFrame(LlmStreamFrame.REASONING, reasoningChunk))
                        }
                        String contentChunk = (delta.content ?: delta.refusal ?: '').toString()
                        if (!contentChunk.isEmpty()) {
                            onFrame.call(LlmStreamFrame.textFrame(LlmStreamFrame.DELTA, contentChunk))
                        }
                    }
                }
            }
            return false
        }

        // Some compatible servers end after finish_reason without a separate sentinel.
        if (!cancelled.get() && !terminal && !finishReason) throw SseLineReader.incomplete()
        if (cancelled.get()) {
            onFrame.call(new LlmStreamFrame(
                kind: LlmStreamFrame.DONE,
                tokensIn: tokensIn,
                tokensOut: tokensOut,
                cachedTokens: cachedTokens,
                prefillTps: prefillTps,
                decodeTps: decodeTps,
                finishReason: 'cancelled'
            ))
            return
        }

        onFrame.call(new LlmStreamFrame(
            kind: LlmStreamFrame.DONE,
            tokensIn: tokensIn,
            tokensOut: tokensOut,
            cachedTokens: cachedTokens,
            prefillTps: prefillTps,
            decodeTps: decodeTps,
            finishReason: finishReason ?: 'stop'
        ))
    }

    /**
     * Builds the JSON-serializable Map payload for OpenAI Chat Completions, including reasoning flags.
     * Inputs: conn (ProviderConnection), request (Map), includeUsage (boolean).
     * Output: Map<String, Object>.
     */
    private static Map<String, Object> buildPayload(ProviderConnection conn, Map request, boolean includeUsage) {
        List<Map<String, Object>> messages = []
        String sys = (request.systemPrompt ?: '').toString().trim()
        if (!sys.isEmpty()) {
            messages << [role: 'system', content: sys]
        }
        List<Map> history = (request.history instanceof List) ? ((List<Map>) request.history).takeRight(40) : []
        for (Map h : history) {
            String role = h.role?.toString()
            if (role in ['user', 'assistant'] && h.content != null) {
                messages << [role: role, content: h.content.toString()]
            }
        }
        messages << [role: 'user', content: (request.userMessage ?: '').toString()]

        Map<String, Object> payload = [
            model: (request.modelId ?: 'local').toString(),
            messages: messages,
            stream: true
        ]
        if (includeUsage) {
            payload.stream_options = [include_usage: true]
        }
        if (request.temperature != null) {
            payload.temperature = request.temperature as double
        }
        if (request.topP != null) {
            payload.top_p = request.topP as double
        }
        if (request.maxOutputTokens != null) {
            payload.max_tokens = request.maxOutputTokens as int
        }

        String effort = (request.thinkingEffort ?: 'auto').toString().toLowerCase(Locale.ROOT)
        String format = (conn.reasoningFormat ?: 'auto').toLowerCase(Locale.ROOT)
        if (format == 'auto' && conn.providerKey == 'deepseek') {
            format = 'deepseek'
        }
        if (effort in ['off', 'low', 'medium', 'high']) {
            if (format == 'deepseek') {
                payload.thinking = [type: (effort == 'off' ? 'disabled' : 'enabled')]
            } else if (format == 'openrouter' && effort != 'off') {
                payload.reasoning = [effort: effort]
            } else if (format == 'effort' && effort != 'off') {
                payload.reasoning_effort = effort
            }
        }
        return payload
    }

    /**
     * Builds HTTP request headers including optional Authorization Bearer credentials.
     * Inputs: apiKey (String nullable).
     * Output: Map<String, String>.
     */
    private static Map<String, String> buildHeaders(String apiKey) {
        Map<String, String> headers = ['Content-Type': 'application/json']
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            headers['Authorization'] = "Bearer ${apiKey.trim()}"
        }
        return headers
    }

    /**
     * Parses a non-negative integer from numeric or string JSON values.
     * Inputs: val (Object).
     * Output: Integer or null.
     */
    private static Integer parsePositiveInt(Object val) {
        if (val instanceof Number) {
            int n = ((Number) val).intValue()
            return n >= 0 ? n : null
        }
        if (val != null && val.toString().isInteger()) {
            int n = Integer.parseInt(val.toString())
            return n >= 0 ? n : null
        }
        return null
    }
}
