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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

    private final ConcurrentHashMap<String, AtomicBoolean> activeAborts = new ConcurrentHashMap<>()
    private final ConcurrentHashMap<String, CountDownLatch> activeLatches = new ConcurrentHashMap<>()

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
     * Lists non-archived Chats for a Profile.
     * Inputs: profileId (String).
     * Output: List<Chat>.
     */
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
        return chatRepo.listMessages(chatId)
    }

    /**
     * Checks whether a streaming generation is currently running in chatId.
     * Inputs: chatId (String).
     * Output: boolean.
     */
    boolean isStreaming(String chatId) {
        return chatId != null && activeAborts.containsKey(chatId)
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
        stopTurn(chatId)
        // ChatRepository.deleteChat removes FTS5 rows and cascades chat_messages deletion
        chatRepo.deleteChat(chatId)
        auditRepo?.append('chat.delete', chatId, true, 'Deleted chat')
    }

    /**
     * Resolves the effective (ProviderConnection, modelId, contextMax) tuple for a Chat turn
     * using the 4-tier hierarchy: (1) explicit turn/chat override -> (2) Project override ->
     * (3) Profile default -> (4) first loaded LM Studio model or first enabled model.
     * Inputs: profile (Profile), project (Project nullable), chat (Chat), overrideModelRef (String nullable).
     * Output: Map with connection (ProviderConnection), modelId (String), contextMax (Integer nullable), modelRef (String).
     */
    Map<String, Object> resolveModelTarget(
        Profile profile,
        Project project,
        Chat chat,
        String overrideModelRef = null
    ) {
        List<Map> loadedLms = (lmStudioService?.currentState()?.loadedModels as List<Map>) ?: []
        // ProviderService.listSelectableModels aggregates all enabled local & cloud models
        List<Map<String, Object>> selectable = providerService.listSelectableModels(loadedLms)

        List<Map<String, String>> candidates = []
        if (overrideModelRef?.trim()) {
            // ProfileService.parseModelRef splits '<connId>::<modelId>'
            candidates << ProfileService.parseModelRef(overrideModelRef)
        }
        if (chat?.connectionId && chat?.modelId) {
            candidates << [connectionId: chat.connectionId, modelId: chat.modelId]
        }
        if (project?.connectionId && project?.modelId) {
            candidates << [connectionId: project.connectionId, modelId: project.modelId]
        }
        if (profile?.defaultConnectionId && profile?.defaultModelId) {
            candidates << [connectionId: profile.defaultConnectionId, modelId: profile.defaultModelId]
        }

        for (Map<String, String> c : candidates) {
            if (!c.connectionId || !c.modelId) {
                continue
            }
            ProviderConnection conn = providerService.findConnection(c.connectionId)
            if (conn != null && conn.enabled) {
                Map opt = selectable.find { it.connectionId == conn.id && it.modelId == c.modelId }
                return [
                    connection: conn,
                    modelId: c.modelId,
                    contextMax: opt?.contextMax as Integer,
                    modelRef: "${conn.id}::${c.modelId}"
                ]
            }
        }

        if (!selectable.isEmpty()) {
            Map first = selectable[0]
            ProviderConnection conn = providerService.findConnection(first.connectionId.toString())
            if (conn != null) {
                return [
                    connection: conn,
                    modelId: first.modelId.toString(),
                    contextMax: first.contextMax as Integer,
                    modelRef: first.ref.toString()
                ]
            }
        }

        // Ultimate fallback: seeded LM Studio local connection with placeholder 'local' model ID
        ProviderConnection lmsConn = providerService.findConnection('conn_lmstudio')
        return [
            connection: lmsConn,
            modelId: 'local',
            contextMax: null,
            modelRef: lmsConn ? "${lmsConn.id}::local" : ''
        ]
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
        Chat chat = chatRepo.findById(chatId)
        if (chat == null) {
            throw new ValidationException('Conversation not found.')
        }
        String userText = (rawUserContent ?: '').replace('\r\n', '\n').trim()
        if (userText.isEmpty()) {
            throw new ValidationException('Enter a message to send.')
        }

        AtomicBoolean abortFlag = new AtomicBoolean(false)
        if (activeAborts.putIfAbsent(chatId, abortFlag) != null) {
            throw new ConflictException('This conversation is already streaming a response. Wait or click Stop first.')
        }
        CountDownLatch doneLatch = new CountDownLatch(1)
        activeLatches.put(chatId, doneLatch)

        try {
            Profile profile = profileRepo.findById(chat.profileId)
            Project project = (!chat.isQuickChat() && chat.projectId) ? projectRepo.findById(chat.projectId) : null
            List<MetaPrompt> metaPrompts = project != null ? metaPromptRepo.listByProject(project.id) : []

            Map target = resolveModelTarget(profile, project, chat, modelRefOverride)
            ProviderConnection conn = (ProviderConnection) target.connection
            if (conn == null) {
                throw new ValidationException('No model provider connection is configured.')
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
            if (!chat.titleCustom && priorMessages.isEmpty()) {
                String derivedTitle = deriveTitleFromPrompt(userText)
                chat = chatRepo.renameChat(chatId, derivedTitle, false)
            }

            Map promptPack = PromptAssembler.assemble(profile, project, metaPrompts, chat)
            ChatMessage userMsg = chatRepo.appendMessage([
                chatId: chatId,
                role: 'user',
                state: 'done',
                content: userText,
                effectivePromptDigest: promptPack.digest
            ])
            ChatMessage assistantMsg = chatRepo.appendMessage([
                chatId: chatId,
                role: 'assistant',
                state: 'streaming',
                content: '',
                connectionId: conn.id,
                providerName: conn.name,
                modelId: modelId,
                effectivePromptDigest: promptPack.digest
            ])

            List<Map<String, String>> wireHistory = priorMessages
                .findAll { ChatMessage m -> m.state in ['done', 'cancelled'] && m.content }
                .collect { ChatMessage m -> [role: m.role, content: m.content] }

            String reqTelemetryId = telemetryRepo.recordStart([
                profileId: chat.profileId,
                projectId: chat.projectId,
                chatId: chatId,
                connectionId: conn.id,
                providerName: conn.name,
                protocol: conn.protocol,
                modelId: modelId
            ])
            telemetryCollector?.onTurnStarted(conn.name, modelId, contextMax)
            onChromeRefresh?.call()

            // Launch non-blocking JDK virtual thread for upstream SSE consumption
            Thread.startVirtualThread {
                runStreamingWorker(
                    chat, project, conn, modelId, contextMax, thinking,
                    promptPack.systemPrompt.toString(), wireHistory, userText,
                    assistantMsg, reqTelemetryId, abortFlag, doneLatch,
                    renderBodyHtml, renderMetaHtml, onChromeRefresh
                )
            }

            return [
                chat: chat,
                userMessage: userMsg,
                assistantMessage: assistantMsg
            ]
        } catch (Throwable setupError) {
            activeAborts.remove(chatId, abortFlag)
            doneLatch.countDown()
            activeLatches.remove(chatId, doneLatch)
            throw setupError
        }
    }

    /**
     * Signals an active streaming generation in chatId to abort immediately.
     * Inputs: chatId (String).
     * Output: boolean true if an active stream was signalled; false if idle.
     */
    boolean stopTurn(String chatId) {
        AtomicBoolean flag = chatId ? activeAborts.get(chatId) : null
        if (flag != null) {
            flag.set(true)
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
        CountDownLatch latch = chatId ? activeLatches.get(chatId) : null
        if (latch == null) {
            return true
        }
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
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
        String modelId,
        Integer contextMax,
        String thinking,
        String systemPrompt,
        List<Map<String, String>> wireHistory,
        String userText,
        ChatMessage assistantPlaceholder,
        String reqTelemetryId,
        AtomicBoolean abortFlag,
        CountDownLatch doneLatch,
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

        StreamCoalescer coalescer = new StreamCoalescer(eventHub, assistantPlaceholder.id)
        String apiKey = secretVault.getKey(conn.id)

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
                if (frame.kind == LlmStreamFrame.REASONING) {
                    if (firstTokenAt == null) firstTokenAt = now
                    if (reasoningStartedAt == null) reasoningStartedAt = now
                    reasoningBuf << frame.text
                    telemetryCollector?.onTurnProgress('thinking', null, Provenance.ESTIMATED)
                } else if (frame.kind == LlmStreamFrame.DELTA) {
                    if (firstTokenAt == null) firstTokenAt = now
                    if (reasoningStartedAt != null && reasoningDurationMs == null) {
                        reasoningDurationMs = (int) (now - reasoningStartedAt)
                    }
                    contentBuf << frame.text

                    int estOut = SpeedMath.estimateTokens(reasoningBuf.toString() + contentBuf.toString())
                    Double liveTps = SpeedMath.computeDecodeTps(estOut, now - startedAt, firstTokenAt - startedAt)
                    telemetryCollector?.onTurnProgress('generating', liveTps, Provenance.ESTIMATED)
                } else if (frame.kind == LlmStreamFrame.DONE) {
                    reportedIn = frame.tokensIn ?: reportedIn
                    reportedOut = frame.tokensOut ?: reportedOut
                    cachedTokens = frame.cachedTokens ?: cachedTokens
                    reportedPrefillTps = frame.prefillTps ?: reportedPrefillTps
                    reportedDecodeTps = frame.decodeTps ?: reportedDecodeTps
                    finishReason = frame.finishReason ?: 'stop'
                }

                if (frame.kind in [LlmStreamFrame.REASONING, LlmStreamFrame.DELTA]) {
                    assistantPlaceholder.content = contentBuf.toString()
                    assistantPlaceholder.reasoning = reasoningBuf.toString()
                    assistantPlaceholder.reasoningMs = reasoningDurationMs
                    if (firstTokenAt != null) {
                        assistantPlaceholder.ttftMs = (int) (firstTokenAt - startedAt)
                    }
                    coalescer.offerBody { renderBodyHtml.call(assistantPlaceholder) }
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

            ChatMessage savedMsg = chatRepo.finalizeAssistantMessage(assistantPlaceholder.id, outcome)
            telemetryRepo.recordFinish(reqTelemetryId, outcome)
            telemetryCollector?.onTurnFinished(outcome)

            activeAborts.remove(chat.id, abortFlag)
            doneLatch.countDown()
            activeLatches.remove(chat.id, doneLatch)

            if (savedMsg != null) {
                coalescer.flushFinal(renderBodyHtml.call(savedMsg), renderMetaHtml.call(savedMsg, false))
            }
            onChromeRefresh?.call()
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
