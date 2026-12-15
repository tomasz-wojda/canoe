/*
 * File: src/test/groovy/canoe/ProviderGatewayProtocolTest.groovy
 * Purpose: Verifies all three outbound LLM streaming and discovery protocols ('openai-chat',
 *          'openai-responses', 'anthropic') against an in-process JDK HttpServer, covering
 *          LM Studio, Google Gemini, Moonshot Kimi (kimi-k3.1-pro), DeepSeek reasoning,
 *          OpenAI Responses, Anthropic paginated models + thinking, mid-stream Stop abort,
 *          and 401 secret-echo suppression.
 */
package canoe

import canoe.domain.LlmStreamFrame
import canoe.domain.ProviderConnection
import canoe.providers.LlmHttpClient
import canoe.providers.ProviderGateway
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert
import org.junit.Test

class ProviderGatewayProtocolTest {

    /**
     * Verifies discovery, streaming deltas, reasoning blocks, usage counters, error sanitization,
     * and instant mid-stream cancellation across all three protocols.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testAllThreeProtocolsStreamingDiscoveryCancellationAndErrorScrubbing() {
        // HttpServer.create binds an ephemeral loopback port (0) for hermetic local wire testing
        HttpServer mock = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        mock.executor = Executors.newCachedThreadPool()

        // 1. OpenAI Chat mock (covers LM Studio, Google Gemini, Moonshot Kimi kimi-k3.1-pro, DeepSeek)
        mock.createContext('/v1/models') { HttpExchange ex ->
            String query = ex.requestURI.query ?: ''
            if (ex.requestHeaders.getFirst('anthropic-version')) {
                // Anthropic cursor-paginated /v1/models
                String body = query.contains('after_id=claude-1')
                    ? '{"data":[{"id":"claude-sonnet-4-5","display_name":"Claude Sonnet 4.5"}],"has_more":false}'
                    : '{"data":[{"id":"claude-1","display_name":"Claude 1"}],"has_more":true,"last_id":"claude-1"}'
                writeJson(ex, 200, body)
                return
            }
            writeJson(ex, 200, '{"data":[{"id":"kimi-k3.1-pro","name":"Kimi K3.1 Pro"},{"id":"bge-large-en-v1.5"}]}')
        }

        mock.createContext('/v1/chat/completions') { HttpExchange ex ->
            String auth = ex.requestHeaders.getFirst('Authorization') ?: ''
            if (auth.contains('bad-secret-echo')) {
                // Deliberately echo secret in 401 body to verify Canoe discards upstream error bodies!
                writeJson(ex, 401, '{"error":"Invalid key: bad-secret-echo"}')
                return
            }
            ex.responseHeaders.set('Content-Type', 'text/event-stream')
            ex.sendResponseHeaders(200, 0)
            OutputStream os = ex.responseBody
            os.write('data: {"choices":[{"delta":{"reasoning_content":"Step 1. "}}]}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.write('data: {"choices":[{"delta":{"content":"Hello Kimi!"}}]}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.write('data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":21,"completion_tokens":9}}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.write('data: [DONE]\n\n'.getBytes(StandardCharsets.UTF_8))
            os.close()
        }

        // 2. OpenAI Responses mock (/v1/responses)
        mock.createContext('/v1/responses') { HttpExchange ex ->
            ex.responseHeaders.set('Content-Type', 'text/event-stream')
            ex.sendResponseHeaders(200, 0)
            OutputStream os = ex.responseBody
            os.write('data: {"type":"response.reasoning_summary_text.delta","delta":"Plan A"}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.write('data: {"type":"response.output_text.delta","delta":"Responses OK"}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.write('data: {"type":"response.completed","response":{"usage":{"input_tokens":15,"output_tokens":6}}}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.close()
        }

        // 3. Anthropic Messages mock (/v1/messages) + slow stream for cancellation test
        mock.createContext('/v1/messages') { HttpExchange ex ->
            String reqText = new String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8)
            ex.responseHeaders.set('Content-Type', 'text/event-stream')
            ex.sendResponseHeaders(200, 0)
            OutputStream os = ex.responseBody
            os.write('data: {"type":"message_start","message":{"usage":{"input_tokens":30}}}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.write('data: {"type":"content_block_delta","delta":{"thinking":"Claude thought"}}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.write('data: {"type":"content_block_delta","delta":{"text":"Partial answer"}}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.flush()
            if (reqText.contains('SLOW_STREAM')) {
                Thread.sleep(2000L)
            }
            os.write('data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":12}}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.write('data: {"type":"message_stop"}\n\n'.getBytes(StandardCharsets.UTF_8))
            os.close()
        }

        mock.start()
        int port = mock.address.port
        String baseUrl = "http://127.0.0.1:${port}/v1"
        ProviderGateway gateway = new ProviderGateway()

        try {
            // Test 1: openai-chat (Moonshot Kimi kimi-k3.1-pro + DeepSeek reasoning_content + bge embedding filtered)
            ProviderConnection kimiConn = new ProviderConnection(
                id: 'conn_kimi',
                kind: 'catalog_provider',
                providerKey: 'moonshotai',
                name: 'Kimi',
                baseUrl: baseUrl,
                protocol: 'openai-chat'
            )
            List<Map> chatModels = gateway.discoverModels(kimiConn, 'sk-kimi-ok')
            Assert.assertEquals(1, chatModels.size())
            Assert.assertEquals('kimi-k3.1-pro', chatModels[0].id)

            StringBuilder chatReasoning = new StringBuilder()
            StringBuilder chatText = new StringBuilder()
            LlmStreamFrame chatDone = null
            gateway.streamChat(kimiConn, 'sk-kimi-ok', [
                modelId: 'kimi-k3.1-pro',
                systemPrompt: 'SYS',
                userMessage: 'Hi'
            ], new AtomicBoolean(false)) { LlmStreamFrame f ->
                if (f.kind == LlmStreamFrame.REASONING) chatReasoning << f.text
                if (f.kind == LlmStreamFrame.DELTA) chatText << f.text
                if (f.kind == LlmStreamFrame.DONE) chatDone = f
            }
            Assert.assertEquals('Step 1. ', chatReasoning.toString())
            Assert.assertEquals('Hello Kimi!', chatText.toString())
            Assert.assertEquals(Integer.valueOf(21), chatDone.tokensIn)
            Assert.assertEquals(Integer.valueOf(9), chatDone.tokensOut)

            // Test 2: 401 error body echoing secret MUST NOT appear in exception message
            boolean secretScrubbed = false
            try {
                gateway.streamChat(kimiConn, 'bad-secret-echo', [modelId: 'kimi-k3.1-pro', userMessage: 'Hi'], new AtomicBoolean(false)) { }
            } catch (LlmHttpClient.ProviderHttpException expected) {
                Assert.assertFalse(expected.message.contains('bad-secret-echo'))
                Assert.assertEquals('auth_error', expected.errorCode)
                secretScrubbed = true
            }
            Assert.assertTrue(secretScrubbed)

            // Test 3: openai-responses (/v1/responses)
            ProviderConnection oaiConn = new ProviderConnection(
                id: 'conn_oai',
                providerKey: 'openai',
                name: 'OpenAI',
                baseUrl: baseUrl,
                protocol: 'openai-responses'
            )
            StringBuilder oaiReason = new StringBuilder()
            StringBuilder oaiText = new StringBuilder()
            LlmStreamFrame oaiDone = null
            gateway.streamChat(oaiConn, 'sk-oai', [modelId: 'o3', userMessage: 'Solve', thinkingEffort: 'high'], new AtomicBoolean(false)) { LlmStreamFrame f ->
                if (f.kind == LlmStreamFrame.REASONING) oaiReason << f.text
                if (f.kind == LlmStreamFrame.DELTA) oaiText << f.text
                if (f.kind == LlmStreamFrame.DONE) oaiDone = f
            }
            Assert.assertEquals('Plan A', oaiReason.toString())
            Assert.assertEquals('Responses OK', oaiText.toString())
            Assert.assertEquals(Integer.valueOf(15), oaiDone.tokensIn)
            Assert.assertEquals(Integer.valueOf(6), oaiDone.tokensOut)

            // Test 4: anthropic cursor pagination + mid-stream cancellation
            ProviderConnection anthConn = new ProviderConnection(
                id: 'conn_anth',
                providerKey: 'anthropic',
                name: 'Anthropic',
                baseUrl: baseUrl,
                protocol: 'anthropic'
            )
            List<Map> anthModels = gateway.discoverModels(anthConn, 'sk-ant')
            Assert.assertEquals(2, anthModels.size())

            AtomicBoolean cancelFlag = new AtomicBoolean(false)
            StringBuilder partialAnth = new StringBuilder()
            LlmStreamFrame cancelDone = null
            gateway.streamChat(anthConn, 'sk-ant', [modelId: 'claude-sonnet-4-5', userMessage: 'SLOW_STREAM'], cancelFlag) { LlmStreamFrame f ->
                if (f.kind == LlmStreamFrame.DELTA) {
                    partialAnth << f.text
                    cancelFlag.set(true)
                }
                if (f.kind == LlmStreamFrame.DONE) cancelDone = f
            }
            Assert.assertEquals('Partial answer', partialAnth.toString())
            Assert.assertEquals('cancelled', cancelDone.finishReason)
        } finally {
            mock.stop(0)
        }
    }

    /**
     * Writes a UTF-8 JSON HTTP response on the mock server.
     * Inputs: ex (HttpExchange), status (int), json (String).
     * Output: void.
     */
    private static void writeJson(HttpExchange ex, int status, String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8)
        ex.responseHeaders.set('Content-Type', 'application/json')
        ex.sendResponseHeaders(status, bytes.length)
        ex.responseBody.write(bytes)
        ex.responseBody.close()
    }
}
