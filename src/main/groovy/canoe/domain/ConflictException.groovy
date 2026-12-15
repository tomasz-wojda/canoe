/*
 * File: src/main/groovy/canoe/domain/ConflictException.groovy
 * Purpose: Signals an optimistic-concurrency revision mismatch (HTTP 409) or single-flight
 *          resource contention so callers never silently overwrite newer state.
 */
package canoe.domain

class ConflictException extends RuntimeException {

    /**
     * Creates a ConflictException with a user-actionable conflict explanation.
     * Inputs: message (String plain-language conflict reason).
     * Output: Initialized ConflictException.
     */
    ConflictException(String message) {
        super(message)
    }
}
