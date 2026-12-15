/*
 * File: src/main/groovy/canoe/providers/SseLineReader.groovy
 * Purpose: Parses upstream UTF-8 Server-Sent Events (SSE) streams line-by-line with a 4 MiB
 *          event-size admission bound and instant stream closure upon user cancellation.
 */
package canoe.providers

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class SseLineReader {
    static final int MAX_EVENT_CHARS = 4 * 1024 * 1024

    /**
     * Consumes an upstream SSE InputStream, invoking onEvent(String eventType, String dataPayload)
     * whenever a blank line or EOF terminates a buffered SSE frame.
     * Inputs: stream (InputStream), cancelled (AtomicBoolean cancellation flag), onEvent (Closure(String, String)).
     * Output: void.
     */
    static void readEvents(InputStream stream, AtomicBoolean cancelled, Closure onEvent) {
        if (stream == null) {
            return
        }
        BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8), 16384)
        String currentEvent = 'message'
        List<String> dataLines = []
        int bufferedChars = 0

        try {
            String rawLine
            while ((rawLine = reader.readLine()) != null) {
                if (cancelled != null && cancelled.get()) {
                    break
                }
                if (rawLine.isEmpty()) {
                    if (!dataLines.isEmpty()) {
                        String payload = dataLines.join('\n')
                        dataLines.clear()
                        bufferedChars = 0
                        onEvent.call(currentEvent, payload)
                    }
                    currentEvent = 'message'
                    continue
                }
                if (rawLine.startsWith(':')) {
                    // SSE comment / heartbeat frame
                    continue
                }
                if (rawLine.startsWith('event:')) {
                    currentEvent = rawLine.substring(6).trim() ?: 'message'
                    continue
                }
                if (rawLine.startsWith('data:')) {
                    String part = rawLine.substring(5)
                    if (part.startsWith(' ')) {
                        part = part.substring(1)
                    }
                    bufferedChars += part.length()
                    if (bufferedChars > MAX_EVENT_CHARS) {
                        throw new IllegalStateException('The model API sent an oversized stream event exceeding 4 MiB.')
                    }
                    dataLines << part
                }
            }

            if ((cancelled == null || !cancelled.get()) && !dataLines.isEmpty()) {
                onEvent.call(currentEvent, dataLines.join('\n'))
            }
        } finally {
            try {
                stream.close()
            } catch (Exception ignored) {
            }
        }
    }
}
