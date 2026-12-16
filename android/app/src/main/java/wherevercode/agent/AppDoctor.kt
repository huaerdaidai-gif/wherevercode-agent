package wherevercode.agent

/** Whole-App doctor: one page, every subsystem status + fix entry. */
object AppDoctor {
    data class Check(
        val name: String,
        val ok: Boolean,
        val detail: String,
        /** Fix action key handled by UI; null when nothing to fix. */
        val fix: String? = null,
        val fixLabel: String? = null,
    )

    data class Inputs(
        val notificationsGranted: Boolean,
        val cameraGranted: Boolean,
        val installGranted: Boolean,
        val batteryIgnored: Boolean,
        val hostEnabled: Boolean,
        val relayAddr: String,
        val hostError: String,
        val p3State: String,
        val p3Available: Boolean,
        val p3Error: String,
        val updateSource: String,
        val freeBytes: Long,
        val versionName: String,
        val extra: List<Check> = emptyList(),
    )

    /** Every fix key the UI must handle; a failed check without one is a bug. */
    val FIX_KEYS = setOf(
        "permissions", "install", "battery", "host", "opencode", "update",
        "storage", "agents", "channel", "tasks", "chat", "devices",
        "projects", "models", "shell", "platform", "relay",
    )

    /**
     * Live `doctor` shell script: probes run at invocation time and read
     * current on-disk state (p3-status, host error, prefs, storage, sh,
     * opencode --version). It must never embed a snapshot of check
     * results taken when the script was written.
     */
    fun doctorScript(filesDirPath: String, stateDirPath: String): String {
        val f = filesDirPath
        val s = stateDirPath
        return """
            #!/system/bin/sh
            echo "== WhereverCode doctor (live, local sandbox scope; channel/task API probe is in Doctor page) =="
            date
            id
            echo "-- storage --"
            df "$f" 2>&1
            echo "-- shell --"
            if [ -x /system/bin/sh ]; then echo "[OK] /system/bin/sh executable"; else echo "[FAIL] /system/bin/sh missing"; fi
            echo "HOME=${'$'}HOME TMPDIR=${'$'}TMPDIR"
            echo "-- hand host prefs --"
            cat "$f/../shared_prefs/hand_host.xml" 2>/dev/null || echo "(no hand_host prefs yet)"
            echo "-- hand host error --"
            cat "$f/hand-host-error.txt" 2>/dev/null || echo "(none)"
            echo "-- opencode / ACP status (live file) --"
            cat "$s/p3-status.json" 2>/dev/null || echo "[FAIL] p3-status.json absent: opencode not prepared"
            echo
            echo "-- ACP probe log --"
            cat "$s/p3/acp-probe.log" 2>/dev/null || echo "(no ACP probe log yet)"
            echo "-- opencode version --"
            if [ -x "$s/p3/bin/opencode" ]; then "$s/p3/bin/opencode" --version 2>&1; else echo "[FAIL] opencode wrapper absent"; fi
            echo "-- sandbox dirs --"
            ls -la "$s/p3" 2>&1
        """.trimIndent() + "\n"
    }

    /** Parse host:port via URI (https://domain, host:port, [::1]:port). */
    fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int>? {
        val t = raw.trim(); if (t.isBlank()) return null
        val uri = try { java.net.URI(if ("://" in t) t else "tcp://$t") }
            catch (_: Exception) { return null }
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else when (uri.scheme) {
            "https" -> 443; "http" -> 80; else -> defaultPort }
        return host to port
    }

    /** Layered probe wording: never call config/TCP "功能可用". */
    fun layered(config: Boolean, tcp: Boolean?, api: Boolean?): String =
        "配置" + (if (config) "已配" else "未配") +
        " / TCP" + when (tcp) { true -> "可达"; false -> "不可达"; null -> "未测" } +
        " / API鉴权" + when (api) { true -> "成功"; false -> "失败"; null -> "未测" }

    /**
     * Strict MCP initialize validation: JSON-RPC 2.0 envelope, matching
     * id, no error, result with protocolVersion + serverInfo.name +
     * capabilities object. Substring "result" is NOT enough.
     */
    fun validateMcpInitialize(body: String, expectId: Int): Pair<Boolean, String> {
        val o = try { org.json.JSONObject(body) } catch (e: Exception) {
            return false to "非 JSON 响应" }
        if (o.optString("jsonrpc") != "2.0") return false to "jsonrpc!=2.0"
        if (!o.has("id") || o.optInt("id", -1) != expectId)
            return false to "id 不匹配"
        if (o.has("error") && !o.isNull("error"))
            return false to "MCP error: " + o.optJSONObject("error")?.optString("message")
        val r = o.optJSONObject("result") ?: return false to "无 result"
        val pv = r.optString("protocolVersion")
        if (pv.isBlank()) return false to "无 protocolVersion"
        val name = r.optJSONObject("serverInfo")?.optString("name").orEmpty()
        if (name.isBlank()) return false to "无 serverInfo.name"
        if (r.optJSONObject("capabilities") == null)
            return false to "无 capabilities"
        return true to "MCP $pv server=$name"
    }

