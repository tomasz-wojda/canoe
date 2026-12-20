/*
 * File: src/main/groovy/canoe/server/CanoeServer.groovy
 * Purpose: Configures and runs the local-only Javalin 6.7.0 HTTP + SSE server bound strictly
 *          to 127.0.0.1 with virtual threads, classpath static assets, pre-route Host (421)
 *          and CSRF/loopback (403) security guards, redacted 400/409/500 exception handlers,
 *          /healthz diagnostics, /events SSE registration, and all 5 controllers.
 */
package canoe.server

import canoe.config.CanoeConfig
import canoe.domain.ConflictException
import canoe.domain.ValidationException
import canoe.events.EventHub
import canoe.secrets.Redactor
import canoe.secrets.SecretVault
import canoe.service.ChatService
import canoe.service.LmStudioLifecycleService
import canoe.service.ProfileService
import canoe.telemetry.TelemetryCollector
import canoe.views.LayoutViews
import io.javalin.Javalin
import io.javalin.http.Context
import io.javalin.http.HttpStatus
import io.javalin.http.staticfiles.Location

class CanoeServer {
    final CanoeConfig config
    final EventHub eventHub
    final TelemetryCollector telemetryCollector
    final SecretVault secretVault
    final ProfileService profileService
    final ChatService chatService
    final LmStudioLifecycleService lmStudioService
    final PageController pageController
    final ChatController chatController
    final ProjectController projectController
    final ProviderController providerController
    final LmStudioController lmStudioController

    private Javalin app
    private long startedAtMillis = 0L

    /**
     * Constructs CanoeServer wiring its configuration, infrastructure services, and HTTP controllers.
     * Inputs: config, eventHub, telemetryCollector, secretVault, profileService, chatService,
     *         lmStudioService, pageController, chatController, projectController,
     *         providerController, lmStudioController.
     * Output: CanoeServer instance ready to start().
     */
    CanoeServer(
        CanoeConfig config,
        EventHub eventHub,
        TelemetryCollector telemetryCollector,
        SecretVault secretVault,
        ProfileService profileService,
        ChatService chatService,
        LmStudioLifecycleService lmStudioService,
        PageController pageController,
        ChatController chatController,
        ProjectController projectController,
        ProviderController providerController,
        LmStudioController lmStudioController
    ) {
        this.config = config
        this.eventHub = eventHub
        this.telemetryCollector = telemetryCollector
        this.secretVault = secretVault
        this.profileService = profileService
        this.chatService = chatService
        this.lmStudioService = lmStudioService
        this.pageController = pageController
        this.chatController = chatController
        this.projectController = projectController
        this.providerController = providerController
        this.lmStudioController = lmStudioController
    }

