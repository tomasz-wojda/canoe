/*
 * File: src/main/groovy/canoe/server/SecurityGuards.groovy
 * Purpose: Enforces Canoe's local-only HTTP security perimeter: strict Content-Security-Policy
 *          and browser hardening headers, DNS-rebinding Host validation (HTTP 421), loopback
 *          and CSRF Origin / X-Canoe validation (HTTP 403), and htmx response helpers.
 */
package canoe.server

import canoe.domain.ValidationException
import canoe.views.LayoutViews
import groovy.json.JsonOutput
import io.javalin.http.Context

class SecurityGuards {
    private static final Set<String> LOOPBACK_ADDRESSES = [
        '127.0.0.1',
        '0:0:0:0:0:0:0:1',
        '::1'
    ].asImmutable() as Set<String>

    private static final Set<String> MUTATING_METHODS = [
        'POST',
        'PUT',
        'PATCH',
        'DELETE'
    ].asImmutable() as Set<String>

    /**
     * Returns the mandatory HTTP security headers applied to all static and dynamic responses.
     * Inputs: none.
     * Output: Immutable Map<String, String> containing Content-Security-Policy, X-Content-Type-Options, and Referrer-Policy.
     */
    static Map<String, String> securityHeaders() {
        return [
            'Content-Security-Policy': LayoutViews.CSP,
            'X-Content-Type-Options': 'nosniff',
            'Referrer-Policy': 'no-referrer'
        ]
    }

    /**
     * Checks whether the underlying TCP socket remote address is an IPv4 or IPv6 loopback interface.
     * Inputs: ctx (Javalin Context).
     * Output: boolean true if remoteAddr is 127.0.0.1 or ::1.
     */
    static boolean isLoopback(Context ctx) {
        // ctx.req().getRemoteAddr() inspects the Jetty servlet socket peer IP address
        String remote = ctx?.req()?.remoteAddr
        return remote != null && LOOPBACK_ADDRESSES.contains(remote)
    }

    /**
     * Verifies the HTTP Host header against the bound loopback port to defeat DNS-rebinding attacks.
     * Inputs: ctx (Javalin Context), port (int bound listening port).
     * Output: boolean true only when Host equals '127.0.0.1:<port>' or 'localhost:<port>'.
     */
    static boolean isHostAllowed(Context ctx, int port) {
        // ctx.header('Host') reads the incoming HTTP/1.1 Host request header
        String hostHeader = ctx?.header('Host')?.trim()
        if (!hostHeader) {
            return false
        }
        return hostHeader == "127.0.0.1:${port}" || hostHeader == "localhost:${port}"
    }

    /**
     * Verifies that a state-changing request originates from loopback and carries either a matching
     * local Origin header or the explicit 'X-Canoe: 1' header (sent by htmx and local CLI commands).
     * Inputs: ctx (Javalin Context), port (int bound listening port).
     * Output: boolean true when CSRF and loopback preconditions pass.
     */
    static boolean isSameOriginAllowed(Context ctx, int port) {
        if (!isLoopback(ctx)) {
            return false
        }
        // When browsers send an Origin header on cross-origin POSTs, it must match local loopback HTTP
        String origin = ctx.header('Origin')?.trim()
        if (origin) {
            return origin == "http://127.0.0.1:${port}" || origin == "http://localhost:${port}"
        }
        // Requests without an Origin header (same-origin XHR/htmx or CLI) must present X-Canoe: 1
        return ctx.header('X-Canoe') == '1'
    }

    /**
     * Determines whether the incoming HTTP verb mutates server state and requires CSRF verification.
     * Inputs: ctx (Javalin Context).
     * Output: boolean true for POST, PUT, PATCH, and DELETE.
     */
    static boolean isMutatingMethod(Context ctx) {
        // ctx.method().name() returns the uppercase HTTP verb name
        String verb = ctx?.method()?.name()
        return verb != null && MUTATING_METHODS.contains(verb)
    }

    /**
     * Determines whether the incoming request was initiated by htmx for partial DOM swapping.
     * Inputs: ctx (Javalin Context).
     * Output: boolean true when 'HX-Request: true' is present.
     */
    static boolean isHtmxRequest(Context ctx) {
        return ctx?.header('HX-Request') == 'true'
    }

    /**
     * Writes an HTML UTF-8 response body onto the Javalin Context.
     * Inputs: ctx (Javalin Context), html (String HTML document or fragment).
     * Output: void.
     */
    static void sendHtml(Context ctx, String html) {
        // ctx.contentType(...) and ctx.result(...) configure MIME header and UTF-8 response payload
        ctx.contentType('text/html; charset=utf-8').result(html ?: '')
    }

    /**
     * Serializes a Groovy Map or List as UTF-8 JSON onto the Javalin Context.
     * Inputs: ctx (Javalin Context), payload (Object serializable to JSON).
     * Output: void.
     */
    static void sendJson(Context ctx, Object payload) {
        // JsonOutput.toJson serializes standard Groovy collections/maps without external JSON libraries
        ctx.contentType('application/json; charset=utf-8').result(JsonOutput.toJson(payload))
    }

    /**
     * Parses an optimistic concurrency 'ifRevision' parameter into a positive integer.
     * Inputs: rawRevision (String nullable form parameter).
     * Output: int parsed revision; throws ValidationException when absent or non-numeric.
     */
    static int parseRevision(String rawRevision) {
        String clean = (rawRevision ?: '').trim()
        if (!clean.isInteger()) {
            throw new ValidationException('Missing or invalid revision token (ifRevision). Reload and retry.')
        }
        return Integer.parseInt(clean)
    }
}
