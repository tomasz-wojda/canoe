/*
 * File: src/main/groovy/canoe/service/ProjectService.groovy
 * Purpose: Orchestrates Project management, Project Settings updates, composable Meta-Prompt
 *          stack operations (add, edit with 409 revision guard, toggle, reorder, delete),
 *          and live Effective System Prompt previews.
 */
package canoe.service

import canoe.db.AuditRepository
import canoe.db.MetaPromptRepository
import canoe.db.ProjectRepository
import canoe.domain.MetaPrompt
import canoe.domain.Profile
import canoe.domain.Project
import canoe.domain.ValidationException

class ProjectService {
    private final ProjectRepository projectRepo
    private final MetaPromptRepository metaPromptRepo
    private final AuditRepository auditRepo

    /**
     * Initializes ProjectService over ProjectRepository, MetaPromptRepository, and AuditRepository.
     * Inputs: projectRepo (ProjectRepository), metaPromptRepo (MetaPromptRepository), auditRepo (AuditRepository).
     * Output: ProjectService.
     */
    ProjectService(
        ProjectRepository projectRepo,
        MetaPromptRepository metaPromptRepo,
        AuditRepository auditRepo
    ) {
        this.projectRepo = projectRepo
        this.metaPromptRepo = metaPromptRepo
        this.auditRepo = auditRepo
    }

    /**
     * Lists Projects belonging to a Profile.
     * Inputs: profileId (String), includeArchived (boolean).
     * Output: List<Project>.
     */
    List<Project> listProjects(String profileId, boolean includeArchived = false) {
        return projectRepo.listByProfile(profileId, includeArchived)
    }

    /**
     * Finds a single Project by primary key.
     * Inputs: projectId (String).
     * Output: Project or null.
     */
    Project findProject(String projectId) {
        return projectRepo.findById(projectId)
    }

    /**
     * Creates a new Project within a Profile.
     * Inputs: profileId (String), name (String), description (String).
     * Output: Created Project.
     */
    Project createProject(String profileId, String name, String description = '') {
        Project proj = projectRepo.create(profileId, name, description)
        // AuditRepository.append writes redacted audit trail
        auditRepo?.append('project.create', proj.id, true, "Created project '${proj.name}'")
        return proj
    }

    /**
     * Updates Project settings including model override and optional sampling parameters.
     * Inputs: projectId (String), name (String), description (String), modelRef (String),
     *         temperatureRaw (String), topPRaw (String), maxTokensRaw (String), expectedRevision (int).
     * Output: Updated Project.
     */
    Project updateProject(
        String projectId,
        String name,
        String description,
        String modelRef,
        String temperatureRaw,
        String topPRaw,
        String maxTokensRaw,
        int expectedRevision
    ) {
        // ProfileService.parseModelRef splits '<connectionId>::<modelId>' into a Map
        Map ref = ProfileService.parseModelRef(modelRef)
        Double temp = parseOptionalDouble(temperatureRaw, 'Temperature')
        Double topP = parseOptionalDouble(topPRaw, 'Top-P')
        Integer maxTok = parseOptionalInt(maxTokensRaw, 'Max output tokens')

        Project updated = projectRepo.update(
            projectId,
            name,
            description,
            ref.connectionId,
            ref.modelId,
            temp,
            topP,
            maxTok,
            expectedRevision
        )
        auditRepo?.append('project.update', updated.id, true, "Updated project '${updated.name}' (rev ${updated.revision})")
        return updated
    }

    /**
     * Archives or unarchives a Project.
     * Inputs: projectId (String), archived (boolean).
     * Output: Updated Project.
     */
    Project setArchived(String projectId, boolean archived) {
        Project updated = projectRepo.setArchived(projectId, archived)
        auditRepo?.append('project.archive', projectId, true, "Archived=${archived}")
        return updated
    }

    /**
     * Deletes a Project, either detaching its chats into Quick Chats or deleting them.
     * Inputs: projectId (String), deleteChats (boolean).
     * Output: void.
     */
    void deleteProject(String projectId, boolean deleteChats = false) {
        projectRepo.delete(projectId, deleteChats)
        auditRepo?.append('project.delete', projectId, true, "Deleted project (deleteChats=${deleteChats})")
    }