    /** Business capability: tools/list must expose channel+task tools. */
    fun validateMcpTools(body: String, expectId: Int,
                         required: List<String>): Pair<Boolean, String> {
        val o = try { org.json.JSONObject(body) } catch (e: Exception) {
            return false to "tools/list 非 JSON" }
        if (o.optString("jsonrpc") != "2.0" || o.optInt("id", -1) != expectId)
            return false to "tools/list 信封不匹配"
        if (o.has("error") && !o.isNull("error"))
            return false to "tools/list error"
        val tools = o.optJSONObject("result")?.optJSONArray("tools")
            ?: return false to "tools/list 无 tools"
        val names = (0 until tools.length()).mapNotNull {
            tools.optJSONObject(it)?.optString("name") }.toSet()
        val missing = required.filter { it !in names }
        return if (missing.isEmpty())
            true to "业务工具齐全(${names.size})"
        else false to "缺业务工具: " + missing.joinToString(",")
    }

    /** Plain-text rendering of a check list (dialog/share, not the shell). */
    fun renderText(checks: List<Check>): String =
        checks.joinToString("\n") { c ->
            (if (c.ok) "[OK] " else "[FAIL] ") + c.name + ": " + c.detail +
                if (c.fixLabel != null) "  -> 修复: " + c.fixLabel else ""
        } + "\n"

    fun checks(i: Inputs): List<Check> = listOf(
        Check("版本", true, i.versionName),
        Check("通知权限", i.notificationsGranted,
            if (i.notificationsGranted) "已授权" else "未授权，前台服务通知可能不显示",
            if (i.notificationsGranted) null else "permissions",
            if (i.notificationsGranted) null else "去授权"),
        Check("相机权限（扫码配对）", i.cameraGranted,
            if (i.cameraGranted) "已授权" else "未授权，扫码配对不可用",
            if (i.cameraGranted) null else "permissions",
            if (i.cameraGranted) null else "去授权"),
        Check("安装未知应用（自动更新）", i.installGranted,
            if (i.installGranted) "已授权" else "未授权，更新包无法安装",
            if (i.installGranted) null else "install",
            if (i.installGranted) null else "去授权"),
        Check("电池优化", i.batteryIgnored,
            if (i.batteryIgnored) "已忽略（好）" else "未忽略，熄屏可能被杀",
            if (i.batteryIgnored) null else "battery",
            if (i.batteryIgnored) null else "去设置"),
        Check("本机主机 Hand", i.hostEnabled && i.hostError.isBlank(),
            when {
                !i.hostEnabled -> "未开启"
                i.hostError.isNotBlank() -> "错误：" + i.hostError
                else -> "已开启"
            },
            if (i.hostEnabled && i.hostError.isBlank()) null else "host",
            if (i.hostEnabled && i.hostError.isBlank()) null else "开启/重启主机"),
        Check("中继", i.relayAddr.isNotBlank(),
            if (i.relayAddr.isNotBlank()) i.relayAddr else "未配置（开启主机时自动取）",
            if (i.relayAddr.isNotBlank()) null else "relay",
            if (i.relayAddr.isNotBlank()) null else "开启主机自动取"),
        Check("opencode / ACP", i.p3Available,
            "状态 " + i.p3State +
                if (i.p3Error.isNotBlank()) "，错误：" + i.p3Error else "",
            if (i.p3Available) null else "opencode",
            if (i.p3Available) null else "下载/修复 opencode"),
        Check("更新源", true, i.updateSource, "update", "检查更新"),
        Check("存储", i.freeBytes > 500L * 1024 * 1024,
            "可用 " + (i.freeBytes / 1024 / 1024) + " MB" +
                if (i.freeBytes > 500L * 1024 * 1024) "" else "，不足 500MB，opencode 下载可能失败",
            if (i.freeBytes > 500L * 1024 * 1024) null else "storage",
            if (i.freeBytes > 500L * 1024 * 1024) null else "清理缓存"),
    ) + i.extra
}
