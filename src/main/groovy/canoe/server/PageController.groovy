/*
 * File: src/main/groovy/canoe/server/PageController.groovy
 * Purpose: Handles top-level shell and 3-tab navigation routes (GET /, /chat, /dashboard, /models),
 *          Profile drawer and CRUD/switch routes (/profiles/*), and shared SSE broadcast helpers
 *          keeping top navigation, sidebar lists, and dashboard panels synchronized across tabs.
 */
package canoe.server

import canoe.domain.Chat
import canoe.domain.ChatMessage
import canoe.domain.Profile
import canoe.domain.Project
import canoe.domain.ProviderConnection
import canoe.domain.TelemetrySnapshot
import canoe.domain.ValidationException
import canoe.events.EventHub
import canoe.service.ChatService
import canoe.service.LmStudioLifecycleService
import canoe.service.ProfileService
import canoe.service.ProjectService
import canoe.service.ProviderService
import canoe.telemetry.TelemetryCollector
import canoe.views.ChatViews
import canoe.views.DashboardViews
import canoe.views.LayoutViews
import canoe.views.ModelSettingsViews
import io.javalin.Javalin
import io.javalin.http.Context

class PageController {
    private static final String CLEAR_MODAL_OOB = '<div id="modal-slot" hx-swap-oob="innerHTML"></div>'

    private final ProfileService profileService
    private final ProjectService projectService
    private final ChatService chatService
    private final ProviderService providerService
    private final LmStudioLifecycleService lmStudioService
    private final TelemetryCollector telemetryCollector
    private final EventHub eventHub

    /**
     * Constructs PageController over application services, telemetry collector, and SSE EventHub.
     * Inputs: profileService, projectService, chatService, providerService, lmStudioService,
     *         telemetryCollector, eventHub.
     * Output: PageController instance.
     */
    PageController(
        ProfileService profileService,
        ProjectService projectService,
        ChatService chatService,
        ProviderService providerService,
        LmStudioLifecycleService lmStudioService,
        TelemetryCollector telemetryCollector,
        EventHub eventHub
    ) {
        this.profileService = profileService
        this.projectService = projectService
        this.chatService = chatService
        this.providerService = providerService
        this.lmStudioService = lmStudioService
        this.telemetryCollector = telemetryCollector
        this.eventHub = eventHub
    }

    /**
     * Registers shell, 3-tab navigation, and Profile management HTTP routes on the Javalin instance.
     * Inputs: app (Javalin server).
     * Output: void.
     */
    void register(Javalin app) {
        // app.get / app.post bind path templates to handler closures on Javalin's router
        app.get('/') { Context ctx -> handleChatTab(ctx) }
        app.get('/chat') { Context ctx -> handleChatTab(ctx) }
        app.get('/dashboard') { Context ctx -> handleDashboardTab(ctx) }
        app.get('/models') { Context ctx -> handleModelsTab(ctx) }

        app.get('/profiles/drawer') { Context ctx -> handleProfileDrawer(ctx) }
        app.post('/profiles') { Context ctx -> handleCreateProfile(ctx) }
        app.post('/profiles/switch') { Context ctx -> handleSwitchProfile(ctx, ctx.formParam('profileId')) }
        app.post('/profiles/{id}/activate') { Context ctx -> handleSwitchProfile(ctx, ctx.pathParam('id')) }
        app.post('/profiles/{id}/update') { Context ctx -> handleUpdateProfile(ctx) }
        app.post('/profiles/{id}/delete') { Context ctx -> handleDeleteProfile(ctx) }
    }

    /**
     * Serves Tab 1 (Chat Workspace) as either a partial #main-view fragment (for htmx tab switches)
     * or a complete HTML5 shell document.
     * Inputs: ctx (Javalin Context with optional queryParam 'chatId').
     * Output: void (writes HTML response).
     */
    void handleChatTab(Context ctx) {
        String requestedChatId = ctx.queryParam('chatId')?.trim() ?: null
        String mainHtml = renderChatTabFragment(ProfileSession.active(ctx), requestedChatId)
        respondTabOrShell(ctx, 'chat', mainHtml)
    }

