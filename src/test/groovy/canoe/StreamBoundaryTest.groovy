/*
 * File: src/test/groovy/canoe/StreamBoundaryTest.groovy
 * Purpose: Verify bounded reads, protocol termination and sustained streaming.
 */
package canoe

import canoe.providers.*
import canoe.domain.ProviderConnection
import com.sun.net.httpserver.HttpServer
import org.junit.Test

class StreamBoundaryTest {
    @Test
    void deadlineClosesAnAlreadyAttachedBody() {
        def closed = new java.util.concurrent.CountDownLatch(1)
        def control = new StreamControl()
        control.attach(new ByteArrayInputStream(new byte[0]) {
            void close() { closed.countDown() }
        })
        control.deadline(20L)
        assert closed.await(2, java.util.concurrent.TimeUnit.SECONDS)
        assert control.timedOut()
        assert !control.seal()
    }

    @Test
    void rejectsUnterminatedAndMultilineEventsBeforeReadingTheWholeInput() {
        for (String part : ['x', 'data: ' + ('x' * 1000) + '\n', ': heartbeat\n']) {
            byte[] bytes = (part * (1 + (6 * 1024 * 1024).intdiv(part.length()))).getBytes('UTF-8')
            def stream = new ByteArrayInputStream(bytes)
            try {
                SseLineReader.readEvents(stream, new StreamControl()) { type, payload -> assert false }
                assert false
            } catch (IOException expected) {
                assert expected.message.contains('4 MiB')
                assert stream.available() > 1024 * 1024
            }
        }
    }

    @Test
    void multilineUtf8AndLargeSequenceStopAtTerminalWithoutWaitingForEof() {
        String frame = 'event: token\r\ndata: α\r\ndata: β\r\n\r\n'
        def input = new ByteArrayInputStream(((frame * 100000) + 'data: end\n\nbad').getBytes('UTF-8'))
        int count = 0
        assert SseLineReader.readEvents(input, new StreamControl()) { String type, String payload ->
            if (payload == 'end') return true
            assert type == 'token' && payload == 'α\nβ'
            count++
            return false
        }
        assert count == 100000
    }

    @Test
    void rejectsTruncatedAndMalformedEventsForEveryProtocol() {
        def server = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        String wire
        server.createContext('/') { exchange ->
            exchange.requestBody.readAllBytes()
            byte[] body = wire.getBytes('UTF-8')
            exchange.sendResponseHeaders(200, body.length)
            exchange.responseBody.withCloseable { it.write(body) }
        }
        server.start()
        try {
            def gateway = new ProviderGateway(new LlmHttpClient())
            for (String protocol : ['openai-chat', 'openai-responses', 'anthropic']) {
                def conn = new ProviderConnection(protocol: protocol, baseUrl: "http://127.0.0.1:$server.address.port")
                List events = ['data: {}\n\n', 'data: INVALID\n\ndata: [DONE]\n\n']
                if (protocol == 'openai-responses') events << 'data: {"type":"response.incomplete"}\n\n'
                for (String event : events) {
                    wire = event
                    try {
                        gateway.streamChat(conn, '', [modelId: 'mock', userMessage: 'test'], new StreamControl()) { }
                        assert false : protocol
                    } catch (LlmHttpClient.ProviderHttpException err) {
                        assert err.errorCode == 'incomplete_stream'
                    }
                }
            }
        } finally {
            server.stop(0)
        }
    }
}
