/*
 * File: src/main/groovy/canoe/db/ChatRepository.groovy
 * Purpose: Persists and queries standalone Quick Chats (project_id IS NULL), Project Chats,
 *          ordered ChatMessage turns, FTS5 full-text search entries, and chat branches.
 */
package canoe.db

import canoe.domain.Chat
import canoe.domain.ChatMessage
import canoe.domain.Ids
import canoe.domain.Profile
import canoe.domain.Provenance
import canoe.domain.ValidationException
import groovy.sql.GroovyRowResult
import groovy.sql.Sql
import java.time.Instant

class ChatRepository {
    private final SqliteDatabase db

    /**
     * Initializes ChatRepository bound to the shared SqliteDatabase.
     * Inputs: db (SqliteDatabase instance).
     * Output: ChatRepository.
     */
    ChatRepository(SqliteDatabase db) {
        this.db = db
    }

    /**
     * Lists all Chats belonging to a Profile ordered with pinned items first and newest updates next.
     * Inputs: profileId (String), includeArchived (boolean).
     * Output: List<Chat>.
     */
    List<Chat> listByProfile(String profileId, boolean includeArchived = false) {
        return db.withSql { Sql sql ->
            String query = includeArchived
                ? 'SELECT * FROM chats WHERE profile_id = ? ORDER BY pinned DESC, updated_at DESC'
                : 'SELECT * FROM chats WHERE profile_id = ? AND archived = 0 ORDER BY pinned DESC, updated_at DESC'
            // Chat.fromRow hydrates each database row into a Chat domain object
            return sql.rows(query, [profileId]).collect { GroovyRowResult r -> Chat.fromRow(r) }
        }
    }

    List<Chat> listArchived(String profileId) {
        return db.withSql { Sql sql ->
            sql.rows('SELECT * FROM chats WHERE profile_id = ? AND archived = 1 ORDER BY updated_at DESC',
                [profileId]).collect { Chat.fromRow(it) }
        }
    }

    /**
     * Searches Chats within a Profile by title and message content using SQLite FTS5 prefix queries.
     * Inputs: profileId (String), rawQuery (String search input).
     * Output: List<Chat> matching the search query.
     */
    List<Chat> searchFts(String profileId, String rawQuery) {
        String ftsExpr = toFtsMatchExpression(rawQuery)
        if (!ftsExpr) {
            return listByProfile(profileId, false)
        }
        return db.withSql { Sql sql ->
            List<GroovyRowResult> rows = sql.rows('''
                SELECT DISTINCT c.*
                FROM chats c
                JOIN chat_search_fts f ON f.chat_id = c.id
                WHERE c.archived = 0 AND c.profile_id = ? AND f.profile_id = ? AND chat_search_fts MATCH ?
                ORDER BY c.pinned DESC, c.updated_at DESC
                LIMIT 50
            ''', [profileId, profileId, ftsExpr])
            return rows.collect { GroovyRowResult r -> Chat.fromRow(r) }
        }
    }

    /**
     * Finds a single Chat by primary key.
     * Inputs: chatId (String).
     * Output: Chat or null when absent.
     */
    Chat findById(String chatId) {
        if (!chatId) {
            return null
        }
        return db.withSql { Sql sql ->
            return Chat.fromRow(sql.firstRow('SELECT * FROM chats WHERE id = ?', [chatId]))
        }
    }

    /**
     * Lists all ChatMessage turns in chronological sequence order for a Chat.
     * Inputs: chatId (String).
     * Output: List<ChatMessage>.
     */
    List<ChatMessage> listMessages(String chatId) {
        return db.withSql { Sql sql ->
            // ChatMessage.fromRow converts each row into a typed ChatMessage domain entity
            return sql.rows('SELECT * FROM chat_messages WHERE chat_id = ? ORDER BY seq ASC', [chatId]).collect {
                GroovyRowResult r -> ChatMessage.fromRow(r)
            }
        }
    }

    /**
     * Finds a single ChatMessage by primary key.
     * Inputs: messageId (String).
     * Output: ChatMessage or null when absent.
     */
    ChatMessage findMessageById(String messageId) {
        if (!messageId) {
            return null
        }
        return db.withSql { Sql sql ->
            return ChatMessage.fromRow(sql.firstRow('SELECT * FROM chat_messages WHERE id = ?', [messageId]))
        }
    }

