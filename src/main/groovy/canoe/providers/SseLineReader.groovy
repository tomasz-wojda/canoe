/*
 * File: src/main/groovy/canoe/providers/SseLineReader.groovy
 * Purpose: Bound SSE framing before decoding UTF-8 or accumulating data fields.
 */
package canoe.providers

import groovy.transform.CompileStatic
import java.nio.charset.StandardCharsets

@CompileStatic
final class SseLineReader {
    static final int MAX_EVENT_BYTES = 4 * 1024 * 1024

    // A true callback result is a protocol terminal event. Do not wait for socket EOF.
    static boolean readEvents(InputStream stream, StreamControl control, Closure onEvent) {
        byte[] chunk = new byte[8192]
        ByteArrayOutputStream line = new ByteArrayOutputStream()
        StringBuilder data = new StringBuilder()
        String event = 'message'
        int size = 0
        boolean cr = false
        boolean first = true
        try {
            while (!control.get()) {
                int count = stream.read(chunk)
                if (count < 0) break
                for (int i = 0; i < count; i++) {
                    int next = chunk[i] & 255
                    if (cr && next == 10) {
                        cr = false
                        continue
                    }
                    cr = next == 13
                    if (++size > MAX_EVENT_BYTES) {
                        throw new IOException('The model API sent an SSE event exceeding 4 MiB.')
                    }
                    if (!cr && next != 10) {
                        line.write(next)
                        continue
                    }
                    String field = line.toString(StandardCharsets.UTF_8)
                    line.reset()
                    if (first && field.startsWith('\uFEFF')) field = field.substring(1)
                    first = false
                    if (field.isEmpty()) {
                        if (control.get()) return false
                        if (data.length() && Boolean.TRUE.equals(onEvent.call(event, data.substring(1)))) return true
                        data.setLength(0)
                        size = 0
                        event = 'message'
                    } else if (field.startsWith('event:')) {
                        event = field.substring(6).trim()
                    } else if (field.startsWith('data:') || field == 'data') {
                        data.append('\n')
                        if (field.length() > 5) data.append(field.substring(field.startsWith('data: ') ? 6 : 5))
                    }
                }
            }
            // An unterminated event is incomplete and cannot prove success.
            return false
        } finally {
            try { stream.close() } catch (IOException ignored) {}
        }
    }

    static LlmHttpClient.ProviderHttpException incomplete() {
        return new LlmHttpClient.ProviderHttpException(502, 'incomplete_stream',
            'The provider stream ended without a valid completion event. Partial output may be missing.')
    }
}
