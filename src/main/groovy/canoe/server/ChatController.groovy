/*
 * File: src/main/groovy/canoe/server/ChatController.groovy
 * Purpose: Exposes HTTP routes for Standalone Quick Chats and Project Chats: creation,
 *          FTS5 full-text search, conversation stage loading, streaming turn submission,
 *          instant Stop cancellation, renaming, pinning, scope moves, branching,
 *          Markdown/JSON export, and deletion.
 */
package canoe.server

import canoe.domain.Chat
import canoe.domain.ChatMessage
import canoe.domain.Profile
import canoe.domain.ValidationException
import canoe.service.ChatService
import canoe.views.ChatViews
import canoe.views.LayoutViews
import io.javalin.Javalin
import io.javalin.http.Context

class ChatController {
    private final ChatService chatService
    private final PageController pageController

    /**
     * Constructs ChatController over ChatService, and PageController.
     * Inputs: chatService (ChatService), pageController (PageController).
     * Output: ChatController instance.
     */
    ChatController(
        ChatService chatService,
        PageController pageController
    ) {
        this.chatService = chatService
        this.pageController = pageController
    }

    /**
     * Registers all /chats/* HTTP routes onto Javalin.
     * Inputs: app (Javalin server).
     * Output: void.
     */
    void register(Javalin app) {
        // Register static '/chats/search' before parameterized '/chats/{chatId}'
        app.post('/chats') { Context ctx -> handleCreateChat(ctx) }
        app.get('/chats/search') { Context ctx -> handleSearchChats(ctx) }
        app.get('/chats/archived') { Context ctx ->
            Profile active = ProfileSession.active(ctx)
            SecurityGuards.sendHtml(ctx, ChatViews.archivedList(chatService.archivedChats(active.id)))
        }
        app.post('/chats/{chatId}/archive') { Context ctx ->
            Profile active = ProfileSession.active(ctx)
            Chat chat = requireOwnedChat(active, ctx.pathParam('chatId'))
            String value = ctx.formParam('archived')
            if (!(value in ['0', '1'])) throw new ValidationException('Choose archive or restore.')
            boolean archive = value == '1'
            chatService.setArchived(chat.id, archive)
            String selected = archive ? null : chat.id
            ctx.header('HX-Push-Url', archive ? '/chat' : '/chat?chatId=' + chat.id)
            pageController.broadcastSidebar(active, selected)
            SecurityGuards.sendHtml(ctx, pageController.renderChatTabFragment(active, selected))
        }
        // Recover a final SSE update missed before the browser installed its swap targets.
        app.get('/chats/{chatId}/messages/{messageId}') { Context ctx ->
            Chat chat = requireOwnedChat(ProfileSession.active(ctx), ctx.pathParam('chatId'))
            ChatMessage msg = chatService.findMessage(chat.id, ctx.pathParam('messageId'))
            if (msg.state == 'streaming' && !msg.content && !msg.reasoning) {
                ctx.status(204)
            } else {
                SecurityGuards.sendHtml(ctx, ChatViews.messageArticle(msg, msg.state == "streaming"))
            }
        }
        app.get('/chats/{chatId}') { Context ctx -> handleGetChat(ctx) }
        app.post('/chats/{chatId}/messages') { Context ctx -> handlePostMessage(ctx) }
        app.post('/chats/{chatId}/stop') { Context ctx -> handleStopChat(ctx) }
        app.post('/chats/{chatId}/rename') { Context ctx -> handleRenameChat(ctx) }
        app.post('/chats/{chatId}/pin') { Context ctx -> handlePinChat(ctx) }
        app.post('/chats/{chatId}/move') { Context ctx -> handleMoveChat(ctx) }
        app.post('/chats/{chatId}/branch') { Context ctx -> handleBranchChat(ctx) }
        app.get('/chats/{chatId}/export') { Context ctx -> handleExportChat(ctx) }
        app.post('/chats/{chatId}/delete') { Context ctx -> handleDeleteChat(ctx) }
    }

    /**
     * Creates a new Quick Chat (projectId blank/null) or Project Chat within the active Profile.
     * Inputs: ctx (Javalin Context with optional formParam 'projectId').
     * Output: void.
     */
    void handleCreateChat(Context ctx) {
        // ProfileSession.active returns the currently active Profile
        Profile active = ProfileSession.active(ctx)
        String projectId = ctx.formParam('projectId')?.trim() ?: null
        // ChatService.createChat validates profile/project ownership and inserts the chat row
        Chat created = chatService.createChat(active.id, projectId)
        ctx.header('HX-Push-Url', "/chat?chatId=${created.id}")
        // PageController.broadcastSidebar updates #sidebar-chats across connected tabs
        pageController.broadcastSidebar(active, created.id)
        // SecurityGuards.sendHtml returns the newly created conversation stage
        SecurityGuards.sendHtml(ctx, pageController.renderChatStage(active, created))
    }

