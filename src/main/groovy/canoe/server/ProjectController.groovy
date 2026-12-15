/*
 * File: src/main/groovy/canoe/server/ProjectController.groovy
 * Purpose: Exposes HTTP routes for Project creation, Project Settings updates, and ordered
 *          Project Meta-Prompts management (create, revision-guarded update, enable/mute
 *          toggle, up/down stack reordering, delete, and live Effective System Prompt preview).
 */
package canoe.server

import canoe.domain.MetaPrompt
import canoe.domain.Profile
import canoe.domain.Project
import canoe.domain.ValidationException
import canoe.service.ProfileService
import canoe.service.ProjectService
import canoe.views.ProjectSettingsViews
import io.javalin.Javalin
import io.javalin.http.Context

class ProjectController {
    private final ProfileService profileService
    private final ProjectService projectService
    private final PageController pageController

    /**
     * Constructs ProjectController over ProfileService, ProjectService, and PageController.
     * Inputs: profileService (ProfileService), projectService (ProjectService), pageController (PageController).
     * Output: ProjectController instance.
     */
    ProjectController(
        ProfileService profileService,
        ProjectService projectService,
        PageController pageController
    ) {
        this.profileService = profileService
        this.projectService = projectService
        this.pageController = pageController
    }

    /**
     * Registers all /projects/* and /projects/{projectId}/meta-prompts/* routes onto Javalin.
     * Inputs: app (Javalin server).
     * Output: void.
     */
    void register(Javalin app) {
        app.get('/projects/new-form') { Context ctx ->
            // ProjectSettingsViews.newProjectForm renders the inline Create Project form
            SecurityGuards.sendHtml(ctx, ProjectSettingsViews.newProjectForm())
        }
        app.post('/projects') { Context ctx -> handleCreateProject(ctx) }
        app.get('/projects/{projectId}/settings') { Context ctx -> handleGetProjectSettings(ctx) }
        app.post('/projects/{projectId}/update') { Context ctx -> handleUpdateProject(ctx) }
        app.post('/projects/{projectId}/archive') { Context ctx -> handleArchiveProject(ctx) }
        app.post('/projects/{projectId}/delete') { Context ctx -> handleDeleteProject(ctx) }

        app.post('/projects/{projectId}/meta-prompts') { Context ctx -> handleAddMetaPrompt(ctx) }
        app.post('/projects/{projectId}/meta-prompts/{mpId}/update') { Context ctx -> handleUpdateMetaPrompt(ctx) }
        app.post('/projects/{projectId}/meta-prompts/{mpId}/toggle') { Context ctx -> handleToggleMetaPrompt(ctx) }
        app.post('/projects/{projectId}/meta-prompts/{mpId}/move') { Context ctx -> handleMoveMetaPrompt(ctx) }
        app.post('/projects/{projectId}/meta-prompts/{mpId}/delete') { Context ctx -> handleDeleteMetaPrompt(ctx) }
    }

    /**
     * Creates a new Project in the active Profile and opens its Project Settings & Meta-Prompts workbench.
     * Inputs: ctx (Javalin Context with formParams 'name' and 'description').
     * Output: void.
     */
    void handleCreateProject(Context ctx) {
        // ProfileService.activeProfile resolves the active Profile
        Profile active = profileService.activeProfile()
        // ProjectService.createProject inserts a new project scoped to active.id
        Project created = projectService.createProject(
            active.id,
            ctx.formParam('name'),
            ctx.formParam('description') ?: ''
        )
        pageController.broadcastSidebar(null)
        pageController.broadcastNotice(true, "Created project '${created.name}'. Configure its Meta-Prompts below.")
        SecurityGuards.sendHtml(ctx, renderSettingsHtml(active, created))
    }

    /**
     * Renders Project Settings + ordered Meta-Prompts stack + Live Effective System Prompt Preview.
     * Inputs: ctx (Javalin Context with pathParam 'projectId').
     * Output: void.
     */
    void handleGetProjectSettings(Context ctx) {
        Profile active = profileService.activeProfile()
        Project project = requireOwnedProject(active, ctx.pathParam('projectId'))
        SecurityGuards.sendHtml(ctx, renderSettingsHtml(active, project))
    }

