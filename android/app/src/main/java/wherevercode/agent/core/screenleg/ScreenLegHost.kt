package wherevercode.agent.core.screenleg

import org.json.JSONArray
import org.json.JSONObject
import wherevercode.agent.rustcore.RustRuntimeRules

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
 * Global power_menu/split_screen/take_screenshot/
 * accessibility_button plus screen_app_info (read-only),
 * screen_app_clear_cache (confirm + settings redirect only,
 * PENDING_USER_CONFIRM, never a fake cleared DONE) and
 * screen_app_open_settings live in ScreenGlobalApp.
 * Gesture/key actions (screen_multi_swipe, screen_gesture
 * long_press/double_tap/drag/pinch, screen_key
 * enter/backspace/tab/delete/space/cursor_left/cursor_right/
 * line_home/line_end/select_all/paste/copy/cut/dpad_*) live in
 * ScreenGestures; screen_input modes set/append/
 * insert_at_cursor/clear (clear needs confirm=true),
 * screen_text_action paste/copy/cut/select_all and screen_ime
 * status/show/hide live in ScreenInputSystem. Strict argument
 * types here: no optInt/optString coercion swallows bad args, and
 * audit never records input text. Android only, iOS
 * NOT_IMPLEMENTED.
 * Media/keep-awake screen_media/screen_keep_awake live in
 * ScreenMediaAwake; DONE for media only means the key was
 * dispatched, keep-awake is CPU-only (not screen-on).
 * Read-only device state is screen_device_status (optional
 * strict sections array; battery/network/radios/storage/memory/
 * cpu/screen/foreground/apps/brightness, location opt-in and
 * permission-gated with coordinates redacted; iOS NOT_IMPLEMENTED).
 * Notification list/click/dismiss live in ScreenNotifications
 * and need the user-granted notification access on top of this
 * service; without it they report REJECTED_PERMISSION_REQUIRED
 * with settings guidance, never a fake empty list. iOS has no
 * equivalent: NOT_IMPLEMENTED there (no public API to list,
 * click or dismiss other apps' notifications).
 */
object ScreenLegHost {

    fun handle(action: String, args: JSONObject): JSONObject {
        // Strict sweep: exact keys + raw JSON types for every action
        // that used to coerce via optInt/optString/optBoolean (a
        // string "true" must never pass a confirm gate, "1"/1.9
        // never become an element number). Already-strict actions
        // (gestures/global/app-info/device-toggles2/media/
        // notifications) keep their own validators; clipboard/file
        // validate inside ScreenClipboardFiles. Mirrors server.
        if (!strictArgsValid(action, args)) {
            return error("screen_bad_args", "$action 参数不合法")
        }
        val svc = ScreenLegAccessibilityService.instance
        // Rust PersistentHand gate at the production entry, as an
        // explicit verdict state machine (see [handGateDecision]):
        // `denied` and `needs_confirmation` NEVER fall through to
        // legacy dispatch; dangerous actions additionally fail
        // closed on no verdict / unknown verdict / untrusted
        // confirmation. Confirmation is trusted only when a human
        // approved the exact pending action in-app via
        // [approveHandConfirmationByHuman] -- an args
        // confirm/confirmed boolean is caller input, never proof.
        // Non-dangerous actions keep the legacy fallback on
        // no/unknown verdict. Status/stop/reset are exempt so the
        // stop can always be latched and cleared.
        val packageName = args.optString("package").trim()
            .ifBlank { svc?.targetPackage ?: "wherevercode.agent" }
        return gatedHandle(
            action = action,
            packageName = packageName,
            verdictProvider = { trustedConfirmed ->
                RustRuntimeRules.handSubmit(
                    System.currentTimeMillis(),
                    "screenleg:$action:${System.nanoTime()}",
                    "screenleg-host",
                    action,
                    packageName,
                    dangerous = isDangerousHandAction(action),
                    userConfirmed = trustedConfirmed,
                )
            },
            legacy = { handleLegacy(action, args, svc) },
        )
    }

    /**
     * Gate wrapper around legacy dispatch. [legacy] is invoked
     * only on an explicit allow decision; every block returns an
     * error object without touching Accessibility/legacy code.
     * Internal so integration tests can count legacy invocations.
     */
    internal fun gatedHandle(
        action: String,
        packageName: String,
        nowMs: Long = System.currentTimeMillis(),
        verdictProvider: (trustedConfirmed: Boolean) -> String?,
        legacy: () -> JSONObject,
    ): JSONObject {
        if (action in RUST_HAND_GATE_EXEMPT) return legacy()
        val dangerous = isDangerousHandAction(action)
        // Atomic one-time claim BEFORE the verdict provider and
        // legacy: a single synchronized check of exact
        // action+package+TTL that also consumes the approval.
        // Two concurrent requests can never both observe it;
        // the loser gets trustedConfirmed=false and blocks as
        // needs_confirmation. The approval is spent even if
        // the verdict then denies / is unavailable (fail
        // closed; a fresh human approval is required).
        val trustedConfirmed = dangerous &&
            ScreenHandConfirmation.claimApproved(action, packageName, nowMs)
        val verdict = try {
            verdictProvider(trustedConfirmed)
        } catch (_: RuntimeException) {
            // Judge exception == no verdict: dangerous fails
            // closed below, non-dangerous keeps legacy fallback.
            null
        }
        return when (handGateDecision(action, verdict, trustedConfirmed)) {
            HandGateDecision.ALLOW_LEGACY -> legacy()
            HandGateDecision.DENIED -> error(
                "screen_hand_denied",
                "Rust hand gate denied $action: $verdict",
            )
            HandGateDecision.NEEDS_CONFIRMATION -> {
                val pending = ScreenHandConfirmation.request(
                    action, packageName, nowMs)
                error(
                    "screen_hand_needs_confirmation",
                    "危险动作 $action 须人工在 App 内批准后重试" +
                        "（args confirm 布尔不算确认）",
                ).put("needs_confirmation", true)
                    .put("confirmation_id", pending.id)
                    .put("confirmation_expires_at_ms",
                        pending.expiresAtMs)
                    .put("action", action)
            }
            HandGateDecision.GATE_UNAVAILABLE -> error(
                "screen_hand_gate_unavailable",
                "危险动作 $action 的 Rust hand gate 无判定" +
                    "（未初始化/异常/未知 verdict），fail-closed 拒绝",
            ).put("needs_confirmation", false).put("action", action)
        }
    }

    internal enum class HandGateDecision {
        ALLOW_LEGACY, NEEDS_CONFIRMATION, DENIED, GATE_UNAVAILABLE,
    }

    internal fun isDangerousHandAction(action: String): Boolean =
        RUST_HAND_DANGEROUS.any { action.contains(it) }

    internal fun handGateDecision(
        action: String,
        verdict: String?,
        trustedConfirmed: Boolean,
    ): HandGateDecision {
        if (action in RUST_HAND_GATE_EXEMPT) {
            return HandGateDecision.ALLOW_LEGACY
        }
        val v = verdict?.trim().orEmpty()
        if (v.startsWith("denied")) return HandGateDecision.DENIED
        if (v.startsWith("needs_confirmation")) {
            return HandGateDecision.NEEDS_CONFIRMATION
        }
        if (!isDangerousHandAction(action)) {
            // Compat fallback: executed / no verdict / unknown
            // verdict never replace the legacy path here.
            return HandGateDecision.ALLOW_LEGACY
        }
        // Dangerous: only an explicit allow verdict backed by a
        // trusted human confirmation may reach legacy dispatch.
        if (!v.startsWith("executed")) {
            return HandGateDecision.GATE_UNAVAILABLE
        }
        return if (trustedConfirmed) HandGateDecision.ALLOW_LEGACY
        else HandGateDecision.NEEDS_CONFIRMATION
    }

    /**
     * Trusted confirmation entry: callable only from in-app UI
     * (human tap in the App), never from a hand/screen action --
     * no [handle] action maps to it, so a remote caller cannot
     * approve its own dangerous action.
     */
    fun approveHandConfirmationByHuman(id: Long): Boolean =
        ScreenHandConfirmation.approve(id, System.currentTimeMillis())

    fun rejectHandConfirmationByHuman(id: Long): Boolean =
        ScreenHandConfirmation.reject(id)

    /** Pending request for the in-app approval UI (exact
     * action + package the human is asked to approve). */
    internal fun pendingHandConfirmationForHuman():
        ScreenHandConfirmation.Pending? =
        ScreenHandConfirmation.pending(System.currentTimeMillis())

    private fun handleLegacy(
        action: String,
        args: JSONObject,
        svc: ScreenLegAccessibilityService?,
    ): JSONObject {
        if (action == "screen_status") {
            return JSONObject()
                .put("connected", svc != null)
                .put("status", svc?.statusLine() ?: "connected=false (enable accessibility service in system Settings)")
                .put("target_package", svc?.targetPackage ?: JSONObject.NULL)
                .put("last_observe_diagnostics",
                    svc?.lastObserveDiagnostics ?: JSONObject.NULL)
                .put("pending_confirmation", svc?.pendingConfirmation()?.let { pendingJson(it) } ?: JSONObject.NULL)
                .put("approved_confirmation", svc?.approvedConfirmation()?.let { pendingJson(it) } ?: JSONObject.NULL)
                .put("pending_hand_confirmation",
                    ScreenHandConfirmation.pending(
                        System.currentTimeMillis())?.let {
                        handPendingJson(it) } ?: JSONObject.NULL)
                .put("approved_hand_confirmation",
                    ScreenHandConfirmation.approved(
                        System.currentTimeMillis())?.let {
                        handPendingJson(it) } ?: JSONObject.NULL)
                .put("last_approve_result", svc?.lastApproveResult ?: JSONObject.NULL)
                .put("capture", ScreenCaptureManager.statusJson())
                .put("clipboard_file_actions",
                    JSONArray(ScreenClipboardFiles.ACTIONS.sorted()))
                .put("phone_toggle_actions",
                    JSONArray(ScreenPhoneToggles.ACTIONS.sorted()))
                .put("global_app_actions",
                    JSONArray(ScreenGlobalApp.ACTIONS.sorted()))
                .put("global_action_names",
                    JSONArray(ScreenGlobalApp.GLOBAL_NAMES.sorted()))
                .put("device_toggle_actions",
                    JSONArray(ScreenDeviceToggles2.ACTIONS.sorted()))
                .put("permission_actions",
                    JSONArray(listOf(ScreenPermissions.ACTION)))
                .put("permission_names",
                    JSONArray(ScreenPermissions.NAMES.sorted()))
                .put("gesture_actions",
                    JSONArray(ScreenGestures.ACTIONS.sorted()))
                .put("input_actions",
                    JSONArray(ScreenInputSystem.ACTIONS.sorted()))
                .put("input_modes", JSONArray(listOf(
                    "set", "append", "insert_at_cursor", "clear")))
                .put("ime_ops", JSONArray(listOf(
                    "status", "show", "hide")))
                .put("media_awake_actions",
                    JSONArray(ScreenMediaAwake.ACTIONS.sorted()))
                .put("notification_actions",
                    JSONArray(ScreenNotifications.ACTIONS.sorted()))
                .put("device_status_sections",
                    JSONArray(ScreenDeviceTools.STATUS_SECTIONS))
                .put("notification_listener_connected",
                    ScreenNotificationListenerService.instance != null)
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
                    if (!ScreenGestures.argKeysValid(
                            action, null, argKeys(args))) {
                        return error("screen_bad_args",
                            "screen_multi_swipe 参数不合法")
                    }
                    val jsonStrokes = args.optJSONArray("strokes")
                        ?: return error("screen_bad_args", "strokes 必须是轨迹数组")
                    if (jsonStrokes.length() !in
                        ScreenGestures.MULTI_MIN_STROKES..
                        ScreenGestures.MULTI_MAX_STROKES) {
                        return error("screen_bad_args",
                            "strokes 须为 2-10 条轨迹")
                    }
                    val strokes = mutableListOf<List<Float>>()
                    for (i in 0 until jsonStrokes.length()) {
                        val stroke = jsonStrokes.optJSONArray(i)
                            ?: return error("screen_bad_args", "每条轨迹必须是四个坐标")
                        if (stroke.length() != 4) {
                            return error("screen_bad_args", "每条轨迹必须是四个坐标")
                        }
                        val points = (0 until 4).map { j ->
                            strictNumber(stroke.opt(j))
                                ?: return error("screen_bad_args",
                                    "轨迹坐标必须是有限数字")
                        }
                        strokes += points.map { it.toFloat() }
                    }
                    val duration = optionalDuration(args)
                        ?: return error("screen_bad_args",
                            "duration_ms 必须是整数")
                    JSONObject().put("outcome",
                        svc.multiSwipe(strokes, duration.value))
                        .put("duration_ms",
                            ScreenGestures.clampMultiDuration(
                                duration.value))
                }
                "screen_gesture" -> {
                    val op = ScreenGestures.parseGestureOp(
                        args.opt("op") as? String ?: "")
                        ?: return error("screen_bad_args",
                            "op 须为 long_press/double_tap/drag/pinch")
                    if (!ScreenGestures.argKeysValid(
                            action, op, argKeys(args))) {
                        return error("screen_bad_args",
                            "screen_gesture 参数不合法")
                    }
                    val x = requiredNumber(args, "x")
                        ?: return error("screen_bad_args", "x 必须是有限数字")
                    val y = requiredNumber(args, "y")
                        ?: return error("screen_bad_args", "y 必须是有限数字")
                    val duration = optionalDuration(args)
                        ?: return error("screen_bad_args",
                            "duration_ms 必须是整数")
                    val req = when (op) {
                        ScreenGestures.GestureOp.DRAG -> {
                            val x2 = requiredNumber(args, "x2")
                                ?: return error("screen_bad_args",
                                    "x2 必须是有限数字")
                            val y2 = requiredNumber(args, "y2")
                                ?: return error("screen_bad_args",
                                    "y2 必须是有限数字")
                            ScreenGestures.GestureRequest(
                                op, x, y, x2 = x2, y2 = y2,
                                durationMs = duration.value)
                        }
                        ScreenGestures.GestureOp.PINCH -> {
                            val scale = requiredNumber(args, "scale")
                                ?: return error("screen_bad_args",
                                    "scale 必须是有限数字")
                            val span = optionalNumber(args, "span_px")
                                ?: return error("screen_bad_args",
                                    "span_px 必须是有限数字")
                            ScreenGestures.GestureRequest(
                                op, x, y, durationMs = duration.value,
                                scale = scale, spanPx = span.value)
                        }
                        else -> ScreenGestures.GestureRequest(
                            op, x, y, durationMs = duration.value)
                    }
                    val (outcome, usedDuration) = svc.screenGesture(req)
                    JSONObject().put("outcome", outcome)
                        .put("op", ScreenGestures.gestureOpName(op))
                        .put("duration_ms", usedDuration ?: JSONObject.NULL)
                }
                "screen_key" -> {
                    if (!ScreenGestures.argKeysValid(
                            action, null, argKeys(args))) {
                        return error("screen_bad_args",
                            "screen_key 参数不合法")
                    }
                    val op = ScreenGestures.parseKeyOp(
                        args.opt("op") as? String ?: "")
                        ?: return error("screen_bad_args",
                            "op 须为 enter/backspace/tab/delete/space/" +
                                "cursor_left/cursor_right/line_home/" +
                                "line_end/select_all/paste/copy/cut/" +
                                "dpad_up/dpad_down/dpad_left/" +
                                "dpad_right/dpad_center")
                    JSONObject().put("outcome", svc.screenKey(op))
                        .put("op", ScreenGestures.keyOpName(op))
                }
                "screen_input" -> {
                    // Strict types: element must be a JSON integer,
                    // text/mode strings, confirm a bool, no unknown
                    // keys. optInt/optString coercion must never
                    // turn bad args into a field write.
                    val rawElement = args.opt("element")
                    val element = when (rawElement) {
                        is Int -> rawElement
                        is Long -> rawElement.takeIf {
                            it in 1..Int.MAX_VALUE.toLong()
                        }?.toInt()
                        else -> null
                    }
                    val rawText = args.opt("text")
                    val rawMode = args.opt("mode")
                    val rawConfirm = args.opt("confirm")
                    val mode = ScreenInputSystem.parseInputMode(
                        rawMode as? String ?: "")
                    if (!ScreenInputSystem.inputArgKeysValid(
                            argKeys(args)) ||
                        element == null || element < 1 ||
                        (rawText != null && rawText !is String) ||
                        (rawMode != null && rawMode !is String) ||
                        (rawConfirm != null &&
                            rawConfirm !is Boolean) ||
                        mode == null ||
                        (mode != ScreenInputSystem.InputMode.CLEAR &&
                            rawText !is String)) {
                        svc.auditLog.add("input", "invalid",
                            "REJECTED_BAD_ARGS")
                        error("screen_bad_args",
                            "screen_input 参数不合法：element 整数、" +
                                "text 字符串、mode=set/append/" +
                                "insert_at_cursor/clear、" +
                                "confirm 布尔")
                    } else {
                        JSONObject().put("outcome", svc.inputText(
                            element, rawText as? String ?: "", mode,
                            rawConfirm as? Boolean ?: false))
                            .put("mode",
                                ScreenInputSystem.inputModeName(mode))
                    }
                }
                "screen_text_action" -> {
                    val op = ScreenInputSystem.parseTextAction(
                        args.opt("op") as? String ?: "")
                    if (!ScreenInputSystem.textActionArgKeysValid(
                            argKeys(args)) || op == null) {
                        error("screen_bad_args",
                            "op 须为 paste/copy/cut/select_all")
                    } else {
                        JSONObject().put("outcome", svc.textAction(op))
                            .put("op",
                                ScreenInputSystem.textActionName(op))
                    }
                }
                "screen_ime" -> {
                    val rawOp = args.opt("op")
                    val op = ScreenInputSystem.parseImeOp(
                        rawOp as? String ?: "")
                    if (!ScreenInputSystem.imeArgKeysValid(
                            argKeys(args)) ||
                        (rawOp != null && rawOp !is String) ||
                        op == null) {
                        error("screen_bad_args",
                            "op 须为 status/show/hide")
                    } else {
                        svc.imeControl(op)
                    }
                }
                // name: back/home/recents, launch:<pkg>, tap:x,y,
                // swipe:x1,y1,x2,y2, rotate:<direction>, lock,
                // wake_screen, notifications/quick_settings/
                // dismiss_shade, power_menu/split_screen/
                // take_screenshot/accessibility_button/
                // accessibility_button_chooser/
                // accessibility_shortcut/accessibility_all_apps/
                // dpad_* (one arm tier: armed unless own App
                // foreground, wake excepted as recovery;
                // unsupported system/API is an explicit
                // rejection, see ScreenGlobalApp)
                "screen_global" -> {
                    val rawName = args.opt("name")
                        ?: args.opt("action")
                    if (!ScreenGlobalApp.argKeysValid(
                            action, argKeys(args)) ||
                        rawName !is String) {
                        error("screen_bad_args",
                            "screen_global 参数不合法")
                    } else {
                        JSONObject().put("outcome",
                            svc.globalAction(rawName))
                    }
                }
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
                "screen_app_info" -> {
                    val rawPkg = args.opt("package")
                    if (!ScreenGlobalApp.argKeysValid(
                            action, argKeys(args)) ||
                        rawPkg !is String) {
                        error("screen_bad_args",
                            "screen_app_info 参数不合法")
                    } else svc.appInfo(rawPkg.trim())
                }
                "screen_app_clear_cache" -> {
                    val rawPkg = args.opt("package")
                    val rawMode = args.opt("mode")
                    val rawConfirm = args.opt("confirm")
                    if (!ScreenGlobalApp.argKeysValid(
                            action, argKeys(args)) ||
                        rawPkg !is String ||
                        (rawMode != null && rawMode !is String) ||
                        (rawConfirm != null &&
                            rawConfirm !is Boolean)) {
                        error("screen_bad_args",
                            "screen_app_clear_cache 参数不合法")
                    } else {
                        val mode = rawMode as? String ?: "cache"
                        val r = svc.clearAppCache(rawPkg.trim(), mode,
                            rawConfirm as? Boolean ?: false)
                        JSONObject().put("outcome", r.outcome)
                            .put("package", r.packageName)
                            .put("mode",
                                ScreenGlobalApp.parseClearMode(mode)
                                    ?: mode)
                            .put("semantics", r.semantics)
                            .put("needs_confirmation",
                                r.outcome ==
                                    "REJECTED_CONFIRMATION_REQUIRED")
                    }
                }
                "screen_app_open_settings" -> {
                    val rawPkg = args.opt("package")
                    if (!ScreenGlobalApp.argKeysValid(
                            action, argKeys(args)) ||
                        rawPkg !is String) {
                        error("screen_bad_args",
                            "screen_app_open_settings 参数不合法")
                    } else {
                    val r = svc.openAppSettings(rawPkg.trim())
                    JSONObject().put("outcome", r.outcome)
                        .put("package", r.packageName)
                        .put("semantics", r.semantics)
                    }
                }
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
                "screen_permission" -> permissionDispatch(svc, args)
                "screen_media" -> mediaJson(svc, args)
                "screen_keep_awake" -> keepAwakeJson(svc, args)
                ScreenNotifications.LIST_ACTION -> {
                    // Exact keys; limit must be a JSON integer when
                    // present (optInt would coerce strings/doubles).
                    // Absent limit defaults; a present limit
                    // that is not an Int-range JSON integer
                    // (incl. Long overflow) rejects -- it must
                    // never fall through to the default.
                    val (limitValid, limit) =
                        ScreenNotifications.parseLimitArg(
                            args.opt("limit"))
                    if (!ScreenNotifications.argKeysValid(
                            action, argKeys(args)) || !limitValid) {
                        JSONObject().put("outcome",
                            "REJECTED_BAD_ARGS")
                    } else {
                        svc.notificationList(limit)
                    }
                }
                ScreenNotifications.ACTION_ACTION -> {
                    val rawConfirm = args.opt("confirm")
                    val rawOp = args.opt("op")
                    val rawKey = args.opt("key")
                    if (!ScreenNotifications.argKeysValid(
                            action, argKeys(args)) ||
                        (rawConfirm != null &&
                            rawConfirm !is Boolean) ||
                        rawOp !is String ||
                        (rawKey != null && rawKey !is String)) {
                        JSONObject().put("outcome",
                            "REJECTED_BAD_ARGS")
                    } else {
                        svc.notificationAction(
                            rawOp, rawKey as? String ?: "",
                            rawConfirm as? Boolean ?: false)
                    }
                }
                "screen_torch" -> svc.torchControl(args.optString("state"))
                "screen_vibrate" -> svc.vibrateControl(
                    if (args.has("duration_ms")) args.optLong("duration_ms") else null)
                "screen_device_status" -> {
                    // Strict read-only contract: only an optional
                    // sections array; unknown keys, non-array,
                    // empty/duplicate/unknown/non-string sections
                    // reject explicitly (mirrors the server).
                    val rawSections = args.opt("sections")
                    val parsed = if (rawSections == null) {
                        if (argKeys(args).isEmpty())
                            ScreenDeviceTools.DEFAULT_STATUS_SECTIONS
                        else null
                    } else if (rawSections is JSONArray &&
                        argKeys(args) == setOf("sections")) {
                        ScreenDeviceTools.parseStatusSections(
                            (0 until rawSections.length()).map {
                                rawSections.opt(it) })
                    } else null
                    if (parsed == null) {
                        JSONObject().put("outcome",
                            "REJECTED_BAD_ARGS")
                    } else svc.deviceStatus(parsed)
                }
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
                "screen_stop" -> {
                    ScreenHandConfirmation.clear()
                    val cancelled = svc.emergencyStopNow()
                    // Dual-write the latched stop into Rust
                    // PersistentHand so the gate above denies
                    // later actions across process restart.
                    RustRuntimeRules.handEmergencyStop(
                        System.currentTimeMillis(), "human",
                    )
                    JSONObject().put("cancelled", cancelled)
                }
                "screen_reset" -> {
                    ScreenHandConfirmation.clear()
                    val reset = svc.resetByHumanNow()
                    RustRuntimeRules.handResetStop(
                        System.currentTimeMillis(), "human",
                    )
                    JSONObject().put("reset", reset)
                }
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
            error("screen_failed", "屏幕腿执行失败：${e.javaClass.simpleName}")
        }
    }




    private fun strictArgsValid(action: String, args: JSONObject): Boolean {
        val keys = argKeys(args)
        fun keysOk(vararg allowed: String) = keys.all { it in allowed }
        fun strOk(key: String, max: Int = 4000): Boolean =
            !args.has(key) || (args.opt(key) is String &&
                (args.opt(key) as String).length <= max)
        fun intOk(key: String, lo: Long, hi: Long): Boolean {
            if (!args.has(key)) return true
            val v = when (val raw = args.opt(key)) {
                is Int -> raw.toLong()
                is Long -> raw
                else -> return false
            }
            return v in lo..hi
        }
        fun boolOk(key: String) =
            !args.has(key) || args.opt(key) is Boolean
        fun tokenOk(key: String, vararg tokens: String): Boolean {
            if (!args.has(key)) return true
            val v = args.opt(key) as? String ?: return false
            return v.trim().lowercase() in tokens
        }
        fun pkgOk(): Boolean {
            if (!args.has("package")) return false
            val v = args.opt("package") as? String ?: return false
            return v.trim().matches(
                Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) &&
                v.trim().length <= 200
        }
        val stateTokens = arrayOf("on", "off", "status", "enable",
            "disable", "enabled", "disabled", "true", "false", "1", "0")
        return when (action) {
            "screen_status", "screen_observe", "screen_stop",
            "screen_reset",
            "screen_capture_status", "screen_capture_release" ->
                keys.isEmpty()
            "screen_set_target" -> keysOk("package") &&
                (!args.has("package") ||
                    ((args.opt("package") as? String)?.trim()
                        ?.let { it.isEmpty() || pkgOk() } == true))
            "screen_click" -> keysOk("element") &&
                args.has("element") && intOk("element", 1, 500)
            "screen_swipe" -> keysOk("element", "direction") &&
                args.has("element") && intOk("element", 1, 500) &&
                tokenOk("direction", "up", "down", "left", "right")
            "screen_input" -> keysOk("element", "text", "mode",
                "confirm") && args.has("element") &&
                intOk("element", 1, Int.MAX_VALUE.toLong()) &&
                strOk("text") &&
                tokenOk("mode", "", "set", "append", "insert",
                    "insert_at_cursor", "clear") &&
                boolOk("confirm")
            "screen_device_status" -> keysOk("sections") &&
                run {
                    if (!args.has("sections")) true else {
                        val arr = args.optJSONArray("sections")
                        val names = if (arr == null) null else
                            (0 until arr.length()).map {
                                arr.opt(it) as? String
                            }
                        arr != null && arr.length() > 0 &&
                            names != null &&
                            names.all { it != null } &&
                            names.map { it!!.trim().lowercase() }
                                .let { lowered ->
                                    lowered.size ==
                                        lowered.toSet().size &&
                                    lowered.all { it in setOf(
                                        "battery", "network", "radios",
                                        "storage", "memory", "cpu",
                                        "screen", "foreground", "apps",
                                        "brightness", "location") }
                                }
                    }
                }
            "screen_ocr_locate" -> keysOk("text", "query", "exact") &&
                (args.has("text") xor args.has("query")) &&
                strOk("text", 200) && strOk("query", 200) &&
                boolOk("exact") &&
                ((args.opt("text") as? String)
                    ?: (args.opt("query") as? String))
                    ?.trim()?.isNotEmpty() == true
            "screen_volume" -> keysOk("op", "stream", "percent", "steps") &&
                tokenOk("op", "get", "set", "up", "down", "mute",
                    "unmute") &&
                tokenOk("stream", "music", "ring", "notification",
                    "alarm", "call") &&
                intOk("percent", 0, 100) && intOk("steps", 1, 20) &&
                (!(args.opt("op") as? String)
                    ?.trim()?.lowercase().equals("set") ||
                    args.has("percent"))
            "screen_brightness" ->
                keysOk("op", "percent", "delta_percent") &&
                tokenOk("op", "get", "set", "up", "down", "auto_on",
                    "auto_off") &&
                intOk("percent", 0, 100) &&
                intOk("delta_percent", 1, 100) &&
                (!(args.opt("op") as? String)
                    ?.trim()?.lowercase().equals("set") ||
                    args.has("percent"))
            "screen_app_list" -> keysOk("limit") &&
                intOk("limit", 1, 500)
            "screen_app_kill_background", "screen_app_uninstall" ->
                keysOk("package") && pkgOk()
            "screen_wifi", "screen_bluetooth",
            "screen_airplane_mode" -> keysOk("state") &&
                tokenOk("state", *stateTokens)
            "screen_dnd" -> keysOk("state", "mode") &&
                tokenOk("state", *stateTokens) &&
                tokenOk("mode", "", "priority", "important", "none",
                    "total", "alarms", "alarm")
            "screen_torch" -> keysOk("state") &&
                tokenOk("state", "on", "off") && args.has("state")
            "screen_vibrate" -> keysOk("duration_ms") &&
                intOk("duration_ms", 1, 10000)
            "screen_dialog" -> keysOk("op") &&
                tokenOk("op", "observe", "allow", "deny", "dismiss")
            "screen_screenshot", "screen_capture" ->
                keysOk("max_dimension") &&
                intOk("max_dimension", 320, 2560)
            "screen_record_start" ->
                keysOk("max_dimension", "fps", "max_duration_ms") &&
                intOk("max_dimension", 320, 2560) &&
                intOk("fps", 5, 30) &&
                intOk("max_duration_ms", 1000, 120000)
            "screen_record_stop" -> keysOk("include_base64") &&
                boolOk("include_base64")
            else -> true
        }
    }

    /** screen_permission: strict raw-JSON parse, then service. */
    private fun permissionDispatch(
        svc: ScreenLegAccessibilityService,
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
            ScreenPermissions.parseRawArgs(raw)) {
            is ScreenPermissions.RawParse.Invalid -> {
                svc.auditLog.add("permission",
                    "invalid:" + parsed.field, "REJECTED_BAD_ARGS")
                JSONObject()
                    .put("outcome", "REJECTED_BAD_ARGS")
                    .put("error", "screen_bad_args")
                    .put("message",
                        "screen_permission 参数类型不合法：" +
                            parsed.field)
            }
            is ScreenPermissions.RawParse.Valid ->
                svc.permissionControl(parsed.args)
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

    /** Strict JSON number: strings/booleans/null never coerce. */
    private fun argKeys(args: JSONObject): Set<String> {
        val keys = mutableSetOf<String>()
        val it = args.keys()
        while (it.hasNext()) keys += it.next()
        return keys
    }

    private fun strictNumber(value: Any?): Double? =
        (value as? Number)?.toDouble()?.takeIf { it.isFinite() }

    private fun requiredNumber(args: JSONObject, name: String): Double? =
        if (args.has(name)) strictNumber(args.opt(name)) else null

    /** Box so "absent" (value=null) differs from "invalid" (box=null). */
    private class OptionalValue<T>(val value: T?)

    private fun optionalNumber(
        args: JSONObject, name: String,
    ): OptionalValue<Double>? = when {
        !args.has(name) || args.isNull(name) -> OptionalValue(null)
        else -> strictNumber(args.opt(name))?.let { OptionalValue(it) }
    }

    private fun optionalDuration(
        args: JSONObject,
    ): OptionalValue<Long>? = when {
        !args.has("duration_ms") || args.isNull("duration_ms") ->
            OptionalValue(null)
        else -> {
            val raw = args.opt("duration_ms") as? Number
            val value = raw?.toDouble()
            if (value == null || !value.isFinite() ||
                value != Math.floor(value) ||
                value < Long.MIN_VALUE.toDouble() ||
                value > Long.MAX_VALUE.toDouble()) null
            else OptionalValue(value.toLong())
        }
    }

    // Unknown keys / non-string op / non-integer minutes are
    // rejected device-side too (server mirrors this contract);
    // optString/optInt defaults must never swallow bad args.
    private fun mediaJson(
        svc: ScreenLegAccessibilityService,
        args: JSONObject,
    ): JSONObject {
        val keys = args.keys().asSequence().toSet()
        if (!keys.all { it == "op" }) {
            return error("screen_bad_args",
                "screen_media 参数不合法")
        }
        val op = if (args.has("op")) {
            args.get("op") as? String
                ?: return error("screen_bad_args", "op 须为字符串")
        } else {
            "status"
        }
        return svc.mediaControl(op)
    }

    private fun keepAwakeJson(
        svc: ScreenLegAccessibilityService,
        args: JSONObject,
    ): JSONObject {
        val keys = args.keys().asSequence().toSet()
        if (!keys.all { it == "op" || it == "minutes" }) {
            return error("screen_bad_args",
                "screen_keep_awake 参数不合法")
        }
        val op = if (args.has("op")) {
            args.get("op") as? String
                ?: return error("screen_bad_args", "op 须为字符串")
        } else {
            "status"
        }
        val minutes: Int? = if (args.has("minutes")) {
            when (val value = args.get("minutes")) {
                is Int -> value
                is Long ->
                    if (value in Int.MIN_VALUE.toLong()..
                        Int.MAX_VALUE.toLong()) {
                        value.toInt()
                    } else {
                        return error("screen_bad_args",
                            "minutes 须为 1..240 整数")
                    }
                else -> return error("screen_bad_args",
                    "minutes 须为 1..240 整数")
            }
        } else {
            null
        }
        return svc.keepAwakeControl(op, minutes)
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

    private val RUST_HAND_GATE_EXEMPT = setOf(
        "screen_status", "screen_capture_status",
        "screen_stop", "screen_reset",
    )

    private val RUST_HAND_DANGEROUS = listOf(
        "uninstall", "delete", "pay", "install", "grant",
        "force_stop", "kill", "clear_cache",
    )

    private fun error(code: String, message: String): JSONObject =
        JSONObject().put("error", code).put("message", message)

    private fun handPendingJson(
        p: ScreenHandConfirmation.Pending,
    ): JSONObject = JSONObject()
        .put("id", p.id).put("action", p.action)
        .put("package", p.packageName)
        .put("expires_at_ms", p.expiresAtMs)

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

/**
 * Trusted, in-process confirmation for dangerous hand actions.
 * A pending request is created when the gate blocks an action;
 * only a human approving in-app ([ScreenLegHost
 * .approveHandConfirmationByHuman]) arms a one-time approval for
 * the exact action+package, consumed on the allowed retry.
 * Caller-supplied args booleans never enter this registry.
 * Emergency stop / reset clear both slots.
 */
internal object ScreenHandConfirmation {
    data class Pending(
        val id: Long,
        val action: String,
        val packageName: String,
        val expiresAtMs: Long,
    )

    private var nextId = 1L
    private var pendingSlot: Pending? = null
    private var approvedSlot: Pending? = null

    @Synchronized
    fun request(action: String, packageName: String, nowMs: Long): Pending {
        pending(nowMs)?.let {
            if (it.action == action && it.packageName == packageName) {
                return it
            }
        }
        val created = Pending(nextId++, action, packageName,
            nowMs + PENDING_TTL_MS)
        pendingSlot = created
        return created
    }

    @Synchronized
    fun approve(id: Long, nowMs: Long): Boolean {
        val current = pending(nowMs) ?: return false
        if (current.id != id) return false
        pendingSlot = null
        approvedSlot = current.copy(expiresAtMs = nowMs + APPROVED_TTL_MS)
        return true
    }

    @Synchronized
    fun reject(id: Long): Boolean {
        if (pendingSlot?.id == id) { pendingSlot = null; return true }
        if (approvedSlot?.id == id) { approvedSlot = null; return true }
        return false
    }

    @Synchronized
    fun pending(nowMs: Long): Pending? {
        val current = pendingSlot ?: return null
        if (nowMs > current.expiresAtMs) { pendingSlot = null; return null }
        return current
    }

    @Synchronized
    fun approved(nowMs: Long): Pending? {
        val current = approvedSlot ?: return null
        if (nowMs > current.expiresAtMs) { approvedSlot = null; return null }
        return current
    }

    /**
     * Atomically claim the one-time approval: exact
     * action+package+TTL checked and the slot consumed in
     * this single synchronized operation, so concurrent
     * callers cannot both pass (no has/consume window).
     */
    @Synchronized
    fun claimApproved(
        action: String,
        packageName: String,
        nowMs: Long,
    ): Boolean {
        val current = approved(nowMs) ?: return false
        if (current.action != action ||
            current.packageName != packageName) return false
        approvedSlot = null
        return true
    }

    @Synchronized
    fun clear() {
        pendingSlot = null
        approvedSlot = null
    }

    private const val PENDING_TTL_MS = 60_000L
    private const val APPROVED_TTL_MS = 60_000L
}
