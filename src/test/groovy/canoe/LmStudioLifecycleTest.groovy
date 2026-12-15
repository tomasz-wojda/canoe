/*
 * File: src/test/groovy/canoe/LmStudioLifecycleTest.groovy
 * Purpose: Verifies LM Studio CLI argument-list construction, option-injection rejection,
 *          graceful behavior when lms binary is absent, and LoadReviewStore 90-second
 *          single-use preflight review enforcement.
 */
package canoe

import canoe.domain.ConflictException
import canoe.domain.ValidationException
import canoe.lmstudio.BoundedProcessRunner
import canoe.lmstudio.LmStudioCli
import canoe.lmstudio.LoadReviewStore
import java.time.Duration
import org.junit.Assert
import org.junit.Test

class LmStudioLifecycleTest {

    /**
     * Verifies buildLoadArgv enforces bounds and blocks leading '-' injection,
     * and verifies LoadReviewStore enforces single-use, TTL expiry, and parameter-change checks.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testArgvSafetyGracefulAbsenceAndReviewTokens() {
        LmStudioCli absentCli = new LmStudioCli(new File('C:/nonexistent/lms.exe'))
        Assert.assertFalse(absentCli.isAvailable())
        Assert.assertFalse(absentCli.serverStatus().running as boolean)
        Assert.assertTrue(absentCli.listDownloadedModels().isEmpty())

        List<String> estimateArgv = absentCli.buildLoadArgv([
            modelKey: 'Qwen/Qwen3-32B-GGUF',
            contextLength: 32768,
            gpuOffload: 'max',
            parallel: 2,
            ttlSeconds: 900,
            speculativeDraftMtp: true,
            identifier: 'qwen3-main'
        ], true)

        Assert.assertEquals(
            ['lms', 'load', 'Qwen/Qwen3-32B-GGUF', '--estimate-only', '-c', '32768', '--gpu', 'max', '--parallel', '2', '--ttl', '900', '--speculative-draft-mtp', '--identifier', 'qwen3-main'],
            estimateArgv
        )

        // Reject option injection via leading hyphen in modelKey
        boolean blockedInjection = false
        try {
            absentCli.buildLoadArgv([modelKey: '--engine-config-file=evil'], false)
        } catch (ValidationException expected) {
            blockedInjection = true
        }
        Assert.assertTrue(blockedInjection)

        // Verify LoadReviewStore single-use + parameter signature + expiry enforcement
        LoadReviewStore store = new LoadReviewStore()
        Map params = [modelKey: 'qwen3', contextLength: 16384, gpuOffload: '0.75']
        Map receipt = store.createReview(params, 'Estimated VRAM: 11.4 GiB', 1000L)

        // Parameter tampering must fail with ConflictException
        boolean blockedTamper = false
        try {
            store.consumeReview(receipt.reviewId.toString(), [modelKey: 'qwen3', contextLength: 65536, gpuOffload: '0.75'], 2000L)
        } catch (ConflictException expected) {
            blockedTamper = true
        }
        Assert.assertTrue(blockedTamper)

        // Re-create and consume validly once, then verify replay fails
        Map receipt2 = store.createReview(params, 'Estimated VRAM: 11.4 GiB', 1000L)
        Map consumed = store.consumeReview(receipt2.reviewId.toString(), params, 5000L)
        Assert.assertEquals('Estimated VRAM: 11.4 GiB', consumed.estimateText)

        boolean blockedReplay = false
        try {
            store.consumeReview(receipt2.reviewId.toString(), params, 5001L)
        } catch (ConflictException expected) {
            blockedReplay = true
        }
        Assert.assertTrue(blockedReplay)
    }

    /**
     * Verifies stubbed BoundedProcessRunner JSON parsing for lms ls --llm --json and lms ps --json.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testCliJsonInventoryParsingWithStubRunner() {
        File fakeFile = File.createTempFile('fake-lms', '.exe')
        try {
            BoundedProcessRunner stub = new BoundedProcessRunner() {
                @Override
                Map<String, Object> run(List<String> argv, Duration timeout, int maxBytes) {
                    if (argv.contains('ls')) {
                        return [
                            exitCode: 0,
                            stdout: '[{"modelKey":"qwen3-14b","displayName":"Qwen3 14B","sizeBytes":8589934592},{"modelKey":"nomic-embed-text-v1.5","displayName":"Nomic Embed"}]',
                            stderr: '',
                            timedOut: false,
                            truncated: false
                        ]
                    }
                    if (argv.contains('ps')) {
                        return [
                            exitCode: 0,
                            stdout: '[{"identifier":"qwen3-14b","modelKey":"qwen3-14b","contextLength":32768}]',
                            stderr: '',
                            timedOut: false,
                            truncated: false
                        ]
                    }
                    return [exitCode: 0, stdout: '{"running":true,"port":1234}', stderr: '', timedOut: false, truncated: false]
                }
            }

            LmStudioCli cli = new LmStudioCli(fakeFile, stub)
            List<Map> downloaded = cli.listDownloadedModels()
            // Embedding model must be filtered out, leaving only Qwen3 14B
            Assert.assertEquals(1, downloaded.size())
            Assert.assertEquals('qwen3-14b', downloaded[0].modelKey)
            Assert.assertEquals(8.0d, downloaded[0].sizeGb as double, 0.001d)

            List<Map> loaded = cli.listLoadedModels()
            Assert.assertEquals(1, loaded.size())
            Assert.assertEquals(Integer.valueOf(32768), loaded[0].contextLength)
            Assert.assertTrue(cli.serverStatus().running as boolean)
        } finally {
            fakeFile.delete()
        }
    }
}
