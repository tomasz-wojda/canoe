/*
 * File: src/main/groovy/canoe/views/ChatViews.groovy
 * Purpose: Renders Tab 1 (Chat Workspace): the left sidebar containing Standalone Quick Chats
 *          (outside any project) and Project folders, FTS5 search, the main conversation
 *          stage with collapsible Effective System Prompt Inspector, <details> thinking/
 *          reasoning disclosures, Markdown bubbles, and the composer with model picker & Stop.
 */
package canoe.views

import canoe.domain.Chat
import canoe.domain.ChatMessage
import canoe.domain.Profile
import canoe.domain.Project
import canoe.domain.Provenance
import canoe.markdown.HtmlEscaper
import canoe.markdown.MarkdownRenderer

class ChatViews {

    /**
     * Renders the complete two-pane Chat workspace (#main-view content for Tab 1).
     * Inputs: profile (Profile), projects (List<Project>), chats (List<Chat>),
     *         activeChat (Chat nullable), stageHtml (String right-pane content), searchQuery (String).
     * Output: Escaped HTML String.
     */
    static String chatTab(
        Profile profile,
        List<Project> projects,
        List<Chat> chats,
        Chat activeChat,
        String stageHtml,
        String searchQuery = ''
    ) {
        return """<div class="chat-workspace">
  <aside class="chat-sidebar" aria-label="Conversations and projects">
    <div class="buttons mb-2">
      <button id="btn-new-quick-chat" type="button" class="button is-small is-link is-fullwidth" hx-post="/chats" hx-target="#chat-stage" hx-swap="innerHTML" title="Start a standalone chat outside of any project (Shortcut: n)">
        ${LayoutViews.icon('plus-circle')}&nbsp;New Quick Chat
      </button>
    </div>
    <div class="field mb-2">
      <div class="control">
        <input id="chat-search" class="input is-small" type="search" name="q" value="${HtmlEscaper.esc(searchQuery ?: '')}" placeholder="Search chats… ( / )" autocomplete="off" aria-label="Search chats" hx-get="/chats/search" hx-trigger="keyup changed delay:200ms, search" hx-target="#sidebar-chats" hx-swap="innerHTML">
      </div>
    </div>
    <button class="button is-small is-light mb-2" type="button" hx-get="/chats/archived" hx-target="#chat-stage">Archived chats</button>
    <div id="sidebar-chats" sse-swap="sidebar-chats" hx-swap="innerHTML">
      ${sidebarLists(profile, projects, chats, activeChat?.id)}
    </div>
  </aside>
  <section id="chat-stage" class="chat-stage" aria-label="Active workspace stage">
    ${stageHtml}
  </section>
</div>"""
    }

    static String archivedList(List<Chat> chats) {
        StringBuilder html = new StringBuilder('<section class="p-4"><h2 class="title is-5">Archived chats</h2>')
        if (!chats) html << '<p>No archived chats.</p>'
        for (Chat chat : chats) {
            html << """<div class="mb-2"><button type="button" class="button is-small is-link is-light"
              hx-post="/chats/${HtmlEscaper.esc(chat.id)}/archive" hx-vals='{"archived":"0"}'
              hx-target="#main-view">Restore</button> ${HtmlEscaper.esc(chat.title)}</div>"""
        }
        return html.append('</section>').toString()
    }