    /**
     * Serves Tab 2 (Dashboard — Live LLM & Host Status) as partial #main-view or full HTML5 shell.
     * Inputs: ctx (Javalin Context with optional queryParam 'limit').
     * Output: void (writes HTML response).
     */
    void handleDashboardTab(Context ctx) {
        String limitRaw = ctx.queryParam('limit')?.trim()
        int limit = (limitRaw != null && limitRaw.isInteger())
            ? Math.max(1, Math.min(200, Integer.parseInt(limitRaw)))
            : 25
        String mainHtml = renderDashboardTabFragment(ProfileSession.active(ctx).id, limit)
        respondTabOrShell(ctx, 'dashboard', mainHtml)
    }

    /**
     * Serves Tab 3 (Models & Providers) as partial #main-view or full HTML5 shell.
     * Inputs: ctx (Javalin Context with optional queryParams 'editConnId' and 'preset').
     * Output: void (writes HTML response).
     */
    void handleModelsTab(Context ctx) {
        String editConnId = ctx.queryParam('editConnId')?.trim() ?: null
        String preset = ctx.queryParam('preset')?.trim() ?: 'google'
        String mainHtml = renderModelsTabFragment(editConnId, preset)
        respondTabOrShell(ctx, 'models', mainHtml)
    }

    /**
     * Renders the Profile create/edit drawer fragment into #modal-slot.
     * Inputs: ctx (Javalin Context with optional queryParam 'profileId').
     * Output: void.
     */
    void handleProfileDrawer(Context ctx) {
        String pid = ctx.queryParam('profileId')?.trim()
        // ProfileService.findById loads the target profile when editing, or null when creating
        Profile target = pid ? profileService.findById(pid) : null
        if (pid && target == null) {
            throw new ValidationException('Requested profile was not found.')
        }
        // ProfileService.listProfiles returns all profiles so last-profile deletion is prevented in UI
        boolean canDelete = profileService.listProfiles().size() > 1
        // LayoutViews.profileDrawer builds the escaped drawer form HTML
        String html = LayoutViews.profileDrawer(target, selectableModels(), canDelete)
        // SecurityGuards.sendHtml writes text/html UTF-8 output
        SecurityGuards.sendHtml(ctx, html)
    }

    /**
     * Creates and activates a new Profile, updates top-bar chrome via SSE, and renders the clean workspace.
     * Inputs: ctx (Javalin Context with formParams name, description, globalRules, defaultModelRef, defaultThinking).
     * Output: void.
     */
    void handleCreateProfile(Context ctx) {
        // ProfileService.createProfile persists and switches to the new profile
        Profile created = profileService.createProfile(
            ctx.formParam('name'),
            ctx.formParam('description'),
            ctx.formParam('globalRules'),
            ctx.formParam('defaultModelRef'),
            ctx.formParam('defaultThinking')
        )
        ProfileSession.select(ctx, created)
        broadcastTopBar(ctx, 'chat')
        broadcastNotice(ctx, true, "Created and activated profile '${created.name}'.")
        String html = renderChatTabFragment(ProfileSession.active(ctx), null)
        if (SecurityGuards.isHtmxRequest(ctx)) {
            html = html + CLEAR_MODAL_OOB
        }
        SecurityGuards.sendHtml(ctx, html)
    }

    /**
     * Switches the active Profile and returns the refreshed #main-view for the user's current tab.
     * Inputs: ctx (Javalin Context), profileId (String target profile ID).
     * Output: void.
     */
    void handleSwitchProfile(Context ctx, String profileId) {
        if (!profileId?.trim()) {
            throw new ValidationException('Select a profile to activate.')
        }
        String tab = normalizeTab(ctx.formParam('currentTab'))
        // ProfileService.switchProfile marks the chosen profile active in SQLite
        Profile active = profileService.switchProfile(profileId.trim())
        ProfileSession.select(ctx, active)
        broadcastTopBar(ctx, tab)
        broadcastNotice(ctx, true, "Switched active profile to '${active.name}'.")
        SecurityGuards.sendHtml(ctx, renderMainViewForTab(ctx, tab))
    }

