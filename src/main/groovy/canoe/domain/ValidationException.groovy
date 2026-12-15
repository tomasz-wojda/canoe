/*
 * File: src/main/groovy/canoe/domain/ValidationException.groovy
 * Purpose: Signals an input boundary validation failure (HTTP 400) when user-supplied
 *          parameters violate domain constraints.
 */
package canoe.domain

class ValidationException extends RuntimeException {

    /**
     * Creates a ValidationException carrying a clear validation message safe for UI display.
     * Inputs: message (String plain-language validation error).
     * Output: Initialized ValidationException.
     */
    ValidationException(String message) {
        super(message)
    }
}
