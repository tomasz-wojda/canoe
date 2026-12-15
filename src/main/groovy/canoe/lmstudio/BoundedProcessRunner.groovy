/*
 * File: src/main/groovy/canoe/lmstudio/BoundedProcessRunner.groovy
 * Purpose: Executes owned child processes (such as lms.exe and optional nvidia-smi)
 *          exclusively via ProcessBuilder argument lists (zero shell interpolation) with
 *          concurrent bounded stdout/stderr drains and strict wall-clock timeouts.
 */
package canoe.lmstudio

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.TimeUnit

class BoundedProcessRunner {

    /**
     * Runs a discrete command argument list via ProcessBuilder, capping stdout/stderr byte buffers
     * and forcibly terminating the process if it exceeds timeout.
     * Inputs: argv (List<String> non-empty command + arguments), timeout (Duration), maxBytes (int per-stream byte cap).
     * Output: Map with exitCode (int), stdout (String), stderr (String), timedOut (boolean), truncated (boolean).
     */
    Map<String, Object> run(List<String> argv, Duration timeout = Duration.ofSeconds(15), int maxBytes = 262144) {
        if (argv == null || argv.isEmpty() || !argv[0]) {
            throw new IllegalArgumentException('Process argv cannot be empty.')
        }
        // ProcessBuilder(List<String>) passes arguments directly to OS CreateProcess/execve without shell parsing
        ProcessBuilder pb = new ProcessBuilder(argv.collect { it.toString() })
        pb.redirectErrorStream(false)

        Process proc = pb.start()
        try {
            proc.outputStream?.close()
        } catch (Exception ignored) {
        }

        Map outResult = [text: '', truncated: false]
        Map errResult = [text: '', truncated: false]

        // Drain stdout and stderr concurrently on virtual threads to avoid OS pipe buffer deadlocks
        Thread outReader = Thread.startVirtualThread {
            outResult = drainBounded(proc.inputStream, maxBytes)
        }
        Thread errReader = Thread.startVirtualThread {
            errResult = drainBounded(proc.errorStream, maxBytes)
        }

        boolean finished = proc.waitFor(Math.max(100L, timeout.toMillis()), TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            proc.waitFor(2, TimeUnit.SECONDS)
        }
        outReader.join(2000L)
        errReader.join(2000L)

        return [
            exitCode: finished ? proc.exitValue() : 124,
            stdout: outResult.text.toString(),
            stderr: errResult.text.toString(),
            timedOut: !finished,
            truncated: (outResult.truncated as boolean) || (errResult.truncated as boolean)
        ]
    }

    /**
     * Reads up to maxBytes from an InputStream and discards any remainder so the child process never blocks on write.
     * Inputs: stream (InputStream), maxBytes (int cap).
     * Output: Map with text (String UTF-8) and truncated (boolean).
     */
    private static Map<String, Object> drainBounded(InputStream stream, int maxBytes) {
        ByteArrayOutputStream kept = new ByteArrayOutputStream(Math.min(maxBytes, 8192))
        byte[] chunk = new byte[4096]
        boolean truncated = false
        try {
            int readCount
            while ((readCount = stream.read(chunk)) != -1) {
                int remaining = maxBytes - kept.size()
                if (remaining > 0) {
                    int toCopy = Math.min(remaining, readCount)
                    kept.write(chunk, 0, toCopy)
                    if (toCopy < readCount) {
                        truncated = true
                    }
                } else {
                    truncated = true
                }
            }
        } catch (Exception ignored) {
        } finally {
            try {
                stream.close()
            } catch (Exception ignored) {
            }
        }
        return [
            text: new String(kept.toByteArray(), StandardCharsets.UTF_8),
            truncated: truncated
        ]
    }
}
