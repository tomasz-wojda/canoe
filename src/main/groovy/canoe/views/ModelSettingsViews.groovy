/*
 * File: src/main/groovy/canoe/views/ModelSettingsViews.groovy
 * Purpose: Renders Tab 3 (Models & Providers) divided into two coordinated panels:
 *          (1) Local LM Studio Model Launcher (server start/stop, on-disk model selector,
 *              two-step --estimate-only resource review & model load/switch/unload), and
 *          (2) Cloud & Custom API Providers Manager (Google Gemini, OpenAI, Anthropic,
 *              Moonshot AI Kimi including kimi-k3.1-pro, DeepSeek, OpenRouter, Custom)
 *              with host-only SecretVault masking and live /models discovery.
 */
package canoe.views

import canoe.domain.ProviderCatalog
import canoe.domain.ProviderConnection
import canoe.markdown.HtmlEscaper

class ModelSettingsViews {

    /**
     * Renders the complete Tab 3 (Models & Providers) two-column view.
     * Inputs: lmsState (Map from LmStudioLifecycleService), connections (List<ProviderConnection>),
     *         editingConn (ProviderConnection nullable), selectedPresetKey (String nullable).
     * Output: Escaped HTML String.
     */
    static String modelsTab(
        Map<String, Object> lmsState,
        List<ProviderConnection> connections,
        ProviderConnection editingConn = null,
        String selectedPresetKey = 'google'
    ) {
        return """<section aria-label="Model Launcher and API Providers">
  <h1 class="title is-4 mb-3">${LayoutViews.icon('sliders')}&nbsp;Model Launcher &amp; API Providers</h1>
  <div class="models-grid">
    <div id="lmstudio-panel" sse-swap="lms-panel" hx-swap="innerHTML">
      ${lmStudioPanel(lmsState)}
    </div>
    <div id="providers-panel">
      ${providersPanel(connections, editingConn, selectedPresetKey)}
    </div>
  </div>
</section>"""
    }

