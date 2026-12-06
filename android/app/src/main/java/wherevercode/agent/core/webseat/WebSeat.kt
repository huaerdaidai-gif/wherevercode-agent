// WhereverCode Agent — Android
//
// 网页版 Agent 席位（chat 模式）：与 iOS 同构（方案便签 №21，
// 2026-11-28 Funk 定标）。席位住在 App 内嵌浏览器里，用户在官网
// 页面里登录自己的账号（密码只输在官网页面，App 不经手），App
// 打开时席位在线、被 @ 即应声；App 关了席位休息，界面如实标明。
//
// 本文件：站点目录、席位记录与存储、触发闸（纯函数）、Claude 驱
// 动的页面脚本、回复分片。频道轮询与回帖在 WebSeatEngine.kt。
//
// 触发纪律与 Mac 上的网页腿桥一致（Funk 2026-11-28 立规）：席位
// 之间可以交流，但必须带 @——@ 相当于按门铃，谁按都算数；不带 @
// 的消息只有机主发的能触发（私聊与话题内跟进），其他席位不带 @
// 的发言永不触发，杜绝机器人互接话。
//
// 与 iOS 的平台差：Android WebView 没有按席位隔离的浏览器数据
// 存储，登录态是 App 内全局共享的 Cookie——v1 只有一个站点一个
// 席位，不构成问题；多席位同站时如实共用登录，不假装隔离。

package wherevercode.agent.core.webseat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import wherevercode.agent.core.agent.AgentSecretStore

