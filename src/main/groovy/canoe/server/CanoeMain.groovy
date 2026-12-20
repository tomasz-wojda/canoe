/*
 * File: src/main/groovy/canoe/server/CanoeMain.groovy
 * Purpose: Command-line entrypoint and composition root for Canoe. Wires SQLite WAL persistence,
 *          SchemaMigrator, SecretVault, repositories, protocol adapters, LM Studio CLI/REST
 *          services, TelemetryCollector, EventHub, and CanoeServer, and implements the
 *          'start', 'status', 'open', and 'stop' CLI lifecycle subcommands.
 */
package canoe.server

import canoe.config.CanoeConfig
import canoe.config.PlatformPaths
import canoe.db.AuditRepository
import canoe.db.ChatRepository
import canoe.db.MetaPromptRepository
import canoe.db.ProfileRepository
import canoe.db.ProjectRepository
import canoe.db.ProviderRepository
import canoe.db.SchemaMigrator
import canoe.db.SqliteDatabase
import canoe.db.TelemetryRepository
import canoe.events.EventHub
import canoe.lmstudio.BoundedProcessRunner
import canoe.lmstudio.LmStudioCli
import canoe.lmstudio.LmStudioRestClient
import canoe.lmstudio.LoadReviewStore
import canoe.providers.LlmHttpClient
import canoe.providers.ProviderGateway
import canoe.secrets.AtomicFiles
import canoe.secrets.SecretVault
import canoe.service.ChatService
import canoe.service.LmStudioLifecycleService
import canoe.service.ProfileService
import canoe.service.ProjectService
import canoe.service.ProviderService
import canoe.telemetry.HostHardwareProbe
import canoe.telemetry.TelemetryCollector
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

class CanoeMain {

    /**
     * Parses CLI flags and executes the requested subcommand ('start', 'status', 'open', or 'stop').
     * Inputs: args (String[] CLI arguments).
     * Output: void.
     */
    static void main(String[] args) {
        File workspace = new File(System.getProperty('user.dir', '.')).canonicalFile
        // CanoeConfig.fromArgsAndEnv resolves subcommand, port, dataDir, and binary paths
        CanoeConfig config = CanoeConfig.fromArgsAndEnv(workspace, (args ?: ([] as String[])).toList(), System.getenv())

        switch (config.command) {
            case 'status':
                System.exit(runStatus(config))
                return
            case 'open':
                System.exit(runOpen(config))
                return
            case 'stop':
                System.exit(runStop(config))
                return
            default:
                runStart(config)
        }
    }

    /**
     * Assembles the complete CanoeServer dependency graph over the supplied CanoeConfig without starting sockets yet.
     * Used by both 'canoe start' and in-process integration tests (`CanoeServerContractAndPerfTest`).
     * Inputs: config (CanoeConfig).
     * Output: Fully wired CanoeServer instance.
     */
    static CanoeServer createServer(CanoeConfig config) {
        config.dataDir.mkdirs()
        config.logsDir().mkdirs()

        SqliteDatabase db = new SqliteDatabase(config.sqliteFile())
        // SchemaMigrator.migrateAndSeed creates schema v2 tables, FTS5 index, and Default/LM Studio seeds
        SchemaMigrator.migrateAndSeed(db)

        SecretVault secretVault = new SecretVault(config.secretsFile())
        AuditRepository auditRepo = new AuditRepository(config.auditLogFile(), secretVault)

        ProfileRepository profileRepo = new ProfileRepository(db)
        ProjectRepository projectRepo = new ProjectRepository(db)
        MetaPromptRepository metaPromptRepo = new MetaPromptRepository(db)
        ProviderRepository providerRepo = new ProviderRepository(db)
        ChatRepository chatRepo = new ChatRepository(db)
        TelemetryRepository telemetryRepo = new TelemetryRepository(db)

        LlmHttpClient httpClient = new LlmHttpClient()
        ProviderGateway gateway = new ProviderGateway(httpClient)
        BoundedProcessRunner processRunner = new BoundedProcessRunner()
        LmStudioCli lmsCli = new LmStudioCli(config.lmsBinary, processRunner)
        LmStudioRestClient lmsRest = new LmStudioRestClient(httpClient)
        LoadReviewStore reviewStore = new LoadReviewStore()

        LmStudioLifecycleService lmStudioService = new LmStudioLifecycleService(
            lmsCli,
            lmsRest,
            reviewStore,
            providerRepo,
            secretVault,
            auditRepo
        )

        EventHub eventHub = new EventHub()
        HostHardwareProbe hardwareProbe = new HostHardwareProbe(config.workspace, config.nvidiaSmiBinary, processRunner)

        PageController[] pageRef = new PageController[1]
        TelemetryCollector telemetryCollector = new TelemetryCollector(
            telemetryRepo,
            hardwareProbe,
            { -> lmStudioService.refreshState() },
            { ->
                if (eventHub.size() > 0 && pageRef[0] != null) {
                    pageRef[0].broadcastDashboard()
                }
            }
        )
        // LmStudioLifecycleService.bindTelemetry links model load/unload phase transitions to Dashboard
        lmStudioService.bindTelemetry(telemetryCollector)

        ProfileService profileService = new ProfileService(profileRepo, auditRepo)
        ProjectService projectService = new ProjectService(projectRepo, metaPromptRepo, auditRepo)
        ProviderService providerService = new ProviderService(providerRepo, secretVault, gateway, auditRepo)
        ChatService chatService = new ChatService(
            profileRepo,
            projectRepo,
            metaPromptRepo,
            chatRepo,
            providerService,
            lmStudioService,
            secretVault,
            gateway,
            telemetryRepo,
            telemetryCollector,
            eventHub,
            auditRepo
        )

        PageController pageController = new PageController(
            profileService,
            projectService,
            chatService,
            providerService,
            lmStudioService,
            telemetryCollector,
            eventHub
        )
        pageRef[0] = pageController

        ChatController chatController = new ChatController(chatService, pageController)
        ProjectController projectController = new ProjectController(projectService, pageController)
        ProviderController providerController = new ProviderController(providerService, secretVault, pageController)
        LmStudioController lmStudioController = new LmStudioController(lmStudioService, telemetryCollector, eventHub, pageController)

        return new CanoeServer(
            config,
            eventHub,
            telemetryCollector,
            secretVault,
            profileService,
            chatService,
            lmStudioService,
            pageController,
            chatController,
            projectController,
            providerController,
            lmStudioController
        )
    }