    /**
     * Updates an existing Profile with optimistic revision concurrency checking (409 on stale revision).
     * Inputs: ctx (Javalin Context with pathParam 'id' and form fields including 'ifRevision').
     * Output: void.
     */
    void handleUpdateProfile(Context ctx) {
        String id = ctx.pathParam('id')
        // SecurityGuards.parseRevision validates numeric ifRevision token
        int expectedRev = SecurityGuards.parseRevision(ctx.formParam('ifRevision'))
        // ProfileService.updateProfile throws ConflictException if revision drifted
        Profile updated = profileService.updateProfile(
            id,
            ctx.formParam('name'),
            ctx.formParam('description'),
            ctx.formParam('globalRules'),
            ctx.formParam('defaultModelRef'),
            ctx.formParam('defaultThinking'),
            expectedRev
        )
        broadcastTopBar(ctx, 'chat')
        String noticeHtml = LayoutViews.notice(true, "Saved profile '${updated.name}' (revision ${updated.revision}).")
        // EventHub.broadcast synchronizes other open browser tabs
        eventHub.sendToSession(ctx, 'notice', noticeHtml)
        if (SecurityGuards.isHtmxRequest(ctx)) {
            noticeHtml = noticeHtml + CLEAR_MODAL_OOB
        }
        SecurityGuards.sendHtml(ctx, noticeHtml)
    }

    /**
     * Deletes a Profile (refusing if it is the sole remaining profile) and renders the fallback active Profile.
     * Inputs: ctx (Javalin Context with pathParam 'id').
     * Output: void.
     */
    void handleDeleteProfile(Context ctx) {
        String id = ctx.pathParam('id')
        // ProfileService.deleteProfile deletes cascaded projects/chats and activates next profile
        Profile fallback = profileService.deleteProfile(id)
        Profile nextActive = ProfileSession.active(ctx)
        if (nextActive.id == id) {
            nextActive = fallback
            ProfileSession.select(ctx, fallback)
        }
        telemetryCollector.forgetProfile(id)
        broadcastTopBar(ctx, 'chat')
        broadcastNotice(ctx, true, "Profile deleted. Active profile is now '${nextActive.name}'.")
        String html = renderChatTabFragment(ProfileSession.active(ctx), null)
        if (SecurityGuards.isHtmxRequest(ctx)) {
            html = html + CLEAR_MODAL_OOB
        }
        SecurityGuards.sendHtml(ctx, html)
    }

    /**
     * Lists non-archived Projects belonging to profileId.
     * Inputs: profileId (String).
     * Output: List<Project>.
     */
    List<Project> listProjectsForProfile(String profileId) {
        // ProjectService.listProjects queries projects scoped to profileId
        return projectService.listProjects(profileId, false)
    }

    /**
     * Aggregates selectable chat models across all enabled local LM Studio and cloud provider connections.
     * Inputs: none.
     * Output: List<Map<String, Object>> model options.
     */
    List<Map<String, Object>> selectableModels() {
        // LmStudioLifecycleService.currentState reads non-blocking cached runtime inventory
        List<Map> loadedLms = (lmStudioService.currentState().loadedModels as List<Map>) ?: []
        // ProviderService.listSelectableModels merges loaded LM Studio models with configured provider models
        return providerService.listSelectableModels(loadedLms)
    }

    /**
     * Renders the #main-view fragment for Tab 1 (Chat Workspace) scoped to the active Profile.
     * Inputs: requestedChatId (String optional chat ID to focus).
     * Output: Escaped HTML String.
     */
    String renderChatTabFragment(Profile active, String requestedChatId) {
        // ProjectService.listProjects loads non-archived projects in active profile
        List<Project> projects = projectService.listProjects(active.id, false)
        // ChatService.listChats loads pinned-first conversations in active profile
        List<Chat> chats = chatService.listChats(active.id)

        Chat selected = null
        if (requestedChatId) {
            Chat candidate = chatService.findChat(requestedChatId)
            if (candidate != null && candidate.profileId == active.id) {
                selected = candidate
            }
        }
        if (selected == null && !chats.isEmpty()) {
            selected = chats[0]
        }

        String stageHtml = renderChatStage(active, selected, projects)
        // ChatViews.chatTab renders the two-column sidebar + stage layout
        return ChatViews.chatTab(active, projects, chats, selected, stageHtml, '')
    }