    /**
     * Updates Project settings (name, description, model override, sampling overrides) with optimistic revision checking.
     * Inputs: ctx (Javalin Context with pathParam 'projectId' and formParams including 'ifRevision').
     * Output: void.
     */
    void handleUpdateProject(Context ctx) {
        Profile active = profileService.activeProfile()
        Project existing = requireOwnedProject(active, ctx.pathParam('projectId'))
        // SecurityGuards.parseRevision parses numeric ifRevision token
        int expectedRev = SecurityGuards.parseRevision(ctx.formParam('ifRevision'))
        // ProjectService.updateProject validates sampling bounds and checks revision (throwing ConflictException on drift)
        Project updated = projectService.updateProject(
            existing.id,
            ctx.formParam('name'),
            ctx.formParam('description'),
            ctx.formParam('modelRef'),
            ctx.formParam('temperature'),
            ctx.formParam('topP'),
            ctx.formParam('maxOutputTokens'),
            expectedRev
        )
        pageController.broadcastSidebar(null)
        pageController.broadcastNotice(true, "Saved settings for project '${updated.name}' (revision ${updated.revision}).")
        SecurityGuards.sendHtml(ctx, renderSettingsHtml(active, updated))
    }

    /**
     * Archives or unarchives a Project and returns the updated sidebar chat/project list.
     * Inputs: ctx (Javalin Context with pathParam 'projectId' and formParam 'archived').
     * Output: void.
     */
    void handleArchiveProject(Context ctx) {
        Profile active = profileService.activeProfile()
        Project project = requireOwnedProject(active, ctx.pathParam('projectId'))
        boolean archived = (ctx.formParam('archived') == '1' || ctx.formParam('archived') == 'true')
        // ProjectService.setArchived toggles archived status
        projectService.setArchived(project.id, archived)
        String sidebarHtml = pageController.renderSidebarForActiveProfile(null)
        pageController.broadcastSidebar(null)
        pageController.broadcastNotice(true, archived ? "Archived project '${project.name}'." : "Restored project '${project.name}'.")
        SecurityGuards.sendHtml(ctx, sidebarHtml)
    }

    /**
     * Deletes a Project, detaching its conversations to Quick Chats (default) or deleting them when chatAction == 'delete'.
     * Inputs: ctx (Javalin Context with pathParam 'projectId' and formParam 'chatAction').
     * Output: void.
     */
    void handleDeleteProject(Context ctx) {
        Profile active = profileService.activeProfile()
        Project project = requireOwnedProject(active, ctx.pathParam('projectId'))
        boolean deleteChats = (ctx.formParam('chatAction') == 'delete')
        // ProjectService.deleteProject removes the project and detaches or deletes member chats
        projectService.deleteProject(project.id, deleteChats)
        pageController.broadcastSidebar(null)
        pageController.broadcastNotice(
            true,
            deleteChats
                ? "Deleted project '${project.name}' and its chats."
                : "Deleted project '${project.name}'. Member chats were preserved in Quick Chats."
        )
        SecurityGuards.sendHtml(ctx, pageController.renderChatTabFragment(null))
    }

    /**
     * Appends a new Meta-Prompt block to the Project's ordered stack and returns the refreshed stack + live preview.
     * Inputs: ctx (Javalin Context with pathParam 'projectId' and formParams 'title', 'category', 'content').
     * Output: void.
     */
    void handleAddMetaPrompt(Context ctx) {
        Profile active = profileService.activeProfile()
        Project project = requireOwnedProject(active, ctx.pathParam('projectId'))
        // ProjectService.addMetaPrompt assigns next sequential 1-based position
        MetaPrompt created = projectService.addMetaPrompt(
            project.id,
            ctx.formParam('title'),
            ctx.formParam('category'),
            ctx.formParam('content')
        )
        pageController.broadcastNotice(true, "Added meta-prompt '#${created.position} ${created.title}'.")
        SecurityGuards.sendHtml(ctx, renderMetaPromptsZoneHtml(active, project))
    }

    /**
     * Updates an existing Meta-Prompt block with optimistic revision concurrency checking (409 on stale revision).
     * Inputs: ctx (Javalin Context with pathParams 'projectId', 'mpId' and formParams 'title', 'category', 'content', 'ifRevision').
     * Output: void.
     */
    void handleUpdateMetaPrompt(Context ctx) {
        Profile active = profileService.activeProfile()
        Project project = requireOwnedProject(active, ctx.pathParam('projectId'))
        String mpId = requireOwnedMetaPromptId(project.id, ctx.pathParam('mpId'))
        int expectedRev = SecurityGuards.parseRevision(ctx.formParam('ifRevision'))
        // ProjectService.updateMetaPrompt updates block fields and increments revision
        MetaPrompt updated = projectService.updateMetaPrompt(
            mpId,
            ctx.formParam('title'),
            ctx.formParam('category'),
            ctx.formParam('content'),
            expectedRev
        )
        pageController.broadcastNotice(true, "Updated meta-prompt '${updated.title}' (revision ${updated.revision}).")
        SecurityGuards.sendHtml(ctx, renderMetaPromptsZoneHtml(active, project))
    }

