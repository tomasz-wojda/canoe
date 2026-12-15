/*
 * File: src/main/groovy/canoe/lmstudio/LmStudioCli.groovy
 * Purpose: Wraps the local LM Studio 'lms' command-line binary using strict argument-list
 *          validation for server start/stop/status, disk model listing, loaded model
 *          inspection, --estimate-only resource preflight, model load, and model unload.
 */
package canoe.lmstudio

import canoe.domain.Ids
import canoe.domain.ProviderCatalog
import canoe.domain.ValidationException
import groovy.json.JsonSlurper
import java.time.Duration

class LmStudioCli {
    private final File lmsBinary
    private final BoundedProcessRunner runner

    /**
     * Constructs LmStudioCli with an optional resolved lms binary File and BoundedProcessRunner.
     * Inputs: lmsBinary (File nullable), runner (BoundedProcessRunner).
     * Output: LmStudioCli instance.
     */
    LmStudioCli(File lmsBinary, BoundedProcessRunner runner = new BoundedProcessRunner()) {
        this.lmsBinary = lmsBinary
        this.runner = runner
    }

    /**
     * Indicates whether the lms CLI executable exists on the local machine.
     * Inputs: none.
     * Output: boolean true when executable file is available.
     */
    boolean isAvailable() {
        return lmsBinary != null && lmsBinary.isFile()
    }

    /**
     * Returns the display path of the discovered lms binary, or empty string when absent.
     * Inputs: none.
     * Output: String path.
     */
    String binaryPath() {
        return isAvailable() ? lmsBinary.absolutePath : ''
    }

    /**
     * Queries 'lms server status --json' with a 5-second timeout.
     * Inputs: none.
     * Output: Map with cliAvailable (boolean), running (boolean), port (Integer nullable), raw (String).
     */
    Map<String, Object> serverStatus() {
        if (!isAvailable()) {
            return [cliAvailable: false, running: false, port: null, message: 'lms CLI not found on host']
        }
        // BoundedProcessRunner.run executes argv via ProcessBuilder without shell expansion
        Map res = runner.run([lmsBinary.path, 'server', 'status', '--json'], Duration.ofSeconds(5), 65536)
        Object parsed = tryParseJson(res.stdout?.toString())
        if (parsed instanceof Map) {
            boolean running = Boolean.TRUE == parsed.running
            Integer port = (parsed.port instanceof Number) ? ((Number) parsed.port).intValue() : null
            return [cliAvailable: true, running: running, port: port, message: running ? 'Running' : 'Stopped']
        }
        String combined = "${res.stdout ?: ''} ${res.stderr ?: ''}".toLowerCase(Locale.ROOT)
        boolean inferredRunning = res.exitCode == 0 && combined.contains('running') && !combined.contains('not running')
        return [cliAvailable: true, running: inferredRunning, port: null, message: inferredRunning ? 'Running' : 'Stopped']
    }

    /**
     * Starts the local LM Studio HTTP server on the given port ('lms server start --port <port>').
     * Inputs: port (int validated 1024..65535).
     * Output: Map with ok (boolean) and message (String).
     */
    Map<String, Object> startServer(int port = 1234) {
        ensureCliAvailable()
        if (port < 1024 || port > 65535) {
            throw new ValidationException('LM Studio port must be between 1024 and 65535.')
        }
        Map res = runner.run([lmsBinary.path, 'server', 'start', '--port', String.valueOf(port)], Duration.ofSeconds(15), 65536)
        boolean ok = (res.exitCode as int) == 0
        return [
            ok: ok,
            message: ok ? "LM Studio server start requested on port ${port}." : summarizeFailure('Failed to start LM Studio server', res)
        ]
    }