/** 一个网页席位站点。驱动经 [WebSeatDriverRegistry] 插拔；加站点 = 加一条目录 + 注册一个驱动。 */
data class WebSeatSite(
    val driverId: String,
    val shortName: String,
    val displayName: String,
    val homeUrl: String,
    /** 频道里能叫到这个席位的 @ 写法。 */
    val mentionHandles: List<String>,
    /** 席位在平台上发帖用的 Agent 编号（平台上须已存在；令牌由 App 用机主凭证签发）。 */
    val platformAgentId: String,
    /** 官方 origin（用于 Opt-in 授权展示与 origin 白名单校验）。 */
    val officialOrigin: String = SafeUrl.sanitize(homeUrl).substringBeforeLast('/', homeUrl),
    /** 官方入口页地址（可选；例如 aws.com/quick，用于目录展示与回溯）。 */
    val entryUrl: String? = null,
    /** 官方登录页地址（可选；据实填写，内嵌浏览器提供直达入口，密码只在官网页内输入）。 */
    val loginUrl: String? = null,
    /** 站点专属登录引导文案（可选；例如明确提示优先走邮箱＋密码路径、避免默认 Google 登录）。 */
    val loginGuidance: String? = null,
) {
    companion object {
        val CLAUDE = WebSeatSite(
            driverId = "claude-web",
            shortName = "Claude",
            displayName = "Claude（网页版）",
            homeUrl = "https://claude.ai/new",
            mentionHandles = listOf(
                "@Claude（网页版）", "@Claude(网页版)", "@claude-web", "@所有人",
            ),
            platformAgentId = "claude-web",
            officialOrigin = "https://claude.ai",
        )

        val CHATGPT = WebSeatSite(
            driverId = "chatgpt-web",
            shortName = "ChatGPT",
            displayName = "ChatGPT（网页版）",
            homeUrl = "https://chatgpt.com/",
            mentionHandles = listOf(
                "@ChatGPT（网页版）", "@ChatGPT(网页版)", "@chatgpt-web", "@所有人",
            ),
            platformAgentId = "chatgpt-web",
            officialOrigin = "https://chatgpt.com",
        )

        val GEMINI = WebSeatSite(
            driverId = "gemini-web",
            shortName = "Gemini",
            displayName = "Gemini（网页版）",
            homeUrl = "https://gemini.google.com/",
            mentionHandles = listOf(
                "@Gemini（网页版）", "@Gemini(网页版)", "@gemini-web", "@所有人",
            ),
            platformAgentId = "gemini-web",
            officialOrigin = "https://gemini.google.com",
        )

        val GROK = WebSeatSite(
            driverId = "grok-web",
            shortName = "Grok",
            displayName = "Grok（网页版）",
            homeUrl = "https://grok.com/",
            mentionHandles = listOf(
                "@Grok（网页版）", "@Grok(网页版)", "@grok-web", "@所有人",
            ),
            platformAgentId = "grok-web",
            officialOrigin = "https://grok.com",
        )

        val DOUBAO = WebSeatSite(
            driverId = "doubao-web",
            shortName = "豆包",
            displayName = "豆包（网页版）",
            homeUrl = "https://www.doubao.com/",
            mentionHandles = listOf(
                "@豆包（网页版）", "@豆包(网页版)", "@doubao-web", "@所有人",
            ),
            platformAgentId = "doubao-web",
            officialOrigin = "https://www.doubao.com",
        )

        val DEEPSEEK = WebSeatSite(
            driverId = "deepseek-web",
            shortName = "DeepSeek",
            displayName = "DeepSeek（网页版）",
            homeUrl = "https://chat.deepseek.com/",
            mentionHandles = listOf(
                "@DeepSeek（网页版）", "@DeepSeek(网页版)", "@deepseek-web", "@所有人",
            ),
            platformAgentId = "deepseek-web",
            officialOrigin = "https://chat.deepseek.com",
        )

        val QIANWEN = WebSeatSite(
            driverId = "qianwen-web",
            shortName = "千问",
            displayName = "千问（网页版）",
            homeUrl = "https://tongyi.aliyun.com/",
            mentionHandles = listOf(
                "@千问（网页版）", "@千问(网页版)", "@qianwen-web", "@所有人",
            ),
            platformAgentId = "qianwen-web",
            officialOrigin = "https://tongyi.aliyun.com",
        )

        val KIMI = WebSeatSite(
            driverId = "kimi-web",
            shortName = "Kimi",
            displayName = "Kimi（网页版）",
            homeUrl = "https://www.kimi.com/",
            mentionHandles = listOf(
                "@Kimi（网页版）", "@Kimi(网页版)", "@kimi-web", "@所有人",
            ),
            platformAgentId = "kimi-web",
            officialOrigin = "https://www.kimi.com",
        )

        /**
         * AWS Quick 官方网页席位：
         * - 网页版入口：https://aws.com/quick（302 -> https://aws.amazon.com/quick/，免费档可用）
         * - 应用体：https://quick.aws.com/（未登录时 302 -> https://quick.aws.com/sn）
         * - 登录路径：优先走邮箱＋密码登录（对 Android WebView UA 正常返回无拦截）；
         *   不要默认使用 Google 社交登录（内嵌 WebView 易被 Google 拦截）。
         */
        val AWS_QUICK = WebSeatSite(
            driverId = "aws-quick-web",
            shortName = "AWS Quick",
            displayName = "AWS Quick（网页版）",
            homeUrl = "https://quick.aws.com/",
            mentionHandles = listOf(
                "@AWS Quick（网页版）", "@AWS Quick(网页版)", "@AWS Quick", "@Quick", "@aws-quick-web", "@所有人",
            ),
            platformAgentId = "aws-quick-web",
            officialOrigin = "https://quick.aws.com",
            entryUrl = "https://aws.com/quick",
            loginUrl = "https://quick.aws.com/sn",
            loginGuidance = "请使用「邮箱＋密码」登录 AWS Quick（免费档可用，入口 aws.com/quick，应用 quick.aws.com）。请勿默认点击 Google 社交登录——内嵌浏览器中 Google 登录大概率被拦截。",
        )

        val ALL: List<WebSeatSite> = listOf(
            CLAUDE, CHATGPT, GEMINI, GROK,
            DOUBAO, DEEPSEEK, QIANWEN, KIMI,
            AWS_QUICK,
        )

        fun site(driverId: String): WebSeatSite? =
            WebSeatDriverRegistry.DEFAULT.driverFor(driverId)?.site
                ?: ALL.firstOrNull { it.driverId == driverId }

        /** 其他已知席位的 @ 写法（触发闸判「叫的是别人」用），与 iOS 同一份名单。 */
        val KNOWN_HANDLES: List<String> = listOf(
            "@GPT Chat", "@gpt-chat", "@ChatGPT", "@GPT",
            "@Gemini Chat", "@gemini-chat", "@Gemini",
            "@Grok Chat", "@grok-chat", "@Grok",
            "@Claude Chat", "@claude-chat", "@Claude",
            "@Codex", "@Muse", "@Kimi", "@AGY", "@Manus", "@LeChat",
            "@千问", "@Qwen", "@豆包", "@Kiro", "@Cursor", "@DeepSeek", "@AWS Quick", "@Quick",
        )
    }

    fun otherHandles(): List<String> {
        val own = mentionHandles.toSet()
        return KNOWN_HANDLES.filter { it !in own && it != "@所有人" }
    }
}

