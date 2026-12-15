/*
 * File: src/main/groovy/canoe/service/ProfileService.groovy
 * Purpose: Orchestrates Profile creation, active-profile switching, revision-checked
 *          updates, model-reference parsing, and audit logging.
 */
package canoe.service

import canoe.db.AuditRepository
import canoe.db.ProfileRepository
import canoe.domain.Profile

class ProfileService {
    private final ProfileRepository profileRepo
    private final AuditRepository auditRepo

    /**
     * Constructs ProfileService over ProfileRepository and AuditRepository.
     * Inputs: profileRepo (ProfileRepository), auditRepo (AuditRepository).
     * Output: ProfileService.
     */
    ProfileService(ProfileRepository profileRepo, AuditRepository auditRepo) {
        this.profileRepo = profileRepo
        this.auditRepo = auditRepo
    }

    /**
     * Lists all Profiles in creation/name order.
     * Inputs: none.
     * Output: List<Profile>.
     */
    List<Profile> listProfiles() {
        return profileRepo.listAll()
    }

    /**
     * Returns the currently active Profile.
     * Inputs: none.
     * Output: Active Profile.
     */
    Profile activeProfile() {
        return profileRepo.findActive()
    }

    /**
     * Finds a Profile by primary key.
     * Inputs: id (String).
     * Output: Profile or null.
     */
    Profile findById(String id) {
        return profileRepo.findById(id)
    }

    /**
     * Creates and activates a new Profile, recording an audit entry.
     * Inputs: name (String), description (String), globalRules (String), defaultModelRef (String), defaultThinking (String).
     * Output: Created Profile.
     */
    Profile createProfile(
        String name,
        String description,
        String globalRules,
        String defaultModelRef,
        String defaultThinking
    ) {
        Map ref = parseModelRef(defaultModelRef)
        // ProfileRepository.create persists and activates the new profile atomically
        Profile created = profileRepo.create(
            name,
            description,
            globalRules,
            ref.connectionId,
            ref.modelId,
            defaultThinking,
            true
        )
        // AuditRepository.append logs redacted operational event
        auditRepo?.append('profile.create', created.id, true, "Created profile '${created.name}'")
        return created
    }

    /**
     * Switches the active Profile and records an audit event.
     * Inputs: id (String profile ID).
     * Output: Activated Profile.
     */
    Profile switchProfile(String id) {
        Profile active = profileRepo.setActive(id)
        auditRepo?.append('profile.activate', active.id, true, "Switched to profile '${active.name}'")
        return active
    }

    /**
     * Updates an existing Profile with optimistic revision concurrency checking.
     * Inputs: id (String), name (String), description (String), globalRules (String),
     *         defaultModelRef (String), defaultThinking (String), expectedRevision (int).
     * Output: Updated Profile.
     */
    Profile updateProfile(
        String id,
        String name,
        String description,
        String globalRules,
        String defaultModelRef,
        String defaultThinking,
        int expectedRevision
    ) {
        Map ref = parseModelRef(defaultModelRef)
        Profile updated = profileRepo.update(
            id,
            name,
            description,
            globalRules,
            ref.connectionId,
            ref.modelId,
            defaultThinking,
            expectedRevision
        )
        auditRepo?.append('profile.update', updated.id, true, "Updated profile '${updated.name}' (rev ${updated.revision})")
        return updated
    }

    /**
     * Deletes a Profile (unless it is the last remaining Profile) and returns the new active Profile.
     * Inputs: id (String profile ID).
     * Output: Active fallback Profile.
     */
    Profile deleteProfile(String id) {
        Profile nextActive = profileRepo.delete(id)
        auditRepo?.append('profile.delete', id, true, "Deleted profile; active is now '${nextActive?.name}'")
        return nextActive
    }

    /**
     * Splits a '<connectionId>::<modelId>' composite select value into its two components.
     * Inputs: modelRef (String nullable).
     * Output: Map<String, String> with connectionId and modelId (null when unset).
     */
    static Map<String, String> parseModelRef(String modelRef) {
        String clean = (modelRef ?: '').trim()
        int sep = clean.indexOf('::')
        if (sep <= 0 || sep >= clean.length() - 2) {
            return [connectionId: null, modelId: null]
        }
        return [
            connectionId: clean.substring(0, sep).trim(),
            modelId: clean.substring(sep + 2).trim()
        ]
    }
}