    /**
     * Renders the sidebar's Quick Chats (project_id == null) list and Projects accordion.
     * Inputs: profile (Profile), projects (List<Project>), chats (List<Chat>), activeChatId (String nullable).
     * Output: Escaped HTML fragment.
     */
    static String sidebarLists(
        Profile profile,
        List<Project> projects,
        List<Chat> chats,
        String activeChatId
    ) {
        List<Chat> allChats = chats ?: []
        List<Chat> quickChats = allChats.findAll { Chat c -> c.isQuickChat() }

        StringBuilder html = new StringBuilder()
        html << '<div class="sidebar-section-label"><span>Quick Chats (No Project)</span></div>'
        if (quickChats.isEmpty()) {
            html << '<p class="meta mb-2">No standalone quick chats yet.</p>'
        } else {
            html << '<div class="chat-list mb-3">'
            for (Chat c : quickChats) {
                html << chatSidebarRow(c, c.id == activeChatId)
            }
            html << '</div>'
        }

        html << """<div class="sidebar-section-label">
  <span>Projects (${(projects ?: []).size()})</span>
  <button type="button" class="button is-small is-light" hx-get="/projects/new-form" hx-target="#chat-stage" hx-swap="innerHTML" title="Create a new project with meta-prompts">${LayoutViews.icon('folder-plus')}&nbsp;New</button>
</div>"""

        if (projects == null || projects.isEmpty()) {
            html << '<p class="meta">Create a project to group chats and attach ordered meta-prompts.</p>'
        } else {
            for (Project proj : projects) {
                List<Chat> projChats = allChats.findAll { Chat c -> c.projectId == proj.id }
                String pid = HtmlEscaper.esc(proj.id)
                html << """<div class="project-group">
  <div class="project-group__head">
    <span>${LayoutViews.icon('folder2-open')}&nbsp;${HtmlEscaper.esc(HtmlEscaper.clip(proj.name, 22))}</span>
    <div class="buttons are-small mb-0">
      <button type="button" class="button is-small is-link is-light" title="New chat in ${HtmlEscaper.esc(proj.name)}" hx-post="/chats" hx-vals='{"projectId":"${pid}"}' hx-target="#chat-stage" hx-swap="innerHTML">${LayoutViews.icon('plus')}</button>
      <button type="button" class="button is-small is-light" title="Project settings &amp; meta-prompts" hx-get="/projects/${pid}/settings" hx-target="#chat-stage" hx-swap="innerHTML">${LayoutViews.icon('gear')}</button>
    </div>
  </div>
  <div class="project-group__body">
    ${projChats.isEmpty() ? '<p class="meta">No chats in project.</p>' : '<div class="chat-list">' + projChats.collect { Chat c -> chatSidebarRow(c, c.id == activeChatId) }.join('') + '</div>'}
  </div>
</div>"""
            }
        }
        return html.toString()
    }

    /**
     * Renders one clickable chat entry inside the sidebar list with pin indicator.
     */
    private static String chatSidebarRow(Chat chat, boolean active) {
        String cid = HtmlEscaper.esc(chat.id)
        String pinIcon = chat.pinned ? "${LayoutViews.icon('pin-angle-fill')}&nbsp;" : ''
        return """<div class="chat-row ${active ? 'is-active' : ''}">
  <button type="button" class="chat-row__link" hx-get="/chats/${cid}" hx-target="#chat-stage" hx-push-url="/chat?chatId=${cid}" title="${HtmlEscaper.esc(chat.title)}">${pinIcon}${HtmlEscaper.esc(HtmlEscaper.clip(chat.title, 30))}</button>
</div>"""
    }

