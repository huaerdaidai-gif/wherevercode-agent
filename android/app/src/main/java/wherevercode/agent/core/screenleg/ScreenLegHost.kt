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
 * Phone toggles screen_airplane_mode/screen_dnd
 * (state=on/off/status, DND mode=priority/none/alarms) live in
 * ScreenPhoneToggles; second-wave device toggles
 * screen_location/screen_hotspot/screen_nfc/screen_auto_rotate
 * (state=on/off/status; location/hotspot ON needs confirm=true),
 * screen_screen_timeout and screen_font_scale (op=get/set,
 * clamped) live in ScreenDeviceToggles2. System limits report
 * explicitly; iOS is NOT_IMPLEMENTED for all of them.
 * Clipboard/file actions live in ScreenClipboardFiles.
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
                .put("clipboard_file_actions",
                    JSONArray(ScreenClipboardFiles.ACTIONS.sorted()))
                .put("phone_toggle_actions",
                    JSONArray(ScreenPhoneToggles.ACTIONS.sorted()))
                .put("device_toggle_actions",
                    JSONArray(ScreenDeviceToggles2.ACTIONS.sorted()))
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
                    observationJson(obs).put("dialog_buttons",
                        dialogButtonsJson(svc))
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
                "screen_multi_swipe" -> {
                    val jsonStrokes = args.optJSONArray("strokes")
                        ?: return error("screen_bad_args", "strokes 必须是轨迹数组")
                    val strokes = mutableListOf<List<Float>>()
                    for (i in 0 until jsonStrokes.length()) {
                        val stroke = jsonStrokes.optJSONArray(i)
                            ?: return error("screen_bad_args", "每条轨迹必须是四个坐标")
                        if (stroke.length() != 4) {
                            return error("screen_bad_args", "每条轨迹必须是四个坐标")
                        }
                        strokes += listOf(
                            stroke.optDouble(0, Double.NaN).toFloat(),
                            stroke.optDouble(1, Double.NaN).toFloat(),
                            stroke.optDouble(2, Double.NaN).toFloat(),
                            stroke.optDouble(3, Double.NaN).toFloat(),
                        )
                    }
                    JSONObject().put("outcome", svc.multiSwipe(strokes))
                }
                "screen_input" -> JSONObject().put("outcome",
                    svc.inputText(args.optInt("element", -1), args.optString("text")))
                // name: back/home/recents, launch:<pkg>, tap:x,y,
                // swipe:x1,y1,x2,y2, rotate:<direction>, lock,
                // wake_screen (see ScreenLegAccessibilityService.globalAction)
                "screen_global" -> JSONObject().put("outcome",
                    svc.globalAction(args.optString("name", args.optString("action", "back"))))
                "screen_ocr_locate" -> {
                    val query = args.optString("text",
                        args.optString("query")).trim()
                    if (query.isEmpty()) {
                        return error("screen_bad_args", "text 查询必填")
                    }
                    val outcome = svc.locateText(query, args.optBoolean("exact", false))
                    if (outcome.errorCode != null) {
                        return error(outcome.errorCode,
                            outcome.errorMessage ?: "OCR 定位失败")
                    }
                    val matches = JSONArray()
                    outcome.matches.forEach { m ->
                        matches.put(JSONObject()
                            .put("text", m.text)
                            .put("bounds", "${m.left},${m.top},${m.right},${m.bottom}")
                            .put("center_x", m.centerX)
                            .put("center_y", m.centerY)
                            .put("confidence", m.confidence?.toDouble() ?: JSONObject.NULL))
                    }
                    JSONObject()
                        .put("query", query)
                        .put("source", outcome.source)
                        .put("count", outcome.matches.size)
                        .put("matches", matches)
                }
                "screen_volume" -> svc.volumeControl(
                    args.optString("op", "get"), args.optString("stream", "music"),
                    if (args.has("percent")) args.optInt("percent") else null,
                    if (args.has("steps")) args.optInt("steps") else null)
                "screen_brightness" -> svc.brightnessControl(
                    args.optString("op", "get"),
                    if (args.has("percent")) args.optInt("percent") else null,
                    if (args.has("delta_percent"))
                        args.optInt("delta_percent") else null)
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
                "screen_airplane_mode" -> svc.airplaneControl(
                    args.optString("state"))
                "screen_dnd" -> svc.dndControl(
                    args.optString("state"), args.optString("mode"))
                in ScreenDeviceToggles2.ACTIONS ->
                    deviceToggleDispatch(svc, action, args)
                "screen_torch" -> svc.torchControl(args.optString("state"))
                "screen_vibrate" -> svc.vibrateControl(
                    if (args.has("duration_ms")) args.optLong("duration_ms") else null)
                "screen_device_status" -> svc.deviceStatus()
                in ScreenClipboardFiles.ACTIONS -> ScreenClipboardFiles.handle(
                    svc, action, args) { a, d, o -> svc.auditLog.add(a, d, o) }
                "screen_dialog" -> {
                    val op = args.optString("op", "observe").trim().lowercase()
                    if (op == "observe") {
                        JSONObject().put("dialog_buttons",
                            dialogButtonsJson(svc))
                            .put("count", svc.dialogButtons().size)
                    } else {
                        val role = ScreenSystemDialog.parseOp(op)
                            ?: return error("screen_bad_args",
                                "op 须为 observe/allow/deny/dismiss")
                        JSONObject().put("outcome", svc.dialogAction(role))
                            .put("op", op)
                    }
                }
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



    /** Second-wave device toggles: strict raw-JSON type check
     *  before dispatch (no optInt/optDouble/optBoolean/optString
     *  coercion). Illegal types are uniformly rejected and
     *  audited; the service is never called with coerced args. */
    private fun deviceToggleDispatch(
        svc: ScreenLegAccessibilityService,
        action: String,
        args: JSONObject,
    ): JSONObject {
        val raw = mutableMapOf<String, Any?>()
        val keys = args.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = args.get(key)
            raw[key] = if (value === JSONObject.NULL) null else value
        }
        return when (val parsed =
            ScreenDeviceToggles2.parseRawArgs(action, raw)) {
            is ScreenDeviceToggles2.RawParse.Invalid -> {
                svc.auditLog.add(action, "invalid:" + parsed.field,
                    "REJECTED_BAD_ARGS")
                JSONObject()
                    .put("outcome", "REJECTED_BAD_ARGS")
                    .put("error", "screen_bad_args")
                    .put("message",
                        action + " 参数类型不合法：" + parsed.field)
            }
            is ScreenDeviceToggles2.RawParse.Valid ->
                when (val a = parsed.args) {
                    is ScreenDeviceToggles2.RawArgs.Toggle ->
                        when (action) {
                            "screen_location" ->
                                svc.locationControl(a.state, a.confirm)
                            "screen_hotspot" ->
                                svc.hotspotControl(a.state, a.confirm)
                            "screen_nfc" -> svc.nfcControl(a.state)
                            else -> svc.autoRotateControl(a.state)
                        }
                    is ScreenDeviceToggles2.RawArgs.Timeout ->
                        svc.screenTimeoutControl(a.op, a.seconds)
                    is ScreenDeviceToggles2.RawArgs.FontScale ->
                        svc.fontScaleControl(a.op, a.scale)
                }
        }
    }

    private fun dialogButtonsJson(
        svc: ScreenLegAccessibilityService,
    ): JSONArray {
        val arr = JSONArray()
        svc.dialogButtons().forEach { b ->
            arr.put(JSONObject().put("label", b.label)
                .put("role", b.role.name.lowercase())
                .put("package", b.packageName)
                .put("bounds", b.bounds))
        }
        return arr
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
