package wherevercode.agent.core.screenleg

import org.json.JSONArray
import org.json.JSONObject

/**
 * Host tool surface for the screen leg: sealed-admin actions dispatched
 * from NativeHandServer to the accessibility service. Every failure is
 * an explicit error object, never a silent empty reply. Password node
 * text never leaves the service (collection already strips it).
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
                .put("capture", ScreenCaptureManager.statusJson())
                .put("audit", auditJson(svc))
        }
        if (action == "screen_capture_status") {
            // Status must stay queryable without the accessibility
            // service, as documented.
            return ScreenCaptureManager.statusJson()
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
                "screen_stop" -> JSONObject().put("cancelled", svc.emergencyStopNow())
                "screen_reset" -> JSONObject().put("reset", svc.resetByHumanNow())
                "screen_screenshot", "screen_capture" -> capture(action, svc) {
                    ScreenCaptureManager.screenshot(
                        svc, args.optInt("max_dimension", 1280))
                }
                "screen_record_start" -> capture(action, svc) {
                    ScreenCaptureManager.recordStart(
                        svc,
                        args.optInt("max_dimension", 1280),
                        args.optInt("fps", 15),
                        args.optLong("max_duration_ms", 30_000L))
                }
                "screen_record_stop" -> capture(action, svc) {
                    ScreenCaptureManager.recordStop(
                        svc, args.optBoolean("include_base64", false))
                }
                "screen_capture_status" -> ScreenCaptureManager.statusJson()
                "screen_capture_release" -> capture(action, svc) {
                    ScreenCaptureManager.release(svc)
                }
                else -> error("screen_unknown_action", "不支持的屏幕腿操作：$action")
            }
        } catch (e: Exception) {
            error("screen_failed", "屏幕腿执行失败：${e.stackTraceToString()}")
        }
    }

    /** Capture actions audit their outcome; the PNG/MP4 payload
     *  itself never enters the audit log. */
    private fun capture(
        action: String,
        svc: ScreenLegAccessibilityService,
        block: () -> JSONObject,
    ): JSONObject {
        val result = block()
        svc.auditLog.add(action, "",
            result.optString("error").ifBlank { "ok" })
        return result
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
