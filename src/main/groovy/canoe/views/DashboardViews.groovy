/*
 * File: src/main/groovy/canoe/views/DashboardViews.groovy
 * Purpose: Renders Tab 2 (Dashboard — Live LLM & Hardware Status) combining active LM Studio
 *          and cloud provider health cards, four primary REA provenance-labeled metric cards
 *          with inline SVG sparklines, per-provider token rollups, and recent request history.
 */
package canoe.views

import canoe.domain.Provenance
import canoe.domain.ProviderConnection
import canoe.domain.TelemetrySnapshot
import canoe.markdown.HtmlEscaper

class DashboardViews {

    /**
     * Renders the complete Dashboard tab view with SSE live-swap containers.
     * Inputs: snapshot (TelemetrySnapshot), connections (List<ProviderConnection>).
     * Output: Escaped HTML String.
     */
    static String dashboardTab(TelemetrySnapshot snapshot, List<ProviderConnection> connections) {
        return """<section aria-label="LLM Operational Status Dashboard">
  <div class="level is-mobile mb-3">
    <div class="level-left">
      <h1 class="title is-4 mb-0">${LayoutViews.icon('speedometer2')}&nbsp;LLM &amp; Host Status Dashboard</h1>
    </div>
    <div class="level-right">
      <button type="button" class="button is-small is-light" hx-post="/lmstudio/refresh" hx-target="#notice" hx-swap="innerHTML">${LayoutViews.icon('arrow-clockwise')}&nbsp;Refresh Status</button>
    </div>
  </div>
  <div id="dash-engines" sse-swap="dash-engines" hx-swap="innerHTML settle:1s">${enginesRow(snapshot, connections)}</div>
  <div id="dash-metrics" sse-swap="dash-metrics" hx-swap="innerHTML settle:1s">${metricsRow(snapshot)}</div>
  <div id="dash-requests" sse-swap="dash-requests" hx-swap="innerHTML settle:1s">${requestsSection(snapshot)}</div>
</section>"""
    }

    /**
     * Renders Row 1: Local LM Studio runtime state card and Cloud API Providers summary card.
     * Inputs: snapshot (TelemetrySnapshot), connections (List<ProviderConnection>).
     * Output: Escaped HTML fragment.
     */
    static String enginesRow(TelemetrySnapshot snapshot, List<ProviderConnection> connections) {
        Map lms = snapshot?.lmStudio ?: [:]
        boolean lmsReachable = Boolean.TRUE == lms.reachable
        List<Map> loaded = (lms.loadedModels as List<Map>) ?: []
        String lmsBadge = lmsReachable
            ? "<span class=\"tag is-success is-light\">${LayoutViews.icon('check-circle')}&nbsp;HTTP Online</span>"
            : "<span class=\"tag is-warning is-light\">${LayoutViews.icon('plug')}&nbsp;Server Stopped / Offline</span>"
        String cliBadge = Boolean.TRUE == lms.cliAvailable
            ? "<span class=\"tag is-light\">lms CLI ready</span>"
            : "<span class=\"tag is-light\">lms CLI not detected</span>"

        String loadedText = loaded.isEmpty()
            ? '<p class="meta">No model currently loaded in LM Studio memory.</p>'
            : '<ul class="mt-1">' + loaded.collect { Map m ->
                String ctx = m.contextLength ? " &middot; ${m.contextLength} ctx" : ''
                String quant = m.quantization ? " &middot; ${HtmlEscaper.esc(m.quantization)}" : ''
                return "<li><strong>${HtmlEscaper.esc(m.identifier ?: m.modelKey)}</strong><span class=\"meta\">${quant}${ctx}</span></li>"
            }.join('') + '</ul>'

        List<ProviderConnection> cloud = (connections ?: []).findAll { ProviderConnection c -> c.kind != 'local_lmstudio' }
        String cloudSummary = cloud.isEmpty()
            ? '<p class="meta">No external API keys configured yet. Add Google, OpenAI, Anthropic, Kimi K3.1 Pro, or DeepSeek in Models &amp; Providers.</p>'
            : '<div class="tags mt-2">' + cloud.collect { ProviderConnection c ->
                String keyState = c.apiKeySet ? 'key saved' : 'no key'
                return "<span class=\"tag is-link is-light\">${HtmlEscaper.esc(c.name)} (${c.models.size()} models &middot; ${keyState})</span>"
            }.join('') + '</div>'

        return """<div class="dash-grid-2">
  <article class="box mb-0">
    <div class="level is-mobile mb-2">
      <div class="level-left"><strong>${LayoutViews.icon('hdd-network')}&nbsp;Local LM Studio Engine</strong></div>
      <div class="level-right">${lmsBadge}&nbsp;${cliBadge}</div>
    </div>
    <p class="meta">Endpoint: <code>${HtmlEscaper.esc(lms.baseUrl ?: 'http://127.0.0.1:1234/v1')}</code> &middot; Phase: <strong>${HtmlEscaper.esc(snapshot?.phaseLabel ?: 'Idle')}</strong> (${snapshot?.activeStreams ?: 0} active)</p>
    ${loadedText}
  </article>
  <article class="box mb-0">
    <div class="level is-mobile mb-2">
      <div class="level-left"><strong>${LayoutViews.icon('cloud-check')}&nbsp;Configured Cloud &amp; Custom Providers (${cloud.size()})</strong></div>
      <div class="level-right"><a href="/models" class="button is-small is-link is-light" hx-get="/models" hx-target="#main-view" hx-push-url="/models">Manage Models</a></div>
    </div>
    <p class="meta">Active target: <strong>${HtmlEscaper.esc(snapshot?.activeProviderName ?: 'LM Studio')} &middot; ${HtmlEscaper.esc(snapshot?.activeModelLabel ?: 'None')}</strong></p>
    ${cloudSummary}
  </article>
</div>"""
    }

