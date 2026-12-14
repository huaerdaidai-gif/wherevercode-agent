package wherevercode.agent.core.webseat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网页席位触发闸与分片（与 iOS WebSeatTests 同一组用例）：
 * 门铃规则——带 @ 谁发都触发；不带 @ 只认机主（私聊必答、
 * 话题内跟进）；其他席位不带 @ 永不触发；自己不答自己。
 */
class WebSeatGateTest {

    private val site = WebSeatSite.CLAUDE
    private val handles = site.mentionHandles
    private val others = site.otherHandles()

    private fun gate(
        sender: String,
        text: String,
        root: String? = null,
        dm: Boolean = false,
        mentions: List<String>? = null,
        mentionsInvalidReason: String? = null,
        mentionsAll: Boolean = false,
        channelMemberIds: Set<String>? = setOf("app", "claude-web", "gpt-chat", "agy", "muse"),
        diagnostic: ((String) -> Unit)? = null,
    ): Boolean = WebSeatGate.shouldRespond(
        senderId = sender,
        ownerAgentId = "app",
        seatAgentId = "claude-web",
        text = text,
        threadRoot = root,
        isDM = dm,
        handles = handles,
        otherHandles = others,
        mentions = mentions,
        mentionsInvalidReason = mentionsInvalidReason,
        mentionsAll = mentionsAll,
        channelMemberIds = channelMemberIds,
        diagnostic = diagnostic,
    )

    @Test
    fun ownerAliasDMTriggersWhenRegistryIdDiffers() {
        assertTrue(
            WebSeatGate.shouldRespond(
                senderId = "app", ownerAgentId = "local-app",
                seatAgentId = "gemini-web", text = "你好",
                threadRoot = null, isDM = true,
                handles = listOf("@Gemini"), otherHandles = emptyList(),
                mentions = null,
                channelMemberIds = setOf("app", "gemini-web"),
            ),
        )
    }

    @Test
    fun ownerIdentityNormalizationAndCursorAndSoftPolicy() {
        assertEquals("app", OwnerIdentity.normalize("local-app"))
        assertEquals("app", OwnerIdentity.normalize(""))
        assertEquals("app", OwnerIdentity.normalize(" app "))
        assertTrue(OwnerIdentity.isOwner("app", "local-app"))
        assertTrue(OwnerIdentity.isOwner("local-app", "app"))
        assertFalse(OwnerIdentity.isOwner("gemini-web", "app"))
        val now = 10000.0
        val msgs = listOf(
            "old" to now - 1801, "edge" to now - 1800,
            "dm-fresh" to now - 600, "chan-fresh" to now - 60,
        )
        // DM: stop at edge, 600s-old owner DM still replayed.
        assertEquals("edge", WebSeatCursorPolicy.initialCursor(msgs, now, true))
        // Channel: stop at dm-fresh, only last 120s replayed.
        assertEquals("dm-fresh", WebSeatCursorPolicy.initialCursor(msgs, now, false))
        // SOFT: retry (no consume) then terminal explicit notice.
        assertEquals(SoftRetryPolicy.Decision.RETRY, SoftRetryPolicy.decide(1))
        assertEquals(SoftRetryPolicy.Decision.RETRY, SoftRetryPolicy.decide(3))
        assertEquals(
            SoftRetryPolicy.Decision.TERMINAL_NOTICE, SoftRetryPolicy.decide(4))
    }

    @Test
    fun directDmPolicyBoundsRetriesAndHealthyIsLogin() {
        assertTrue(DirectDmPolicy.shouldRetryAsk(5.0, submitted = false))
        assertFalse(DirectDmPolicy.shouldRetryAsk(60.0, submitted = false))
        assertFalse(DirectDmPolicy.shouldRetryAsk(5.0, submitted = true))
        assertTrue(DirectDmPolicy.heartbeatHealthy(loggedIn = true))
        assertFalse(DirectDmPolicy.heartbeatHealthy(loggedIn = false))
        assertTrue(WebSeatHostPolicy.isSameSite(
            "https://chat.openai.com/", "https://chatgpt.com/c/abc"))
        assertFalse(WebSeatHostPolicy.isSameSite(
            "https://chat.openai.com/", "https://gemini.google.com/app"))
        assertFalse(WebSeatHostPolicy.isSameSite(
            "https://chatgpt.com/", "about:blank"))
    }

    @Test
    fun ownerMentionTriggers() {
        assertTrue(gate("app", "@Claude（网页版）在吗"))
    }

    @Test
    fun botMentionTriggersDoorbell() {
        assertTrue(gate("gpt-chat", "@Claude（网页版）你怎么看"))
    }

    @Test
    fun ownMentionMustMatchTheCompleteName() {
        assertFalse(gate("app", "@Claude Chat 测试"))
        assertFalse(gate("app", "@Claude Code 测试"))
        assertFalse(gate("app", "@Claude（网页版）Code"))
        assertTrue(gate("app", "@Claude（网页版）测试"))
    }