    /**
     * Creates a new Chat under a Profile (with projectId == null for Quick Chats or non-null for Project Chats).
     * Inputs: profileId (String), projectId (String nullable), title (String), connId (String nullable),
     *         modelId (String nullable), thinkingEffort (String).
     * Output: Newly created Chat.
     */
    Chat createChat(
        String profileId,
        String projectId = null,
        String title = 'New chat',
        String connId = null,
        String modelId = null,
        String thinkingEffort = 'auto'
    ) {
        // Ids.newId('chat') generates a unique chat_<12hex> identifier
        String id = Ids.newId('chat')
        String cleanTitle = ((title ?: 'New chat').trim() ?: 'New chat').take(200)
        String cleanProject = projectId?.trim() ?: null
        // Profile.normalizeThinking validates thinking effort tokens
        String thinking = Profile.normalizeThinking(thinkingEffort)
        String now = Instant.now().toString()

        db.withTransaction { Sql sql ->
            if (cleanProject != null) {
                GroovyRowResult proj = sql.firstRow(
                    'SELECT id FROM projects WHERE id = ? AND profile_id = ?',
                    [cleanProject, profileId]
                )
                if (proj == null) {
                    throw new ValidationException('Target project does not belong to the active profile.')
                }
            }
            sql.executeInsert('''
                INSERT INTO chats (
                    id, profile_id, project_id, title, title_custom, system_override,
                    connection_id, model_id, thinking_effort, pinned, archived,
                    total_tokens_in, total_tokens_out, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 0, '', ?, ?, ?, 0, 0, 0, 0, ?, ?)
            ''', [id, profileId, cleanProject, cleanTitle, connId ?: null, modelId ?: null, thinking, now, now])

            // Index initial chat title row in FTS5 with sentinel message_id '__title__'
            sql.executeInsert(
                'INSERT INTO chat_search_fts (chat_id, message_id, profile_id, title, content) VALUES (?, ?, ?, ?, ?)',
                [id, '__title__', profileId, cleanTitle, '']
            )
        }
        return findById(id)
    }

    /**
     * Updates per-chat model selection, thinking effort, or optional chat system override.
     * Inputs: chatId (String), connId (String nullable), modelId (String nullable),
     *         thinkingEffort (String), systemOverride (String nullable).
     * Output: Updated Chat.
     */
    Chat updatePreferences(
        String chatId,
        String connId,
        String modelId,
        String thinkingEffort,
        String systemOverride = null
    ) {
        String now = Instant.now().toString()
        String thinking = Profile.normalizeThinking(thinkingEffort)
        db.withTransaction { Sql sql ->
            if (systemOverride != null) {
                sql.executeUpdate('''
                    UPDATE chats
                    SET connection_id = ?, model_id = ?, thinking_effort = ?, system_override = ?, updated_at = ?
                    WHERE id = ?
                ''', [connId ?: null, modelId ?: null, thinking, systemOverride, now, chatId])
            } else {
                sql.executeUpdate('''
                    UPDATE chats
                    SET connection_id = ?, model_id = ?, thinking_effort = ?, updated_at = ?
                    WHERE id = ?
                ''', [connId ?: null, modelId ?: null, thinking, now, chatId])
            }
        }
        return findById(chatId)
    }

    /**
     * Appends a user turn or initial streaming assistant placeholder message to a Chat and indexes user text in FTS5.
     * Inputs: params (Map containing chatId, role, state, content, connectionId, providerName, modelId, effectivePromptDigest).
     * Output: Persisted ChatMessage.
     */
    ChatMessage appendMessage(Map params) {
        String id = db.withTransaction { Sql sql -> insertMessage(sql, params) }
        return findMessageById(id)
    }

    // A turn cannot leave a lone user message if inserting the assistant placeholder fails.
    List<ChatMessage> appendTurn(Map user, Map assistant, String openingTitle) {
        List ids = db.withTransaction { Sql sql ->
            if (openingTitle && sql.executeUpdate('UPDATE chats SET title = ? WHERE id = ? AND title_custom = 0',
                    [openingTitle, user.chatId])) {
                sql.executeUpdate('UPDATE chat_search_fts SET title = ? WHERE chat_id = ?', [openingTitle, user.chatId])
            }
            [insertMessage(sql, user), insertMessage(sql, assistant)]
        }
        return ids.collect { findMessageById(it) }
    }