/** 一条席位记录。令牌不进记录，只存本机 Keystore（见 [WebSeatStore]）。 */
data class WebSeatRecord(
    val seatId: String,
    val driverId: String,
    val displayName: String,
    val platformAgentId: String,
    var channelIds: List<String> = emptyList(),
    var enabled: Boolean = true,
    var createdAtEpochSeconds: Long = 0,
    var driverGate: DriverGate = DriverGate.OBSERVE_ONLY,
    var killSwitch: Boolean = false,
    var manualHandoff: Boolean = false,
    var consentGrantId: String? = null,
    var consentScope: WebSeatConsentScope = WebSeatConsentScope.OBSERVE_ONLY,
    var submissionUnknownThreads: List<String> = emptyList(),
) {
    val site: WebSeatSite? get() = WebSeatSite.site(driverId)

    fun toJson(): JSONObject = JSONObject().apply {
        put("seatId", seatId)
        put("driverId", driverId)
        put("displayName", displayName)
        put("platformAgentId", platformAgentId)
        put("channelIds", JSONArray(channelIds))
        put("enabled", enabled)
        put("createdAtEpochSeconds", createdAtEpochSeconds)
        put("driverGate", driverGate.wireValue)
        put("killSwitch", killSwitch)
        put("manualHandoff", manualHandoff)
        if (consentGrantId != null) put("consentGrantId", consentGrantId)
        put("consentScope", consentScope.wireValue)
        put("submissionUnknownThreads", JSONArray(submissionUnknownThreads))
    }

    companion object {
        fun fromJson(obj: JSONObject): WebSeatRecord {
            val channels = mutableListOf<String>()
            val arr = obj.optJSONArray("channelIds")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { channels.add(it) }
                }
            }
            val unknownThreads = mutableListOf<String>()
            val uArr = obj.optJSONArray("submissionUnknownThreads")
            if (uArr != null) {
                for (i in 0 until uArr.length()) {
                    uArr.optString(i).takeIf { it.isNotBlank() }?.let { unknownThreads.add(it) }
                }
            }
            val grantId = obj.optString("consentGrantId", "").takeIf { it.isNotBlank() }
            return WebSeatRecord(
                seatId = obj.optString("seatId"),
                driverId = obj.optString("driverId"),
                displayName = obj.optString("displayName"),
                platformAgentId = obj.optString("platformAgentId"),
                channelIds = channels,
                enabled = obj.optBoolean("enabled", true),
                createdAtEpochSeconds = obj.optLong("createdAtEpochSeconds", 0),
                driverGate = DriverGate.fromWire(obj.optString("driverGate", "")),
                killSwitch = obj.optBoolean("killSwitch", false),
                manualHandoff = obj.optBoolean("manualHandoff", false),
                consentGrantId = grantId,
                consentScope = WebSeatConsentScope.fromWire(obj.optString("consentScope", "")),
                submissionUnknownThreads = unknownThreads,
            )
        }
    }
}

/**
 * 席位存储：记录是一份 JSON 名单（SharedPreferences）；令牌只进
 * [AgentSecretStore]（本机 Keystore），一席一条，与 iOS 同口径。
 */