    /**
     * Boots the Javalin server strictly on 127.0.0.1:<requestedPort> (0 allowed for ephemeral test sockets)
     * and starts background telemetry sampling.
     * Inputs: requestedPort (int TCP port; defaults to config.port).
     * Output: Started Javalin instance.
     */
    Javalin start(int requestedPort = config.port) {
        startedAtMillis = System.currentTimeMillis()
        // Javalin.create configures Jetty virtual threads, loopback host, and vendored classpath static assets
        app = Javalin.create { cfg ->
            cfg.showJavalinBanner = false
            cfg.useVirtualThreads = true
            cfg.jetty.defaultHost = '127.0.0.1'
            cfg.staticFiles.add { sf ->
                sf.hostedPath = '/'
                sf.directory = '/public'
                sf.location = Location.CLASSPATH
                // SecurityGuards.securityHeaders attaches strict 'self' CSP and nosniff headers to static assets
                sf.headers = SecurityGuards.securityHeaders() + ['Cache-Control': 'no-cache']
            }
        }

        // Pre-route perimeter filter enforcing CSP headers, DNS-rebinding 421, and CSRF/loopback 403
        app.before { Context ctx ->
            SecurityGuards.securityHeaders().each { String headerName, String headerValue ->
                ctx.header(headerName, headerValue)
            }
            ctx.header('Cache-Control', 'no-store')

            int boundPort = port()
            // SecurityGuards.isHostAllowed rejects any Host header other than 127.0.0.1:<port> or localhost:<port>
            if (!SecurityGuards.isHostAllowed(ctx, boundPort)) {
                ctx.status(HttpStatus.MISDIRECTED_REQUEST).result('Misdirected request')
                ctx.skipRemainingHandlers()
                return
            }
            // SecurityGuards.isMutatingMethod + isSameOriginAllowed blocks cross-origin POST/PUT/PATCH/DELETE
            if (SecurityGuards.isMutatingMethod(ctx) && !SecurityGuards.isSameOriginAllowed(ctx, boundPort)) {
                ctx.status(HttpStatus.FORBIDDEN).result('Forbidden')
                ctx.skipRemainingHandlers()
                return
            }
            ProfileSession.bind(ctx, profileService)
        }

        // Map optimistic concurrency / single-flight lock conflicts to HTTP 409 + SSE/htmx notice
        app.exception(ConflictException) { ConflictException err, Context ctx ->
            handleDomainException(ctx, HttpStatus.CONFLICT, err.message ?: 'Conflict detected.', 'is-warning')
        }

        // Map input validation errors to HTTP 400 + SSE/htmx notice
        app.exception(ValidationException) { ValidationException err, Context ctx ->
            handleDomainException(ctx, HttpStatus.BAD_REQUEST, err.message ?: 'Invalid request.', 'is-danger')
        }

        // Catch-all handler scrubbing unexpected errors before returning HTTP 500
        app.exception(Exception) { Exception err, Context ctx ->
            handleDomainException(ctx, HttpStatus.INTERNAL_SERVER_ERROR, err.message ?: 'Unexpected server error.', 'is-danger')
        }

        // Health diagnostic endpoint consumed by 'canoe status' and 'canoe stop'
        app.get('/healthz') { Context ctx ->
            Map<String, Object> lms = lmStudioService.currentState()
            // SecurityGuards.sendJson writes UTF-8 application/json
            SecurityGuards.sendJson(ctx, [
                status: 'ok',
                app: 'canoe',
                pid: ProcessHandle.current().pid(),
                port: port(),
                uptime_s: (System.currentTimeMillis() - startedAtMillis).intdiv(1000),
                active_profile_id: ProfileSession.active(ctx)?.id ?: 'prof_default',
                sse_clients: eventHub.size(),
                active_streams: telemetryCollector.forProfile(ProfileSession.active(ctx).id).snapshot(1).activeStreams,
                lmstudio_status: (Boolean.TRUE == lms.reachable) ? 'online' : 'offline'
            ])
        }

        // Persistent Server-Sent Events stream keeping browser tabs synchronized
        app.sse('/events') { client ->
            // SseClient.keepAlive holds the HTTP response open for asynchronous event pushing
            client.keepAlive()
            // EventHub.register adds the client and wires onClose cleanup
            eventHub.register(client, ProfileSession.scope(client.ctx()))
        }

        // Register all 5 modular controllers
        pageController.register(app)
        chatController.register(app)
        projectController.register(app)
        providerController.register(app)
        lmStudioController.register(app)

        // TelemetryCollector.start initializes the 5-second background hardware/LM Studio sampler
        telemetryCollector.start(5L)
        // app.start binds Jetty exclusively to 127.0.0.1
        app.start('127.0.0.1', requestedPort)
        return app
    }

    /**
     * Returns the actual listening TCP port (resolving ephemeral port 0 once started).
     * Inputs: none.
     * Output: int bound port.
     */
    int port() {
        return (app != null && app.port() > 0) ? app.port() : config.port
    }

    /**
     * Waits up to timeoutMs for an active streaming generation in chatId to complete (used in tests and clean shutdown).
     * Inputs: chatId (String), timeoutMs (long).
     * Output: boolean true if finished within timeoutMs.
     */
    boolean awaitChatCompletion(String chatId, long timeoutMs = 5000L) {
        // ChatService.awaitTurnCompletion awaits the per-chat CountDownLatch
        return chatService.awaitTurnCompletion(chatId, timeoutMs)
    }

    /**
     * Stops background telemetry sampling, closes SSE heartbeats, and shuts down Jetty cleanly.
     * Inputs: none.
     * Output: void.
     */
    void stop() {
        chatService?.shutdown()
        telemetryCollector?.stop()
        eventHub?.shutdown()
        app?.stop()
    }

    /**
     * Scrubs exception messages against SecretVault, broadcasts an SSE #notice alert, and writes the HTTP error response.
     * Inputs: ctx (Javalin Context), status (HttpStatus), rawMessage (String), tone (String Bulma notice class).
     * Output: void.
     */
    private void handleDomainException(Context ctx, HttpStatus status, String rawMessage, String tone) {
        // Redactor.redact guarantees no API key ever leaks into an error banner
        String safeMsg = Redactor.redact(rawMessage, secretVault.allSecretsForRedaction())
        // LayoutViews.notice builds an escaped notification element
        String noticeHtml = LayoutViews.notice(false, safeMsg, tone)
        if (ProfileSession.active(ctx)) eventHub.sendToSession(ctx, 'notice', noticeHtml)
        ctx.status(status)
        ctx.header('HX-Retarget', '#notice')
        ctx.header('HX-Reswap', 'innerHTML')
        SecurityGuards.sendHtml(ctx, noticeHtml)
    }
}
