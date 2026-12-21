package wherevercode.agent.core.webseat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 四腿独立引擎隔离（Funk 令 GPT / 豆包 / Gemini / Claude
 * 各自独立、不共享判定）：四家 scriptSet 互不相等，本家
 * 签名选择器只出现在本家生成脚本里，共享模板五家
 * （grok / muse / deepseek / qwen / kimi）不带四家签名。
 * 兼容分发与直连路由必须与独立引擎本体逐字段相等。
 */
class WebSeatIndependentEnginesTest {

    private fun allScripts(set: WebSeatScriptSet): String =
        listOf(
            set.probe, set.focusProbe, set.insertTemplate,
            set.send, set.sendEnter, set.confirm, set.extract,
            set.health,
        ).joinToString("\n")

    private fun fourEngines(): Map<String, WebSeatScriptSet> =
        linkedMapOf(
            "gpt" to GptSeatScripts.scriptSet(),
            "doubao" to DoubaoSeatScripts.scriptSet(),
            "gemini" to GeminiSeatScripts.scriptSet(),
            "claude" to ClaudeSeatScripts.scriptSet(),
        )

    @Test
    fun fourEnginesProduceDistinctScriptSets() {
        val engines = fourEngines()
        val names = engines.keys.toList()
        for (i in names.indices) {
            for (j in i + 1 until names.size) {
                assertTrue(
                    names[i] + " vs " + names[j],
                    engines.getValue(names[i]) !=
                        engines.getValue(names[j]),
                )
            }
        }
    }

    @Test
    fun dispatchAndLibraryRouteToIndependentEngines() {
        // 兼容入口 SiteSeatScripts.scriptSet(四家) 分发到
        // 各自独立引擎，含 netProbeOverride 转发。
        assertEquals(
            GptSeatScripts.scriptSet(),
            SiteSeatScripts.scriptSet("gpt"))
        assertEquals(
            DoubaoSeatScripts.scriptSet(),
            SiteSeatScripts.scriptSet("doubao"))
        assertEquals(
            GeminiSeatScripts.scriptSet(),
            SiteSeatScripts.scriptSet("gemini"))
        assertEquals(
            ClaudeSeatScripts.scriptSet(),
            SiteSeatScripts.scriptSet("claude"))
        assertEquals(
            GptSeatScripts.scriptSet(netProbeOverride = false),
            SiteSeatScripts.scriptSet(
                "gpt", netProbeOverride = false))
        assertEquals(
            GeminiSeatScripts.scriptSet(netProbeOverride = false),
            SiteSeatScripts.scriptSet(
                "gemini", netProbeOverride = false))
        // WebSeatScriptLibrary 直连独立引擎。
        assertEquals(
            GptSeatScripts.scriptSet(),
            WebSeatScriptLibrary.builtinSet("gpt-web"))
        assertEquals(
            DoubaoSeatScripts.scriptSet(),
            WebSeatScriptLibrary.builtinSet("doubao-web"))
        assertEquals(
            GeminiSeatScripts.scriptSet(),
            WebSeatScriptLibrary.builtinSet("gemini-web"))
        // Claude 的 library 路由仍是 DM 行流常量，不与
        // 频道流 scriptSet 混同（拆分前行为不变）。
        val claudeDm = WebSeatScriptLibrary.builtinSet("claude-web")
        assertEquals(ClaudeSeatScripts.EXTRACT_LAST, claudeDm.extract)
        assertEquals(ClaudeSeatScripts.CONFIRM, claudeDm.confirm)
        // 未知 provider 仍回落 generic，不借四家判定。
        assertEquals(
            WebSeatScriptLibrary.genericSet(),
            SiteSeatScripts.scriptSet("nope"))
    }

    @Test
    fun signatureSelectorsStayInOwnEngine() {
        val signatures = linkedMapOf(
            "gpt" to listOf(
                "data-message-author-role", "prompt-textarea"),
            "doubao" to listOf(
                "receive_message", "message_text_content"),
            "gemini" to listOf(
                "ql-editor", "model-response", "user-query",
                "rich-textarea"),
            "claude" to listOf(
                "assistant-message", "standard-markdown"),
        )
        val scripts = fourEngines().mapValues { allScripts(it.value) }
        for ((owner, sigs) in signatures) {
            for (sig in sigs) {
                assertTrue(
                    owner + " owns " + sig,
                    scripts.getValue(owner).contains(sig))
                for ((other, text) in scripts) {
                    if (other == owner) continue
                    assertFalse(
                        sig + " leaked into " + other,
                        text.contains(sig))
                }
            }
        }
    }

    @Test
    fun sharedTemplateCarriesNoFourLegSignatures() {
        // GPT 签名取 prompt-textarea / composer-submit-button：
        // data-message-author-role 是 muse 自家 spec 也在用的
        // DOM 约定，不算 GPT 独占签名，故不在此列。
        val fourLegSignatures = listOf(
            "prompt-textarea", "composer-submit-button",
            "receive_message", "message_text_content",
            "ql-editor", "model-response", "user-query",
            "rich-textarea",
            "assistant-message", "standard-markdown",
        )
        for (provider in listOf(
            "grok", "muse", "deepseek", "qwen", "kimi")) {
            val set = SiteSeatScripts.scriptSet(provider)
            val text = allScripts(set)
            for (sig in fourLegSignatures) {
                assertFalse(
                    sig + " leaked into shared " + provider,
                    text.contains(sig))
            }
            // 共享五家仍是各自 spec，不是 generic 回落。
            assertTrue(
                provider + " not generic",
                set.probe !=
                    WebSeatScriptLibrary.genericSet().probe)
        }
    }

