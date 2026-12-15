/*
 * File: src/main/groovy/canoe/events/EventHub.groovy
 * Purpose: Manages connected Javalin Server-Sent Events (SSE) clients, sends 15-second
 *          keep-alive heartbeat comments, and broadcasts single-line HTML swap fragments
 *          while preserving '&#10;' code-block newline entities.
 */
package canoe.events

import io.javalin.http.sse.SseClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class EventHub {
    private final CopyOnWriteArrayList<SseClient> clients = new CopyOnWriteArrayList<>()
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor { Runnable r ->
        Thread thread = new Thread(r, 'canoe-sse-heartbeat')
        thread.daemon = true
        return thread
    }

    /**
     * Initializes EventHub and starts the 15-second SSE ': hb' keep-alive scheduler.
     * Inputs: none.
     * Output: EventHub.
     */
    EventHub() {
        heartbeat.scheduleAtFixedRate({ sendComment('hb') }, 15L, 15L, TimeUnit.SECONDS)
    }

    /**
     * Registers an active Javalin SseClient and removes it automatically upon connection close.
     * Inputs: client (SseClient).
     * Output: void.
     */
    void register(SseClient client) {
        clients.add(client)
        // SseClient.onClose registers a callback invoked when the browser closes EventSource
        client.onClose { clients.remove(client) }
    }

    /**
     * Returns the count of currently connected SSE browser tabs.
     * Inputs: none.
     * Output: int client count.
     */
    int size() {
        return clients.size()
    }

    /**
     * Broadcasts an HTML fragment to all connected SSE clients under eventName.
     * Outer newlines are collapsed to spaces for single-line SSE data framing while
     * '&#10;' numeric character references inside <pre><code> remain intact.
     * Inputs: eventName (String SSE event name matching sse-swap), html (String HTML fragment).
     * Output: void.
     */
    void broadcast(String eventName, String html) {
        if (!eventName) {
            return
        }
        String singleLine = (html ?: '').replaceAll(/\r?\n/, ' ')
        for (SseClient client : clients) {
            try {
                // SseClient.sendEvent writes 'event: <eventName>\ndata: <singleLine>\n\n'
                client.sendEvent(eventName, singleLine)
            } catch (Exception ignored) {
                clients.remove(client)
            }
        }
    }

    /**
     * Sends an SSE comment frame (': <text>') to keep idle loopback sockets alive.
     * Inputs: commentText (String).
     * Output: void.
     */
    private void sendComment(String commentText) {
        for (SseClient client : clients) {
            try {
                client.sendComment(commentText)
            } catch (Exception ignored) {
                clients.remove(client)
            }
        }
    }

    /**
     * Shuts down the heartbeat scheduler and clears registered SSE clients.
     * Inputs: none.
     * Output: void.
     */
    void shutdown() {
        heartbeat.shutdownNow()
        clients.clear()
    }
}
