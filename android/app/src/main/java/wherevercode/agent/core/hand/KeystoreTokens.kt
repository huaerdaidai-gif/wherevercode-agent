package wherevercode.agent.core.hand

/** KeystoreTokens: migration state machine stages. Owner muse2. */
object KeystoreTokens {
    enum class Stage { PENDING, KEYSTORE_WRITTEN, CONFIRMED, OLD_DELETED }
    @Volatile var stage: Stage = Stage.PENDING
}
