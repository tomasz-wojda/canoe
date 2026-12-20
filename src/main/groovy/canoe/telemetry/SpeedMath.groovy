/*
 * File: src/main/groovy/canoe/telemetry/SpeedMath.groovy
 * Purpose: Computes post-TTFT decode throughput (tokens/second) without prompt-prefill
 *          distortion and estimates token counts transparently per REA Evidence Honesty rules.
 */
package canoe.telemetry

class SpeedMath {

    /**
     * Computes LLM decode speed (tokens/sec) over generation time after first token arrival (TTFT).
     * Falls back to total duration only when post-TTFT decode window is shorter than 250 ms or TTFT is unknown.
     * Inputs: tokensOut (Integer completion tokens), durationMs (Long total wall ms), ttftMs (Long first-token ms).
     * Output: Double rounded to 1 decimal place, or null if tokensOut or durationMs is non-positive/null.
     */
    static Double computeDecodeTps(Integer tokensOut, Long durationMs, Long ttftMs) {
        if (tokensOut == null || tokensOut <= 0 || durationMs == null || durationMs <= 0L) {
            return null
        }
        long effectiveWindowMs = durationMs
        if (ttftMs != null && ttftMs >= 0L && (durationMs - ttftMs) >= 250L) {
            effectiveWindowMs = durationMs - ttftMs
        }
        double seconds = Math.max(0.001d, effectiveWindowMs / 1000.0d)
        double rawTps = tokensOut / seconds
        // Math.round(double * 10) / 10.0 produces deterministic 1-decimal rounding
        return Math.round(rawTps * 10.0d) / 10.0d
    }

    /**
     * Estimates BPE token count from character length (~3.8 characters/token heuristic from Strata inference.mjs).
     * Inputs: text (String prompt or completion body).
     * Output: int estimated token count (0 when text is empty/null).
     */
    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0
        }
        return estimateLength(text.length())
    }

    static int estimateLength(int length) {
        return (int) Math.ceil(length / 3.8d)
    }
}