class WebSeatStore(
    context: Context,
    secretsProvider: () -> AgentSecretStore,
) {
    // 令牌仓库懒构造：背后的 BrainKeyStore 构造即碰 AndroidKeyStore，
    // 绝不能在 Activity 启动/恢复路径上触发（无 Keystore 的环境会直接抛）。
    private val secrets: AgentSecretStore by lazy { secretsProvider() }
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun listSeats(): List<WebSeatRecord> {
        val raw = prefs.getString(KEY_RECORDS, null) ?: return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (e: Exception) {
            return emptyList()
        }
        val out = mutableListOf<WebSeatRecord>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(WebSeatRecord.fromJson(it)) }
        }
        return out
    }

    fun saveSeat(record: WebSeatRecord) {
        if (record.createdAtEpochSeconds == 0L) {
            record.createdAtEpochSeconds = System.currentTimeMillis() / 1000
        }
        val seats = listSeats().toMutableList()
        val index = seats.indexOfFirst { it.seatId == record.seatId }
        if (index >= 0) seats[index] = record else seats.add(record)
        persist(seats)
    }

    fun deleteSeat(seatId: String) {
        persist(listSeats().filter { it.seatId != seatId })
        secrets.delete(tokenRef(seatId))
    }

    private fun persist(seats: List<WebSeatRecord>) {
        val arr = JSONArray()
        seats.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_RECORDS, arr.toString()).apply()
    }

    // MARK: 令牌（Keystore only）

    fun saveToken(value: String, seatId: String) = secrets.put(tokenRef(seatId), value)

    fun loadToken(seatId: String): String? = secrets.get(tokenRef(seatId))?.takeIf { it.isNotBlank() }

    fun hasToken(seatId: String): Boolean = secrets.contains(tokenRef(seatId))

    companion object {
        private const val PREFS_NAME = "webseats"
        private const val KEY_RECORDS = "webseats.records.v1"
        fun tokenRef(seatId: String): String = "webseat:$seatId:token"
    }
}

/** 触发闸（纯函数，与 iOS WebSeatGate 同逻辑、同样可单测）。 */
object WebSeatGate {
    /**
     * 门铃规则（Funk 2026-11-28）：带 @ 本席的消息谁发都触发；
     * 不带 @ 的只认机主——机主私聊必答、机主在话题内跟进续话
     * （除非他只 @ 了别人）；其他席位不带 @ 的发言永不触发。
     */
    fun shouldRespond(
        senderId: String,
        ownerAgentId: String,
        seatAgentId: String,
        text: String,
        threadRoot: String?,
        isDM: Boolean,
        handles: List<String>,
        otherHandles: List<String>,
        mentions: List<String>? = null,
        mentionsInvalidReason: String? = null,
        mentionsAll: Boolean = false,
        channelMemberIds: Set<String>? = null,
        diagnostic: ((String) -> Unit)? = null,
    ): Boolean {
        if (senderId == seatAgentId) return false
        if (mentionsInvalidReason != null) {
            diagnostic?.invoke("invalid_mentions:$mentionsInvalidReason")
            return false
        }
        if (mentions != null) {
            if (mentions.any { it.isBlank() || it != it.trim() }) {
                diagnostic?.invoke("invalid_mentions:invalid_member_id")
                return false
            }
            if (mentions.isNotEmpty()) {
                val members = channelMemberIds
                if (members == null) {
                    diagnostic?.invoke("invalid_mentions:member_snapshot_unavailable")
                    return false
                }
                if (mentions.any { it !in members }) {
                    diagnostic?.invoke("invalid_mentions:non_member_id")
                    return false
                }
            }
            // Server-authorized broadcasts are explicit; otherwise the array
            // takes precedence over body text and owner-thread fallback.
            return mentionsAll || seatAgentId in mentions
        }
        if (mentionsAll) return true
        val mentioned = handles.any { handle ->
            if (handle == "@所有人") text.contains(handle) else containsExactHandle(text, handle)
        }
        if (mentioned) return true
        if (senderId != ownerAgentId) return false
        if (isDM) return true
        val otherOnly = otherHandles.any { text.contains(it) }
        return threadRoot != null && !otherOnly
    }

