/*
 * File: src/main/groovy/canoe/domain/Chat.groovy
 * Purpose: Represents a conversation thread belonging to a Profile, operating either as
 *          a Project-scoped chat (projectId != null) or a standalone Quick Chat (projectId == null).
 */
package canoe.domain

class Chat {
    String id
    String profileId
    String projectId
    String title
    boolean titleCustom = false
    String systemOverride = ''
    String connectionId
    String modelId
    String thinkingEffort = 'auto'
    boolean pinned = false
    boolean archived = false
    String branchedFromChatId
    String branchedFromMsgId
    int totalTokensIn = 0
    int totalTokensOut = 0
    String createdAt
    String updatedAt

    /**
     * Hydrates a Chat domain entity from a SQLite row Map.
     * Inputs: row (Map of column names to SQLite values).
     * Output: Populated Chat instance, or null if row is null.
     */
    static Chat fromRow(Map row) {
        if (row == null) {
            return null
        }
        return new Chat(
            id: row.id?.toString(),
            profileId: row.profile_id?.toString(),
            projectId: row.project_id?.toString(),
            title: (row.title ?: 'New chat').toString(),
            titleCustom: ((row.title_custom ?: 0) as int) == 1,
            systemOverride: (row.system_override ?: '').toString(),
            connectionId: row.connection_id?.toString(),
            modelId: row.model_id?.toString(),
            // Profile.normalizeThinking(String) validates thinking effort against ['off','auto','low','medium','high']
            thinkingEffort: Profile.normalizeThinking(row.thinking_effort?.toString()),
            pinned: ((row.pinned ?: 0) as int) == 1,
            archived: ((row.archived ?: 0) as int) == 1,
            branchedFromChatId: row.branched_from_chat_id?.toString(),
            branchedFromMsgId: row.branched_from_msg_id?.toString(),
            totalTokensIn: (row.total_tokens_in ?: 0) as int,
            totalTokensOut: (row.total_tokens_out ?: 0) as int,
            createdAt: row.created_at?.toString(),
            updatedAt: row.updated_at?.toString()
        )
    }

    /**
     * Determines whether this conversation is a standalone Quick Chat outside of any Project.
     * Inputs: none.
     * Output: boolean true when projectId is null or blank.
     */
    boolean isQuickChat() {
        return projectId == null || projectId.trim().isEmpty()
    }

    /**
     * Formats the explicit per-chat model selection reference ('<connectionId>::<modelId>').
     * Inputs: none.
     * Output: String model reference token, or empty string when inheriting Project/Profile defaults.
     */
    String modelRef() {
        return (connectionId && modelId) ? "${connectionId}::${modelId}" : ''
    }
}
