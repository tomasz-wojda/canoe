/*
 * File: src/main/groovy/canoe/ste/SteChecker.groovy
 * Purpose: Evaluates project documentation summaries against ASD-STE100 Simplified Technical
 *          English heuristics (sentence length, passive voice, non-technical -ing words, and
 *          long words >= 14 characters) and generates the 'Remaining 20%' disclosure candidate list.
 */
package canoe.ste

class SteChecker {
    static final int DESCRIPTIVE_WORD_LIMIT = 25
    static final int LONG_WORD_THRESHOLD = 14

    private static final java.util.regex.Pattern PASSIVE_PATTERN =
        ~/(?i)\b(is|are|was|were|be|been|being)\s+([a-z]{3,}(?:ed|en|wn|lt|pt))\b/

    private static final Set<String> APPROVED_ING_TERMS = [
        'remaining', 'streaming', 'reasoning', 'thinking', 'sampling', 'warning', 'string', 'using'
    ].asImmutable() as Set<String>

    /**
     * Evaluates an English summary text and computes its STE percentage and non-STE word categories.
     * Inputs: rawText (String summary paragraph).
     * Output: Map with text (String), ste_percent (int), total_sentences (int), violations (int), remaining (String).
     */
    static Map<String, Object> check(String rawText) {
        String cleaned = (rawText ?: '').trim()
        if (cleaned.isEmpty()) {
            return [text: '', ste_percent: 100, total_sentences: 0, violations: 0, remaining: 'none']
        }

        // Strip inline backtick code spans before lexical inspection
        String withoutCode = cleaned.replaceAll(/`[^`]+`/, 'CODE')
        List<String> sentences = splitSentences(withoutCode)
        if (sentences.isEmpty()) {
            return [text: cleaned, ste_percent: 100, total_sentences: 0, violations: 0, remaining: 'none']
        }

        int passingSentences = 0
        Set<String> longWords = new LinkedHashSet<>()
        Set<String> ingWords = new LinkedHashSet<>()
        int overLengthCount = 0
        int passiveCount = 0

        for (String sentence : sentences) {
            List<String> words = sentence.findAll(/[A-Za-z][A-Za-z0-9_-]*/)
            boolean ok = true

            if (words.size() > DESCRIPTIVE_WORD_LIMIT) {
                ok = false
                overLengthCount++
            }
            if (PASSIVE_PATTERN.matcher(sentence).find()) {
                ok = false
                passiveCount++
            }
            for (String w : words) {
                String lower = w.toLowerCase(Locale.ROOT)
                if (lower.length() >= LONG_WORD_THRESHOLD && lower != 'code') {
                    longWords << lower
                }
                if (lower.endsWith('ing') && lower.length() > 5 && !APPROVED_ING_TERMS.contains(lower)) {
                    ingWords << lower
                    ok = false
                }
            }
            if (ok) {
                passingSentences++
            }
        }

        int pct = (int) Math.round((passingSentences * 100.0d) / sentences.size())
        List<String> remainingParts = []
        if (!longWords.isEmpty()) {
            remainingParts << "long/domain words (${longWords.take(8).join(', ')})"
        }
        if (!ingWords.isEmpty()) {
            remainingParts << "-ing forms (${ingWords.take(6).join(', ')})"
        }
        if (passiveCount > 0) {
            remainingParts << "${passiveCount} passive clause(s)"
        }
        if (overLengthCount > 0) {
            remainingParts << "${overLengthCount} sentence(s) over ${DESCRIPTIVE_WORD_LIMIT} words"
        }

        return [
            text: cleaned,
            ste_percent: pct,
            total_sentences: sentences.size(),
            violations: sentences.size() - passingSentences,
            remaining: remainingParts.isEmpty() ? 'technical names only' : remainingParts.join('; ')
        ]
    }

    /**
     * Splits prose text into individual trimmed sentences on '.', '!', or '?' boundaries.
     * Inputs: text (String).
     * Output: List<String> non-empty sentences.
     */
    static List<String> splitSentences(String text) {
        if (!text) {
            return []
        }
        return text.split(/(?<=[.!?])\s+/)
            .collect { it.trim() }
            .findAll { !it.isEmpty() }
    }
}
