package wherevercode.agent.core.screenleg

/**
 * Pure logic for the global-action + app-detail screen tools that
 * were still missing after back/home/recents/shade/launch/tap/swipe/
 * rotate/lock/wake and app_list/kill_background/uninstall:
 *
 * - screen_global names back/home/recents/notifications/
 *   quick_settings/dismiss_shade, power_menu / split_screen /
 *   take_screenshot / accessibility_button /
 *   accessibility_button_chooser / accessibility_shortcut /
 *   accessibility_all_apps and dpad_up/down/left/right/center
 *   (AccessibilityService.performGlobalAction). All of them share
 *   one arm tier (deviceGlobalAllowed): own App measured in the
 *   foreground is direct, anything else needs a human arm. Only
 *   wake/wake_screen/wake_front (recovery, handled in the service)
 *   stay unarmed; lock/rotate/launch/tap/swipe keep their existing
 *   target-match gates, which are at least as strict.
 * - screen_app_info (read-only package detail).
 * - screen_app_clear_cache (confirm-gated settings redirect only).
 * - screen_app_open_settings (system app-details page).
 *
 * Android-free so unit tests cover the argument contract, the gates
 * and the outcome semantics without a device; the service adapts
 * PackageManager / StorageStatsManager / intents to the backends
 * below.
 *
 * System limits are reported, never faked:
 * - performGlobalAction returning false (split-screen unsupported by
 *   the foreground app, no accessibility button configured, OEM
 *   refusal) is an explicit REJECTED_UNSUPPORTED_SYSTEM, and an API
 *   level below the action's introduction is
 *   REJECTED_UNSUPPORTED_API. Neither is ever DONE.
 * - A non-system app cannot clear another app's cache or data:
 *   deleteApplicationCacheFiles needs the signature-level
 *   CLEAR_APP_CACHE permission and clearApplicationUserData only
 *   clears the caller's own data. screen_app_clear_cache therefore
 *   only opens the system app-details page (Storage > Clear cache /
 *   Clear storage is tapped by the user) and reports
 *   PENDING_USER_CONFIRM with semantics saying exactly that. It
 *   never claims the cache/data was cleared.
 * - App storage sizes need user-granted usage access
 *   (PACKAGE_USAGE_STATS appop); without it storage is null plus an
 *   explicit unavailable reason, never invented numbers.
 * - iOS has no screen leg and no public API for any of this; the
 *   actions are NOT_IMPLEMENTED there (docs/phone-global-app-
 *   20261229.md), never faked as parity.
 *
 * Gates follow the existing tiering: app_info is read-only (no arm,
 * own package allowed); the four global actions and open_settings
 * are device-global, so they need a human arm unless the measured
 * foreground is our own App; clear_cache additionally needs an
 * explicit confirm=true and refuses our own package outright (the
 * leg never wipes itself), same as kill_background/uninstall.
 */
object ScreenGlobalApp {

    val ACTIONS = setOf(
        "screen_app_info", "screen_app_clear_cache",
        "screen_app_open_settings",
    )

    /** Every screen_global name handled here (canonical forms). */
    val GLOBAL_NAMES = setOf(
        "back", "home", "recents", "notifications", "quick_settings",
        "dismiss_shade",
        "power_menu", "split_screen", "take_screenshot",
        "accessibility_button", "accessibility_button_chooser",
        "accessibility_shortcut", "accessibility_all_apps",
        "dpad_up", "dpad_down", "dpad_left", "dpad_right",
        "dpad_center",
    )

    /** Accepted aliases mapped to their canonical name. */
    val GLOBAL_ALIASES = mapOf(
        "notification_shade" to "notifications",
        "close_shade" to "dismiss_shade",
        "button_chooser" to "accessibility_button_chooser",
        "all_apps" to "accessibility_all_apps",
    )

    // AccessibilityService.GLOBAL_ACTION_* values, mirrored
    // Android-free so the mapping is unit-testable. Note
    // ACCESSIBILITY_BUTTON is 11 (10 is KEYCODE_HEADSETHOOK) and
    // the accessibility-button family arrived in API 31, dpad in
    // API 33 -- an earlier cut had 10/API 28 and would have rung
    // the headset hook instead.
    const val GLOBAL_ACTION_BACK = 1
    const val GLOBAL_ACTION_HOME = 2
    const val GLOBAL_ACTION_RECENTS = 3
    const val GLOBAL_ACTION_NOTIFICATIONS = 4
    const val GLOBAL_ACTION_QUICK_SETTINGS = 5
    const val GLOBAL_ACTION_POWER_DIALOG = 6
    const val GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN = 7
    const val GLOBAL_ACTION_TAKE_SCREENSHOT = 9
    const val GLOBAL_ACTION_ACCESSIBILITY_BUTTON = 11
    const val GLOBAL_ACTION_ACCESSIBILITY_BUTTON_CHOOSER = 12
    const val GLOBAL_ACTION_ACCESSIBILITY_SHORTCUT = 13
    const val GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS = 14
    const val GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE = 15
    const val GLOBAL_ACTION_DPAD_UP = 16
    const val GLOBAL_ACTION_DPAD_DOWN = 17
    const val GLOBAL_ACTION_DPAD_LEFT = 18
    const val GLOBAL_ACTION_DPAD_RIGHT = 19
    const val GLOBAL_ACTION_DPAD_CENTER = 20

