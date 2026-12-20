/*
 * File: src/main/groovy/canoe/telemetry/TelemetryCollector.groovy
 * Purpose: Maintains real-time inference state (phase, active model, live decode speed,
 *          active stream counter), samples host hardware and LM Studio status into a
 *          60-point rolling history ring buffer, and builds TelemetrySnapshot objects.
 */
package canoe.telemetry

import canoe.db.TelemetryRepository
import canoe.domain.Provenance
import canoe.domain.TelemetrySnapshot
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TelemetryCollector {
    static final int MAX_HISTORY_SAMPLES = 60

    private final TelemetryRepository telemetryRepo
    private final HostHardwareProbe hardwareProbe
    private final Closure<Map<String, Object>> lmStudioStatusSupplier
    private final Closure<Void> onBackgroundTick

    private final AtomicInteger activeStreams = new AtomicInteger(0)
    private final LinkedList<Map<String, Object>> history = new LinkedList<>()
    private volatile Map<String, Object> latestHardware = [:]
    private volatile Map<String, Object> latestLmStudio = [:]
    private volatile String currentPhase = 'idle'
    private volatile String activeProviderName = 'LM Studio (Local)'
    private volatile String activeModelLabel = 'No model loaded'
    private volatile Double liveDecodeTps = null
    private volatile Double lastDecodeTps = null
    private volatile Double lastPrefillTps = null
    private volatile Integer lastTtftMs = null
    private volatile String speedProvenance = Provenance.UNAVAILABLE
    private volatile Integer contextUsedTokens = null
    private volatile Integer contextMaxTokens = null
    private volatile String contextProvenance = Provenance.UNAVAILABLE

    private ScheduledExecutorService scheduler
    private final Map<String, TelemetryCollector> workspaces = new java.util.concurrent.ConcurrentHashMap<>()
    private String profileId
    private TelemetryCollector host

    // Only the root samples hardware and LM Studio. Each profile has independent turn metrics.
    TelemetryCollector forProfile(String id) {
        return workspaces.computeIfAbsent(id) { String key ->
            TelemetryCollector child = new TelemetryCollector(telemetryRepo, null, { -> latestLmStudio })
            child.profileId = key
            child.host = this
            child.sampleOnce()
            return child
        }
    }

    void forgetProfile(String id) {
        workspaces.remove(id)
    }

    /**
     * Initializes TelemetryCollector over TelemetryRepository, HostHardwareProbe, and an LM Studio status supplier.
     * Inputs: telemetryRepo (TelemetryRepository), hardwareProbe (HostHardwareProbe),
     *         lmStudioStatusSupplier (Closure<Map> nullable), onBackgroundTick (Closure<Void> nullable).
     * Output: TelemetryCollector.
     */
    TelemetryCollector(
        TelemetryRepository telemetryRepo,
        HostHardwareProbe hardwareProbe,
        Closure<Map<String, Object>> lmStudioStatusSupplier = null,
        Closure<Void> onBackgroundTick = null
    ) {
        this.telemetryRepo = telemetryRepo
        this.hardwareProbe = hardwareProbe
        this.lmStudioStatusSupplier = lmStudioStatusSupplier
        this.onBackgroundTick = onBackgroundTick
    }

    /**
     * Starts a daemon scheduled sampler polling hardware and LM Studio state every intervalSeconds.
     * Inputs: intervalSeconds (long sampling cadence, default 5).
     * Output: void.
     */
    synchronized void start(long intervalSeconds = 5L) {
        if (scheduler != null) {
            return
        }
        // Perform one immediate sample so initial page load has fresh hardware facts
        sampleOnce()
        scheduler = Executors.newSingleThreadScheduledExecutor { Runnable r ->
            Thread t = new Thread(r, 'canoe-telemetry-sampler')
            t.daemon = true
            return t
        }
        scheduler.scheduleAtFixedRate({
            try {
                sampleOnce()
                onBackgroundTick?.call()
            } catch (Exception ignored) {
            }
        }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS)
    }

    /**
     * Stops the background telemetry sampler thread cleanly.
     * Inputs: none.
     * Output: void.
     */
    synchronized void stop() {
        scheduler?.shutdownNow()
        scheduler = null
    }

    /**
     * Executes one synchronous hardware + LM Studio status sample and appends to the 60-point ring buffer.
     * Inputs: none.
     * Output: Map<String, Object> appended sample.
     */
    Map<String, Object> sampleOnce() {
        // HostHardwareProbe.sample reads CPU, RAM, disk, and optional nvidia-smi metrics
        Map<String, Object> hw = host != null ? host.latestHardware : (hardwareProbe?.sample() ?: [:])
        latestHardware = hw
        if (lmStudioStatusSupplier != null) {
            try {
                Map<String, Object> lms = lmStudioStatusSupplier.call() ?: [:]
                latestLmStudio = lms
                if (activeStreams.get() == 0 && lms.loadedModels instanceof List && !((List) lms.loadedModels).isEmpty()) {
                    Map firstLoaded = (Map) ((List) lms.loadedModels)[0]
                    activeProviderName = 'LM Studio (Local)'
                    activeModelLabel = (firstLoaded.identifier ?: firstLoaded.id ?: firstLoaded.modelKey ?: 'Loaded model').toString()
                    if (firstLoaded.contextLength || firstLoaded.loadedContextLength) {
                        contextMaxTokens = ((firstLoaded.contextLength ?: firstLoaded.loadedContextLength) as Integer)
                    }
                }
            } catch (Exception ignored) {
            }
        }

        Map<String, Object> point = [
            t: System.currentTimeMillis(),
            decodeTps: activeStreams.get() > 0 ? liveDecodeTps : lastDecodeTps,
            ttftMs: lastTtftMs,
            cpuLoadPct: hw.cpuLoadPct,
            ramUsedGb: hw.ramUsedGb,
            gpuLoadPct: hw.gpuLoadPct,
            vramUsedGb: hw.vramUsedGb
        ]
        synchronized (history) {
            history.addLast(point)
            while (history.size() > MAX_HISTORY_SAMPLES) {
                history.removeFirst()
            }
        }
        workspaces.values().each { it.sampleOnce() }
        return point
    }

    /**
     * Marks the start of a live streaming LLM request.
     * Inputs: providerName (String), modelId (String), contextMax (Integer nullable).
     * Output: void.
     */
    void onTurnStarted(String providerName, String modelId, Integer contextMax = null) {
        activeStreams.incrementAndGet()
        activeProviderName = providerName ?: 'LLM'
        activeModelLabel = modelId ?: 'model'
        currentPhase = 'reading'
        liveDecodeTps = null
        if (contextMax != null && contextMax > 0) {
            contextMaxTokens = contextMax
        }
    }

    /**
     * Updates the live phase ('thinking' or 'generating') and rolling live decode throughput during streaming.
     * Inputs: phase (String), currentDecodeTps (Double nullable), provenance (String).
     * Output: void.
     */
    void onTurnProgress(String phase, Double currentDecodeTps = null, String provenance = Provenance.ESTIMATED) {
        if (phase) {
            currentPhase = phase
        }
        if (currentDecodeTps != null) {
            liveDecodeTps = currentDecodeTps
            // Provenance.normalize guarantees closed REA provenance strings
            speedProvenance = Provenance.normalize(provenance)
        }
    }

    /**
     * Marks the completion, cancellation, or error of an active LLM request and records final metrics.
     * Inputs: outcome (Map with state, tokensIn, tokensOut, usageSource, ttftMs, decodeTps, prefillTps, contextMax).
     * Output: void.
     */
    void onTurnFinished(Map outcome) {
        int remaining = Math.max(0, activeStreams.decrementAndGet())
        liveDecodeTps = null
        if (outcome?.decodeTps != null) {
            lastDecodeTps = outcome.decodeTps as Double
            speedProvenance = Provenance.normalize(outcome.usageSource?.toString())
        }
        if (outcome?.prefillTps != null) {
            lastPrefillTps = outcome.prefillTps as Double
        }
        if (outcome?.ttftMs != null) {
            lastTtftMs = outcome.ttftMs as Integer
        }
        if (outcome?.tokensIn != null || outcome?.tokensOut != null) {
            int used = ((outcome.tokensIn ?: 0) as int) + ((outcome.tokensOut ?: 0) as int)
            if (used > 0) {
                contextUsedTokens = used
                contextProvenance = Provenance.normalize(outcome.usageSource?.toString())
            }
        }
        if (outcome?.contextMax != null) {
            contextMaxTokens = outcome.contextMax as Integer
        }
        currentPhase = (remaining > 0) ? 'generating' : (outcome?.state == 'error' ? 'error' : 'idle')
    }

    /**
     * Updates phase explicitly during local LM Studio model load/unload operations ('loading' -> 'idle').
     * Inputs: phase (String), modelLabel (String nullable).
     * Output: void.
     */
    void setEnginePhase(String phase, String modelLabel = null) {
        workspaces.values().each { it.setEnginePhase(phase, modelLabel) }
        currentPhase = phase ?: 'idle'
        if (modelLabel) {
            activeModelLabel = modelLabel
        }
    }

    /**
     * Builds an immutable TelemetrySnapshot for Dashboard and top-bar status rendering.
     * Inputs: requestLimit (int max recent request rows, default 25).
     * Output: TelemetrySnapshot.
     */
    TelemetrySnapshot snapshot(int requestLimit = 25) {
        if (latestHardware.isEmpty()) {
            sampleOnce()
        }
        List<Map<String, Object>> historyCopy
        synchronized (history) {
            historyCopy = new ArrayList<Map<String, Object>>(history)
        }
        String phase = currentPhase
        return new TelemetrySnapshot(
            phase: phase,
            phaseLabel: labelForPhase(phase),
            activeProviderName: activeProviderName,
            activeModelLabel: activeModelLabel,
            activeStreams: activeStreams.get(),
            liveDecodeTps: liveDecodeTps,
            lastDecodeTps: lastDecodeTps,
            lastPrefillTps: lastPrefillTps,
            lastTtftMs: lastTtftMs,
            speedProvenance: speedProvenance,
            contextUsedTokens: contextUsedTokens,
            contextMaxTokens: contextMaxTokens,
            contextProvenance: contextProvenance,
            lmStudio: new LinkedHashMap<String, Object>(latestLmStudio),
            hardware: new LinkedHashMap<String, Object>(latestHardware),
            history: historyCopy,
            // TelemetryRepository.summarizeByProvider aggregates per-provider/model stats
            providerRollups: telemetryRepo != null ? telemetryRepo.summarizeByProvider(profileId) : [],
            // TelemetryRepository.listRecent fetches latest N request ledger entries
            recentRequests: telemetryRepo != null ? telemetryRepo.listRecent(requestLimit, profileId) : [],
            // TelemetryRepository.overallTotals sums total requests and reported tokens
            totals: telemetryRepo != null ? telemetryRepo.overallTotals(profileId) : [requests: 0, errors: 0, tokensIn: 0L, tokensOut: 0L, cachedTokens: 0L]
        )
    }

    /**
     * Maps internal phase code into plain UI status text.
     * Inputs: phase (String).
     * Output: Human-readable status String.
     */
    static String labelForPhase(String phase) {
        switch (phase) {
            case 'reading': return 'Reading prompt'
            case 'thinking': return 'Thinking'
            case 'generating': return 'Generating'
            case 'loading': return 'Loading model'
            case 'error': return 'Error'
            default: return 'Idle'
        }
    }
}