    /**
     * Renders the right-hand conversation stage (header + Effective Prompt Inspector + transcript + composer).
     * Inputs: chat (Chat nullable), project (Project nullable), allProjects (List<Project>),
     *         messages (List<ChatMessage>), promptInspection (Map), modelOptions (List<Map>),
     *         resolvedTarget (Map), streaming (boolean).
     * Output: Escaped HTML fragment for #chat-stage.
     */
    static String chatStage(
        Chat chat,
        Project project,
        List<Project> allProjects,
        List<ChatMessage> messages,
        Map<String, Object> promptInspection,
        List<Map<String, Object>> modelOptions,
        Map<String, Object> resolvedTarget,
        boolean streaming
    ) {
        if (chat == null) {
            return """<div class="p-5">
  <h2 class="title is-4">${LayoutViews.icon('compass')}&nbsp;Welcome to Canoe</h2>
  <p class="mb-3">Start a <strong>Quick Chat</strong> outside of any project for immediate questions, or create a <strong>Project</strong> to configure ordered <strong>Meta-Prompts</strong> shared across its conversations.</p>
  <div class="buttons">
    <button type="button" class="button is-link" hx-post="/chats" hx-target="#chat-stage" hx-swap="innerHTML">${LayoutViews.icon('plus-circle')}&nbsp;Start Quick Chat</button>
    <button type="button" class="button is-link is-light" hx-get="/projects/new-form" hx-target="#chat-stage" hx-swap="innerHTML">${LayoutViews.icon('folder-plus')}&nbsp;Create Project</button>
  </div>
</div>"""
        }

        String cid = HtmlEscaper.esc(chat.id)
        String scopeBadge = project != null
            ? "<button type=\"button\" class=\"tag is-link is-light\" hx-get=\"/projects/${HtmlEscaper.esc(project.id)}/settings\" hx-target=\"#chat-stage\" title=\"Open project meta-prompts\">${LayoutViews.icon('folder2-open')}&nbsp;Project: ${HtmlEscaper.esc(project.name)}</button>"
            : "<span class=\"tag is-light\">${LayoutViews.icon('lightning')}&nbsp;Quick Chat (outside project)</span>"

        StringBuilder moveOpts = new StringBuilder("<option value=\"\"${chat.isQuickChat() ? ' selected' : ''}>Quick Chats (No project)</option>")
        for (Project p : (allProjects ?: [])) {
            String sel = (chat.projectId == p.id) ? ' selected' : ''
            moveOpts << "<option value=\"${HtmlEscaper.esc(p.id)}\"${sel}>Project: ${HtmlEscaper.esc(p.name)}</option>"
        }

        int layerCount = (promptInspection?.layerCount ?: 0) as int
        int estTokens = (promptInspection?.estimatedTokens ?: 0) as int
        String assembledText = (promptInspection?.systemPrompt ?: '').toString()
        String layersSummary = ((List<Map>) (promptInspection?.layers ?: [])).collect { Map l ->
            HtmlEscaper.esc(l.title?.toString())
        }.join(' &rarr; ')

        StringBuilder transcriptHtml = new StringBuilder()
        if (messages == null || messages.isEmpty()) {
            if (!resolvedTarget?.connection) {
                transcriptHtml << '<p class="meta" data-empty-chat>Select an available model before sending.</p>'
            } else {
                transcriptHtml << "<p class=\"meta\" data-empty-chat>Conversation is ready. Model target: <strong>${HtmlEscaper.esc(resolvedTarget?.connection?.name ?: 'LM Studio')} &middot; ${HtmlEscaper.esc(resolvedTarget?.modelId ?: 'local')}</strong>.</p>"
            }
        } else {
            for (ChatMessage msg : messages) {
                transcriptHtml << messageArticle(msg, streaming && msg.state == 'streaming')
            }
        }

        String selectedModelRef = resolvedTarget?.modelRef ?: ''
        StringBuilder modelSelectOpts = new StringBuilder()
        if (!modelOptions?.any { it.ref == selectedModelRef }) {
            modelSelectOpts << '<option value="" selected disabled>Select an available model</option>'
        }
        if (modelOptions) {
            for (Map opt : modelOptions) {
                String ref = opt.ref?.toString() ?: ''
                String sel = (ref == selectedModelRef) ? ' selected' : ''
                modelSelectOpts << "<option value=\"${HtmlEscaper.esc(ref)}\"${sel}>${HtmlEscaper.esc(opt.displayName)}</option>"
            }
        }

        StringBuilder thinkingOpts = new StringBuilder()
        for (String t : Profile.THINKING_EFFORTS) {
            String sel = (t == chat.thinkingEffort) ? ' selected' : ''
            thinkingOpts << "<option value=\"${t}\"${sel}>Reasoning: ${t.capitalize()}</option>"
        }

        return """<div id="chat-header" class="chat-stage__head">
  <div class="level is-mobile mb-2">
    <div class="level-left">
      <h1 class="title is-5 mb-0 mr-2">${HtmlEscaper.esc(chat.title)}</h1>
      ${scopeBadge}
    </div>
    <div class="level-right">
      <div class="field is-grouped is-grouped-multiline mb-0">
        <div class="control">
          <div class="select is-small">
            <select aria-label="Move chat scope" name="projectId" hx-post="/chats/${cid}/move" hx-target="#chat-stage" hx-swap="innerHTML">${moveOpts}</select>
          </div>
        </div>
        <div class="control">
          <button type="button" class="button is-small is-light" hx-post="/chats/${cid}/pin" hx-vals='{"pinned":"${chat.pinned ? '0' : '1'}"}' hx-target="#sidebar-chats" title="${chat.pinned ? 'Unpin' : 'Pin'}">${LayoutViews.icon(chat.pinned ? 'pin-angle-fill' : 'pin-angle')}</button>
        </div>
        <div class="control">
          <a class="button is-small is-light" href="/chats/${cid}/export?format=md" title="Export Markdown">${LayoutViews.icon('download')}&nbsp;.md</a>
        </div>
        <div class="control">
          <a class="button is-small is-light" href="/chats/${cid}/export?format=json" title="Export JSON">.json</a>
        </div>
        <div class="control">
          <button type="button" class="button is-small is-light" hx-post="/chats/${cid}/archive" hx-target="#main-view" hx-vals='{"archived":"${chat.archived ? '0' : '1'}"}'>${chat.archived ? 'Restore' : 'Archive'}</button>
          <button type="button" class="button is-small is-danger is-light" aria-label="Delete conversation" title="Delete conversation" hx-post="/chats/${cid}/delete" hx-target="#main-view" hx-confirm="Delete conversation '${HtmlEscaper.esc(chat.title)}'?">${LayoutViews.icon('trash')}</button>
        </div>
      </div>
    </div>
  </div>
  <details class="prompt-inspector">
    <summary><strong>${LayoutViews.icon('terminal')}&nbsp;Effective System Prompt</strong>: ${layerCount} active layer${layerCount == 1 ? '' : 's'} &middot; ~${estTokens} tokens <span class="prov-badge prov-badge--warn">Estimated</span>${layersSummary ? " &middot; <span class=\"meta\">${layersSummary}</span>" : ''}</summary>
    ${assembledText ? "<pre>${HtmlEscaper.esc(assembledText)}</pre>" : '<p class="meta mt-2">No active global rules or project meta-prompts; no system message is sent upstream.</p>'}
  </details>
</div>

<div id="chat-transcript" class="chat-transcript" data-pinned-bottom="1">
  ${transcriptHtml}
</div>

<div class="chat-composer">
  <div class="level is-mobile mb-1">
    <div class="level-left">
      <button id="jump-bottom-pill" type="button" class="button is-small is-link is-light is-hidden-el">${LayoutViews.icon('arrow-down')}&nbsp;Jump to latest</button>
    </div>
    <div class="level-right">
      <span class="meta num">Chat reported tokens: ${chat.totalTokensIn} in / ${chat.totalTokensOut} out</span>
    </div>
  </div>
  <form id="chat-composer-form" hx-post="/chats/${cid}/messages" hx-target="#chat-transcript" hx-swap="beforeend">
    <div class="composer-controls">
      <div class="select is-small">
        <select required name="modelRef" aria-label="Chat model">${modelSelectOpts}</select>
      </div>
      <div class="select is-small">
        <select name="thinkingEffort" aria-label="Reasoning effort">${thinkingOpts}</select>
      </div>
      <button id="btn-stop-stream" type="button" class="button is-small is-danger is-light" hx-post="/chats/${cid}/stop" hx-target="#notice" hx-swap="innerHTML" title="Abort active generation (Escape)">
        ${LayoutViews.icon('stop-circle')}&nbsp;Stop
      </button>
    </div>
    <div class="field has-addons mb-0">
      <div class="control is-expanded">
        <textarea id="chat-composer-input" class="textarea is-small" rows="2" name="content" required placeholder="Message LLM… (Enter to send, Shift+Enter for newline)"></textarea>
      </div>
      <div class="control">
        <button type="submit" class="button is-link">${LayoutViews.icon('send')}&nbsp;Send</button>
      </div>
    </div>
  </form>
</div>"""
    }

