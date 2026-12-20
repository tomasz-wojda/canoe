/*
 * File: src/main/groovy/canoe/providers/AnthropicMessagesAdapter.groovy
 * Purpose: Implements the 'anthropic' cursor-paginated model discovery (/v1/models) and
 *          streaming messages (/v1/messages) protocol including extended thinking deltas.
 */
package canoe.providers

import canoe.domain.LlmStreamFrame
import canoe.domain.ProviderConnection
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets

class AnthropicMessagesAdapter {
    static final String ANTHROPIC_VERSION = '2023-06-01'

    private final LlmHttpClient httpClient

    /**
     * Initializes AnthropicMessagesAdapter over the shared LlmHttpClient.
     * Inputs: httpClient (LlmHttpClient).
     * Output: AnthropicMessagesAdapter.
     */
    AnthropicMessagesAdapter(LlmHttpClient httpClient) {
        this.httpClient = httpClient
    }

    /**
     * Discovers Claude models via cursor-paginated GET {baseUrl}/models?limit=100&after_id=... (up to 20 pages).
     * Inputs: conn (ProviderConnection), apiKey (String).
     * Output: List<Map<String, Object>> discovered models.
     */
    List<Map<String, Object>> discoverModels(ProviderConnection conn, String apiKey) {
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>()
        String afterId = null
        Map<String, String> headers = buildHeaders(apiKey)

        for (int page = 0; page < 20; page++) {
            String suffix = 'models?limit=100'
            if (afterId) {
                // URLEncoder.encode ensures cursor IDs with special characters form a valid query parameter
                suffix += '&after_id=' + URLEncoder.encode(afterId, StandardCharsets.UTF_8)
            }
            URI uri = URI.create("${conn.baseUrl}/${suffix}")
            // LlmHttpClient.sendJsonGet executes GET with Redirect.NEVER and returns parsed JSON
            Object parsed = httpClient.sendJsonGet(uri, headers)
            if (!(parsed instanceof Map) || !(parsed.data instanceof List)) {
                break
            }
            Map pageMap = (Map) parsed
            for (Object item : (List) pageMap.data) {
                if (!(item instanceof Map)) {
                    continue
                }
                Map m = (Map) item
                String id = (m.id ?: '').toString().trim()
                if (!id) {
                    continue
                }
                byId[id] = [
                    id: id,
                    name: (m.display_name ?: m.name ?: id).toString().trim() ?: id,
                    contextMax: (m.max_input_tokens instanceof Number) ? ((Number) m.max_input_tokens).intValue() : null,
                    maxOutput: (m.max_tokens instanceof Number) ? ((Number) m.max_tokens).intValue() : null,
                    source: 'discovered'
                ]
            }
            if (!pageMap.has_more || !pageMap.last_id) {
                break
            }
            afterId = pageMap.last_id.toString()
        }
        return new ArrayList<Map<String, Object>>(byId.values()).sort { Map a, Map b ->
            a.name.toString() <=> b.name.toString()
        }
    }

    /**
     * Streams a Claude reply via POST {baseUrl}/messages and emits normalized LlmStreamFrame events.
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
        List<Map<String, Object>> messages = []
        List<Map> history = (request.history instanceof List) ? ((List<Map>) request.history).takeRight(40) : []
        for (Map h : history) {
            String role = h.role?.toString()
            String text = (h.content ?: '').toString()
            if (role in ['user', 'assistant'] && !text.isEmpty()) {
                messages << [role: role, content: text]
            }
        }
        messages << [role: 'user', content: (request.userMessage ?: '').toString()]

        int maxTokens = (request.maxOutputTokens != null) ? (request.maxOutputTokens as int) : 8192
        Map<String, Object> payload = [
            model: (request.modelId ?: 'claude-sonnet-4-5').toString(),
            max_tokens: maxTokens,
            messages: messages,
            stream: true
        ]
        String sys = (request.systemPrompt ?: '').toString().trim()
        if (!sys.isEmpty()) {
            payload.system = sys
        }

        String effort = (request.thinkingEffort ?: 'auto').toString().toLowerCase(Locale.ROOT)
        if (effort in ['low', 'medium', 'high']) {
            int budget = (effort == 'low') ? 2048 : (effort == 'medium' ? 4096 : 8192)
            if (maxTokens <= budget) {
                payload.max_tokens = budget + 4096
            }
            payload.thinking = [type: 'enabled', budget_tokens: budget]
        } else if (request.temperature != null) {
            // Anthropic forbids setting temperature simultaneously with extended thinking
            payload.temperature = request.temperature as double
        }

        URI uri = URI.create("${conn.baseUrl}/messages")
        // JsonOutput.toJson serializes payload; LlmHttpClient.openSsePost opens streaming connection
        HttpResponse<InputStream> response = httpClient.openSsePost(uri, buildHeaders(apiKey), JsonOutput.toJson(payload), cancelled)

        onFrame.call(new LlmStreamFrame(kind: LlmStreamFrame.START))
        JsonSlurper slurper = new JsonSlurper()
        Integer tokensIn = null
        Integer tokensOut = null
        String finishReason = 'stop'

        // SseLineReader.readEvents reads SSE frames up to 4 MiB and closes on cancellation
        boolean terminal = SseLineReader.readEvents(response.body(), cancelled) { String eventType, String rawData ->
            String trimmed = (rawData ?: '').trim()
            if (!trimmed) {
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

            if (type == 'message_start' && data.message instanceof Map) {
                Map msg = (Map) data.message
                if (msg.usage instanceof Map && ((Map) msg.usage).input_tokens instanceof Number) {
                    tokensIn = ((Number) ((Map) msg.usage).input_tokens).intValue()
                }
            } else if (type == 'content_block_delta' && data.delta instanceof Map) {
                Map delta = (Map) data.delta
                if (delta.thinking) {
                    onFrame.call(LlmStreamFrame.textFrame(LlmStreamFrame.REASONING, delta.thinking.toString()))
                }
                if (delta.text) {
                    onFrame.call(LlmStreamFrame.textFrame(LlmStreamFrame.DELTA, delta.text.toString()))
                }
            } else if (type == 'message_delta') {
                if (data.usage instanceof Map && ((Map) data.usage).output_tokens instanceof Number) {
                    tokensOut = ((Number) ((Map) data.usage).output_tokens).intValue()
                }
                if (data.delta instanceof Map && ((Map) data.delta).stop_reason) {
                    finishReason = ((Map) data.delta).stop_reason.toString()
                }
            } else if (type == 'message_stop') {
                return true
            } else if (type == 'error') {
                throw new LlmHttpClient.ProviderHttpException(500, 'upstream_error', 'Anthropic stream returned an error event.')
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
     * Builds Anthropic authentication and version headers ('x-api-key' and 'anthropic-version').
     * Inputs: apiKey (String).
     * Output: Map<String, String>.
     */
    private static Map<String, String> buildHeaders(String apiKey) {
        Map<String, String> headers = [
            'Content-Type': 'application/json',
            'anthropic-version': ANTHROPIC_VERSION
        ]
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            headers['x-api-key'] = apiKey.trim()
        }
        return headers
    }
}
