/*
 * File: src/main/groovy/canoe/server/LmStudioController.groovy
 * Purpose: Exposes Tab 3 HTTP routes for the Local LM Studio Model Launcher & Server Controls:
 *          live model/status rescanning, 'lms server start|stop', Phase 1 '--estimate-only'
 *          90-second resource review planning, Phase 2 single-flight model loading/switching,
 *          and model unloading.
 */
package canoe.server

import canoe.events.EventHub
import canoe.service.LmStudioLifecycleService
import canoe.telemetry.TelemetryCollector
import canoe.views.LayoutViews
import canoe.views.ModelSettingsViews
import io.javalin.Javalin
import io.javalin.http.Context

class LmStudioController {
    private final LmStudioLifecycleService lmStudioService
    private final TelemetryCollector telemetryCollector
    private final EventHub eventHub
    private final PageController pageController

    /**
     * Constructs LmStudioController over LmStudioLifecycleService, TelemetryCollector, EventHub, and PageController.
     * Inputs: lmStudioService, telemetryCollector, eventHub, pageController.
     * Output: LmStudioController instance.
     */
    LmStudioController(
        LmStudioLifecycleService lmStudioService,
        TelemetryCollector telemetryCollector,
        EventHub eventHub,
        PageController pageController
    ) {
        this.lmStudioService = lmStudioService
        this.telemetryCollector = telemetryCollector
        this.eventHub = eventHub
        this.pageController = pageController
    }

    /**
     * Registers all /lmstudio/* HTTP routes onto Javalin.
     * Inputs: app (Javalin server).
     * Output: void.
     */
    void register(Javalin app) {
        app.post('/lmstudio/refresh') { Context ctx -> handleRefresh(ctx) }
        app.post('/lmstudio/server') { Context ctx -> handleServerControl(ctx) }
        app.post('/lmstudio/config') { Context ctx -> handleSaveConfig(ctx) }
        app.post('/lmstudio/load-plan') { Context ctx -> handleLoadPlan(ctx) }
        app.post('/lmstudio/load') { Context ctx -> handleLoadExecute(ctx) }
        app.post('/lmstudio/unload') { Context ctx -> handleUnload(ctx) }
    }

    /**
     * Rescans LM Studio HTTP (/api/v0/models & /v1/models) and local lms CLI inventory,
     * broadcasting updated fragments to Models & Providers, Dashboard, and the Top Bar.
     * Inputs: ctx (Javalin Context).
     * Output: void.
     */
    void handleRefresh(Context ctx) {
        // LmStudioLifecycleService.refreshState probes REST + CLI and syncs conn_lmstudio models
        Map<String, Object> state = lmStudioService.refreshState()
        // TelemetryCollector.sampleOnce captures fresh hardware and LM Studio telemetry immediately
        telemetryCollector.sampleOnce()

        String panelHtml = ModelSettingsViews.lmStudioPanel(state)
        eventHub.sendToSession(ctx, 'lms-panel', panelHtml)
        pageController.broadcastDashboard()

        if (ctx.header('HX-Target') == 'notice') {
            String msg = (Boolean.TRUE == state.reachable)
                ? "Refreshed LM Studio status (${((List) (state.loadedModels ?: [])).size()} model(s) loaded)."
                : 'Refreshed status (LM Studio HTTP server is currently offline).'
            SecurityGuards.sendHtml(ctx, LayoutViews.notice(true, msg))
            return
        }
        SecurityGuards.sendHtml(ctx, panelHtml)
    }

    /**
     * Starts or stops the local LM Studio HTTP server via lms CLI.
     * Inputs: ctx (Javalin Context with formParams 'action' and optional 'port').
     * Output: void.
     */
    void handleServerControl(Context ctx) {
        String action = (ctx.formParam('action') ?: '').trim().toLowerCase(Locale.ROOT)
        String portRaw = (ctx.formParam('port') ?: '1234').trim()
        int port = portRaw.isInteger() ? Integer.parseInt(portRaw) : 1234

        // LmStudioLifecycleService.controlServer runs 'lms server start|stop'
        Map<String, Object> res = lmStudioService.controlServer(action, port)
        telemetryCollector.sampleOnce()

        String panelHtml = ModelSettingsViews.lmStudioPanel(res.state as Map<String, Object>)
        eventHub.sendToSession(ctx, 'lms-panel', panelHtml)
        pageController.broadcastDashboard()
        pageController.broadcastNotice(ctx, res.ok as boolean, res.message?.toString() ?: 'LM Studio server updated.')
        SecurityGuards.sendHtml(ctx, panelHtml)
    }