    /**
     * Renders a single user or assistant <article> message card with stable SSE sub-targets on assistant turns.
     * Inputs: msg (ChatMessage), activelyStreaming (boolean).
     * Output: Escaped HTML fragment.
     */
    static String messageArticle(ChatMessage msg, boolean activelyStreaming = false) {
        String mid = HtmlEscaper.esc(msg.id)
        String timeShort = (msg.createdAt ?: '').replaceFirst(/^\d{4}-\d{2}-\d{2}T/, '').replaceFirst(/\..*$/, '')
        if (msg.role == 'user') {
            // MarkdownRenderer.render safely escapes HTML and preserves code fences
            return """<article id="msg-${mid}" class="msg-card msg-card--user">
  <div class="msg-card__head"><span>${LayoutViews.icon('person')}&nbsp;You</span><span class="num">${HtmlEscaper.esc(timeShort)}</span></div>
  <div class="msg-card__body">${MarkdownRenderer.render(msg.content)}</div>
</article>"""
        }

        String providerLabel = [msg.providerName, msg.modelId].findAll { it }.join(' · ') ?: 'Assistant'
        return """<article id="msg-${mid}" class="msg-card">
  <div class="msg-card__head"><span>${LayoutViews.icon('robot')}&nbsp;${HtmlEscaper.esc(providerLabel)}</span><span class="num">${HtmlEscaper.esc(timeShort)}</span></div>
  <div id="msg-${mid}-body" class="msg-card__body" sse-swap="msg-${mid}-body" hx-swap="innerHTML">${assistantBodyHtml(msg)}</div>
  <footer id="msg-${mid}-meta" class="msg-card__meta" sse-swap="msg-${mid}-meta" hx-swap="innerHTML">${assistantMetaHtml(msg, activelyStreaming)}</footer>
</article>"""
    }

