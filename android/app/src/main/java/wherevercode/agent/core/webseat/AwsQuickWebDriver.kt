// WhereverCode Agent — Android
//
// AWS Quick 网页席位可插拔驱动（独立文件，便于单独演进和替换）。
//
// 官方入口（已据实核验）：
// - 网页版入口：https://aws.com/quick（302 -> https://www.aws.com/quick -> 301 -> https://aws.amazon.com/quick/）
// - 应用体与登录页：https://quick.aws.com/（未登录时 302 -> https://quick.aws.com/sn/start -> https://quick.aws.com/sn）
// - 登录路径：邮箱＋密码是一等登录路径（免费档可用），入口与登录页对 Android WebView UA 正常返回无拦截；
//   Google 社交登录在内嵌 WebView 中大概率被 Google 拦截，不作为默认登录路径。
//
// 不可变边界：
// 1. 用户在内嵌浏览器中自行使用邮箱＋密码完成登录；
//    密码、验证码、Cookie、OAuth token/code 绝不进入 App、日志或存储。
// 2. 在真机 WebView 完成登录＋发送 / 抽取 / 完成态三项实测验证前，verifiedSend /
//    verifiedExtract / verifiedCompletion 必须保持 false，defaultGate 必须保持
//    OBSERVE_ONLY，由 WebSeatSendGuard 从结构上拦截自动发送。
// 3. 如后续站点改版，只需单独更新本文件内的选择器脚本或经 WebSeatDriverRegistry
//    热替换驱动，无需修改轮询引擎或频道协议代码。

package wherevercode.agent.core.webseat

import org.json.JSONArray

/**
 * AWS Quick（quick.aws.com）页面脚本集合。
 * 兼容 textarea 与 contenteditable 两类输入框，读回核对文本，不盲目假定写入成功。
 */
object AwsQuickSeatScripts {
    private const val COMPOSER_SELECTOR =
        "textarea:not([disabled]), div[contenteditable=\"true\"], [role=\"textbox\"]"

    private const val USER_MSG_SELECTOR =
        "[data-role=\"user\"], [data-testid*=\"user-message\"], [data-testid*=\"chat-bubble-outgoing\"], [class*=\"user-message\"], [class*=\"userMessage\"]"

    private const val ASSISTANT_MSG_SELECTOR =
        "[data-role=\"assistant\"], [data-testid*=\"assistant-message\"], [data-testid*=\"chat-bubble-incoming\"], [class*=\"assistant-message\"], [class*=\"assistantMessage\"], [class*=\"ai-message\"], [class*=\"response-message\"]"

    const val PROBE: String =
        """(() => { const eds = Array.from(document.querySelectorAll('$COMPOSER_SELECTOR')); """ +
            """const vis = eds.some(e => e.offsetWidth > 0 && e.offsetHeight > 0); """ +
            """const msgs = document.querySelectorAll('$USER_MSG_SELECTOR, $ASSISTANT_MSG_SELECTOR').length; """ +
            """return JSON.stringify({href: location.href, path: location.pathname, composer: eds.length > 0, visComposer: vis, msgs: msgs, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight}); })()"""

    const val HEALTH: String =
        """(() => { try { return JSON.stringify({href: location.href, title: document.title, """ +
            """vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, """ +
            """eds: document.querySelectorAll('$COMPOSER_SELECTOR').length, """ +
            """body: ''}); } catch (e) { return JSON.stringify({err: '' + e}); } })()"""

    fun navToken(stamp: String): String = "window.__wcNavTok = '$stamp'; 'ok'"

    const val FOCUS_PROBE: String =
        """(() => { const eds = Array.from(document.querySelectorAll('$COMPOSER_SELECTOR')); """ +
            """const el = eds.find(e => e.offsetWidth > 0 && e.offsetHeight > 0) || eds[0]; """ +
            """if (!el) return JSON.stringify({ok: false, err: 'no-composer'}); """ +
            """el.focus(); """ +
            """return JSON.stringify({ok: document.activeElement === el}); })()"""

    const val USER_COUNT: String =
        """document.querySelectorAll('$USER_MSG_SELECTOR').length"""

    const val ASSISTANT_COUNT: String =
        """document.querySelectorAll('$ASSISTANT_MSG_SELECTOR').length"""

