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

    @Test
    fun independentLegSpecValuesMatchBaseline358() {
        // 358返修A（iOS mirror
        // testIndependentLegSpecValuesMatchBaseline358）：
        // 四家原有 Spec 字段值逐字段对基线
        // main e0aa11a3cbf5e522ae7dd1c45a2d47537262bc9d
        // (android .../core/webseat/WebSeat.kt SiteSeatScripts
        // Spec 声明默认值 + 各家实例赋值合并后的有效值)。
        // 下表为基线 21 字段全量有效值（列表以换行连接，
        // null/MAX 为字面标记），审查者可对基线文件逐项
        // 核对。本测试解析现行各腿源码 Spec 声明+实例，
        // 断言：保留字段有效值与基线逐字段相等；删除
        // 字段恰为下表 dropped 集合且基线值均为惰性
        // 默认（false/null/20/MAX），唯一例外 netProbe
        // 已迁为 scriptSet(netProbeOverride) 的本腿默认
        // （gpt/gemini=true，doubao/claude=false，与基线
        // 一致）；无新增字段。真机 NOT_RUN。
        val baseline: Map<String, Map<String, String>> = mapOf(
            "gpt" to mapOf(
                "composer" to "#prompt-textarea\n[data-testid=\"prompt-textarea\"]\ndiv[contenteditable=\"true\"]#prompt-textar" +
                    "ea\nform div[contenteditable=\"true\"]",
                "send" to "button[data-testid=\"send-button\"]\n#composer-submit-button\nbutton[aria-label*=\"Send prompt\"" +
                    " i]\nbutton[aria-label*=\"Send\" i]\nbutton[aria-label*=\"发送\"]",
                "stop" to "button[data-testid=\"stop-button\"]\nbutton[aria-label*=\"Stop generating\" i]\nbutton[aria-label*=\"停止生成\"]",
                "replies" to "[data-message-author-role=\"assistant\"] .markdown",
                "gemini" to "false",
                "users" to "[data-message-author-role=\"user\"]",
                "rows" to "[data-message-author-role=\"assistant\"]",
                "rowText" to ".markdown, .prose",
                "strictRowText" to "false",
                "countReliable" to "true",
                "stopAnySize" to "true",
                "generatingSr" to "true",
                "structureEmptyPolls" to "150",
                "sendAnySize" to "false",
                "confirmAnyComposer" to "false",
                "sendBtnJs" to "null",
                "confirmNormalizedEmpty" to "false",
                "rowVisibleFallback" to "false",
                "netProbe" to "true",
                "stallPolls" to "90",
                "riskCircuit" to "true",
            ),
            "doubao" to mapOf(
                "composer" to ".ProseMirror[contenteditable=\"true\"]\ndiv.ProseMirror\ntextarea[placeholder*=\"发消息\"]\ndiv[cont" +
                    "enteditable=\"true\"][aria-label*=\"发消息\"]",
                "send" to "button.bg-dbx-fill-highlight\nbutton[aria-label*=\"发送\"]\nbutton[data-testid*=\"send\" i]",
                "stop" to "button[aria-label*=\"停止生成\"]\nbutton[aria-label*=\"停止\"]\n[role=\"button\"][aria-label*=\"停止\"]\nbutt" +
                    "on[data-testid*=\"stop\" i]",
                "replies" to "[data-testid=\"receive_message\"] [data-testid=\"message_text_content\"]",
                "gemini" to "false",
                "users" to "",
                "rows" to "[data-testid=\"receive_message\"]",
                "rowText" to "[data-testid=\"message_text_content\"]",
                "strictRowText" to "true",
                "countReliable" to "true",
                "stopAnySize" to "true",
                "generatingSr" to "false",
                "structureEmptyPolls" to "75",
                "sendAnySize" to "true",
                "confirmAnyComposer" to "true",
                "sendBtnJs" to "null",
                "confirmNormalizedEmpty" to "true",
                "rowVisibleFallback" to "false",
                "netProbe" to "false",
                "stallPolls" to "MAX",
                "riskCircuit" to "false",
            ),
            "gemini" to mapOf(
                "composer" to "rich-textarea .ql-editor\n.ql-editor[contenteditable=\"true\"]",
                "send" to "button[aria-label=\"Send message\"]\nbutton[aria-label*=\"发送消息\"]\nbutton[aria-label*=\"发送\"]\nbutt" +
                    "on.send-button\nbutton[data-test-id=\"send-button\"]",
                "stop" to "button[aria-label*=\"Stop response\" i]\nbutton[aria-label*=\"停止生成\"]",
                "replies" to "model-response message-content, model-response .model-response-text, .model-response-text",
                "gemini" to "true",
                "users" to "user-query",
                "rows" to "model-response",
                "rowText" to "message-content, .model-response-text",
                "strictRowText" to "false",
                "countReliable" to "true",
                "stopAnySize" to "false",
                "generatingSr" to "false",
                "structureEmptyPolls" to "20",
                "sendAnySize" to "true",
                "confirmAnyComposer" to "true",
                "sendBtnJs" to "const wcGeminiSendReady = el => { if (!el || el.disabled || el.readOnly || el.getAttribute" +
                    "('aria-disabled') === 'true' || el.getAttribute('aria-hidden') === 'true') return false; i" +
                    "f (el.hasAttribute && el.hasAttribute('hidden')) return false; if (el.closest && el.closes" +
                    "t('[hidden],[aria-hidden=\"true\"]')) return false; try { var n = el; while (n) { if ((n.has" +
                    "Attribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && " +
                    "n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n." +
                    "style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !==" +
                    " 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getCompute" +
                    "dStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visib" +
                    "ility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentEl" +
                    "ement; } } catch (e) {} return true; }; const wcSendBtn = () => { const sels = __WC_SEND_S" +
                    "ELS__; var fallback = null; for (var i = 0; i < sels.length; i++) { var els = document.que" +
                    "rySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { var el = els[j]; if (!wcGem" +
                    "iniSendReady(el)) continue; if (wcVis(el)) return el; if (!fallback) fallback = el; } } re" +
                    "turn fallback; };",
                "confirmNormalizedEmpty" to "false",
                "rowVisibleFallback" to "false",
                "netProbe" to "true",
                "stallPolls" to "MAX",
                "riskCircuit" to "false",
            ),
            "claude" to mapOf(
                "composer" to "div[contenteditable=\"true\"]",
                "send" to "button[aria-label*=\"发送消息\"]\nbutton[aria-label*=\"Send message\" i]",
                "stop" to "button[aria-label*=\"Stop\" i]\nbutton[aria-label*=\"停止\"]",
                "replies" to "[data-testid=\"assistant-message\"] [class*=\"standard-markdown\"], [data-testid=\"assistant-message\"] .prose",
                "gemini" to "false",
                "users" to "[data-testid=\"user-message\"]",
                "rows" to "[data-testid=\"assistant-message\"]",
                "rowText" to "[class*=\"standard-markdown\"], .markdown, .prose",
                "strictRowText" to "true",
                "countReliable" to "true",
                "stopAnySize" to "false",
                "generatingSr" to "false",
                "structureEmptyPolls" to "20",
                "sendAnySize" to "false",
                "confirmAnyComposer" to "false",
                "sendBtnJs" to "null",
                "confirmNormalizedEmpty" to "false",
                "rowVisibleFallback" to "true",
                "netProbe" to "false",
                "stallPolls" to "MAX",
                "riskCircuit" to "false",
            ),
        )
        val dropped = mapOf(
            "gpt" to setOf(
                "gemini", "strictRowText", "sendAnySize",
                "confirmAnyComposer", "sendBtnJs",
                "confirmNormalizedEmpty", "rowVisibleFallback",
                "netProbe"),
            "doubao" to setOf(
                "gemini", "generatingSr", "sendBtnJs",
                "rowVisibleFallback", "netProbe", "stallPolls",
                "riskCircuit"),
            "gemini" to setOf(
                "strictRowText", "stopAnySize", "generatingSr",
                "structureEmptyPolls", "confirmNormalizedEmpty",
                "rowVisibleFallback", "netProbe", "stallPolls",
                "riskCircuit"),
            "claude" to setOf(
                "gemini", "stopAnySize", "generatingSr",
                "structureEmptyPolls", "sendAnySize",
                "confirmAnyComposer", "sendBtnJs",
                "confirmNormalizedEmpty", "netProbe",
                "stallPolls", "riskCircuit"),
        )
        val netProbeDefault = mapOf(
            "gpt" to "true", "doubao" to "false",
            "gemini" to "true", "claude" to "false")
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
        fun stripComments(s: String): String {
            val out = StringBuilder()
            var i = 0
            var inStr = false
            while (i < s.length) {
                val c = s[i]
                if (inStr) {
                    out.append(c)
                    if (c == '\\' && i + 1 < s.length) {
                        out.append(s[i + 1]); i++
                    } else if (c == '"') inStr = false
                    i++
                } else if (c == '"') {
                    inStr = true; out.append(c); i++
                } else if (c == '/' && i + 1 < s.length &&
                    s[i + 1] == '/') {
                    while (i < s.length && s[i] != '\n') i++
                } else {
                    out.append(c); i++
                }
            }
            return out.toString()
        }
        fun balancedBody(s: String, openIdx: Int): String {
            var depth = 0
            var inStr = false
            var i = openIdx
            while (i < s.length) {
                val c = s[i]
                if (inStr) {
                    if (c == '\\') i++
                    else if (c == '"') inStr = false
                } else if (c == '"') inStr = true
                else if (c == '(') depth++
                else if (c == ')') {
                    depth--
                    if (depth == 0) {
                        return s.substring(openIdx + 1, i)
                    }
                }
                i++
            }
            throw AssertionError("unbalanced Spec body")
        }
        fun splitTop(s: String, sep: Char): List<String> {
            val parts = mutableListOf<String>()
            var depth = 0
            var inStr = false
            val cur = StringBuilder()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (inStr) {
                    cur.append(c)
                    if (c == '\\' && i + 1 < s.length) {
                        cur.append(s[i + 1]); i++
                    } else if (c == '"') inStr = false
                } else if (c == '"') {
                    inStr = true; cur.append(c)
                } else if (c == '(' || c == '[' || c == '{') {
                    depth++; cur.append(c)
                } else if (c == ')' || c == ']' || c == '}') {
                    depth--; cur.append(c)
                } else if (c == sep && depth == 0) {
                    parts.add(cur.toString()); cur.clear()
                } else cur.append(c)
                i++
            }
            if (cur.toString().isNotBlank()) {
                parts.add(cur.toString())
            }
            return parts.map { it.trim() }
                .filter { it.isNotEmpty() }
        }
        fun decodeString(lit: String): String {
            val t = lit.trim()
            assertTrue("string literal " + t, t.length >= 2 &&
                t.first() == '"' && t.last() == '"')
            val out = StringBuilder()
            var i = 1
            while (i < t.length - 1) {
                val c = t[i]
                if (c == '\\' && i + 1 < t.length - 1) {
                    when (t[i + 1]) {
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '$' -> out.append('$')
                        'u' -> {
                            out.append(
                                t.substring(i + 2, i + 6)
                                    .toInt(16).toChar())
                            i += 4
                        }
                        else -> out.append(t[i + 1])
                    }
                    i += 2
                } else {
                    out.append(c); i++
                }
            }
            return out.toString()
        }
        fun canonValue(raw: String): String {
            val v = raw.trim()
            return when {
                v.startsWith("listOf(") ->
                    splitTop(balancedBody(v, 6), ',')
                        .joinToString("\n") { decodeString(it) }
                v.startsWith("\"") ->
                    splitTop(v, '+')
                        .joinToString("") { decodeString(it) }
                v == "Int.MAX_VALUE" -> "MAX"
                else -> v
            }
        }
        val legFiles = mapOf(
            "gpt" to "GptSeatScripts.kt",
            "doubao" to "DoubaoSeatScripts.kt",
            "gemini" to "GeminiSeatScripts.kt",
            "claude" to "WebSeat.kt")
        for ((leg, fileName) in legFiles) {
            val whole = readSource(fileName)
            val from = if (leg == "claude") {
                whole.indexOf("object ClaudeSeatScripts")
            } else 0
            assertTrue(leg + " source anchor", from >= 0)
            val text = whole.substring(from)
            val declAt = text.indexOf("private data class Spec(")
            assertTrue(leg + " Spec decl", declAt >= 0)
            val declBody = stripComments(
                balancedBody(text, declAt +
                    "private data class Spec".length))
            val defaults = linkedMapOf<String, String>()
            val declared = linkedSetOf<String>()
            for (part in splitTop(declBody, ',')) {
                val m = Regex(
                    "val (\\w+): [^=]+(?:=\\s*(.*))?",
                    RegexOption.DOT_MATCHES_ALL)
                    .matchEntire(part)
                assertTrue(leg + " decl parse " + part, m != null)
                declared.add(m!!.groupValues[1])
                if (m.groupValues[2].isNotEmpty()) {
                    defaults[m.groupValues[1]] =
                        canonValue(m.groupValues[2])
                }
            }
            val instAt = text.indexOf("= Spec(", declAt)
            assertTrue(leg + " Spec instance", instAt >= 0)
            val instBody = stripComments(
                balancedBody(text, instAt + "= Spec".length))
            val effective = LinkedHashMap(defaults)
            for (part in splitTop(instBody, ',')) {
                val eq = part.indexOf('=')
                assertTrue(leg + " inst parse " + part, eq > 0)
                effective[part.substring(0, eq).trim()] =
                    canonValue(part.substring(eq + 1))
            }
            val base = baseline.getValue(leg)
            assertEquals(leg + " baseline field count",
                21, base.size)
            assertEquals(
                leg + " retained+dropped = baseline fields",
                base.keys, declared + dropped.getValue(leg))
            assertTrue(
                leg + " retained/dropped disjoint",
                declared.intersect(dropped.getValue(leg))
                    .isEmpty())
            for (field in declared) {
                assertEquals(
                    leg + "." + field + " vs baseline e0aa11a3",
                    base[field], effective[field])
            }
            for (field in dropped.getValue(leg)) {
                if (field == "netProbe") continue
                assertTrue(
                    leg + "." + field + " dropped inert, " +
                        "baseline=" + base[field],
                    base[field] in
                        setOf("false", "null", "20", "MAX"))
            }
            assertEquals(
                leg + ".netProbe baseline",
                netProbeDefault[leg], base["netProbe"])
            assertTrue(
                leg + " netProbe relocated default in source",
                text.contains(
                    "val netProbe = netProbeOverride ?: " +
                        netProbeDefault[leg]))
        }
    }
}
