package wherevercode.agent.core.hand

import java.security.MessageDigest
import java.security.SecureRandom
import org.json.JSONArray
import org.json.JSONObject

/**
 * PairingAuth: pairing code, challenge rate limits and cooldown (owner muse2).
 *
 * Rules (docs/native-hand/SPEC.md, handshake & pairing):
 * - 6 digit code, 5 minute TTL, one-time use;
 * - 5 failures void the challenge;
 * - device+address cooldown 10 minutes, persisted by the caller through
 *   [PairingRateLimiter.Store] so a restart does not reset it;
 * - challenge creation is limited per owner to 10 per hour, and issuing a
 *   new challenge never resets failure counts or an active cooldown.
 *
 * Threading: [PairingRateLimiter] and [PairingChallengeManager] guard all
 * mutable state with their own monitor; every public entry point is
 * synchronized, so concurrent verify/create calls linearize.
 */
object PairingAuth {
    const val MAX_FAILURES_PER_CHALLENGE = 5
    const val COOLDOWN_MS = 10 * 60 * 1000L
    const val MAX_CHALLENGES_PER_HOUR = 10
    const val CODE_TTL_MS = 5 * 60 * 1000L
    const val CODE_DIGITS = 6

    fun generateCode(random: SecureRandom = SecureRandom()): String =
        random.nextInt(1_000_000).toString().padStart(CODE_DIGITS, '0')

    fun isWellFormed(code: String): Boolean =
        code.length == CODE_DIGITS && code.all { it.isDigit() }

    /** Constant-time comparison; length mismatch still compares equal-length pads. */
    fun codesEqual(a: String, b: String): Boolean {
        val left = a.toByteArray(Charsets.UTF_8)
        val right = b.toByteArray(Charsets.UTF_8)
        if (left.size != right.size) {
            MessageDigest.isEqual(left, left)
            return false
        }
        return MessageDigest.isEqual(left, right)
    }
}

/**
 * Persisted rate-limit state. The serialized form is opaque to callers;
 * store it somewhere that survives restart (the cooldown must be 落盘).
 */
class PairingRateLimiter(
    private val store: Store,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    interface Store {
        fun load(): String?
        fun save(value: String)
    }

    data class Decision(val allowed: Boolean, val retryAfterMs: Long, val reason: String) {
        companion object {
            val OK = Decision(true, 0L, "")
        }
    }

    // ownerId -> challenge creation timestamps (ms), pruned to the last hour.
    private val creations = mutableMapOf<String, MutableList<Long>>()
    // challengeId -> failure count.
    private val failures = mutableMapOf<String, Int>()
    // challengeIds voided by too many failures (or consumed/expired cleanup).
    private val voided = mutableSetOf<String>()
    // "deviceId|address" -> cooldown end (ms).
    private val cooldowns = mutableMapOf<String, Long>()

    init {
        restore()
    }

    /**
     * Record a challenge creation for [ownerId]. Returns a denial when the
     * owner already created [PairingAuth.MAX_CHALLENGES_PER_HOUR] challenges
     * in the trailing hour. A denial records nothing, and a successful
     * creation does not clear failures or cooldowns.
     */
    @Synchronized
    fun tryCreateChallenge(ownerId: String): Decision {
        val now = clock()
        val window = creations.getOrPut(ownerId) { mutableListOf() }
        window.removeAll { now - it >= HOUR_MS }
        if (window.size >= PairingAuth.MAX_CHALLENGES_PER_HOUR) {
            val retryAfter = HOUR_MS - (now - window.first())
            return Decision(false, retryAfter.coerceAtLeast(1L), "challenge_creation_rate_limited")
        }
        window.add(now)
        persist()
        return Decision.OK
    }

    @Synchronized
    fun cooldownDecision(deviceId: String, address: String): Decision {
        val until = cooldowns[cooldownKey(deviceId, address)] ?: return Decision.OK
        val remaining = until - clock()
        if (remaining <= 0L) {
            cooldowns.remove(cooldownKey(deviceId, address))
            persist()
            return Decision.OK
        }
        return Decision(false, remaining, "pairing_cooldown")
    }

    /**
     * Record one failed verification. The 5th failure voids the challenge
     * and starts the device+address cooldown. Returns the decision for the
     * *next* attempt: denied with reason challenge_voided / pairing_cooldown
     * once voided, otherwise allowed with the failure count in [Decision.reason]
     * left empty (callers read [failureCount]).
     */
    @Synchronized
    fun recordFailure(challengeId: String, deviceId: String, address: String): Decision {
        if (challengeId in voided) {
            return Decision(false, cooldownDecision(deviceId, address).retryAfterMs, "challenge_voided")
        }
        val count = (failures[challengeId] ?: 0) + 1
        failures[challengeId] = count
        if (count >= PairingAuth.MAX_FAILURES_PER_CHALLENGE) {
            voided.add(challengeId)
            cooldowns[cooldownKey(deviceId, address)] = clock() + PairingAuth.COOLDOWN_MS
            persist()
            return Decision(false, PairingAuth.COOLDOWN_MS, "challenge_voided")
        }
        persist()
        return Decision.OK
    }

    @Synchronized
    fun failureCount(challengeId: String): Int = failures[challengeId] ?: 0

    @Synchronized
    fun isVoided(challengeId: String): Boolean = challengeId in voided

    /** Success consumes the challenge; it never clears an active cooldown. */
    @Synchronized
    fun recordSuccess(challengeId: String) {
        failures.remove(challengeId)
        voided.add(challengeId)
        persist()
    }

    @Synchronized
    fun forgetChallenge(challengeId: String) {
        failures.remove(challengeId)
        voided.remove(challengeId)
        persist()
    }

    private fun cooldownKey(deviceId: String, address: String): String = "$deviceId|$address"

    private fun persist() {
        val root = JSONObject()
        val creationsJson = JSONObject()
        for ((owner, stamps) in creations) {
            val arr = JSONArray()
            stamps.forEach { arr.put(it) }
            creationsJson.put(owner, arr)
        }
        root.put("creations", creationsJson)
        val failuresJson = JSONObject()
        for ((id, count) in failures) failuresJson.put(id, count)
        root.put("failures", failuresJson)
        val voidedJson = JSONArray()
        voided.forEach { voidedJson.put(it) }
        root.put("voided", voidedJson)
        val cooldownsJson = JSONObject()
        for ((key, until) in cooldowns) cooldownsJson.put(key, until)
        root.put("cooldowns", cooldownsJson)
        store.save(root.toString())
    }

    private fun restore() {
        val raw = try {
            store.load()
        } catch (_: Exception) {
            null
        } ?: return
        try {
            val root = JSONObject(raw)
            val now = clock()
            root.optJSONObject("creations")?.let { obj ->
                for (owner in obj.keys()) {
                    val arr = obj.optJSONArray(owner) ?: continue
                    val stamps = mutableListOf<Long>()
                    for (i in 0 until arr.length()) {
                        val ts = arr.optLong(i, 0L)
                        if (ts > 0L && now - ts < HOUR_MS) stamps.add(ts)
                    }
                    if (stamps.isNotEmpty()) creations[owner] = stamps
                }
            }
            root.optJSONObject("failures")?.let { obj ->
                for (id in obj.keys()) failures[id] = obj.optInt(id, 0)
            }
            root.optJSONArray("voided")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i)?.takeIf { it.isNotEmpty() }?.let { voided.add(it) }
            }
            root.optJSONObject("cooldowns")?.let { obj ->
                for (key in obj.keys()) {
                    val until = obj.optLong(key, 0L)
                    if (until > now) cooldowns[key] = until
                }
            }
        } catch (_: Exception) {
            // Corrupt persisted state must not silently grant a fresh quota
            // forever, but it also must not crash pairing; start empty and
            // let the next persist overwrite the corrupt record.
            creations.clear()
            failures.clear()
            voided.clear()
            cooldowns.clear()
        }
    }

    private companion object {
        const val HOUR_MS = 60 * 60 * 1000L
    }
}