    private static String insertMessage(Sql sql, Map params) {
        String chatId = params.chatId?.toString()
        // Ids.newId('msg') generates a unique msg_<12hex> identifier
        String msgId = params.id?.toString() ?: Ids.newId('msg')
        String role = (params.role ?: 'user').toString()
        String state = (params.state ?: 'done').toString()
        String content = (params.content ?: '').toString()
        String now = Instant.now().toString()

        GroovyRowResult chatRow = sql.firstRow('SELECT profile_id, title FROM chats WHERE id = ?', [chatId])
        if (chatRow == null) {
            throw new ValidationException('Chat does not exist.')
        }
        GroovyRowResult maxSeq = sql.firstRow(
            'SELECT COALESCE(MAX(seq), 0) AS max_seq FROM chat_messages WHERE chat_id = ?',
            [chatId]
        )
        int seq = ((maxSeq?.max_seq ?: 0) as int) + 1
        sql.executeInsert('''
            INSERT INTO chat_messages (
                id, chat_id, seq, role, state, content, reasoning, connection_id,
                provider_name, model_id, usage_source, effective_prompt_digest, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, '', ?, ?, ?, ?, ?, ?)
        ''', [
            msgId, chatId, seq, role, state, content,
            params.connectionId ?: null, params.providerName ?: null, params.modelId ?: null,
            Provenance.UNAVAILABLE, params.effectivePromptDigest ?: null, now
        ])
        sql.executeUpdate('UPDATE chats SET updated_at = ? WHERE id = ?', [now, chatId])

        if (!content.isEmpty()) {
            sql.executeInsert(
                'INSERT INTO chat_search_fts (chat_id, message_id, profile_id, title, content) VALUES (?, ?, ?, ?, ?)',
                [chatId, msgId, chatRow.profile_id, chatRow.title, content]
            )
        }
        return msgId
    }

    /**
     * Finalizes an assistant message after stream completion, cancellation, or error, updating FTS5 and chat token totals.
     * Inputs: messageId (String), outcome (Map with state, content, reasoning, reasoningMs, tokensIn, tokensOut,
     *         cachedTokens, usageSource, ttftMs, durationMs, decodeTps, prefillTps, finishReason, errorCode, errorMessage).
     * Output: Updated ChatMessage.
     */
    ChatMessage finalizeAssistantMessage(String messageId, Map outcome) {
        String now = Instant.now().toString()
        // Provenance.normalize guarantees canonical provenance tokens
        String usageSource = Provenance.normalize(outcome.usageSource?.toString())
        String finalContent = (outcome.content ?: '').toString()

        db.withTransaction { Sql sql ->
            GroovyRowResult msgRow = sql.firstRow('SELECT chat_id FROM chat_messages WHERE id = ?', [messageId])
            if (msgRow == null) {
                return null
            }
            String chatId = msgRow.chat_id.toString()
            GroovyRowResult chatRow = sql.firstRow('SELECT profile_id, title FROM chats WHERE id = ?', [chatId])

            sql.executeUpdate('''
                UPDATE chat_messages
                SET state = ?, content = ?, reasoning = ?, reasoning_ms = ?,
                    tokens_in = ?, tokens_out = ?, cached_tokens = ?, usage_source = ?,
                    ttft_ms = ?, duration_ms = ?, decode_tps = ?, prefill_tps = ?,
                    finish_reason = ?, error_code = ?, error_message = ?
                WHERE id = ?
            ''', [
                (outcome.state ?: 'done').toString(),
                finalContent,
                (outcome.reasoning ?: '').toString(),
                outcome.reasoningMs != null ? (outcome.reasoningMs as Integer) : null,
                outcome.tokensIn != null ? (outcome.tokensIn as Integer) : null,
                outcome.tokensOut != null ? (outcome.tokensOut as Integer) : null,
                outcome.cachedTokens != null ? (outcome.cachedTokens as Integer) : null,
                usageSource,
                outcome.ttftMs != null ? (outcome.ttftMs as Integer) : null,
                outcome.durationMs != null ? (outcome.durationMs as Integer) : null,
                outcome.decodeTps != null ? (outcome.decodeTps as Double) : null,
                outcome.prefillTps != null ? (outcome.prefillTps as Double) : null,
                outcome.finishReason?.toString(),
                outcome.errorCode?.toString(),
                outcome.errorMessage?.toString(),
                messageId
            ])

            int addIn = (usageSource == Provenance.REPORTED && outcome.tokensIn != null) ? (outcome.tokensIn as int) : 0
            int addOut = (usageSource == Provenance.REPORTED && outcome.tokensOut != null) ? (outcome.tokensOut as int) : 0
            sql.executeUpdate('''
                UPDATE chats
                SET total_tokens_in = total_tokens_in + ?,
                    total_tokens_out = total_tokens_out + ?,
                    updated_at = ?
                WHERE id = ?
            ''', [addIn, addOut, now, chatId])

            sql.execute('DELETE FROM chat_search_fts WHERE message_id = ?', [messageId])
            if (chatRow != null && !finalContent.isEmpty()) {
                sql.executeInsert(
                    'INSERT INTO chat_search_fts (chat_id, message_id, profile_id, title, content) VALUES (?, ?, ?, ?, ?)',
                    [chatId, messageId, chatRow.profile_id, chatRow.title, finalContent]
                )
            }
        }
        return findMessageById(messageId)
    }

