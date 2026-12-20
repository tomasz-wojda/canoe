/*
 * File: src/main/groovy/canoe/server/ProfileSession.groovy
 * Purpose: Share a browser's profile selection with its open SSE streams.
 */
package canoe.server

import canoe.domain.Profile
import canoe.service.ProfileService
import io.javalin.http.Context

class ProfileSession {
    volatile String profileId

    // Resolve once per request. A concurrent switch must never relabel an old response.
    static void bind(Context ctx, ProfileService profiles) {
        // Monitoring clients typically discard cookies. Avoid retaining one session per probe.
        boolean probe = ctx.path() == '/healthz'
        def session = ctx.req().getSession(!probe)
        if (session == null) {
            ctx.attribute('canoe.profile', profiles.activeProfile())
            return
        }
        ProfileSession scope
        synchronized (session) {
            scope = session.getAttribute('canoe.scope') as ProfileSession
            if (scope == null) {
                scope = new ProfileSession()
                session.setAttribute('canoe.scope', scope)
            }
        }
        ctx.attribute('canoe.scope', scope)
        synchronized (scope) {
            Profile profile = scope.profileId ? profiles.findById(scope.profileId) : null
            select(ctx, profile ?: profiles.activeProfile())
        }
    }

    static ProfileSession scope(Context ctx) {
        return ctx.attribute('canoe.scope') as ProfileSession
    }

    static Profile active(Context ctx) {
        return ctx.attribute('canoe.profile') as Profile
    }

    static void select(Context ctx, Profile profile) {
        ProfileSession current = scope(ctx)
        synchronized (current) {
            current.profileId = profile.id
            ctx.attribute('canoe.profile', profile)
        }
    }
}
