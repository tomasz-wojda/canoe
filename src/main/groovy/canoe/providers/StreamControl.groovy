/*
 * File: src/main/groovy/canoe/providers/StreamControl.groovy
 * Purpose: Cancel a single turn before headers or during a blocking body read.
 */
package canoe.providers

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch

final class StreamControl {
    final CountDownLatch finished = new CountDownLatch(1)
    private volatile boolean cancelled
    private CompletableFuture pending
    private InputStream body
    private boolean sealed
    private volatile boolean expired
    private Thread timer

    // HttpRequest.timeout alone does not bound a stalled InputStream after headers.
    synchronized void deadline(long millis) {
        if (timer != null || sealed) return
        timer = Thread.startVirtualThread {
            try {
                Thread.sleep(millis)
                expire()
            } catch (InterruptedException done) {
                // Normal completion.
            }
        }
    }

    private synchronized void expire() {
        if (sealed || cancelled) return
        expired = true
        pending?.cancel(true)
        closeBody()
    }

    boolean timedOut() { expired }

    boolean get() { cancelled }

    synchronized void watch(CompletableFuture request) {
        pending = request
        if (cancelled || expired) request.cancel(true)
    }

    synchronized void attach(InputStream stream) {
        pending = null
        body = stream
        if (cancelled || expired) closeBody()
    }

    synchronized boolean cancel() {
        if (sealed || cancelled || expired) return false
        cancelled = true
        pending?.cancel(true)
        closeBody()
        return true
    }

    // Freeze the result before persistence. Stop must never report success after this point.
    synchronized boolean seal() {
        sealed = true
        timer?.interrupt()
        timer = null
        pending = null
        closeBody()
        return cancelled
    }

    private void closeBody() {
        try {
            body?.close()
        } catch (IOException ignored) {
            // The HTTP client may have closed a failed stream already.
        }
        body = null
    }
}
