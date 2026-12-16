package wherevercode.agent.core.hand

/** HandDiagnostics: status line + full error. Owner muse3. */
object HandDiagnostics {
    @Volatile var lastError: String = ""
    @Volatile var state: String = "stopped"
    fun statusLine(): String = "state=$state error=$lastError"
    fun recordError(e: Throwable) { lastError = e.toString() }
}
