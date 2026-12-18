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
import wherevercode.agent.brain.ContextLifecyclePolicy.CapabilitySource
import wherevercode.agent.brain.ContextLifecyclePolicy.ErrorFeedback
import wherevercode.agent.brain.ContextLifecyclePolicy.Observation
import wherevercode.agent.brain.ContextLifecyclePolicy.ProviderCapability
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
        nextStep = "等GPT复审",
        summaryVersion = 1,
        resumeCount = 0,
        conversationId = "conv-new-1",
        previousConversationId = "conv-old-1",
        providerId = "gpt",
        confirmed = listOf("分支头已核"),
        unconfirmed = listOf("真机未验"),
    ).let { it.copy(contentHash = it.computeContentHash()) }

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

    @Test
    fun `used tokens near long max does not overflow percent`() {
        assertEquals(100, ContextLifecyclePolicy.percentOf(Long.MAX_VALUE, 1000))
        assertEquals(
            99,
            ContextLifecyclePolicy.percentOf(Long.MAX_VALUE - 1, Long.MAX_VALUE),
        )
        val d = ContextLifecyclePolicy.evaluate(
            Observation(capacityTokens = 1000, usedTokens = Long.MAX_VALUE, usedIsRealUsage = true),
        )
        assertEquals(100, d.percent)
        assertEquals(Stage.STOP_NEW_WORK, d.stage)
    }

    @Test
    fun `adaptive trigger stays in 70 to 80 band by capacity`() {
        assertEquals(70, ContextLifecyclePolicy.adaptiveTriggerPercent(null))
        assertEquals(70, ContextLifecyclePolicy.adaptiveTriggerPercent(8_000))
        assertEquals(75, ContextLifecyclePolicy.adaptiveTriggerPercent(128_000))
        assertEquals(80, ContextLifecyclePolicy.adaptiveTriggerPercent(1_000_000))
    }

    @Test
    fun `provider capability drives summarize at adaptive trigger`() {
        val cap = ProviderCapability(
            providerId = "gpt",
            contextLimitTokens = 200_000,
            source = CapabilitySource.MODEL_METADATA,
            reservedOutputTokens = 20_000,
        )
        // 可用 180k，大容量触发点 80%：144k 触发。
        val at = ContextLifecyclePolicy.evaluateAdaptive(cap, usedTokens = 144_000)
        assertEquals(80, at.triggerPercent)
        assertEquals(180_000L, at.effectiveCapacityTokens)
        assertTrue(at.shouldSummarizeAndRenew)
        assertEquals(Basis.ESTIMATED_USAGE, at.basis)
        val below = ContextLifecyclePolicy.evaluateAdaptive(cap, usedTokens = 100_000)
        assertFalse(below.shouldSummarizeAndRenew)
    }

    @Test
    fun `unknown capability source never fabricates capacity`() {
        val cap = ProviderCapability(
            providerId = "mystery",
            contextLimitTokens = 999_999,
            source = CapabilitySource.UNKNOWN,
        )
        val d = ContextLifecyclePolicy.evaluateAdaptive(cap, usedTokens = 1000)
        assertFalse(d.capacityKnown)
        assertNull(d.percent)
        assertEquals(Basis.CONSERVATIVE_FALLBACK, d.basis)
    }

    @Test
    fun `overflow feedback downgrades capacity and trigger`() {
        val cap = ProviderCapability(
            providerId = "claude",
            contextLimitTokens = 200_000,
            source = CapabilitySource.VENDOR_REPORTED,
        )
        val clean = ContextLifecyclePolicy.evaluateAdaptive(cap, usedTokens = 130_000)
        assertFalse(clean.shouldSummarizeAndRenew)
        val afterOverflow = ContextLifecyclePolicy.evaluateAdaptive(
            cap,
            usedTokens = 130_000,
            errorFeedback = ErrorFeedback.CONTEXT_OVERFLOW,
        )
        // 有效容量 200k*80%=160k，触发点 80-10=70，130k/160k=81% 已触发。
        assertEquals(160_000L, afterOverflow.effectiveCapacityTokens)
        assertEquals(70, afterOverflow.triggerPercent)
        assertTrue(afterOverflow.shouldSummarizeAndRenew)
        val repeated = ContextLifecyclePolicy.evaluateAdaptive(
            cap,
            usedTokens = 130_000,
            errorFeedback = ErrorFeedback.TRUNCATION,
            priorErrorCount = 2,
        )
        assertEquals(160_000L, repeated.effectiveCapacityTokens)
        assertEquals(71, repeated.triggerPercent)
    }

    @Test
    fun `overflow with unknown capacity is itself over limit evidence`() {
        val cap = ProviderCapability("doubao", null, CapabilitySource.UNKNOWN)
        val d = ContextLifecyclePolicy.evaluateAdaptive(
            cap,
            usedTokens = null,
            errorFeedback = ErrorFeedback.CONTEXT_OVERFLOW,
        )
        assertEquals(Stage.SUMMARIZE_AND_HANDOFF, d.stage)
        assertTrue(d.shouldSummarizeAndRenew)
        assertNull(d.percent)
    }

    @Test
    fun `checkpoint missing conversation fields is incomplete`() {
        val bad = checkpoint().copy(conversationId = "", providerId = "", confirmed = emptyList())
        assertTrue(
            bad.missingFields().containsAll(
                listOf("conversationId", "providerId", "confirmed"),
            ),
        )
    }

    @Test
    fun `resume aborts on conversation provider or goal mismatch`() {
        val cp = checkpoint()
        val ok = ContextLifecyclePolicy.resumeDecision(cp, "conv-new-1", "gpt", cp.goal)
        assertTrue(ok.allowed)
        assertTrue(ok.firstTurnRestatement!!.contains(cp.goal))
        val wrongConv = ContextLifecyclePolicy.resumeDecision(cp, "conv-other", "gpt", cp.goal)
        assertFalse(wrongConv.allowed)
        assertTrue(wrongConv.issues.contains("conversation_mismatch"))
        assertNull(wrongConv.firstTurnRestatement)
        assertFalse(
            ContextLifecyclePolicy.resumeDecision(cp, "conv-new-1", "claude", cp.goal).allowed,
        )
        assertFalse(
            ContextLifecyclePolicy.resumeDecision(cp, "conv-new-1", "gpt", "别的任务").allowed,
        )
    }

    @Test
    fun `integrity catches duplicate blank overlap and truncation`() {
        val cp = checkpoint()
        val dup = cp.copy(confirmed = listOf("a", "a"), unconfirmed = listOf("a", " "))
            .let { it.copy(contentHash = it.computeContentHash()) }
        val issues = dup.integrityIssues("conv-new-1", "gpt", dup.goal)
        assertTrue(issues.containsAll(
            listOf("duplicate_entry", "blank_entry", "confirmed_unconfirmed_overlap"),
        ))
        val truncated = cp.copy(confirmed = listOf("写到一半…"))
            .let { it.copy(contentHash = it.computeContentHash()) }
        assertTrue(
            truncated.integrityIssues("conv-new-1", "gpt", truncated.goal)
                .contains("truncated_entry"),
        )
        // 内容被截断/篡改但哈希没更新：哈希不符。
        val tampered = cp.copy(confirmed = listOf("被改过"))
        assertTrue(
            tampered.integrityIssues("conv-new-1", "gpt", tampered.goal)
                .contains("hash_mismatch_or_truncated"),
        )
        val sameConv = cp.copy(previousConversationId = "conv-new-1")
            .let { it.copy(contentHash = it.computeContentHash()) }
        assertTrue(
            sameConv.integrityIssues("conv-new-1", "gpt", sameConv.goal)
                .contains("same_old_and_new_conversation"),
        )
    }
}
