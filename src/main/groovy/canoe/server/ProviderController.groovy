/*
 * File: src/main/groovy/canoe/server/ProviderController.groovy
 * Purpose: Exposes Tab 3 HTTP routes for Cloud & Custom LLM Provider Connections
 *          (Google Gemini, OpenAI, Anthropic, Moonshot AI Kimi including kimi-k3.1-pro,
 *          DeepSeek, OpenRouter, and Custom): preset/edit form loading, live /models
 *          discovery, SecretVault-isolated saving, connection health testing, and removal.
 */
package canoe.server

import canoe.domain.Ids
import canoe.domain.ProviderConnection
import canoe.domain.ValidationException
import canoe.secrets.Redactor
import canoe.secrets.SecretVault
import canoe.service.ProviderService
import canoe.views.ModelSettingsViews
import groovy.json.JsonSlurper
import io.javalin.Javalin
import io.javalin.http.Context

class ProviderController {
    private final ProviderService providerService
    private final SecretVault secretVault
    private final PageController pageController

    /**
     * Constructs ProviderController over ProviderService, SecretVault, and PageController.
     * Inputs: providerService (ProviderService), secretVault (SecretVault), pageController (PageController).
     * Output: ProviderController instance.
     */
    ProviderController(
        ProviderService providerService,
        SecretVault secretVault,
        PageController pageController
    ) {
        this.providerService = providerService
        this.secretVault = secretVault
        this.pageController = pageController
    }

    /**
     * Registers all /providers/* HTTP routes onto Javalin.
     * Inputs: app (Javalin server).
     * Output: void.
     */
    void register(Javalin app) {
        app.get('/providers/editor') { Context ctx -> handleGetEditor(ctx) }
        app.post('/providers/discover') { Context ctx -> handleDiscoverModels(ctx) }
        app.post('/providers/save') { Context ctx -> handleSaveProvider(ctx) }
        app.post('/providers/{id}/test') { Context ctx -> handleTestProvider(ctx) }
        app.post('/providers/{id}/delete') { Context ctx -> handleDeleteProvider(ctx) }
    }

    /**
     * Renders the Add/Edit Provider Connection form pre-filled from an existing connection ID or catalog preset.
     * Inputs: ctx (Javalin Context with optional queryParams 'id' and 'preset').
     * Output: void.
     */
    void handleGetEditor(Context ctx) {
        String id = ctx.queryParam('id')?.trim()
        String preset = ctx.queryParam('preset')?.trim() ?: 'google'
        ProviderConnection editing = null
        if (id) {
            // ProviderService.findConnection loads connection metadata with boolean apiKeySet (never raw secret)
            editing = providerService.findConnection(id)
            if (editing == null) {
                throw new ValidationException('Provider connection not found.')
            }
        }
        // ModelSettingsViews.providerEditorForm builds the masked connection editor form
        SecurityGuards.sendHtml(ctx, ModelSettingsViews.providerEditorForm(editing, preset))
    }

    /**
     * Queries live /models on an unsaved or existing connection draft and returns selectable checkboxes
     * or an inline redacted error banner inside #provider-discovered-models.
     * Inputs: ctx (Javalin Context with draft connection fields).
     * Output: void.
     */
    void handleDiscoverModels(Context ctx) {
        try {
            // ProviderService.discoverModelsForDraft enforces SSRF key destination rules and queries /models
            List<Map<String, Object>> discovered = providerService.discoverModelsForDraft([
                id: ctx.formParam('id'),
                kind: ctx.formParam('kind'),
                providerKey: ctx.formParam('providerKey'),
                name: ctx.formParam('name'),
                baseUrl: ctx.formParam('baseUrl'),
                protocol: ctx.formParam('protocol'),
                apiKey: ctx.formParam('apiKey')
            ])
            SecurityGuards.sendHtml(ctx, ModelSettingsViews.discoveredModelsFragment(discovered, null))
        } catch (Exception err) {
            List<String> secrets = new ArrayList<>(secretVault.allSecretsForRedaction())
            String draftKey = ctx.formParam('apiKey')?.trim()
            if (draftKey) {
                secrets << draftKey
            }
            // Redactor.redact scrubs any known or submitted API key tokens before HTML rendering
            String safeErr = Redactor.redact(err.message ?: 'Model discovery failed.', secrets)
            SecurityGuards.sendHtml(ctx, ModelSettingsViews.discoveredModelsFragment([], safeErr))
        }
    }

