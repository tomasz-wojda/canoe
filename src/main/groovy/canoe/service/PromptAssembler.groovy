/*
 * File: src/main/groovy/canoe/service/PromptAssembler.groovy
 * Purpose: Deterministically assembles the effective LLM system prompt from Profile global
 *          rules, ordered enabled Project Meta-Prompts, and optional Chat system overrides,
 *          computing UTF-8 byte count, SHA-256 digest prefix, and estimated token budget.
 */
package canoe.service

import canoe.domain.Chat
import canoe.domain.MetaPrompt
import canoe.domain.Profile
import canoe.domain.Project
import canoe.domain.Provenance
import canoe.telemetry.SpeedMath
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class PromptAssembler {

    /**
     * Assembles the ordered system prompt layers for a Chat turn.
     * Standalone Quick Chats (chat.isQuickChat() == true or project == null) omit Project meta-prompts completely.
     * When all layers are blank, systemPrompt is '' so outbound adapters omit the system message entirely.
     * Inputs: profile (Profile), project (Project nullable), metaPrompts (List<MetaPrompt>), chat (Chat nullable).
     * Output: Map containing systemPrompt, layers (List<Map>), byteCount, estimatedTokens, digest, provenance.
     */
    static Map<String, Object> assemble(
        Profile profile,
        Project project,
        List<MetaPrompt> metaPrompts,
        Chat chat = null
    ) {
        List<Map<String, Object>> activeLayers = []
        List<String> blocks = []

        String globalRules = (profile?.globalRules ?: '').trim()
        if (!globalRules.isEmpty()) {
            blocks << globalRules
            activeLayers << [
                source: 'profile',
                title: "Profile: ${profile.name} (Global Rules)",
                category: 'global',
                // SpeedMath.estimateTokens computes ceiling(chars / 3.8)
                estimatedTokens: SpeedMath.estimateTokens(globalRules)
            ]
        }

        boolean includeProjectPrompts = (project != null) && (chat == null || !chat.isQuickChat())
        if (includeProjectPrompts && metaPrompts != null) {
            List<MetaPrompt> sortedEnabled = metaPrompts
                .findAll { MetaPrompt mp -> mp != null && mp.enabled && mp.content?.trim() }
                .sort { MetaPrompt a, MetaPrompt b -> (a.position <=> b.position) ?: (a.id <=> b.id) }

            for (MetaPrompt mp : sortedEnabled) {
                String body = mp.content.trim()
                blocks << body
                activeLayers << [
                    source: 'project_metaprompt',
                    id: mp.id,
                    position: mp.position,
                    title: mp.title,
                    category: mp.categoryLabel(),
                    estimatedTokens: SpeedMath.estimateTokens(body)
                ]
            }
        }

        String chatOverride = (chat?.systemOverride ?: '').trim()
        if (!chatOverride.isEmpty()) {
            blocks << chatOverride
            activeLayers << [
                source: 'chat',
                title: 'Chat Override',
                category: 'chat',
                estimatedTokens: SpeedMath.estimateTokens(chatOverride)
            ]
        }

        String assembled = blocks.join('\n\n')
        byte[] utf8Bytes = assembled.getBytes(StandardCharsets.UTF_8)
        String digest = assembled.isEmpty() ? null : sha256Prefix16(utf8Bytes)

        return [
            systemPrompt: assembled,
            layers: activeLayers,
            layerCount: activeLayers.size(),
            byteCount: utf8Bytes.length,
            estimatedTokens: SpeedMath.estimateTokens(assembled),
            digest: digest,
            provenance: Provenance.ESTIMATED
        ]
    }

    /**
     * Computes a 16-character lowercase hexadecimal SHA-256 prefix for prompt-version attribution.
     * Inputs: utf8Bytes (byte[] prompt bytes).
     * Output: 16-character hex String.
     */
    private static String sha256Prefix16(byte[] utf8Bytes) {
        // MessageDigest.getInstance('SHA-256') hashes prompt bytes deterministically
        byte[] fullHash = MessageDigest.getInstance('SHA-256').digest(utf8Bytes)
        return fullHash.encodeHex().toString().substring(0, 16)
    }
}
