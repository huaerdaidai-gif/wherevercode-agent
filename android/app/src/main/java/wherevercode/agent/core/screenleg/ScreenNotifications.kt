package wherevercode.agent.core.screenleg

import android.app.Notification
import android.app.PendingIntent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Notification list / click / dismiss for the screen leg
 * (screen_notification_list, screen_notification_action).
 *
 * Mechanism choice, checked against the repo at baseline: there
 * was no notification-list mechanism at all -- only the shade
 * open/close global actions (GLOBAL_ACTION_NOTIFICATIONS /
 * GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE). The accessibility
 * service has no activeNotifications API; reading the shade by
 * opening it and scraping nodes gives no stable key, clearable
 * flag or post time and makes click/dismiss guesswork. The
 * platform mechanism that provides exactly key / package /
 * postTime / isClearable / contentIntent / cancel is
 * NotificationListenerService, so that is what is implemented
 * here ([ScreenNotificationListenerService] below).
 *
 * Permission honesty: a notification listener only binds after
 * the user grants notification access in system Settings
 * (ACTION_NOTIFICATION_LISTENER_SETTINGS). Until then the
 * listener instance is null and every call reports
 * REJECTED_PERMISSION_REQUIRED with the settings guidance
 * launched -- never an empty list pretending to be success.
 * Granted-but-not-bound (system has not connected the listener
 * yet) is a different outcome, REJECTED_NOT_CONNECTED.
 *
 * Privacy: title/text are truncated and redacted before they
 * leave the device (verification-code-like digit runs, e-mail
 * addresses and long token-like strings are masked). Audit
 * entries record op + package + outcome only, never content.
 *
 * Mutations follow the existing device-global tiering: a human
 * arm is required for click/dismiss/dismiss_all, and click /
 * dismiss_all additionally require confirm=true from the
 * caller. Reading the list is read-only and needs no arm (but
 * still needs the listener grant, and the accessibility
 * service for routing/audit -- see ScreenLegHost).
 *
 * iOS: NOT_IMPLEMENTED. iOS has no public API to list, click or
 * dismiss other apps' notifications, and there is no iOS
 * screen-command bridge; nothing here pretends parity. See
 * docs/screen-notifications-20261229.md.
 */
object ScreenNotifications {

    const val LIST_ACTION = "screen_notification_list"
    const val ACTION_ACTION = "screen_notification_action"
    val ACTIONS = setOf(LIST_ACTION, ACTION_ACTION)

    /** Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, mirrored. */
    const val LISTENER_SETTINGS_ACTION =
        "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"

    const val DEFAULT_LIMIT = 50
    const val MAX_LIMIT = 100
    const val MAX_TITLE_CHARS = 80
    const val MAX_TEXT_CHARS = 200
    const val MAX_KEY_CHARS = 512

    enum class Op { CLICK, DISMISS, DISMISS_ALL }

    /** Exact device-side argument keys; unknown keys fail closed. */
    fun argKeysValid(action: String, keys: Set<String>): Boolean =
        when (action) {
            LIST_ACTION -> keys.all { it == "limit" }
            ACTION_ACTION ->
                keys.all { it in setOf("op", "key", "confirm") }
            else -> false
        }

    /**
     * Device-side limit parsing: (valid, limit). Absent field
     * is (true, null) = use default; a present field must be
     * a JSON integer inside Int range -- a Long beyond
     * Int.MAX_VALUE / below Int.MIN_VALUE, a string, a
     * double, a boolean or JSON null is (false, null) and
     * must be REJECTED_BAD_ARGS, never silently defaulted.
     * The 1..MAX_LIMIT range check itself lives in
     * [executeList].
     */
    fun parseLimitArg(raw: Any?): Pair<Boolean, Int?> = when (raw) {
        null -> true to null
        is Int -> true to raw
        is Long -> if (raw in Int.MIN_VALUE.toLong()..
                Int.MAX_VALUE.toLong()) {
            true to raw.toInt()
        } else {
            false to null
        }
        else -> false to null
    }

    fun parseOp(op: String): Op? = when (op.trim().lowercase()) {
        "click" -> Op.CLICK
        "dismiss" -> Op.DISMISS
        "dismiss_all" -> Op.DISMISS_ALL
        else -> null
    }