    /**
     * 输入问题：同时支持原生 textarea（走 prototype setter + input/change 事件以兼容 React/Cloudscape）
     * 与 contenteditable（选区置末尾 + execCommand('insertText') + paste 降级），
     * 最后读回文本核对。
     */
    fun insert(question: String): String {
        val json = JSONArray(listOf(question)).toString()
        val literal = json.substring(1, json.length - 1)
        return """(() => { const eds = Array.from(document.querySelectorAll('$COMPOSER_SELECTOR')); """ +
            """const el = eds.find(e => e.offsetWidth > 0 && e.offsetHeight > 0) || eds[0]; """ +
            """if (!el) return JSON.stringify({ok: false, err: 'no-composer'}); """ +
            """el.focus(); const q = $literal; let got = ''; """ +
            """if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') { """ +
            """const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype; """ +
            """const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set; """ +
            """if (setter) { setter.call(el, q); } else { el.value = q; } """ +
            """el.dispatchEvent(new Event('input', {bubbles: true})); """ +
            """el.dispatchEvent(new Event('change', {bubbles: true})); """ +
            """got = (el.value || ''); """ +
            """} else { """ +
            """const sel = window.getSelection(); const range = document.createRange(); """ +
            """range.selectNodeContents(el); range.collapse(false); """ +
            """sel.removeAllRanges(); sel.addRange(range); """ +
            """let ok = false; try { ok = document.execCommand('insertText', false, q); } catch (e) { ok = false; } """ +
            """got = (el.innerText || ''); """ +
            """if (!ok || got.trim().length === 0) { """ +
            """try { const dt = new DataTransfer(); dt.setData('text/plain', q); """ +
            """el.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} """ +
            """got = (el.innerText || ''); } } """ +
            """const hit = got.indexOf(q.slice(0, 20)) >= 0 || got.trim().length >= q.trim().length; """ +
            """return JSON.stringify({ok: hit && got.trim().length > 0, typed: got.length}); })()"""
    }

    const val SEND: String =
        """(() => { const btns = Array.from(document.querySelectorAll('button')); """ +
            """const b = btns.find(x => x.offsetWidth > 0 && x.offsetHeight > 0 && (""" +
            """x.type === 'submit' || """ +
            """/send|submit|发送|提交/i.test((x.getAttribute('aria-label') || '') + ' ' + (x.getAttribute('title') || '') + ' ' + (x.innerText || '')) || """ +
            """/send/i.test(x.getAttribute('data-testid') || ''))); """ +
            """if (!b) return JSON.stringify({ok: false, err: 'no-btn'}); """ +
            """if (b.disabled || b.getAttribute('aria-disabled') === 'true') return JSON.stringify({ok: false, err: 'disabled'}); """ +
            """b.click(); return JSON.stringify({ok: true}); })()"""

    const val CONFIRM: String =
        """(() => { const eds = Array.from(document.querySelectorAll('$COMPOSER_SELECTOR')); """ +
            """const el = eds.find(e => e.offsetWidth > 0 && e.offsetHeight > 0) || eds[0]; """ +
            """const txt = el ? ((el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') ? (el.value || '') : (el.innerText || '')).trim() : ''; """ +
            """const users = document.querySelectorAll('$USER_MSG_SELECTOR').length; """ +
            """return JSON.stringify({path: location.pathname, users: users, composerEmpty: txt.length === 0}); })()"""

    const val EXTRACT_LAST: String =
        """(() => { const stop = Array.from(document.querySelectorAll('button')).some(x => """ +
            """x.offsetWidth > 0 && /stop|停止|cancel|中止/i.test((x.getAttribute('aria-label') || '') + ' ' + (x.innerText || ''))); """ +
            """const asst = document.querySelectorAll('$ASSISTANT_MSG_SELECTOR'); """ +
            """let last = ''; """ +
            """if (asst.length > 0) { const row = asst[asst.length - 1]; """ +
            """const md = row.querySelector('[class*="markdown"], .prose, [class*="content"]') || row; """ +
            """last = ((md ? md.innerText : '') || '').trim(); } """ +
            """return JSON.stringify({stop: stop, count: asst.length, text: last, href: location.href}); })()"""
}

/**
 * AWS Quick 网页席位驱动（可插拔、可单独更新）。
 * 默认走邮箱＋密码登录（requiresExternalGoogleOAuth = false）；
 * 默认处于 OBSERVE_ONLY 且 verifiedSend/verifiedExtract/verifiedCompletion 均为 false，
 * 真机 WebView 完成登录＋发送/抽取/完成态三项实测门之前不得自动发送。
 */