    /**
     * Renders the inner body of an assistant message (optional collapsible <details> reasoning + Markdown content + error banner).
     * Inputs: msg (ChatMessage).
     * Output: Escaped HTML fragment safe for SSE single-line swap.
     */
    static String assistantBodyHtml(ChatMessage msg) {
        StringBuilder sb = new StringBuilder()
        if (msg.hasReasoning()) {
            String durLabel = msg.reasoningMs != null
                ? String.format(Locale.ROOT, 'Thought for %.1f s', msg.reasoningMs / 1000.0d)
                : 'Thinking…'
            // Encode reasoning newlines as &#10; so pre-wrap layout survives single-line SSE transport
            String safeReasoning = HtmlEscaper.esc(msg.reasoning).replace('\r\n', '&#10;').replace('\n', '&#10;')
            sb << """<details class="reasoning-box">
  <summary>${LayoutViews.icon('lightbulb')}&nbsp;${HtmlEscaper.esc(durLabel)}</summary>
  <div class="reasoning-box__body">${safeReasoning}</div>
</details>"""
        }

        if (msg.content != null && !msg.content.isEmpty()) {
            sb << MarkdownRenderer.render(msg.content)
        } else if (msg.state == 'streaming' && !msg.hasReasoning()) {
            sb << '<p class="meta">Waiting for first token…</p>'
        }

        if (msg.state == 'done' && msg.finishReason in ['length', 'max_tokens']) {
            String detail = msg.content?.trim() ? 'The answer may be incomplete.' : 'The model produced no final answer.'
            sb << """<p class="notification is-warning is-light mt-2" role="status">Output limit reached. $detail Increase the output token limit or ask for a shorter answer.</p>"""
        }
        if (msg.state == 'error' && msg.errorMessage) {
            sb << "<div class=\"notification is-danger is-light mt-2\">${LayoutViews.icon('exclamation-triangle')}&nbsp;${HtmlEscaper.esc(msg.errorMessage)}</div>"
        }
        return sb.toString()
    }

    /**
     * Renders the footer metadata bar of an assistant message (token counts, provenance badge, TTFT, decode tok/s, Branch button).
     * Inputs: msg (ChatMessage), streaming (boolean).
     * Output: Escaped HTML fragment.
     */
    static String assistantMetaHtml(ChatMessage msg, boolean streaming = false) {
        List<String> stats = []
        if (streaming || msg.state == 'streaming') {
            stats << """<span class="prov-badge prov-badge--warn" hx-get="/chats/${HtmlEscaper.esc(msg.chatId)}/messages/${HtmlEscaper.esc(msg.id)}" hx-trigger="every 2s" hx-target="closest article" hx-swap="outerHTML">Streaming</span>"""
        } else if (msg.state == 'cancelled') {
            stats << '<span class="prov-badge prov-badge--warn">Cancelled</span>'
        } else if (msg.state == 'error') {
            stats << '<span class="prov-badge prov-badge--err">Error</span>'
        }

        if (msg.tokensIn != null || msg.tokensOut != null) {
            String inTxt = msg.tokensIn != null ? "${msg.tokensIn} in" : '? in'
            String outTxt = msg.tokensOut != null ? "${msg.tokensOut} out" : '? out'
            String provTone = Provenance.cssTone(msg.usageSource)
            String provLbl = Provenance.badgeLabel(msg.usageSource)
            stats << "<span class=\"num\">${inTxt} / ${outTxt}</span> <span class=\"prov-badge prov-badge--${provTone}\">${HtmlEscaper.esc(provLbl)}</span>"
        }
        if (msg.ttftMs != null) {
            stats << "<span class=\"num\">TTFT ${msg.ttftMs} ms</span>"
        }
        if (msg.decodeTps != null) {
            stats << "<span class=\"num\">${String.format(Locale.ROOT, '%.1f', msg.decodeTps)} tok/s</span>"
        }
        if (msg.durationMs != null && !streaming) {
            stats << "<span class=\"num\">${String.format(Locale.ROOT, '%.2f', msg.durationMs / 1000.0d)} s</span>"
        }

        String branchBtn = (!streaming && msg.state in ['done', 'cancelled'] && msg.chatId && msg.id)
            ? "<button type=\"button\" class=\"button is-small is-light\" hx-post=\"/chats/${HtmlEscaper.esc(msg.chatId)}/branch\" hx-vals='{\"messageId\":\"${HtmlEscaper.esc(msg.id)}\"}' hx-target=\"#chat-stage\" title=\"Create a new chat branch up to this reply\">${LayoutViews.icon('signpost-split')}&nbsp;Branch</button>"
            : ''

        return "<div>${stats.join(' &middot; ')}</div><div>${branchBtn}</div>"
    }
}
