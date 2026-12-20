/*
 * File: src/main/groovy/canoe/events/StreamCoalescer.groovy
 * Purpose: Throttles high-frequency LLM token deltas per streaming assistant message to at
 *          most 20 frames/second (50 ms body interval, 400 ms metadata interval) with an
 *          immediate synchronous flush upon completion, cancellation, or error.
 */
package canoe.events

class StreamCoalescer {
    static final long BODY_INTERVAL_MS = 50L
    static final long META_INTERVAL_MS = 400L

    private final EventHub hub
    private final String profileId
    private final String bodyEventName
    private final String metaEventName
    private long lastBodySentAt = 0L
    private long lastMetaSentAt = 0L
    private String pendingBodyHtml = null
    private String pendingMetaHtml = null

    /**
     * Constructs a StreamCoalescer scoped to one streaming assistant message ID.
     * Inputs: hub (EventHub), messageId (String assistant message ID).
     * Output: StreamCoalescer.
     */
    StreamCoalescer(EventHub hub, String profileId, String messageId) {
        this.profileId = profileId
        this.hub = hub
        this.bodyEventName = "msg-${messageId}-body"
        this.metaEventName = "msg-${messageId}-meta"
    }

    /**
     * Queues or immediately broadcasts an updated message body HTML fragment respecting the 50 ms cadence.
     * Inputs: bodyHtmlSupplier (Closure<String> lazily rendering Markdown only when frame is emitted).
     * Output: void.
     */
    synchronized void offerBody(Closure<String> bodyHtmlSupplier) {
        long now = System.currentTimeMillis()
        if ((now - lastBodySentAt) >= BODY_INTERVAL_MS) {
            String rendered = bodyHtmlSupplier.call()
            // EventHub.broadcast pushes single-line SSE frame to tabs on this profile
            hub.broadcast(profileId, bodyEventName, rendered)
            lastBodySentAt = now
            pendingBodyHtml = null
        } else {
            pendingBodyHtml = bodyHtmlSupplier.call()
        }
    }

    /**
     * Queues or immediately broadcasts an updated message footer metadata fragment respecting the 400 ms cadence.
     * Inputs: metaHtmlSupplier (Closure<String> rendering live speed/token stats).
     * Output: void.
     */
    synchronized void offerMeta(Closure<String> metaHtmlSupplier) {
        long now = System.currentTimeMillis()
        if ((now - lastMetaSentAt) >= META_INTERVAL_MS) {
            String rendered = metaHtmlSupplier.call()
            hub.broadcast(profileId, metaEventName, rendered)
            lastMetaSentAt = now
            pendingMetaHtml = null
        } else {
            pendingMetaHtml = metaHtmlSupplier.call()
        }
    }

    /**
     * Forces immediate delivery of final body and metadata HTML fragments at stream termination.
     * Inputs: finalBodyHtml (String), finalMetaHtml (String).
     * Output: void.
     */
    synchronized void flushFinal(String finalBodyHtml, String finalMetaHtml) {
        pendingBodyHtml = null
        pendingMetaHtml = null
        if (finalBodyHtml != null) {
            hub.broadcast(profileId, bodyEventName, finalBodyHtml)
            lastBodySentAt = System.currentTimeMillis()
        }
        if (finalMetaHtml != null) {
            hub.broadcast(profileId, metaEventName, finalMetaHtml)
            lastMetaSentAt = System.currentTimeMillis()
        }
    }
}
