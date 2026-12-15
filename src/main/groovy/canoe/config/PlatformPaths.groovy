/*
 * File: src/main/groovy/canoe/config/PlatformPaths.groovy
 * Purpose: Provides operating-system detection, runtime data-directory resolution,
 *          and executable lookup for external local tools (LM Studio lms CLI and
 *          optional nvidia-smi GPU probe) within the Canoe configuration layer.
 */
package canoe.config

class PlatformPaths {

    /**
     * Checks whether the current JVM host runs Microsoft Windows.
     * Inputs: none (reads JVM system property 'os.name').
     * Output: boolean true when running on Windows, false otherwise.
     */
    static boolean isWindows() {
        // System.getProperty(String) takes a property key and returns the JVM string value or null
        String osName = System.getProperty('os.name') ?: ''
        return osName.toLowerCase(Locale.ROOT).contains('win')
    }

    /**
     * Resolves the Canoe runtime state directory (.canoe) from environment overrides or workspace root.
     * Inputs: workspace (File root directory of Canoe), env (Map<String, String> environment variables).
     * Output: Canonical or absolute java.io.File pointing to the Canoe runtime data folder.
     */
    static File resolveDataDir(File workspace, Map<String, String> env) {
        String customDir = env?.get('CANOE_DATA_DIR')?.trim()
        if (customDir) {
            File target = new File(customDir)
            return target.isAbsolute() ? target : new File(workspace, customDir).canonicalFile
        }
        return new File(workspace.canonicalFile, '.canoe')
    }

    /**
     * Locates the LM Studio CLI binary (lms.exe on Windows, lms on POSIX) using explicit
     * overrides, standard LM Studio install directories, and PATH traversal.
     * Inputs: env (Map<String, String> environment variables).
     * Output: java.io.File of the executable when found, or null when absent.
     */
    static File resolveLmsBinary(Map<String, String> env) {
        String explicitBin = env?.get('CANOE_LMS_BIN')?.trim()
        if (explicitBin) {
            File explicitFile = new File(explicitBin)
            if (explicitFile.isFile()) {
                return explicitFile
            }
        }

        // System.getProperty('user.home') returns the current OS user home folder path string
        String userHome = env?.get('USERPROFILE') ?: env?.get('HOME') ?: System.getProperty('user.home') ?: ''
        List<File> standardLocations = []
        if (isWindows()) {
            if (userHome) {
                standardLocations << new File(userHome, '.lmstudio/bin/lms.exe')
            }
            standardLocations << new File('C:/software/LM Studio/resources/app/.webpack/lms.exe')
            standardLocations << new File('C:/software/LM Studio/lms.exe')
        } else {
            if (userHome) {
                standardLocations << new File(userHome, '.lmstudio/bin/lms')
            }
        }

        for (File candidate : standardLocations) {
            if (candidate.isFile()) {
                return candidate
            }
        }

        return findOnPath(isWindows() ? ['lms.exe', 'lms.cmd'] : ['lms'], env)
    }

    /**
     * Locates the optional NVIDIA System Management Interface binary (nvidia-smi) for GPU telemetry.
     * Inputs: env (Map<String, String> environment variables).
     * Output: java.io.File of nvidia-smi if present on the machine, or null if absent.
     */
    static File resolveNvidiaSmi(Map<String, String> env) {
        String explicitBin = env?.get('CANOE_NVIDIA_SMI')?.trim()
        if (explicitBin) {
            File explicitFile = new File(explicitBin)
            if (explicitFile.isFile()) {
                return explicitFile
            }
        }

        if (isWindows()) {
            File winSys = new File('C:/Windows/System32/nvidia-smi.exe')
            if (winSys.isFile()) {
                return winSys
            }
            return findOnPath(['nvidia-smi.exe'], env)
        }

        File linuxBin = new File('/usr/bin/nvidia-smi')
        if (linuxBin.isFile()) {
            return linuxBin
        }
        return findOnPath(['nvidia-smi'], env)
    }

    /**
     * Searches PATH directories for the first matching regular executable file name.
     * Inputs: executableNames (List<String> candidate file names), env (Map<String, String> environment map).
     * Output: java.io.File when a matching file exists in PATH, else null.
     */
    static File findOnPath(List<String> executableNames, Map<String, String> env) {
        String pathValue = env?.get('PATH') ?: env?.get('Path') ?: ''
        if (!pathValue) {
            return null
        }
        // File.pathSeparator splits Windows ';' or POSIX ':' PATH segments without regex escaping traps
        String[] dirs = pathValue.split(java.util.regex.Pattern.quote(File.pathSeparator))
        for (String dir : dirs) {
            String trimmed = dir?.trim()
            if (!trimmed) {
                continue
            }
            for (String exeName : executableNames) {
                File candidate = new File(trimmed, exeName)
                if (candidate.isFile()) {
                    return candidate
                }
            }
        }
        return null
    }
}
