package wherevercode.agent.core.hand

/** HandRuntime: lifecycle state. Owner muse3. User stop persisted by caller. */
object HandRuntime {
    @Volatile var running: Boolean = false
    @Volatile var userStopped: Boolean = false
}