    /**
     * Renders Panel A: Local LM Studio Server Control, Loaded Models, and Two-Step Model Launcher.
     * Inputs: lmsState (Map).
     * Output: Escaped HTML fragment.
     */
    static String lmStudioPanel(Map<String, Object> lmsState) {
        Map state = lmsState ?: [:]
        boolean cliAvailable = Boolean.TRUE == state.cliAvailable
        boolean reachable = Boolean.TRUE == state.reachable
        boolean running = Boolean.TRUE == state.serverRunning
        List<Map> downloaded = (state.downloadedModels as List<Map>) ?: []
        List<Map> loaded = (state.loadedModels as List<Map>) ?: []
        Map launchCfg = (state.launchConfig as Map) ?: [:]
        String savedModelKey = (launchCfg.modelKey ?: '').toString()
        int savedCtx = (launchCfg.contextLength != null ? (launchCfg.contextLength as int) : 32768)
        String savedGpu = (launchCfg.gpuOffload ?: 'auto').toString()
        int savedParallel = (launchCfg.parallel != null ? (launchCfg.parallel as int) : 1)
        int savedTtl = (launchCfg.ttlSeconds != null ? (launchCfg.ttlSeconds as int) : 0)
        String savedIdent = (launchCfg.identifier ?: '').toString()
        boolean savedReplace = (launchCfg.replaceLoaded == null) ? true : (Boolean.TRUE == launchCfg.replaceLoaded)
        boolean savedMtp = (Boolean.TRUE == launchCfg.speculativeDraftMtp)

        String statusTag = reachable
            ? "<span class=\"tag is-success is-light\">${LayoutViews.icon('check-circle')}&nbsp;HTTP Ready</span>"
            : (running ? '<span class="tag is-warning is-light">Starting / Unreachable</span>' : '<span class="tag is-warning is-light">Server Stopped</span>')

        String serverBtns = ''
        if (cliAvailable) {
            serverBtns = reachable
                ? "<button type=\"button\" class=\"button is-small is-light\" hx-post=\"/lmstudio/server\" hx-vals='{\"action\":\"stop\"}' hx-target=\"#lmstudio-panel\">Stop Server</button>"
                : "<button type=\"button\" class=\"button is-small is-link\" hx-post=\"/lmstudio/server\" hx-vals='{\"action\":\"start\",\"port\":\"1234\"}' hx-target=\"#lmstudio-panel\">${LayoutViews.icon('play-fill')}&nbsp;Start LM Studio Server</button>"
        }

        StringBuilder loadedHtml = new StringBuilder()
        if (loaded.isEmpty()) {
            loadedHtml << '<p class="meta mb-3">No models currently loaded in LM Studio memory.</p>'
        } else {
            loadedHtml << '<div class="table-container mb-3"><table class="table is-fullwidth is-narrow"><thead><tr><th>Identifier</th><th>Context</th><th>Quant</th><th></th></tr></thead><tbody>'
            for (Map m : loaded) {
                String id = (m.identifier ?: m.modelKey ?: '').toString()
                String unloadBtn = cliAvailable
                    ? "<button type=\"button\" class=\"button is-small is-danger is-light\" hx-post=\"/lmstudio/unload\" hx-vals='{\"identifier\":\"${HtmlEscaper.esc(id)}\"}' hx-target=\"#lmstudio-panel\">Unload</button>"
                    : ''
                loadedHtml << """<tr class="num">
                  <td><strong>${HtmlEscaper.esc(id)}</strong></td>
                  <td data-label="Context">${m.contextLength ?: 'default'}</td>
                  <td data-label="Quant">${HtmlEscaper.esc(m.quantization ?: '—')}</td>
                  <td>${unloadBtn}</td>
                </tr>"""
            }
            loadedHtml << '</tbody></table></div>'
            if (cliAvailable && loaded.size() > 1) {
                loadedHtml << '<button type="button" class="button is-small is-light mb-3" hx-post="/lmstudio/unload" hx-vals=\'{"identifier":"__all__"}\' hx-target="#lmstudio-panel">Unload All Models</button>'
            }
        }

        StringBuilder modelKeyControl = new StringBuilder()
        if (!downloaded.isEmpty()) {
            modelKeyControl << '<div class="select is-small is-fullwidth"><select id="lms-model-key" name="modelKey">'
            for (Map d : downloaded) {
                String sizePart = d.sizeGb != null ? " (${d.sizeGb} GiB)" : ''
                String quantPart = d.quantization ? " · ${d.quantization}" : ''
                String sel = (d.modelKey?.toString() == savedModelKey) ? ' selected' : ''
                modelKeyControl << "<option value=\"${HtmlEscaper.esc(d.modelKey)}\"${sel}>${HtmlEscaper.esc(d.displayName)}${HtmlEscaper.esc(quantPart)}${HtmlEscaper.esc(sizePart)}</option>"
            }
            modelKeyControl << '</select></div>'
        } else {
            modelKeyControl << "<input id=\"lms-model-key\" class=\"input is-small\" type=\"text\" name=\"modelKey\" value=\"${HtmlEscaper.esc(savedModelKey)}\" placeholder=\"Enter LM Studio model key (e.g. qwen3-14b-instruct)\">"
        }

        String ctxOpts = [8192, 16384, 32768, 65536, 131072].collect { int v ->
            String lbl = String.format(Locale.US, '%,d', v)
            "<option value=\"${v}\"${v == savedCtx ? ' selected' : ''}>${lbl}</option>"
        }.join('')
        String gpuOpts = [
            ['auto', 'Automatic'],
            ['max', 'Max (100% GPU)'],
            ['0.75', '75% GPU'],
            ['0.5', '50% GPU'],
            ['off', 'CPU Only (off)']
        ].collect { List<String> pair ->
            "<option value=\"${pair[0]}\"${pair[0] == savedGpu ? ' selected' : ''}>${pair[1]}</option>"
        }.join('')
        String parOpts = [1, 2, 4].collect { int p ->
            "<option value=\"${p}\"${p == savedParallel ? ' selected' : ''}>${p}</option>"
        }.join('')
        String ttlOpts = [
            [0, 'Never auto-unload'],
            [300, '5 minutes (300 s)'],
            [900, '15 minutes (900 s)'],
            [1800, '30 minutes (1800 s)']
        ].collect { List pair ->
            "<option value=\"${pair[0]}\"${(pair[0] as int) == savedTtl ? ' selected' : ''}>${pair[1]}</option>"
        }.join('')

        String cliNotice = cliAvailable
            ? "<p class=\"meta mb-3\">CLI: <code>${HtmlEscaper.esc(state.cliPath)}</code> &middot; API: <code>${HtmlEscaper.esc(state.baseUrl ?: 'http://127.0.0.1:1234/v1')}</code></p>"
            : '<div class="notification is-warning is-light mb-3">LM Studio <code>lms</code> CLI binary was not detected locally. HTTP chat against <code>127.0.0.1:1234/v1</code> remains active when LM Studio is running.</div>'

        return """<div class="box">
  <div class="level is-mobile mb-2">
    <div class="level-left"><h2 class="title is-5 mb-0">${LayoutViews.icon('hdd-network')}&nbsp;Local LM Studio Launcher</h2></div>
    <div class="level-right">
      ${statusTag}
      ${serverBtns}
      <button type="button" class="button is-small is-link is-light" hx-get="/providers/editor?id=conn_lmstudio" hx-target="#provider-editor-slot" title="Edit local LM Studio endpoint URL, key, and models">${LayoutViews.icon('gear')}&nbsp;Configure Endpoint</button>
      <button type="button" class="button is-small is-light" hx-post="/lmstudio/refresh" hx-target="#lmstudio-panel" title="Rescan LM Studio models">${LayoutViews.icon('arrow-clockwise')}</button>
    </div>
  </div>
  ${cliNotice}

  <h3 class="title is-6 mb-2">Loaded in Memory (${loaded.size()})</h3>
  ${loadedHtml}

  <hr>
  <h3 class="title is-6 mb-2">${LayoutViews.icon('rocket-takeoff')}&nbsp;Launch / Switch Local Model</h3>
  <form id="lms-launch-form">
    <div class="columns is-multiline">
      <div class="column is-12">
        <label class="label is-small" for="lms-model-key">Local Model (${downloaded.size()} downloaded on disk)</label>
        ${modelKeyControl}
      </div>
      <div class="column is-4">
        <label class="label is-small" for="lms-ctx">Context Length</label>
        <div class="select is-small is-fullwidth">
          <select id="lms-ctx" name="contextLength">${ctxOpts}</select>
        </div>
      </div>
      <div class="column is-4">
        <label class="label is-small" for="lms-gpu">GPU Offload</label>
        <div class="select is-small is-fullwidth">
          <select id="lms-gpu" name="gpuOffload">${gpuOpts}</select>
        </div>
      </div>
      <div class="column is-4">
        <label class="label is-small" for="lms-par">Parallel Slots</label>
        <div class="select is-small is-fullwidth">
          <select id="lms-par" name="parallel">${parOpts}</select>
        </div>
      </div>
      <div class="column is-6">
        <label class="label is-small" for="lms-ttl">Idle Auto-Unload TTL</label>
        <div class="select is-small is-fullwidth">
          <select id="lms-ttl" name="ttlSeconds">${ttlOpts}</select>
        </div>
      </div>
      <div class="column is-6">
        <label class="label is-small" for="lms-ident">Custom API Identifier (optional)</label>
        <input id="lms-ident" class="input is-small" type="text" name="identifier" value="${HtmlEscaper.esc(savedIdent)}" placeholder="Optional alias">
      </div>
      <div class="column is-12">
        <label class="checkbox mr-4"><input type="checkbox" name="replaceLoaded" value="1"${savedReplace ? ' checked' : ''}>&nbsp;Unload current models before loading</label>
        <label class="checkbox"><input type="checkbox" name="speculativeDraftMtp" value="1"${savedMtp ? ' checked' : ''}>&nbsp;Enable Draft MTP speculative decoding</label>
      </div>
    </div>
    <div class="buttons mt-2">
      <button type="button" class="button is-small is-light" hx-post="/lmstudio/config" hx-include="#lms-launch-form" hx-target="#lmstudio-panel" hx-swap="innerHTML">
        ${LayoutViews.icon('save')}&nbsp;Save Launcher Config
      </button>
      <button type="button" class="button is-small is-link is-light" ${cliAvailable ? '' : 'disabled'} hx-post="/lmstudio/load-plan" hx-include="#lms-launch-form" hx-target="#lmstudio-review-slot" hx-swap="innerHTML">
        ${LayoutViews.icon('calculator')}&nbsp;1. Estimate Resources (Plan)
      </button>
      <button type="button" class="button is-small is-link" ${cliAvailable ? '' : 'disabled'} hx-post="/lmstudio/load" hx-include="#lms-launch-form" hx-vals='{"directConfirm":"1"}' hx-target="#lmstudio-panel" hx-swap="innerHTML">
        ${LayoutViews.icon('play-circle')}&nbsp;Direct Launch Model
      </button>
    </div>
  </form>
  <div id="lmstudio-review-slot" class="mt-3"></div>
</div>"""
    }

