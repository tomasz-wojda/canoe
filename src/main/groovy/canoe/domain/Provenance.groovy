/*
 * File: src/main/groovy/canoe/domain/Provenance.groovy
 * Purpose: Defines the REA (Reverse Engineer Anything) evidence-honesty classification
 *          constants and display labels for all telemetry, hardware, and token metrics.
 */
package canoe.domain

class Provenance {
    static final String MEASURED = 'measured'
    static final String REPORTED = 'reported'
    static final String ESTIMATED = 'estimated'
    static final String UNAVAILABLE = 'unavailable'

    static final Set<String> ALL = [MEASURED, REPORTED, ESTIMATED, UNAVAILABLE].asImmutable() as Set<String>

    /**
     * Normalizes an arbitrary provenance string into one of the four closed REA provenance constants.
     * Inputs: candidate (String raw source tag).
     * Output: Canonical provenance constant; defaults to UNAVAILABLE if unrecognized.
     */
    static String normalize(String candidate) {
        String key = (candidate ?: '').trim().toLowerCase(Locale.ROOT)
        return ALL.contains(key) ? key : UNAVAILABLE
    }

    /**
     * Maps a canonical provenance value to its concise human-readable UI badge label.
     * Inputs: provenance (String provenance value).
     * Output: Capitalized English badge text ('Measured', 'Reported', 'Estimated', or 'Unavailable').
     */
    static String badgeLabel(String provenance) {
        switch (normalize(provenance)) {
            case MEASURED: return 'Measured'
            case REPORTED: return 'Reported'
            case ESTIMATED: return 'Estimated'
            default: return 'Unavailable'
        }
    }

    /**
     * Maps a canonical provenance value to its semantic CSS tone suffix for accessible badge coloring.
     * Inputs: provenance (String provenance value).
     * Output: String CSS class modifier ('ok', 'warn', or 'muted').
     */
    static String cssTone(String provenance) {
        switch (normalize(provenance)) {
            case MEASURED:
            case REPORTED:
                return 'ok'
            case ESTIMATED:
                return 'warn'
            default:
                return 'muted'
        }
    }
}