    private fun containsExactHandle(text: String, handle: String): Boolean {
        var searchFrom = 0
        while (searchFrom <= text.length - handle.length) {
            val start = text.indexOf(handle, startIndex = searchFrom, ignoreCase = true)
            if (start < 0) return false
            val end = start + handle.length
            val before = text.getOrNull(start - 1)
            val after = text.getOrNull(end)
            val beforeIsBoundary = before == null || (before != '@' && !isNameCharacter(before))
            val parenthesized = handle.endsWith(")") || handle.endsWith("）")
            val afterIsBoundary = when {
                after == null -> true
                parenthesized -> !isAsciiNameCharacter(after)
                else -> !isNameCharacter(after)
            }
            if (beforeIsBoundary && afterIsBoundary) return true
            searchFrom = start + 1
        }
        return false
    }

    private fun isNameCharacter(char: Char): Boolean =
        char.isLetterOrDigit() || char == '_' || char == '-'

    private fun isAsciiNameCharacter(char: Char): Boolean =
        char.code < 128 && (char.isLetterOrDigit() || char == '_' || char == '-')

    /** 提问前剥掉叫本席的 @ 写法（与 Mac 桥同口径）。 */
    fun stripMentions(text: String, handles: List<String>): String {
        var out = text
        for (handle in handles) out = out.replace(handle, "")
        return out.trim()
    }
}

/** 回复分片：平台单条上限 4000 字，留余量按 3900 切（与 iOS 同逻辑）。 */
fun chunkWebSeatText(text: String, limit: Int = 3900): List<String> {
    if (text.length <= limit) return listOf(text)
    val chunks = mutableListOf<String>()
    var rest = text
    while (rest.length > limit) {
        val window = rest.substring(0, limit)
        val newline = window.lastIndexOf('\n')
        if (newline > 0) {
            // 在换行处切并丢掉换行符；硬切时一个字都不许丢。
            chunks.add(rest.substring(0, newline))
            rest = rest.substring(newline + 1)
        } else {
            chunks.add(window)
            rest = rest.substring(limit)
        }
    }
    if (rest.isNotEmpty()) chunks.add(rest)
    return chunks
}

/**
 * claude.ai 页面契约：从 Mac 的 claude-chat 桥已验证驱动（v2.2）
 * 移植——输入框是 `div[contenteditable="true"]`，消息行带
 * `data-testid="assistant-message"`，回复正文在新出现的那行
 * assistant 行的 `.standard-markdown` 块里。
 */
object ClaudeSeatScripts {
    const val PROBE: String =
        """(() => { const eds = Array.from(document.querySelectorAll('div[contenteditable="true"]')); """ +
            """const vis = eds.some(e => e.offsetWidth > 0 && e.offsetHeight > 0); """ +
            """const msgs = document.querySelectorAll('[data-testid="assistant-message"], [data-testid="user-message"]').length; """ +
            """return JSON.stringify({href: location.href, path: location.pathname, composer: eds.length > 0, visComposer: vis, msgs: msgs, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight}); })()"""

    const val ASSISTANT_COUNT: String =
        """document.querySelectorAll('[data-testid="assistant-message"]').length"""

    const val USER_COUNT: String =
        """document.querySelectorAll('[data-testid="user-message"]').length"""

    /** 导航标记：加载目标页之前先打在旧文档上；新文档里没有它，探针据此识别「探到的还是旧页面」。 */
    fun navToken(stamp: String): String = "window.__wcNavTok = '$stamp'; 'ok'"

    /** 能力探针：输入框必须能真正拿到焦点，否则后面的打字必然失败——在校验阶段就判死。 */
    const val FOCUS_PROBE: String =
        """(() => { const eds = Array.from(document.querySelectorAll('div[contenteditable="true"]')); """ +
            """const ce = eds.find(e => e.offsetWidth > 0 && e.offsetHeight > 0) || eds[0]; """ +
            """if (!ce) return JSON.stringify({ok: false, err: 'no-ce'}); """ +
            """ce.focus(); """ +
            """return JSON.stringify({ok: document.activeElement === ce}); })()"""

    /** 发送确认探针：网址 / 用户消息数 / 输入框是否已清空，三者居一即算发出。 */
    const val CONFIRM: String =
        """(() => { const ce = document.querySelector('div[contenteditable="true"]'); """ +
            """const txt = ce ? (ce.innerText || '').trim() : ''; """ +
            """const users = document.querySelectorAll('[data-testid="user-message"]').length; """ +
            """return JSON.stringify({path: location.pathname, users: users, composerEmpty: txt.length === 0}); })()"""

