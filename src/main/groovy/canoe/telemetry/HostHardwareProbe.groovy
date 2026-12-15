/*
 * File: src/main/groovy/canoe/telemetry/HostHardwareProbe.groovy
 * Purpose: Samples host CPU, system RAM, workspace disk storage, and optional NVIDIA GPU
 *          sensors, tagging every field with an honest REA Provenance ('measured' vs
 *          'unavailable') and never fabricating zeroes for absent sensors.
 */
package canoe.telemetry

import canoe.domain.Provenance
import canoe.lmstudio.BoundedProcessRunner
import java.lang.management.ManagementFactory
import java.time.Duration

class HostHardwareProbe {
    private final File workspace
    private final File nvidiaSmiBinary
    private final BoundedProcessRunner runner

    /**
     * Constructs HostHardwareProbe for workspace disk space and optional nvidia-smi GPU readings.
     * Inputs: workspace (File), nvidiaSmiBinary (File nullable), runner (BoundedProcessRunner).
     * Output: HostHardwareProbe.
     */
    HostHardwareProbe(
        File workspace,
        File nvidiaSmiBinary = null,
        BoundedProcessRunner runner = new BoundedProcessRunner()
    ) {
        this.workspace = workspace
        this.nvidiaSmiBinary = nvidiaSmiBinary
        this.runner = runner
    }

    /**
     * Samples host OS CPU, physical memory, disk capacity, and GPU telemetry within a 1.5 s bound.
     * Inputs: none.
     * Output: Map<String, Object> carrying values and explicit '*Provenance' fields.
     */
    Map<String, Object> sample() {
        Map<String, Object> hw = [
            cpuLoadPct: null,
            cpuProvenance: Provenance.UNAVAILABLE,
            ramUsedGb: null,
            ramTotalGb: null,
            ramProvenance: Provenance.UNAVAILABLE,
            diskFreeGb: null,
            diskTotalGb: null,
            diskProvenance: Provenance.UNAVAILABLE,
            gpuAvailable: false,
            gpuName: null,
            gpuLoadPct: null,
            vramUsedGb: null,
            vramTotalGb: null,
            gpuTempC: null,
            gpuPowerW: null,
            gpuPowerLimitW: null,
            gpuProvenance: Provenance.UNAVAILABLE
        ]

        // 1. Sample JVM / OS CPU and physical RAM via com.sun.management.OperatingSystemMXBean
        try {
            // ManagementFactory.getOperatingSystemMXBean returns the platform OS MXBean instance
            Object osBean = ManagementFactory.getOperatingSystemMXBean()
            if (osBean.respondsTo('getCpuLoad')) {
                double cpuRatio = osBean.getCpuLoad() as double
                if (!Double.isNaN(cpuRatio) && cpuRatio >= 0.0d) {
                    hw.cpuLoadPct = Math.round(cpuRatio * 1000.0d) / 10.0d
                    hw.cpuProvenance = Provenance.MEASURED
                }
            } else if (osBean.respondsTo('getSystemCpuLoad')) {
                double cpuRatio = osBean.getSystemCpuLoad() as double
                if (!Double.isNaN(cpuRatio) && cpuRatio >= 0.0d) {
                    hw.cpuLoadPct = Math.round(cpuRatio * 1000.0d) / 10.0d
                    hw.cpuProvenance = Provenance.MEASURED
                }
            }

            if (osBean.respondsTo('getTotalMemorySize') && osBean.respondsTo('getFreeMemorySize')) {
                long totalBytes = osBean.getTotalMemorySize() as long
                long freeBytes = osBean.getFreeMemorySize() as long
                if (totalBytes > 0L) {
                    hw.ramTotalGb = round1(totalBytes / (1024.0d ** 3))
                    hw.ramUsedGb = round1(Math.max(0L, totalBytes - freeBytes) / (1024.0d ** 3))
                    hw.ramProvenance = Provenance.MEASURED
                }
            }
        } catch (Exception ignored) {
        }

        // 2. Sample workspace volume disk capacity
        if (workspace != null && workspace.exists()) {
            long totalDisk = workspace.totalSpace
            long freeDisk = workspace.usableSpace
            if (totalDisk > 0L) {
                hw.diskTotalGb = round1(totalDisk / (1024.0d ** 3))
                hw.diskFreeGb = round1(freeDisk / (1024.0d ** 3))
                hw.diskProvenance = Provenance.MEASURED
            }
        }

        // 3. Optional non-blocking 1.5 s nvidia-smi GPU probe
        if (nvidiaSmiBinary != null && nvidiaSmiBinary.isFile()) {
            try {
                // BoundedProcessRunner.run executes nvidia-smi without shell interpolation
                Map res = runner.run([
                    nvidiaSmiBinary.path,
                    '--query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu,power.draw,power.limit',
                    '--format=csv,noheader,nounits'
                ], Duration.ofMillis(1500), 16384)
                if ((res.exitCode as int) == 0 && res.stdout?.toString()?.trim()) {
                    String firstLine = res.stdout.toString().trim().split(/\r?\n/)[0]
                    String[] cols = firstLine.split(',')*.trim()
                    if (cols.length >= 5) {
                        hw.gpuAvailable = true
                        hw.gpuName = cols[0] ?: 'NVIDIA GPU'
                        hw.gpuLoadPct = parseDoubleOrNull(cols[1])
                        Double usedMib = parseDoubleOrNull(cols[2])
                        Double totalMib = parseDoubleOrNull(cols[3])
                        hw.vramUsedGb = usedMib != null ? round1(usedMib / 1024.0d) : null
                        hw.vramTotalGb = totalMib != null ? round1(totalMib / 1024.0d) : null
                        hw.gpuTempC = parseDoubleOrNull(cols[4])
                        if (cols.length >= 6) hw.gpuPowerW = parseDoubleOrNull(cols[5])
                        if (cols.length >= 7) hw.gpuPowerLimitW = parseDoubleOrNull(cols[6])
                        hw.gpuProvenance = Provenance.MEASURED
                    }
                }
            } catch (Exception ignored) {
                // Leaves gpuProvenance = UNAVAILABLE so UI honestly states Unavailable
            }
        }
        return hw
    }

    /**
     * Rounds a floating-point number to 1 decimal place.
     * Inputs: value (double).
     * Output: double rounded to 0.1.
     */
    private static double round1(double value) {
        return Math.round(value * 10.0d) / 10.0d
    }

    /**
     * Parses a numeric CSV field from nvidia-smi (returning null on '[N/A]' or non-numeric strings).
     * Inputs: raw (String).
     * Output: Double or null.
     */
    private static Double parseDoubleOrNull(String raw) {
        if (raw == null || raw.isEmpty() || raw.contains('N/A')) {
            return null
        }
        try {
            double v = Double.parseDouble(raw)
            return Double.isFinite(v) ? round1(v) : null
        } catch (NumberFormatException ignored) {
            return null
        }
    }
}