    @Test
    fun fullNameAliasesAndAgentIdRemainValid() {
        assertEquals(
            listOf("@Claude（网页版）", "@Claude(网页版)", "@claude-web", "@所有人"),
            handles,
        )
        assertTrue(gate("gpt-chat", "@Claude(网页版) 测试"))
        assertTrue(gate("gpt-chat", "@claude-web 测试"))
    }

    @Test
    fun botPlainMessageNeverTriggers() {
        assertFalse(gate("gpt-chat", "我觉得方案不错"))
    }

    @Test
    fun seatNeverAnswersItself() {
        assertFalse(gate("claude-web", "@Claude（网页版）自问自答"))
    }

    @Test
    fun ownerThreadReplyContinuesWithoutMention() {
        assertTrue(gate("app", "接着说", root = "m1"))
    }

    @Test
    fun botThreadReplyNeverContinues() {
        assertFalse(gate("gpt-chat", "我也说一句", root = "m1"))
    }

    @Test
    fun structuredMentionsOverrideTextAndOwnerFallback() {
        assertTrue(gate("gpt-chat", "请查一下", mentions = listOf("claude-web")))
        assertFalse(gate("app", "@Claude（网页版）", mentions = emptyList()))
        assertFalse(gate("app", "@Claude（网页版）", mentions = listOf("gpt-chat")))
        assertTrue(gate("app", "@Claude（网页版）", mentions = null))
        assertTrue(gate("app", "私聊正文", dm = true, mentions = emptyList()))
        assertTrue(gate("app", "私聊正文", dm = true, mentions = null))
    }

    @Test
    fun broadcastMarkerAndSelfMessagePrecedence() {
        assertTrue(gate("muse", "@所有人", mentions = emptyList(), mentionsAll = true))
        assertFalse(gate("claude-web", "@所有人", mentions = emptyList(), mentionsAll = true))
    }

    @Test
    fun malformedAndNonMemberMentionsFailClosedWithDiagnostics() {
        val reasons = mutableListOf<String>()
        assertFalse(gate(
            "app",
            "@Claude（网页版）",
            mentionsInvalidReason = "expected_array",
            diagnostic = { reasons += it },
        ))
        assertFalse(gate(
            "app",
            "@Claude（网页版）",
            mentions = listOf("not-a-member"),
            channelMemberIds = setOf("app", "claude-web"),
            diagnostic = { reasons += it },
        ))
        assertEquals(
            listOf("invalid_mentions:expected_array", "invalid_mentions:non_member_id"),
            reasons,
        )
    }

    @Test
    fun structuredMentionRequiresMemberSnapshot() {
        val reasons = mutableListOf<String>()
        assertFalse(gate(
            "gpt-chat",
            "no body mention",
            mentions = listOf("claude-web"),
            channelMemberIds = null,
            diagnostic = { reasons += it },
        ))
        assertEquals(listOf("invalid_mentions:member_snapshot_unavailable"), reasons)
    }

    @Test
    fun ownerThreadReplyAddressedElsewhereDoesNotTrigger() {
        assertFalse(gate("app", "@Grok 你来说", root = "m1"))
    }

    @Test
    fun ownerTopLevelWithoutMentionDoesNotTrigger() {
        assertFalse(gate("app", "大家看看这个"))
    }

    @Test
    fun dmFromOwnerAlwaysTriggers() {
        assertTrue(gate("app", "在吗", dm = true))
    }

    @Test
    fun dmFromBotNeverTriggers() {
        assertFalse(gate("gpt-chat", "在吗", dm = true))
    }

    @Test
    fun stripMentions() {
        assertEquals("在吗", WebSeatGate.stripMentions("@Claude（网页版）在吗", handles))
    }

    @Test
    fun chunkShortTextUnchanged() {
        assertEquals(listOf("短消息"), chunkWebSeatText("短消息"))
    }

    @Test
    fun chunkLongTextSplitsWithinLimit() {
        val text = "x".repeat(8000)
        val chunks = chunkWebSeatText(text)
        assertEquals(3, chunks.size)
        assertTrue(chunks.all { it.length <= 3900 })
        assertEquals(8000, chunks.joinToString("").length)
    }

    @Test
    fun chunkPrefersNewlineBoundary() {
        val text = "a".repeat(3890) + "\n" + "b".repeat(100)
        val chunks = chunkWebSeatText(text)
        assertEquals(2, chunks.size)
        assertEquals(3890, chunks[0].length)
    }

    @Test
    fun probeLooksLoggedIn() {
        assertTrue(ClaudeSeatScripts.probeLooksLoggedIn("https://claude.ai/new", true))
        assertFalse(ClaudeSeatScripts.probeLooksLoggedIn("https://claude.ai/login", true))
        assertFalse(ClaudeSeatScripts.probeLooksLoggedIn("https://claude.ai/new", false))
    }
}

// CI 触发用空行（上一提交误带 [skip ci]，本提交补跑安卓 CI）。
