/*
 * File: src/main/groovy/canoe/views/ProjectSettingsViews.groovy
 * Purpose: Renders the Project creation form and the Project Settings workbench, including
 *          project-level model/sampling overrides, the ordered composable Meta-Prompts
 *          stack (add, edit with revision guard, toggle, move up/down, delete), and the
 *          live Effective System Prompt Preview.
 */
package canoe.views

import canoe.domain.MetaPrompt
import canoe.domain.Project
import canoe.markdown.HtmlEscaper

class ProjectSettingsViews {

    /**
     * Renders the inline New Project creation form inside #chat-stage.
     * Inputs: none.
     * Output: Escaped HTML fragment.
     */
    static String newProjectForm() {
        return """<div class="p-4">
  <h2 class="title is-4">${LayoutViews.icon('folder-plus')}&nbsp;Create Project in Active Profile</h2>
  <p class="meta mb-3">Projects group related conversations and provide a dedicated Project Settings space for ordered Meta-Prompts.</p>
  <form class="box" hx-post="/projects" hx-target="#chat-stage" hx-swap="innerHTML">
    <div class="field">
      <label class="label is-small" for="new-proj-name">Project Name</label>
      <input id="new-proj-name" class="input" type="text" name="name" required maxlength="100" placeholder="e.g. Canoe Backend, Kubernetes SRE, Paper Review">
    </div>
    <div class="field">
      <label class="label is-small" for="new-proj-desc">Description (optional)</label>
      <input id="new-proj-desc" class="input" type="text" name="description" maxlength="500" placeholder="Purpose and scope of this project">
    </div>
    <div class="buttons">
      <button type="submit" class="button is-link">${LayoutViews.icon('check-lg')}&nbsp;Create Project &amp; Configure Meta-Prompts</button>
    </div>
  </form>
</div>"""
    }

    /**
     * Renders the complete Project Settings & Meta-Prompts workbench inside #chat-stage.
     * Inputs: project (Project), metaPrompts (List<MetaPrompt>), promptPreview (Map),
     *         modelOptions (List<Map>).
     * Output: Escaped HTML fragment.
     */
    static String projectSettingsPanel(
        Project project,
        List<MetaPrompt> metaPrompts,
        Map<String, Object> promptPreview,
        List<Map<String, Object>> modelOptions
    ) {
        String pid = HtmlEscaper.esc(project.id)
        String currentRef = project.modelRef()
        StringBuilder modelOpts = new StringBuilder('<option value="">Inherit Profile default model</option>')
        for (Map opt : (modelOptions ?: [])) {
            String ref = opt.ref?.toString() ?: ''
            String sel = (ref == currentRef) ? ' selected' : ''
            modelOpts << "<option value=\"${HtmlEscaper.esc(ref)}\"${sel}>${HtmlEscaper.esc(opt.displayName)}</option>"
        }

        return """<div class="p-4">
  <div class="level is-mobile mb-3">
    <div class="level-left">
      <h1 class="title is-4 mb-0">${LayoutViews.icon('gear')}&nbsp;Project Settings: ${HtmlEscaper.esc(project.name)}</h1>
    </div>
    <div class="level-right">
      <div class="buttons are-small mb-0">
        <button type="button" class="button is-link" hx-post="/chats" hx-vals='{"projectId":"${pid}"}' hx-target="#chat-stage" hx-swap="innerHTML">${LayoutViews.icon('plus-circle')}&nbsp;New Chat in Project</button>
        <button type="button" class="button is-danger is-light" hx-post="/projects/${pid}/delete" hx-vals='{"chatAction":"detach"}' hx-target="#main-view" hx-confirm="Delete project '${HtmlEscaper.esc(project.name)}'? Existing chats will be preserved under Quick Chats.">${LayoutViews.icon('trash')}&nbsp;Delete Project</button>
      </div>
    </div>
  </div>

  <form class="box mb-4" hx-post="/projects/${pid}/update" hx-target="#chat-stage" hx-swap="innerHTML">
    <input type="hidden" name="ifRevision" value="${project.revision}">
    <h2 class="title is-6 mb-2">General &amp; Model Overrides (Revision ${project.revision})</h2>
    <div class="columns is-multiline">
      <div class="column is-4">
        <label class="label is-small" for="proj-name">Project Name</label>
        <input id="proj-name" class="input is-small" type="text" name="name" required maxlength="100" value="${HtmlEscaper.esc(project.name)}">
      </div>
      <div class="column is-8">
        <label class="label is-small" for="proj-model">Project Model Override</label>
        <div class="select is-small is-fullwidth"><select id="proj-model" name="modelRef">${modelOpts}</select></div>
      </div>
      <div class="column is-12">
        <label class="label is-small" for="proj-desc">Description</label>
        <input id="proj-desc" class="input is-small" type="text" name="description" maxlength="500" value="${HtmlEscaper.esc(project.description)}">
      </div>
      <div class="column is-4">
        <label class="label is-small" for="proj-temp">Temperature (0.0–2.0, optional)</label>
        <input id="proj-temp" class="input is-small num" type="text" name="temperature" value="${project.temperature != null ? project.temperature : ''}" placeholder="Provider default">
      </div>
      <div class="column is-4">
        <label class="label is-small" for="proj-topp">Top-P (0.0–1.0, optional)</label>
        <input id="proj-topp" class="input is-small num" type="text" name="topP" value="${project.topP != null ? project.topP : ''}" placeholder="Provider default">
      </div>
      <div class="column is-4">
        <label class="label is-small" for="proj-maxtok">Max Output Tokens (optional)</label>
        <input id="proj-maxtok" class="input is-small num" type="text" name="maxOutputTokens" value="${project.maxOutputTokens != null ? project.maxOutputTokens : ''}" placeholder="Provider default">
      </div>
    </div>
    <button type="submit" class="button is-small is-link">${LayoutViews.icon('save')}&nbsp;Save Project Settings</button>
  </form>

  <div id="project-metaprompts-zone">
    ${metaPromptsZone(project, metaPrompts, promptPreview)}
  </div>
</div>"""
    }

