/*
 * File: src/main/groovy/canoe/service/ChatService.groovy
 * Purpose: Orchestrates standalone Quick Chats (project_id IS NULL) and Project Chats,
 *          4-tier model inheritance resolution, Effective System Prompt assembly,
 *          virtual-thread LLM streaming with 50 ms SSE coalescing, instant Stop
 *          cancellation, FTS5 search, chat branching, and secret-free Markdown/JSON exports.
 */
package canoe.service

import canoe.db.AuditRepository
import canoe.db.ChatRepository
import canoe.db.MetaPromptRepository
import canoe.db.ProfileRepository
import canoe.db.ProjectRepository
import canoe.db.TelemetryRepository
import canoe.domain.Chat
import canoe.domain.ChatMessage
import canoe.domain.ConflictException
import canoe.domain.LlmStreamFrame
import canoe.domain.MetaPrompt
import canoe.domain.Profile
import canoe.domain.Project
import canoe.domain.Provenance
import canoe.domain.ProviderConnection
import canoe.domain.ValidationException
import canoe.events.EventHub
import canoe.events.StreamCoalescer
import canoe.providers.LlmHttpClient
import canoe.providers.ProviderGateway
import canoe.secrets.Redactor
import canoe.secrets.SecretVault
import canoe.telemetry.SpeedMath
import canoe.telemetry.TelemetryCollector
import groovy.json.JsonOutput
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import canoe.providers.StreamControl

class ChatService {
    private final ProfileRepository profileRepo
    private final ProjectRepository projectRepo
    private final MetaPromptRepository metaPromptRepo
    private final ChatRepository chatRepo
    private final ProviderService providerService
    private final LmStudioLifecycleService lmStudioService
    private final SecretVault secretVault
    private final ProviderGateway gateway
    private final TelemetryRepository telemetryRepo
    private final TelemetryCollector telemetryCollector
    private final EventHub eventHub
    private final AuditRepository auditRepo

    private final ConcurrentHashMap<String, StreamControl> turns = new ConcurrentHashMap<>()
    // A client may mount its SSE targets after the first token or reconnect mid-turn.
    private final ConcurrentHashMap<String, Closure<ChatMessage>> liveMessages = new ConcurrentHashMap<>()
    private final Set<String> deleting = ConcurrentHashMap.newKeySet()
    private volatile boolean closing

    private void release(String id, StreamControl turn) {
        synchronized (turn) {
            if (turn.finished.count == 0L) return
            liveMessages.remove(id)
            turns.remove(id, turn)
            turn.finished.countDown()
        }
    }