    /**
     * Renames a Chat and refreshes its FTS5 title rows.
     * Inputs: chatId (String), newTitle (String), customFlag (boolean true when explicitly renamed by user).
     * Output: Updated Chat.
     */
    Chat renameChat(String chatId, String newTitle, boolean customFlag = true) {
        String cleanTitle = (newTitle ?: '').trim().take(200)
        if (!cleanTitle) {
            throw new ValidationException('Chat title cannot be empty.')
        }
        String now = Instant.now().toString()
        db.withTransaction { Sql sql ->
            sql.executeUpdate(
                'UPDATE chats SET title = ?, title_custom = ?, updated_at = ? WHERE id = ?',
                [cleanTitle, customFlag ? 1 : 0, now, chatId]
            )
            sql.executeUpdate('UPDATE chat_search_fts SET title = ? WHERE chat_id = ?', [cleanTitle, chatId])
        }
        return findById(chatId)
    }

    // Minimal fallback when the full message and search-index transaction rolls back.
    void markStorageError(String id, String message) {
        db.withSql { Sql sql ->
            sql.executeUpdate("UPDATE chat_messages SET state='error', finish_reason='error', error_code='storage_error', error_message=? WHERE id=? AND state='streaming'", [message, id])
        }
    }

    void setArchived(String chatId, boolean archived) {
        db.withSql { Sql sql ->
            sql.executeUpdate('UPDATE chats SET archived = ? WHERE id = ?', [archived ? 1 : 0, chatId])
        }
    }

    /**
     * Toggles the pinned status of a Chat.
     * Inputs: chatId (String), pinned (boolean).
     * Output: Updated Chat.
     */
    Chat setPinned(String chatId, boolean pinned) {
        db.withTransaction { Sql sql ->
            sql.executeUpdate('UPDATE chats SET pinned = ? WHERE id = ?', [pinned ? 1 : 0, chatId])
        }
        return findById(chatId)
    }

    /**
     * Moves a Chat between standalone Quick Chats (projectId == null) and any Project within the same Profile.
     * Inputs: chatId (String), targetProjectId (String nullable).
     * Output: Updated Chat.
     */
    Chat moveChat(String chatId, String targetProjectId) {
        String cleanTarget = targetProjectId?.trim() ?: null
        String now = Instant.now().toString()
        db.withTransaction { Sql sql ->
            GroovyRowResult chatRow = sql.firstRow('SELECT profile_id FROM chats WHERE id = ?', [chatId])
            if (chatRow == null) {
                throw new ValidationException('Chat not found.')
            }
            if (cleanTarget != null) {
                GroovyRowResult proj = sql.firstRow(
                    'SELECT id FROM projects WHERE id = ? AND profile_id = ?',
                    [cleanTarget, chatRow.profile_id]
                )
                if (proj == null) {
                    throw new ValidationException('Target project does not exist in this profile.')
                }
            }
            sql.executeUpdate('UPDATE chats SET project_id = ?, updated_at = ? WHERE id = ?', [cleanTarget, now, chatId])
        }
        return findById(chatId)
    }

