/*
 * File: src/test/groovy/canoe/CanoeServerContractAndPerfTest.groovy
 * Purpose: End-to-end in-process HTTP, SSE, security, secret-isolation, WCAG 2.1 AA
 *          accessibility, and 1,000-request p95 (< 50 ms) latency benchmark suite for Canoe.
 */
package canoe

import canoe.config.CanoeConfig
import canoe.server.CanoeMain
import canoe.server.CanoeServer
import canoe.views.LayoutViews
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import groovy.json.JsonSlurper
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Matcher
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test

class CanoeServerContractAndPerfTest {
    private static final String TEST_SECRET = 'sk-kimi-ultra-secret-998877665544'

    private File tempRoot
    private CanoeConfig config
    private CanoeServer server
    private int port
    private HttpClient client

    private HttpServer mockLlmServer
    private int mockLlmPort
    private final CopyOnWriteArrayList<Map<String, Object>> capturedUpstreamRequests = new CopyOnWriteArrayList<>()
    private final AtomicLong lastTokenEmitNano = new AtomicLong(0L)

    /**
     * Boots an ephemeral mock SSE LLM server and an ephemeral in-process CanoeServer (port = 0) before each test.
     * Inputs: none.
     * Output: void.
     */
    @Before
    void setUp() {
        // Files.createTempDirectory provisions an isolated test workspace on disk
        tempRoot = Files.createTempDirectory('canoe-e2e-test-').toFile()
        startMockLlmServer()

        config = new CanoeConfig(tempRoot)
        config.dataDir = new File(tempRoot, '.canoe')
        config.port = 0
        config.autoOpenBrowser = false
        config.lmsBinary = null
        config.nvidiaSmiBinary = null

        // CanoeMain.createServer wires SQLite WAL, SchemaMigrator, SecretVault, services, and controllers
        server = CanoeMain.createServer(config)
        // CanoeServer.start(0) binds strictly to 127.0.0.1 on an OS-assigned ephemeral port
        server.start(0)
        port = server.port()

        client = HttpClient.newBuilder()
            .cookieHandler(new java.net.CookieManager())
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
    }

    /**
     * Stops CanoeServer, closes the mock LLM server, and removes temporary files after each test.
     * Inputs: none.
     * Output: void.
     */
    @After
    void tearDown() {
        resumeMock.countDown()
        server?.stop()
        mockLlmServer?.stop(0)
        if (tempRoot != null && tempRoot.exists()) {
            tempRoot.deleteDir()
        }
    }

    private final CountDownLatch stalled = new CountDownLatch(1)
    private final CountDownLatch resumeMock = new CountDownLatch(1)

    @Test
    void startupRecoveryRepairsOnlyUnfinishedRows() {
        def db = new canoe.db.SqliteDatabase(config.sqliteFile())
        def chats = new canoe.db.ChatRepository(db)
        def metrics = new canoe.db.TelemetryRepository(db)
        String id = extractChatId(sendFormPost('/chats', [:]))
        chats.appendMessage([chatId: id, role: 'user', content: 'Keep me'])
        chats.appendMessage([chatId: id, role: 'assistant', state: 'streaming'])
        metrics.recordStart([chatId: id])
        CanoeMain.recoverInterruptedTurns(db)
        CanoeMain.recoverInterruptedTurns(db)
        assert chats.listMessages(id)*.state == ['done', 'error']
        assert chats.listMessages(id).last().errorCode == 'interrupted'
        assert metrics.listRecent().first().state == 'error'
    }

    private Map mockChat() {
        def saved = sendFormPost('/providers/save', [kind: 'custom', name: 'Regression',
            baseUrl: "http://127.0.0.1:$mockLlmPort/v1", protocol: 'openai-chat', manualModelId: 'regression'])
        assert saved.statusCode() == 200
        String cid = (saved.body() =~ /\/providers\/(conn_[a-f0-9]+)\/test/)[0][1]
        return [id: extractChatId(sendFormPost('/chats', [:])), modelRef: cid + '::regression']
    }

    private void sendTurn(Map chat, String text) {
        assert sendFormPost("/chats/$chat.id/messages", [content: text, modelRef: chat.modelRef]).statusCode() == 200
    }

    @Test
    void disabledModelCannotBeSubmittedByReference() {
        Map chat = mockChat()
        def db = new canoe.db.SqliteDatabase(config.sqliteFile())
        db.withSql { sql ->
            sql.executeUpdate("UPDATE provider_models SET enabled=0 WHERE model_id='regression'")
        }
        assert sendFormPost("/chats/$chat.id/messages", [content: 'blocked', modelRef: chat.modelRef]).statusCode() == 400
        assert server.chatService.listMessages(chat.id).empty
        assert capturedUpstreamRequests.empty
    }

    @Test
    void stopWhileWaitingForHeaders() {
        Map chat = mockChat()
        sendTurn(chat, 'stallHeaders')
        assert stalled.await(3, TimeUnit.SECONDS)
        assert sendFormPost("/chats/$chat.id/stop", [:]).statusCode() == 200
        assert server.awaitChatCompletion(chat.id, 2000L)
        assert server.chatService.listMessages(chat.id).last().finishReason == 'cancelled'
    }

    @Test
    void stopAfterPartialDeltaClosesBlockedRead() {
        Map chat = mockChat()
        Map stream = watchEvents(client, 'partialMarker')
        try {
            sendTurn(chat, 'stallBody')
            assert stream.received.get(4, TimeUnit.SECONDS).contains('partialMarker')
            def pending = server.chatService.listMessages(chat.id).last()
            assert sendGet("/chats/$chat.id/messages/$pending.id").body().contains('partialMarker')
            assert sendFormPost("/chats/$chat.id/stop", [:]).statusCode() == 200
            assert server.awaitChatCompletion(chat.id, 2000L)
            def msg = server.chatService.listMessages(chat.id).last()
            assert msg.content == 'partialMarker'
            assert msg.state == 'cancelled' && msg.finishReason == 'cancelled'
            assert sendGet("/chats/$chat.id/messages/$msg.id").body().contains('Cancelled')
        } finally {
            stream.input.close()
        }
    }

