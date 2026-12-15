/*
 * File: src/main/groovy/canoe/lmstudio/LoadReviewStore.groovy
 * Purpose: Stores ephemeral 90-second single-use review receipts created by 'lms load --estimate-only'
 *          so 'Launch Model' verifies reviewed preconditions before allocating GPU/RAM memory.
 */
package canoe.lmstudio

import canoe.domain.ConflictException
import canoe.domain.Ids
import java.util.concurrent.ConcurrentHashMap

class LoadReviewStore {
    static final long TTL_MILLIS = 90_000L

    private final ConcurrentHashMap<String, Map<String, Object>> reviews = new ConcurrentHashMap<>()

    /**
     * Creates and stores a 90-second single-use review receipt binding launch parameters and estimate output.
     * Inputs: params (Map launch options), estimateText (String output from --estimate-only), nowMillis (long).
     * Output: Map review receipt containing reviewId, signature, estimateText, and expiresAtMillis.
     */
    Map<String, Object> createReview(Map params, String estimateText, long nowMillis = System.currentTimeMillis()) {
        pruneExpired(nowMillis)
        // Ids.newId('rev') generates a unique rev_<12hex> token
        String reviewId = Ids.newId('rev')
        String sig = signatureOf(params)
        Map<String, Object> receipt = [
            reviewId: reviewId,
            signature: sig,
            params: new LinkedHashMap(params ?: [:]),
            estimateText: estimateText ?: '',
            createdAtMillis: nowMillis,
            expiresAtMillis: nowMillis + TTL_MILLIS
        ]
        reviews.put(reviewId, receipt)
        return receipt
    }

    /**
     * Atomically consumes and validates a single-use review receipt against the submitted launch parameters.
     * Inputs: reviewId (String), submittedParams (Map), nowMillis (long).
     * Output: Consumed review Map; throws ConflictException if missing, expired, already used, or parameter-mismatched.
     */
    Map<String, Object> consumeReview(String reviewId, Map submittedParams, long nowMillis = System.currentTimeMillis()) {
        pruneExpired(nowMillis)
        if (!reviewId) {
            throw new ConflictException('Run Estimate Resources first or confirm direct model launch.')
        }
        Map<String, Object> receipt = reviews.remove(reviewId)
        if (receipt == null) {
            throw new ConflictException('The load estimate expired or was already used. Run Estimate Resources again.')
        }
        if ((receipt.expiresAtMillis as long) < nowMillis) {
            throw new ConflictException('The 90-second load review expired. Run Estimate Resources again.')
        }
        if (receipt.signature != signatureOf(submittedParams)) {
            throw new ConflictException('Launch parameters changed after resource estimation. Run Estimate Resources again.')
        }
        return receipt
    }

    /**
     * Computes a canonical signature string over all resource-affecting model launch parameters.
     * Inputs: params (Map).
     * Output: Deterministic String key.
     */
    static String signatureOf(Map params) {
        Map p = params ?: [:]
        return [
            (p.modelKey ?: '').toString().trim(),
            (p.contextLength ?: '').toString().trim(),
            (p.gpuOffload ?: 'auto').toString().trim().toLowerCase(Locale.ROOT),
            (p.parallel ?: '').toString().trim(),
            (p.ttlSeconds ?: '').toString().trim(),
            (Boolean.TRUE == p.speculativeDraftMtp || p.speculativeDraftMtp?.toString() == '1') ? 'mtp1' : 'mtp0',
            (Boolean.TRUE == p.replaceLoaded || p.replaceLoaded?.toString() == '1') ? 'rep1' : 'rep0',
            (p.identifier ?: '').toString().trim()
        ].join('|')
    }

    /**
     * Evicts expired review entries from the concurrent map.
     * Inputs: nowMillis (long).
     * Output: void.
     */
    void pruneExpired(long nowMillis = System.currentTimeMillis()) {
        reviews.entrySet().removeIf { Map.Entry<String, Map<String, Object>> entry ->
            (entry.value.expiresAtMillis as long) < nowMillis
        }
    }
}