    /** A StatusBarNotification key: opaque, but bounded and
     *  free of control characters before it reaches the system. */
    fun validKey(key: String): Boolean =
        key.isNotBlank() && key.length <= MAX_KEY_CHARS &&
            key.none { it.isISOControl() }

    private val EMAIL = Regex(
        "[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")
    // Digit codes written with separators: 1 2 3 4, 12-34-56.
    private val SPACED_DIGITS = Regex("\\d(?:[ \\-]\\d){3,}")
    // Plain digit runs of 4+: OTPs, card/phone fragments.
    private val DIGIT_RUN = Regex("\\d{4,}")
    // Long token-like strings (session ids, reset links' tails).
    private val LONG_TOKEN = Regex("[A-Za-z0-9_\\-]{24,}")

    /**
     * Collapse whitespace, mask secrets, truncate. Applied to
     * every title/text before it leaves the device; the raw
     * notification content is never returned or audited.
     */
    fun sanitize(raw: String?, maxChars: Int): String {
        if (raw.isNullOrBlank()) return ""
        var text = raw.replace(Regex("\\s+"), " ").trim()
        text = EMAIL.replace(text, "•••@•••")
        text = SPACED_DIGITS.replace(text, "••••")
        // Long token before digit runs: masking the digits
        // inside a token first would split it into two masks.
        text = LONG_TOKEN.replace(text, "•••")
        text = DIGIT_RUN.replace(text, "••••")
        if (text.length > maxChars) {
            text = text.take(maxChars - 1).trimEnd() + "…"
        }
        return text
    }

    /** Raw entry as read from the listener; content unsanitized. */
    data class RawEntry(
        val key: String,
        val packageName: String,
        val title: String?,
        val text: String?,
        val postTimeMs: Long,
        val clearable: Boolean,
        val hasContentIntent: Boolean,
    )

    /** Entry safe to return: title/text sanitized + truncated. */
    data class Entry(
        val key: String,
        val packageName: String,
        val title: String,
        val text: String,
        val postTimeMs: Long,
        val clearable: Boolean,
        val hasClickAction: Boolean,
    )

    /** Newest first, capped at [limit] (already validated). */
    fun present(raw: List<RawEntry>, limit: Int): List<Entry> =
        raw.sortedByDescending { it.postTimeMs }
            .take(limit.coerceIn(1, MAX_LIMIT))
            .map {
                Entry(
                    key = it.key,
                    packageName = it.packageName,
                    title = sanitize(it.title, MAX_TITLE_CHARS),
                    text = sanitize(it.text, MAX_TEXT_CHARS),
                    postTimeMs = it.postTimeMs,
                    clearable = it.clearable,
                    hasClickAction = it.hasContentIntent,
                )
            }

    /**
     * Is our listener in the user's granted set? Parses the
     * Settings.Secure "enabled_notification_listeners" value:
     * colon-separated flattened components, each either
     * "pkg/full.ClassName" or "pkg/.RelativeClassName".
     */
    fun accessGranted(
        enabledListeners: String?,
        packageName: String,
        className: String,
    ): Boolean {
        if (enabledListeners.isNullOrBlank()) return false
        return enabledListeners.split(':').any { component ->
            val slash = component.indexOf('/')
            if (slash <= 0) return@any false
            val pkg = component.substring(0, slash)
            var cls = component.substring(slash + 1)
            if (cls.startsWith(".")) cls = pkg + cls
            pkg == packageName && cls == className
        }
    }

    interface Backend {
        /** Active notifications, or null when the listener is
         *  not connected (no grant, or not yet bound). */
        fun entries(): List<RawEntry>?
        /** Send the notification's content intent. */
        fun click(key: String): Boolean
        /** cancelNotification(key); effect verified by caller.
         *  dismiss_all also goes through here, one clearable
         *  key at a time -- cancelAllNotifications() is never
         *  used, so non-clearable notifications are never
         *  passed to a cancel API. */
        fun dismiss(key: String): Boolean
        /** Open notification-access settings; true if launched. */
        fun launchListenerSettings(): Boolean
    }

    data class ListOutcome(
        val outcome: String,
        val entries: List<Entry> = emptyList(),
        val total: Int = 0,
        val accessGranted: Boolean = false,
        val guidanceLaunched: Boolean = false,
    )