    /**
     * Renders the 90-second single-use Resource Estimate review receipt card inside #lmstudio-review-slot.
     * Inputs: planResult (Map from LmStudioLifecycleService.planModelLoad).
     * Output: Escaped HTML fragment.
     */
    static String loadReviewCard(Map<String, Object> planResult) {
        String revId = HtmlEscaper.esc(planResult.reviewId?.toString() ?: '')
        String estText = HtmlEscaper.esc(planResult.estimateText?.toString() ?: '')
        return """<div class="notification is-link is-light">
  <p class="mb-2"><strong>${LayoutViews.icon('shield-check')}&nbsp;Resource Preflight Estimate (valid for 90 s)</strong></p>
  <pre class="code-pre mb-2">${estText}</pre>
  <button type="button" class="button is-small is-link" hx-post="/lmstudio/load" hx-include="#lms-launch-form" hx-vals='{"reviewId":"${revId}"}' hx-target="#lmstudio-panel" hx-swap="innerHTML">
    ${LayoutViews.icon('rocket-takeoff')}&nbsp;2. Confirm &amp; Launch Reviewed Model
  </button>
</div>"""
    }

    /**
     * Renders Panel B: Saved Provider Connections list + Add/Edit Provider Connection form
     * supporting Google Gemini, OpenAI, Anthropic, Moonshot Kimi (kimi-k3.1-pro), DeepSeek, OpenRouter, and Custom.
     * Inputs: connections (List<ProviderConnection>), editingConn (ProviderConnection nullable), selectedPresetKey (String).
     * Output: Escaped HTML fragment.
     */
    static String providersPanel(
        List<ProviderConnection> connections,
        ProviderConnection editingConn = null,
        String selectedPresetKey = 'google'
    ) {
        StringBuilder listHtml = new StringBuilder()
        for (ProviderConnection c : (connections ?: [])) {
            String cid = HtmlEscaper.esc(c.id)
            String keyBadge = c.apiKeySet
                ? '<span class="prov-badge prov-badge--ok">API key saved on host</span>'
                : '<span class="prov-badge prov-badge--muted">No API key</span>'
            String healthTone = c.lastCheckStatus == 'ok' ? 'prov-badge--ok' : (c.lastCheckStatus in ['auth_error', 'error'] ? 'prov-badge--err' : 'prov-badge--muted')
            String delBtn = (c.id != 'conn_lmstudio')
                ? "<button type=\"button\" class=\"button is-small is-danger is-light\" hx-post=\"/providers/${cid}/delete\" hx-target=\"#providers-panel\" hx-confirm=\"Remove provider connection '${HtmlEscaper.esc(c.name)}'?\">Remove</button>"
                : ''

            String modelPills = (c.models ?: []).take(6).collect { Map m ->
                "<span class=\"tag is-light\">${HtmlEscaper.esc(m.id)}</span>"
            }.join(' ')
            String extraCount = (c.models?.size() ?: 0) > 6 ? "<span class=\"meta\">+${c.models.size() - 6} more</span>" : ''

            listHtml << """<article class="metaprompt-card">
  <div class="level is-mobile mb-1">
    <div class="level-left">
      <strong>${HtmlEscaper.esc(c.name)}</strong>&nbsp;
      <span class="tag is-link is-light ml-1">${HtmlEscaper.esc(c.protocol)}</span>&nbsp;
      ${keyBadge}&nbsp;
      <span class="prov-badge ${healthTone}">${HtmlEscaper.esc(c.lastCheckStatus)}</span>
    </div>
    <div class="level-right">
      <div class="buttons are-small mb-0">
        <button type="button" class="button is-light" hx-post="/providers/${cid}/test" hx-target="#providers-panel">Test</button>
        <button type="button" class="button is-link is-light" hx-get="/providers/editor?id=${cid}" hx-target="#provider-editor-slot">Edit</button>
        ${delBtn}
      </div>
    </div>
  </div>
  <p class="meta mb-1"><code>${HtmlEscaper.esc(c.baseUrl)}</code>${c.lastCheckMessage ? ' &middot; ' + HtmlEscaper.esc(c.lastCheckMessage) : ''}</p>
  <div class="tags mb-0">${modelPills} ${extraCount}</div>
</article>"""
        }

        return """<div class="box">
  <div class="level is-mobile mb-2">
    <div class="level-left"><h2 class="title is-5 mb-0">${LayoutViews.icon('key')}&nbsp;API Providers &amp; Keys</h2></div>
    <div class="level-right">
      <div class="buttons are-small mb-0">
        <button type="button" class="button is-light" hx-get="/providers/editor?preset=lmstudio_remote" hx-target="#provider-editor-slot">${LayoutViews.icon('hdd-network')}&nbsp;Add Remote LM Studio</button>
        <button type="button" class="button is-link" hx-get="/providers/editor?preset=google" hx-target="#provider-editor-slot">${LayoutViews.icon('plus-lg')}&nbsp;Add API Provider</button>
      </div>
    </div>
  </div>
  <p class="meta mb-3">API keys are stored exclusively in <code>.canoe/secrets/providers.secrets.json</code> with owner-only permissions — never in browser storage or SQLite.</p>

  ${listHtml}

  <hr>
  <div id="provider-editor-slot">
    ${providerEditorForm(editingConn, selectedPresetKey)}
  </div>
</div>"""
    }