    /**
     * Stops the local LM Studio HTTP server ('lms server stop').
     * Inputs: none.
     * Output: Map with ok (boolean) and message (String).
     */
    Map<String, Object> stopServer() {
        ensureCliAvailable()
        Map res = runner.run([lmsBinary.path, 'server', 'stop'], Duration.ofSeconds(15), 65536)
        boolean ok = (res.exitCode as int) == 0
        return [
            ok: ok,
            message: ok ? 'LM Studio server stopped.' : summarizeFailure('Failed to stop LM Studio server', res)
        ]
    }

    /**
     * Lists downloaded LLM models on disk via 'lms ls --llm --json'.
     * Inputs: none.
     * Output: List<Map<String, Object>> normalized disk models.
     */
    List<Map<String, Object>> listDownloadedModels() {
        if (!isAvailable()) {
            return []
        }
        Map res = runner.run([lmsBinary.path, 'ls', '--llm', '--json'], Duration.ofSeconds(10), 2 * 1024 * 1024)
        Object parsed = tryParseJson(res.stdout?.toString())
        if (!(parsed instanceof List)) {
            return []
        }
        List<Map<String, Object>> items = []
        for (Object entry : (List) parsed) {
            if (!(entry instanceof Map)) {
                continue
            }
            Map m = (Map) entry
            String key = (m.modelKey ?: m.id ?: m.path ?: '').toString().trim()
            // ProviderCatalog.isChatCapableModelId filters out embedding/reranker models
            if (!ProviderCatalog.isChatCapableModelId(key)) {
                continue
            }
            Long sizeBytes = (m.sizeBytes instanceof Number) ? ((Number) m.sizeBytes).longValue() : null
            Double sizeGb = sizeBytes != null ? (Math.round((sizeBytes / (1024.0d ** 3)) * 100.0d) / 100.0d) : null
            items << [
                modelKey: key,
                displayName: (m.displayName ?: m.name ?: key).toString(),
                architecture: m.architecture?.toString(),
                paramsString: (m.paramsString ?: m.params ?: '').toString(),
                quantization: (m.quantization instanceof Map ? m.quantization.name : m.quantization)?.toString(),
                maxContextLength: (m.maxContextLength instanceof Number) ? ((Number) m.maxContextLength).intValue() : null,
                sizeGb: sizeGb
            ]
        }
        return items.sort { Map a, Map b -> a.displayName.toString() <=> b.displayName.toString() }
    }

    /**
     * Lists models currently loaded in memory via 'lms ps --json'.
     * Inputs: none.
     * Output: List<Map<String, Object>> loaded instances.
     */
    List<Map<String, Object>> listLoadedModels() {
        if (!isAvailable()) {
            return []
        }
        Map res = runner.run([lmsBinary.path, 'ps', '--json'], Duration.ofSeconds(5), 262144)
        Object parsed = tryParseJson(res.stdout?.toString())
        if (!(parsed instanceof List)) {
            return []
        }
        List<Map<String, Object>> loaded = []
        for (Object entry : (List) parsed) {
            if (!(entry instanceof Map)) {
                continue
            }
            Map m = (Map) entry
            String id = (m.identifier ?: m.id ?: m.modelKey ?: '').toString().trim()
            if (!id) {
                continue
            }
            loaded << [
                identifier: id,
                modelKey: (m.modelKey ?: m.path ?: id).toString(),
                contextLength: (m.contextLength instanceof Number) ? ((Number) m.contextLength).intValue() : null,
                ttlSeconds: (m.ttlMs instanceof Number) ? (int) (((Number) m.ttlMs).longValue() / 1000L) : null,
                status: (m.status ?: 'loaded').toString()
            ]
        }
        return loaded
    }