/** One issued pairing challenge. The code itself is never persisted by this class. */
data class PairingChallenge(
    val id: String,
    val code: String,
    val ownerId: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
)

sealed class PairingIssueResult {
    data class Issued(val challenge: PairingChallenge) : PairingIssueResult()
    data class Denied(val decision: PairingRateLimiter.Decision) : PairingIssueResult()
}

sealed class PairingVerifyResult {
    object Approved : PairingVerifyResult()
    data class Rejected(val reason: String, val retryAfterMs: Long = 0L) : PairingVerifyResult()
}

/**
 * Issues and verifies one-time pairing codes on top of [PairingRateLimiter].
 * Only the live challenge per owner is kept in memory; a new issue replaces
 * the previous code (old code stops working) without resetting any limit.
 */
class PairingChallengeManager(
    private val limiter: PairingRateLimiter,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    private val live = mutableMapOf<String, PairingChallenge>()

    @Synchronized
    fun issue(ownerId: String): PairingIssueResult {
        val decision = limiter.tryCreateChallenge(ownerId)
        if (!decision.allowed) return PairingIssueResult.Denied(decision)
        val now = clock()
        val challenge = PairingChallenge(
            id = "pair-" + java.util.UUID.randomUUID().toString(),
            code = PairingAuth.generateCode(random),
            ownerId = ownerId,
            createdAtMs = now,
            expiresAtMs = now + PairingAuth.CODE_TTL_MS,
        )
        live[ownerId]?.let { limiter.forgetChallenge(it.id) }
        live[ownerId] = challenge
        return PairingIssueResult.Issued(challenge)
    }

    @Synchronized
    fun verify(ownerId: String, code: String, deviceId: String, address: String): PairingVerifyResult {
        val cooldown = limiter.cooldownDecision(deviceId, address)
        if (!cooldown.allowed) {
            return PairingVerifyResult.Rejected(cooldown.reason, cooldown.retryAfterMs)
        }
        val challenge = live[ownerId]
            ?: return PairingVerifyResult.Rejected("no_active_challenge")
        if (limiter.isVoided(challenge.id)) {
            live.remove(ownerId)
            return PairingVerifyResult.Rejected("challenge_voided")
        }
        if (clock() > challenge.expiresAtMs) {
            live.remove(ownerId)
            limiter.forgetChallenge(challenge.id)
            return PairingVerifyResult.Rejected("challenge_expired")
        }
        if (!PairingAuth.isWellFormed(code) || !PairingAuth.codesEqual(code, challenge.code)) {
            val decision = limiter.recordFailure(challenge.id, deviceId, address)
            if (!decision.allowed) {
                live.remove(ownerId)
                return PairingVerifyResult.Rejected(decision.reason, decision.retryAfterMs)
            }
            return PairingVerifyResult.Rejected("code_wrong")
        }
        live.remove(ownerId)
        limiter.recordSuccess(challenge.id)
        return PairingVerifyResult.Approved
    }

    @Synchronized
    fun revoke(ownerId: String) {
        live.remove(ownerId)?.let { limiter.forgetChallenge(it.id) }
    }
}
