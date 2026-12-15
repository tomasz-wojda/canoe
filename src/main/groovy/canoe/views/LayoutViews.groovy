/*
 * File: src/main/groovy/canoe/views/LayoutViews.groovy
 * Purpose: Renders the root HTML5 shell, strict Content-Security-Policy header constant,
 *          persistent top navigation bar (Profile Switcher + 3 primary tabs Chat,
 *          Dashboard, Models & Providers + Live LLM Status Pill), Profile create/edit
 *          drawer, and accessible notification banners.
 */
package canoe.views

import canoe.domain.Profile
import canoe.domain.TelemetrySnapshot
import canoe.markdown.HtmlEscaper

class LayoutViews {
    static final String CSP = "default-src 'self'; connect-src 'self'; img-src 'self' data:; " +
        "style-src 'self'; script-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"

    /**
     * Renders a Bootstrap Icons <i> tag with escaped icon name.
     * Inputs: name (String icon slug).
     * Output: HTML String.
     */
    static String icon(String name) {
        // HtmlEscaper.esc protects attribute interpolation
        return "<i class=\"bi bi-${HtmlEscaper.esc(name)}\" aria-hidden=\"true\"></i>"
    }

    /**
     * Renders the complete HTML5 document wrapping the persistent top bar, modal slot, notice bar, and active tab view.
     * Inputs: activeTab (String 'chat'|'dashboard'|'models'), profiles (List<Profile>),
     *         activeProfile (Profile), telemetry (TelemetrySnapshot), mainViewHtml (String).
     * Output: Full HTML page String.
     */
    static String shell(
        String activeTab,
        List<Profile> profiles,
        Profile activeProfile,
        TelemetrySnapshot telemetry,
        String mainViewHtml
    ) {
        String titleTab = activeTab == 'dashboard' ? 'Dashboard' : (activeTab == 'models' ? 'Models & Providers' : 'Chat')
        return """<!doctype html>
<html lang="en" data-theme="light">
<head>
<meta name="color-scheme" content="light">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="htmx-config" content='{"includeIndicatorStyles":false,"allowEval":false,"allowScriptTags":false,"selfRequestsOnly":true}'>
<title>Canoe · ${HtmlEscaper.esc(titleTab)}</title>
<link rel="stylesheet" href="/vendor/bulma/bulma.min.css">
<link rel="stylesheet" href="/vendor/bootstrap-icons/bootstrap-icons.min.css">
<link rel="stylesheet" href="/app.css">
</head>
<body hx-headers='{"X-Canoe":"1"}'>
<div hx-ext="sse" sse-connect="/events">
  <header class="canoe-topbar" role="banner">
    <div class="topbar-left">
      <span class="brand-mark">${icon('compass')}&nbsp;Canoe</span>
      <div id="top-profile" sse-swap="top-profile" hx-swap="innerHTML">${profileSwitcher(profiles, activeProfile, activeTab)}</div>
    </div>
    <nav class="topbar-center nav-tabs" aria-label="Primary views">
      <a id="tab-link-chat" href="/chat" data-top-tab="chat" class="nav-tab ${activeTab == 'chat' ? 'is-active' : ''}" hx-get="/chat" hx-target="#main-view" hx-push-url="/chat" ${activeTab == 'chat' ? 'aria-current="page"' : ''}>${icon('chat-dots')}&nbsp;Chat</a>
      <a id="tab-link-dashboard" href="/dashboard" data-top-tab="dashboard" class="nav-tab ${activeTab == 'dashboard' ? 'is-active' : ''}" hx-get="/dashboard" hx-target="#main-view" hx-push-url="/dashboard" ${activeTab == 'dashboard' ? 'aria-current="page"' : ''}>${icon('speedometer2')}&nbsp;Dashboard</a>
      <a id="tab-link-models" href="/models" data-top-tab="models" class="nav-tab ${activeTab == 'models' ? 'is-active' : ''}" hx-get="/models" hx-target="#main-view" hx-push-url="/models" ${activeTab == 'models' ? 'aria-current="page"' : ''}>${icon('sliders')}&nbsp;Models &amp; Providers</a>
    </nav>
    <div class="topbar-right">
      <div id="top-status" sse-swap="top-status" hx-swap="innerHTML">${topStatusPill(telemetry)}</div>
    </div>
  </header>
  <div id="notice" class="notice-bar" sse-swap="notice" hx-swap="innerHTML" aria-live="polite"></div>
  <div id="modal-slot"></div>
  <main id="main-view" class="main-shell">${mainViewHtml ?: ''}</main>
</div>
<script src="/vendor/htmx/htmx.min.js"></script>
<script src="/vendor/htmx/sse.min.js"></script>
<script src="/canoe.js"></script>
</body>
</html>
"""
    }