    @Test
    fun sharedTemplateSourceCarriesNoFourLegJudgement() {
        // 源码级隔离（358 GPT 返修）：不只看生成脚本，
        // 直接读 SharedSiteSeatScripts 源码段，断言四家
        // 专属 Spec 字段/判定分支/辅助逻辑已彻底移除。
        // SiteSeatScripts 只剩兼容分发，不在断言段内。
        val rel = "app/src/main/java/wherevercode/agent/" +
            "core/webseat/WebSeat.kt"
        var dir: java.io.File? =
            java.io.File(System.getProperty("user.dir"))
        var source: java.io.File? = null
        while (dir != null && source == null) {
            val a = java.io.File(dir, rel)
            val b = java.io.File(
                dir, "src/main/java/wherevercode/agent/" +
                    "core/webseat/WebSeat.kt")
            source = when {
                a.isFile -> a
                b.isFile -> b
                else -> null
            }
            dir = dir.parentFile
        }
        assertTrue("WebSeat.kt source not found", source != null)
        val text = source!!.readText()
        val start = text.indexOf(
            "private object SharedSiteSeatScripts")
        val end = text.indexOf("object GenericReplyPicker")
        assertTrue(start >= 0 && end > start)
        val shared = text.substring(start, end)
        val forbidden = listOf(
            "riskCircuit", "sendBtnJs", "rowVisibleFallback",
            "netProbe", "wcRisk", "wcNet", "__wcNet",
            "StreamGenerate", "backend-api",
            "confirmNormalizedEmpty", "wcDoubaoConfirm",
            "sendAnySize", "confirmAnyComposer",
            "stopAnySize", "strictRowText",
            "structureEmptyPolls", "wcGemini", "geminiDiag",
            "wcStopAny", "wcGenerating", "wcFindQuill",
            "ql-editor", "ql-blank", "rich-textarea",
            "user-query", "prompt-textarea",
            "receive_message", "assistant-message",
            "standard-markdown", "gpt", "doubao",
            "gemini", "claude", "ChatGPT", "Claude", "Doubao")
        for (token in forbidden) {
            assertFalse(
                token + " in shared template source",
                shared.contains(token))
        }
    }

    @Test
    fun independentLegSpecFieldOwnership() {
        // 358 返修阻断3：逐腿 Spec 只保留本家真正使用的字段。
        // 直接读源码 Spec 段（声明到 jsList 前），断言其他腿
        // 专属字段名不出现；本家标志字段必须仍在。
        fun readSource(fileName: String): String {
            var dir: java.io.File? =
                java.io.File(System.getProperty("user.dir"))
            while (dir != null) {
                val a = java.io.File(
                    dir,
                    "app/src/main/java/wherevercode/agent/" +
                        "core/webseat/" + fileName)
                val b = java.io.File(
                    dir,
                    "src/main/java/wherevercode/agent/" +
                        "core/webseat/" + fileName)
                if (a.isFile) return a.readText()
                if (b.isFile) return b.readText()
                dir = dir.parentFile
            }
            throw AssertionError(fileName + " source not found")
        }
        fun specSegment(text: String, from: Int = 0): String {
            val start = text.indexOf(
                "private data class Spec(", from)
            val end = text.indexOf("private fun jsList", start)
            assertTrue(start >= 0 && end > start)
            return text.substring(start, end)
        }
        val webSeat = readSource("WebSeat.kt")
        val claudeAt = webSeat.indexOf("object ClaudeSeatScripts")
        assertTrue(claudeAt >= 0)
        val legs = listOf(
            Triple(
                "gpt",
                specSegment(readSource("GptSeatScripts.kt")),
                listOf(
                    "gemini", "strictRowText", "sendAnySize",
                    "confirmAnyComposer", "sendBtnJs",
                    "confirmNormalizedEmpty", "rowVisibleFallback",
                    "netProbe")),
            Triple(
                "doubao",
                specSegment(readSource("DoubaoSeatScripts.kt")),
                listOf(
                    "gemini", "generatingSr", "sendBtnJs",
                    "rowVisibleFallback", "netProbe", "stallPolls",
                    "riskCircuit")),
            Triple(
                "gemini",
                specSegment(readSource("GeminiSeatScripts.kt")),
                listOf(
                    "strictRowText", "stopAnySize", "generatingSr",
                    "structureEmptyPolls", "confirmNormalizedEmpty",
                    "rowVisibleFallback", "netProbe", "stallPolls",
                    "riskCircuit")),
            Triple(
                "claude",
                specSegment(webSeat, claudeAt),
                listOf(
                    "gemini", "stopAnySize", "generatingSr",
                    "structureEmptyPolls", "sendAnySize",
                    "confirmAnyComposer", "sendBtnJs",
                    "confirmNormalizedEmpty", "netProbe",
                    "stallPolls", "riskCircuit")),
        )
        val ownField = mapOf(
            "gpt" to "riskCircuit",
            "doubao" to "confirmNormalizedEmpty",
            "gemini" to "sendBtnJs",
            "claude" to "rowVisibleFallback",
        )
        for ((leg, segment, forbidden) in legs) {
            for (field in forbidden) {
                assertFalse(
                    leg + " Spec must not declare " + field,
                    segment.contains(field))
            }
            assertTrue(
                leg + " Spec keeps own " + ownField[leg],
                segment.contains(ownField[leg]!!))
        }
    }
}
