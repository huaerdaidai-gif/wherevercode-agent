package wherevercode.agent.ui

import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import wherevercode.agent.R

@RunWith(RobolectricTestRunner::class)
class ChatTurnViewTest {

    private fun texts(root: View): List<TextView> {
        val out = mutableListOf<TextView>()
        fun walk(view: View) {
            if (view is TextView) out += view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index))
            }
        }
        walk(root)
        return out
    }

    private fun icon(root: View, description: String): ImageView? {
        var found: ImageView? = null
        fun walk(view: View) {
            if (view is ImageView && view.contentDescription?.toString() == description) {
                found = view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index))
            }
        }
        walk(root)
        return found
    }

    private fun described(root: View, description: String): View? {
        var found: View? = null
        fun walk(view: View) {
            if (view.contentDescription?.toString() == description) found = view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index))
            }
        }
        walk(root)
        return found
    }

    /** 只收整条祖先链都 VISIBLE 的 TextView 文本（折叠起来的卡片不算）。 */
    private fun visibleTexts(root: View): List<String> {
        val out = mutableListOf<String>()
        fun shown(view: View): Boolean {
            var current: View? = view
            while (current != null) {
                if (current.visibility != View.VISIBLE) return false
                current = current.parent as? View
            }
            return true
        }
        fun walk(view: View) {
            if (view is TextView && shown(view)) out += view.text.toString()
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index))
            }
        }
        walk(root)
        return out
    }

    private fun doneTurn(
        id: String = "turn-1",
        userText: String = "读 README",
        assistantText: String = "最终答案",
        statusNote: String? = null,
        attachments: List<ChatAttachmentUi> = emptyList(),
        notes: List<String> = emptyList(),
        status: TurnStatus = TurnStatus.DONE,
        toolCalls: List<ChatToolCallUi> = emptyList(),
        speaker: String = "",
        speakerIsBrain: Boolean = true,
        usage: TurnUsage? = null,
        routeLabel: String? = null,
        reasoning: String = "",
        elapsedSeconds: Long? = 12,
        taskAttribution: TurnTaskAttribution? = null,
    ): ChatTurnUi = ChatTurnUi(
        id = id,
        userText = userText,
        assistantText = assistantText,
        reasoning = reasoning,
        protocolRedacted = false,
        toolCalls = toolCalls,
        notes = notes,
        status = status,
        error = null,
        revision = 1,
        statusNote = statusNote,
        elapsedSeconds = elapsedSeconds,
        attachments = attachments,
        usage = usage,
        speaker = speaker,
        speakerIsBrain = speakerIsBrain,
        routeLabel = routeLabel,
        taskAttribution = taskAttribution,
    )

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.Theme_WhereverCode,
    )

    @Test
    fun `assistant bubble contains prose only - tool call and result are separate views`() {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.Theme_WhereverCode,
        )
        val view = ChatTurnView(context)
        view.bind(
            ChatTurnUi(
                id = "turn-1",
                userText = "读 README",
                assistantText = "最终答案",
                reasoning = "先看看目录",
                protocolRedacted = true,
                toolCalls = listOf(
                    ChatToolCallUi(
                        id = "call-1",
                        name = "read_file",
                        args = "{\n  \"path\": \"README.md\"\n}",
                        status = ToolCallStatus.SUCCESS,
                        resultSummary = "读取成功，42 字节",
                    ),
                ),
                notes = emptyList(),
                status = TurnStatus.DONE,
                error = null,
                revision = 1,
            ),
        )

        val rendered = texts(view)
        val assistant = rendered.filter { it.text.toString() == "最终答案" }
        assertTrue("assistant prose should be exactly one bubble", assistant.size == 1)
        assertFalse(assistant.single().text.toString().contains("read_file"))
        assertFalse(assistant.single().text.toString().contains("README.md"))
        // 中间区（2026-12-13）：过程收成一行「已处理 Ns」，原始工具名/
        // 协议隔离等内部字段不外露；步骤展开体内是中文动作标签。
        assertFalse(rendered.any { it.text.toString() == "read_file" })
        assertTrue(rendered.any { it.text.toString().contains("README.md") })
        assertTrue(rendered.any { it.text.toString().contains("读取成功") })
        assertTrue(rendered.any { it.text.toString().contains("思考过程") })
        assertFalse(rendered.any { it.text.toString().contains("已隔离原始工具协议") })
        assertFalse(rendered.any { it.text.toString().contains("DSML") })
        assertFalse(assistant.single().text.toString().contains("DSML"))
        // 结论正文直露：无气泡卡背景。
        assertNull(assistant.single().background)
    }

    @Test
    fun `user-only turn does not render an empty agent header`() {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.Theme_WhereverCode,
        )
        val view = ChatTurnView(context)
        view.bind(
            ChatTurnUi(
                id = "turn-user",
                userText = "只发一句话",
                assistantText = "",
                reasoning = "",
                protocolRedacted = false,
                toolCalls = emptyList(),
                notes = emptyList(),
                status = TurnStatus.DONE,
                error = null,
                revision = 1,
            ),
        )

        val rendered = texts(view).map { it.text.toString() }
        assertTrue(rendered.contains("只发一句话"))
        assertFalse(rendered.contains("AGENT"))
        assertFalse(rendered.contains("完成"))
    }

    @Test
    fun `error turns show an explicit error card, not a blank bubble`() {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.Theme_WhereverCode,
        )
        val view = ChatTurnView(context)
        view.bind(
            ChatTurnUi(
                id = "turn-2",
                userText = "执行",
                assistantText = "",
                reasoning = "",
                protocolRedacted = false,
                toolCalls = emptyList(),
                notes = emptyList(),
                status = TurnStatus.ERROR,
                error = "deepseek_http_500：服务不可用",
                revision = 1,
            ),
        )

        val rendered = texts(view)
        assertTrue(rendered.any { it.text.toString().contains("deepseek_http_500") })
        assertTrue(rendered.any { it.text.toString() == "失败" })
    }

    @Test
    fun `finished turn shows one action icon row and no usage line`() {
        val view = ChatTurnView(themedContext(), onCopy = {}, onRegenerate = {})
        view.bind(doneTurn(id = "turn-meta"))

        // WhereverCode 聊天清理 20261111：用量行已拿掉（用量是技术细节，不占聊天
        // 位置）；回复下方是一排小图标，不再是文字链接。
        val rendered = texts(view).map { it.text.toString() }
        assertFalse(rendered.any { it.contains("用量") })
        assertFalse(rendered.any { it == "复制" })
        assertFalse(rendered.any { it == "重新生成" })
        // 固定序：复制 / 反馈(赞) / 踩 / 朗读 / 分享 / 重新生成；
        // 更多无真支持动作不显示。
        val descriptions = listOf("复制", "反馈", "踩", "朗读", "分享", "重新生成")
        val icons = descriptions.map { icon(view, it) }
        icons.forEach { assertTrue(it != null) }
        assertNull(icon(view, "更多"))
        val parent = icons.first()!!.parent as ViewGroup
        assertTrue(parent.visibility == View.VISIBLE)
        icons.forEach { assertTrue(it!!.parent == parent) }
        val order = (0 until parent.childCount).map {
            parent.getChildAt(it).contentDescription?.toString()
        }
        assertEquals(descriptions, order)
    }

    @Test
    fun `running turn hides the action icon row`() {
        val view = ChatTurnView(themedContext(), onCopy = {}, onRegenerate = {})
        view.bind(
            doneTurn(
                id = "turn-running",
                userText = "执行",
                assistantText = "半截回复",
                status = TurnStatus.RUNNING,
            ),
        )

        // 运行中整行不建（不支持中途复制半截回复），图标不存在。
        assertNull(icon(view, "复制"))
    }

    @Test
    fun `running turn shows only the latest status note as one line`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-status",
                userText = "帮我开发一个计算器",
                assistantText = "",
                statusNote = "Manus 任务已创建，正在执行…",
                status = TurnStatus.RUNNING,
            ),
        )

        // 进行中的状态只占一行：最新一条出现，旧状态不贴成气泡。
        val rendered = texts(view).map { it.text.toString() }
        assertEquals(1, rendered.count { it == "Manus 任务已创建，正在执行…" })
        assertFalse(rendered.any { it == "正在向 Manus 发送跟进消息…" })
    }

    @Test
    fun `finished turn drops the status line when the reply arrives`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-status-done",
                statusNote = "Manus 任务已创建，正在执行…",
            ),
        )
        val rendered = texts(view).map { it.text.toString() }
        assertFalse(rendered.any { it == "Manus 任务已创建，正在执行…" })
    }

    @Test
    fun `finished turn hides route label and status line as internal fields`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-route-label",
                speaker = "Example Agent",
                speakerIsBrain = false,
                routeLabel = "直连 Example Agent（大脑已关闭）",
                statusNote = "正在启动 Example Agent…已等待 0 秒",
            ),
        )

        // 路线标注是内部字段，中间区不外露；状态行终态消失。
        val rendered = texts(view).map { it.text.toString() }
        assertFalse(rendered.any { it == "直连 Example Agent（大脑已关闭）" })
        assertFalse(rendered.any { it == "正在启动 Example Agent…已等待 0 秒" })
    }

    @Test
    fun `system-only turn still renders its notes as cards`() {
        val view = ChatTurnView(themedContext())
        view.bind(doneTurn(id = "turn-system", userText = "", assistantText = "", notes = listOf("上一轮还在执行。")))

        val rendered = texts(view).map { it.text.toString() }
        assertTrue(rendered.contains("上一轮还在执行。"))
    }

    @Test
    fun `attachment renders as a chip at reply end with file name and type`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-artifact",
                assistantText = "已经做好了，点卡片打开。",
                attachments = listOf(
                    ChatAttachmentUi(
                        key = "file-1",
                        name = "calculator.html",
                        url = "https://example.invalid/calculator.html",
                    ),
                ),
            ),
        )

        val rendered = texts(view).map { it.text.toString() }
        assertTrue(rendered.contains("网页 · calculator.html"))
        assertTrue(described(view, "打开成果文件 calculator.html") != null)
        // 芯片在正文之后（回复末尾），不在正文前。
        assertTrue(
            rendered.indexOf("已经做好了，点卡片打开。") <
                rendered.indexOf("网页 · calculator.html"),
        )
    }

    @Test
    fun `no attachments means no artifact card`() {
        val view = ChatTurnView(themedContext())
        view.bind(doneTurn(id = "turn-no-artifact"))

        val rendered = texts(view).map { it.text.toString() }
        assertFalse(rendered.any { it.contains("临时链接") })
        assertNull(described(view, "打开成果文件 calculator.html"))
    }

    @Test
    fun `attachment without a link still shows the chip without a temp-link note`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-artifact-nolink",
                attachments = listOf(ChatAttachmentUi(key = "file-1", name = "notes.txt", url = null)),
            ),
        )

        val rendered = texts(view).map { it.text.toString() }
        assertTrue(rendered.contains("文档 · notes.txt"))
        assertFalse(rendered.any { it.contains("临时链接") })
    }

    @Test
    fun `like and dislike are mutually exclusive local toggles`() {
        val view = ChatTurnView(themedContext())
        view.bind(doneTurn(id = "turn-feedback"))

        val like = icon(view, "反馈")!!
        val dislike = icon(view, "踩")!!
        like.performClick()
        assertTrue(like.isSelected)
        assertFalse(dislike.isSelected)
        dislike.performClick()
        assertFalse(like.isSelected)
        assertTrue(dislike.isSelected)
        dislike.performClick()
        assertFalse(like.isSelected)
        assertFalse(dislike.isSelected)
    }

    @Test
    fun `running turn shows the placeholder in the assistant bubble`() {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.Theme_WhereverCode,
        )
        val view = ChatTurnView(context)
        view.bind(
            ChatTurnUi(
                id = "turn-placeholder",
                userText = "读 README",
                assistantText = "",
                reasoning = "",
                protocolRedacted = false,
                toolCalls = emptyList(),
                notes = emptyList(),
                status = TurnStatus.RUNNING,
                error = null,
                revision = 1,
                placeholder = "正在连接 DeepSeek…",
            ),
        )

        val rendered = texts(view)
        // WhereverCode C2-3-R1b（v6-app.js:510）：占位先贴在助手气泡里（副文色）。
        val placeholder = rendered.single { it.text.toString() == "正在连接 DeepSeek…" }
        assertTrue(placeholder.visibility == View.VISIBLE)
    }

    @Test
    fun `tool steps render before the answer bubble`() {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.Theme_WhereverCode,
        )
        val view = ChatTurnView(context)
        view.bind(
            ChatTurnUi(
                id = "turn-order",
                userText = "读 README",
                assistantText = "最终答案",
                reasoning = "",
                protocolRedacted = false,
                toolCalls = listOf(
                    ChatToolCallUi(
                        id = "call-1",
                        name = "read_file",
                        args = "{\"path\": \"README.md\"}",
                        status = ToolCallStatus.SUCCESS,
                        resultSummary = "读取成功",
                    ),
                ),
                notes = emptyList(),
                status = TurnStatus.DONE,
                error = null,
                revision = 1,
            ),
        )

        val rendered = texts(view)
        // 过程折叠行在结论正文前，结论直露。
        val processIndex = rendered.indexOfFirst { it.text.toString().startsWith("已处理") }
        val answerIndex = rendered.indexOfFirst { it.text.toString() == "最终答案" }
        assertTrue(processIndex >= 0)
        assertTrue(answerIndex >= 0)
        assertTrue(processIndex < answerIndex)
    }

    @Test
    fun `tool step shows Chinese action label without raw tool name`() {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.Theme_WhereverCode,
        )
        val view = ChatTurnView(context)
        view.bind(
            ChatTurnUi(
                id = "turn-label",
                userText = "读 README",
                assistantText = "最终答案",
                reasoning = "",
                protocolRedacted = false,
                toolCalls = listOf(
                    ChatToolCallUi(
                        id = "call-1",
                        name = "read_file",
                        args = "{\"path\": \"README.md\"}",
                        status = ToolCallStatus.SUCCESS,
                        resultSummary = "读取成功",
                    ),
                ),
                notes = emptyList(),
                status = TurnStatus.DONE,
                error = null,
                revision = 1,
            ),
        )

        val rendered = texts(view)
        assertTrue(rendered.any { it.text.toString() == "读取文件" })
        assertFalse(rendered.any { it.text.toString() == "read_file" })
    }

    @Test
    fun `finished turn folds process into one elapsed line`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-group",
                toolCalls = listOf(
                    ChatToolCallUi(id = "call-1", name = "read_file", args = "{}", status = ToolCallStatus.SUCCESS),
                    ChatToolCallUi(id = "call-2", name = "Bash", args = "{}", status = ToolCallStatus.SUCCESS),
                ),
            ),
        )

        // 终态过程只占一行折叠行「已处理 12s ›」（plan.foldLabel），步骤默认折叠。
        val rendered = texts(view).map { it.text.toString() }
        assertTrue(rendered.contains("已处理 12s ›"))
        assertFalse(visibleTexts(view).any { it == "读取文件" })
        assertFalse(visibleTexts(view).any { it == "运行" })

        // 点折叠行展开看步骤（含分类汇总）；再点收起。
        val header = described(view, "展开处理过程")!!
        header.performClick()
        assertTrue(visibleTexts(view).any { it == "已读取 1 个文件、运行 1 条命令" })
        assertTrue(visibleTexts(view).any { it == "读取文件" })
        assertTrue(visibleTexts(view).any { it == "运行" })
        header.performClick()
        assertFalse(visibleTexts(view).any { it == "读取文件" })
    }

    @Test
    fun `provider JSON error is summarized with raw diagnostic folded and retry available`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(userText = "继续", assistantText = "", status = TurnStatus.ERROR).copy(
                error = "调用 ChatGPT 失败：{\"error\":{\"code\":\"unsupported_country_region_territory\",\"message\":\"unsupported\"}}",
            ),
        )
        val shown = visibleTexts(view)
        assertTrue(shown.any { it.contains("当前不支持此账号所在的地区") })
        assertTrue(shown.contains("查看原始诊断"))
        assertTrue(shown.contains("重试本轮"))
        assertFalse(shown.any { it.contains("unsupported_country_region_territory") })
        texts(view).first { it.text == "查看原始诊断" }.performClick()
        assertTrue(visibleTexts(view).any { it.contains("unsupported_country_region_territory") })
    }

    @Test
    fun `running turn with two tool calls stays unfolded`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-group-live",
                status = TurnStatus.RUNNING,
                toolCalls = listOf(
                    ChatToolCallUi(id = "call-1", name = "read_file", args = "{}", status = ToolCallStatus.SUCCESS),
                    ChatToolCallUi(id = "call-2", name = "Bash", args = "{}", status = ToolCallStatus.RUNNING),
                ),
            ),
        )

        // 运行中折叠行兼作状态行且默认展开（trailing-live），
        // 步骤以中文标签可见，原始工具名不外露。
        val header = described(view, "收起处理过程")
        assertTrue(header != null && header.visibility == View.VISIBLE)
        assertTrue(visibleTexts(view).any { it == "读取文件" })
        assertTrue(visibleTexts(view).any { it == "运行" })
        assertFalse(visibleTexts(view).any { it == "read_file" || it == "Bash" })
    }

    @Test
    fun `single tool call also folds into the process line`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-group-one",
                toolCalls = listOf(
                    ChatToolCallUi(id = "call-1", name = "read_file", args = "{}", status = ToolCallStatus.SUCCESS),
                ),
            ),
        )

        // 单个工具也收进折叠行，终态默认折叠。
        val header = described(view, "展开处理过程")
        assertTrue(header != null && header.visibility == View.VISIBLE)
        assertTrue(visibleTexts(view).contains("已处理 12s ›"))
        assertFalse(visibleTexts(view).any { it == "读取文件" })
    }

    @Test
    fun `process body summary counts kinds and failures`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-group-counts",
                toolCalls = listOf(
                    ChatToolCallUi(id = "call-1", name = "read_file", args = "{}", status = ToolCallStatus.SUCCESS),
                    ChatToolCallUi(id = "call-2", name = "write_file", args = "{}", status = ToolCallStatus.SUCCESS),
                    ChatToolCallUi(id = "call-3", name = "Bash", args = "{}", status = ToolCallStatus.FAILED),
                ),
            ),
        )

        val rendered = texts(view).map { it.text.toString() }
        assertTrue(rendered.contains("已处理 12s ›"))
        assertTrue(rendered.contains("已读取 1 个文件、修改 1 个文件、运行 1 条命令（1 条失败）"))
    }

    @Test
    fun `brain turn with usage shows the usage line and never unknown`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-usage",
                speaker = "DeepSeek",
                speakerIsBrain = true,
                usage = TurnUsage(100, 50),
            ),
        )

        // 大脑说话且真有数字：显示用量行；“未知”二字永不出现。
        val rendered = texts(view).map { it.text.toString() }
        assertTrue(rendered.contains("用量：输入 100 tokens · 输出 50 tokens"))
        assertFalse(rendered.any { it.contains("未知") })
    }

    @Test
    fun `usage with only input shows only input`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-usage-half",
                speaker = "DeepSeek",
                speakerIsBrain = true,
                usage = TurnUsage(100, null),
            ),
        )

        val rendered = texts(view).map { it.text.toString() }
        assertTrue(rendered.contains("用量：输入 100 tokens"))
        assertFalse(rendered.any { it.contains("未知") })
    }

    @Test
    fun `agent turn never shows the usage line even with numbers`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-usage-agent",
                speaker = "Example Agent",
                speakerIsBrain = false,
                usage = TurnUsage(100, 50),
            ),
        )

        // 远端 Agent 没有用量概念：哪怕时间线里误存了数字也不显示——
        // 跟 Example Agent 对话还显示大脑用量，就是 maintainer 说的错信息。
        val rendered = texts(view).map { it.text.toString() }
        assertFalse(rendered.any { it.contains("用量") })
    }

    @Test
    fun `running turn hides the usage line`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-usage-running",
                status = TurnStatus.RUNNING,
                speaker = "DeepSeek",
                speakerIsBrain = true,
                usage = TurnUsage(100, 50),
            ),
        )

        val rendered = texts(view).map { it.text.toString() }
        assertFalse(rendered.any { it.contains("用量") })
    }

    @Test
    fun `turn header shows the speaker name`() {
        val view = ChatTurnView(themedContext())
        view.bind(doneTurn(id = "turn-speaker", speaker = "Example Agent", speakerIsBrain = false))

        // 团队模式下就靠轮次抬头分清是哪位成员在回，不是千篇一律的“AGENT”。
        val rendered = texts(view).map { it.text.toString() }
        assertTrue(rendered.contains("Example Agent"))
        assertFalse(rendered.contains("AGENT"))
    }

    @Test
    fun `turn header falls back to AGENT when the speaker is unknown`() {
        val view = ChatTurnView(themedContext())
        view.bind(doneTurn(id = "turn-speaker-unknown"))

        val rendered = texts(view).map { it.text.toString() }
        assertTrue(rendered.contains("AGENT"))
    }

    @Test
    fun `deliverable chip sits after prose and duplicate chips and notes dedupe`() {
        val view = ChatTurnView(themedContext())
        val chip = ChatAttachmentUi("file-1", "report.pdf", "https://example.invalid/report.pdf")
        view.bind(
            doneTurn(
                id = "turn-chip-order",
                assistantText = "结论在这里。",
                attachments = listOf(chip, chip.copy(key = "file-2")),
                notes = listOf("同一条备注", "同一条备注"),
            ),
        )
        val rendered = texts(view).map { it.text.toString() }
        assertEquals(1, rendered.count { it == "文档 · report.pdf" })
        assertEquals(1, rendered.count { it == "同一条备注" })
        assertTrue(rendered.indexOf("结论在这里。") < rendered.indexOf("文档 · report.pdf"))
    }

    @Test
    fun `internal status words never reach the middle area`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-internal",
                userText = "执行",
                assistantText = "",
                status = TurnStatus.RUNNING,
                statusNote = "working P0 任务执行中",
                notes = listOf("working 状态已同步"),
            ),
        )
        val rendered = visibleTexts(view)
        assertFalse(rendered.any { it.contains("working") })
        assertFalse(rendered.any { it.contains("P0") })
        assertTrue(rendered.any { it.contains("处理中") })
    }

    @Test
    fun `expanded process scrubs internal fields from reasoning args and result`() {
        val view = ChatTurnView(themedContext())
        val turn = doneTurn(
            id = "turn-expanded-internal",
            reasoning = "working P0 先看目录",
            toolCalls = listOf(
                ChatToolCallUi(
                    id = "call-1",
                    name = "read_file",
                    args = "{\"status\": \"working\", \"priority\": \"P0\", \"path\": \"README.md\"}",
                    status = ToolCallStatus.SUCCESS,
                    resultSummary = "working P0 读取成功",
                ),
            ),
        )
        view.bind(turn)

        // 展开过程行，再展开工具步骤卡：展开态全部内容都不许外露
        // working/P0（reasoning、工具参数、工具结果/摘要、步骤文本）。
        described(view, "展开处理过程")!!.performClick()
        val stepLabel = texts(view).first { it.text.toString() == "读取文件" }
        (stepLabel.parent as View).performClick()

        val shown = visibleTexts(view)
        assertFalse(shown.any { it.contains("working") })
        assertFalse(shown.any { it.contains("P0") })
        assertTrue(shown.any { it == "处理中 先看目录" })
        assertTrue(shown.any { it.contains("README.md") && it.contains("处理中") })
        assertTrue(shown.any { it == "处理中 读取成功" })
        // 折叠态的视图树里也不留原文；只清呈现层，模型字段保留。
        val rendered = texts(view).map { it.text.toString() }
        assertFalse(rendered.any { it.contains("working") || it.contains("P0") })
        assertTrue(turn.reasoning.contains("working"))
        assertTrue(turn.toolCalls.single().args.contains("P0"))
        assertTrue(turn.toolCalls.single().resultSummary!!.contains("working"))
    }

    @Test
    fun `action row order is copy feedback read share regenerate`() {
        val view = ChatTurnView(themedContext(), onCopy = {}, onRegenerate = {})
        view.bind(doneTurn(id = "turn-action-order"))
        val order = mutableListOf<String>()
        fun walk(view: View) {
            val desc = view.contentDescription?.toString()
            if (desc in listOf("复制", "反馈", "踩", "朗读", "分享", "重新生成")) order += desc!!
            if (view is android.view.ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index))
            }
        }
        walk(view)
        assertEquals(listOf("复制", "反馈", "踩", "朗读", "分享", "重新生成"), order)
    }

    @Test
    fun `dm middle wiring status tag chip dedupe and no resident buttons`() {
        val view = ChatTurnView(themedContext(), onCopy = {}, onRegenerate = {})
        view.bind(
            doneTurn(
                id = "turn-dm-middle",
                attachments = listOf(
                    ChatAttachmentUi(key = "f1", name = "out/report.md", url = null),
                    ChatAttachmentUi(key = "f2", name = "report.md", url = null),
                ),
            ),
        )
        val rendered = visibleTexts(view)
        // 状态行内标签走 plan.statusTag（DONE -> 已完成），内部字段不外露。
        assertTrue(rendered.contains("已完成"))
        assertFalse(rendered.any { it.contains("working") || it.contains("P0") })
        // 成果芯片去重：同名只一张。
        assertEquals(1, rendered.count { it == "文档 · report.md" })
        // 无常驻三按钮。
        assertFalse(rendered.any { it in listOf("暂停任务", "任务中心", "交付成果") })
    }

    @Test
    fun `dm middle task turn folds process shows chips and no persistent buttons`() {
        // muse4 GPT 呈现叠加：任务轮次无思考/工具也有一行过程折叠，
        // 正文提及的交付文件出芯片；芯片/折叠语义按已合成口径
        // （文档 · 文件名 / 展开处理过程）。
        val view = ChatTurnView(themedContext(), onCopy = {})
        view.bind(
            doneTurn(
                id = "turn-dm-middle-gpt",
                assistantText = "结论：已交付 report.pdf 与 notes.md，另见 report.pdf。",
                speaker = "Example Agent",
                speakerIsBrain = false,
                taskAttribution = TurnTaskAttribution("task123456", "做报告"),
            ),
        )
        val shown = visibleTexts(view)
        assertTrue(shown.any { it.contains("结论：已交付") })
        assertTrue(shown.contains("已完成"))
        assertTrue(shown.contains("已完成 ›"))
        assertFalse(shown.any { it.contains("对方已回复") })
        assertTrue(described(view, "打开成果文件 report.pdf") != null)
        assertTrue(described(view, "打开成果文件 notes.md") != null)
        assertEquals(1, shown.count { it == "文档 · report.pdf" })
        assertFalse(shown.any { it == "暂停任务" || it == "任务中心" || it == "交付成果" })
        assertFalse(shown.any { it.contains("working") || it == "P0" })
        described(view, "展开处理过程")!!.performClick()
        assertTrue(visibleTexts(view).any { it.contains("对方已回复") })
        assertTrue(icon(view, "复制") != null)
        assertTrue((icon(view, "复制")!!.parent as View).visibility == View.VISIBLE)
    }

    @Test
    fun `dm middle chips exclude files already shown as attachment chips`() {
        val view = ChatTurnView(themedContext())
        view.bind(
            doneTurn(
                id = "turn-dm-chips-gpt",
                assistantText = "已交付 report.pdf。",
                attachments = listOf(ChatAttachmentUi("k1", "report.pdf", "https://example.invalid/r")),
            ),
        )
        // 附件芯片与正文芯片同名只出一张，不重复。
        assertEquals(1, visibleTexts(view).count { it == "文档 · report.pdf" })
        assertTrue(described(view, "打开成果文件 report.pdf") != null)
    }
}