    void shutdown() {
        closing = true
        List<StreamControl> pending = new ArrayList<>(turns.values())
        pending.each { it.cancel() }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        for (StreamControl turn : pending) {
            turn.finished.await(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
        }
    }

    /**
     * Constructs ChatService wiring repositories, gateway, telemetry, and SSE EventHub.
     * Inputs: repositories and infrastructure collaborators.
     * Output: ChatService.
     */
    ChatService(
        ProfileRepository profileRepo,
        ProjectRepository projectRepo,
        MetaPromptRepository metaPromptRepo,
        ChatRepository chatRepo,
        ProviderService providerService,
        LmStudioLifecycleService lmStudioService,
        SecretVault secretVault,
        ProviderGateway gateway,
        TelemetryRepository telemetryRepo,
        TelemetryCollector telemetryCollector,
        EventHub eventHub,
        AuditRepository auditRepo
    ) {
        this.profileRepo = profileRepo
        this.projectRepo = projectRepo
        this.metaPromptRepo = metaPromptRepo
        this.chatRepo = chatRepo
        this.providerService = providerService
        this.lmStudioService = lmStudioService
        this.secretVault = secretVault
        this.gateway = gateway
        this.telemetryRepo = telemetryRepo
        this.telemetryCollector = telemetryCollector
        this.eventHub = eventHub
        this.auditRepo = auditRepo
    }

    /**
     * Lists archived Chats for a Profile.
     * Inputs: profileId (String).
     * Output: List<Chat>.
     */
    List<Chat> archivedChats(String profileId) {
        return chatRepo.listArchived(profileId)
    }

    void setArchived(String chatId, boolean archived) {
        StreamControl reservation = new StreamControl()
        if (turns.putIfAbsent(chatId, reservation) != null) {
            throw new ConflictException('Stop generation before archiving.')
        }
        try {
            if (deleting.contains(chatId)) throw new ConflictException('Conversation is closing.')
            chatRepo.setArchived(chatId, archived)
        } finally {
            release(chatId, reservation)
        }
        auditRepo?.append('chat.archive', chatId, true, archived ? 'Archived chat' : 'Restored chat')
    }

    ChatMessage findMessage(String chatId, String messageId) {
        ChatMessage message = chatRepo.findMessageById(messageId)
        if (!message || message.chatId != chatId) throw new ValidationException('Message not found.')
        if (message.state == 'streaming' && !isStreaming(chatId)) {
            ChatMessage latest = chatRepo.findMessageById(messageId)
            if (!latest) throw new ValidationException('Message no longer exists.')
            if (latest.state == 'streaming') {
                latest.state = 'error'
                latest.errorMessage = 'Generation ended without a saved result.'
            }
            return latest
        }
        return withLatestContent(message)
    }

    private ChatMessage withLatestContent(ChatMessage message) {
        if (message.state != 'streaming') return message
        ChatMessage live = liveMessages.get(message.chatId)?.call()
        return live?.id == message.id ? live : message
    }

    List<Chat> listChats(String profileId) {
        return chatRepo.listByProfile(profileId, false)
    }

    /**
     * Searches Chats within a Profile via SQLite FTS5.
     * Inputs: profileId (String), query (String).
     * Output: List<Chat>.
     */
    List<Chat> searchChats(String profileId, String query) {
        return chatRepo.searchFts(profileId, query)
    }

    /**
     * Finds a single Chat by ID.
     * Inputs: chatId (String).
     * Output: Chat or null.
     */
    Chat findChat(String chatId) {
        return chatRepo.findById(chatId)
    }

    /**
     * Lists chronological ChatMessage turns for a Chat.
     * Inputs: chatId (String).
     * Output: List<ChatMessage>.
     */
    List<ChatMessage> listMessages(String chatId) {
        return chatRepo.listMessages(chatId).collect { withLatestContent(it) }
    }

    /**
     * Checks whether a streaming generation is currently running in chatId.
     * Inputs: chatId (String).
     * Output: boolean.
     */
    boolean isStreaming(String chatId) {
        return chatId != null && turns.containsKey(chatId)
    }

    /**
     * Creates a standalone Quick Chat (projectId == null) or a Project Chat inside a Profile.
     * Inputs: profileId (String), projectId (String nullable).
     * Output: Created Chat.
     */
    Chat createChat(String profileId, String projectId = null) {
        Profile prof = profileRepo.findById(profileId)
        if (prof == null) {
            throw new ValidationException('Active profile not found.')
        }
        String cleanProj = projectId?.trim() ?: null
        Chat created = chatRepo.createChat(
            profileId,
            cleanProj,
            'New chat',
            null,
            null,
            prof.defaultThinking ?: 'auto'
        )
        auditRepo?.append('chat.create', created.id, true, cleanProj ? "Project chat in ${cleanProj}" : 'Standalone quick chat')
        return created
    }

    /**
     * Renames an existing Chat with user-specified title and logs an audit entry.
     * Inputs: chatId (String), newTitle (String).
     * Output: Updated Chat.
     */
    Chat renameChat(String chatId, String newTitle) {
        // ChatRepository.renameChat updates chats.title and chat_search_fts.title atomically
        Chat updated = chatRepo.renameChat(chatId, newTitle, true)
        auditRepo?.append('chat.rename', chatId, true, "Renamed chat to '${updated?.title}'")
        return updated
    }

    /**
     * Updates the pinned state of a Chat and logs an audit entry.
     * Inputs: chatId (String), pinned (boolean).
     * Output: Updated Chat.
     */
    Chat pinChat(String chatId, boolean pinned) {
        // ChatRepository.setPinned updates chats.pinned
        Chat updated = chatRepo.setPinned(chatId, pinned)
        auditRepo?.append('chat.pin', chatId, true, "Pinned=${pinned}")
        return updated
    }

    /**
     * Moves a Chat between Quick Chats (projectId == null) and a Project within the same Profile.
     * Inputs: chatId (String), targetProjectId (String nullable).
     * Output: Updated Chat.
     */
    Chat moveChat(String chatId, String targetProjectId) {
        // ChatRepository.moveChat validates same-profile project ownership and updates chats.project_id
        Chat updated = chatRepo.moveChat(chatId, targetProjectId)
        auditRepo?.append('chat.move', chatId, true, "Moved chat to ${targetProjectId ?: 'Quick Chats'}")
        return updated
    }

    /**
     * Creates a new branched Chat copying turns up to and including upToMessageId.
     * Inputs: sourceChatId (String), upToMessageId (String).
     * Output: Newly created branched Chat.
     */
    Chat branchChat(String sourceChatId, String upToMessageId) {
        // ChatRepository.branchChat duplicates messages up to pivot seq into a new Chat
        Chat branched = chatRepo.branchChat(sourceChatId, upToMessageId)
        auditRepo?.append('chat.branch', branched.id, true, "Branched from ${sourceChatId} at ${upToMessageId}")
        return branched
    }

    /**
     * Cancels any active streaming turn on chatId, deletes the Chat and its FTS5 entries, and logs an audit record.
     * Inputs: chatId (String).
     * Output: void.
     */
    void deleteChat(String chatId) {
        if (!deleting.add(chatId)) throw new ConflictException('Deletion already in progress.')
        try {
            stopTurn(chatId)
            if (!awaitTurnCompletion(chatId)) throw new ConflictException('Wait for cancellation before deleting.')
            chatRepo.deleteChat(chatId)
        } finally {
            deleting.remove(chatId)
        }
        auditRepo?.append('chat.delete', chatId, true, 'Deleted chat')
    }

    /**
     * Resolves the effective (ProviderConnection, modelId, contextMax) tuple for a Chat turn
     * using the first configured selection. A stale selection blocks sending.
     * Inputs: profile (Profile), project (Project nullable), chat (Chat), overrideModelRef (String nullable).
     * Output: Map with connection (ProviderConnection), modelId (String), contextMax (Integer nullable), modelRef (String).
     */
    Map<String, Object> resolveModelTarget(
        Profile profile,
        Project project,
        Chat chat,
        String overrideModelRef = null
    ) {
        String ref = overrideModelRef?.trim() ?: chat?.modelRef()
        if (!ref && project?.connectionId) ref = project.connectionId + '::' + project.modelId
        if (!ref && profile?.defaultConnectionId) ref = profile.defaultConnectionId + '::' + profile.defaultModelId
        if (!ref) return [:]

        Map selected = ProfileService.parseModelRef(ref)
        ProviderConnection conn = providerService.findConnection(selected.connectionId)
        if (!conn?.enabled) return [:]
        List<Map> loaded = (lmStudioService?.currentState()?.loadedModels as List<Map>) ?: []
        Map option = ProviderService.modelsForConnections([conn], loaded).find { it.ref == ref }
        if (!option) return [:]
        return [connection: conn, modelId: option.modelId, contextMax: option.contextMax, modelRef: ref]
    }

    /**
     * Computes the Effective System Prompt inspection map for a Chat.
     * Inputs: chat (Chat).
     * Output: Map from PromptAssembler.assemble.
     */
    Map<String, Object> inspectEffectivePrompt(Chat chat) {
        if (chat == null) {
            return [systemPrompt: '', layers: [], layerCount: 0, byteCount: 0, estimatedTokens: 0, digest: null, provenance: Provenance.ESTIMATED]
        }
        Profile profile = profileRepo.findById(chat.profileId)
        Project project = (!chat.isQuickChat() && chat.projectId) ? projectRepo.findById(chat.projectId) : null
        List<MetaPrompt> mps = project != null ? metaPromptRepo.listByProject(project.id) : []
        // PromptAssembler.assemble produces ordered layers without mutating state
        return PromptAssembler.assemble(profile, project, mps, chat)
    }

    /**
     * Submits a user message and launches an asynchronous virtual-thread streaming turn.
     * Inputs: chatId (String), rawUserContent (String), modelRefOverride (String nullable),
     *         thinkingOverride (String nullable), renderBodyHtml (Closure<String> accepting ChatMessage),
     *         renderMetaHtml (Closure<String> accepting ChatMessage, boolean streaming),
     *         onChromeRefresh (Closure<Void> pushing top-status / sidebar / dashboard SSE updates).
     * Output: Map with chat (Chat), userMessage (ChatMessage), assistantMessage (ChatMessage).
     */
    Map<String, Object> submitTurn(
        String chatId,
        String rawUserContent,
        String modelRefOverride,
        String thinkingOverride,
        Closure<String> renderBodyHtml,
        Closure<String> renderMetaHtml,
        Closure<Void> onChromeRefresh
    ) {
        String userText = (rawUserContent ?: '').replace('\r\n', '\n').trim()
        if (userText.isEmpty()) {
            throw new ValidationException('Enter a message to send.')
        }

        StreamControl abortFlag = new StreamControl()
        if (turns.putIfAbsent(chatId, abortFlag) != null) {
            throw new ConflictException('This conversation is already streaming a response. Wait or click Stop first.')
        }
        try {
            if (closing || deleting.contains(chatId)) throw new ConflictException('Conversation is closing.')
            Chat chat = chatRepo.findById(chatId)
            if (!chat) throw new ValidationException('Conversation not found.')
            if (chat.archived) throw new ConflictException('Restore this conversation before sending.')
            Profile profile = profileRepo.findById(chat.profileId)
            Project project = (!chat.isQuickChat() && chat.projectId) ? projectRepo.findById(chat.projectId) : null
            List<MetaPrompt> metaPrompts = project != null ? metaPromptRepo.listByProject(project.id) : []

            Map target = resolveModelTarget(profile, project, chat, modelRefOverride)
            ProviderConnection conn = (ProviderConnection) target.connection
            if (conn == null) {
                throw new ValidationException('Select an available model before sending. No message was sent.')
            }
            // Snapshot the matching credential before writing the turn or starting a worker.
            String apiKey = secretVault.getKey(conn.credentialRef)
            if (conn.credentialRef && !apiKey && (conn.apiKeySet || conn.credentialRef != conn.id)) {
                throw new ValidationException('Provider credentials changed. Reload the model settings before sending.')
            }
            String modelId = target.modelId.toString()
            Integer contextMax = target.contextMax as Integer
            String thinking = thinkingOverride ? Profile.normalizeThinking(thinkingOverride) : chat.thinkingEffort

            // Persist per-chat model/thinking selection if explicitly picked
            if (modelRefOverride?.trim() || thinkingOverride?.trim()) {
                Map parsedOverride = ProfileService.parseModelRef(modelRefOverride)
                chat = chatRepo.updatePreferences(
                    chatId,
                    parsedOverride.connectionId ?: chat.connectionId,
                    parsedOverride.modelId ?: chat.modelId,
                    thinking
                )
            }

            // Auto-derive concise chat title on first user prompt when chat still carries default title
            List<ChatMessage> priorMessages = chatRepo.listMessages(chatId)
            String openingTitle = !chat.titleCustom && priorMessages.isEmpty() ? deriveTitleFromPrompt(userText) : null

            Map promptPack = PromptAssembler.assemble(profile, project, metaPrompts, chat)
            List<ChatMessage> pair = chatRepo.appendTurn([
                chatId: chatId,
                role: 'user',
                state: 'done',
                content: userText,
                effectivePromptDigest: promptPack.digest
            ], [
                chatId: chatId,
                role: 'assistant',
                state: 'streaming',
                content: '',
                connectionId: conn.id,
                providerName: conn.name,
                modelId: modelId,
                effectivePromptDigest: promptPack.digest
            ], openingTitle)
            if (openingTitle) chat.title = openingTitle

            ChatMessage userMsg = pair[0]
            ChatMessage assistantMsg = pair[1]
            List<Map<String, String>> wireHistory = priorMessages
                .findAll { ChatMessage m -> m.state in ['done', 'cancelled'] && m.content }
                .collect { ChatMessage m -> [role: m.role, content: m.content] }

            String reqTelemetryId
            try {
                reqTelemetryId = telemetryRepo.recordStart([
                    profileId: chat.profileId, projectId: chat.projectId, chatId: chatId,
                    connectionId: conn.id, providerName: conn.name, protocol: conn.protocol, modelId: modelId
                ])
            } catch (Exception ignored) {
                System.err.println('Canoe could not start request telemetry.')
            }
            telemetryCollector?.forProfile(chat.profileId)?.onTurnStarted(conn.name, modelId, contextMax)
            refreshSafely(onChromeRefresh)

            Thread.startVirtualThread {
                try {
                    runStreamingWorker(
                        chat, project, conn, apiKey, modelId, contextMax, thinking,
                        promptPack.systemPrompt.toString(), wireHistory, userText,
                        assistantMsg, reqTelemetryId, abortFlag,
                        renderBodyHtml, renderMetaHtml, onChromeRefresh
                    )
                } finally {
                    release(chatId, abortFlag)
                }
            }

            return [
                chat: chat,
                userMessage: userMsg,
                assistantMessage: assistantMsg
            ]
        } catch (Throwable setupError) {
            release(chatId, abortFlag)
            throw setupError
        }
    }

    /**
     * Signals an active streaming generation in chatId to abort immediately.
     * Inputs: chatId (String).
     * Output: boolean true if an active stream was signalled; false if idle.
     */
    boolean stopTurn(String chatId) {
        if (chatId && turns.get(chatId)?.cancel()) {
            auditRepo?.append('chat.stop', chatId, true, 'User requested stream cancellation')
            return true
        }
        return false
    }

    /**
     * Waits up to timeoutMs for an active turn in chatId to finish (used by deterministic integration tests).
     * Inputs: chatId (String), timeoutMs (long).
     * Output: boolean true if finished within timeoutMs.
     */
    boolean awaitTurnCompletion(String chatId, long timeoutMs = 5000L) {
        StreamControl turn = chatId ? turns.get(chatId) : null
        return turn == null || turn.finished.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private static void refreshSafely(Closure refresh) {
        try {
            refresh?.call()
        } catch (Exception ignored) {
            System.err.println('Canoe could not refresh the workspace.')
        }
    }

    /**
     * Exports a Chat transcript and metadata as a clean Markdown document containing zero API secrets.
     * Inputs: chatId (String).
     * Output: UTF-8 Markdown String.
     */
    String exportMarkdown(String chatId) {
        Chat chat = chatRepo.findById(chatId)
        if (chat == null) {
            throw new ValidationException('Chat not found.')
        }
        List<ChatMessage> msgs = chatRepo.listMessages(chatId)
        Map promptPack = inspectEffectivePrompt(chat)
        StringBuilder md = new StringBuilder()
        md << "# ${chat.title}\n\n"
        md << "- **Chat ID**: `${chat.id}`\n"
        md << "- **Scope**: ${chat.isQuickChat() ? 'Quick Chat (Standalone)' : 'Project ' + chat.projectId}\n"
        md << "- **Active Prompt Layers**: ${promptPack.layerCount} (~${promptPack.estimatedTokens} est. tokens)\n\n---\n\n"

        for (ChatMessage m : msgs) {
            String header = m.role == 'user'
                ? "## User (${m.createdAt ?: ''})"
                : "## Assistant · ${m.providerName ?: 'LLM'} / ${m.modelId ?: ''} (${m.createdAt ?: ''})"
            md << "${header}\n\n"
            if (m.hasReasoning()) {
                md << "<details><summary>Reasoning${m.reasoningMs ? ' (' + m.reasoningMs + ' ms)' : ''}</summary>\n\n"
                md << "${m.reasoning}\n\n</details>\n\n"
            }
            md << "${m.content}\n\n"
            if (m.role == 'assistant') {
                md << "_Tokens in: ${m.tokensIn != null ? m.tokensIn : 'unavailable'} | Tokens out: ${m.tokensOut != null ? m.tokensOut : 'unavailable'} (${m.usageSource}) | TTFT: ${m.ttftMs != null ? m.ttftMs + ' ms' : 'n/a'} | Decode: ${m.decodeTps != null ? m.decodeTps + ' tok/s' : 'n/a'}_\n\n"
            }
        }
        return md.toString()
    }

    /**
     * Exports a Chat transcript and effective prompt layer metadata as formatted JSON containing zero API secrets.
     * Inputs: chatId (String).
     * Output: UTF-8 JSON String.
     */
    String exportJson(String chatId) {
        Chat chat = chatRepo.findById(chatId)
        if (chat == null) {
            throw new ValidationException('Chat not found.')
        }
        List<ChatMessage> msgs = chatRepo.listMessages(chatId)
        Map promptPack = inspectEffectivePrompt(chat)
        Map payload = [
            schemaVersion: 1,
            chat: [
                id: chat.id,
                title: chat.title,
                profileId: chat.profileId,
                projectId: chat.projectId,
                quickChat: chat.isQuickChat(),
                createdAt: chat.createdAt,
                updatedAt: chat.updatedAt
            ],
            effectivePromptLayers: promptPack.layers,
            messages: msgs.collect { ChatMessage m ->
                [
                    id: m.id,
                    seq: m.seq,
                    role: m.role,
                    state: m.state,
                    content: m.content,
                    reasoning: m.reasoning,
                    reasoningMs: m.reasoningMs,
                    providerName: m.providerName,
                    modelId: m.modelId,
                    tokensIn: m.tokensIn,
                    tokensOut: m.tokensOut,
                    usageSource: m.usageSource,
                    ttftMs: m.ttftMs,
                    durationMs: m.durationMs,
                    decodeTps: m.decodeTps,
                    finishReason: m.finishReason,
                    createdAt: m.createdAt
                ]
            }
        ]
        return JsonOutput.prettyPrint(JsonOutput.toJson(payload)) + '\n'
    }

    /**
     * Executes the upstream streaming loop on a virtual thread, coalescing SSE updates and persisting outcomes.
     */
    private void runStreamingWorker(
        Chat chat,
        Project project,
        ProviderConnection conn,
        String apiKey,
        String modelId,
        Integer contextMax,
        String thinking,
        String systemPrompt,
        List<Map<String, String>> wireHistory,
        String userText,
        ChatMessage assistantPlaceholder,
        String reqTelemetryId,
        StreamControl abortFlag,
        Closure<String> renderBodyHtml,
        Closure<String> renderMetaHtml,
        Closure<Void> onChromeRefresh
    ) {
        long startedAt = System.currentTimeMillis()
        Long firstTokenAt = null
        Long reasoningStartedAt = null
        Integer reasoningDurationMs = null

        StringBuilder reasoningBuf = new StringBuilder()
        StringBuilder contentBuf = new StringBuilder()
        Integer reportedIn = null
        Integer reportedOut = null
        Integer cachedTokens = null
        Double reportedPrefillTps = null
        Double reportedDecodeTps = null
        String finishReason = 'stop'
        String finalState = 'done'
        String errorCode = null
        String errorMessage = null

        liveMessages.put(chat.id, { ->
            synchronized (assistantPlaceholder) {
                ChatMessage copy = new ChatMessage(id: assistantPlaceholder.id, chatId: chat.id,
                    role: 'assistant', state: 'streaming', providerName: conn.name, modelId: modelId,
                    createdAt: assistantPlaceholder.createdAt, ttftMs: assistantPlaceholder.ttftMs,
                    reasoningMs: assistantPlaceholder.reasoningMs,
                    content: contentBuf.toString(), reasoning: reasoningBuf.toString())
                return copy
            }
        })
        StreamCoalescer coalescer = new StreamCoalescer(eventHub, chat.profileId, assistantPlaceholder.id)

        try {
            Map reqPayload = [
                modelId: modelId,
                systemPrompt: systemPrompt,
                history: wireHistory,
                userMessage: userText,
                temperature: project?.temperature,
                topP: project?.topP,
                maxOutputTokens: project?.maxOutputTokens,
                thinkingEffort: thinking
            ]

            // ProviderGateway.streamChat streams LlmStreamFrame deltas over JDK HttpClient
            gateway.streamChat(conn, apiKey, reqPayload, abortFlag) { LlmStreamFrame frame ->
                long now = System.currentTimeMillis()
                if (frame.kind in [LlmStreamFrame.REASONING, LlmStreamFrame.DELTA] &&
                        contentBuf.length() + reasoningBuf.length() + frame.text.length() > 4 * 1024 * 1024) {
                    throw new IOException('The model response exceeded the 4 million character limit.')
                }
                if (frame.kind == LlmStreamFrame.REASONING) {
                    if (firstTokenAt == null) firstTokenAt = now
                    if (reasoningStartedAt == null) reasoningStartedAt = now
                    synchronized (assistantPlaceholder) { reasoningBuf << frame.text }
                    telemetryCollector?.forProfile(chat.profileId)?.onTurnProgress('thinking', null, Provenance.ESTIMATED)
                } else if (frame.kind == LlmStreamFrame.DELTA) {
                    if (firstTokenAt == null) firstTokenAt = now
                    if (reasoningStartedAt != null && reasoningDurationMs == null) {
                        reasoningDurationMs = (int) (now - reasoningStartedAt)
                    }
                    synchronized (assistantPlaceholder) { contentBuf << frame.text }

                    int estOut = SpeedMath.estimateLength(reasoningBuf.length() + contentBuf.length())
                    Double liveTps = SpeedMath.computeDecodeTps(estOut, now - startedAt, firstTokenAt - startedAt)
                    telemetryCollector?.forProfile(chat.profileId)?.onTurnProgress('generating', liveTps, Provenance.ESTIMATED)
                } else if (frame.kind == LlmStreamFrame.DONE) {
                    reportedIn = frame.tokensIn ?: reportedIn
                    reportedOut = frame.tokensOut ?: reportedOut
                    cachedTokens = frame.cachedTokens ?: cachedTokens
                    reportedPrefillTps = frame.prefillTps ?: reportedPrefillTps
                    reportedDecodeTps = frame.decodeTps ?: reportedDecodeTps
                    finishReason = frame.finishReason ?: 'stop'
                }

                if (frame.kind in [LlmStreamFrame.REASONING, LlmStreamFrame.DELTA]) {
                    assistantPlaceholder.reasoningMs = reasoningDurationMs
                    if (firstTokenAt != null) {
                        assistantPlaceholder.ttftMs = (int) (firstTokenAt - startedAt)
                    }
                    coalescer.offerBody {
                        assistantPlaceholder.content = contentBuf.toString()
                        assistantPlaceholder.reasoning = reasoningBuf.toString()
                        renderBodyHtml.call(assistantPlaceholder)
                    }
                    coalescer.offerMeta { renderMetaHtml.call(assistantPlaceholder, true) }
                }
            }

            if (abortFlag.get() || finishReason == 'cancelled') {
                finalState = 'cancelled'
                finishReason = 'cancelled'
            }
        } catch (LlmHttpClient.ProviderHttpException httpErr) {
            finalState = 'error'
            finishReason = 'error'
            errorCode = httpErr.errorCode
            errorMessage = Redactor.redact(httpErr.message, secretVault.allSecretsForRedaction())
        } catch (Exception err) {
            finalState = abortFlag.get() ? 'cancelled' : 'error'
            finishReason = finalState
            if (finalState == 'error') {
                errorCode = 'stream_error'
                errorMessage = Redactor.redact(err.message ?: 'Stream interrupted.', secretVault.allSecretsForRedaction())
            }
        } finally {
            if (abortFlag.seal()) {
                finalState = finishReason = 'cancelled'
                errorCode = errorMessage = null
            }
            long finishedAt = System.currentTimeMillis()
            long durationMs = Math.max(1L, finishedAt - startedAt)
            Integer ttftMs = firstTokenAt != null ? (int) (firstTokenAt - startedAt) : null
            if (reasoningStartedAt != null && reasoningDurationMs == null) {
                reasoningDurationMs = (int) (finishedAt - reasoningStartedAt)
            }

            String usageSource
            Integer finalTokensOut = reportedOut
            if (reportedIn != null && reportedOut != null) {
                usageSource = Provenance.REPORTED
            } else if (contentBuf.length() > 0 || reasoningBuf.length() > 0) {
                usageSource = Provenance.ESTIMATED
                if (finalTokensOut == null) {
                    finalTokensOut = SpeedMath.estimateTokens(reasoningBuf.toString() + contentBuf.toString())
                }
            } else {
                usageSource = Provenance.UNAVAILABLE
            }

            Double decodeTps = reportedDecodeTps ?: SpeedMath.computeDecodeTps(finalTokensOut, durationMs, ttftMs != null ? ttftMs.longValue() : null)

            Map outcome = [
                state: finalState,
                content: contentBuf.toString(),
                reasoning: reasoningBuf.toString(),
                reasoningMs: reasoningDurationMs,
                tokensIn: reportedIn,
                tokensOut: finalTokensOut,
                cachedTokens: cachedTokens,
                usageSource: usageSource,
                ttftMs: ttftMs,
                durationMs: (int) durationMs,
                decodeTps: decodeTps,
                prefillTps: reportedPrefillTps,
                finishReason: finishReason,
                errorCode: errorCode,
                errorMessage: errorMessage,
                contextMax: contextMax
            ]

            ChatMessage savedMsg
            try {
                savedMsg = chatRepo.finalizeAssistantMessage(assistantPlaceholder.id, outcome)
            } catch (Exception ignored) {
                outcome.state = outcome.finishReason = 'error'
                outcome.errorCode = 'storage_error'
                outcome.errorMessage = 'Could not save this response. Copy any text you need before reloading.'
                assistantPlaceholder.content = outcome.content
                assistantPlaceholder.reasoning = outcome.reasoning
                assistantPlaceholder.state = 'error'
                assistantPlaceholder.errorMessage = outcome.errorMessage
                savedMsg = assistantPlaceholder
                try {
                    chatRepo.markStorageError(assistantPlaceholder.id, outcome.errorMessage)
                } catch (Exception unavailable) {
                    System.err.println('Canoe could not persist the failed response status.')
                }
            } finally {
                try {
                    if (reqTelemetryId) telemetryRepo.recordFinish(reqTelemetryId, outcome)
                } catch (Exception ignored) {
                    System.err.println('Canoe could not finalize request telemetry.')
                } finally {
                    telemetryCollector?.forProfile(chat.profileId)?.onTurnFinished(outcome)
                }
            }
            // The browser can submit again as soon as it sees the final frame.
            // Retire this turn first. The worker's outer finally is the failure fallback.
            release(chat.id, abortFlag)
            if (savedMsg != null) {
                coalescer.flushFinal(renderBodyHtml.call(savedMsg), renderMetaHtml.call(savedMsg, false))
            }
            refreshSafely(onChromeRefresh)
        }
    }

    /**
     * Derives a clean single-line chat title (up to 64 characters) from the user's opening prompt.
     * Inputs: prompt (String).
     * Output: String title.
     */
    static String deriveTitleFromPrompt(String prompt) {
        String firstLine = ((prompt ?: '').split(/\r?\n/)[0] ?: '').replaceAll(/\s+/, ' ').trim()
        if (!firstLine) {
            return 'New chat'
        }
        return firstLine.length() > 64 ? (firstLine.substring(0, 63) + '…') : firstLine
    }
}
