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

    @Test
    void telemetryEvictsOnlyOldestRowsAtCapacityAcrossProfiles() {
        File dir = Files.createTempDirectory('canoe-retention').toFile()
        try {
            SqliteDatabase db = new SqliteDatabase(new File(dir, 'canoe.sqlite'))
            SchemaMigrator.migrateAndSeed(db)
            TelemetryRepository repo = new TelemetryRepository(db)
            int cap = TelemetryRepository.MAX_RETAINED_ROWS
            db.withSql { sql ->
                // Tied timestamps exercise FIFO ordering across two profiles.
                sql.execute('''
                    WITH RECURSIVE seq(n) AS (
                        VALUES (1) UNION ALL SELECT n + 1 FROM seq WHERE n < ?
                    )
                    INSERT INTO request_telemetry
                        (id, started_at, profile_id, connection_id, provider_name, protocol, model_id, state, usage_source)
                    SELECT 'old_' || n, '2025-01-01T00:00:00Z', 'prof_' || (n % 2),
                           'fixture', 'Test', 'openai-chat', 'test', 'done', 'unavailable' FROM seq
                ''', [cap])
            }
            2.times {
                String id = repo.recordStart([profileId: 'prof_0'])
                assert repo.listRecent(1)[0].id == id
                db.withSql { sql ->
                    assert sql.firstRow('SELECT COUNT(*) AS n FROM request_telemetry').n == cap
                }
                repo.recordFinish(id, [state: 'done'])
                assert repo.listRecent(1)[0].state == 'done'
            }
            db.withSql { sql ->
                assert sql.firstRow('SELECT COUNT(*) AS n FROM request_telemetry').n == cap
                assert sql.firstRow('SELECT id FROM request_telemetry ORDER BY rowid LIMIT 1').id == 'old_3'
            }
        } finally {
            dir.deleteDir()
        }
    }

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
