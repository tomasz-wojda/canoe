/*
 * File: src/main/groovy/canoe/config/CanoeConfig.groovy
 * Purpose: Encapsulates immutable and runtime configuration parameters (loopback bind host,
 *          HTTP port, data paths, CLI subcommand, and discovered tool binaries) for Canoe.
 */
package canoe.config

class CanoeConfig {
    static final String DEFAULT_HOST = '127.0.0.1'
    static final int DEFAULT_PORT = 8787

    File workspace
    File dataDir
    String host = DEFAULT_HOST
    int port = DEFAULT_PORT
    boolean autoOpenBrowser = true
    String command = 'start'
    File lmsBinary
    File nvidiaSmiBinary

    /**
     * Constructs a CanoeConfig rooted at the supplied workspace directory using default environment discovery.
     * Inputs: workspace (File pointing to project/workspace root).
     * Output: Initialized CanoeConfig instance.
     */
    CanoeConfig(File workspace) {
        // System.getenv() takes no arguments and returns an unmodifiable Map<String, String> of process environment variables
        Map<String, String> env = System.getenv()
        this.workspace = workspace.canonicalFile
        // PlatformPaths.resolveDataDir(File, Map) resolves CANOE_DATA_DIR or <workspace>/.canoe into a File
        this.dataDir = PlatformPaths.resolveDataDir(this.workspace, env)
        // PlatformPaths.resolveLmsBinary(Map) searches standard LM Studio paths and PATH for lms(.exe)
        this.lmsBinary = PlatformPaths.resolveLmsBinary(env)
        // PlatformPaths.resolveNvidiaSmi(Map) searches system directories and PATH for nvidia-smi(.exe)
        this.nvidiaSmiBinary = PlatformPaths.resolveNvidiaSmi(env)
    }

    /**
     * Builds a CanoeConfig from command-line arguments and an explicit environment map.
     * Inputs: workspace (File root), args (List<String> CLI tokens), env (Map<String, String> env vars).
     * Output: Configured CanoeConfig with parsed command, port, dataDir, and autoOpenBrowser flags.
     */
    static CanoeConfig fromArgsAndEnv(File workspace, List<String> args, Map<String, String> env) {
        CanoeConfig cfg = new CanoeConfig(workspace)
        // PlatformPaths.resolveDataDir(File, Map) computes the data folder from the supplied env map
        cfg.dataDir = PlatformPaths.resolveDataDir(cfg.workspace, env ?: [:])
        // PlatformPaths.resolveLmsBinary(Map) locates lms(.exe) using the supplied env map
        cfg.lmsBinary = PlatformPaths.resolveLmsBinary(env ?: [:])
        // PlatformPaths.resolveNvidiaSmi(Map) locates nvidia-smi(.exe) using the supplied env map
        cfg.nvidiaSmiBinary = PlatformPaths.resolveNvidiaSmi(env ?: [:])

        String envPort = env?.get('CANOE_PORT')?.trim()
        if (envPort && envPort.isInteger()) {
            cfg.port = parsePort(envPort)
        }

        List<String> tokens = args ?: []
        int idx = 0
        while (idx < tokens.size()) {
            String token = tokens[idx]
            if (token in ['start', 'stop', 'status', 'open']) {
                cfg.command = token
            } else if (token == '--no-open') {
                cfg.autoOpenBrowser = false
            } else if (token == '--port' && idx + 1 < tokens.size()) {
                cfg.port = parsePort(tokens[++idx])
            } else if (token == '--data-dir' && idx + 1 < tokens.size()) {
                File dirArg = new File(tokens[++idx])
                cfg.dataDir = dirArg.isAbsolute() ? dirArg : new File(cfg.workspace, dirArg.path).canonicalFile
            }
            idx++
        }
        return cfg
    }

    /**
     * Parses and bounds-checks an HTTP TCP port string (0 allowed for ephemeral test sockets, else 1024..65535).
     * Inputs: rawPort (String numeric representation).
     * Output: Validated int port number; throws IllegalArgumentException if invalid.
     */
    static int parsePort(String rawPort) {
        if (rawPort == null || !rawPort.trim().isInteger()) {
            throw new IllegalArgumentException("Invalid port value: ${rawPort}")
        }
        int parsed = Integer.parseInt(rawPort.trim())
        if (parsed != 0 && (parsed < 1024 || parsed > 65535)) {
            throw new IllegalArgumentException("Port out of allowed unprivileged range (1024..65535): ${parsed}")
        }
        return parsed
    }

    /**
     * Returns the SQLite WAL relational database file path (.canoe/canoe.sqlite).
     * Inputs: none.
     * Output: java.io.File for the SQLite database.
     */
    File sqliteFile() {
        return new File(dataDir, 'canoe.sqlite')
    }

    /**
     * Returns the OS-restricted host-only API key secret vault path (.canoe/secrets/providers.secrets.json).
     * Inputs: none.
     * Output: java.io.File for the secret vault JSON.
     */
    File secretsFile() {
        return new File(new File(dataDir, 'secrets'), 'providers.secrets.json')
    }

    /**
     * Returns the singleton running-server discovery file path (.canoe/server.json).
     * Inputs: none.
     * Output: java.io.File for server instance metadata.
     */
    File serverSessionFile() {
        return new File(dataDir, 'server.json')
    }

    /**
     * Returns the operational logs directory path (.canoe/logs).
     * Inputs: none.
     * Output: java.io.File for log directory.
     */
    File logsDir() {
        return new File(dataDir, 'logs')
    }

    /**
     * Returns the redacted JSON Lines audit log file path (.canoe/logs/canoe-actions.jsonl).
     * Inputs: none.
     * Output: java.io.File for audit log records.
     */
    File auditLogFile() {
        return new File(logsDir(), 'canoe-actions.jsonl')
    }
}
