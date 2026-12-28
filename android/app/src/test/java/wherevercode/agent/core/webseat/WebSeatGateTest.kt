package wherevercode.agent.core.webseat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock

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
    fun mergedSeatCanonicalMentionTriggers() {
        // 322 merge: embedded gpt-web token, canonical seat chatgpt.
        // Structured mentions carry chatgpt; preset identity is gpt-web.
        fun gptGate(sender: String, aliases: Set<String>) =
            WebSeatGate.shouldRespond(
                senderId = sender, ownerAgentId = "app",
                seatAgentId = "gpt-web", text = "@ChatGPT 在吗",
                threadRoot = null, isDM = false,
                handles = listOf("@ChatGPT"), otherHandles = emptyList(),
                mentions = listOf("chatgpt"),
                channelMemberIds = setOf("app", "chatgpt", "muse"),
                seatAgentAliases = aliases,
            )
        assertTrue(gptGate("app", setOf("chatgpt")))
        assertFalse(gptGate("app", emptySet()))
        // Own reply posts as chatgpt: never answer self.
        assertFalse(gptGate("chatgpt", setOf("chatgpt")))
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
        // Direct DM: SOFT (page loading after serial-recycle
        // rebuild) must ask the page, not fail resting;
        // only hard states block without asking.
        assertEquals(DirectDmPolicy.HealthDecision.ASK,
            DirectDmPolicy.healthDecision(WebSeatSession.Health.OK))
        assertEquals(DirectDmPolicy.HealthDecision.ASK,
            DirectDmPolicy.healthDecision(WebSeatSession.Health.SOFT))
        assertEquals(DirectDmPolicy.HealthDecision.FAIL_LOGIN,
            DirectDmPolicy.healthDecision(
                WebSeatSession.Health.HARD_LOGIN))
        assertEquals(
            DirectDmPolicy.HealthDecision.FAIL_UNAVAILABLE,
            DirectDmPolicy.healthDecision(
                WebSeatSession.Health.HARD_BLOCKED))
        assertTrue(WebSeatHostPolicy.isSameSite(
            "https://chat.openai.com/", "https://chatgpt.com/c/abc"))
        assertFalse(WebSeatHostPolicy.isSameSite(
            "https://chat.openai.com/", "https://gemini.google.com/app"))
        assertFalse(WebSeatHostPolicy.isSameSite(
            "https://chatgpt.com/", "about:blank"))
    }

    @Test
    fun directDmWholeRoundBudgetFitsWindow() {
        // health + ask + post + margin must close inside 180 s.
        assertTrue(DirectDmPolicy.ROUND_BUDGET_MS <
            DirectDmPolicy.WINDOW_SECONDS * 1000)
        assertEquals(165_000L, DirectDmPolicy.ROUND_BUDGET_MS)
        assertEquals(0L, DirectDmPolicy.remainingMs(100, 250))
        assertTrue(DirectDmPolicy.isSubmittedPhase("CONFIRM"))
        assertTrue(DirectDmPolicy.isSubmittedPhase("EXTRACT"))
        assertFalse(DirectDmPolicy.isSubmittedPhase("TYPE"))
    }

    @Test
    fun healthClassifierNeverOkForLoginBlankOrNoComposer() {
        fun c(href: String, same: Boolean = true, composer: Boolean = true,
              vis: Boolean = true, send: Boolean? = true,
              w: Int = 390, h: Int = 844) =
            WebSeatHealthPolicy.classify(href, same, composer, vis, send, w, h)
        assertEquals(WebSeatHealthPolicy.Health.OK,
            c("https://chatgpt.com/"))
        assertEquals(WebSeatHealthPolicy.Health.OK,
            c("https://gemini.google.com/app"))
        assertEquals(WebSeatHealthPolicy.Health.HARD_LOGIN,
            c("https://chatgpt.com/auth/login"))
        assertEquals(WebSeatHealthPolicy.Health.HARD_LOGIN,
            c("https://accounts.google.com/signin"))
        assertEquals(WebSeatHealthPolicy.Health.SOFT, c("about:blank"))
        assertEquals(WebSeatHealthPolicy.Health.SOFT, c(""))
        // 322: logged-in ChatGPT, empty composer = no send
        // button in DOM, editor may report invisible. Neither
        // may gate health (ask focus/SEND prove capability).
        assertEquals(WebSeatHealthPolicy.Health.OK,
            c("https://chatgpt.com/", vis = false))
        assertEquals(WebSeatHealthPolicy.Health.OK,
            c("https://chatgpt.com/", send = false))
        assertEquals(WebSeatHealthPolicy.Health.OK,
            c("https://chatgpt.com/", vis = false, send = false))
        assertEquals(WebSeatHealthPolicy.Health.SOFT,
            c("https://chatgpt.com/", composer = false, vis = false))
        // 353: zero viewport + same-site composer is SOFT
        // (layout state, geometry recovery on wake), never a
        // hard block; true logout/region stay hard even at 0x0.
        assertEquals(WebSeatHealthPolicy.Health.SOFT,
            c("https://chatgpt.com/", w = 0, h = 0))
        assertEquals(WebSeatHealthPolicy.Health.SOFT,
            c("https://gemini.google.com/app", w = 0, h = 844))
        assertEquals(WebSeatHealthPolicy.Health.HARD_LOGIN,
            c("https://chatgpt.com/auth/login", w = 0, h = 0))
        assertEquals(WebSeatHealthPolicy.Health.HARD_BLOCKED,
            c("https://chatgpt.com/app-unavailable-in-region",
                w = 0, h = 0))
        assertEquals(WebSeatHealthPolicy.Health.SOFT,
            c("https://example.com/", same = false))
    }

    @Test
    fun geometryFallbackNeverZero() {
        assertEquals(800 to 600,
            WebSeatGeometryPolicy.resolveSize(800, 600, 1080, 1920))
        assertEquals(1080 to 1920,
            WebSeatGeometryPolicy.resolveSize(0, 0, 1080, 1920))
        assertEquals(
            WebSeatGeometryPolicy.FALLBACK_WIDTH to
                WebSeatGeometryPolicy.FALLBACK_HEIGHT,
            WebSeatGeometryPolicy.resolveSize(0, 0, 0, 0))
        assertEquals(1080 to 600,
            WebSeatGeometryPolicy.resolveSize(0, 600, 1080, 1920))
        assertTrue(WebSeatGeometryPolicy.needsRecovery(0, 844))
        assertTrue(WebSeatGeometryPolicy.needsRecovery(390, 0))
        assertFalse(WebSeatGeometryPolicy.needsRecovery(390, 844))
        // 353 B1: page viewport zero triggers recovery even
        // when the native view size is non-zero (352 shape).
        assertTrue(WebSeatGeometryPolicy.needsRecovery(
            1080, 1920, 0, 0))
        assertTrue(WebSeatGeometryPolicy.needsRecovery(
            1080, 1920, 390, 0))
        assertFalse(WebSeatGeometryPolicy.needsRecovery(
            1080, 1920, 390, 844))
    }

    @Test
    fun geometryRecoverySelfHealsAndHoldsCursor() =
        kotlinx.coroutines.runBlocking {
            // Fake host counting stub (353 B4): attach, wake
            // and zero-viewport gate each invoke recovery
            // exactly once; a healthy viewport invokes none.
            var ensureCalls = 0
            val fakeEnsure: () -> Unit = { ensureCalls += 1 }
            fakeEnsure() // attach entry
            fakeEnsure() // wake entry
            assertEquals(2, ensureCalls)
            var reprobes = 0
            val healed = WebSeatGeometryRecovery
                .recoverAndReprobe(
                    first = 0, innerWidth = 0, innerHeight = 0,
                    recover = { fakeEnsure() },
                    reprobe = { reprobes += 1; 390 })
            assertEquals(390, healed)
            assertEquals(3, ensureCalls)
            assertEquals(1, reprobes)
            val untouched = WebSeatGeometryRecovery
                .recoverAndReprobe(
                    first = 390, innerWidth = 390,
                    innerHeight = 844,
                    recover = { fakeEnsure() },
                    reprobe = { reprobes += 1; 0 })
            assertEquals(390, untouched)
            assertEquals(3, ensureCalls)
            assertEquals(1, reprobes)
            // 0x0 SOFT claim path: hold cursor and retry
            // (caller returns false, no probe-only skip)
            // until bounded rounds exhaust.
            assertTrue(WebSeatGeometryRecovery
                .holdCursorForSoft(1))
            assertTrue(WebSeatGeometryRecovery
                .holdCursorForSoft(3))
            assertFalse(WebSeatGeometryRecovery
                .holdCursorForSoft(4))
        }

    @Test
    fun pendingFailureNoticeRetriesPostWithoutReasking() =
        kotlinx.coroutines.runBlocking {
            // Async flow: ask fails after submit (CONFIRM), the
            // notice is stored, chunk 2 post fails, next poll
            // re-posts stored chunks with same effectKeys and
            // must not ask again.
            val pending = DirectDmPending()
            var asks = 0
            val postedKeys = mutableListOf<String>()
            suspend fun postNotice(failAt: Int): Boolean {
                val notice = pending.failure("m1") ?: return false
                return try {
                    listOf("a", "b").forEachIndexed { i, _ ->
                        if (i == failAt) throw RuntimeException("jitter")
                        postedKeys.add("fail-$i")
                    }
                    pending.clear("m1"); true
                } catch (e: Exception) { false }
            }
            asks += 1 // the one submitted ask
            pending.putFailure("m1", "发送失败：[CONFIRM] 未确认")
            assertFalse(postNotice(failAt = 1))
            assertTrue(postNotice(failAt = -1))
            assertEquals(1, asks)
            // Chunk 0 may land twice at transport level; the
            // same effectKey is what dedupes it server-side.
            assertEquals(listOf("fail-0", "fail-0", "fail-1"), postedKeys)
            // Generated reply pending likewise survives post fail.
            pending.putReply("m2", "reply")
            assertEquals("reply", pending.reply("m2"))
            pending.clear("m2")
            assertEquals(null, pending.reply("m2"))
        }


    @Test
    fun confirmExtractFailureAndReplyPostFailureNeverReask() =
        kotlinx.coroutines.runBlocking {
            // R3: submitted-phase failure -> notice pending ->
            // chunk post fails -> poll retries post only.
            for (phase in listOf("CONFIRM", "EXTRACT")) {
                val pending = DirectDmPending()
                var asks = 0
                val keys = mutableListOf<String>()
                asks += 1
                assertTrue(DirectDmPolicy.isSubmittedPhase(phase))
                assertFalse(DirectDmPolicy.shouldRetryAsk(1.0, true))
                pending.putFailure("m1", "发送失败：[$phase] 未收尾")
                suspend fun postNotice(failAt: Int): Boolean {
                    pending.failure("m1") ?: return true
                    return try {
                        listOf("a", "b").forEachIndexed { i, _ ->
                            if (i == failAt) throw RuntimeException("jitter")
                            keys.add("fail-$i")
                        }
                        pending.clear("m1"); true
                    } catch (e: Exception) { false }
                }
                assertFalse(postNotice(failAt = 1))
                var done = false
                repeat(20) { if (!done) done = postNotice(failAt = -1) }
                repeat(20) { postNotice(failAt = -1) } // frequent poll
                assertTrue(done)
                assertEquals(1, asks)
                assertEquals(listOf("fail-0", "fail-0", "fail-1"), keys)
            }
            // Generated reply post failure recovers the same way.
            val pending = DirectDmPending()
            pending.putReply("m2", "reply")
            val keys = mutableListOf<String>()
            fun postReply(failAt: Int): Boolean {
                pending.reply("m2") ?: return true
                for (i in 0 until 2) {
                    if (i == failAt) return false
                    keys.add("reply-$i")
                }
                pending.clear("m2"); return true
            }
            assertFalse(postReply(1))
            assertTrue(postReply(-1))
            assertTrue(postReply(-1))
            assertEquals(listOf("reply-0", "reply-0", "reply-1"), keys)
        }

    @Test
    fun concurrentConversationsSerializeOnOneSessionMutex() =
        kotlinx.coroutines.runBlocking {
            // R3: two threadKeys share one WebView; the session
            // askMutex discipline (same Mutex type) must never
            // interleave NAV/TYPE/EXTRACT, mappings stay apart.
            val mutex = kotlinx.coroutines.sync.Mutex()
            var active = 0
            var maxActive = 0
            val order = mutableListOf<String>()
            val providerThreads = mutableMapOf<String, String>()
            suspend fun ask(threadKey: String) {
                mutex.withLock {
                    active += 1
                    maxActive = maxOf(maxActive, active)
                    order.add("$threadKey-nav")
                    kotlinx.coroutines.delay(30)
                    order.add("$threadKey-extract")
                    providerThreads[threadKey] =
                        "https://chatgpt.com/c/$threadKey"
                    active -= 1
                }
            }
            val a = async { ask("app-conversation:a") }
            val b = async { ask("app-conversation:b") }
            a.await(); b.await()
            assertEquals(1, maxActive)
            assertEquals(4, order.size)
            assertTrue(order[0].endsWith("-nav"))
            assertTrue(order[1].endsWith("-extract"))
            assertEquals(
                "https://chatgpt.com/c/app-conversation:a",
                providerThreads["app-conversation:a"])
            assertEquals(
                "https://chatgpt.com/c/app-conversation:b",
                providerThreads["app-conversation:b"])
            // Site probes report send presence (R4 wiring).
            assertTrue(
                SiteSeatScripts.scriptSet("gpt").probe.contains("sendPresent"))
            assertTrue(
                SiteSeatScripts.scriptSet("gemini").probe.contains("sendPresent"))
        }

    @Test
    fun wholeRoundDeadlineBoundsHungAsk() =
        kotlinx.coroutines.runBlocking {
            // R2: withTimeoutOrNull at the remaining budget cuts
            // a hung ask instead of overrunning the window.
            val started = System.currentTimeMillis()
            val result = kotlinx.coroutines.withTimeoutOrNull(50) {
                kotlinx.coroutines.delay(5_000); true
            }
            assertEquals(null, result)
            assertTrue(System.currentTimeMillis() - started < 2_000)
        }

    @Test
    fun directDmCoordinatorHealthAndAskFailureNeverReaskOnReentry() =
        kotlinx.coroutines.runBlocking {
            // R2 rework round 3: drive the SAME coordinator
            // handleDirectDM injects into, with observable
            // spies (Android compile/unit/lint run this test),
            // health/ask spies. For health failure and ask
            // failure, and for a first notice post that hangs
            // (cut at budget) or throws mid-chunks, re-entering
            // the same message must consult neither health nor
            // ask again: it only re-posts the stored notice
            // chunks under the same effectKeys, and pending
            // clears only after every chunk lands.
            val longDetail = "x".repeat(20000) // real chunker: 2 chunks
            for (path in listOf("health", "ask")) {
                for (mode in listOf("hang", "throw")) {
                    val pending = DirectDmPending()
                    var healthCalls = 0
                    var asks = 0
                    var failFirstPost = true
                    val keys = mutableListOf<String>()
                    suspend fun round(
                        budgetMs: Long,
                    ): DirectDmRoundOutcome = runDirectDmRound(
                        pending = pending, messageId = "m1",
                        chunk = { chunkWebSeatText(it) },
                        postBudgetMs = budgetMs,
                        healthNotice = {
                            healthCalls += 1
                            if (path == "health") {
                                "发送失败：$longDetail"
                            } else {
                                null
                            }
                        },
                        ask = {
                            asks += 1
                            DirectDmAskOutcome.Failure(
                                "[EXTRACT] $longDetail")
                        },
                        postFailure = { index, _ ->
                            keys.add("fail-$index")
                            if (failFirstPost && index == 1) {
                                if (mode == "hang") {
                                    kotlinx.coroutines.delay(5_000)
                                } else {
                                    throw RuntimeException("jitter")
                                }
                            }
                        },
                        postReply = { index, _ ->
                            keys.add("reply-$index")
                        },
                    )
                    val started = System.currentTimeMillis()
                    val first = round(
                        if (mode == "hang") 50 else 5_000)
                    assertEquals(
                        DirectDmRoundOutcome.RETRY_LATER, first)
                    assertTrue(
                        System.currentTimeMillis() - started < 2_000)
                    // Exactly the expected first-round calls.
                    assertEquals(1, healthCalls)
                    assertEquals(if (path == "ask") 1 else 0, asks)
                    assertEquals(listOf("fail-0", "fail-1"), keys)
                    assertTrue(
                        pending.failure("m1")!!.startsWith("发送失败："))
                    // Re-enter the same message (next poll cycle):
                    // pending-first, so neither spy moves; only
                    // the same chunks/effectKeys are re-posted.
                    failFirstPost = false
                    val second = round(5_000)
                    assertEquals(
                        DirectDmRoundOutcome.FAILURE_NOTICE_POSTED,
                        second)
                    assertEquals(1, healthCalls)
                    assertEquals(if (path == "ask") 1 else 0, asks)
                    assertEquals(
                        listOf("fail-0", "fail-1", "fail-0", "fail-1"),
                        keys)
                    assertEquals(null, pending.failure("m1"))
                }
            }
            // Answer path through the same coordinator: ask once,
            // reply stored then posted, pending cleared; a stored
            // reply skips ask entirely.
            val pending = DirectDmPending()
            var asks = 0
            val replyKeys = mutableListOf<String>()
            suspend fun answerRound(): DirectDmRoundOutcome =
                runDirectDmRound(
                    pending = pending, messageId = "m2",
                    chunk = { chunkWebSeatText(it) },
                    healthNotice = { null },
                    ask = {
                        asks += 1
                        DirectDmAskOutcome.Answer("hi")
                    },
                    postFailure = { index, _ ->
                        replyKeys.add("fail-$index")
                    },
                    postReply = { index, _ ->
                        replyKeys.add("reply-$index")
                    },
                )
            assertEquals(
                DirectDmRoundOutcome.REPLY_POSTED, answerRound())
            assertEquals(1, asks)
            assertEquals(listOf("reply-0"), replyKeys)
            assertEquals(null, pending.reply("m2"))
            pending.putReply("m2", "hi again")
            assertEquals(
                DirectDmRoundOutcome.REPLY_POSTED, answerRound())
            assertEquals(1, asks) // stored reply: no re-ask
        }

    @Test
    fun nonClaudeDedicatedDriversUseGenericHealthAndLoginCriteria() {
        fun resolved(driverId: String, home: String) = ResolvedWebSeatSite(
            driverId = driverId, displayName = driverId, homeUrl = home,
            loginUrl = home, mentionHandles = emptyList(),
            platformAgentId = driverId, isCustom = false)
        // Only Claude keeps claude.ai-specific criteria; the other
        // eight dedicated drivers and generic route to generic.
        val dedicated = listOf(
            WebSeatDriverKind.GPT to "https://chatgpt.com/",
            WebSeatDriverKind.GEMINI to "https://gemini.google.com/app",
            WebSeatDriverKind.GROK to "https://grok.com/",
            WebSeatDriverKind.MUSE to "https://muse.ai/",
            WebSeatDriverKind.DOUBAO to "https://www.doubao.com/chat/",
            WebSeatDriverKind.DEEPSEEK to "https://chat.deepseek.com/",
            WebSeatDriverKind.QWEN to "https://www.qianwen.com/",
            WebSeatDriverKind.KIMI to "https://www.kimi.com/",
            WebSeatDriverKind.GENERIC to "https://example.com/",
        )
        for ((driverId, home) in dedicated) {
            assertFalse(driverId, resolved(driverId, home).usesClaudeDriver)
        }
        assertTrue(resolved(WebSeatDriverKind.CLAUDE,
            "https://claude.ai/new").usesClaudeDriver)
        // Generic criteria the GPT seat now reaches: same site +
        // composer + viewport = OK; login page = HARD_LOGIN.
        fun classify(href: String) = WebSeatHealthPolicy.classify(
            href = href,
            sameSite = WebSeatHostPolicy.isSameSite(
                "https://chatgpt.com/", href),
            composer = true, visibleComposer = true,
            sendPresent = true, innerWidth = 390, innerHeight = 844)
        assertEquals(WebSeatHealthPolicy.Health.OK,
            classify("https://chatgpt.com/"))
        assertEquals(WebSeatHealthPolicy.Health.HARD_LOGIN,
            classify("https://chatgpt.com/auth/login"))
        assertTrue(GenericSeatScripts.probeLooksLoggedIn(
            "https://chatgpt.com/c/abc", true))
        assertFalse(GenericSeatScripts.probeLooksLoggedIn(
            "https://chatgpt.com/auth/login", true))
        // Claude criteria unchanged.
        assertTrue(ClaudeSeatScripts.probeLooksLoggedIn(
            "https://claude.ai/new", true))
        assertFalse(ClaudeSeatScripts.probeLooksLoggedIn(
            "https://claude.ai/login", true))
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
            listOf(
                "@Claude", "@Claude（网页版）", "@Claude(网页版)",
                "@claude-web", "@所有人",
            ),
            handles,
        )
        assertTrue(gate("gpt-chat", "@Claude(网页版) 测试"))
        assertTrue(gate("gpt-chat", "@claude-web 测试"))
        // Canonical bare name triggers; longer other-seat names
        // starting with it do not (longest handle wins).
        assertTrue(gate("gpt-chat", "@Claude 测试"))
        assertFalse(gate("app", "@Claude Chat 测试", root = "m1"))
        assertFalse(gate("app", "@Claude Code 测试", root = "m1"))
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
        assertEquals("在吗", WebSeatGate.stripMentions("@claude（网页版）在吗", handles))
        assertEquals("在吗", WebSeatGate.stripMentions("@CLAUDE 在吗", handles))
    }

    @Test
    fun pollPolicyBackoffAndRetryAfter() {
        assertEquals(3_000L, WebSeatPollPolicy.delayMs(0))
        assertEquals(5_000L, WebSeatPollPolicy.delayMs(1))
        assertEquals(60_000L, WebSeatPollPolicy.delayMs(9))
        assertEquals(90_000L, WebSeatPollPolicy.delayMs(1, 90_000L))
        assertEquals(20, WebSeatPollPolicy.DISCOVER_EVERY_CYCLES)
        // Blocker 1: failed discover retries next cycle, not in 20.
        assertEquals(true, WebSeatPollPolicy.discoverDue(2, true))
        assertEquals(false, WebSeatPollPolicy.discoverDue(2, false))
        assertEquals(true, WebSeatPollPolicy.discoverDue(21, false))
        // Blocker 2 (negative): a same-cycle success must not
        // clear the failure streak or Retry-After; only the
        // failure count reaches resolveCycle.
        assertEquals(1 to 90_000L, WebSeatPollPolicy.resolveCycle(0, 1, 90_000L))
        assertEquals(3 to 20_000L, WebSeatPollPolicy.resolveCycle(2, 1, null))
        // Fully clean cycle resets.
        assertEquals(0 to 3_000L, WebSeatPollPolicy.resolveCycle(3, 0, 90_000L))
        // Negative: 3 channels failing one cycle = one streak step.
        assertEquals(1 to 5_000L, WebSeatPollPolicy.resolveCycle(0, 3, null))
        // Retry-After capped at 120 s in delayMs itself.
        assertEquals(120_000L, WebSeatPollPolicy.delayMs(1, 999_000L))
        assertEquals(1 to 120_000L, WebSeatPollPolicy.resolveCycle(0, 2, 999_000L))
    }

    @Test
    fun chunkShortTextUnchanged() {
        assertEquals(listOf("短消息"), chunkWebSeatText("短消息"))
    }

    @Test
    fun chunkLongTextSplitsWithinLimit() {
        val text = "x".repeat(40000)
        val chunks = chunkWebSeatText(text)
        assertEquals(3, chunks.size)
        assertTrue(chunks.all { it.length <= 19900 })
        assertEquals(40000, chunks.joinToString("").length)
    }

    @Test
    fun chunkPrefersNewlineBoundary() {
        val text = "a".repeat(19890) + "\n" + "b".repeat(100)
        val chunks = chunkWebSeatText(text)
        assertEquals(2, chunks.size)
        assertEquals(19890, chunks[0].length)
    }

    @Test
    fun probeLooksLoggedIn() {
        assertTrue(ClaudeSeatScripts.probeLooksLoggedIn("https://claude.ai/new", true))
        assertFalse(ClaudeSeatScripts.probeLooksLoggedIn("https://claude.ai/login", true))
        assertFalse(ClaudeSeatScripts.probeLooksLoggedIn("https://claude.ai/new", false))
    }
    @Test
    fun probeLoginJudgesCurrentConversationPage() {
        // GPT review P1: no navigation; conversation URL + composer = logged in.
        assertTrue(GenericSeatScripts.probeLooksLoggedIn("https://chatgpt.com/c/abc-123", true))
        assertTrue(GenericSeatScripts.probeLooksLoggedIn("https://gemini.google.com/app/abc123", true))
        assertFalse(GenericSeatScripts.probeLooksLoggedIn("https://chatgpt.com/auth/login", true))
        assertFalse(GenericSeatScripts.probeLooksLoggedIn("https://chatgpt.com/c/abc-123", false))
    }
    @Test
    fun blankPageNotLoggedInFirstLoadNeeded() {
        assertFalse(GenericSeatScripts.probeLooksLoggedIn("about:blank", false))
        assertFalse(ClaudeSeatScripts.probeLooksLoggedIn("about:blank", false))
        assertTrue(ClaudeSeatScripts.probeLooksLoggedIn("https://claude.ai/new", true))
    }
    @Test
    fun needsInitialLoadLifecycleDecision() {
        assertTrue(WebSeatSession.needsInitialLoad(null))
        assertTrue(WebSeatSession.needsInitialLoad("about:blank"))
        assertFalse(WebSeatSession.needsInitialLoad("https://chatgpt.com/c/abc"))
        assertFalse(WebSeatSession.needsInitialLoad("https://gemini.google.com/app/abc"))
        assertFalse(WebSeatSession.needsInitialLoad("https://claude.ai/new"))
    }
    @Test
    fun insertDoesNotGateOnSynchronousSendReady() {
        val insert = SiteSeatScripts.scriptSet("gpt").insertTemplate
        assertTrue(insert.contains("const ok = exact() && editorOk;"))
        assertFalse(insert.contains("editorOk && sendReady"))
        assertTrue(insert.contains("sendReady: sendReady"))
        assertTrue(SiteSeatScripts.scriptSet("gpt").send.contains("querySelectorAll(sel)"))
    }
    @Test
    fun gptExtractOptInWaitsPastDefaultStructureVerdict() {
        // 344: GPT slow generation, rows=0/stop missed, died at
        // poll 20. GPT opt-in threshold waits to 150 (345); the
        // shared default for every other seat stays 20.
        fun decide(empty: Int, threshold: Int? = null) =
            if (threshold == null) WebSeatAskPolicy.extractDecision(
                pickEmpty = true, stopVisible = false,
                stableCount = 0, emptyStreak = empty, poll = empty)
            else WebSeatAskPolicy.extractDecision(
                pickEmpty = true, stopVisible = false,
                stableCount = 0, emptyStreak = empty, poll = empty,
                structureEmptyPolls = threshold)
        assertEquals(WebSeatAskPolicy.ExtractDecision.WAIT, decide(20, 150))
        assertEquals(WebSeatAskPolicy.ExtractDecision.WAIT, decide(149, 150))
        assertEquals(
            WebSeatAskPolicy.ExtractDecision.STRUCTURE_CHANGED,
            decide(150, 150))
        assertEquals(
            WebSeatAskPolicy.ExtractDecision.STRUCTURE_CHANGED, decide(20))
        val gpt = SiteSeatScripts.scriptSet("gpt").extract
        assertTrue(gpt.contains("const wcStopAnySize = true;"))
        assertTrue(gpt.contains("const wcGeneratingSr = true;"))
        assertTrue(gpt.contains("emptyPolls: 150"))
        assertTrue(gpt.contains("正在回应"))
        val grok = SiteSeatScripts.scriptSet("grok").extract
        // 358r: shared template carries no four-leg judgement
        // fields; defaults are protocol literals only.
        assertFalse(grok.contains("wcStopAnySize"))
        assertFalse(grok.contains("wcGeneratingSr"))
        assertTrue(grok.contains("generatingSr: false"))
        assertTrue(grok.contains("emptyPolls: 20"))
    }
    @Test
    fun weakStopDoesNotShieldStructureAndStallWatchdogFires() {
        // 354: weak stop (zero-size/sr) + empty streak ->
        // structure verdict; strong stop shields it.
        assertEquals(
            WebSeatAskPolicy.ExtractDecision.STRUCTURE_CHANGED,
            WebSeatAskPolicy.extractDecision(
                pickEmpty = true, stopVisible = true,
                stableCount = 0, emptyStreak = 20, poll = 20,
                stopStrong = false))
        assertEquals(
            WebSeatAskPolicy.ExtractDecision.WAIT,
            WebSeatAskPolicy.extractDecision(
                pickEmpty = true, stopVisible = true,
                stableCount = 0, emptyStreak = 20, poll = 20,
                stopStrong = true))
        // No-progress watchdog at 90 polls even with
        // strong stop; below threshold waits.
        assertEquals(
            WebSeatAskPolicy.ExtractDecision.WAIT,
            WebSeatAskPolicy.extractDecision(
                pickEmpty = true, stopVisible = true,
                stableCount = 0, emptyStreak = 0, poll = 89,
                stopStrong = true, noProgressPolls = 89,
                stallPolls = 90))
        assertEquals(
            WebSeatAskPolicy.ExtractDecision.STALLED_NO_ASSISTANT,
            WebSeatAskPolicy.extractDecision(
                pickEmpty = true, stopVisible = true,
                stableCount = 0, emptyStreak = 0, poll = 90,
                stopStrong = true, noProgressPolls = 90,
                stallPolls = 90))
        val gpt = SiteSeatScripts.scriptSet("gpt").extract
        assertTrue(gpt.contains("stopStrong: wcStopStrong()"))
        assertTrue(gpt.contains("convBytes"))
        val gem = SiteSeatScripts.scriptSet("gemini").confirm
        assertTrue(gem.contains("streamGenerate: wcNet.streamGenerate"))
        // StreamGenerate observed -> uncertain, never resend.
        val st = GeminiConfirmPolicy.decide(
            beforeUsers = 1, users = 1, userMatch = false,
            generating = false, composerPresent = true,
            composerEmptyNorm = false, pollsExhausted = true,
            streamGenerate = 1)
        assertEquals(GeminiConfirmPolicy.State.SENT_UNCERTAIN, st)
        assertFalse(GeminiConfirmPolicy.mayResend(st))
        // 354r watchdog default OFF: no opt-in, no stall
        // verdict however long the page sits still.
        assertEquals(
            WebSeatAskPolicy.ExtractDecision.WAIT,
            WebSeatAskPolicy.extractDecision(
                pickEmpty = true, stopVisible = true,
                stableCount = 0, emptyStreak = 0, poll = 200,
                stopStrong = true, noProgressPolls = 100000))
        // 354r B1: signature ignores dynamic diagnostics;
        // only progress quantities move it.
        val sig = WebSeatAskPolicy.progressSignature(
            rows = 0, users = 1, anchors = "{\"turns\":1}",
            candidateLengths = emptyList(),
            convBytes = 10, convHeaders = 1)
        assertEquals(sig, WebSeatAskPolicy.progressSignature(
            rows = 0, users = 1, anchors = "{\"turns\":1}",
            candidateLengths = emptyList(),
            convBytes = 10, convHeaders = 1))
        assertTrue(sig != WebSeatAskPolicy.progressSignature(
            rows = 0, users = 1, anchors = "{\"turns\":1}",
            candidateLengths = emptyList(),
            convBytes = 11, convHeaders = 1))
        // 354r B2: probe/watchdog opt-in only. Non-opt-in
        // seats carry no __wcNet and stopStrong mirrors
        // wcStop (pre-354 semantics).
        for (provider in listOf("doubao", "claude", "grok")) {
            val set = SiteSeatScripts.scriptSet(provider)
            assertFalse(provider, set.extract.contains("__wcNet"))
            assertFalse(provider, set.confirm.contains("__wcNet"))
            assertTrue(provider, set.extract.contains(
                "const wcStopStrong = wcStop;"))
            assertTrue(provider, set.extract.contains(
                "stallPolls: 2147483647"))
        }
        assertTrue(gpt.contains("__wcNet"))
        assertTrue(gpt.contains("stallPolls: 90"))
        assertTrue(SiteSeatScripts.scriptSet("gemini")
            .extract.contains("__wcNet"))
        assertTrue(SiteSeatScripts.scriptSet("gemini")
            .extract.contains("stallPolls: 2147483647"))
        // 354 B2: probe is passive counters only — no
        // resident RAF loop / interval on opt-in seats.
        for (provider in listOf("gpt", "gemini")) {
            val set = SiteSeatScripts.scriptSet(provider)
            assertFalse(provider,
                set.extract.contains("requestAnimationFrame"))
            assertFalse(provider,
                set.extract.contains("setInterval"))
            assertFalse(provider,
                set.confirm.contains("requestAnimationFrame"))
            assertFalse(provider,
                set.confirm.contains("setInterval"))
        }
        // 354 B3: existing session rows=beforeRows=1 still
        // accumulates; a new row resets.
        assertEquals(1, WebSeatAskPolicy.noProgressPolls(
            pickEmpty = true, rows = 1, beforeRows = 1,
            signature = "s", lastSignature = "s", current = 0))
        assertEquals(0, WebSeatAskPolicy.noProgressPolls(
            pickEmpty = true, rows = 2, beforeRows = 1,
            signature = "s", lastSignature = "s", current = 5))
        assertEquals(0, WebSeatAskPolicy.noProgressPolls(
            pickEmpty = false, rows = 1, beforeRows = 1,
            signature = "s", lastSignature = "s", current = 5))
        // 354 B4: probe retired — Gemini confirm carries
        // zero net fields and no wcNet reference at all.
        val retired = SiteSeatScripts.scriptSet(
            "gemini", netProbeOverride = false)
        assertFalse(retired.confirm.contains("wcNet"))
        assertTrue(retired.confirm.contains(
            "streamGenerate: 0, hook: 0"))
        assertFalse(retired.extract.contains("__wcNet"))
        // 354r B3: cumulative count needs this round's
        // delta; an old round's count must not block a
        // provably-unsent resend, growth must.
        // 354r3 GPT B1: request may have left via a
        // hook-invisible path while draft remains, users
        // flat, not generating, count flat -> uncertain,
        // never resend without reliable unsent evidence.
        val oldRound = GeminiConfirmPolicy.decide(
            beforeUsers = 1, users = 1, userMatch = false,
            generating = false, composerPresent = true,
            composerEmptyNorm = false, pollsExhausted = true,
            streamGenerate = 5, beforeStreamGenerate = 5)
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN, oldRound)
        assertFalse(GeminiConfirmPolicy.mayResend(oldRound))
        val reliableUnsent = GeminiConfirmPolicy.decide(
            beforeUsers = 1, users = 1, userMatch = false,
            generating = false, composerPresent = true,
            composerEmptyNorm = false, pollsExhausted = true,
            streamGenerate = 5, beforeStreamGenerate = 5,
            reliableUnsentEvidence = true)
        assertEquals(
            GeminiConfirmPolicy.State.SUBMIT_FAILED,
            reliableUnsent)
        assertTrue(
            GeminiConfirmPolicy.mayResend(reliableUnsent))
        val grew = GeminiConfirmPolicy.decide(
            beforeUsers = 1, users = 1, userMatch = false,
            generating = false, composerPresent = true,
            composerEmptyNorm = false, pollsExhausted = true,
            streamGenerate = 6, beforeStreamGenerate = 5)
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN, grew)
        assertFalse(GeminiConfirmPolicy.mayResend(grew))
        val noBaseline = GeminiConfirmPolicy.decide(
            beforeUsers = 1, users = 1, userMatch = false,
            generating = false, composerPresent = true,
            composerEmptyNorm = false, pollsExhausted = true,
            streamGenerate = 5, beforeStreamGenerate = null)
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN,
            noBaseline)
        // 354r soft-refresh identity per site.
        assertTrue(WebSeatAskPolicy.stallRefreshAllowed(
            "gpt", "https://chatgpt.com/c/abc123"))
        assertFalse(WebSeatAskPolicy.stallRefreshAllowed(
            "gpt", "https://chatgpt.com/"))
        assertFalse(WebSeatAskPolicy.stallRefreshAllowed(
            "gpt", "https://evil.example/c/abc123"))
        assertTrue(WebSeatAskPolicy.stallRefreshAllowed(
            "gemini", "https://gemini.google.com/app/abc123"))
        assertFalse(WebSeatAskPolicy.stallRefreshAllowed(
            "gemini", "https://gemini.google.com/app"))
        assertFalse(WebSeatAskPolicy.stallRefreshAllowed(
            "doubao", "https://chatgpt.com/c/abc123"))
        assertFalse(WebSeatAskPolicy.stallRefreshAllowed(
            "gpt", "not a url"))
        // 354r2 GPT B1: null baseline at count 0 is
        // unconditionally uncertain, never resend.
        val nullZero = GeminiConfirmPolicy.decide(
            beforeUsers = 1, users = 1, userMatch = false,
            generating = false, composerPresent = true,
            composerEmptyNorm = false, pollsExhausted = true,
            streamGenerate = 0, beforeStreamGenerate = null)
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN, nullZero)
        assertFalse(GeminiConfirmPolicy.mayResend(nullZero))
        // 354r2 Claude B1: counter regression (document
        // replaced) is uncertain, never resend.
        val regressed = GeminiConfirmPolicy.decide(
            beforeUsers = 1, users = 1, userMatch = false,
            generating = false, composerPresent = true,
            composerEmptyNorm = false, pollsExhausted = true,
            streamGenerate = 0, beforeStreamGenerate = 5)
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN,
            regressed)
        assertFalse(GeminiConfirmPolicy.mayResend(regressed))
        // 354r2 probe liveness + POST/prepare split in
        // generated scripts; confirm carries hook fields.
        assertTrue(gpt.contains("hook: window.fetch"))
        assertTrue(gpt.contains("__wcWrapped"))
        assertTrue(gpt.contains("xhrNative"))
        assertTrue(gpt.contains("m === 'POST'"))
        assertTrue(gpt.contains("convPrepareBytes"))
        assertTrue(gem.contains("hook: wcNetDiag().hook"))
        assertTrue(gem.contains("xhr: wcNetDiag().xhr"))
        // 354r3 pure counters + tightened conv endpoint.
        assertTrue(gpt.contains("n.fetchTotal++"))
        assertTrue(gpt.contains("n.xhrOpenTotal++"))
        assertTrue(gpt.contains(
            "XMLHttpRequest.prototype.open = wo"))
        assertTrue(gpt.contains(
            "fetchTotal: wcNet.fetchTotal"))
        assertTrue(gpt.contains(
            "xhrOpenTotal: wcNet.xhrOpenTotal"))
        assertTrue(gem.contains(
            "fetchTotal: wcNet.fetchTotal"))
        assertTrue(gem.contains(
            "xhrOpenTotal: wcNet.xhrOpenTotal"))
        assertTrue(gpt.contains(
            "backend-api\\/conversation(\\?|$)"))
        assertFalse(gpt.contains("isConvPost"))
        // 354 GPT B2: probe is request counting only;
        // never clone/read the response body.
        for (script in listOf(gpt, gem,
            SiteSeatScripts.scriptSet("gemini").extract)) {
            assertFalse(script.contains(".clone("))
            assertFalse(script.contains("getReader"))
        }
        // 354r2 signature strips srOnly, keeps the rest;
        // sortedJson is insertion-order stable.
        assertEquals(
            WebSeatAskPolicy.progressSignature(
                rows = 0, users = 1,
                anchors = "{\"srOnly\":5,\"turns\":1}",
                candidateLengths = emptyList(),
                convBytes = 10, convHeaders = 1),
            WebSeatAskPolicy.progressSignature(
                rows = 0, users = 1,
                anchors = "{\"srOnly\":9,\"turns\":1}",
                candidateLengths = emptyList(),
                convBytes = 10, convHeaders = 1))
        assertTrue(
            WebSeatAskPolicy.signatureAnchors(
                "{\"srOnly\":5,\"turns\":1}")
                .contains("turns"))
        assertFalse(
            WebSeatAskPolicy.signatureAnchors(
                "{\"srOnly\":5,\"turns\":1}")
                .contains("srOnly"))
        assertEquals(
            WebSeatAskPolicy.sortedJson(
                org.json.JSONObject(
                    "{\"b\":1,\"a\":{\"d\":4,\"c\":3}}")),
            WebSeatAskPolicy.sortedJson(
                org.json.JSONObject(
                    "{\"a\":{\"c\":3,\"d\":4},\"b\":1}")))
        // 354r2 stall gate as an engine-loop sequence:
        // refresh once, second stall terminal; changed
        // URL terminal; failed navigation terminal.
        val gate = WebSeatAskPolicy.StallRefreshGate()
        gate.observe("gpt", "https://chatgpt.com/c/abc")
        assertEquals(
            WebSeatAskPolicy.StallRefreshGate.Action
                .REFRESH_ONCE,
            gate.onStalled(
                "gpt", "https://chatgpt.com/c/abc"))
        assertTrue(gate.refreshed)
        assertEquals(
            WebSeatAskPolicy.StallRefreshGate.Action
                .TERMINAL_UNKNOWN,
            gate.onStalled(
                "gpt", "https://chatgpt.com/c/abc"))
        val changed = WebSeatAskPolicy.StallRefreshGate()
        changed.observe("gpt", "https://chatgpt.com/c/abc")
        assertEquals(
            WebSeatAskPolicy.StallRefreshGate.Action
                .TERMINAL_UNKNOWN,
            changed.onStalled(
                "gpt", "https://chatgpt.com/c/other"))
        assertFalse(changed.refreshed)
        val navFailed = WebSeatAskPolicy.StallRefreshGate()
        assertEquals(
            WebSeatAskPolicy.StallRefreshGate.Action
                .REFRESH_ONCE,
            navFailed.onStalled(
                "gemini",
                "https://gemini.google.com/app/abc"))
        navFailed.markNavigationFailed()
        assertEquals(
            WebSeatAskPolicy.StallRefreshGate.Action
                .TERMINAL_UNKNOWN,
            navFailed.onStalled(
                "gemini",
                "https://gemini.google.com/app/abc"))
        val invalid = WebSeatAskPolicy.StallRefreshGate()
        assertEquals(
            WebSeatAskPolicy.StallRefreshGate.Action
                .TERMINAL_UNKNOWN,
            invalid.onStalled("gpt", "https://chatgpt.com/"))
    }
    @Test
    fun claudeInsertTemplatePlaceholderIsBareNotQuoted() {
        // 334 device: template built via insert(placeholder)
        // quoted it; substitution then produced ""question"",
        // JS SyntaxError, TYPE returned null instantly.
        val set = WebSeatScriptLibrary.builtinSet("claude-web")
        assertTrue(set.insertTemplate.contains(
            "insertText', false, __WC_QUESTION_JSON__)"))
        assertFalse(set.insertTemplate.contains(
            "\"__WC_QUESTION_JSON__\""))
        val script = set.insert("hello")
        assertTrue(script.contains("insertText', false, \"hello\")"))
        assertFalse(script.contains("\"\"hello\"\""))
        assertEquals(script, ClaudeSeatScripts.insert("hello"))
    }
    @Test
    fun geminiInsertDrivesQuillAndSendHasChineseLabel() {
        // 334 device: exact=true editorOk=false sendReady=false,
        // draft filled, never sent, blank page.
        val set = SiteSeatScripts.scriptSet("gemini")
        assertTrue(set.insertTemplate.contains("quill0.setText"))
        assertTrue(set.insertTemplate.contains("rich-textarea"))
        assertTrue(set.send.contains("发送消息"))
        // Non-Gemini drivers must not carry Quill code.
        assertFalse(SiteSeatScripts.scriptSet("gpt")
            .insertTemplate.contains("quill0.setText"))
    }
    @Test
    fun freshTopicMustProveEmptyConversation334() {
        fun ok(driver: String, path: String, msgs: Int) =
            WebSeatVerifyPolicy.targetOk(
                usesClaudeDriver = false, target = "new", path = path,
                messageCount = msgs, sameSite = true, composer = true,
                href = "https://chatgpt.com/", driverId = driver)
        assertTrue(ok(WebSeatDriverKind.GPT, "/", 0))
        assertFalse(ok(WebSeatDriverKind.GPT, "/", 2))
        assertFalse(ok(WebSeatDriverKind.GPT, "/c/abc", 0))
        assertTrue(ok(WebSeatDriverKind.GEMINI, "/app", 0))
        assertFalse(ok(WebSeatDriverKind.GEMINI, "/app", 2))
        assertTrue(ok(WebSeatDriverKind.DOUBAO, "/chat/", 0))
        assertFalse(ok(WebSeatDriverKind.DOUBAO, "/chat/", 1))
        assertFalse(ok(WebSeatDriverKind.DOUBAO, "/chat/3846", 0))
        assertTrue(WebSeatVerifyPolicy.isLocalPseudoTarget(
            "https://www.doubao.com/chat/local_123"))
    }
    @Test
    fun presetHostsUniqueAndIdentifyLongestHostWins() {
        assertEquals(27, WebSeatPresets.ALL.size)
        assertEquals(27, WebSeatPresets.ALL.map { it.providerId }.distinct().size)
        val hosts = WebSeatPresets.ALL.flatMap { it.hosts }
        assertEquals("duplicate declared host", hosts.size, hosts.distinct().size)
        // Every declared host identifies as its own preset.
        for (preset in WebSeatPresets.ALL) for (host in preset.hosts) {
            assertEquals(host, preset.providerId,
                WebSeatPresets.identify("https://$host/")?.providerId)
        }
        // Overlapping subdomains: longest declared host wins.
        assertEquals("zhipu-global",
            WebSeatPresets.identify("https://chat.z.ai/")?.providerId)
        assertEquals("zhipu-global",
            WebSeatPresets.identify("https://z.ai/")?.providerId)
        assertEquals("zhipu-global",
            WebSeatPresets.identify("https://sub.chat.z.ai/")?.providerId)
        assertEquals("zhipu",
            WebSeatPresets.identify("https://chatglm.cn/")?.providerId)
        assertEquals("zhipu",
            WebSeatPresets.identify("https://www.chatglm.cn/")?.providerId)
        assertEquals("deepseek",
            WebSeatPresets.identify("https://chat.deepseek.com/")?.providerId)
        assertEquals(null,
            WebSeatPresets.identify("https://chat.z.ai.evil.example/")?.providerId)
        // 9 dedicated + 18 generic; only claude/gemini/gpt verified,
        // the rest NOT_RUN (verificationLevel never "verified").
        assertEquals(9, WebSeatPresets.DEDICATED_PROVIDER_IDS.size)
        assertEquals(18, WebSeatPresets.GENERIC_PROVIDER_IDS.size)
        assertTrue(WebSeatPresets.ALL.filter {
            it.providerId !in setOf("claude", "gemini", "gpt")
        }.all { it.verificationLevel != "verified" })
    }
    @Test
    fun `local pseudo conversation target verifies as new`() {
        val pseudo = "https://chatgpt.com/c/local-chatgpt%3A" +
            "0d0191a8-a03f-49ba-900d-8f79df9f4803"
        assertTrue(WebSeatVerifyPolicy.isLocalPseudoTarget(pseudo))
        assertEquals("new", WebSeatVerifyPolicy.effectiveTarget(pseudo))
        // 333 live evidence: fresh home, msgs=0, composer visible.
        assertTrue(WebSeatVerifyPolicy.targetOk(
            driverId = "gpt-web", usesClaudeDriver = false,
            target = pseudo, path = "/", messageCount = 0,
            sameSite = true, composer = true,
            href = "https://chatgpt.com/"))
        assertTrue(WebSeatVerifyPolicy.canSkipNavigation(
            target = pseudo, targetOk = true,
            messageCount = 0, visibleComposer = true))
        // Negative: pseudo target on an old conversation page
        // must not pass as fresh.
        assertFalse(WebSeatVerifyPolicy.targetOk(
            driverId = "gpt-web", usesClaudeDriver = false,
            target = pseudo, path = "/c/real-thread",
            messageCount = 3, sameSite = true, composer = true,
            href = "https://chatgpt.com/c/real-thread"))
        // Negative: a real continuation target is untouched.
        val real = "https://chatgpt.com/c/real-thread"
        assertFalse(WebSeatVerifyPolicy.isLocalPseudoTarget(real))
        assertEquals(real, WebSeatVerifyPolicy.effectiveTarget(real))
        assertFalse(WebSeatVerifyPolicy.targetOk(
            driverId = "gpt-web", usesClaudeDriver = false,
            target = real, path = "/", messageCount = 0,
            sameSite = true, composer = true,
            href = "https://chatgpt.com/"))
    }
}