    /**
     * Enables or mutes a Meta-Prompt block without changing its position and updates the live Effective Prompt Preview.
     * Inputs: ctx (Javalin Context with pathParams 'projectId', 'mpId' and formParam 'enabled').
     * Output: void.
     */
    void handleToggleMetaPrompt(Context ctx) {
        Profile active = profileService.activeProfile()
        Project project = requireOwnedProject(active, ctx.pathParam('projectId'))
        String mpId = requireOwnedMetaPromptId(project.id, ctx.pathParam('mpId'))
        boolean enabled = (ctx.formParam('enabled') == '1' || ctx.formParam('enabled') == 'true')
        // ProjectService.toggleMetaPrompt sets enabled flag
        projectService.toggleMetaPrompt(mpId, enabled)
        SecurityGuards.sendHtml(ctx, renderMetaPromptsZoneHtml(active, project))
    }

    /**
     * Moves a Meta-Prompt block 'up' or 'down' in the Project's ordered stack and updates the live Effective Prompt Preview.
     * Inputs: ctx (Javalin Context with pathParams 'projectId', 'mpId' and formParam 'direction').
     * Output: void.
     */
    void handleMoveMetaPrompt(Context ctx) {
        Profile active = profileService.activeProfile()
        Project project = requireOwnedProject(active, ctx.pathParam('projectId'))
        String mpId = requireOwnedMetaPromptId(project.id, ctx.pathParam('mpId'))
        String direction = (ctx.formParam('direction') ?: '').trim().toLowerCase(Locale.ROOT)
        // ProjectService.moveMetaPrompt swaps adjacent positions atomically
        projectService.moveMetaPrompt(project.id, mpId, direction)
        SecurityGuards.sendHtml(ctx, renderMetaPromptsZoneHtml(active, project))
    }

    /**
     * Deletes a Meta-Prompt block, compacts remaining positions, and updates the live Effective Prompt Preview.
     * Inputs: ctx (Javalin Context with pathParams 'projectId', 'mpId').
     * Output: void.
     */
    void handleDeleteMetaPrompt(Context ctx) {
        Profile active = profileService.activeProfile()
        Project project = requireOwnedProject(active, ctx.pathParam('projectId'))
        String mpId = requireOwnedMetaPromptId(project.id, ctx.pathParam('mpId'))
        // ProjectService.deleteMetaPrompt deletes the block and renumbers remaining positions 1..N
        projectService.deleteMetaPrompt(mpId)
        pageController.broadcastNotice(true, 'Removed meta-prompt block.')
        SecurityGuards.sendHtml(ctx, renderMetaPromptsZoneHtml(active, project))
    }

    /**
     * Renders the complete Project Settings & Meta-Prompts panel for #chat-stage.
     */
    private String renderSettingsHtml(Profile profile, Project project) {
        List<MetaPrompt> stack = projectService.listMetaPrompts(project.id)
        Map<String, Object> preview = projectService.previewProjectPrompt(profile, project)
        // ProjectSettingsViews.projectSettingsPanel renders general settings + meta-prompt stack + preview
        return ProjectSettingsViews.projectSettingsPanel(project, stack, preview, pageController.selectableModels())
    }

    /**
     * Renders only the #project-metaprompts-zone (stack + Add form + Live Effective System Prompt Preview).
     */
    private String renderMetaPromptsZoneHtml(Profile profile, Project project) {
        List<MetaPrompt> stack = projectService.listMetaPrompts(project.id)
        Map<String, Object> preview = projectService.previewProjectPrompt(profile, project)
        // ProjectSettingsViews.metaPromptsZone renders the updated stack and live preview
        return ProjectSettingsViews.metaPromptsZone(project, stack, preview)
    }

    /**
     * Verifies projectId exists and belongs to the active Profile.
     */
    private Project requireOwnedProject(Profile active, String projectId) {
        Project proj = projectService.findProject(projectId)
        if (proj == null || proj.profileId != active?.id) {
            throw new ValidationException('Project not found in active profile.')
        }
        return proj
    }

    /**
     * Verifies mpId belongs to projectId to prevent cross-project ID tampering.
     */
    private String requireOwnedMetaPromptId(String projectId, String mpId) {
        boolean owned = projectService.listMetaPrompts(projectId).any { MetaPrompt mp -> mp.id == mpId }
        if (!owned) {
            throw new ValidationException('Meta-prompt block not found in this project.')
        }
        return mpId
    }
}