    /**
     * Creates a branched copy of a Chat containing all turns up to and including upToMessageId.
     * Inputs: sourceChatId (String), upToMessageId (String).
     * Output: Newly branched Chat.
     */
    Chat branchChat(String sourceChatId, String upToMessageId) {
        Chat source = findById(sourceChatId)
        if (source == null) {
            throw new ValidationException('Source chat not found.')
        }
        List<ChatMessage> allMsgs = listMessages(sourceChatId)
        ChatMessage pivot = allMsgs.find { ChatMessage m -> m.id == upToMessageId }
        if (pivot == null) {
            throw new ValidationException('Branch target message not found in chat.')
        }

        String newChatId = Ids.newId('chat')
        String branchTitle = "${source.title} (branch)".take(200)
        String now = Instant.now().toString()

        db.withTransaction { Sql sql ->
            sql.executeInsert('''
                INSERT INTO chats (
                    id, profile_id, project_id, title, title_custom, system_override,
                    connection_id, model_id, thinking_effort, pinned, archived,
                    branched_from_chat_id, branched_from_msg_id,
                    total_tokens_in, total_tokens_out, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?, 0, 0, ?, ?, 0, 0, ?, ?)
            ''', [
                newChatId, source.profileId, source.projectId, branchTitle, source.systemOverride,
                source.connectionId, source.modelId, source.thinkingEffort,
                sourceChatId, upToMessageId, now, now
            ])
            sql.executeInsert(
                'INSERT INTO chat_search_fts (chat_id, message_id, profile_id, title, content) VALUES (?, ?, ?, ?, ?)',
                [newChatId, '__title__', source.profileId, branchTitle, '']
            )

            List<ChatMessage> copied = allMsgs.findAll { ChatMessage m -> m.seq <= pivot.seq }
            copied.eachWithIndex { ChatMessage m, int idx ->
                String copyMsgId = Ids.newId('msg')
                sql.executeInsert('''
                    INSERT INTO chat_messages (
                        id, chat_id, seq, role, state, content, reasoning, reasoning_ms,
                        connection_id, provider_name, model_id, tokens_in, tokens_out, cached_tokens,
                        usage_source, ttft_ms, duration_ms, decode_tps, prefill_tps,
                        finish_reason, created_at
                    ) VALUES (?, ?, ?, ?, 'done', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ''', [
                    copyMsgId, newChatId, idx + 1, m.role, m.content, m.reasoning, m.reasoningMs,
                    m.connectionId, m.providerName, m.modelId, m.tokensIn, m.tokensOut, m.cachedTokens,
                    m.usageSource, m.ttftMs, m.durationMs, m.decodeTps, m.prefillTps,
                    m.finishReason, m.createdAt
                ])
                if (m.content) {
                    sql.executeInsert(
                        'INSERT INTO chat_search_fts (chat_id, message_id, profile_id, title, content) VALUES (?, ?, ?, ?, ?)',
                        [newChatId, copyMsgId, source.profileId, branchTitle, m.content]
                    )
                }
            }
        }
        return findById(newChatId)
    }

    /**
     * Deletes a Chat, its messages (via FK CASCADE), and its FTS5 entries.
     * Inputs: chatId (String).
     * Output: void.
     */
    void deleteChat(String chatId) {
        db.withTransaction { Sql sql ->
            sql.execute('DELETE FROM chat_search_fts WHERE chat_id = ?', [chatId])
            sql.execute('DELETE FROM chats WHERE id = ?', [chatId])
        }
    }

    /**
     * Sanitizes free-text user search input into safe FTS5 prefix-quoted terms ('"term1"* AND "term2"*').
     * Inputs: rawQuery (String).
     * Output: FTS5 query String, or empty string when query contains no alphanumeric tokens.
     */
    static String toFtsMatchExpression(String rawQuery) {
        List<String> terms = ((rawQuery ?: '').toLowerCase(Locale.ROOT).findAll(/[\p{L}\p{N}_]{1,64}/))
            .unique()
            .take(12)
        if (terms.isEmpty()) {
            return ''
        }
        return terms.collect { String t -> "\"${t.replace('"', '')}\"*" }.join(' AND ')
    }
}