    /**
     * Validates launch parameters and constructs the exact ProcessBuilder argv list for 'lms load'.
     * Rejects any modelKey or identifier starting with '-' so CLI option injection is impossible.
     * Inputs: params (Map launch options), estimateOnly (boolean true for --estimate-only preflight, false for -y load).
     * Output: Validated List<String> argv.
     */
    List<String> buildLoadArgv(Map params, boolean estimateOnly) {
        String bin = isAvailable() ? lmsBinary.path : 'lms'
        String modelKey = (params?.modelKey ?: '').toString().trim()
        // Ids.isValidModelKey checks ^[A-Za-z0-9][A-Za-z0-9._:/@-]{0,255}$ (never begins with '-')
        if (!Ids.isValidModelKey(modelKey)) {
            throw new ValidationException('Select a valid local model key to load.')
        }

        List<String> argv = [bin, 'load', modelKey]
        if (estimateOnly) {
            argv << '--estimate-only'
        } else {
            argv << '-y'
        }

        if (params?.contextLength != null && params.contextLength.toString().trim()) {
            String ctxRaw = params.contextLength.toString().trim()
            if (!ctxRaw.isInteger()) {
                throw new ValidationException('Context length must be an integer between 512 and 262144.')
            }
            int ctx = Integer.parseInt(ctxRaw)
            if (ctx < 512 || ctx > 262144) {
                throw new ValidationException('Context length must be between 512 and 262144.')
            }
            argv.addAll(['-c', String.valueOf(ctx)])
        }

        String gpu = (params?.gpuOffload ?: 'auto').toString().trim().toLowerCase(Locale.ROOT)
        if (gpu && gpu != 'auto') {
            if (gpu in ['max', 'off']) {
                argv.addAll(['--gpu', gpu])
            } else if (gpu ==~ /^(0(\.\d{1,2})?|1(\.0{1,2})?)$/) {
                argv.addAll(['--gpu', gpu])
            } else {
                throw new ValidationException('GPU offload must be auto, max, off, or a ratio between 0.0 and 1.0.')
            }
        }

        if (params?.parallel != null && params.parallel.toString().trim()) {
            String parRaw = params.parallel.toString().trim()
            if (!parRaw.isInteger()) {
                throw new ValidationException('Parallel slot count must be an integer between 1 and 16.')
            }
            int par = Integer.parseInt(parRaw)
            if (par < 1 || par > 16) {
                throw new ValidationException('Parallel slot count must be between 1 and 16.')
            }
            argv.addAll(['--parallel', String.valueOf(par)])
        }

        if (params?.ttlSeconds != null && params.ttlSeconds.toString().trim() && params.ttlSeconds.toString().trim() != '0') {
            String ttlRaw = params.ttlSeconds.toString().trim()
            if (!ttlRaw.isInteger()) {
                throw new ValidationException('Idle TTL must be an integer number of seconds.')
            }
            int ttl = Integer.parseInt(ttlRaw)
            if (ttl < 60 || ttl > 86400) {
                throw new ValidationException('Idle TTL must be 0 (off) or between 60 and 86400 seconds.')
            }
            argv.addAll(['--ttl', String.valueOf(ttl)])
        }

        if (Boolean.TRUE == params?.speculativeDraftMtp || params?.speculativeDraftMtp?.toString() == '1') {
            argv << '--speculative-draft-mtp'
        }

        String customId = (params?.identifier ?: '').toString().trim()
        if (customId) {
            // Ids.isValidRuntimeIdentifier enforces safe ASCII identifiers without leading '-'
            if (!Ids.isValidRuntimeIdentifier(customId)) {
                throw new ValidationException('Custom model identifier may contain only letters, digits, dots, underscores, and hyphens.')
            }
            argv.addAll(['--identifier', customId])
        }
        return argv
    }

    /**
     * Runs a read-only resource estimate preflight ('lms load <modelKey> --estimate-only ...').
     * Inputs: params (Map launch options).
     * Output: Map with ok (boolean), estimateText (String), argv (List<String>).
     */
    Map<String, Object> estimateLoad(Map params) {
        ensureCliAvailable()
        List<String> argv = buildLoadArgv(params, true)
        Map res = runner.run(argv, Duration.ofSeconds(15), 131072)
        String output = ([res.stdout, res.stderr].findAll { it?.toString()?.trim() }.join('\n')).trim()
        boolean ok = (res.exitCode as int) == 0 && !(res.timedOut as boolean)
        return [
            ok: ok,
            estimateText: output ?: (ok ? 'Resource preflight completed.' : 'Estimate command returned no output.'),
            timedOut: res.timedOut
        ]
    }