    fun executeList(
        limit: Int?,
        accessGranted: Boolean,
        backend: Backend,
    ): ListOutcome {
        // Revoked grant refuses up front, even if a stale
        // listener instance could still answer entries().
        if (!accessGranted) {
            val launched = try { backend.launchListenerSettings() }
                catch (_: Exception) { false }
            return ListOutcome("REJECTED_PERMISSION_REQUIRED",
                accessGranted = false, guidanceLaunched = launched)
        }
        if (limit != null && limit !in 1..MAX_LIMIT) {
            return ListOutcome("REJECTED_BAD_ARGS",
                accessGranted = accessGranted)
        }
        val raw = try { backend.entries() } catch (_: Exception) { null }
            ?: return notConnected(accessGranted, backend)
                .let { (outcome, launched) ->
                    ListOutcome(outcome, accessGranted = accessGranted,
                        guidanceLaunched = launched)
                }
        val shown = present(raw, limit ?: DEFAULT_LIMIT)
        return ListOutcome("DONE", shown, raw.size, accessGranted)
    }

    data class ActionOutcome(
        val outcome: String,
        val op: Op?,
        val key: String? = null,
        val packageName: String? = null,
        val affected: Int = 0,
        val accessGranted: Boolean = false,
        val guidanceLaunched: Boolean = false,
    )

    fun executeAction(
        opRaw: String,
        keyRaw: String,
        confirm: Boolean,
        humanArmed: Boolean,
        accessGranted: Boolean,
        backend: Backend,
        verifyTimeoutMs: Long = 2_000L,
    ): ActionOutcome {
        // Revoked grant refuses up front, even if a stale
        // listener instance could still click/dismiss.
        if (!accessGranted) {
            val launched = try { backend.launchListenerSettings() }
                catch (_: Exception) { false }
            return ActionOutcome("REJECTED_PERMISSION_REQUIRED",
                parseOp(opRaw), accessGranted = false,
                guidanceLaunched = launched)
        }
        val op = parseOp(opRaw)
            ?: return ActionOutcome("REJECTED_BAD_ARGS", null,
                accessGranted = accessGranted)
        val key = keyRaw.trim()
        // dismiss_all carrying a key is a caller bug; reject
        // rather than silently ignore it (same rule as DND mode).
        if (op == Op.DISMISS_ALL && key.isNotEmpty()) {
            return ActionOutcome("REJECTED_BAD_ARGS", op,
                accessGranted = accessGranted)
        }
        if (op != Op.DISMISS_ALL && !validKey(key)) {
            return ActionOutcome("REJECTED_BAD_ARGS", op,
                accessGranted = accessGranted)
        }
        if (op != Op.DISMISS && !confirm) {
            return ActionOutcome("REJECTED_CONFIRM_REQUIRED", op,
                key.ifEmpty { null }, accessGranted = accessGranted)
        }
        if (!AppManageGate.radioAllowed(humanArmed)) {
            return ActionOutcome("REJECTED_CONFIRMATION_REQUIRED", op,
                key.ifEmpty { null }, accessGranted = accessGranted)
        }
        val raw = try { backend.entries() } catch (_: Exception) { null }
            ?: return notConnected(accessGranted, backend)
                .let { (outcome, launched) ->
                    ActionOutcome(outcome, op, key.ifEmpty { null },
                        accessGranted = accessGranted,
                        guidanceLaunched = launched)
                }
        return when (op) {
            Op.CLICK -> {
                val target = raw.firstOrNull { it.key == key }
                    ?: return ActionOutcome("REJECTED_NOT_FOUND", op, key,
                        accessGranted = accessGranted)
                if (!target.hasContentIntent) {
                    return ActionOutcome("REJECTED_NO_CLICK_ACTION", op,
                        key, target.packageName,
                        accessGranted = accessGranted)
                }
                val sent = try { backend.click(key) }
                    catch (_: Exception) { false }
                // A click may or may not dismiss the notification
                // (autoCancel is the poster's choice), so DONE
                // means the content intent was sent, nothing more.
                ActionOutcome(
                    if (sent) "DONE" else "REJECTED_PERFORM_FAILED",
                    op, key, target.packageName,
                    affected = if (sent) 1 else 0,
                    accessGranted = accessGranted)
            }
            Op.DISMISS -> {
                val target = raw.firstOrNull { it.key == key }
                    ?: return ActionOutcome("REJECTED_NOT_FOUND", op, key,
                        accessGranted = accessGranted)
                if (!target.clearable) {
                    return ActionOutcome("REJECTED_NOT_CLEARABLE", op,
                        key, target.packageName,
                        accessGranted = accessGranted)
                }
                val accepted = try { backend.dismiss(key) }
                    catch (_: Exception) { false }
                if (!accepted) {
                    return ActionOutcome("REJECTED_PERFORM_FAILED", op,
                        key, target.packageName,
                        accessGranted = accessGranted)
                }
                // cancelNotification is asynchronous: DONE only
                // once the key is actually gone from the active
                // set, otherwise say so instead of faking it.
                val verified = RadioToggleVerifier.awaitState(
                    true, timeoutMs = verifyTimeoutMs,
                    readState = {
                        try {
                            backend.entries()
                                ?.none { it.key == key }
                        } catch (_: Exception) { null }
                    })
                ActionOutcome(verified, op, key, target.packageName,
                    affected = if (verified == "DONE") 1 else 0,
                    accessGranted = accessGranted)
            }
            Op.DISMISS_ALL -> {
                // Only clearable keys are cancelled, one by one;
                // non-clearable notifications are never passed
                // to a cancel API (no cancelAllNotifications()).
                val targets = raw.filter { it.clearable }
                    .map { it.key }
                if (targets.isEmpty()) {
                    return ActionOutcome("DONE_ALREADY", op,
                        accessGranted = accessGranted)
                }
                var accepted = true
                for (targetKey in targets) {
                    val ok = try { backend.dismiss(targetKey) }
                        catch (_: Exception) { false }
                    if (!ok) accepted = false
                }
                if (!accepted) {
                    return ActionOutcome("REJECTED_PERFORM_FAILED", op,
                        accessGranted = accessGranted)
                }
                val verified = RadioToggleVerifier.awaitState(
                    true, timeoutMs = verifyTimeoutMs,
                    readState = {
                        try {
                            val remaining = backend.entries()
                                ?.map { it.key }?.toSet()
                            remaining?.none { it in targets }
                        } catch (_: Exception) { null }
                    })
                ActionOutcome(verified, op,
                    affected = if (verified == "DONE")
                        targets.size else 0,
                    accessGranted = accessGranted)
            }
        }
    }

