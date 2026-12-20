/*
 * File: src/main/groovy/canoe/providers/LlmHttpClient.groovy
 * Purpose: Wraps native JDK HttpClient with Redirect.NEVER and virtual-thread execution
 *          for outbound LLM discovery and SSE streaming while discarding raw upstream error
 *          response bodies so echoed API keys never leak into UI banners or logs.
 */
package canoe.providers

import groovy.json.JsonSlurper
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.Executors

class LlmHttpClient {

    /**
     * Exception carrying a classified errorCode, HTTP status, and credential-safe user message.
     */
    static class ProviderHttpException extends RuntimeException {
        final int httpStatus
        final String errorCode

        /**
         * Creates a sanitized ProviderHttpException.
         * Inputs: httpStatus (int HTTP status or 0 on transport error), errorCode (String), message (String).
         * Output: ProviderHttpException.
         */
        ProviderHttpException(int httpStatus, String errorCode, String message) {
            super(message)
            this.httpStatus = httpStatus
            this.errorCode = errorCode
        }
    }

    private final HttpClient client

    /**
     * Initializes a shared JDK HttpClient that refuses all HTTP redirects (preventing Bearer token exfiltration).
     * Inputs: connectTimeoutSeconds (int TCP handshake timeout, default 10).
     * Output: LlmHttpClient instance.
     */
    LlmHttpClient(int connectTimeoutSeconds = 10) {
        // Executors.newVirtualThreadPerTaskExecutor creates lightweight JDK 21+ virtual threads per HTTP I/O operation
        this.client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(connectTimeoutSeconds))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build()
    }

    /**
     * Executes an authenticated JSON GET request (such as /v1/models) and parses the response body.
     * Inputs: uri (URI target), headers (Map<String, String> auth/protocol headers), timeout (Duration read deadline).
     * Output: Parsed JSON Object (Map or List); throws ProviderHttpException on non-2xx or network error.
     */
    Object sendJsonGet(URI uri, Map<String, String> headers, Duration timeout = Duration.ofSeconds(20)) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .GET()
        applyHeaders(builder, headers)

        HttpResponse<InputStream> response
        try {
            // HttpClient.send transmits the request and yields an InputStream response body
            response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (Exception transportErr) {
            throw new ProviderHttpException(0, 'unreachable', 'Could not reach the model endpoint. Verify the base URL and whether the server is running.')
        }

        int status = response.statusCode()
        if (status < 200 || status >= 300) {
            // Immediately close error body without reading/echoing it so echoed Authorization headers never leak
            closeQuietly(response.body())
            Map classified = classifyHttpError(status)
            throw new ProviderHttpException(status, classified.code.toString(), classified.message.toString())
        }

        StreamControl guard = new StreamControl()
        guard.attach(response.body())
        guard.deadline(timeout.toMillis())
        try {
            int limit = 8 * 1024 * 1024
            byte[] bytes = response.body().readNBytes(limit + 1)
            if (bytes.length > limit) throw new IOException('Discovery response too large.')
            String text = new String(bytes, StandardCharsets.UTF_8)
            // JsonSlurper.parseText parses UTF-8 JSON into Groovy Maps/Lists
            return new JsonSlurper().parseText(text)
        } catch (Exception parseErr) {
            throw new ProviderHttpException(status, 'protocol_error', 'Model discovery failed. Expected valid JSON up to 8 MiB.')
        } finally {
            guard.seal()
        }
    }

    /**
     * Opens an authenticated streaming POST request returning the live InputStream for SseLineReader consumption.
     * Inputs: uri (URI target), headers (Map<String, String>), jsonBody (String UTF-8 JSON), timeout (Duration).
     * Output: HttpResponse<InputStream> with 2xx status; throws ProviderHttpException on non-2xx or transport error.
     */
    HttpResponse<InputStream> openSsePost(
        URI uri,
        Map<String, String> headers,
        String jsonBody,
        StreamControl control,
        Duration timeout = Duration.ofMinutes(10)
    ) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header('Accept', 'text/event-stream')
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody ?: '{}', StandardCharsets.UTF_8))
        applyHeaders(builder, headers)

        HttpResponse<InputStream> response
        try {
            control.deadline(timeout.toMillis())
            if (control.get() || control.timedOut()) throw new java.util.concurrent.CancellationException()
            def pending = client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
            control.watch(pending)
            response = pending.get()
            control.attach(response.body())
        } catch (Exception transportErr) {
            throw new ProviderHttpException(0, 'unreachable', 'Could not reach the model endpoint. Verify the base URL and whether the server is running.')
        }

        int status = response.statusCode()
        if (status < 200 || status >= 300) {
            closeQuietly(response.body())
            Map classified = classifyHttpError(status)
            throw new ProviderHttpException(status, classified.code.toString(), classified.message.toString())
        }
        return response
    }

    /**
     * Maps non-2xx HTTP status codes to credential-safe diagnostic codes and plain user messages.
     * Inputs: status (int HTTP status code).
     * Output: Map with 'code' and 'message'.
     */
    static Map<String, String> classifyHttpError(int status) {
        if (status == 401 || status == 403) {
            return [code: 'auth_error', message: 'The provider rejected the API credentials. Verify the API key.']
        }
        if (status == 404) {
            return [code: 'not_found', message: 'The provider endpoint or model ID was not found. Check Base URL and Model ID.']
        }
        if (status == 429) {
            return [code: 'rate_limited', message: 'The provider rate-limited the request or quota is exhausted.']
        }
        if (status >= 300 && status < 400) {
            return [code: 'redirect_refused', message: "The provider attempted an HTTP ${status} redirect, which Canoe blocks to protect credentials. Use the direct API URL."]
        }
        if (status == 400 || status == 422) {
            return [code: 'invalid_request', message: "The provider rejected the request parameters (HTTP ${status})."]
        }
        return [code: 'upstream_error', message: "The provider returned server error HTTP ${status}."]
    }

    /**
     * Attaches caller-supplied HTTP headers onto an HttpRequest.Builder.
     * Inputs: builder (HttpRequest.Builder), headers (Map<String, String>).
     * Output: void.
     */
    private static void applyHeaders(HttpRequest.Builder builder, Map<String, String> headers) {
        if (headers != null) {
            headers.each { String k, String v ->
                if (k && v != null) {
                    builder.header(k, v)
                }
            }
        }
    }

    /**
     * Closes an InputStream while ignoring secondary close exceptions.
     * Inputs: stream (InputStream nullable).
     * Output: void.
     */
    private static void closeQuietly(InputStream stream) {
        if (stream != null) {
            try {
                stream.close()
            } catch (Exception ignored) {
            }
        }
    }
}