    /**
     * Searches conversations in the active Profile via SQLite FTS5 and returns the filtered sidebar HTML.
     * Inputs: ctx (Javalin Context with queryParam 'q').
     * Output: void.
     */
    void handleSearchChats(Context ctx) {
        Profile active = ProfileSession.active(ctx)
        String query = ctx.queryParam('q') ?: ''
        // ChatService.searchChats runs prefix-quoted FTS5 matching restricted to active.id
        List<Chat> matched = chatService.searchChats(active.id, query)
        // PageController.listProjectsForProfile fetches active projects for the profile
        List projects = pageController.listProjectsForProfile(active.id)
        // ChatViews.sidebarLists renders Quick Chats and Projects lists for matched conversations
        SecurityGuards.sendHtml(ctx, ChatViews.sidebarLists(active, projects, matched, null))
    }

    /**
     * Loads the full #chat-stage (header, Effective System Prompt Inspector, transcript, composer) for one Chat.
     * Inputs: ctx (Javalin Context with pathParam 'chatId').
     * Output: void.
     */
    void handleGetChat(Context ctx) {
        Profile active = ProfileSession.active(ctx)
        Chat chat = requireOwnedChat(active, ctx.pathParam('chatId'))
        SecurityGuards.sendHtml(ctx, pageController.renderChatStage(active, chat))
    }

    /**
     * Appends a user prompt and launches asynchronous virtual-thread streaming, immediately returning
     * the user message bubble and streaming assistant placeholder card.
     * Inputs: ctx (Javalin Context with pathParam 'chatId' and formParams 'content', 'modelRef', 'thinkingEffort').
     * Output: void.
     */
    void handlePostMessage(Context ctx) {
        Profile active = ProfileSession.active(ctx)
        Chat chat = requireOwnedChat(active, ctx.pathParam('chatId'))

        // ChatService.submitTurn persists turns and spawns the virtual-thread SSE streaming worker
        Map<String, Object> turn = chatService.submitTurn(
            chat.id,
            ctx.formParam('content'),
            ctx.formParam('modelRef'),
            ctx.formParam('thinkingEffort'),
            { ChatMessage m -> ChatViews.assistantBodyHtml(m) },
            { ChatMessage m, boolean streaming -> ChatViews.assistantMetaHtml(m, streaming) },
            { -> pageController.broadcastChromeAndDashboard(active, chat.id) }
        )

        ChatMessage userMsg = (ChatMessage) turn.userMessage
        ChatMessage assistantMsg = (ChatMessage) turn.assistantMessage
        // ChatViews.messageArticle renders both bubbles for immediate beforeend append in #chat-transcript
        String html = ChatViews.messageArticle(userMsg, false) + ChatViews.messageArticle(assistantMsg, true)
        SecurityGuards.sendHtml(ctx, html)
    }

    /**
     * Signals immediate cancellation of an active streaming turn in chatId.
     * Inputs: ctx (Javalin Context with pathParam 'chatId').
     * Output: void.
     */
    void handleStopChat(Context ctx) {
        Profile active = ProfileSession.active(ctx)
        Chat chat = requireOwnedChat(active, ctx.pathParam('chatId'))
        // Stop cancels pending HTTP work and closes a response already being read.
        boolean stopped = chatService.stopTurn(chat.id)
        String msg = stopped ? 'Generation stopped.' : 'No active generation to stop.'
        String noticeHtml = LayoutViews.notice(true, msg, stopped ? 'is-warning' : 'is-link')
        SecurityGuards.sendHtml(ctx, noticeHtml)
    }

    /**
     * Renames a conversation and broadcasts the updated sidebar list.
     * Inputs: ctx (Javalin Context with pathParam 'chatId' and formParam 'title').
     * Output: void.
     */
    void handleRenameChat(Context ctx) {
        Profile active = ProfileSession.active(ctx)
        Chat chat = requireOwnedChat(active, ctx.pathParam('chatId'))
        // ChatService.renameChat updates SQLite and FTS5 title rows
        Chat updated = chatService.renameChat(chat.id, ctx.formParam('title'))
        pageController.broadcastSidebar(active, updated.id)
        SecurityGuards.sendHtml(ctx, pageController.renderChatStage(active, updated))
    }