    /** Settings.ACTION_APPLICATION_DETAILS_SETTINGS, mirrored. */
    const val APP_DETAILS_SETTINGS_ACTION =
        "android.settings.APPLICATION_DETAILS_SETTINGS"

    const val CLEAR_CACHE_SEMANTICS =
        "settings_redirect_only_cache_not_cleared_by_app_user_taps_" +
            "storage_clear_cache"
    const val CLEAR_DATA_SEMANTICS =
        "settings_redirect_only_data_not_cleared_by_app_user_taps_" +
            "storage_clear_storage"

    /** Canonical global name, or null when not one of ours. */
    /** Exact device-side argument keys; unknown keys fail closed. */
    fun argKeysValid(action: String, keys: Set<String>): Boolean =
        when (action) {
            "screen_global" ->
                keys.all { it in setOf("name", "action") } &&
                    keys.size == 1
            "screen_app_info", "screen_app_open_settings" ->
                keys.all { it == "package" }
            "screen_app_clear_cache" -> keys.all {
                it in setOf("package", "mode", "confirm")
            }
            else -> false
        }

    fun parseGlobalName(raw: String): String? {
        val name = raw.trim().lowercase()
        return GLOBAL_ALIASES[name] ?: name.takeIf { it in GLOBAL_NAMES }
    }

    /** performGlobalAction constant for [name]; null if unknown. */
    fun globalActionConstant(name: String): Int? = when (name) {
        "back" -> GLOBAL_ACTION_BACK
        "home" -> GLOBAL_ACTION_HOME
        "recents" -> GLOBAL_ACTION_RECENTS
        "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
        "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
        "power_menu" -> GLOBAL_ACTION_POWER_DIALOG
        "split_screen" -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
        "take_screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
        "accessibility_button" -> GLOBAL_ACTION_ACCESSIBILITY_BUTTON
        "accessibility_button_chooser" ->
            GLOBAL_ACTION_ACCESSIBILITY_BUTTON_CHOOSER
        "accessibility_shortcut" ->
            GLOBAL_ACTION_ACCESSIBILITY_SHORTCUT
        "accessibility_all_apps" ->
            GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS
        "dismiss_shade" -> GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
        "dpad_up" -> GLOBAL_ACTION_DPAD_UP
        "dpad_down" -> GLOBAL_ACTION_DPAD_DOWN
        "dpad_left" -> GLOBAL_ACTION_DPAD_LEFT
        "dpad_right" -> GLOBAL_ACTION_DPAD_RIGHT
        "dpad_center" -> GLOBAL_ACTION_DPAD_CENTER
        else -> null
    }

    /** First API level providing the action; null if unknown. */
    fun globalActionMinSdk(name: String): Int? = when (name) {
        "back", "home", "recents", "notifications",
        "quick_settings" -> 16
        "power_menu" -> 21
        "split_screen" -> 24
        "take_screenshot" -> 28
        "accessibility_button", "accessibility_button_chooser",
        "accessibility_shortcut", "accessibility_all_apps",
        "dismiss_shade" -> 31
        "dpad_up", "dpad_down", "dpad_left", "dpad_right",
        "dpad_center" -> 33
        else -> null
    }

    /**
     * Device-global gate, same tiering as lock/rotate/radio: our own
     * App measured in the foreground is direct; anything else (other
     * App, launcher, unknown foreground) needs a human arm. The
     * agent-set target package is not authorization.
     */
    fun deviceGlobalAllowed(
        measuredForeground: String?,
        ownPackage: String,
        humanArmed: Boolean,
    ): Boolean =
        measuredForeground == ownPackage || humanArmed

    interface GlobalBackend {
        val sdkInt: Int
        /** performGlobalAction; false = system refused/unsupported. */
        fun perform(actionConstant: Int): Boolean
    }

    data class GlobalOutcome(val outcome: String, val name: String)

    /**
     * Execute one global action. [allowed] is the
     * deviceGlobalAllowed verdict from the service. Unsupported API
     * and system refusal are explicit rejections, never DONE.
     */
    fun executeGlobal(
        name: String,
        allowed: Boolean,
        backend: GlobalBackend,
    ): GlobalOutcome {
        val constant = globalActionConstant(name)
            ?: return GlobalOutcome("REJECTED_BAD_ACTION", name)
        if (!allowed) {
            return GlobalOutcome("REJECTED_CONFIRMATION_REQUIRED", name)
        }
        val minSdk = globalActionMinSdk(name)!!
        if (backend.sdkInt < minSdk) {
            return GlobalOutcome("REJECTED_UNSUPPORTED_API", name)
        }
        val ok = try {
            backend.perform(constant)
        } catch (_: Exception) {
            false
        }
        return GlobalOutcome(
            if (ok) "DONE" else "REJECTED_UNSUPPORTED_SYSTEM", name)
    }