    /**
     * Renders the top-left Profile Switcher controls and Profile create/edit triggers.
     * Inputs: profiles (List<Profile>), activeProfile (Profile), activeTab (String).
     * Output: Escaped HTML fragment.
     */
    static String profileSwitcher(List<Profile> profiles, Profile activeProfile, String activeTab = 'chat') {
        StringBuilder opts = new StringBuilder()
        for (Profile p : (profiles ?: [])) {
            String sel = (activeProfile != null && p.id == activeProfile.id) ? ' selected' : ''
            opts << "<option value=\"${HtmlEscaper.esc(p.id)}\"${sel}>${HtmlEscaper.esc(p.name)}</option>"
        }
        String activeId = HtmlEscaper.esc(activeProfile?.id ?: 'prof_default')
        return """<div class="field has-addons mb-0">
  <div class="control">
    <span class="button is-small is-static">${icon('person-badge')}&nbsp;Profile</span>
  </div>
  <div class="control">
    <div class="select is-small">
      <select aria-label="Active profile" name="profileId" hx-post="/profiles/switch" hx-target="#main-view" hx-vals='{"currentTab":"${HtmlEscaper.esc(activeTab)}"}'>
        ${opts}
      </select>
    </div>
  </div>
  <div class="control">
    <button type="button" class="button is-small is-light" title="Edit active profile rules and defaults" hx-get="/profiles/drawer?profileId=${activeId}" hx-target="#modal-slot" hx-swap="innerHTML">${icon('gear')}</button>
  </div>
  <div class="control">
    <button type="button" class="button is-small is-link is-light" title="Create new profile" hx-get="/profiles/drawer" hx-target="#modal-slot" hx-swap="innerHTML">${icon('plus-lg')}</button>
  </div>
</div>"""
    }

    /**
     * Renders the top-right live LLM status pill showing phase dot, active model, and decode tok/s.
     * Inputs: telemetry (TelemetrySnapshot).
     * Output: Escaped HTML fragment.
     */
    static String topStatusPill(TelemetrySnapshot telemetry) {
        String phase = telemetry?.phase ?: 'idle'
        boolean lmsOffline = (telemetry?.lmStudio?.reachable == false) && (telemetry?.activeModelLabel == 'No model loaded')
        String dotClass = phase in ['reading', 'thinking', 'generating', 'loading']
            ? 'status-dot--busy'
            : (phase == 'error' ? 'status-dot--err' : (lmsOffline ? 'status-dot--warn' : 'status-dot--ok'))

        String modelText = HtmlEscaper.esc(HtmlEscaper.clip(telemetry?.activeModelLabel ?: 'No model loaded', 28))
        String phaseText = HtmlEscaper.esc(telemetry?.phaseLabel ?: 'Idle')
        Double speed = telemetry?.liveDecodeTps ?: telemetry?.lastDecodeTps
        String speedPart = (speed != null) ? " &middot; ${String.format(Locale.ROOT, '%.1f', speed)} tok/s" : ''

        return """<a href="/dashboard" class="status-pill" hx-get="/dashboard" hx-target="#main-view" hx-push-url="/dashboard" title="Open LLM Status Dashboard">
  <span class="status-dot ${dotClass}"></span>
  <span>${modelText}</span>
  <span class="meta">&middot; ${phaseText}${speedPart}</span>
</a>"""
    }

