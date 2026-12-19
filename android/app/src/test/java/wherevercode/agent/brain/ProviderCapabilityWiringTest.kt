package wherevercode.agent.brain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.brain.generic.GenericOpenAiApiClient

/**
 * 任务 13aee189 第 3 轮 P1-1：provider 真实 capability 接线负例。
 *
 * 覆盖：真实来源映射（/models 模型元数据优先、adapter 自报次之）、
 * 未知/非法/读取异常保守回退（percent 恒 null、不伪造容量）、
 * ContextManager 生产组装路径实际调用 evaluateAdaptive 并按有效
 * 容量收紧预算、容量与本地估算用量严格区分（basis 恒为
 * ESTIMATED_USAGE，估算永不标成厂商真实用量）。
 */
class ProviderCapabilityWiringTest {

    private fun caps(maxContextTokens: Int?) = BrainCapabilities(
        streaming = true,
        toolCalling = true,
        maxContextTokens = maxContextTokens,
    )

    private fun message(role: String, content: String, id: String) =
        Message(id, "conv-1", role, content, "test", 1_700_000_000L)

    @Test
    fun `model metadata wins over adapter self report`() {
        val capability = ProviderCapabilityResolver.fromAdapter(
            providerId = "generic",
            capabilities = caps(32_000),
            modelInfo = ModelInfo("m1", "M1", contextTokens = 128_000),
        )
        assertEquals(128_000L, capability.contextLimitTokens)
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.MODEL_METADATA,
            capability.source,
        )
        assertEquals(128_000L, capability.usableLimitTokens())
    }

    @Test
    fun `adapter self report is vendor reported source`() {
        val capability = ProviderCapabilityResolver.fromAdapter(
            providerId = "deepseek",
            capabilities = caps(64_000),
            modelInfo = ModelInfo("m1", "M1", contextTokens = null),
        )
        assertEquals(64_000L, capability.contextLimitTokens)
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.VENDOR_REPORTED,
            capability.source,
        )
    }

    @Test
    fun `unknown everywhere stays unknown and never fabricates capacity`() {
        val capability = ProviderCapabilityResolver.fromAdapter(
            providerId = "cli",
            capabilities = caps(null),
            modelInfo = null,
        )
        assertNull(capability.contextLimitTokens)
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.UNKNOWN,
            capability.source,
        )
        assertNull(capability.usableLimitTokens())
    }

    @Test
    fun `invalid values fall through and reserved output is deducted`() {
        val fallback = ProviderCapabilityResolver.fromAdapter(
            providerId = "generic",
            capabilities = caps(16_000),
            modelInfo = ModelInfo("m1", "M1", contextTokens = 0),
        )
        assertEquals(16_000L, fallback.contextLimitTokens)
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.VENDOR_REPORTED,
            fallback.source,
        )

        val invalidBoth = ProviderCapabilityResolver.fromAdapter(
            providerId = "generic",
            capabilities = caps(-1),
            modelInfo = ModelInfo("m1", "M1", contextTokens = -5),
        )
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.UNKNOWN,
            invalidBoth.source,
        )
        assertNull(invalidBoth.usableLimitTokens())

        val reserved = ProviderCapabilityResolver.fromAdapter(
            providerId = "generic",
            capabilities = caps(null),
            modelInfo = ModelInfo("m1", "M1", contextTokens = 10_000),
            reservedOutputTokens = 2_000L,
        )
        assertEquals(8_000L, reserved.usableLimitTokens())
    }

    @Test
    fun `read failures degrade per source and never throw`() {
        val modelSurvives = ProviderCapabilityResolver.resolve(
            providerId = "generic",
            capabilities = { throw IllegalStateException("caps boom") },
            modelInfo = { ModelInfo("m1", "M1", contextTokens = 8_192) },
        )
        assertEquals(8_192L, modelSurvives.contextLimitTokens)
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.MODEL_METADATA,
            modelSurvives.source,
        )

        val adapterSurvives = ProviderCapabilityResolver.resolve(
            providerId = "generic",
            capabilities = { caps(8_192) },
            modelInfo = { throw IllegalStateException("models boom") },
        )
        assertEquals(8_192L, adapterSurvives.contextLimitTokens)
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.VENDOR_REPORTED,
            adapterSurvives.source,
        )

        val bothFail = ProviderCapabilityResolver.resolve(
            providerId = "generic",
            capabilities = { throw IllegalStateException("caps boom") },
            modelInfo = { throw IllegalStateException("models boom") },
        )
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.UNKNOWN,
            bothFail.source,
        )
        assertNull(bothFail.usableLimitTokens())
    }

    @Test
    fun `small real capacity tightens assembly budget in production build`() {
        val history = listOf(
            message("user", "旧问题".repeat(2_000), "m1"),
            message("assistant", "旧回答".repeat(2_000), "m2"),
            message("user", "新问题".repeat(2_000), "m3"),
            message("assistant", "新回答".repeat(2_000), "m4"),
        )
        val manager = ContextManager()

        // 无 capability（旧行为）：估算总量远低于 24000 默认预算，不压缩。
        val legacy = manager.build(
            systemPrompt = "",
            memorySummary = "",
            history = history,
            currentMessage = "当前问题",
            tools = emptyList(),
        )
        assertEquals(0, legacy.compressedRounds)
        assertNull(legacy.lifecycleDecision)

        // 真实容量 4000：触发阈值 70% => 预算收紧到 2800，必须压缩，
        // 且判定来自 evaluateAdaptive（容量已知、percent 非空）。
        val wired = manager.build(
            systemPrompt = "",
            memorySummary = "",
            history = history,
            currentMessage = "当前问题",
            tools = emptyList(),
            providerCapability = ProviderCapabilityResolver.fromAdapter(
                providerId = "generic",
                capabilities = caps(4_000),
            ),
        )
        assertTrue(wired.compressedRounds >= 1)
        val decision = wired.lifecycleDecision
        assertNotNull(decision)
        assertTrue(decision!!.capacityKnown)
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.VENDOR_REPORTED,
            decision.capacitySource,
        )
        assertEquals(4_000L, decision.effectiveCapacityTokens)
        assertEquals(70, decision.triggerPercent)
        assertNotNull(decision.percent)
        // 容量是真实 capability，用量是本地估算：basis 绝不是真实用量。
        assertEquals(
            ContextLifecyclePolicy.Basis.ESTIMATED_USAGE,
            decision.basis,
        )
        assertTrue(wired.compressionNotes.any { it.contains("上下文治理") })
    }

    @Test
    fun `unknown capacity keeps conservative budget and null percent`() {
        val history = listOf(
            message("user", "问题".repeat(2_000), "m1"),
            message("assistant", "回答".repeat(2_000), "m2"),
        )
        val assembled = ContextManager().build(
            systemPrompt = "",
            memorySummary = "",
            history = history,
            currentMessage = "当前问题",
            tools = emptyList(),
            providerCapability = ProviderCapabilityResolver.fromAdapter(
                providerId = "cli",
                capabilities = caps(null),
            ),
        )
        assertEquals(0, assembled.compressedRounds)
        val decision = assembled.lifecycleDecision
        assertNotNull(decision)
        assertFalse(decision!!.capacityKnown)
        assertNull(decision.percent)
        assertNull(decision.effectiveCapacityTokens)
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.UNKNOWN,
            decision.capacitySource,
        )
        assertTrue(
            assembled.compressionNotes.any { it.contains("percent=未知") },
        )
    }

    @Test
    fun `large capacity does not raise budget above conservative default`() {
        val history = listOf(
            message("user", "旧问题".repeat(15_000), "m1"),
            message("assistant", "旧回答".repeat(15_000), "m2"),
            message("user", "新问题".repeat(15_000), "m3"),
            message("assistant", "新回答".repeat(15_000), "m4"),
        )
        val assembled = ContextManager().build(
            systemPrompt = "",
            memorySummary = "",
            history = history,
            currentMessage = "当前问题",
            tools = emptyList(),
            providerCapability = ProviderCapabilityResolver.fromAdapter(
                providerId = "generic",
                capabilities = caps(null),
                modelInfo = ModelInfo("m1", "M1", contextTokens = 200_000),
            ),
        )
        // 容量再大也只以 24000 默认预算为上限：超了照样压缩。
        assertTrue(assembled.compressedRounds >= 1)
        val decision = assembled.lifecycleDecision
        assertNotNull(decision)
        assertEquals(80, decision!!.triggerPercent)
        assertEquals(
            ContextLifecyclePolicy.CapabilitySource.MODEL_METADATA,
            decision.capacitySource,
        )
    }

    @Test
    fun `probe timeout degrades to unknown instead of blocking`() = runBlocking {
        // 慢探针（远超超时）必须在超时内回 null，而不是等它跑完。
        val started = System.currentTimeMillis()
        val probed = BrainEngine.probeModelInfo(timeoutMillis = 50L, model = "m1") {
            delay(10_000L)
            Result.success(listOf(ModelInfo("m1", "M1", contextTokens = 128_000)))
        }
        assertNull(probed)
        assertTrue(System.currentTimeMillis() - started < 5_000L)

        // 快探针精确匹配；无匹配 / 失败 / 抛错一律 null。
        assertEquals(
            128_000,
            BrainEngine.probeModelInfo(timeoutMillis = 5_000L, model = "m1") {
                Result.success(
                    listOf(
                        ModelInfo("other", "Other", contextTokens = 1),
                        ModelInfo("m1", "M1", contextTokens = 128_000),
                    ),
                )
            }?.contextTokens,
        )
        assertNull(
            BrainEngine.probeModelInfo(timeoutMillis = 5_000L, model = "missing") {
                Result.success(listOf(ModelInfo("m1", "M1", contextTokens = 128_000)))
            },
        )
        assertNull(
            BrainEngine.probeModelInfo(timeoutMillis = 5_000L, model = "m1") {
                Result.failure(IllegalStateException("models boom"))
            },
        )
        assertNull(
            BrainEngine.probeModelInfo(timeoutMillis = 5_000L, model = "m1") {
                throw IllegalStateException("models boom")
            },
        )

        // 外部取消不被吞：照常抛出。
        var cancelled = false
        try {
            BrainEngine.probeModelInfo(timeoutMillis = 5_000L, model = "m1") {
                throw CancellationException("user stopped")
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        Unit
    }

    @Test
    fun `reserved output defaults to zero without a real source`() {
        // 生产口径（f4d06c37）：无真实预留来源时恒 0，usable = 完整上限，
        // 不用经验值冒充预留；显式传入时才扣减（见上方 reserved 用例）。
        val capability = ProviderCapabilityResolver.fromAdapter(
            providerId = "generic",
            capabilities = caps(null),
            modelInfo = ModelInfo("m1", "M1", contextTokens = 10_000),
        )
        assertEquals(0L, capability.reservedOutputTokens)
        assertEquals(10_000L, capability.usableLimitTokens())
    }

    @Test
    fun `models metadata context fields parse only when really present`() {
        assertEquals(
            128_000,
            GenericOpenAiApiClient.parseModelContextTokens(
                JSONObject("""{"id":"m","context_length":128000}"""),
            ),
        )
        assertEquals(
            32_768,
            GenericOpenAiApiClient.parseModelContextTokens(
                JSONObject("""{"id":"m","context_window":32768}"""),
            ),
        )
        assertEquals(
            65_536,
            GenericOpenAiApiClient.parseModelContextTokens(
                JSONObject("""{"id":"m","max_model_len":65536}"""),
            ),
        )
        // 缺失 / 零 / 负数 / 非数字 / 溢出：一律未知，不伪造。
        assertNull(
            GenericOpenAiApiClient.parseModelContextTokens(
                JSONObject("""{"id":"m"}"""),
            ),
        )
        assertNull(
            GenericOpenAiApiClient.parseModelContextTokens(
                JSONObject("""{"id":"m","context_length":0}"""),
            ),
        )
        assertNull(
            GenericOpenAiApiClient.parseModelContextTokens(
                JSONObject("""{"id":"m","context_length":-1}"""),
            ),
        )
        assertNull(
            GenericOpenAiApiClient.parseModelContextTokens(
                JSONObject("""{"id":"m","context_length":"lots"}"""),
            ),
        )
        assertNull(
            GenericOpenAiApiClient.parseModelContextTokens(
                JSONObject("""{"id":"m","context_length":9999999999}"""),
            ),
        )
    }
}