    /**
     * Renders the ordered Meta-Prompts stack, the Add Meta-Prompt form, and the Live Effective System Prompt Preview.
     * Inputs: project (Project), metaPrompts (List<MetaPrompt>), promptPreview (Map).
     * Output: Escaped HTML fragment for #project-metaprompts-zone.
     */
    static String metaPromptsZone(
        Project project,
        List<MetaPrompt> metaPrompts,
        Map<String, Object> promptPreview
    ) {
        String pid = HtmlEscaper.esc(project.id)
        List<MetaPrompt> list = metaPrompts ?: []

        StringBuilder cards = new StringBuilder()
        if (list.isEmpty()) {
            cards << '<p class="meta mb-3">No meta-prompts added to this project yet. Add one below to shape every chat inside this project.</p>'
        } else {
            list.eachWithIndex { MetaPrompt mp, int idx ->
                String mpid = HtmlEscaper.esc(mp.id)
                String catOpts = MetaPrompt.CATEGORIES.collect { String c ->
                    String sel = (c == mp.category) ? ' selected' : ''
                    return "<option value=\"${c}\"${sel}>${c.replace('_', ' ').capitalize()}</option>"
                }.join('')

                cards << """<article class="metaprompt-card ${mp.enabled ? '' : 'metaprompt-card--disabled'}">
  <div class="level is-mobile mb-2">
    <div class="level-left">
      <span class="tag is-link mr-2">#${mp.position}</span>
      <span class="tag is-link is-light mr-2">${HtmlEscaper.esc(mp.categoryLabel())}</span>
      <strong>${HtmlEscaper.esc(mp.title)}</strong>
      <span class="meta ml-2">(rev ${mp.revision} &middot; ${mp.enabled ? 'Enabled' : 'Muted'})</span>
    </div>
    <div class="level-right">
      <div class="buttons are-small mb-0">
        <button type="button" class="button is-light" ${idx == 0 ? 'disabled' : ''} hx-post="/projects/${pid}/meta-prompts/${mpid}/move" hx-vals='{"direction":"up"}' hx-target="#project-metaprompts-zone" title="Move up">${LayoutViews.icon('arrow-up')}</button>
        <button type="button" class="button is-light" ${idx == list.size() - 1 ? 'disabled' : ''} hx-post="/projects/${pid}/meta-prompts/${mpid}/move" hx-vals='{"direction":"down"}' hx-target="#project-metaprompts-zone" title="Move down">${LayoutViews.icon('arrow-down')}</button>
        <button type="button" class="button ${mp.enabled ? 'is-warning is-light' : 'is-link is-light'}" hx-post="/projects/${pid}/meta-prompts/${mpid}/toggle" hx-vals='{"enabled":"${mp.enabled ? '0' : '1'}"}' hx-target="#project-metaprompts-zone">${mp.enabled ? 'Mute' : 'Enable'}</button>
        <button type="button" class="button is-danger is-light" hx-post="/projects/${pid}/meta-prompts/${mpid}/delete" hx-target="#project-metaprompts-zone" hx-confirm="Delete meta-prompt '${HtmlEscaper.esc(mp.title)}'?">${LayoutViews.icon('trash')}</button>
      </div>
    </div>
  </div>
  <form hx-post="/projects/${pid}/meta-prompts/${mpid}/update" hx-target="#project-metaprompts-zone" hx-swap="innerHTML">
    <input type="hidden" name="ifRevision" value="${mp.revision}">
    <div class="columns is-multiline mb-1">
      <div class="column is-7">
        <input class="input is-small" type="text" name="title" required maxlength="120" value="${HtmlEscaper.esc(mp.title)}" aria-label="Meta-prompt title">
      </div>
      <div class="column is-5">
        <div class="select is-small is-fullwidth"><select name="category" aria-label="Meta-prompt category">${catOpts}</select></div>
      </div>
      <div class="column is-12">
        <textarea class="textarea is-small" rows="3" name="content" required aria-label="Meta-prompt content">${HtmlEscaper.esc(mp.content)}</textarea>
      </div>
    </div>
    <button type="submit" class="button is-small is-link is-light">${LayoutViews.icon('check2')}&nbsp;Update Block</button>
  </form>
</article>"""
            }
        }

        String newCatOpts = MetaPrompt.CATEGORIES.collect { String c ->
            "<option value=\"${c}\">${c.replace('_', ' ').capitalize()}</option>"
        }.join('')

        String assembled = (promptPreview?.systemPrompt ?: '').toString()
        int layerCount = (promptPreview?.layerCount ?: 0) as int
        int byteCount = (promptPreview?.byteCount ?: 0) as int
        int estTok = (promptPreview?.estimatedTokens ?: 0) as int

        return """<div class="box mb-4">
  <h2 class="title is-5 mb-2">${LayoutViews.icon('layers')}&nbsp;Project Meta-Prompts Stack (${list.size()})</h2>
  <p class="meta mb-3">Enabled blocks are injected in exact numeric order after Profile Global Rules for every chat inside <strong>${HtmlEscaper.esc(project.name)}</strong>. Standalone Quick Chats never include these blocks.</p>
  ${cards}

  <hr>
  <h3 class="title is-6 mb-2">${LayoutViews.icon('plus-square')}&nbsp;Add Meta-Prompt Block</h3>
  <form hx-post="/projects/${pid}/meta-prompts" hx-target="#project-metaprompts-zone" hx-swap="innerHTML">
    <div class="columns is-multiline">
      <div class="column is-7">
        <label class="label is-small" for="new-mp-title">Block Title</label>
        <input id="new-mp-title" class="input is-small" type="text" name="title" required maxlength="120" placeholder="e.g. Domain Constraints, Output Contract, Code Style">
      </div>
      <div class="column is-5">
        <label class="label is-small" for="new-mp-cat">Category</label>
        <div class="select is-small is-fullwidth"><select id="new-mp-cat" name="category">${newCatOpts}</select></div>
      </div>
      <div class="column is-12">
        <label class="label is-small" for="new-mp-body">Prompt Instructions</label>
        <textarea id="new-mp-body" class="textarea is-small" rows="4" name="content" required placeholder="Write the system meta-prompt instructions for this project..."></textarea>
      </div>
    </div>
    <button type="submit" class="button is-small is-link">${LayoutViews.icon('plus-lg')}&nbsp;Add Meta-Prompt</button>
  </form>
</div>

<div id="effective-prompt-preview" class="box">
  <div class="level is-mobile mb-2">
    <div class="level-left"><h2 class="title is-6 mb-0">${LayoutViews.icon('eye')}&nbsp;Live Effective System Prompt Preview</h2></div>
    <div class="level-right"><span class="meta num">${layerCount} active layers &middot; ${byteCount} bytes &middot; ~${estTok} tokens <span class="prov-badge prov-badge--warn">Estimated</span></span></div>
  </div>
  ${assembled ? "<pre class=\"code-pre\">${HtmlEscaper.esc(assembled)}</pre>" : '<p class="meta">No enabled layers yet — no system prompt will be transmitted.</p>'}
</div>"""
    }
}
