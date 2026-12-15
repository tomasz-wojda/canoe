/*
 * File: src/test/groovy/canoe/SpeedAndTelemetryTest.groovy
 * Purpose: Verifies post-TTFT decode throughput calculation, REA Provenance labeling on
 *          HostHardwareProbe and TelemetryCollector snapshots, and accessible SVG sparkline generation.
 */
package canoe

import canoe.db.SchemaMigrator
import canoe.db.SqliteDatabase
import canoe.db.TelemetryRepository
import canoe.domain.Provenance
import canoe.domain.TelemetrySnapshot
import canoe.telemetry.HostHardwareProbe
import canoe.telemetry.SpeedMath
import canoe.telemetry.TelemetryCollector
import canoe.views.SvgSparklines
import java.nio.file.Files
import org.junit.Assert
import org.junit.Test

class SpeedAndTelemetryTest {

    /**
     * Verifies SpeedMath excludes TTFT prefill latency when decode window >= 250 ms,
     * HostHardwareProbe marks absent nvidia-smi as UNAVAILABLE (never 0), and SvgSparklines renders valid SVG.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testPostTtftSpeedMathHardwareProvenanceAndSparklines() {
        // 100 tokens over 3500 ms total with 1500 ms TTFT -> 2000 ms decode window -> 50.0 tok/s (not 28.6 tok/s!)
        Double decodeTps = SpeedMath.computeDecodeTps(100, 3500L, 1500L)
        Assert.assertNotNull(decodeTps)
        Assert.assertEquals(50.0d, decodeTps.doubleValue(), 0.01d)

        Assert.assertNull(SpeedMath.computeDecodeTps(0, 1000L, 100L))
        Assert.assertEquals(0, SpeedMath.estimateTokens(''))
        Assert.assertTrue(SpeedMath.estimateTokens('Hello world prompt') >= 4)

        File tempDir = Files.createTempDirectory('canoe-telemetry-test').toFile()
        try {
            SqliteDatabase db = new SqliteDatabase(new File(tempDir, 'canoe.sqlite'))
            SchemaMigrator.migrateAndSeed(db)
            TelemetryRepository repo = new TelemetryRepository(db)

            // Pass non-existent nvidia-smi binary to verify honest UNAVAILABLE GPU provenance
            HostHardwareProbe probe = new HostHardwareProbe(tempDir, new File(tempDir, 'no-nvidia-smi'))
            Map hw = probe.sample()
            Assert.assertEquals(Provenance.MEASURED, hw.diskProvenance)
            Assert.assertEquals(Provenance.UNAVAILABLE, hw.gpuProvenance)
            Assert.assertNull(hw.gpuLoadPct)

            TelemetryCollector collector = new TelemetryCollector(repo, probe, {
                [reachable: true, loadedModels: [[identifier: 'qwen3-14b', contextLength: 32768]]]
            })
            collector.sampleOnce()
            collector.onTurnStarted('Moonshot AI · Kimi', 'kimi-k3.1-pro', 131072)
            collector.onTurnProgress('generating', 42.5d, Provenance.REPORTED)
            TelemetrySnapshot liveSnap = collector.snapshot()
            Assert.assertEquals('generating', liveSnap.phase)
            Assert.assertEquals(1, liveSnap.activeStreams)
            Assert.assertEquals('kimi-k3.1-pro', liveSnap.activeModelLabel)

            collector.onTurnFinished([
                state: 'done',
                tokensIn: 120,
                tokensOut: 85,
                usageSource: Provenance.REPORTED,
                ttftMs: 410,
                decodeTps: 44.2d
            ])
            TelemetrySnapshot idleSnap = collector.snapshot()
            Assert.assertEquals('idle', idleSnap.phase)
            Assert.assertEquals(44.2d, idleSnap.lastDecodeTps.doubleValue(), 0.01d)
            Assert.assertEquals(Provenance.REPORTED, idleSnap.speedProvenance)

            // Verify empty and populated SVG sparklines
            String emptySvg = SvgSparklines.renderSparkline('Decode speed', [null, null], null, 'tok/s')
            Assert.assertTrue(emptySvg.contains('sparkline--empty'))

            String validSvg = SvgSparklines.renderSparkline('Decode speed', [24.5, 31.0, 44.2], null, 'tok/s')
            Assert.assertTrue(validSvg.contains('<polyline'))
            Assert.assertTrue(validSvg.contains('stroke="#0b4fb3"'))
        } finally {
            tempDir.deleteDir()
        }
    }
}
