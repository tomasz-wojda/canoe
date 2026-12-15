/*
 * File: src/test/groovy/canoe/PromptAssemblerTest.groovy
 * Purpose: Verifies deterministic prompt assembly order across Profile global rules,
 *          enabled Project Meta-Prompts, disabled Meta-Prompt exclusion, standalone
 *          Quick Chat isolation, and empty-prompt omission.
 */
package canoe

import canoe.domain.Chat
import canoe.domain.MetaPrompt
import canoe.domain.Profile
import canoe.domain.Project
import canoe.domain.Provenance
import canoe.service.PromptAssembler
import org.junit.Assert
import org.junit.Test

class PromptAssemblerTest {

    /**
     * Verifies Project Chats assemble Profile rules + enabled MetaPrompts by position + Chat override,
     * while Quick Chats omit Project MetaPrompts, and empty layers yield an empty systemPrompt.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testLayeredPromptCompositionAndQuickChatIsolation() {
        Profile prof = new Profile(id: 'prof_1', name: 'Work', globalRules: 'RULE_GLOBAL')
        Project proj = new Project(id: 'proj_1', profileId: 'prof_1', name: 'API')
        List<MetaPrompt> prompts = [
            new MetaPrompt(id: 'mp_2', projectId: 'proj_1', title: 'Second', category: 'output_format', content: 'MP_SECOND', position: 2, enabled: true),
            new MetaPrompt(id: 'mp_disabled', projectId: 'proj_1', title: 'Muted', category: 'custom', content: 'MP_MUTED', position: 1, enabled: false),
            new MetaPrompt(id: 'mp_1', projectId: 'proj_1', title: 'First', category: 'persona', content: 'MP_FIRST', position: 1, enabled: true)
        ]

        Chat projectChat = new Chat(id: 'chat_proj', profileId: 'prof_1', projectId: 'proj_1', systemOverride: 'CHAT_NOTE')
        Map assembledProj = PromptAssembler.assemble(prof, proj, prompts, projectChat)

        Assert.assertEquals("RULE_GLOBAL\n\nMP_FIRST\n\nMP_SECOND\n\nCHAT_NOTE", assembledProj.systemPrompt)
        Assert.assertEquals(4, assembledProj.layerCount)
        Assert.assertEquals(Provenance.ESTIMATED, assembledProj.provenance)
        Assert.assertTrue((assembledProj.estimatedTokens as int) > 0)
        Assert.assertNotNull(assembledProj.digest)

        // Quick Chat (projectId == null) must exclude MP_FIRST and MP_SECOND even if project object were passed
        Chat quickChat = new Chat(id: 'chat_quick', profileId: 'prof_1', projectId: null, systemOverride: '')
        Map assembledQuick = PromptAssembler.assemble(prof, proj, prompts, quickChat)
        Assert.assertEquals('RULE_GLOBAL', assembledQuick.systemPrompt)
        Assert.assertEquals(1, assembledQuick.layerCount)

        // All layers blank -> empty systemPrompt and 0 estimated tokens
        Profile emptyProf = new Profile(id: 'prof_empty', name: 'Clean', globalRules: '   ')
        Map assembledEmpty = PromptAssembler.assemble(emptyProf, null, [], quickChat)
        Assert.assertEquals('', assembledEmpty.systemPrompt)
        Assert.assertEquals(0, assembledEmpty.estimatedTokens)
        Assert.assertNull(assembledEmpty.digest)
    }
}