    /**
     * Renders the Add / Edit Provider Connection form pre-populated from either an existing connection or a catalog preset.
     * Inputs: editingConn (ProviderConnection nullable), presetKey (String).
     * Output: Escaped HTML fragment for #provider-editor-slot.
     */
    static String providerEditorForm(ProviderConnection editingConn, String presetKey = 'google') {
        boolean isEdit = (editingConn != null)
        // ProviderCatalog.findPreset resolves built-in metadata for google, openai, anthropic, moonshotai, deepseek, etc.
        Map preset = isEdit
            ? (ProviderCatalog.findPreset(editingConn.providerKey) ?: ProviderCatalog.findPreset('custom'))
            : (ProviderCatalog.findPreset(presetKey) ?: ProviderCatalog.findPreset('google'))

        String kind = isEdit ? editingConn.kind : (preset?.kind ?: 'catalog_provider').toString()
        String pKey = isEdit ? (editingConn.providerKey ?: '') : (preset?.key ?: 'google').toString()
        String name = isEdit ? editingConn.name : (preset?.name ?: '').toString()
        String baseUrl = isEdit ? editingConn.baseUrl : (preset?.baseUrl ?: '').toString()
        String protocol = isEdit ? editingConn.protocol : (preset?.protocol ?: 'openai-chat').toString()
        String reasoningFmt = isEdit ? editingConn.reasoningFormat : (preset?.reasoningFormat ?: 'auto').toString()

        StringBuilder presetTabs = new StringBuilder()
        if (!isEdit) {
            presetTabs << '<div class="buttons are-small mb-3">'
            for (Map p : ProviderCatalog.PRESETS) {
                if (p.key == 'lmstudio') {
                    continue
                }
                String activeCls = (p.key == pKey) ? 'is-link' : 'is-light'
                presetTabs << "<button type=\"button\" class=\"button ${activeCls}\" hx-get=\"/providers/editor?preset=${HtmlEscaper.esc(p.key)}\" hx-target=\"#provider-editor-slot\">${HtmlEscaper.esc(p.name)}</button>"
            }
            presetTabs << '</div>'
        }

        String protoOpts = ProviderCatalog.PROTOCOLS.collect { String pr ->
            "<option value=\"${pr}\"${pr == protocol ? ' selected' : ''}>${pr}</option>"
        }.join('')

        String reasonOpts = ProviderCatalog.REASONING_FORMATS.collect { String rf ->
            "<option value=\"${rf}\"${rf == reasoningFmt ? ' selected' : ''}>${rf}</option>"
        }.join('')

        List<Map> suggested = (preset?.suggestedModels as List<Map>) ?: []
        String quickChips = suggested.isEmpty() ? '' : (
            '<div class="mb-2"><span class="meta mr-2">Quick-fill model:</span>' +
            suggested.collect { Map s ->
                "<button type=\"button\" class=\"button is-small is-link is-light mr-1 mb-1\" data-quick-model-id=\"${HtmlEscaper.esc(s.id)}\" data-quick-model-name=\"${HtmlEscaper.esc(s.name)}\">+ ${HtmlEscaper.esc(s.id)}</button>"
            }.join('') + '</div>'
        )

        String existingModelsChecks = ''
        if (isEdit && editingConn.models) {
            existingModelsChecks = '<div class="mb-2"><span class="label is-small">Saved Models on Connection</span>' +
                editingConn.models.collect { Map m ->
                    String val = HtmlEscaper.esc("${m.id}:::${m.name ?: m.id}")
                    return "<label class=\"checkbox mr-3\"><input type=\"checkbox\" name=\"chosenModels\" value=\"${val}\" checked>&nbsp;<code>${HtmlEscaper.esc(m.id)}</code></label>"
                }.join('') + '</div>'
        }

        String keyPlaceholder = (isEdit && editingConn.apiKeySet)
            ? 'Leave blank to keep saved key (cleared automatically if Base URL changes)'
            : 'Paste provider API key (sk-..., AIza..., etc.)'

        return """<form id="provider-editor-form" hx-post="/providers/save" hx-target="#providers-panel" hx-swap="innerHTML">
  <h3 class="title is-6 mb-2">${isEdit ? 'Edit Connection: ' + HtmlEscaper.esc(editingConn.name) : 'Add Cloud or Custom LLM Connection'}</h3>
  ${presetTabs}
  ${isEdit ? "<input type=\"hidden\" name=\"id\" value=\"${HtmlEscaper.esc(editingConn.id)}\"><input type=\"hidden\" name=\"ifRevision\" value=\"${editingConn.revision}\">" : ''}
  <input type="hidden" name="kind" value="${HtmlEscaper.esc(kind)}">
  <input type="hidden" name="providerKey" value="${HtmlEscaper.esc(pKey)}">

  <div class="columns is-multiline">
    <div class="column is-5">
      <label class="label is-small" for="conn-name">Display Name</label>
      <input id="conn-name" class="input is-small" type="text" name="name" required maxlength="100" value="${HtmlEscaper.esc(name)}">
    </div>
    <div class="column is-7">
      <label class="label is-small" for="conn-url">API Base URL (without /chat/completions or /models)</label>
      <input id="conn-url" class="input is-small" type="url" name="baseUrl" required value="${HtmlEscaper.esc(baseUrl)}">
    </div>
    <div class="column is-4">
      <label class="label is-small" for="conn-proto">Wire Protocol</label>
      <div class="select is-small is-fullwidth"><select id="conn-proto" name="protocol">${protoOpts}</select></div>
    </div>
    <div class="column is-4">
      <label class="label is-small" for="conn-reason">Reasoning Format</label>
      <div class="select is-small is-fullwidth"><select id="conn-reason" name="reasoningFormat">${reasonOpts}</select></div>
    </div>
    <div class="column is-4">
      <label class="label is-small" for="conn-key">API Key ${kind == 'custom' || kind == 'local_lmstudio' ? '(optional)' : '(required)'}</label>
      <input id="conn-key" class="input is-small" type="password" name="apiKey" autocomplete="new-password" placeholder="${HtmlEscaper.esc(keyPlaceholder)}">
    </div>
    ${(isEdit && editingConn.apiKeySet) ? '<div class="column is-12"><label class="checkbox"><input type="checkbox" name="clearKey" value="1">&nbsp;Clear saved API key</label></div>' : ''}
  </div>

  ${existingModelsChecks}
  ${quickChips}

  <div class="level is-mobile mb-2">
    <div class="level-left"><span class="label is-small mb-0">Discover or Enter Model ID</span></div>
    <div class="level-right">
      <button type="button" class="button is-small is-light" hx-post="/providers/discover" hx-include="#provider-editor-form" hx-target="#provider-discovered-models" hx-swap="innerHTML">
        ${LayoutViews.icon('cloud-download')}&nbsp;Fetch Available Models (/models)
      </button>
    </div>
  </div>
  <div id="provider-discovered-models" class="mb-2"></div>

  <div class="columns is-multiline mb-2">
    <div class="column is-6">
      <input id="manual-model-id" class="input is-small" type="text" name="manualModelId" value="${!isEdit && suggested ? HtmlEscaper.esc(suggested[0].id) : ''}" placeholder="Model ID (e.g. kimi-k3.1-pro, gemini-2.5-pro, claude-sonnet-4-5)">
    </div>
    <div class="column is-6">
      <input id="manual-model-name" class="input is-small" type="text" name="manualModelName" value="${!isEdit && suggested ? HtmlEscaper.esc(suggested[0].name) : ''}" placeholder="Display label (optional)">
    </div>
  </div>

  <button type="submit" class="button is-small is-link">${LayoutViews.icon('check-lg')}&nbsp;${isEdit ? 'Save Connection Changes' : 'Save Provider Connection'}</button>
</form>"""
    }

