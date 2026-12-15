/*
 * File: src/main/groovy/canoe/secrets/Redactor.groovy
 * Purpose: Scrubs exact stored secret values and common credential header/token patterns
 *          from log entries, audit trails, and diagnostic error strings.
 */
package canoe.secrets

class Redactor {
    private static final java.util.regex.Pattern BEARER_PATTERN = ~/(?i)(Bearer\s+)[A-Za-z0-9._~+\/=-]{6,}/
    private static final java.util.regex.Pattern HEADER_KEY_PATTERN = ~/(?i)((?:x-api-key|api[_-]?key|authorization)\s*[:=]\s*["']?)[A-Za-z0-9._~+\/=-]{6,}/
    private static final java.util.regex.Pattern VENDOR_KEY_PATTERN = ~/\b(sk-[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,})\b/

    /**
     * Redacts both exact known secret values and recognizable credential patterns from arbitrary text.
     * Inputs: text (String diagnostic or log message), knownSecrets (Collection<String> raw secrets from SecretVault).
     * Output: Sanitized String with every secret replaced by '[REDACTED]'.
     */
    static String redact(String text, Collection<String> knownSecrets = []) {
        if (text == null || text.isEmpty()) {
            return ''
        }
        String clean = text
        if (knownSecrets != null) {
            for (String secret : knownSecrets) {
                // Only replace non-trivial secret strings (>= 4 chars) to avoid corrupting ordinary words
                if (secret != null && secret.length() >= 4) {
                    clean = clean.replace(secret, '[REDACTED]')
                }
            }
        }
        clean = BEARER_PATTERN.matcher(clean).replaceAll('$1[REDACTED]')
        clean = HEADER_KEY_PATTERN.matcher(clean).replaceAll('$1[REDACTED]')
        clean = VENDOR_KEY_PATTERN.matcher(clean).replaceAll('[REDACTED]')
        return clean
    }
}
