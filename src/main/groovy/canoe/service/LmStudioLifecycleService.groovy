/*
 * File: src/main/groovy/canoe/service/LmStudioLifecycleService.groovy
 * Purpose: Coordinates local LM Studio server inspection, start/stop controls, disk and
 *          loaded model discovery, two-phase 90-second --estimate-only resource review,
 *          and single-flight model loading/unloading.
 */
package canoe.service

import canoe.db.AuditRepository
import canoe.db.ProviderRepository
import canoe.domain.ConflictException
import canoe.domain.Ids
import canoe.domain.ProviderConnection
import canoe.domain.ValidationException
import canoe.lmstudio.LmStudioCli
import canoe.lmstudio.LmStudioRestClient
import canoe.lmstudio.LoadReviewStore
import canoe.secrets.SecretVault
import canoe.telemetry.TelemetryCollector
import java.util.concurrent.atomic.AtomicBoolean

class LmStudioLifecycleService {
    private final LmStudioCli cli
    private final LmStudioRestClient restClient
    private final LoadReviewStore reviewStore
    private final ProviderRepository providerRepo
    private final SecretVault secretVault
    private final AuditRepository auditRepo
    private final AtomicBoolean loadInFlight = new AtomicBoolean(false)
    private TelemetryCollector telemetryCollector

    private volatile Map<String, Object> cachedState = [:]

    /**
     * Constructs LmStudioLifecycleService over CLI, REST client, review store, and repositories.
     * Inputs: cli (LmStudioCli), restClient (LmStudioRestClient), reviewStore (LoadReviewStore),
     *         providerRepo (ProviderRepository), secretVault (SecretVault), auditRepo (AuditRepository).
     * Output: LmStudioLifecycleService.
     */
    LmStudioLifecycleService(
        LmStudioCli cli,
        LmStudioRestClient restClient,
        LoadReviewStore reviewStore,
        ProviderRepository providerRepo,
        SecretVault secretVault,
        AuditRepository auditRepo
    ) {
        this.cli = cli
        this.restClient = restClient
        this.reviewStore = reviewStore
        this.providerRepo = providerRepo
        this.secretVault = secretVault
        this.auditRepo = auditRepo
    }

    /**
     * Binds TelemetryCollector post-construction so load lifecycle transitions update dashboard state.
     * Inputs: collector (TelemetryCollector).
     * Output: void.
     */
    void bindTelemetry(TelemetryCollector collector) {
        this.telemetryCollector = collector
    }

    /**
     * Returns the most recent cached LM Studio state, refreshing once if never sampled.
     * Inputs: none.
     * Output: Map<String, Object> LM Studio runtime snapshot.
     */
    Map<String, Object> currentState() {
        if (cachedState.isEmpty()) {
            return refreshState()
        }
        return cachedState
    }

    /**
     * Probes LM Studio REST endpoints and (when present) lms CLI to build an authoritative local model inventory,
     * syncing discovered models into 'conn_lmstudio' for the Chat model picker.
     * Inputs: none.
     * Output: Map<String, Object> with cliAvailable, cliPath, serverRunning, reachable, baseUrl, downloadedModels, loadedModels, loadInFlight.
     */
    Map<String, Object> refreshState() {
        ProviderConnection conn = providerRepo.findById('conn_lmstudio', secretVault)
        String baseUrl = conn?.baseUrl ?: 'http://127.0.0.1:1234/v1'
        String apiKey = secretVault.getKey(conn?.credentialRef)

        // LmStudioRestClient.inspectServerModels queries /api/v0/models with /v1/models fallback
        Map<String, Object> httpProbe = restClient.inspectServerModels(baseUrl, apiKey)
        boolean reachable = Boolean.TRUE == httpProbe.reachable

        // LmStudioCli.serverStatus checks 'lms server status --json' when lms binary is installed
        Map<String, Object> cliStatus = cli.serverStatus()
        List<Map<String, Object>> downloaded = cli.listDownloadedModels()
        List<Map<String, Object>> cliLoaded = cli.listLoadedModels()

        // Merge loaded models from CLI 'lms ps' and HTTP '/api/v0/models'
        Map<String, Map<String, Object>> mergedLoaded = new LinkedHashMap<>()
        for (Map m : cliLoaded) {
            String id = (m.identifier ?: m.modelKey ?: '').toString()
            if (id) {
                mergedLoaded[id] = new LinkedHashMap<String, Object>(m)
            }
        }
        for (Map m : ((List<Map>) (httpProbe.loadedModels ?: []))) {
            String id = (m.id ?: '').toString()
            if (id) {
                Map existing = mergedLoaded[id] ?: [:]
                mergedLoaded[id] = existing + [
                    identifier: existing.identifier ?: id,
                    modelKey: existing.modelKey ?: id,
                    arch: m.arch,
                    quantization: m.quantization,
                    contextLength: existing.contextLength ?: m.loadedContextLength ?: m.maxContextLength,
                    status: 'loaded'
                ]
            }
        }

        // Sync loaded + HTTP-advertised models into conn_lmstudio so Chat model picker stays current
        if (conn != null) {
            List<Map> syncModels = []
            mergedLoaded.values().each { Map lm ->
                String mid = lm.identifier.toString()
                syncModels << [id: mid, name: mid, contextMax: lm.contextLength, source: 'discovered']
            }
            ((List<Map>) (httpProbe.models ?: [])).each { Map hm ->
                String mid = hm.id?.toString()
                if (mid && !syncModels.any { it.id == mid }) {
                    syncModels << [id: mid, name: mid, contextMax: hm.maxContextLength, source: 'discovered']
                }
            }
            if (!syncModels.isEmpty()) {
                providerRepo.replaceDiscoveredModels('conn_lmstudio', syncModels)
            }
            providerRepo.updateHealth(
                'conn_lmstudio',
                reachable ? 'ok' : 'offline',
                reachable ? "Connected (${mergedLoaded.size()} loaded)" : 'LM Studio HTTP server is not reachable'
            )
        }

        Map<String, Object> state = [
            cliAvailable: cli.isAvailable(),
            cliPath: cli.binaryPath(),
            serverRunning: reachable || (Boolean.TRUE == cliStatus.running),
            reachable: reachable,
            baseUrl: baseUrl,
            downloadedModels: downloaded,
            loadedModels: new ArrayList<Map<String, Object>>(mergedLoaded.values()),
            loadInFlight: loadInFlight.get(),
            launchConfig: getLaunchConfig()
        ]
        cachedState = state
        return state
    }