    /** Permission summary for screen_app_info. */
    data class PermissionSummary(
        val requestedCount: Int,
        val grantedCount: Int,
        /** Granted permission names, sorted, capped. */
        val granted: List<String>,
        val grantedTruncated: Boolean,
    )

    const val MAX_GRANTED_PERMISSIONS_LISTED = 100

    /**
     * Summarize requested permissions against their grant flags
     * (PackageInfo.requestedPermissions / requestedPermissionsFlags;
     * REQUESTED_PERMISSION_GRANTED = 0x2). Mismatched list sizes are
     * tolerated by treating missing flags as not granted; duplicate
     * requested names count once.
     */
    fun summarizePermissions(
        requested: List<String>,
        grantedFlags: List<Boolean>,
    ): PermissionSummary {
        val byName = LinkedHashMap<String, Boolean>()
        requested.forEachIndexed { i, name ->
            val granted = grantedFlags.getOrElse(i) { false }
            byName[name] = (byName[name] ?: false) || granted
        }
        val granted = byName.filterValues { it }.keys.sorted()
        return PermissionSummary(
            requestedCount = byName.size,
            grantedCount = granted.size,
            granted = granted.take(MAX_GRANTED_PERMISSIONS_LISTED),
            grantedTruncated =
                granted.size > MAX_GRANTED_PERMISSIONS_LISTED,
        )
    }

    /** clear_cache mode: cache (default) or data; null = bad args. */
    fun parseClearMode(raw: String): String? =
        when (raw.trim().lowercase()) {
            "", "cache" -> "cache"
            "data", "storage" -> "data"
            else -> null
        }

    fun clearSemantics(mode: String): String =
        if (mode == "data") CLEAR_DATA_SEMANTICS
        else CLEAR_CACHE_SEMANTICS

    interface AppSettingsBackend {
        fun isInstalled(pkg: String): Boolean
        /** Open the system app-details page; true if launched. */
        fun openAppDetailsSettings(pkg: String): Boolean
    }

    data class AppActionOutcome(
        val outcome: String,
        val packageName: String,
        val semantics: String,
    )

    /**
     * screen_app_clear_cache. Confirm + arm + own-package refusal
     * first (fail-closed, in that order so a missing confirm is
     * reported as such), then the settings redirect. The outcome is
     * PENDING_USER_CONFIRM on success: the user still has to tap
     * Storage > Clear cache/storage; nothing was cleared by us.
     */
    fun executeClearCache(
        pkg: String,
        mode: String,
        confirm: Boolean,
        humanArmed: Boolean,
        ownPackage: String,
        backend: AppSettingsBackend,
    ): AppActionOutcome {
        val semantics = clearSemantics(mode)
        fun out(outcome: String) = AppActionOutcome(outcome, pkg, semantics)
        if (!AppManageGate.validPackage(pkg)) {
            return out("REJECTED_BAD_ACTION")
        }
        if (pkg == ownPackage) return out("REJECTED_OWN_PACKAGE")
        if (!confirm) return out("REJECTED_CONFIRMATION_REQUIRED")
        if (!humanArmed) return out("REJECTED_CONFIRMATION_REQUIRED")
        if (!backend.isInstalled(pkg)) return out("REJECTED_NOT_INSTALLED")
        val launched = try {
            backend.openAppDetailsSettings(pkg)
        } catch (_: Exception) {
            false
        }
        return out(
            if (launched) "PENDING_USER_CONFIRM"
            else "REJECTED_PERFORM_FAILED")
    }

    /**
     * screen_app_open_settings. Own package direct, others need a
     * human arm (device-global UI). DONE means the settings page was
     * opened, nothing more.
     */
    fun executeOpenSettings(
        pkg: String,
        measuredForeground: String?,
        humanArmed: Boolean,
        ownPackage: String,
        backend: AppSettingsBackend,
    ): AppActionOutcome {
        val semantics = "app_details_settings_page_opened"
        fun out(outcome: String) = AppActionOutcome(outcome, pkg, semantics)
        if (!AppManageGate.validPackage(pkg)) {
            return out("REJECTED_BAD_ACTION")
        }
        if (pkg != ownPackage &&
            !deviceGlobalAllowed(measuredForeground, ownPackage, humanArmed)
        ) {
            return out("REJECTED_CONFIRMATION_REQUIRED")
        }
        if (!backend.isInstalled(pkg)) return out("REJECTED_NOT_INSTALLED")
        val launched = try {
            backend.openAppDetailsSettings(pkg)
        } catch (_: Exception) {
            false
        }
        return out(if (launched) "DONE" else "REJECTED_PERFORM_FAILED")
    }
}
