package wherevercode.agent.core.hand

/** PairingAuth: rate limits. Owner muse2. */
object PairingAuth {
    const val MAX_FAILURES_PER_CHALLENGE = 5
    const val COOLDOWN_MS = 10 * 60 * 1000L
    const val MAX_CHALLENGES_PER_HOUR = 10
}