    /**
     * Renders the #chat-stage right-hand conversation fragment for a specific Chat (or welcome screen if null).
     * Inputs: profile (Profile), chat (Chat nullable), preloadedProjects (List<Project> optional).
     * Output: Escaped HTML String.
     */
    String renderChatStage(Profile profile, Chat chat, List<Project> preloadedProjects = null) {
        List<Project> allProjects = preloadedProjects != null
            ? preloadedProjects
            : projectService.listProjects(profile.id, false)
        if (chat == null) {
            // ChatViews.chatStage with null chat renders the Quick Chat / Project welcome state
            return ChatViews.chatStage(null, null, allProjects, [], [:], [], [:], false)
        }
        Project owningProject = (!chat.isQuickChat() && chat.projectId)
            ? projectService.findProject(chat.projectId)
            : null
        List<ChatMessage> messages = chatService.listMessages(chat.id)
        Map<String, Object> promptInspection = chatService.inspectEffectivePrompt(chat)
        List<Map<String, Object>> modelOptions = selectableModels()
        Map<String, Object> resolvedTarget = chatService.resolveModelTarget(profile, owningProject, chat, null)
        boolean streaming = chatService.isStreaming(chat.id)
        return ChatViews.chatStage(
            chat,
            owningProject,
            allProjects,
            messages,
            promptInspection,
            modelOptions,
            resolvedTarget,
            streaming
        )
    }

    /**
     * Renders the #sidebar-chats fragment (Quick Chats + Projects accordion) for the active Profile.
     * Inputs: activeChatId (String nullable).
     * Output: Escaped HTML String.
     */
    String renderSidebarForActiveProfile(Profile active, String activeChatId) {
        List<Project> projects = projectService.listProjects(active.id, false)
        List<Chat> chats = chatService.listChats(active.id)
        // ChatViews.sidebarLists builds the Quick Chats and Projects sidebar HTML
        return ChatViews.sidebarLists(active, projects, chats, activeChatId)
    }

    /**
     * Renders the #main-view fragment for Tab 2 (Dashboard).
     * Inputs: requestLimit (int max recent request rows).
     * Output: Escaped HTML String.
     */
    String renderDashboardTabFragment(String profileId, int requestLimit = 25) {
        // TelemetryCollector.snapshot compiles engine, hardware, sparkline history, and request rollups
        TelemetrySnapshot snap = telemetryCollector.forProfile(profileId).snapshot(requestLimit)
        List<ProviderConnection> connections = providerService.listConnections()
        // DashboardViews.dashboardTab builds the provenance-tagged dashboard HTML
        return DashboardViews.dashboardTab(snap, connections)
    }

    /**
     * Renders the #main-view fragment for Tab 3 (Models & Providers).
     * Inputs: editConnId (String nullable), presetKey (String default 'google').
     * Output: Escaped HTML String.
     */
    String renderModelsTabFragment(String editConnId = null, String presetKey = 'google') {
        Map<String, Object> lmsState = lmStudioService.currentState()
        List<ProviderConnection> connections = providerService.listConnections()
        ProviderConnection editing = editConnId ? providerService.findConnection(editConnId) : null
        // ModelSettingsViews.modelsTab builds the LM Studio launcher + API Providers UI
        return ModelSettingsViews.modelsTab(lmsState, connections, editing, presetKey ?: 'google')
    }

    /**
     * Dispatches #main-view rendering by normalized tab slug ('chat', 'dashboard', or 'models').
     * Inputs: tab (String).
     * Output: Escaped HTML String.
     */
    String renderMainViewForTab(Context ctx, String tab) {
        String clean = normalizeTab(tab)
        if (clean == 'dashboard') {
            return renderDashboardTabFragment(ProfileSession.active(ctx).id, 25)
        }
        if (clean == 'models') {
            return renderModelsTabFragment(null, 'google')
        }
        return renderChatTabFragment(ProfileSession.active(ctx), null)
    }