    /**
     * Renders the inline Profile creation or editing drawer inside #modal-slot.
     * Inputs: profile (Profile null when creating new), modelOptions (List<Map>), canDelete (boolean).
     * Output: Escaped HTML fragment.
     */
    static String profileDrawer(Profile profile, List<Map<String, Object>> modelOptions, boolean canDelete) {
        boolean editing = (profile != null)
        String actionUrl = editing ? "/profiles/${HtmlEscaper.esc(profile.id)}/update" : '/profiles'
        String currentRef = editing ? profile.defaultModelRef() : ''
        String currentThinking = editing ? profile.defaultThinking : 'auto'

        StringBuilder modelOpts = new StringBuilder('<option value="">Automatic (LM Studio / first available)</option>')
        for (Map opt : (modelOptions ?: [])) {
            String ref = opt.ref?.toString() ?: ''
            String sel = (ref == currentRef) ? ' selected' : ''
            modelOpts << "<option value=\"${HtmlEscaper.esc(ref)}\"${sel}>${HtmlEscaper.esc(opt.displayName)}</option>"
        }

        StringBuilder thinkingOpts = new StringBuilder()
        for (String t : Profile.THINKING_EFFORTS) {
            String sel = (t == currentThinking) ? ' selected' : ''
            thinkingOpts << "<option value=\"${t}\"${sel}>${t.capitalize()}</option>"
        }

        String deleteBtn = (editing && canDelete)
            ? "<button type=\"button\" class=\"button is-small is-danger is-light\" hx-post=\"/profiles/${HtmlEscaper.esc(profile.id)}/delete\" hx-target=\"#main-view\" hx-confirm=\"Delete profile '${HtmlEscaper.esc(profile.name)}' and all its projects and chats?\">${icon('trash')}&nbsp;Delete Profile</button>"
            : ''

        return """<section class="drawer-panel" aria-label="${editing ? 'Edit Profile' : 'New Profile'}">
  <div class="level is-mobile mb-3">
    <div class="level-left"><h2 class="title is-5 mb-0">${icon('person-badge')}&nbsp;${editing ? 'Profile Settings: ' + HtmlEscaper.esc(profile.name) : 'Create New Profile'}</h2></div>
    <div class="level-right"><button type="button" class="button is-small is-light" data-close-modal="1">Close</button></div>
  </div>
  <form hx-post="${actionUrl}" hx-target="${editing ? '#notice' : '#main-view'}" hx-swap="innerHTML">
    ${editing ? "<input type=\"hidden\" name=\"ifRevision\" value=\"${profile.revision}\">" : ''}
    <div class="columns is-multiline">
      <div class="column is-4">
        <label class="label is-small" for="prof-name">Profile Name</label>
        <input id="prof-name" class="input is-small" type="text" name="name" required maxlength="80" value="${HtmlEscaper.esc(profile?.name ?: '')}" placeholder="e.g. Engineering, Research">
      </div>
      <div class="column is-4">
        <label class="label is-small" for="prof-model">Default Model</label>
        <div class="select is-small is-fullwidth"><select id="prof-model" name="defaultModelRef">${modelOpts}</select></div>
      </div>
      <div class="column is-4">
        <label class="label is-small" for="prof-thinking">Default Reasoning Effort</label>
        <div class="select is-small is-fullwidth"><select id="prof-thinking" name="defaultThinking">${thinkingOpts}</select></div>
      </div>
      <div class="column is-12">
        <label class="label is-small" for="prof-desc">Description (optional)</label>
        <input id="prof-desc" class="input is-small" type="text" name="description" maxlength="240" value="${HtmlEscaper.esc(profile?.description ?: '')}" placeholder="Short note describing this workspace profile">
      </div>
      <div class="column is-12">
        <label class="label is-small" for="prof-rules">Profile Global System Rules (applied before Project Meta-Prompts in all chats of this profile)</label>
        <textarea id="prof-rules" class="textarea is-small" rows="4" name="globalRules" placeholder="Optional base instructions for every chat in this profile...">${HtmlEscaper.esc(profile?.globalRules ?: '')}</textarea>
      </div>
    </div>
    <div class="level is-mobile mt-2">
      <div class="level-left">
        <button type="submit" class="button is-small is-link">${icon('check-lg')}&nbsp;${editing ? 'Save Profile' : 'Create &amp; Switch'}</button>
        <button type="button" class="button is-small is-light ml-2" data-close-modal="1">Cancel</button>
      </div>
      <div class="level-right">${deleteBtn}</div>
    </div>
  </form>
</section>"""
    }

    /**
     * Renders an accessible notification banner inside #notice.
     * Inputs: ok (boolean), message (String), toneOverride (String optional 'warning').
     * Output: Escaped HTML fragment.
     */
    static String notice(boolean ok, String message, String toneOverride = null) {
        String tone = toneOverride ?: (ok ? 'is-link' : 'is-danger')
        String ic = ok ? 'check-circle' : 'exclamation-octagon'
        return "<div class=\"notification ${tone} is-light\">${icon(ic)}&nbsp;${HtmlEscaper.esc(message)}</div>"
    }
}