class AwsQuickWebDriver(
    override val site: WebSeatSite = WebSeatSite.AWS_QUICK,
    verifiedSend: Boolean = false,
    verifiedExtract: Boolean = false,
    verifiedCompletion: Boolean = false,
) : WebSeatDriver {

    override val capabilities: WebSeatDriverCapabilities = WebSeatDriverCapabilities(
        siteId = SiteId.AWS_QUICK,
        driverId = site.driverId,
        allowedHosts = ALLOWED_HOSTS,
        officialOrigin = site.officialOrigin,
        requiresExternalGoogleOAuth = false,
        defaultGate = DriverGate.OBSERVE_ONLY,
        verifiedSend = verifiedSend,
        verifiedExtract = verifiedExtract,
        verifiedCompletion = verifiedCompletion,
    )

    override fun probeScript(): String = AwsQuickSeatScripts.PROBE
    override fun healthScript(): String = AwsQuickSeatScripts.HEALTH
    override fun navTokenScript(stamp: String): String = AwsQuickSeatScripts.navToken(stamp)
    override fun focusProbeScript(): String = AwsQuickSeatScripts.FOCUS_PROBE
    override fun userCountScript(): String = AwsQuickSeatScripts.USER_COUNT
    override fun assistantCountScript(): String = AwsQuickSeatScripts.ASSISTANT_COUNT
    override fun insertScript(question: String): String = AwsQuickSeatScripts.insert(question)
    override fun sendScript(): String = AwsQuickSeatScripts.SEND
    override fun confirmScript(): String = AwsQuickSeatScripts.CONFIRM
    override fun extractLastScript(): String = AwsQuickSeatScripts.EXTRACT_LAST

    override fun isNewConversationReady(probe: WebSeatSession.Probe): Boolean =
        probe.visibleComposer &&
            isWorkspaceUrl(probe.href) &&
            !isAuthPath(probe.path)

    override fun isConversationPathChanged(path: String): Boolean {
        val normalized = path.trim().lowercase()
        return normalized.isNotEmpty() && normalized != "/" && !isAuthPath(normalized)
    }

    override fun classifyLoginState(
        href: String,
        composerPresent: Boolean,
        bodyHint: String,
    ): LoginStateKind {
        val lowerBody = bodyHint.lowercase()
        if (SiteOriginPolicy.isExternalGoogleOAuthUrl(href)) {
            return LoginStateKind.CHALLENGE
        }
        if (lowerBody.contains("not available in your") ||
            (lowerBody.contains("region") && lowerBody.contains("unavailable")) ||
            lowerBody.contains("当前区域不支持访问")
        ) {
            return LoginStateKind.RESTRICTED
        }
        if (isLandingOrAuthUrl(href)) {
            return LoginStateKind.LOGIN_REQUIRED
        }
        if (composerPresent && isWorkspaceUrl(href)) {
            return LoginStateKind.AUTHENTICATED
        }
        return super.classifyLoginState(href, composerPresent, bodyHint)
    }

    private fun isLandingOrAuthUrl(href: String): Boolean {
        val host = SafeUrl.hostOf(href) ?: return false
        if (host in LANDING_OR_AUTH_HOSTS) return true
        val sanitized = SafeUrl.sanitize(href)
        val path = sanitized.substringAfter(host, "")
        return isAuthPath(path)
    }

    private fun isWorkspaceUrl(href: String): Boolean {
        if (!isUrlAllowed(href)) return false
        val host = SafeUrl.hostOf(href) ?: return false
        return WORKSPACE_HOSTS.any { allowed -> host == allowed || host.endsWith(".$allowed") }
    }

    private fun isAuthPath(hrefOrPath: String): Boolean {
        val lower = hrefOrPath.trim().lowercase().substringBefore('?').substringBefore('#')
        if (lower == "/sn" || lower == "/sn/" || lower.startsWith("/sn/start") || lower.startsWith("/sn/oauthcallback")) {
            return true
        }
        return lower.contains("/login") ||
            lower.contains("/signup") ||
            lower.contains("/sign-in") ||
            lower.contains("/signin") ||
            lower.contains("/auth") ||
            lower.contains("/oauth2")
    }

    companion object {
        private val LANDING_OR_AUTH_HOSTS: Set<String> = setOf(
            "aws.com",
            "www.aws.com",
            "aws.amazon.com",
            "signin.aws.amazon.com",
            "account.global.app.aws",
        )

        private val WORKSPACE_HOSTS: Set<String> = setOf(
            "quick.aws.com",
            "quicksight.aws.amazon.com",
        )

        val ALLOWED_HOSTS: Set<String> = setOf(
            "quick.aws.com",
            "aws.com",
            "www.aws.com",
            "aws.amazon.com",
            "quicksight.aws.amazon.com",
            "signin.aws.amazon.com",
            "awsapps.com",
            "account.global.app.aws",
        )
    }
}