    @Test
    void deleteDuringGenerationWaitsForCleanup() {
        Map chat = mockChat()
        sendTurn(chat, 'stallBody')
        assert stalled.await(3, TimeUnit.SECONDS)
        assert sendFormPost("/chats/$chat.id/delete", [:]).statusCode() == 200
        assert !server.chatService.isStreaming(chat.id)
        assert !server.chatService.findChat(chat.id)
        assert server.chatService.listMessages(chat.id).empty
    }

    @Test
    void outputLimitExplainsMissingAndPartialAnswers() {
        for (String reason : ['length', 'max_tokens']) {
            def msg = new canoe.domain.ChatMessage(state:'done', finishReason:reason, reasoning:'working')
            String empty = canoe.views.ChatViews.assistantBodyHtml(msg)
            assert empty.contains('Output limit reached')
            assert empty.contains('no final answer')
            msg.content = 'Part of an answer'
            String partial = canoe.views.ChatViews.assistantBodyHtml(msg)
            assert partial.contains('Part of an answer') && partial.contains('may be incomplete')
            msg.finishReason = 'stop'
            assert !canoe.views.ChatViews.assistantBodyHtml(msg).contains('Output limit reached')
        }
    }

    @Test
    void truncatedReplyPersistsPartialError() {
        Map chat = mockChat()
        sendTurn(chat, 'truncateBody')
        assert server.awaitChatCompletion(chat.id)
        def msg = server.chatService.listMessages(chat.id).last()
        assert msg.content == 'partialMarker'
        assert msg.state == 'error' && msg.errorCode == 'incomplete_stream'
    }