    /**
     * Lists ordered Meta-Prompts configured in a Project's Settings.
     * Inputs: projectId (String).
     * Output: List<MetaPrompt>.
     */
    List<MetaPrompt> listMetaPrompts(String projectId) {
        return metaPromptRepo.listByProject(projectId)
    }

    /**
     * Appends a new Meta-Prompt block to a Project's ordered stack.
     * Inputs: projectId (String), title (String), category (String), content (String).
     * Output: Created MetaPrompt.
     */
    MetaPrompt addMetaPrompt(String projectId, String title, String category, String content) {
        MetaPrompt mp = metaPromptRepo.create(projectId, title, category, content)
        auditRepo?.append('metaprompt.create', mp.id, true, "Added meta-prompt '${mp.title}' to ${projectId}")
        return mp
    }

    /**
     * Updates a Meta-Prompt block with optimistic revision checking (409 on stale revision).
     * Inputs: mpId (String), title (String), category (String), content (String), expectedRevision (int).
     * Output: Updated MetaPrompt.
     */
    MetaPrompt updateMetaPrompt(String mpId, String title, String category, String content, int expectedRevision) {
        MetaPrompt updated = metaPromptRepo.update(mpId, title, category, content, expectedRevision)
        auditRepo?.append('metaprompt.update', mpId, true, "Updated meta-prompt '${updated.title}' (rev ${updated.revision})")
        return updated
    }

    /**
     * Enables or disables a Meta-Prompt block without deleting it.
     * Inputs: mpId (String), enabled (boolean).
     * Output: Updated MetaPrompt.
     */
    MetaPrompt toggleMetaPrompt(String mpId, boolean enabled) {
        return metaPromptRepo.setEnabled(mpId, enabled)
    }

    /**
     * Moves a Meta-Prompt block 'up' or 'down' in the Project's ordered prompt stack.
     * Inputs: projectId (String), mpId (String), direction (String 'up' or 'down').
     * Output: Reordered List<MetaPrompt>.
     */
    List<MetaPrompt> moveMetaPrompt(String projectId, String mpId, String direction) {
        return metaPromptRepo.move(projectId, mpId, direction)
    }

    /**
     * Removes a Meta-Prompt block and compacts remaining positions.
     * Inputs: mpId (String).
     * Output: void.
     */
    void deleteMetaPrompt(String mpId) {
        metaPromptRepo.delete(mpId)
        auditRepo?.append('metaprompt.delete', mpId, true, 'Deleted meta-prompt')
    }

    /**
     * Generates the live Effective System Prompt preview for a Project inside its owning Profile.
     * Inputs: profile (Profile), project (Project).
     * Output: Map from PromptAssembler.assemble.
     */
    Map<String, Object> previewProjectPrompt(Profile profile, Project project) {
        List<MetaPrompt> stack = project != null ? listMetaPrompts(project.id) : []
        // PromptAssembler.assemble merges Profile global rules + enabled Project meta-prompts in position order
        return PromptAssembler.assemble(profile, project, stack, null)
    }

    /**
     * Parses an optional decimal form input string into Double or null.
     * Inputs: raw (String), label (String field label for error diagnostics).
     * Output: Double or null.
     */
    private static Double parseOptionalDouble(String raw, String label) {
        String clean = (raw ?: '').trim()
        if (!clean) {
            return null
        }
        try {
            return Double.parseDouble(clean)
        } catch (NumberFormatException ignored) {
            throw new ValidationException("${label} must be a valid decimal number.")
        }
    }

    /**
     * Parses an optional integer form input string into Integer or null.
     * Inputs: raw (String), label (String field label).
     * Output: Integer or null.
     */
    private static Integer parseOptionalInt(String raw, String label) {
        String clean = (raw ?: '').trim()
        if (!clean) {
            return null
        }
        if (!clean.isInteger()) {
            throw new ValidationException("${label} must be a whole integer.")
        }
        return Integer.parseInt(clean)
    }
}
