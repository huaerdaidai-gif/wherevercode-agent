package wherevercode.agent

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * P3 sandbox shell: run /system/bin/sh commands as the App UID (no root)
 * with the same pinned writable env opencode ACP gets, so what the user
 * sees in the terminal is exactly the environment the Agent runs in.
 */
object P3Shell {
    const val SHELL_PATH = "/system/bin/sh"
    const val TIMEOUT_SECONDS = 60L

    /** Env pinned under <state>/p3, mirroring p3_opencode.ensure_sandbox_env. */
    fun sandboxEnv(stateDir: File, base: Map<String, String> = emptyMap()): Map<String, String> {
        val p3 = File(stateDir, "p3")
        val bin = File(p3, "bin").absolutePath
        val pathParts = (listOf(bin, "/system/bin", "/system/xbin") +
            (base["PATH"]?.split(":") ?: emptyList()))
            .filter { it.isNotBlank() }.distinct()
        return base + mapOf(
            "HOME" to stateDir.absolutePath,
            "TMPDIR" to File(p3, "tmp").absolutePath,
            "XDG_CONFIG_HOME" to File(p3, "xdg/config").absolutePath,
            "XDG_DATA_HOME" to File(p3, "xdg/data").absolutePath,
            "XDG_CACHE_HOME" to File(p3, "xdg/cache").absolutePath,
            "XDG_STATE_HOME" to File(p3, "xdg/state").absolutePath,
            "PATH" to pathParts.joinToString(":"),
            "SHELL" to SHELL_PATH,
            "LANG" to (base["LANG"] ?: "C.UTF-8"),
        )
    }

    data class Result(val exitCode: Int, val output: String)

    /** `doctor` runs the live script via sh (W^X: no exec from data dir). */
    fun effectiveCommand(stateDir: File, command: String): String =
        if (command.trim() == "doctor")
            "sh \"${stateDir.absolutePath}/p3/bin/doctor\"" else command

    /** Lifecycle state machine for terminal dialog (flash regression). */
    enum class Phase { OPEN, RUNNING, CLOSED, DESTROYED }
    fun nextPhase(p: Phase, event: String): Phase = when (event) {
        "run" -> if (p == Phase.OPEN) Phase.RUNNING else p
        "done" -> if (p == Phase.RUNNING) Phase.OPEN else p
        "close" -> if (p == Phase.DESTROYED) p else Phase.CLOSED
        "destroy" -> Phase.DESTROYED
        "reopen" -> if (p == Phase.CLOSED) Phase.OPEN else p
        else -> p }
    fun canDeliver(p: Phase): Boolean = p == Phase.OPEN || p == Phase.RUNNING

    /** Dialog result delivery guard (terminal flash regression). */
    fun shouldDeliver(finishing: Boolean, destroyed: Boolean,
                      dialogShowing: Boolean): Boolean =
        !finishing && !destroyed && dialogShowing

    /** Run one command line; full stdout+stderr, never truncated. */
    fun run(stateDir: File, command: String,
            shellPath: String = SHELL_PATH): Result {
        val env = sandboxEnv(stateDir, System.getenv())
        env.values.forEach { /* dirs created below for writable ones */ }
        listOf("TMPDIR", "XDG_CONFIG_HOME", "XDG_DATA_HOME",
            "XDG_CACHE_HOME", "XDG_STATE_HOME")
            .forEach { File(env.getValue(it)).mkdirs() }
        stateDir.mkdirs()
        val effective = effectiveCommand(stateDir, command)
        val proc = ProcessBuilder(shellPath, "-c", effective)
            .directory(stateDir)
            .redirectErrorStream(true)
            .apply { environment().clear(); environment().putAll(env) }
            .start()
        val out = StringBuilder()
        val reader = Thread {
            proc.inputStream.bufferedReader().forEachLine { out.append(it).append('\n') }
        }.apply { isDaemon = true; start() }
        val finished = proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        reader.join(2000)
        val code = if (finished) proc.exitValue() else -1
        val suffix = if (finished) "[exit $code]" else "[timeout ${TIMEOUT_SECONDS}s, killed]"
        return Result(code, out.toString() + suffix + "\n")
    }
}