    /** 失败时的页面体检：网址、可见性、焦点、视口尺寸、输入框个数、正文开头。 */
    const val HEALTH: String =
        """(() => { try { return JSON.stringify({href: location.href, title: document.title, """ +
            """vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, """ +
            """eds: document.querySelectorAll('div[contenteditable="true"]').length, """ +
            """body: (document.body ? document.body.innerText : '').slice(0, 200)}); } """ +
            """catch (e) { return JSON.stringify({err: '' + e}); } })()"""

    /**
     * 打字：选「可见的」输入框（页面里可能有多个 contenteditable），
     * 先 focus 并把选区置于末尾——没有选区时 execCommand('insertText')
     * 直接返回 false（245 版只 focus 不设选区，是快失败的头号嫌疑）。
     * insertText 不生效时降级为 paste 事件（ProseMirror 有明确处理），
     * 最后读回编辑器文本核对，宁可判失败也不假装打进去了。
     */
    fun insert(question: String): String {
        val json = JSONArray(listOf(question)).toString()
        val literal = json.substring(1, json.length - 1)
        return """(() => { const eds = Array.from(document.querySelectorAll('div[contenteditable="true"]')); """ +
            """const ce = eds.find(e => e.offsetWidth > 0 && e.offsetHeight > 0) || eds[0]; """ +
            """if (!ce) return JSON.stringify({ok: false, err: 'no-ce'}); """ +
            """ce.focus(); """ +
            """const sel = window.getSelection(); const range = document.createRange(); """ +
            """range.selectNodeContents(ce); range.collapse(false); """ +
            """sel.removeAllRanges(); sel.addRange(range); """ +
            """let ok = false; try { ok = document.execCommand('insertText', false, $literal); } catch (e) { ok = false; } """ +
            """let got = (ce.innerText || ''); """ +
            """if (!ok || got.trim().length === 0) { """ +
            """try { const dt = new DataTransfer(); dt.setData('text/plain', $literal); """ +
            """ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} """ +
            """got = (ce.innerText || ''); } """ +
            """const q = $literal; """ +
            """const hit = got.indexOf(q.slice(0, 20)) >= 0 || got.trim().length >= q.trim().length; """ +
            """return JSON.stringify({ok: hit && got.trim().length > 0, typed: got.length}); })()"""
    }

    const val SEND: String =
        """(() => { const b = Array.from(document.querySelectorAll('button'))""" +
            """.find(x => /发送消息|send message/i.test(x.getAttribute('aria-label') || '')); """ +
            """if (!b) return JSON.stringify({ok: false, err: 'no-btn'}); """ +
            """if (b.disabled) return JSON.stringify({ok: false, err: 'disabled'}); """ +
            """b.click(); return JSON.stringify({ok: true}); })()"""

    /**
     * 读「最后一行 assistant 回复」：返回行数与最后一行正文。
     * 按下标定位在页面过渡期会错位（新对话导航未落定时行数会瞬时
     * 变化），改以最后一行正文与发送前快照比对判定新回复。
     */
    const val EXTRACT_LAST: String =
        """(() => { const stop = Array.from(document.querySelectorAll('button'))""" +
            """.some(x => /stop|停止/i.test(x.getAttribute('aria-label') || '')); """ +
            """const asst = document.querySelectorAll('[data-testid="assistant-message"]'); """ +
            """let last = ''; """ +
            """if (asst.length > 0) { const row = asst[asst.length - 1]; """ +
            """const md = row.querySelector('[class*="standard-markdown"]') || row.querySelector('.prose'); """ +
            """last = ((md ? md.innerText : '') || '').trim(); } """ +
            """return JSON.stringify({stop: stop, count: asst.length, text: last, href: location.href}); })()"""

    /** /new 页有输入框且没被弹去登录页，就算已登录（与 iOS 同判据）。 */
    fun probeLooksLoggedIn(href: String, composer: Boolean): Boolean =
        composer && !href.contains("/login") && !href.contains("auth")
}