    /**
     * Renders discovered /models checkbox options inside #provider-discovered-models.
     * Inputs: discovered (List<Map>), errorMessage (String nullable).
     * Output: Escaped HTML fragment.
     */
    static String discoveredModelsFragment(List<Map<String, Object>> discovered, String errorMessage = null) {
        if (errorMessage) {
            return "<div class=\"notification is-danger is-light\">${LayoutViews.icon('exclamation-octagon')}&nbsp;${HtmlEscaper.esc(errorMessage)}</div>"
        }
        if (discovered == null || discovered.isEmpty()) {
            return '<p class="meta">Endpoint returned 0 models. Enter a Model ID manually below.</p>'
        }
        StringBuilder sb = new StringBuilder("<div class=\"box p-2\"><p class=\"meta mb-1\">Discovered ${discovered.size()} chat models — tick models to enable:</p>")
        discovered.take(60).eachWithIndex { Map m, int idx ->
            String val = HtmlEscaper.esc("${m.id}:::${m.name ?: m.id}")
            String checked = (idx == 0) ? ' checked' : ''
            sb << "<label class=\"checkbox mr-3 mb-1\"><input type=\"checkbox\" name=\"chosenModels\" value=\"${val}\"${checked}>&nbsp;<code>${HtmlEscaper.esc(m.id)}</code></label>"
        }
        sb << '</div>'
        return sb.toString()
    }
}
