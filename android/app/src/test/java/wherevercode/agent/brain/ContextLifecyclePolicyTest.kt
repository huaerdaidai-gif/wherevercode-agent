package wherevercode.agent.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.brain.ContextLifecyclePolicy.AssistantCandidate
import wherevercode.agent.brain.ContextLifecyclePolicy.Basis
import wherevercode.agent.brain.ContextLifecyclePolicy.Checkpoint
import wherevercode.agent.brain.ContextLifecyclePolicy.ConversationMode
import wherevercode.agent.brain.ContextLifecyclePolicy.Observation
import wherevercode.agent.brain.ContextLifecyclePolicy.Stage

class ContextLifecyclePolicyTest {

    @Test
    fun `thresholds 60 70 80 85 map to stages`() {
        assertEquals(Stage.NORMAL, ContextLifecyclePolicy.stageForPercent(59))
        assertEquals(Stage.PREPARE_SUMMARY, ContextLifecyclePolicy.stageForPercent(60))
        assertEquals(Stage.CHECKPOINT, ContextLifecyclePolicy.stageForPercent(70))
        assertEquals(Stage.SUMMARIZE_AND_HANDOFF, ContextLifecyclePolicy.stageForPercent(80))
        assertEquals(Stage.STOP_NEW_WORK, ContextLifecyclePolicy.stageForPercent(85))
        assertEquals(Stage.STOP_NEW_WORK, ContextLifecyclePolicy.stageForPercent(100))
    }

    @Test
    fun `real usage gives percent and real basis`() {
        val d = ContextLifecyclePolicy.evaluate(
            Observation(capacityTokens = 1000, usedTokens = 820, usedIsRealUsage = true),
        )
        assertEquals(Stage.SUMMARIZE_AND_HANDOFF, d.stage)
        assertEquals(Basis.REAL_USAGE, d.basis)
        assertEquals(82, d.percent)
        assertTrue(d.capacityKnown)
    }

    @Test
    fun `estimated usage is never labelled real`() {
        val d = ContextLifecyclePolicy.evaluate(
            Observation(capacityTokens = 1000, usedTokens = 100, usedIsRealUsage = false),
        )
        assertEquals(Basis.ESTIMATED_USAGE, d.basis)
        assertEquals(10, d.percent)
    }

    @Test
    fun `unknown capacity never fabricates percent`() {
        val d = ContextLifecyclePolicy.evaluate(
            Observation(capacityTokens = null, usedTokens = 24_000),
        )
        assertNull(d.percent)
        assertFalse(d.capacityKnown)
        assertEquals(Basis.CONSERVATIVE_FALLBACK, d.basis)
        assertEquals(Stage.STOP_NEW_WORK, d.stage)
    }

    @Test
    fun `fully unknown observation prepares summary instead of pretending normal`() {
        val d = ContextLifecyclePolicy.evaluate(Observation(null, null))
        assertEquals(Stage.PREPARE_SUMMARY, d.stage)
        assertNull(d.percent)
    }

    @Test
    fun `invalid capacity and negative usage fall back`() {
        val d = ContextLifecyclePolicy.evaluate(Observation(0, -5))
        assertEquals(Basis.CONSERVATIVE_FALLBACK, d.basis)
        assertNull(d.percent)
    }

    @Test
    fun `conversation mode independent continue and over limit`() {
        assertEquals(
            ConversationMode.INDEPENDENT_NEW,
            ContextLifecyclePolicy.conversationMode(Stage.NORMAL, sameTopic = false),
        )
        assertEquals(
            ConversationMode.TOPIC_CONTINUE,
            ContextLifecyclePolicy.conversationMode(Stage.CHECKPOINT, sameTopic = true),
        )
        assertEquals(
            ConversationMode.OVER_LIMIT_SUMMARY_NEW,
            ContextLifecyclePolicy.conversationMode(Stage.SUMMARIZE_AND_HANDOFF, sameTopic = true),
        )
        assertEquals(
            ConversationMode.OVER_LIMIT_SUMMARY_NEW,
            ContextLifecyclePolicy.conversationMode(Stage.STOP_NEW_WORK, sameTopic = false),
        )
    }

    private fun checkpoint() = Checkpoint(
        taskId = "13aee1892627415a99d3e6cb87b88011",
        goal = "上下文治理抽屉27家",
        repo = "huaerdaidai-gif/wherevercode-agent",
        branch = "feat/context-drawer27-muse4-20261218",
        baseSha = "cf9037f3312cd78bfed587faa3c53fc187f2e04e",
        headSha = "cf9037f3312cd78bfed587faa3c53fc187f2e04e",
        done = listOf("R0盘点"),
        inProgress = emptyList(),
        todo = listOf("真机探针"),
        decisions = emptyList(),
        changedFiles = emptyList(),
        tests = emptyList(),
        blockers = listOf("真机NOT_RUN"),
        nextStep = "等GPT初审",
        summaryVersion = 1,
        resumeCount = 0,
    )

    @Test
    fun `complete checkpoint passes`() {
        assertTrue(checkpoint().isComplete())
        assertTrue(checkpoint().missingFields().isEmpty())
    }

    @Test
    fun `short sha and blank next step are missing`() {
        val bad = checkpoint().copy(baseSha = "cf9037f", nextStep = " ")
        assertFalse(bad.isComplete())
        assertTrue(bad.missingFields().containsAll(listOf("baseSha", "nextStep")))
    }

    @Test
    fun `zero candidates selects nothing`() {
        assertNull(ContextLifecyclePolicy.selectAssistantCandidate(emptyList()))
    }

    @Test
    fun `candidate without positive assistant evidence selects nothing`() {
        assertNull(
            ContextLifecyclePolicy.selectAssistantCandidate(
                listOf(AssistantCandidate("a", hasPositiveAssistantRoleEvidence = false)),
            ),
        )
    }

    @Test
    fun `multiple eligible candidates select nothing`() {
        assertNull(
            ContextLifecyclePolicy.selectAssistantCandidate(
                listOf(
                    AssistantCandidate("a", hasPositiveAssistantRoleEvidence = true),
                    AssistantCandidate("b", hasPositiveAssistantRoleEvidence = true),
                ),
            ),
        )
    }

    @Test
    fun `exactly one eligible candidate is selected`() {
        val picked = ContextLifecyclePolicy.selectAssistantCandidate(
            listOf(
                AssistantCandidate("noise", hasPositiveAssistantRoleEvidence = false),
                AssistantCandidate("real", hasPositiveAssistantRoleEvidence = true),
            ),
        )
        assertEquals("real", picked?.id)
    }
}