    /**
     * Saves a new or edited ProviderConnection, stores its API key exclusively in SecretVault,
     * and returns the updated #providers-panel.
     * Inputs: ctx (Javalin Context with provider form fields and chosen/manual models).
     * Output: void.
     */
    void handleSaveProvider(Context ctx) {
        List<Map<String, Object>> models = collectSubmittedModels(ctx)
        // ProviderService.saveConnection validates baseUrl, writes SQLite metadata, and updates SecretVault
        ProviderConnection saved = providerService.saveConnection([
            id: ctx.formParam('id'),
            kind: ctx.formParam('kind'),
            providerKey: ctx.formParam('providerKey'),
            name: ctx.formParam('name'),
            baseUrl: ctx.formParam('baseUrl'),
            protocol: ctx.formParam('protocol'),
            reasoningFormat: ctx.formParam('reasoningFormat'),
            apiKey: ctx.formParam('apiKey'),
            clearKey: ctx.formParam('clearKey'),
            ifRevision: ctx.formParam('ifRevision'),
            models: models
        ])
        pageController.broadcastDashboard()
        pageController.broadcastNotice(ctx, true, "Saved provider '${saved.name}' with ${saved.models.size()} model(s).")
        SecurityGuards.sendHtml(ctx, ModelSettingsViews.providersPanel(providerService.listConnections(), null, 'google'))
    }

    /**
     * Executes a live connectivity test against a saved ProviderConnection and updates its health badge.
     * Inputs: ctx (Javalin Context with pathParam 'id').
     * Output: void.
     */
    void handleTestProvider(Context ctx) {
        String id = ctx.pathParam('id')
        // ProviderService.testSavedConnection probes /models and records sanitized health status
        Map<String, Object> result = providerService.testSavedConnection(id)
        pageController.broadcastDashboard()
        pageController.broadcastNotice(ctx, result.ok as boolean, result.message?.toString() ?: 'Connection check finished.')
        SecurityGuards.sendHtml(ctx, ModelSettingsViews.providersPanel(providerService.listConnections(), null, 'google'))
    }

    /**
     * Removes a saved non-seeded ProviderConnection and purges its API key from SecretVault.
     * Inputs: ctx (Javalin Context with pathParam 'id').
     * Output: void.
     */
    void handleDeleteProvider(Context ctx) {
        String id = ctx.pathParam('id')
        // ProviderService.deleteConnection deletes SQLite rows and purges SecretVault key
        providerService.deleteConnection(id)
        pageController.broadcastDashboard()
        pageController.broadcastNotice(ctx, true, 'Removed provider connection.')
        SecurityGuards.sendHtml(ctx, ModelSettingsViews.providersPanel(providerService.listConnections(), null, 'google'))
    }

    /**
     * Merges checkbox-selected models ('<id>:::<name>'), optional JSON model arrays ('selectedModelsJson'),
     * and manual model entry ('manualModelId' / 'manualModelName') into a deduplicated List<Map>.
     * Inputs: ctx (Javalin Context).
     * Output: Validated List<Map<String, Object>> model descriptors.
     */
    private static List<Map<String, Object>> collectSubmittedModels(Context ctx) {
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>()

        // 1. Collect checkbox selections emitted by ModelSettingsViews ('<id>:::<name>')
        for (String rawChoice : (ctx.formParams('chosenModels') ?: [])) {
            if (!rawChoice) {
                continue
            }
            String[] parts = rawChoice.split(':::', 2)
            String mid = parts[0].trim()
            String mname = (parts.length > 1 && parts[1].trim()) ? parts[1].trim() : mid
            // Ids.isValidModelKey ensures safe model ID syntax
            if (Ids.isValidModelKey(mid)) {
                byId[mid] = [id: mid, name: mname, source: 'discovered']
            }
        }

        // 2. Collect optional structured JSON array parameter ('selectedModelsJson')
        String rawJson = ctx.formParam('selectedModelsJson')?.trim()
        if (rawJson) {
            Object parsed
            try {
                parsed = new JsonSlurper().parseText(rawJson)
            } catch (Exception ignored) {
                throw new ValidationException('selectedModelsJson must be valid JSON.')
            }
            if (parsed instanceof List) {
                for (Object item : (List) parsed) {
                    if (item instanceof Map) {
                        String mid = (item.id ?: '').toString().trim()
                        if (Ids.isValidModelKey(mid)) {
                            byId[mid] = [
                                id: mid,
                                name: (item.name ?: mid).toString().trim(),
                                contextMax: item.contextMax,
                                source: (item.source ?: 'manual').toString()
                            ]
                        }
                    } else if (item != null) {
                        String mid = item.toString().trim()
                        if (Ids.isValidModelKey(mid)) {
                            byId[mid] = [id: mid, name: mid, source: 'manual']
                        }
                    }
                }
            }
        }

        // 3. Collect manual Model ID input (e.g. 'kimi-k3.1-pro', 'gemini-2.5-pro', 'deepseek-reasoner')
        String manualId = ctx.formParam('manualModelId')?.trim()
        if (manualId) {
            if (!Ids.isValidModelKey(manualId)) {
                throw new ValidationException("Invalid model identifier: '${manualId}'.")
            }
            String manualName = ctx.formParam('manualModelName')?.trim() ?: manualId
            byId[manualId] = [id: manualId, name: manualName, source: 'manual']
        }

        return new ArrayList<Map<String, Object>>(byId.values())
    }
}
