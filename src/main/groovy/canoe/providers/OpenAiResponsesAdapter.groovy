/*
 * File: src/main/groovy/canoe/providers/OpenAiResponsesAdapter.groovy
 * Purpose: Implements the 'openai-responses' discovery (/v1/models) and streaming
 *          (/v1/responses) protocol for OpenAI flagship and reasoning models.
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

class OpenAiResponsesAdapter {
    private final LlmHttpClient httpClient

    /**
     * Initializes OpenAiResponsesAdapter over the shared LlmHttpClient.
     * Inputs: httpClient (LlmHttpClient).
     * Output: OpenAiResponsesAdapter.
     */
    OpenAiResponsesAdapter(LlmHttpClient httpClient) {
        this.httpClient = httpClient
    }

    /**
     * Discovers chat-capable models via GET {baseUrl}/models.
     * Inputs: conn (ProviderConnection), apiKey (String).
     * Output: List<Map<String, Object>> discovered models.
     */
    List<Map<String, Object>> discoverModels(ProviderConnection conn, String apiKey) {
        URI uri = URI.create("${conn.baseUrl}/models")
        // LlmHttpClient.sendJsonGet executes GET with Redirect.NEVER and returns parsed JSON
        Object parsed = httpClient.sendJsonGet(uri, buildHeaders(apiKey))
        List rows = (parsed instanceof Map && parsed.data instanceof List) ? (List) parsed.data : []
        List<Map<String, Object>> models = []
        for (Object item : rows) {
            if (!(item instanceof Map)) {
                continue
            }
            Map m = (Map) item
            String id = (m.id ?: '').toString().trim()
            // ProviderCatalog.isChatCapableModelId excludes embedding/audio/TTS model IDs
            if (!ProviderCatalog.isChatCapableModelId(id)) {
                continue
            }
            models << [
                id: id,
                name: (m.display_name ?: m.name ?: id).toString().trim() ?: id,
                contextMax: (m.context_window instanceof Number) ? ((Number) m.context_window).intValue() : null,
                maxOutput: (m.max_output_tokens instanceof Number) ? ((Number) m.max_output_tokens).intValue() : null,
                source: 'discovered'
            ]
        }
        return models.sort { Map a, Map b -> a.name.toString() <=> b.name.toString() }
    }

    /**
     * Streams a response via POST {baseUrl}/responses and emits normalized LlmStreamFrame objects.
     * Inputs: conn (ProviderConnection), apiKey (String), request (Map), cancelled (StreamControl), onFrame (Closure).
     * Output: void.
     */
    void streamChat(
        ProviderConnection conn,
        String apiKey,
        Map request,
        StreamControl cancelled,
        Closure onFrame
    ) {
        List<Map<String, Object>> inputItems = []
        List<Map> history = (request.history instanceof List) ? ((List<Map>) request.history).takeRight(40) : []
        for (Map h : history) {
            String role = h.role?.toString()
            if (role in ['user', 'assistant'] && h.content != null) {
                inputItems << [role: role, content: h.content.toString()]
            }
        }
        inputItems << [role: 'user', content: (request.userMessage ?: '').toString()]

        Map<String, Object> payload = [
            model: (request.modelId ?: 'gpt-4.1').toString(),
            input: inputItems,
            stream: true,
            store: false
        ]
        String sys = (request.systemPrompt ?: '').toString().trim()
        if (!sys.isEmpty()) {
            payload.instructions = sys
        }
        if (request.temperature != null) {
            payload.temperature = request.temperature as double
        }
        if (request.topP != null) {
            payload.top_p = request.topP as double
        }
        if (request.maxOutputTokens != null) {
            payload.max_output_tokens = request.maxOutputTokens as int
        }
        String effort = (request.thinkingEffort ?: 'auto').toString().toLowerCase(Locale.ROOT)
        if (effort in ['low', 'medium', 'high']) {
            payload.reasoning = [effort: effort]
        }

        URI uri = URI.create("${conn.baseUrl}/responses")
        // JsonOutput.toJson serializes the request Map; LlmHttpClient.openSsePost opens streaming response
        HttpResponse<InputStream> response = httpClient.openSsePost(uri, buildHeaders(apiKey), JsonOutput.toJson(payload), cancelled)

        onFrame.call(new LlmStreamFrame(kind: LlmStreamFrame.START))
        JsonSlurper slurper = new JsonSlurper()
        Integer tokensIn = null
        Integer tokensOut = null
        String finishReason = 'stop'

        // SseLineReader.readEvents parses SSE frames with a 4 MiB bound
        boolean terminal = SseLineReader.readEvents(response.body(), cancelled) { String eventType, String rawData ->
            String trimmed = (rawData ?: '').trim()
            if (!trimmed || trimmed == '[DONE]') {
                return
            }
            Object parsedObj
            try {
                parsedObj = slurper.parseText(trimmed)
            } catch (Exception ignored) {
                throw SseLineReader.incomplete()
            }
            if (!(parsedObj instanceof Map)) throw SseLineReader.incomplete()
            Map data = (Map) parsedObj
            String type = (data.type ?: eventType ?: '').toString()

            if (type in ['response.output_text.delta', 'response.refusal.delta']) {
                String chunk = (data.delta ?: '').toString()
                if (!chunk.isEmpty()) {
                    onFrame.call(LlmStreamFrame.textFrame(LlmStreamFrame.DELTA, chunk))
                }
            } else if (type == 'response.reasoning_summary_text.delta') {
                String chunk = (data.delta ?: '').toString()
                if (!chunk.isEmpty()) {
                    onFrame.call(LlmStreamFrame.textFrame(LlmStreamFrame.REASONING, chunk))
                }
            } else if (type == 'response.completed') {
                if (data.response instanceof Map && ((Map) data.response).usage instanceof Map) {
                    Map u = (Map) ((Map) data.response).usage
                    if (u.input_tokens instanceof Number) {
                        tokensIn = ((Number) u.input_tokens).intValue()
                    }
                    if (u.output_tokens instanceof Number) {
                        tokensOut = ((Number) u.output_tokens).intValue()
                    }
                }
                return true
            } else if (type == 'response.incomplete') {
                throw SseLineReader.incomplete()
            } else if (type in ['error', 'response.failed']) {
                throw new LlmHttpClient.ProviderHttpException(500, 'upstream_error', 'OpenAI Responses stream failed to complete.')
            }
            return false
        }

        if (!cancelled.get() && !terminal) throw SseLineReader.incomplete()
        if (cancelled.get()) {
            finishReason = 'cancelled'
        }
        onFrame.call(new LlmStreamFrame(
            kind: LlmStreamFrame.DONE,
            tokensIn: tokensIn,
            tokensOut: tokensOut,
            finishReason: finishReason
        ))
    }

    /**
     * Builds Authorization Bearer headers for OpenAI Responses requests.
     * Inputs: apiKey (String).
     * Output: Map<String, String>.
     */
    private static Map<String, String> buildHeaders(String apiKey) {
        Map<String, String> headers = ['Content-Type': 'application/json']
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            headers['Authorization'] = "Bearer ${apiKey.trim()}"
        }
        return headers
    }
}