    /**
     * Renders Row 2: Four primary metric cards (Decode Speed, Context/Throughput, GPU/VRAM, CPU/RAM/Disk)
     * with REA provenance badges and server-rendered inline SVG sparklines.
     * Inputs: snapshot (TelemetrySnapshot).
     * Output: Escaped HTML fragment.
     */
    static String metricsRow(TelemetrySnapshot snapshot) {
        List<Map> hist = snapshot?.history ?: []
        Map hw = snapshot?.hardware ?: [:]
        Map totals = snapshot?.totals ?: [:]

        Double speedVal = snapshot?.liveDecodeTps ?: snapshot?.lastDecodeTps
        String speedDisplay = speedVal != null ? String.format(Locale.ROOT, '%.1f', speedVal) : 'Unavailable'
        String speedUnit = speedVal != null ? 'tok/s' : ''
        String ttftSub = snapshot?.lastTtftMs != null ? "TTFT ${snapshot.lastTtftMs} ms" : 'TTFT unavailable'
        String prefillSub = snapshot?.lastPrefillTps != null ? " &middot; Prefill ${String.format(Locale.ROOT, '%.1f', snapshot.lastPrefillTps)} tok/s" : ''
        // SvgSparklines.renderSparkline renders CSP-safe inline SVG polyline
        String speedChart = SvgSparklines.renderSparkline('Decode throughput', hist.collect { it.decodeTps as Number }, null, 'tok/s')

        String ctxDisplay = (snapshot?.contextUsedTokens != null)
            ? (snapshot.contextMaxTokens ? "${snapshot.contextUsedTokens} / ${snapshot.contextMaxTokens}" : "${snapshot.contextUsedTokens}")
            : 'Unavailable'
        String ctxUnit = (snapshot?.contextUsedTokens != null) ? 'tokens' : ''
        String totalsSub = "Total: ${totals.requests ?: 0} req &middot; ${totals.tokensIn ?: 0} in / ${totals.tokensOut ?: 0} out (reported)"
        String ttftChart = SvgSparklines.renderSparkline('TTFT latency', hist.collect { it.ttftMs as Number }, null, 'ms')

        boolean gpuOk = Boolean.TRUE == hw.gpuAvailable
        String gpuDisplay = (gpuOk && hw.gpuLoadPct != null) ? "${hw.gpuLoadPct}" : 'Unavailable'
        String gpuUnit = (gpuOk && hw.gpuLoadPct != null) ? '%' : ''
        String vramSub = (gpuOk && hw.vramUsedGb != null)
            ? "${HtmlEscaper.esc(hw.gpuName ?: 'GPU')} &middot; VRAM ${hw.vramUsedGb}/${hw.vramTotalGb ?: '?'} GiB${hw.gpuTempC != null ? ' &middot; ' + hw.gpuTempC + '°C' : ''}"
            : 'No NVIDIA GPU sensor detected (honest REA unavailable)'
        String gpuChart = SvgSparklines.renderSparkline('GPU utilization', hist.collect { it.gpuLoadPct as Number }, 100, '%')

        String cpuDisplay = hw.cpuLoadPct != null ? "${hw.cpuLoadPct}" : 'Unavailable'
        String cpuUnit = hw.cpuLoadPct != null ? '%' : ''
        String ramSub = (hw.ramUsedGb != null && hw.ramTotalGb != null)
            ? "RAM ${hw.ramUsedGb} / ${hw.ramTotalGb} GiB &middot; Disk free ${hw.diskFreeGb ?: '?'} GiB"
            : "Disk free ${hw.diskFreeGb ?: '?'} / ${hw.diskTotalGb ?: '?'} GiB"
        String cpuChart = SvgSparklines.renderSparkline('Host CPU load', hist.collect { it.cpuLoadPct as Number }, 100, '%')

        return """<div class="dash-metrics-grid">
  ${metricCard('Decode Speed (post-TTFT)', 'lightning-charge', speedDisplay, speedUnit, snapshot?.speedProvenance, "${ttftSub}${prefillSub}", speedChart)}
  ${metricCard('Last Turn Context &amp; Totals', 'layers', ctxDisplay, ctxUnit, snapshot?.contextProvenance, totalsSub, ttftChart)}
  ${metricCard('GPU &amp; VRAM', 'gpu-card', gpuDisplay, gpuUnit, hw.gpuProvenance?.toString(), vramSub, gpuChart)}
  ${metricCard('Host CPU, RAM &amp; Disk', 'cpu', cpuDisplay, cpuUnit, hw.cpuProvenance?.toString(), ramSub, cpuChart)}
</div>"""
    }

