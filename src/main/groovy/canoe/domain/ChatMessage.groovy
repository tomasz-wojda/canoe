/*
 * File: src/main/groovy/canoe/domain/ChatMessage.groovy
 * Purpose: Represents a single user or assistant turn within a Chat, storing raw Markdown,
 *          extracted thinking/reasoning trace, model provenance, and measured latency/throughput.
 */
package canoe.domain

class ChatMessage {
    String id
    String chatId
    int seq
    String role
    String state = 'done'
    String content = ''
    String reasoning = ''
    Integer reasoningMs
    String connectionId
    String providerName
    String modelId
    Integer tokensIn
    Integer tokensOut
    Integer cachedTokens
    String usageSource = Provenance.UNAVAILABLE
    Integer ttftMs
    Integer durationMs
    Double decodeTps
    Double prefillTps
    String finishReason
    String errorCode
    String errorMessage
    String effectivePromptDigest
    String createdAt

    /**
     * Hydrates a ChatMessage domain object from a SQLite row Map.
     * Inputs: row (Map of column names to SQLite values).
     * Output: Populated ChatMessage instance, or null if row is null.
     */
    static ChatMessage fromRow(Map row) {
        if (row == null) {
            return null
        }
        return new ChatMessage(
            id: row.id?.toString(),
            chatId: row.chat_id?.toString(),
            seq: (row.seq ?: 1) as int,
            role: (row.role ?: 'user').toString(),
            state: (row.state ?: 'done').toString(),
            content: (row.content ?: '').toString(),
            reasoning: (row.reasoning ?: '').toString(),
            reasoningMs: row.reasoning_ms != null ? (row.reasoning_ms as int) : null,
            connectionId: row.connection_id?.toString(),
            providerName: row.provider_name?.toString(),
            modelId: row.model_id?.toString(),
            tokensIn: row.tokens_in != null ? (row.tokens_in as int) : null,
            tokensOut: row.tokens_out != null ? (row.tokens_out as int) : null,
            cachedTokens: row.cached_tokens != null ? (row.cached_tokens as int) : null,
            // Provenance.normalize(String) maps raw provenance strings into canonical REA provenance constants
            usageSource: Provenance.normalize(row.usage_source?.toString()),
            ttftMs: row.ttft_ms != null ? (row.ttft_ms as int) : null,
            durationMs: row.duration_ms != null ? (row.duration_ms as int) : null,
            decodeTps: row.decode_tps != null ? (row.decode_tps as double) : null,
            prefillTps: row.prefill_tps != null ? (row.prefill_tps as double) : null,
            finishReason: row.finish_reason?.toString(),
            errorCode: row.error_code?.toString(),
            errorMessage: row.error_message?.toString(),
            effectivePromptDigest: row.effective_prompt_digest?.toString(),
            createdAt: row.created_at?.toString()
        )
    }

    /**
     * Indicates whether this turn carries a non-empty thinking/reasoning trace.
     * Inputs: none.
     * Output: boolean true if reasoning text is non-blank.
     */
    boolean hasReasoning() {
        return reasoning != null && !reasoning.trim().isEmpty()
    }
}
