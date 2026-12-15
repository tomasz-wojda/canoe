/*
 * File: src/main/groovy/canoe/domain/LlmStreamFrame.groovy
 * Purpose: Normalized immutable streaming event emitted by all three outbound LLM protocol
 *          adapters ('openai-chat', 'openai-responses', 'anthropic') to application services.
 */
package canoe.domain

class LlmStreamFrame {
    static final String START = 'start'
    static final String REASONING = 'reasoning'
    static final String DELTA = 'delta'
    static final String USAGE = 'usage'
    static final String DONE = 'done'
    static final String ERROR = 'error'

    String kind
    String text = ''
    Integer tokensIn
    Integer tokensOut
    Integer cachedTokens
    Double prefillTps
    Double decodeTps
    String finishReason
    String errorCode
    String errorMessage

    /**
     * Factory helper creating a text or reasoning token-delta frame.
     * Inputs: kind (String REASONING or DELTA), text (String incremental chunk).
     * Output: LlmStreamFrame carrying the chunk.
     */
    static LlmStreamFrame textFrame(String kind, String text) {
        return new LlmStreamFrame(kind: kind, text: text ?: '')
    }

    /**
     * Factory helper creating a sanitized error frame.
     * Inputs: errorCode (String classified error code), errorMessage (String safe user message).
     * Output: LlmStreamFrame with kind ERROR.
     */
    static LlmStreamFrame errorFrame(String errorCode, String errorMessage) {
        return new LlmStreamFrame(
            kind: ERROR,
            finishReason: 'error',
            errorCode: errorCode ?: 'upstream_error',
            errorMessage: errorMessage ?: 'The model endpoint failed to complete the request.'
        )
    }
}