    /**
     * Renders a single provenance-tagged Dashboard metric card.
     */
    private static String metricCard(
        String labelHtml,
        String iconName,
        String valueText,
        String unitText,
        String rawProvenance,
        String subtitleHtml,
        String chartSvgHtml
    ) {
        // Provenance.badgeLabel and Provenance.cssTone map provenance tokens to accessible UI labels/classes
        String provLabel = Provenance.badgeLabel(rawProvenance)
        String provTone = Provenance.cssTone(rawProvenance)
        return """<article class="metric-card">
  <div class="metric-card__head">
    <span>${LayoutViews.icon(iconName)}&nbsp;${labelHtml}</span>
    <span class="prov-badge prov-badge--${provTone}">${HtmlEscaper.esc(provLabel)}</span>
  </div>
  <div class="metric-card__value num">${HtmlEscaper.esc(valueText)}${unitText ? "<span class=\"metric-card__unit\">${HtmlEscaper.esc(unitText)}</span>" : ''}</div>
  <div class="meta">${subtitleHtml}</div>
  ${chartSvgHtml}
</article>"""
    }

    /**
     * Renders Row 3: Per-provider usage rollup table and Recent Requests audit table.
     * Inputs: snapshot (TelemetrySnapshot).
     * Output: Escaped HTML fragment.
     */
    static String requestsSection(TelemetrySnapshot snapshot) {
        List<Map> rollups = snapshot?.providerRollups ?: []
        List<Map> requests = snapshot?.recentRequests ?: []

        StringBuilder rollupHtml = new StringBuilder()
        if (!rollups.isEmpty()) {
            rollupHtml << '<div class="box"><h2 class="title is-6 mb-2">Per-Provider &amp; Model Summary (Reported Tokens)</h2>'
            rollupHtml << '<div class="table-container"><table class="table is-fullwidth is-hoverable is-narrow"><thead><tr><th>Provider</th><th>Model</th><th>Requests</th><th>Errors</th><th>Tokens In</th><th>Tokens Out</th><th>Avg TTFT</th><th>Avg Decode</th></tr></thead><tbody>'
            for (Map r : rollups) {
                String avgTtft = r.avg_ttft_ms != null ? "${Math.round(r.avg_ttft_ms as double)} ms" : '—'
                String avgTps = r.avg_decode_tps != null ? "${String.format(Locale.ROOT, '%.1f', r.avg_decode_tps as double)} tok/s" : '—'
                rollupHtml << "<tr class=\"num\"><td>${HtmlEscaper.esc(r.provider_name)}</td><td><code>${HtmlEscaper.esc(r.model_id)}</code></td>" +
                    "<td>${r.request_count}</td><td>${r.error_count ?: 0}</td><td>${r.tokens_in_sum}</td><td>${r.tokens_out_sum}</td>" +
                    "<td>${avgTtft}</td><td>${avgTps}</td></tr>"
            }
            rollupHtml << '</tbody></table></div></div>'
        }

        StringBuilder reqHtml = new StringBuilder('<div class="box"><h2 class="title is-6 mb-2">Recent LLM Requests</h2>')
        if (requests.isEmpty()) {
            reqHtml << '<p class="meta">No LLM requests recorded yet. Send a message in the Chat tab to see live timings and throughput.</p>'
        } else {
            reqHtml << '<div class="table-container"><table class="table is-fullwidth is-hoverable is-narrow"><thead><tr><th>Time (UTC)</th><th>Provider / Model</th><th>Protocol</th><th>State</th><th>In</th><th>Out</th><th>Source</th><th>TTFT</th><th>Decode</th><th>Duration</th></tr></thead><tbody>'
            for (Map req : requests) {
                String timeShort = (req.started_at ?: '').toString().replaceFirst(/^\d{4}-\d{2}-\d{2}T/, '').replaceFirst(/\..*$/, '')
                String state = (req.state ?: 'done').toString()
                String stateClass = state == 'error' ? 'prov-badge--err' : (state == 'done' ? 'prov-badge--ok' : 'prov-badge--warn')
                String srcTone = Provenance.cssTone(req.usage_source?.toString())
                String srcLabel = Provenance.badgeLabel(req.usage_source?.toString())
                reqHtml << "<tr class=\"num\">" +
                    "<td>${HtmlEscaper.esc(timeShort)}</td>" +
                    "<td><strong>${HtmlEscaper.esc(req.provider_name)}</strong> &middot; <code>${HtmlEscaper.esc(req.model_id)}</code></td>" +
                    "<td>${HtmlEscaper.esc(req.protocol)}</td>" +
                    "<td><span class=\"prov-badge ${stateClass}\">${HtmlEscaper.esc(state)}</span></td>" +
                    "<td>${req.tokens_in != null ? req.tokens_in : '—'}</td>" +
                    "<td>${req.tokens_out != null ? req.tokens_out : '—'}</td>" +
                    "<td><span class=\"prov-badge prov-badge--${srcTone}\">${HtmlEscaper.esc(srcLabel)}</span></td>" +
                    "<td>${req.ttft_ms != null ? req.ttft_ms + ' ms' : '—'}</td>" +
                    "<td>${req.decode_tps != null ? String.format(Locale.ROOT, '%.1f tok/s', req.decode_tps as double) : '—'}</td>" +
                    "<td>${req.duration_ms != null ? req.duration_ms + ' ms' : '—'}</td></tr>"
            }
            reqHtml << '</tbody></table></div>'
        }
        reqHtml << '</div>'
        return rollupHtml.toString() + reqHtml.toString()
    }
}