    /**
     * Checks singleton server lock, starts CanoeServer on 127.0.0.1, writes .canoe/server.json,
     * and optionally launches the user's local browser.
     * Inputs: config (CanoeConfig).
     * Output: void.
     */
    static void runStart(CanoeConfig config) {
        Map existing = inspectExistingSession(config)
        if (existing.running) {
            String existingUrl = "http://127.0.0.1:${existing.port}"
            println("Canoe is already running (PID ${existing.pid}) at ${existingUrl}")
            if (config.autoOpenBrowser) {
                openBrowser(existingUrl)
            }
            return
        }

        // Own the data directory before recovering interrupted work or opening the vault.
        config.dataDir.mkdirs()
        def lockFile = new RandomAccessFile(new File(config.dataDir, 'server.lock'), 'rw')
        def lock = lockFile.channel.tryLock()
        if (lock == null) {
            lockFile.close()
            throw new IllegalStateException('Another Canoe process owns this data directory.')
        }
        CanoeServer server
        try {
            server = createServer(config)
            recoverInterruptedTurns(new SqliteDatabase(config.sqliteFile()))
            server.start(config.port)
        } catch (Throwable failure) {
            lockFile.close()
            throw failure
        }
        int boundPort = server.port()
        long myPid = ProcessHandle.current().pid()
        String url = "http://127.0.0.1:${boundPort}"

        Map sessionRecord = [
            pid: myPid,
            host: '127.0.0.1',
            port: boundPort,
            url: url,
            started_at: Instant.now().toString()
        ]
        // AtomicFiles.writeAtomic writes .canoe/server.json safely on Windows and POSIX
        try {
            AtomicFiles.writeAtomic(config.serverSessionFile(), JsonOutput.prettyPrint(JsonOutput.toJson(sessionRecord)) + '\n', true)
        } catch (Throwable failure) {
            try { server.stop() } finally { lockFile.close() }
            throw failure
        }

        Runtime.runtime.addShutdownHook(new Thread({
            try {
                server.stop()
            } catch (Exception ignored) {
            }
            try {
                File sf = config.serverSessionFile()
                if (sf.isFile()) {
                    sf.delete()
                }
            } catch (Exception ignored) {
            }
            lockFile.close()
        }, 'canoe-shutdown-hook'))

        println("Canoe running on ${url} (PID ${myPid}, data: ${config.dataDir.absolutePath})")
        if (config.autoOpenBrowser) {
            openBrowser(url)
        }
    }

    // Called only by the single CLI instance holding the workspace lock.
    static void recoverInterruptedTurns(SqliteDatabase db) {
        db.withTransaction { sql ->
            sql.executeUpdate("UPDATE chat_messages SET state='error', finish_reason='error', error_code='interrupted', error_message='Generation interrupted by a server restart.' WHERE role='assistant' AND state='streaming'")
            sql.executeUpdate("UPDATE request_telemetry SET state='error', finish_reason='interrupted', finished_at=? WHERE finished_at IS NULL", [Instant.now().toString()])
        }
    }

    /**
     * Queries /healthz on the running Canoe instance and prints status details.
     * Inputs: config (CanoeConfig).
     * Output: int exit code (0 when running, 1 when stopped).
     */
    static int runStatus(CanoeConfig config) {
        Map existing = inspectExistingSession(config)
        if (!existing.running) {
            println('Canoe is not running.')
            return 1
        }
        println("Canoe is running at http://127.0.0.1:${existing.port} (PID ${existing.pid}) — ${JsonOutput.toJson(existing.health)}")
        return 0
    }