    @Test
    void rejectedAssistantInsertRollsBackUserMessageAndSearchIndex() {
        Map chat = mockChat()
        def db = new canoe.db.SqliteDatabase(config.sqliteFile())
        db.withSql { sql ->
            sql.execute("CREATE TRIGGER reject_assistant BEFORE INSERT ON chat_messages WHEN NEW.role='assistant' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        }
        assert sendFormPost("/chats/$chat.id/messages", [content: 'failedInsert', modelRef: chat.modelRef]).statusCode() == 500
        assert server.chatService.listMessages(chat.id).empty
        assert !sendGet('/chats/search?q=failedInsert').body().contains(chat.id)
        assert !server.chatService.isStreaming(chat.id)
        assert capturedUpstreamRequests.empty
    }

    @Test
    void failedMessageAndTelemetryWritesReleaseTurnForRetry() {
        Map chat = mockChat()
        def db = new canoe.db.SqliteDatabase(config.sqliteFile())
        db.withSql { sql ->
            sql.execute("CREATE TRIGGER fail_reply BEFORE UPDATE OF content ON chat_messages BEGIN SELECT RAISE(ABORT, 'fixture'); END")
            sql.execute("CREATE TRIGGER fail_metrics BEFORE UPDATE ON request_telemetry BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        }
        sendTurn(chat, 'first')
        assert server.awaitChatCompletion(chat.id)
        assert !server.chatService.isStreaming(chat.id)
        assert server.chatService.listMessages(chat.id).last().errorCode == 'storage_error'
        assert new JsonSlurper().parseText(sendGet('/healthz').body()).active_streams == 0
        db.withSql { sql ->
            sql.execute('DROP TRIGGER fail_reply')
            sql.execute('DROP TRIGGER fail_metrics')
        }
        sendTurn(chat, 'retry')
        assert server.awaitChatCompletion(chat.id)
        assert server.chatService.listMessages(chat.id).last().state == 'done'
    }

    @Test
    void archiveHidesFromSearchAndRestorePreservesHistoryAndOwnership() {
        Map chat = mockChat()
        sendTurn(chat, 'archivemarker')
        assert server.awaitChatCompletion(chat.id)
        assert sendFormPost("/chats/$chat.id/archive", [archived: '1']).statusCode() == 200
        assert !sendGet('/chats/search?q=archivemarker').body().contains(chat.id)
        assert !sendGet('/chat').body().contains(chat.id)
        assert sendGet('/chats/archived').body().contains(chat.id)
        assert sendFormPost("/chats/$chat.id/messages", [content: 'blocked']).statusCode() == 409
        assert sendFormPost('/profiles', [name: 'Unrelated']).statusCode() == 200
        assert !sendGet('/chats/archived').body().contains(chat.id)
        assert sendFormPost("/chats/$chat.id/archive", [archived: '0']).statusCode() == 400
        assert sendFormPost('/profiles/switch', [profileId: 'prof_default']).statusCode() == 200
        assert sendFormPost("/chats/$chat.id/archive", [archived: '0']).body().contains('line_one')
        assert sendGet('/chats/search?q=archivemarker').body().contains(chat.id)
        assert capturedUpstreamRequests.size() == 1
    }

    /** Open an SSE stream and collect frames through a known, ordered marker. */
    private Map watchEvents(HttpClient browser, String marker) {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/events"))
            .header('Accept', 'text/event-stream').timeout(Duration.ofSeconds(5)).build()
        InputStream input = browser.send(req, HttpResponse.BodyHandlers.ofInputStream()).body()
        def received = new java.util.concurrent.CompletableFuture<String>()
        Thread.startVirtualThread {
            try {
                input.withReader('UTF-8') { reader ->
                    StringBuilder frames = new StringBuilder()
                    String line
                    while ((line = reader.readLine()) != null) {
                        frames.append(line).append('\n')
                        if (line.contains(marker)) {
                            received.complete(frames.toString())
                            return
                        }
                    }
                }
            } catch (Exception err) {
                received.completeExceptionally(err)
            }
        }
        return [input: input, received: received]
    }

    @Test
    void healthProbesDoNotAllocateBrowserSessions() {
        20.times {
            def response = sendGet('/healthz')
            assert response.statusCode() == 200
            assert response.headers().allValues('Set-Cookie').empty
            assert new JsonSlurper().parseText(response.body()).active_profile_id == 'prof_default'
        }
        assert !sendGet('/chat').headers().allValues('Set-Cookie').empty
        assert sendFormPost('/profiles', [name: 'Monitoring']).statusCode() == 200
        assert !sendGet('/healthz').body().contains('prof_default')
    }

    /** Exercise live routing across a switch without reconnecting either browser. */
    @Test
    void testBrowserSessionsAndProfileEvents() {
        HttpClient first = client
        HttpClient second = HttpClient.newBuilder().cookieHandler(new java.net.CookieManager()).build()
        assert sendGet('/healthz').body().contains('prof_default')
        Map a = watchEvents(first, 'endFirstMarker')
        client = second
        assert sendGet('/healthz').body().contains('prof_default')
        Map b = watchEvents(second, 'endSecondMarker')
        try {
            assert sendFormPost('/profiles', [name: 'Second']).statusCode() == 200
            String id = new JsonSlurper().parseText(sendGet('/healthz').body()).active_profile_id
            assert id != 'prof_default'
            assert sendFormPost('/projects', [name: 'privateSecondProject']).statusCode() == 200
            String chatId = extractChatId(sendFormPost('/chats', [:]))
            new canoe.events.StreamCoalescer(server.eventHub, id, 'msg_test')
                .flushFinal('privateSecondReply', 'privateSecondMeta')

            client = first
            assert sendGet('/healthz').body().contains('prof_default')
            assert sendGet("/chats/$chatId").statusCode() == 400
            assert !sendGet('/chat').body().contains('privateSecondProject')
            assert sendFormPost('/projects', [name: 'privateFirstProject']).statusCode() == 200
            server.eventHub.broadcast('prof_default', 'notice', 'endFirstMarker')
            server.eventHub.broadcast(id, 'notice', 'endSecondMarker')
            String firstFrames = a.received.get(5, TimeUnit.SECONDS)
            String secondFrames = b.received.get(5, TimeUnit.SECONDS)
            assert firstFrames.contains('privateFirstProject')
            assert !firstFrames.contains('privateSecond')
            assert secondFrames.contains('privateSecondReply')
            assert secondFrames.contains('privateSecondProject')
            assert !secondFrames.contains('privateFirstProject')
            assert !secondFrames.contains('Conversation not found')
            client = second
            assert sendGet('/healthz').body().contains(id)
            assert sendFormPost('/profiles/switch', [profileId: 'prof_default']).statusCode() == 200
            assert sendGet('/chat').body().contains('privateFirstProject')
        } finally {
            a.input.close()
            b.input.close()
            client = first
            second.close()
        }
    }

    /** Deleted chat targets must block inherited cloud defaults until a new explicit choice. */
    @Test
    void testDeletedChatProviderBlocksCloudDefault() {
        def saved = sendFormPost('/providers/save', [
            kind: 'custom', name: 'Cloud default', baseUrl: "http://127.0.0.1:$mockLlmPort/v1",
            protocol: 'openai-chat', manualModelId: 'default-model'
        ])
        assert saved.statusCode() == 200
        String cid = (saved.body() =~ /\/providers\/(conn_[a-f0-9]+)\/test/)[0][1]
        assert sendFormPost('/profiles/prof_default/update', [name: 'Default',
            defaultModelRef: cid + '::default-model', ifRevision: '1']).statusCode() == 200
        def second = sendFormPost('/providers/save', [
            kind: 'custom', name: 'Selected endpoint', baseUrl: "http://127.0.0.1:$mockLlmPort/v1",
            protocol: 'openai-chat', manualModelId: 'other-model'
        ])
        assert second.statusCode() == 200
        String other = (second.body() =~ /\/providers\/(conn_[a-f0-9]+)\/test/).findAll()
            .collect { it[1] }.find { it != cid }
        assert other
        String chatId = extractChatId(sendFormPost('/chats', [:]))
        assert sendFormPost("/chats/$chatId/messages", [content: 'approved', modelRef: other + '::other-model']).statusCode() == 200
        assert server.awaitChatCompletion(chatId, 5000L)
        assert sendFormPost("/providers/$other/delete", [:]).statusCode() == 200
        assert sendFormPost("/chats/$chatId/messages", [content: 'blocked']).statusCode() == 400
        assert capturedUpstreamRequests.size() == 1
        assert sendFormPost("/chats/$chatId/messages", [content: 'approved again', modelRef: cid + '::default-model']).statusCode() == 200
        assert server.awaitChatCompletion(chatId, 5000L)
        assert capturedUpstreamRequests*.body*.model == ['other-model', 'default-model']
    }

    /** A reachable mock cloud model must never receive an unselected or stale turn. */
    @Test
    void testNoImplicitModelFallbackAndDashboardIsolation() {
        def saved = sendFormPost('/providers/save', [
            kind: 'catalog_provider', providerKey: 'moonshotai', name: 'Cloud',
            baseUrl: "http://127.0.0.1:$mockLlmPort/v1", protocol: 'openai-chat',
            apiKey: TEST_SECRET, manualModelId: 'privateModel'
        ])
        assert saved.statusCode() == 200
        String cid = (saved.body() =~ /\/providers\/(conn_[a-f0-9]+)\/test/)[0][1]
        String chatId = extractChatId(sendFormPost('/chats', [:]))
        assert sendGet("/chats/$chatId").body().contains('selected disabled>Select an available model')
        for (String ref : ['', 'invalid', 'conn_missing::local', cid + '::unknown']) {
            assert sendFormPost("/chats/$chatId/messages", [content: 'blockedTurn', modelRef: ref]).statusCode() == 400
        }
        assert !sendGet("/chats/$chatId").body().contains('blockedTurn')
        assert capturedUpstreamRequests.empty
        assert sendFormPost("/chats/$chatId/messages", [content: 'approved', modelRef: cid + '::privateModel']).statusCode() == 200
        assert server.awaitChatCompletion(chatId, 5000L)
        assert capturedUpstreamRequests.size() == 1
        assert sendGet('/dashboard').body().contains('privateModel')
        assert sendFormPost('/profiles', [name: 'Other']).statusCode() == 200
        assert !sendGet('/dashboard').body().contains('privateModel')
    }

    /**
     * Verifies CSP & hardening headers, zero inline styles/handlers, DNS-rebinding HTTP 421 via raw Socket,
     * and CSRF HTTP 403 enforcement on mutating endpoints.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testSecurityHeadersDnsRebindingAndCsrfGuards() {
        HttpResponse<String> rootResp = sendGet('/')
        Assert.assertEquals(200, rootResp.statusCode())
        Assert.assertEquals(LayoutViews.CSP, rootResp.headers().firstValue('Content-Security-Policy').orElse(''))
        Assert.assertEquals('nosniff', rootResp.headers().firstValue('X-Content-Type-Options').orElse(''))
        Assert.assertEquals('no-referrer', rootResp.headers().firstValue('Referrer-Policy').orElse(''))

        String html = rootResp.body()
        Assert.assertFalse('Strict CSP forbids inline style attributes', html.contains(' style='))
        Assert.assertFalse('Strict CSP forbids inline event attributes', html.contains(' onclick='))

        HttpResponse<String> cssResp = sendGet('/app.css')
        Assert.assertEquals(200, cssResp.statusCode())
        Assert.assertEquals(LayoutViews.CSP, cssResp.headers().firstValue('Content-Security-Policy').orElse(''))

        // DNS-rebinding attack simulation over raw TCP socket (JDK HttpClient restricts manual Host overrides)
        String rawHttpReply = sendRawSocketRequest(
            "GET / HTTP/1.1\r\nHost: evil.rebind.attacker:${port}\r\nConnection: close\r\n\r\n"
        )
        Assert.assertTrue("Expected HTTP 421 for foreign Host header, got: ${rawHttpReply}", rawHttpReply.startsWith('HTTP/1.1 421'))

        // CSRF check 1: POST without Origin and without X-Canoe must return 403
        HttpRequest barePost = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:${port}/chats"))
            .header('Content-Type', 'application/x-www-form-urlencoded')
            .POST(HttpRequest.BodyPublishers.ofString(''))
            .build()
        HttpResponse<String> bareResp = client.send(barePost, HttpResponse.BodyHandlers.ofString())
        Assert.assertEquals(403, bareResp.statusCode())

        // CSRF check 2: POST with foreign Origin must return 403 even if X-Canoe is present
        HttpRequest evilOriginPost = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:${port}/chats"))
            .header('Content-Type', 'application/x-www-form-urlencoded')
            .header('Origin', 'https://evil.example')
            .header('X-Canoe', '1')
            .POST(HttpRequest.BodyPublishers.ofString(''))
            .build()
        HttpResponse<String> evilOriginResp = client.send(evilOriginPost, HttpResponse.BodyHandlers.ofString())
        Assert.assertEquals(403, evilOriginResp.statusCode())

        // CSRF check 3: POST with matching local Origin succeeds (200)
        HttpRequest validOriginPost = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:${port}/chats"))
            .header('Content-Type', 'application/x-www-form-urlencoded')
            .header('Origin', "http://127.0.0.1:${port}")
            .POST(HttpRequest.BodyPublishers.ofString(''))
            .build()
        HttpResponse<String> validOriginResp = client.send(validOriginPost, HttpResponse.BodyHandlers.ofString())
        Assert.assertEquals(200, validOriginResp.statusCode())
    }

    /**
     * Verifies 3-tab rendering (full shell and HX-Request partial swaps), Profile creation & isolation,
     * Project creation, ordered Meta-Prompts reordering, live Effective System Prompt preview, and 409 conflict guards.
     * Inputs: none.
     * Output: void.
     */
    @Test
    void testProfilesProjectsMetaPromptsAndConflictGuards() {
        // Verify full shells vs HX-Request partial fragments across all 3 primary tabs
        for (String tabPath : ['/chat', '/dashboard', '/models']) {
            HttpResponse<String> fullResp = sendGet(tabPath, false)
            Assert.assertEquals(200, fullResp.statusCode())
            Assert.assertTrue(fullResp.body().contains('<!doctype html>'))

            HttpResponse<String> partialResp = sendGet(tabPath, true)
            Assert.assertEquals(200, partialResp.statusCode())
            Assert.assertFalse(partialResp.body().contains('<!doctype html>'))
        }

        // Create and activate a second Profile ('Engineering') with global base rules
        HttpResponse<String> createProfResp = sendFormPost('/profiles', [
            name: 'Engineering',
            description: 'Backend development profile',
            globalRules: 'PROFILE_RULE: Prefer concise Groovy.',
            defaultThinking: 'medium'
        ])
        Assert.assertEquals(200, createProfResp.statusCode())

        Map health = (Map) new JsonSlurper().parseText(sendGet('/healthz').body())
        String engProfileId = health.active_profile_id.toString()
        Assert.assertNotEquals('prof_default', engProfileId)

        // Create a Project inside Engineering profile
        HttpResponse<String> projResp = sendFormPost('/projects', [
            name: 'Canoe Architecture',
            description: 'Core server module'
        ])
        Assert.assertEquals(200, projResp.statusCode())
        Matcher projMatcher = (projResp.body() =~ /\/projects\/(proj_[a-f0-9]+)\/update/)
        Assert.assertTrue('Expected project ID in settings form action', projMatcher.find())
        String projectId = projMatcher.group(1)

        // Add two ordered Meta-Prompts in Project Settings
        HttpResponse<String> mp1Resp = sendFormPost("/projects/${projectId}/meta-prompts", [
            title: 'Persona Block',
            category: 'persona',
            content: 'MP_ONE_PERSONA'
        ])
        Assert.assertEquals(200, mp1Resp.statusCode())

        HttpResponse<String> mp2Resp = sendFormPost("/projects/${projectId}/meta-prompts", [
            title: 'Constraint Block',
            category: 'constraints',
            content: 'MP_TWO_CONSTRAINTS'
        ])
        Assert.assertEquals(200, mp2Resp.statusCode())

        List<String> mpIds = []
        Matcher mpMatcher = (mp2Resp.body() =~ /\/projects\/${projectId}\/meta-prompts\/(mp_[a-f0-9]+)\/update/)
        while (mpMatcher.find()) {
            String found = mpMatcher.group(1)
            if (!mpIds.contains(found)) {
                mpIds << found
            }
        }
        Assert.assertEquals(2, mpIds.size())
        String firstMpId = mpIds[0]
        String secondMpId = mpIds[1]

        // Verify initial prompt preview order inside #effective-prompt-preview: PROFILE_RULE -> MP_ONE_PERSONA -> MP_TWO_CONSTRAINTS
        int previewStart = mp2Resp.body().indexOf('id="effective-prompt-preview"')
        Assert.assertTrue('Expected #effective-prompt-preview section', previewStart >= 0)
        String initialPreview = mp2Resp.body().substring(previewStart)
        Assert.assertTrue(initialPreview.indexOf('PROFILE_RULE') >= 0)
        Assert.assertTrue(initialPreview.indexOf('PROFILE_RULE') < initialPreview.indexOf('MP_ONE_PERSONA'))
        Assert.assertTrue(initialPreview.indexOf('MP_ONE_PERSONA') < initialPreview.indexOf('MP_TWO_CONSTRAINTS'))

        // Move second meta-prompt UP to position #1 and verify reordered Effective System Prompt Preview
        HttpResponse<String> moveResp = sendFormPost("/projects/${projectId}/meta-prompts/${secondMpId}/move", [
            direction: 'up'
        ])
        Assert.assertEquals(200, moveResp.statusCode())
        String movedPreview = moveResp.body().substring(moveResp.body().indexOf('id="effective-prompt-preview"'))
        Assert.assertTrue(
            'Reordered block #2 must precede block #1 in Effective Prompt Preview',
            movedPreview.indexOf('MP_TWO_CONSTRAINTS') < movedPreview.indexOf('MP_ONE_PERSONA')
        )

        // Update firstMpId at revision 1 -> succeeds (becomes revision 2); repeating with stale ifRevision=1 -> 409 Conflict
        HttpResponse<String> okUpdate = sendFormPost("/projects/${projectId}/meta-prompts/${firstMpId}/update", [
            title: 'Persona Block v2',
            category: 'persona',
            content: 'MP_ONE_PERSONA_UPDATED',
            ifRevision: '1'
        ])
        Assert.assertEquals(200, okUpdate.statusCode())

        HttpResponse<String> staleUpdate = sendFormPost("/projects/${projectId}/meta-prompts/${firstMpId}/update", [
            title: 'Stale Overwrite',
            category: 'persona',
            content: 'STALE',
            ifRevision: '1'
        ])
        Assert.assertEquals(409, staleUpdate.statusCode())

        // Switch back to Default profile and verify Engineering's project is completely isolated
        HttpResponse<String> switchDefault = sendFormPost('/profiles/switch', [
            profileId: 'prof_default',
            currentTab: 'chat'
        ])
        Assert.assertEquals(200, switchDefault.statusCode())
        Assert.assertFalse(
            'Default profile must not expose Engineering profile projects',
            switchDefault.body().contains('Canoe Architecture')
        )
    }

    /**
     * Verifies Moonshot Kimi (kimi-k3.1-pro) provider registration, strict SecretVault isolation
     * (zero secret bytes in SQLite, HTML views, exports, or audit logs), Quick Chat vs Project Chat
     * prompt assembly, and live SSE token streaming under 200 ms with '&#10;' code block preservation.
     * Inputs: none.
     * Output: void.
     */
    @Test
    void testProviderSaveSecretIsolationAndStreamingEndToEnd() {
        // Configure Profile global rule and a Project with a Meta-Prompt
        sendFormPost('/profiles/prof_default/update', [
            name: 'Default',
            description: 'Main workspace',
            globalRules: 'GLOBAL_PROFILE_GUARDRAIL',
            defaultModelRef: '',
            defaultThinking: 'auto',
            ifRevision: '1'
        ])
        HttpResponse<String> projResp = sendFormPost('/projects', [name: 'Kimi Project', description: 'Test'])
        Matcher pm = (projResp.body() =~ /\/projects\/(proj_[a-f0-9]+)\/update/)
        Assert.assertTrue(pm.find())
        String projectId = pm.group(1)

        sendFormPost("/projects/${projectId}/meta-prompts", [
            title: 'Project Meta Rule',
            category: 'constraints',
            content: 'PROJECT_METAPROMPT_MARKER'
        ])

        // Save Moonshot AI (Kimi K3.1 Pro) connection pointing at local mock SSE LLM server
        HttpResponse<String> saveProvResp = sendFormPost('/providers/save', [
            kind: 'catalog_provider',
            providerKey: 'moonshotai',
            name: 'Moonshot AI (Kimi)',
            baseUrl: "http://127.0.0.1:${mockLlmPort}/v1",
            protocol: 'openai-chat',
            reasoningFormat: 'reasoning_content',
            apiKey: TEST_SECRET,
            manualModelId: 'kimi-k3.1-pro',
            manualModelName: 'Kimi K3.1 Pro'
        ])
        Assert.assertEquals(200, saveProvResp.statusCode())
        Assert.assertFalse('Saved provider panel must never echo API key', saveProvResp.body().contains(TEST_SECRET))

        Matcher cm = (saveProvResp.body() =~ /\/providers\/(conn_[a-f0-9]+)\/test/)
        Assert.assertTrue('Expected saved connection ID in providers panel', cm.find())
        String kimiConnId = cm.group(1)
        String kimiModelRef = "${kimiConnId}::kimi-k3.1-pro"

        // Verify raw secret exists in .canoe/secrets/providers.secrets.json and NEVER in canoe.sqlite
        String vaultText = config.secretsFile().getText('UTF-8')
        Assert.assertTrue(vaultText.contains(TEST_SECRET))
        String sqliteRawLatin1 = new String(Files.readAllBytes(config.sqliteFile().toPath()), StandardCharsets.ISO_8859_1)
        Assert.assertFalse('SQLite database file must contain zero bytes of the API secret', sqliteRawLatin1.contains(TEST_SECRET))

        // Connect live SSE client to /events to measure streaming delivery latency and &#10; preservation
        CountDownLatch sseConnected = new CountDownLatch(1)
        CountDownLatch codeBlockDelivered = new CountDownLatch(1)
        AtomicLong sseDeliveryLatencyMs = new AtomicLong(-1L)
        CopyOnWriteArrayList<String> ssePayloads = new CopyOnWriteArrayList<>()

        Thread sseReader = Thread.startVirtualThread {
            HttpRequest sseReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:${port}/events"))
                .header('Accept', 'text/event-stream')
                .GET()
                .build()
            HttpResponse<InputStream> sseResp = client.send(sseReq, HttpResponse.BodyHandlers.ofInputStream())
            sseConnected.countDown()
            try {
                new BufferedReader(new InputStreamReader(sseResp.body(), StandardCharsets.UTF_8)).withCloseable { BufferedReader reader ->
                    String line
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith('data:')) {
                            String payload = line.substring(5).trim()
                            ssePayloads.add(payload)
                            if (payload.contains('line_one()') && payload.contains('&#10;')) {
                                long emitNano = lastTokenEmitNano.get()
                                if (emitNano > 0L && sseDeliveryLatencyMs.get() < 0L) {
                                    sseDeliveryLatencyMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - emitNano))
                                }
                                codeBlockDelivered.countDown()
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // Expected when test closes stream during tearDown
            }
        }
        Assert.assertTrue('SSE client failed to connect', sseConnected.await(3, TimeUnit.SECONDS))

        // 1. Standalone Quick Chat (outside any project -> must NOT include PROJECT_METAPROMPT_MARKER)
        HttpResponse<String> quickChatResp = sendFormPost('/chats', [:])
        Assert.assertEquals(200, quickChatResp.statusCode())
        String quickChatId = extractChatId(quickChatResp)

        HttpResponse<String> quickTurnResp = sendFormPost("/chats/${quickChatId}/messages", [
            content: 'Hello from standalone quick chat',
            modelRef: kimiModelRef
        ])
        Assert.assertEquals(200, quickTurnResp.statusCode())
        // CanoeServer.awaitChatCompletion waits deterministically for the virtual-thread turn to finalize
        Assert.assertTrue(server.awaitChatCompletion(quickChatId, 5000L))

        Assert.assertEquals(1, capturedUpstreamRequests.size())
        Map firstUpstream = capturedUpstreamRequests[0]
        Assert.assertEquals('Bearer ' + TEST_SECRET, firstUpstream.authHeader?.toString())
        Assert.assertEquals('kimi-k3.1-pro', firstUpstream.body.model?.toString())
        String quickSysPrompt = extractSystemMessage((List<Map>) firstUpstream.body.messages)
        Assert.assertTrue(quickSysPrompt.contains('GLOBAL_PROFILE_GUARDRAIL'))
        Assert.assertFalse('Quick Chat must never include Project Meta-Prompts', quickSysPrompt.contains('PROJECT_METAPROMPT_MARKER'))

        // 2. Project Chat (inside Kimi Project -> MUST include GLOBAL_PROFILE_GUARDRAIL + PROJECT_METAPROMPT_MARKER)
        HttpResponse<String> projChatResp = sendFormPost('/chats', [projectId: projectId])
        Assert.assertEquals(200, projChatResp.statusCode())
        String projChatId = extractChatId(projChatResp)

        HttpResponse<String> projTurnResp = sendFormPost("/chats/${projChatId}/messages", [
            content: 'Show multi-line Groovy code in project chat',
            modelRef: kimiModelRef
        ])
        Assert.assertEquals(200, projTurnResp.statusCode())
        Assert.assertTrue('Expected SSE code-block delta frame', codeBlockDelivered.await(5, TimeUnit.SECONDS))
        Assert.assertTrue(server.awaitChatCompletion(projChatId, 5000L))

        long measuredSseMs = sseDeliveryLatencyMs.get()
        Assert.assertTrue("Expected SSE delta delivery < 200 ms, measured ${measuredSseMs} ms", measuredSseMs >= 0L && measuredSseMs < 200L)

        Map secondUpstream = capturedUpstreamRequests[1]
        String projSysPrompt = extractSystemMessage((List<Map>) secondUpstream.body.messages)
        Assert.assertTrue(projSysPrompt.contains('GLOBAL_PROFILE_GUARDRAIL'))
        Assert.assertTrue('Project Chat must include enabled Project Meta-Prompts', projSysPrompt.contains('PROJECT_METAPROMPT_MARKER'))

        // Verify FTS5 search finds the conversation by streamed assistant content
        HttpResponse<String> searchResp = sendGet('/chats/search?q=line_one', true)
        Assert.assertEquals(200, searchResp.statusCode())
        Assert.assertTrue(searchResp.body().contains(projChatId))

        // Audit every HTML tab, Markdown/JSON export, SQLite file, and audit JSONL for zero secret leakage
        List<String> inspectedOutputs = [
            sendGet('/').body(),
            sendGet('/dashboard').body(),
            sendGet('/models').body(),
            sendGet("/chats/${projChatId}/export?format=md").body(),
            sendGet("/chats/${projChatId}/export?format=json").body(),
            new String(Files.readAllBytes(config.sqliteFile().toPath()), StandardCharsets.ISO_8859_1),
            config.auditLogFile().isFile() ? config.auditLogFile().getText('UTF-8') : ''
        ]
        for (String surface : inspectedOutputs) {
            Assert.assertFalse('Secret leaked onto non-vault surface!', surface.contains(TEST_SECRET))
        }

        sseReader.interrupt()
    }

    /**
     * Verifies WCAG 2.1 AA relative luminance contrast (>= 4.5:1) across all 16 UI foreground/background
     * color token pairs in app.css and enforces >= 17px root font size and tabular numerals.
     * Inputs: none.
     * Output: void.
     */
    @Test
    void testWcagAaContrastAndTypographyContract() {
        File cssFile = new File('src/main/resources/public/app.css')
        Assert.assertTrue('Missing src/main/resources/public/app.css', cssFile.isFile())
        String css = cssFile.getText('UTF-8')

        Matcher fontMatcher = (css =~ /html\s*\{[^}]*font-size:\s*(\d+)px/)
        Assert.assertTrue('Expected explicit px root font-size on html', fontMatcher.find())
        int rootFontPx = Integer.parseInt(fontMatcher.group(1))
        Assert.assertTrue("Root font size must be >= 17px, got ${rootFontPx}px", rootFontPx >= 17)
        Assert.assertTrue('Expected tabular-nums rule in app.css', css.contains('tabular-nums'))

        Map<String, String> vars = [:]
        Matcher varMatcher = (css =~ /(--cn-[a-z0-9-]+)\s*:\s*(#[0-9a-fA-F]{6})/)
        while (varMatcher.find()) {
            vars[varMatcher.group(1)] = varMatcher.group(2).toLowerCase(Locale.ROOT)
        }

        List<List<String>> pairsToVerify = [
            ['Primary text on page', vars['--cn-text'], vars['--cn-page']],
            ['Primary text on card', vars['--cn-text'], vars['--cn-card']],
            ['Primary text on subtle', vars['--cn-text'], vars['--cn-subtle']],
            ['Primary text on muted tag', vars['--cn-text'], '#e6e9ed'],
            ['Primary text on light button', vars['--cn-text'], '#eceff2'],
            ['Muted text on page', vars['--cn-muted'], vars['--cn-page']],
            ['Muted text on card', vars['--cn-muted'], vars['--cn-card']],
            ['Muted text on subtle', vars['--cn-muted'], vars['--cn-subtle']],
            ['White on primary button/tab', '#ffffff', vars['--cn-primary']],
            ['White on primary hover', '#ffffff', vars['--cn-primary-hover']],
            ['Primary link on card', vars['--cn-primary'], vars['--cn-card']],
            ['Primary link on page', vars['--cn-primary'], vars['--cn-page']],
            ['Primary ink on primary soft', vars['--cn-primary-ink'], vars['--cn-primary-soft']],
            ['Success badge fg on bg', vars['--cn-ok-fg'], vars['--cn-ok-bg']],
            ['Warning badge fg on bg', vars['--cn-warn-fg'], vars['--cn-warn-bg']],
            ['Error badge fg on bg', vars['--cn-err-fg'], vars['--cn-err-bg']]
        ]

        for (List<String> pair : pairsToVerify) {
            String label = pair[0]
            String fg = pair[1]
            String bg = pair[2]
            Assert.assertNotNull("Missing foreground token for ${label}", fg)
            Assert.assertNotNull("Missing background token for ${label}", bg)
            double ratio = contrastRatio(fg, bg)
            Assert.assertTrue(
                String.format(Locale.ROOT, 'WCAG AA failed for %s (%s on %s): %.2f < 4.50', label, fg, bg, ratio),
                ratio >= 4.5d
            )
        }
    }

    /**
     * Benchmarks 1,000 loopback HTTP requests across /chat, /dashboard, /models, and /healthz
     * after a 200-request JIT warmup and asserts p95 latency < 50 ms.
     * Inputs: none.
     * Output: void.
     */
    @Test
    void testHttpLatencyP95Under50Millis() {
        List<String> routes = ['/chat', '/dashboard', '/models', '/healthz']

        // 200 warmup iterations so C1 JIT and SQLite WAL page cache reach steady state
        for (int i = 0; i < 200; i++) {
            String path = routes[i % routes.size()]
            HttpResponse<String> resp = sendGet(path, path != '/healthz')
            Assert.assertEquals(200, resp.statusCode())
        }

        List<Double> timingsMs = new ArrayList<>(1000)
        for (int i = 0; i < 1000; i++) {
            String path = routes[i % routes.size()]
            long t0 = System.nanoTime()
            HttpResponse<String> resp = sendGet(path, path != '/healthz')
            double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0d
            Assert.assertEquals(200, resp.statusCode())
            timingsMs.add(elapsedMs)
        }

        Collections.sort(timingsMs)
        double p50 = timingsMs[499]
        double p95 = timingsMs[949]
        double p99 = timingsMs[989]
        println(String.format(Locale.ROOT, '[Canoe Perf] 1000 req loopback HTTP: p50=%.2f ms, p95=%.2f ms, p99=%.2f ms', p50, p95, p99))
        Assert.assertTrue(String.format(Locale.ROOT, 'Expected HTTP p95 < 50 ms, measured %.2f ms', p95), p95 < 50.0d)
    }

    /**
     * Verifies saving local LM Studio launcher config (POST /lmstudio/config), editing local
     * conn_lmstudio endpoint settings, and creating/testing a Remote LM Studio connection via
     * the 'lmstudio_remote' preset without requiring an API key.
     * Inputs: none.
     * Output: void.
     */
    @Test
    void testLocalAndRemoteLmStudioConfigPersistence() {
        // 1. Save local LM Studio launcher options via POST /lmstudio/config
        HttpResponse<String> cfgResp = sendFormPost('/lmstudio/config', [
            modelKey: 'qwen3-14b-instruct',
            contextLength: '65536',
            gpuOffload: '0.75',
            parallel: '2',
            ttlSeconds: '900',
            speculativeDraftMtp: '1',
            replaceLoaded: '0',
            identifier: 'qwen-local'
        ])
        Assert.assertEquals(200, cfgResp.statusCode())

        // Reload GET /models and confirm saved launcher options remain selected
        String modelsHtml = sendGet('/models', true).body()
        Assert.assertTrue(modelsHtml.contains('value="qwen3-14b-instruct"'))
        Assert.assertTrue(modelsHtml.contains('<option value="65536" selected>'))
        Assert.assertTrue(modelsHtml.contains('<option value="0.75" selected>'))
        Assert.assertTrue(modelsHtml.contains('value="qwen-local"'))

        // 2. Edit seeded local conn_lmstudio connection (baseUrl + reasoningFormat)
        HttpResponse<String> localEditResp = sendFormPost('/providers/save', [
            id: 'conn_lmstudio',
            kind: 'local_lmstudio',
            providerKey: 'lmstudio',
            name: 'LM Studio (Local)',
            baseUrl: "http://127.0.0.1:${mockLlmPort}/v1",
            protocol: 'openai-chat',
            reasoningFormat: 'deepseek',
            ifRevision: '1'
        ])
        Assert.assertEquals(200, localEditResp.statusCode())
        Assert.assertTrue(localEditResp.body().contains("http://127.0.0.1:${mockLlmPort}/v1"))

        // 3. Open and save a Remote LM Studio connection via lmstudio_remote preset (optional API key)
        HttpResponse<String> editorResp = sendGet('/providers/editor?preset=lmstudio_remote', true)
        Assert.assertEquals(200, editorResp.statusCode())
        Assert.assertTrue(editorResp.body().contains('LM Studio (Remote)'))

        HttpResponse<String> remoteSaveResp = sendFormPost('/providers/save', [
            kind: 'custom',
            providerKey: 'lmstudio_remote',
            name: 'LM Studio (Workstation GPU)',
            baseUrl: "http://127.0.0.1:${mockLlmPort}/v1",
            protocol: 'openai-chat',
            reasoningFormat: 'auto',
            apiKey: '',
            manualModelId: 'kimi-k3.1-pro',
            manualModelName: 'Kimi Remote'
        ])
        Assert.assertEquals(200, remoteSaveResp.statusCode())
        Assert.assertTrue(remoteSaveResp.body().contains('LM Studio (Workstation GPU)'))
        Assert.assertTrue(sendGet('/models', false).body().contains('LM Studio (Workstation GPU)'))
    }

    /**
     * Starts an ephemeral local JDK HttpServer simulating an OpenAI-compatible streaming /v1/chat/completions endpoint.
     * Inputs: none.
     * Output: void.
     */
    private void startMockLlmServer() {
        mockLlmServer = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        mockLlmServer.executor = Executors.newVirtualThreadPerTaskExecutor()
        mockLlmPort = mockLlmServer.address.port

        mockLlmServer.createContext('/v1/models') { HttpExchange ex ->
            byte[] body = '{"data":[{"id":"kimi-k3.1-pro","name":"Kimi K3.1 Pro"}]}'.getBytes(StandardCharsets.UTF_8)
            ex.responseHeaders.add('Content-Type', 'application/json')
            ex.sendResponseHeaders(200, body.length)
            ex.responseBody.write(body)
            ex.close()
        }

        mockLlmServer.createContext('/v1/chat/completions') { HttpExchange ex ->
            String rawReq = ex.requestBody.getText('UTF-8')
            Map parsed = (Map) new JsonSlurper().parseText(rawReq)
            capturedUpstreamRequests.add([
                authHeader: ex.requestHeaders.getFirst('Authorization'),
                body: parsed
            ])

            String prompt = parsed.messages.last().content
            if (prompt == 'stallHeaders') {
                stalled.countDown()
                resumeMock.await(12, TimeUnit.SECONDS)
                ex.close()
                return
            }
            ex.responseHeaders.add('Content-Type', 'text/event-stream; charset=utf-8')
            ex.sendResponseHeaders(200, 0)
            OutputStream out = ex.responseBody

            if (prompt in ['stallBody', 'truncateBody']) {
                out.write('data: {"choices":[{"delta":{"content":"partialMarker"}}]}\n\n'.getBytes('UTF-8'))
                out.flush()
                stalled.countDown()
                if (prompt == 'stallBody') resumeMock.await(12, TimeUnit.SECONDS)
                ex.close()
                return
            }
            List<String> frames = [
                'data: {"choices":[{"delta":{"reasoning_content":"Analyzing structure...\\nStep 2."}}]}\n\n',
                'data: {"choices":[{"delta":{"content":"Here is code:\\n```groovy\\ndef line_one() {\\n    return 42\\n}\\n```"}}]}\n\n',
                'data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":28,"completion_tokens":19}}\n\n',
                'data: [DONE]\n\n'
            ]
            lastTokenEmitNano.set(System.nanoTime())
            for (String frame : frames) {
                out.write(frame.getBytes(StandardCharsets.UTF_8))
                out.flush()
            }
            out.close()
            ex.close()
        }
        mockLlmServer.start()
    }

    /**
     * Sends a loopback HTTP GET request with optional 'HX-Request: true' header.
     */
    private HttpResponse<String> sendGet(String pathAndQuery, boolean htmx = false) {
        HttpRequest.Builder b = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:${port}${pathAndQuery}"))
            .timeout(Duration.ofSeconds(5))
            .GET()
        if (htmx) {
            b.header('HX-Request', 'true')
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    /**
     * Sends an application/x-www-form-urlencoded POST carrying 'X-Canoe: 1'.
     */
    private HttpResponse<String> sendFormPost(String path, Map<String, Object> fields) {
        String encoded = (fields ?: [:]).collect { String k, Object v ->
            URLEncoder.encode(k, StandardCharsets.UTF_8) + '=' + URLEncoder.encode((v ?: '').toString(), StandardCharsets.UTF_8)
        }.join('&')
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:${port}${path}"))
            .timeout(Duration.ofSeconds(5))
            .header('Content-Type', 'application/x-www-form-urlencoded')
            .header('X-Canoe', '1')
            .header('HX-Request', 'true')
            .POST(HttpRequest.BodyPublishers.ofString(encoded))
            .build()
        return client.send(req, HttpResponse.BodyHandlers.ofString())
    }

    /**
     * Sends raw HTTP/1.1 bytes over a loopback Socket to test malformed/foreign Host headers.
     */
    private String sendRawSocketRequest(String rawRequest) {
        Socket socket = new Socket('127.0.0.1', port)
        socket.soTimeout = 3000
        try {
            socket.outputStream.write(rawRequest.getBytes(StandardCharsets.US_ASCII))
            socket.outputStream.flush()
            return socket.inputStream.getText('UTF-8')
        } finally {
            socket.close()
        }
    }

    /**
     * Extracts a newly created chat_<hex> identifier from HX-Push-Url or form action HTML.
     */
    private static String extractChatId(HttpResponse<String> resp) {
        String pushed = resp.headers().firstValue('HX-Push-Url').orElse('')
        Matcher pm = (pushed =~ /(chat_[a-f0-9]+)/)
        if (pm.find()) {
            return pm.group(1)
        }
        Matcher bm = (resp.body() =~ /\/chats\/(chat_[a-f0-9]+)\/messages/)
        Assert.assertTrue('Could not locate created chat ID in response', bm.find())
        return bm.group(1)
    }

    /**
     * Extracts the system role message content (if any) from an OpenAI messages payload list.
     */
    private static String extractSystemMessage(List<Map> messages) {
        Map sys = (messages ?: []).find { Map m -> m.role == 'system' }
        return (sys?.content ?: '').toString()
    }

    /**
     * Computes WCAG 2.1 contrast ratio (L1 + 0.05) / (L2 + 0.05) between two #RRGGBB hex colors.
     */
    private static double contrastRatio(String hexA, String hexB) {
        double lumA = relativeLuminance(hexA)
        double lumB = relativeLuminance(hexB)
        double lighter = Math.max(lumA, lumB)
        double darker = Math.min(lumA, lumB)
        return (lighter + 0.05d) / (darker + 0.05d)
    }

    /**
     * Computes WCAG 2.1 relative luminance for a 6-digit #RRGGBB sRGB color string.
     */
    private static double relativeLuminance(String hex) {
        String clean = hex.replace('#', '')
        double r = linearizeChannel(Integer.parseInt(clean.substring(0, 2), 16) / 255.0d)
        double g = linearizeChannel(Integer.parseInt(clean.substring(2, 4), 16) / 255.0d)
        double b = linearizeChannel(Integer.parseInt(clean.substring(4, 6), 16) / 255.0d)
        return 0.2126d * r + 0.7152d * g + 0.0722d * b
    }

    /**
     * Linearizes a normalized 0..1 sRGB channel per IEC 61966-2-1 / WCAG 2.1 formula.
     */
    private static double linearizeChannel(double c) {
        return (c <= 0.04045d) ? (c / 12.92d) : Math.pow((c + 0.055d) / 1.055d, 2.4d)
    }
}