    /**
     * Validates and saves local LM Studio launcher configuration options to SQLite.
     * Inputs: ctx (Javalin Context with launch form parameters).
     * Output: void.
     */
    void handleSaveConfig(Context ctx) {
        Map<String, Object> params = extractLaunchParams(ctx)
        String portRaw = (ctx.formParam('serverPort') ?: '1234').trim()
        if (portRaw) {
            params.serverPort = portRaw
        }
        // LmStudioLifecycleService.saveLaunchConfig validates bounds and persists to SQLite
        lmStudioService.saveLaunchConfig(params)
        Map<String, Object> state = lmStudioService.currentState()

        String panelHtml = ModelSettingsViews.lmStudioPanel(state)
        eventHub.sendToSession(ctx, 'lms-panel', panelHtml)
        pageController.broadcastNotice(ctx, true, 'Saved local LM Studio launcher configuration.')
        SecurityGuards.sendHtml(ctx, panelHtml)
    }

    /**
     * Executes Phase 1 ('1. Estimate Resources') via 'lms load --estimate-only' and returns
     * the 90-second single-use review receipt card inside #lmstudio-review-slot.
     * Inputs: ctx (Javalin Context with launch form parameters).
     * Output: void.
     */
    void handleLoadPlan(Context ctx) {
        Map<String, Object> params = extractLaunchParams(ctx)
        // LmStudioLifecycleService.planModelLoad executes --estimate-only and mints a 90 s reviewId
        Map<String, Object> planResult = lmStudioService.planModelLoad(params)
        SecurityGuards.sendHtml(ctx, ModelSettingsViews.loadReviewCard(planResult))
    }

    /**
     * Executes Phase 2 ('2. Confirm & Launch Reviewed Model' or 'Direct Launch Model') under
     * single-flight concurrency protection.
     * Inputs: ctx (Javalin Context with launch form parameters plus 'reviewId' or 'directConfirm').
     * Output: void.
     */
    void handleLoadExecute(Context ctx) {
        Map<String, Object> params = extractLaunchParams(ctx)
        String reviewId = ctx.formParam('reviewId')?.trim()
        boolean directConfirm = (ctx.formParam('directConfirm') == '1' || ctx.formParam('directConfirm') == 'true')

        // LmStudioLifecycleService.executeModelLoad verifies reviewId / lock and executes 'lms load -y'
        Map<String, Object> res = lmStudioService.executeModelLoad(params, reviewId, directConfirm)
        telemetryCollector.sampleOnce()

        String panelHtml = ModelSettingsViews.lmStudioPanel(res.state as Map<String, Object>)
        eventHub.sendToSession(ctx, 'lms-panel', panelHtml)
        pageController.broadcastDashboard()
        pageController.broadcastNotice(ctx, res.ok as boolean, res.message?.toString() ?: 'Model load finished.')

        if (ctx.header('HX-Target') == 'notice') {
            SecurityGuards.sendHtml(ctx, LayoutViews.notice(res.ok as boolean, res.message?.toString() ?: 'Model load finished.'))
            return
        }
        SecurityGuards.sendHtml(ctx, panelHtml)
    }

    /**
     * Unloads a resident LM Studio model identifier or all loaded models ('__all__').
     * Inputs: ctx (Javalin Context with formParam 'identifier').
     * Output: void.
     */
    void handleUnload(Context ctx) {
        String identifier = (ctx.formParam('identifier') ?: '').trim()
        // LmStudioLifecycleService.unloadModel runs 'lms unload <id>' or 'lms unload --all'
        Map<String, Object> res = lmStudioService.unloadModel(identifier)
        telemetryCollector.sampleOnce()

        String panelHtml = ModelSettingsViews.lmStudioPanel(res.state as Map<String, Object>)
        eventHub.sendToSession(ctx, 'lms-panel', panelHtml)
        pageController.broadcastDashboard()
        pageController.broadcastNotice(ctx, res.ok as boolean, res.message?.toString() ?: 'Model unloaded.')
        SecurityGuards.sendHtml(ctx, panelHtml)
    }

    /**
     * Extracts canonical LM Studio launch parameters from form inputs matching LoadReviewStore.signatureOf.
     * Inputs: ctx (Javalin Context).
     * Output: Map<String, Object> launch parameter map.
     */
    private static Map<String, Object> extractLaunchParams(Context ctx) {
        return [
            modelKey: (ctx.formParam('modelKey') ?: '').trim(),
            contextLength: (ctx.formParam('contextLength') ?: '').trim(),
            gpuOffload: (ctx.formParam('gpuOffload') ?: 'auto').trim(),
            parallel: (ctx.formParam('parallel') ?: '1').trim(),
            ttlSeconds: (ctx.formParam('ttlSeconds') ?: '0').trim(),
            speculativeDraftMtp: (ctx.formParam('speculativeDraftMtp') == '1' || ctx.formParam('speculativeDraftMtp') == 'true') ? '1' : '0',
            replaceLoaded: (ctx.formParam('replaceLoaded') == '1' || ctx.formParam('replaceLoaded') == 'true') ? '1' : '0',
            identifier: (ctx.formParam('identifier') ?: '').trim()
        ]
    }
}