    /**
     * Executes 'lms load <modelKey> -y ...' to load a model into LM Studio memory.
     * Inputs: params (Map launch options).
     * Output: Map with ok (boolean) and message (String).
     */
    Map<String, Object> loadModel(Map params) {
        ensureCliAvailable()
        List<String> argv = buildLoadArgv(params, false)
        Map res = runner.run(argv, Duration.ofSeconds(180), 262144)
        boolean ok = (res.exitCode as int) == 0 && !(res.timedOut as boolean)
        return [
            ok: ok,
            message: ok ? "Loaded model '${params.modelKey}'." : summarizeFailure("Failed to load '${params.modelKey}'", res)
        ]
    }

    /**
     * Unloads a specific loaded model identifier or all resident models ('__all__').
     * Inputs: identifierOrAll (String runtime identifier or '__all__').
     * Output: Map with ok (boolean) and message (String).
     */
    Map<String, Object> unloadModel(String identifierOrAll) {
        ensureCliAvailable()
        String clean = (identifierOrAll ?: '').trim()
        List<String> argv
        if (clean == '__all__') {
            argv = [lmsBinary.path, 'unload', '--all']
        } else {
            if (!Ids.isValidModelKey(clean)) {
                throw new ValidationException('Invalid model identifier for unload.')
            }
            argv = [lmsBinary.path, 'unload', clean]
        }
        Map res = runner.run(argv, Duration.ofSeconds(20), 65536)
        boolean ok = (res.exitCode as int) == 0 && !(res.timedOut as boolean)
        return [
            ok: ok,
            message: ok
                ? (clean == '__all__' ? 'Unloaded all LM Studio models.' : "Unloaded '${clean}'.")
                : summarizeFailure('Unload failed', res)
        ]
    }

    /**
     * Ensures lms CLI is installed before mutating invocations.
     * Inputs: none.
     * Output: void; throws ValidationException if lms binary is missing.
     */
    private void ensureCliAvailable() {
        if (!isAvailable()) {
            throw new ValidationException('LM Studio CLI (lms) is not installed on this machine.')
        }
    }

    /**
     * Parses JSON stdout leniently (stripping leading non-JSON terminal lines if present).
     * Inputs: rawStdout (String).
     * Output: Parsed Object or null.
     */
    private static Object tryParseJson(String rawStdout) {
        String text = (rawStdout ?: '').trim()
        if (!text) {
            return null
        }
        try {
            return new JsonSlurper().parseText(text)
        } catch (Exception ignored) {
            int firstBrace = text.indexOf('{')
            int firstBracket = text.indexOf('[')
            int start = (firstBrace >= 0 && firstBracket >= 0) ? Math.min(firstBrace, firstBracket) : Math.max(firstBrace, firstBracket)
            if (start > 0) {
                try {
                    return new JsonSlurper().parseText(text.substring(start))
                } catch (Exception ignoredAgain) {
                }
            }
            return null
        }
    }

    /**
     * Summarizes a failed process run into a concise plain-text message.
     * Inputs: prefix (String), res (Map from BoundedProcessRunner.run).
     * Output: String summary.
     */
    private static String summarizeFailure(String prefix, Map res) {
        if (res.timedOut) {
            return "${prefix}: command timed out."
        }
        String detail = ((res.stderr ?: res.stdout ?: '').toString().trim().replaceAll(/\s+/, ' ')).take(200)
        return detail ? "${prefix}: ${detail}" : "${prefix} (exit code ${res.exitCode})."
    }
}
