package wherevercode.agent.core.screenleg

import org.json.JSONArray
import org.json.JSONObject

/**
 * Host tool surface for the screen leg: sealed-admin actions dispatched
 * from NativeHandServer to the accessibility service. Every failure is
 * an explicit error object, never a silent empty reply. Password node
 * text never leaves the service (collection already strips it).
 * App-management actions: screen_app_list,
 * screen_app_kill_background (background processes only, NOT
 * force-stop -- that is Hand app_force_stop), screen_app_uninstall
 * and screen_wifi/screen_bluetooth (state=on/off/status).
 */
object ScreenLegHost {

    fun handle(action: String, args: JSONObject): JSONObject {
        val svc = ScreenLegAccessibilityService.instance
        if (action == "screen_status") {
            return JSONObject()
                .put("connected", svc != null)
                .put("status", svc?.statusLine() ?: "connected=false (enable accessibility service in system Settings)")
                .put("target_package", svc?.targetPackage ?: JSONObject.NULL)
                .put("last_observe_diagnostics",
                    svc?.lastObserveDiagnostics ?: JSONObject.NULL)
                .put("pending_confirmation", svc?.pendingConfirmation()?.let { pendingJson(it) } ?: JSONObject.NULL)
                .put("approved_confirmation", svc?.approvedConfirmation()?.let { pendingJson(it) } ?: JSONObject.NULL)
                .put("last_approve_result", svc?.lastApproveResult ?: JSONObject.NULL)
                .put("audit", auditJson(svc))
        }
        if (svc == null) {
            return error("screen_not_connected",
                "屏幕腿未连接：请在系统设置无障碍里开启 WhereverCode 屏幕腿")
        }
        return try {
            when (action) {
                "screen_set_target" -> {
                    val pkg = args.optString("package").trim()
                    svc.setTargetPackage(pkg.ifBlank { null })
                    svc.auditLog.add("set_target", pkg, "ok")
                    JSONObject().put("target_package", svc.targetPackage ?: JSONObject.NULL)
                }
                "screen_observe" -> {
                    val obs = svc.observe()
                        ?: return error("screen_observe_failed",
                            "观察失败：${svc.lastObserveDiagnostics}")
                    if (obs.elements.isEmpty()) {
                        return error("screen_observe_empty",
                            "观察到 0 元素：${obs.diagnostics}")
                    }
                    observationJson(obs)
                }
                "screen_click" -> {
                    val number = args.optInt("element", -1)
                    if (number < 1) return error("screen_bad_args", "element 编号必填")
                    val (outcome, pending) = svc.clickElement(number)
                    JSONObject()
                        .put("outcome", outcome?.name ?: "none")
                        .put("needs_confirmation", pending != null)
                        .put("pending_confirmation", pending?.let { pendingJson(it) } ?: JSONObject.NULL)
                }
                "screen_swipe" -> JSONObject().put("outcome",
                    svc.swipeElement(args.optInt("element", -1), args.optString("direction", "up")))
                "screen_input" -> JSONObject().put("outcome",
                    svc.inputText(args.optInt("element", -1), args.optString("text")))
                "screen_global" -> JSONObject().put("outcome",
                    svc.globalAction(args.optString("name", args.optString("action", "back"))))
                // App management + radio toggles. Mutations are gated
                // in the service (human arm; own package refused);
                // outcomes that need the user on screen report
                // PENDING_USER_CONFIRM, never DONE.
                "screen_app_list" -> {
                    val apps = JSONArray()
                    svc.launcherApps(args.optInt("limit", 200)).forEach { (label, pkg) ->
                        apps.put(JSONObject().put("label", label).put("package", pkg))
                    }
                    JSONObject().put("apps", apps).put("count", apps.length())
                }
                AppManageGate.KILL_BACKGROUND_ACTION -> {
                    val pkg = args.optString("package").trim()
                    JSONObject().put("outcome", svc.killBackgroundApp(pkg))
                        .put("package", pkg)
                        .put("semantics",
                            AppManageGate.KILL_BACKGROUND_SEMANTICS)
                }
                "screen_app_uninstall" -> JSONObject().put("outcome",
                    svc.uninstallApp(args.optString("package").trim()))
                "screen_wifi" -> radioJson("wifi", args.optString("state"),
                    svc.wifiEnabled()) { svc.setWifi(it) }
                "screen_bluetooth" -> radioJson("bluetooth",
                    args.optString("state"), svc.bluetoothEnabled()) {
                    svc.setBluetooth(it) }
                "screen_stop" -> JSONObject().put("cancelled", svc.emergencyStopNow())
                "screen_reset" -> JSONObject().put("reset", svc.resetByHumanNow())
                else -> error("screen_unknown_action", "不支持的屏幕腿操作：$action")
            }
        } catch (e: Exception) {
            error("screen_failed", "屏幕腿执行失败：${e.stackTraceToString()}")
        }
    }

    private fun radioJson(
        radio: String, state: String, current: Boolean?,
        set: (Boolean) -> String,
    ): JSONObject {
        if (state.trim().lowercase() in setOf("", "status")) {
            return JSONObject().put("radio", radio)
                .put("enabled", current ?: JSONObject.NULL)
        }
        val on = AppManageGate.parseToggle(state)
            ?: return error("screen_bad_args", "state 须为 on/off/status")
        return JSONObject().put("radio", radio).put("outcome", set(on))
            .put("enabled_before", current ?: JSONObject.NULL)
    }

    private fun error(code: String, message: String): JSONObject =
        JSONObject().put("error", code).put("message", message)

    private fun pendingJson(p: PendingConfirmation): JSONObject = JSONObject()
        .put("id", p.id).put("element", p.elementNumber).put("label", p.label)
        .put("target_package", p.targetPackage).put("expires_at_ms", p.expiresAtMs)

    private fun auditJson(svc: ScreenLegAccessibilityService?): JSONArray {
        val arr = JSONArray()
        svc?.auditLog?.tail(50)?.forEach {
            arr.put(JSONObject().put("ts", it.tsMs).put("action", it.action)
                .put("detail", it.detail).put("outcome", it.outcome))
        }
        return arr
    }

    private fun observationJson(obs: Observation): JSONObject {
        val elements = JSONArray()
        obs.elements.forEach { e ->
            elements.put(JSONObject()
                .put("number", e.number)
                .put("label", e.label)
                .put("class", e.identity.className)
                .put("clickable", e.identity.clickable)
                .put("editable", e.editable)
                .put("scrollable", e.scrollable)
                .put("enabled", e.identity.enabled)
                .put("bounds", e.identity.bounds)
                .put("fingerprint", e.identity.fingerprint()))
        }
        return JSONObject()
            .put("target_package", obs.targetPackage)
            .put("foreground_package", obs.foregroundPackage)
            .put("window_id", obs.windowId)
            .put("version", obs.version)
            .put("diagnostics", obs.diagnostics)
            .put("elements", elements)
    }
}