    /**
     * Loads the persisted local LM Studio launcher configuration from ProviderRepository.
     * Inputs: none.
     * Output: Map<String, Object> launch configuration.
     */
    Map<String, Object> getLaunchConfig() {
        // ProviderRepository.loadLmStudioLaunchConfig returns defaults when no row exists
        return providerRepo.loadLmStudioLaunchConfig()
    }

    /**
     * Validates and persists local LM Studio launcher settings (modelKey, contextLength, gpuOffload,
     * parallel, ttlSeconds, speculativeDraftMtp, replaceLoaded, identifier, serverPort) to SQLite.
     * Inputs: params (Map launcher form parameters).
     * Output: Persisted Map<String, Object>.
     */
    Map<String, Object> saveLaunchConfig(Map params) {
        String modelKey = (params?.modelKey ?: '').toString().trim()
        if (modelKey && !Ids.isValidModelKey(modelKey)) {
            throw new ValidationException('Select a valid local model key.')
        }

        int ctx = parseBoundedInt(params?.contextLength, 32768, 512, 262144, 'Context length')
        String gpu = (params?.gpuOffload ?: 'auto').toString().trim().toLowerCase(Locale.ROOT)
        if (!(gpu in ['auto', 'max', 'off']) && !(gpu ==~ /^(0(\.\d{1,2})?|1(\.0{1,2})?)$/)) {
            throw new ValidationException('GPU offload must be auto, max, off, or a ratio between 0.0 and 1.0.')
        }
        int par = parseBoundedInt(params?.parallel, 1, 1, 16, 'Parallel slot count')
        int ttl = parseBoundedInt(params?.ttlSeconds, 0, 0, 86400, 'Idle TTL')
        if (ttl != 0 && ttl < 60) {
            throw new ValidationException('Idle TTL must be 0 (off) or between 60 and 86400 seconds.')
        }

        String ident = (params?.identifier ?: '').toString().trim()
        if (ident && !Ids.isValidRuntimeIdentifier(ident)) {
            throw new ValidationException('Custom model identifier may contain only letters, digits, dots, underscores, and hyphens.')
        }
        int srvPort = parseBoundedInt(params?.serverPort, 1234, 1024, 65535, 'LM Studio server port')

        Map saved = providerRepo.saveLmStudioLaunchConfig([
            modelKey: modelKey,
            contextLength: ctx,
            gpuOffload: gpu,
            parallel: par,
            ttlSeconds: ttl,
            speculativeDraftMtp: (Boolean.TRUE == params?.speculativeDraftMtp || params?.speculativeDraftMtp?.toString() == '1'),
            replaceLoaded: (params?.replaceLoaded == null) ? true : (Boolean.TRUE == params.replaceLoaded || params.replaceLoaded.toString() == '1'),
            identifier: ident,
            serverPort: srvPort
        ])
        if (!cachedState.isEmpty()) {
            cachedState = new LinkedHashMap<String, Object>(cachedState) + [launchConfig: saved]
        }
        auditRepo?.append('lmstudio.config.save', modelKey ?: 'defaults', true, "ctx=${ctx}, gpu=${gpu}, parallel=${par}, ttl=${ttl}")
        return saved
    }