    /**
     * Broadcasts refreshed #top-profile and #top-status fragments over SSE.
     * Inputs: activeTab (String current tab slug).
     * Output: void.
     */
    void broadcastTopBar(Context ctx, String activeTab = 'chat') {
        List<Profile> profiles = profileService.listProfiles()
        Profile active = ProfileSession.active(ctx)
        TelemetrySnapshot snap = telemetryCollector.forProfile(active.id).snapshot(10)
        // LayoutViews.profileSwitcher and topStatusPill render the top bar widgets
        eventHub.sendToSession(ctx, 'top-profile', LayoutViews.profileSwitcher(profiles, active, normalizeTab(activeTab)))
        eventHub.sendToSession(ctx, 'top-status', LayoutViews.topStatusPill(snap))
    }

    /**
     * Broadcasts refreshed #sidebar-chats over SSE.
     * Inputs: activeChatId (String nullable).
     * Output: void.
     */
    void broadcastSidebar(Profile active, String activeChatId = null) {
        eventHub.broadcast(active.id, 'sidebar-chats', renderSidebarForActiveProfile(active, activeChatId))
    }

    /**
     * Broadcasts refreshed Dashboard live sections (#dash-engines, #dash-metrics, #dash-requests) and #top-status over SSE.
     * Inputs: none.
     * Output: void.
     */
    void broadcastDashboard() {
        List<ProviderConnection> connections = providerService.listConnections()
        for (String id : eventHub.connectedProfiles()) {
            TelemetrySnapshot snap = telemetryCollector.forProfile(id).snapshot(25)
            eventHub.broadcast(id, 'top-status', LayoutViews.topStatusPill(snap))
            eventHub.broadcast(id, 'dash-engines', DashboardViews.enginesRow(snap, connections))
            eventHub.broadcast(id, 'dash-metrics', DashboardViews.metricsRow(snap))
            eventHub.broadcast(id, 'dash-requests', DashboardViews.requestsSection(snap))
        }
    }

    /**
     * Broadcasts top status pill, sidebar chat list, and all three dashboard zones on chat turn lifecycle changes.
     * Inputs: activeChatId (String nullable).
     * Output: void.
     */
    void broadcastChromeAndDashboard(Profile active, String activeChatId = null) {
        broadcastSidebar(active, activeChatId)
        broadcastDashboard()
    }

    /**
     * Broadcasts a dismissible notification banner into #notice over SSE.
     * Inputs: ok (boolean), message (String), toneOverride (String nullable).
     * Output: void.
     */
    void broadcastNotice(Context ctx, boolean ok, String message, String toneOverride = null) {
        eventHub.sendToSession(ctx, 'notice', LayoutViews.notice(ok, message, toneOverride))
    }

    /**
     * Wraps mainHtml inside LayoutViews.shell unless HX-Request: true requests a partial #main-view swap.
     * Inputs: ctx (Javalin Context), tabName (String), mainHtml (String).
     * Output: void.
     */
    private void respondTabOrShell(Context ctx, String tabName, String mainHtml) {
        if (SecurityGuards.isHtmxRequest(ctx)) {
            SecurityGuards.sendHtml(ctx, mainHtml)
            return
        }
        List<Profile> profiles = profileService.listProfiles()
        Profile active = ProfileSession.active(ctx)
        TelemetrySnapshot snap = telemetryCollector.forProfile(active.id).snapshot(10)
        // LayoutViews.shell wraps mainHtml in the complete HTML5 document
        String page = LayoutViews.shell(tabName, profiles, active, snap, mainHtml)
        SecurityGuards.sendHtml(ctx, page)
    }

    /**
     * Normalizes an arbitrary tab parameter into 'chat', 'dashboard', or 'models'.
     * Inputs: rawTab (String nullable).
     * Output: Canonical tab String.
     */
    private static String normalizeTab(String rawTab) {
        String t = (rawTab ?: '').trim().toLowerCase(Locale.ROOT)
        return (t in ['chat', 'dashboard', 'models']) ? t : 'chat'
    }
}