    /** Listener not connected: no grant (launch the settings
     *  guidance) vs granted but not yet bound by the system. */
    private fun notConnected(
        accessGranted: Boolean,
        backend: Backend,
    ): Pair<String, Boolean> =
        if (accessGranted) {
            "REJECTED_NOT_CONNECTED" to false
        } else {
            val launched = try { backend.launchListenerSettings() }
                catch (_: Exception) { false }
            "REJECTED_PERMISSION_REQUIRED" to launched
        }
}

/**
 * The notification listener itself. It does nothing on its own:
 * no content is stored, forwarded or acted on when a
 * notification arrives. It only answers snapshot / click /
 * cancel requests from the screen leg while the user-granted
 * notification access stands; revoking the grant in system
 * Settings disconnects it and every call fails explicitly.
 * Declared in AndroidManifest with
 * BIND_NOTIFICATION_LISTENER_SERVICE.
 */
class ScreenNotificationListenerService :
    NotificationListenerService() {

    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun snapshot(): List<ScreenNotifications.RawEntry> =
        (activeNotifications ?: emptyArray()).map { sbn ->
            val extras = sbn.notification?.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)
                ?: extras?.getCharSequence(Notification.EXTRA_TITLE_BIG)
            val text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras?.getCharSequence(Notification.EXTRA_TEXT)
            ScreenNotifications.RawEntry(
                key = sbn.key ?: "",
                packageName = sbn.packageName ?: "",
                title = title?.toString(),
                text = text?.toString(),
                postTimeMs = sbn.postTime,
                clearable = sbn.isClearable,
                hasContentIntent =
                    sbn.notification?.contentIntent != null,
            )
        }.filter { it.key.isNotEmpty() }

    fun clickNotification(key: String): Boolean {
        val target: StatusBarNotification =
            (activeNotifications ?: emptyArray())
                .firstOrNull { it.key == key } ?: return false
        val intent = target.notification?.contentIntent ?: return false
        return try {
            intent.send()
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        }
    }

    fun dismissNotification(key: String): Boolean {
        cancelNotification(key)
        return true
    }

    companion object {
        @Volatile
        var instance: ScreenNotificationListenerService? = null
            private set
    }
}