    /**
     * Starts or stops the local LM Studio HTTP server via lms CLI.
     * Inputs: action (String 'start' or 'stop'), port (int TCP port for start).
     * Output: Map with ok (boolean), message (String), state (Map).
     */
    Map<String, Object> controlServer(String action, int port = 1234) {
        Map res
        if (action == 'start') {
            res = cli.startServer(port)
        } else if (action == 'stop') {
            res = cli.stopServer()
        } else {
            throw new ValidationException("Unsupported server action: ${action}")
        }
        auditRepo?.append("lmstudio.server.${action}", "port:${port}", res.ok as boolean, res.message.toString())
        Map refreshed = refreshState()
        return [ok: res.ok, message: res.message, state: refreshed]
    }

    /**
     * Runs Phase 1 ('Estimate Resources') via 'lms load --estimate-only' and stores a 90 s review token.
     * Inputs: params (Map launch parameters).
     * Output: Map containing ok, reviewId, estimateText, params, expiresAtMillis.
     */
    Map<String, Object> planModelLoad(Map params) {
        Map est = cli.estimateLoad(params)
        // LoadReviewStore.createReview mints a 90-second single-use review receipt
        Map receipt = reviewStore.createReview(params, est.estimateText?.toString())
        auditRepo?.append('lmstudio.load.plan', params.modelKey?.toString() ?: '', est.ok as boolean, est.estimateText?.toString() ?: '')
        return [
            ok: est.ok,
            reviewId: receipt.reviewId,
            estimateText: receipt.estimateText,
            params: receipt.params,
            expiresAtMillis: receipt.expiresAtMillis
        ]
    }

    /**
     * Runs Phase 2 ('Launch Model') under a single-flight lock after verifying reviewId (or explicit directConfirm).
     * Inputs: params (Map launch parameters), reviewId (String nullable), directConfirm (boolean).
     * Output: Map with ok (boolean), message (String), state (Map).
     */
    Map<String, Object> executeModelLoad(Map params, String reviewId, boolean directConfirm = false) {
        if (!directConfirm) {
            // LoadReviewStore.consumeReview validates single-use, 90 s TTL, and parameter match
            reviewStore.consumeReview(reviewId, params)
        }
        if (!loadInFlight.compareAndSet(false, true)) {
            throw new ConflictException('Another LM Studio model load is already in progress. Wait for it to finish.')
        }

        String modelKey = (params?.modelKey ?: '').toString().trim()
        telemetryCollector?.setEnginePhase('loading', modelKey)
        try {
            boolean replaceLoaded = Boolean.TRUE == params?.replaceLoaded || params?.replaceLoaded?.toString() == '1'
            if (replaceLoaded) {
                cli.unloadModel('__all__')
            }
            Map loadRes = cli.loadModel(params)
            if (loadRes.ok) {
                saveLaunchConfig(params)
            }
            auditRepo?.append('lmstudio.load.execute', modelKey, loadRes.ok as boolean, loadRes.message.toString())
            Map refreshed = refreshState()
            telemetryCollector?.setEnginePhase(loadRes.ok ? 'idle' : 'error', (params?.identifier ?: modelKey).toString())
            return [ok: loadRes.ok, message: loadRes.message, state: refreshed]
        } finally {
            loadInFlight.set(false)
        }
    }

    /**
     * Unloads one loaded model identifier or all resident models ('__all__').
     * Inputs: identifierOrAll (String).
     * Output: Map with ok (boolean), message (String), state (Map).
     */
    Map<String, Object> unloadModel(String identifierOrAll) {
        Map res = cli.unloadModel(identifierOrAll)
        auditRepo?.append('lmstudio.unload', identifierOrAll, res.ok as boolean, res.message.toString())
        Map refreshed = refreshState()
        telemetryCollector?.setEnginePhase('idle', refreshed.loadedModels ? refreshed.loadedModels[0].identifier?.toString() : 'No model loaded')
        return [ok: res.ok, message: res.message, state: refreshed]
    }

    /**
     * Parses an integer parameter with default fallback and inclusive range validation.
     */
    private static int parseBoundedInt(Object raw, int defaultVal, int min, int max, String label) {
        String clean = (raw == null ? '' : raw.toString().trim())
        if (!clean) {
            return defaultVal
        }
        if (!clean.isInteger()) {
            throw new ValidationException("${label} must be an integer between ${min} and ${max}.")
        }
        int val = Integer.parseInt(clean)
        if (val < min || val > max) {
            throw new ValidationException("${label} must be between ${min} and ${max}.")
        }
        return val
    }
}
