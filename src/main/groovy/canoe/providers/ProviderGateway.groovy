/*
 * File: src/main/groovy/canoe/providers/ProviderGateway.groovy
 * Purpose: Unified facade routing model discovery, endpoint health checks, and streaming
 *          chat completions to the matching protocol adapter ('openai-chat',
 *          'openai-responses', or 'anthropic').
 */
package canoe.providers

import canoe.domain.ProviderConnection
import canoe.domain.ValidationException

class ProviderGateway {
    final LlmHttpClient httpClient
    final OpenAiChatAdapter openAiChat
    final OpenAiResponsesAdapter openAiResponses
    final AnthropicMessagesAdapter anthropic

    /**
     * Constructs ProviderGateway with its three protocol adapters sharing one LlmHttpClient.
     * Inputs: httpClient (LlmHttpClient optional custom instance).
     * Output: Initialized ProviderGateway.
     */
    ProviderGateway(LlmHttpClient httpClient = new LlmHttpClient()) {
        this.httpClient = httpClient
        this.openAiChat = new OpenAiChatAdapter(httpClient)
        this.openAiResponses = new OpenAiResponsesAdapter(httpClient)
        this.anthropic = new AnthropicMessagesAdapter(httpClient)
    }

    /**
     * Discovers available models from a provider endpoint using the connection's declared protocol.
     * Inputs: conn (ProviderConnection), apiKey (String raw key from SecretVault or editor draft).
     * Output: List<Map<String, Object>> discovered model entries.
     */
    List<Map<String, Object>> discoverModels(ProviderConnection conn, String apiKey) {
        switch (conn?.protocol) {
            case 'anthropic':
                // AnthropicMessagesAdapter.discoverModels handles cursor-paginated /v1/models
                return anthropic.discoverModels(conn, apiKey)
            case 'openai-responses':
                // OpenAiResponsesAdapter.discoverModels queries /v1/models
                return openAiResponses.discoverModels(conn, apiKey)
            case 'openai-chat':
                // OpenAiChatAdapter.discoverModels queries /models and filters non-chat embeddings
                return openAiChat.discoverModels(conn, apiKey)
            default:
                throw new ValidationException("Unsupported provider protocol: ${conn?.protocol}")
        }
    }

    /**
     * Probes connectivity and authentication against a ProviderConnection's /models endpoint.
     * Inputs: conn (ProviderConnection), apiKey (String).
     * Output: Map with ok (boolean), status (String), message (String), modelCount (int).
     */
    Map<String, Object> testConnection(ProviderConnection conn, String apiKey) {
        try {
            List<Map<String, Object>> found = discoverModels(conn, apiKey)
            return [
                ok: true,
                status: 'ok',
                message: "Connected (${found.size()} chat model${found.size() == 1 ? '' : 's'} reported).",
                modelCount: found.size(),
                models: found
            ]
        } catch (LlmHttpClient.ProviderHttpException err) {
            String state = (err.errorCode == 'auth_error') ? 'auth_error' : (err.errorCode == 'unreachable' ? 'offline' : 'error')
            return [
                ok: false,
                status: state,
                message: err.message,
                modelCount: 0,
                models: []
            ]
        } catch (Exception err) {
            return [
                ok: false,
                status: 'error',
                message: 'Connection check failed.',
                modelCount: 0,
                models: []
            ]
        }
    }

    /**
     * Streams a chat completion through the protocol adapter matching conn.protocol.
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
        try {
            switch (conn?.protocol) {
                case 'anthropic':
                    anthropic.streamChat(conn, apiKey, request, cancelled, onFrame)
                    break
                case 'openai-responses':
                    openAiResponses.streamChat(conn, apiKey, request, cancelled, onFrame)
                    break
                case 'openai-chat':
                    openAiChat.streamChat(conn, apiKey, request, cancelled, onFrame)
                    break
                default:
                    throw new ValidationException("Unsupported provider protocol: ${conn?.protocol}")
            }
        } finally {
            cancelled.seal()
            if (cancelled.timedOut()) {
                throw new LlmHttpClient.ProviderHttpException(504, 'timeout', 'The model stream exceeded its deadline.')
            }
        }
    }
}