    /**
     * Opens the active Canoe URL in the default desktop browser if Canoe is running.
     * Inputs: config (CanoeConfig).
     * Output: int exit code (0 on success, 1 when server is not running).
     */
    static int runOpen(CanoeConfig config) {
        Map existing = inspectExistingSession(config)
        int targetPort = existing.running ? (existing.port as int) : config.port
        if (!existing.running) {
            println("Canoe is not running on port ${targetPort}. Run 'bin/canoe start' first.")
            return 1
        }
        String url = "http://127.0.0.1:${targetPort}"
        openBrowser(url)
        println("Opened ${url}")
        return 0
    }

    /**
     * Terminates a running Canoe instance recorded in .canoe/server.json after verifying /healthz identity.
     * Inputs: config (CanoeConfig).
     * Output: int exit code (0 when stopped).
     */
    static int runStop(CanoeConfig config) {
        Map existing = inspectExistingSession(config)
        if (!existing.running) {
            if (config.serverSessionFile().isFile()) {
                println('Could not verify the recorded Canoe process. No process was stopped.')
                return 1
            }
            println('Canoe is already stopped.')
            return 0
        }
        long targetPid = existing.pid as long
        // ProcessHandle.of locates the OS process handle by PID
        Optional<ProcessHandle> handleOpt = ProcessHandle.of(targetPid)
        if (handleOpt.isPresent()) {
            ProcessHandle handle = handleOpt.get()
            handle.destroy()
            long deadline = System.currentTimeMillis() + 10000L
            while (handle.isAlive() && System.currentTimeMillis() < deadline) {
                Thread.sleep(80L)
            }
            if (handle.isAlive()) {
                println('Canoe is still shutting down. Check status again before restarting.')
                return 1
            }
        }
        File sf = config.serverSessionFile()
        if (sf.isFile()) {
            sf.delete()
        }
        println("Stopped Canoe (PID ${targetPid}).")
        return 0
    }

    /**
     * Inspects .canoe/server.json and verifies both OS process liveness and HTTP /healthz identity.
     * Inputs: config (CanoeConfig).
     * Output: Map with running (boolean), pid (Long), port (Integer), health (Map).
     */
    static Map<String, Object> inspectExistingSession(CanoeConfig config) {
        File sf = config.serverSessionFile()
        int checkPort = config.port
        Long recordedPid = null

        if (sf.isFile()) {
            try {
                // AtomicFiles.readText safely reads UTF-8 JSON content
                Object parsed = new JsonSlurper().parseText(AtomicFiles.readText(sf, '{}'))
                if (parsed instanceof Map) {
                    if (parsed.port instanceof Number) {
                        checkPort = ((Number) parsed.port).intValue()
                    }
                    if (parsed.pid instanceof Number) {
                        recordedPid = ((Number) parsed.pid).longValue()
                    }
                }
            } catch (Exception ignored) {
            }
        }

        Map health = probeHealthz(checkPort)
        if (health?.status == 'ok' && health.app == 'canoe' && health.port == checkPort &&
                recordedPid != null && recordedPid > 0 && health.pid == recordedPid) {
            long healthPid = recordedPid
            return [running: true, pid: healthPid, port: checkPort, health: health]
        }
        return [running: false, pid: recordedPid, port: checkPort, health: null]
    }

    /**
     * Performs a bounded 1.2-second loopback GET against http://127.0.0.1:<port>/healthz.
     * Inputs: port (int).
     * Output: Parsed JSON Map when reachable and valid; null otherwise.
     */
    private static Map<String, Object> probeHealthz(int port) {
        if (port <= 0) {
            return null
        }
        try {
            HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(1000))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:${port}/healthz"))
                .timeout(Duration.ofMillis(1200))
                .GET()
                .build()
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString())
            if (resp.statusCode() == 200) {
                Object parsed = new JsonSlurper().parseText(resp.body())
                if (parsed instanceof Map) {
                    return (Map<String, Object>) parsed
                }
            }
        } catch (Exception ignored) {
        }
        return null
    }

    /**
     * Launches the user's system browser pointing to url across Windows, macOS, and Linux without throwing on headless hosts.
     * Inputs: url (String loopback http://127.0.0.1:<port> URL).
     * Output: void.
     */
    private static void openBrowser(String url) {
        try {
            if (!GraphicsEnvironment.isHeadless() && Desktop.isDesktopSupported()) {
                Desktop desktop = Desktop.getDesktop()
                if (desktop.isSupported(Desktop.Action.BROWSE)) {
                    desktop.browse(URI.create(url))
                    return
                }
            }
            // PlatformPaths.isWindows selects Windows rundll32 url.dll handler when AWT Desktop is unavailable
            if (PlatformPaths.isWindows()) {
                new ProcessBuilder(['rundll32', 'url.dll,FileProtocolHandler', url]).start()
            }
        } catch (Exception ignored) {
        }
    }
}