    /**
     * Pins or unpins a conversation and returns the updated #sidebar-chats fragment.
     * Inputs: ctx (Javalin Context with pathParam 'chatId' and formParam 'pinned').
     * Output: void.
     */
    void handlePinChat(Context ctx) {
        Profile active = ProfileSession.active(ctx)
        Chat chat = requireOwnedChat(active, ctx.pathParam('chatId'))
        boolean pinned = (ctx.formParam('pinned') == '1' || ctx.formParam('pinned') == 'true')
        // ChatService.pinChat toggles chats.pinned
        Chat updated = chatService.pinChat(chat.id, pinned)
        String sidebarHtml = pageController.renderSidebarForActiveProfile(active, updated.id)
        pageController.broadcastSidebar(active, updated.id)
        SecurityGuards.sendHtml(ctx, sidebarHtml)
    }

    /**
     * Moves a conversation between Quick Chats (blank projectId) and a Project within the active Profile,
     * refreshing its Effective System Prompt Inspector immediately.
     * Inputs: ctx (Javalin Context with pathParam 'chatId' and formParam 'projectId').
     * Output: void.
     */
    void handleMoveChat(Context ctx) {
        Profile active = ProfileSession.active(ctx)
        Chat chat = requireOwnedChat(active, ctx.pathParam('chatId'))
        String targetProjectId = ctx.formParam('projectId')?.trim() ?: null
        // ChatService.moveChat validates target project ownership and updates chats.project_id
        Chat moved = chatService.moveChat(chat.id, targetProjectId)
        pageController.broadcastSidebar(active, moved.id)
        pageController.broadcastNotice(ctx,
            true,
            moved.isQuickChat() ? 'Moved conversation to Quick Chats.' : 'Moved conversation into project.'
        )
        SecurityGuards.sendHtml(ctx, pageController.renderChatStage(active, moved))
    }

    /**
     * Branches a conversation up to a chosen messageId and focuses the new branched Chat.
     * Inputs: ctx (Javalin Context with pathParam 'chatId' and formParam 'messageId').
     * Output: void.
     */
    void handleBranchChat(Context ctx) {
        Profile active = ProfileSession.active(ctx)
        Chat chat = requireOwnedChat(active, ctx.pathParam('chatId'))
        String messageId = ctx.formParam('messageId')?.trim()
        // ChatService.branchChat copies history turns <= pivot seq into a new Chat
        Chat branched = chatService.branchChat(chat.id, messageId)
        ctx.header('HX-Push-Url', "/chat?chatId=${branched.id}")
        pageController.broadcastSidebar(active, branched.id)
        pageController.broadcastNotice(ctx, true, "Created branched chat '${branched.title}'.")
        SecurityGuards.sendHtml(ctx, pageController.renderChatStage(active, branched))
    }

    /**
     * Exports a conversation transcript as an attachment in Markdown ('md') or JSON ('json') format.
     * Inputs: ctx (Javalin Context with pathParam 'chatId' and queryParam 'format').
     * Output: void.
     */
    void handleExportChat(Context ctx) {
        Profile active = ProfileSession.active(ctx)
        Chat chat = requireOwnedChat(active, ctx.pathParam('chatId'))
        String fmt = (ctx.queryParam('format') ?: 'md').trim().toLowerCase(Locale.ROOT)
        if (fmt == 'json') {
            // ChatService.exportJson builds a secret-free formatted JSON export
            String json = chatService.exportJson(chat.id)
            ctx.header('Content-Disposition', "attachment; filename=\"${chat.id}.json\"")
            ctx.contentType('application/json; charset=utf-8').result(json)
        } else {
            // ChatService.exportMarkdown builds a secret-free Markdown transcript
            String md = chatService.exportMarkdown(chat.id)
            ctx.header('Content-Disposition', "attachment; filename=\"${chat.id}.md\"")
            ctx.contentType('text/markdown; charset=utf-8').result(md)
        }
    }

    /**
     * Deletes a conversation and returns the refreshed Chat workspace view.
     * Inputs: ctx (Javalin Context with pathParam 'chatId').
     * Output: void.
     */
    void handleDeleteChat(Context ctx) {
        Profile active = ProfileSession.active(ctx)
        Chat chat = requireOwnedChat(active, ctx.pathParam('chatId'))
        // ChatService.deleteChat cancels active streams and removes chat + FTS5 rows
        chatService.deleteChat(chat.id)
        pageController.broadcastSidebar(active, null)
        pageController.broadcastNotice(ctx, true, "Deleted conversation '${chat.title}'.")
        SecurityGuards.sendHtml(ctx, pageController.renderChatTabFragment(active, null))
    }

    /**
     * Loads chatId and verifies it belongs to the currently active Profile.
     * Inputs: active (Profile), chatId (String).
     * Output: Verified Chat; throws ValidationException when missing or owned by another Profile.
     */
    private Chat requireOwnedChat(Profile active, String chatId) {
        Chat chat = chatService.findChat(chatId)
        if (chat == null || chat.profileId != active?.id) {
            throw new ValidationException('Conversation not found in active profile.')
        }
        return chat
    }
}
