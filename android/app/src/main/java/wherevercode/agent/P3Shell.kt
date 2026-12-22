package wherevercode.agent

import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import wherevercode.agent.core.hand.P3Native

/**
 * P3 sandbox shell: run /system/bin/sh commands as the App UID (no root)
 * with the same pinned writable env opencode ACP gets, so what the user
 * sees in the terminal is exactly the environment the Agent runs in.
 *
 * Diagnostics (20261223 first step): every run appends start/exit
 * evidence (App pid before/after, exit code/signal, timeout,
 * dropped output, killed descendants) to <state>/p3/diag.log via
 * [P3Native.appendDiag]. Output is capped, a timeout kills the
 * whole descendant tree, and a second concurrent run is refused
 * with an explicit busy result instead of being silently ignored.
 * The full command line is never logged (it may carry secrets);
 * only its first token and length are recorded.
 */
object P3Shell {
    const val SHELL_PATH = "/system/bin/sh"
    const val TIMEOUT_SECONDS = 60L
    const val MAX_OUTPUT_CHARS = P3Native.PROC_OUTPUT_MAX_CHARS

    private val running = AtomicBoolean(false)

    /**
     * Env pinned under <state>/p3, mirroring P3Native.sandboxEnv:
     * writable dirs, App-allocated sandbox port (never the container
     * port 49374) and the default-off B-route proxy probe.
     */
    fun sandboxEnv(stateDir: File, base: Map<String, String> = emptyMap()): Map<String, String> {
        val p3 = File(stateDir, "p3")
        val bin = File(p3, "bin").absolutePath
        val pathParts = (listOf(bin, "/system/bin", "/system/xbin") +
            (base["PATH"]?.split(":") ?: emptyList()))
            .filter { it.isNotBlank() }.distinct()
        val env = (base + mapOf(
            "HOME" to stateDir.absolutePath,
            "TMPDIR" to File(p3, "tmp").absolutePath,
            "XDG_CONFIG_HOME" to File(p3, "xdg/config").absolutePath,
            "XDG_DATA_HOME" to File(p3, "xdg/data").absolutePath,
            "XDG_CACHE_HOME" to File(p3, "xdg/cache").absolutePath,
            "XDG_STATE_HOME" to File(p3, "xdg/state").absolutePath,
            "PATH" to pathParts.joinToString(":"),
            "SHELL" to SHELL_PATH,
            "LANG" to (base["LANG"] ?: "C.UTF-8"),
        )).toMutableMap()
        val proxy = P3Native.applyProxyProbe(env, stateDir)
        if (proxy.enabled || base[P3Native.PROXY_PROBE_ENV] == "1" ||
            P3Native.proxyProbeFile(stateDir).isFile) {
            P3Native.appendDiag(stateDir, "proxy_probe", mapOf(
                "enabled" to proxy.enabled, "reason" to proxy.reason,
                "source" to proxy.source,
                "proxy" to P3Native.proxyDiagValue(proxy),
                "via" to "shell"))
        }
        try {
            val alloc = P3Native.allocateOpencodePort(
                stateDir,
                identityProbe = P3Native::probeOpencodeIdentity)
            env["P3_OPENCODE_PORT"] = alloc.port.toString()
            env["P3_OPENCODE_INSTANCE_ID"] = alloc.instanceId
            env["OPENCODE_PORT"] = alloc.port.toString()
        } catch (e: Exception) {
            // Allocation failure blocks the shell loudly (P3Error,
            // surfaced by the UI catch): continuing without an
            // allocated port can collide with the container
            // instance on 49374.
            P3Native.appendDiag(stateDir, "port_alloc_failed", mapOf(
                "error" to (e.message ?: e.toString()), "via" to "shell"))
            throw if (e is P3Native.P3Error) e
            else P3Native.P3Error(
                "sandbox opencode port allocation failed: " +
                    (e.message ?: e.toString()))
        }
        return env
    }

    data class Result(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean = false,
        val droppedChars: Long = 0L,
        val killedDescendants: List<Long> = emptyList(),
        val busy: Boolean = false,
    )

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

    /**
     * Explicit message for a run request that cannot start now
     * (e.g. doctor still running), so the UI never silently
     * swallows the tap. Null when the request may start.
     */
    fun busyMessage(phase: Phase): String? = when (phase) {
        Phase.OPEN -> null
        Phase.RUNNING ->
            "[busy] 上一条命令仍在运行，本次未执行；等它结束再运行。\n"
        Phase.CLOSED, Phase.DESTROYED ->
            "[busy] 终端已关闭，本次未执行；重新打开终端再运行。\n"
    }

    fun isRunning(): Boolean = running.get()

    /**
     * Run one command line with capped stdout+stderr. A concurrent
     * second run returns an explicit busy result. On timeout the
     * descendant tree is killed, not just the sh child. A command
     * that daemonizes a service and exits normally keeps that
     * service: descendants are only killed on timeout.
     */
    fun run(stateDir: File, command: String,
            shellPath: String = SHELL_PATH,
            timeoutSeconds: Long = TIMEOUT_SECONDS,
            maxOutputChars: Int = MAX_OUTPUT_CHARS): Result {
        if (!running.compareAndSet(false, true)) {
            P3Native.appendDiag(stateDir, "shell_busy", mapOf(
                "cmd_len" to command.length))
            return Result(
                -2,
                "[busy] 上一条命令仍在运行，本次未执行：" +
                    "等它结束再运行。\n",
                busy = true)
        }
        try {
            return runInner(
                stateDir, command, shellPath,
                timeoutSeconds, maxOutputChars)
        } finally {
            running.set(false)
        }
    }

    private fun runInner(stateDir: File, command: String,
                         shellPath: String, timeoutSeconds: Long,
                         maxOutputChars: Int): Result {
        val env = sandboxEnv(stateDir, System.getenv())
        listOf("TMPDIR", "XDG_CONFIG_HOME", "XDG_DATA_HOME",
            "XDG_CACHE_HOME", "XDG_STATE_HOME")
            .forEach { File(env.getValue(it)).mkdirs() }
        stateDir.mkdirs()
        val effective = effectiveCommand(stateDir, command)
        val firstToken = command.trim().split(Regex("\\s+"))
            .firstOrNull().orEmpty()
        val pidBefore = P3Native.appPid()
        P3Native.appendDiag(stateDir, "shell_start", mapOf(
            "cmd" to firstToken, "cmd_len" to command.length,
            "app_pid_before" to pidBefore,
            "port" to (env["P3_OPENCODE_PORT"] ?: ""),
            "status" to P3Native.readStatus(stateDir)
                .optString("state", "absent")))
        val proc = ProcessBuilder(shellPath, "-c", effective)
            .directory(stateDir)
            .redirectErrorStream(true)
            .apply { environment().clear(); environment().putAll(env) }
            .start()
        val out = P3Native.CappedText(maxOutputChars)
        val reader = Thread {
            try {
                P3Native.drainCapped(proc.inputStream, out)
            } catch (_: Exception) { }
        }.apply { isDaemon = true; start() }
        val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        var killed: List<Long> = emptyList()
        if (!finished) {
            killed = P3Native.killProcessTree(proc)
            proc.waitFor(2, TimeUnit.SECONDS)
        }
        reader.join(2000)
        val code = try {
            proc.exitValue()
        } catch (_: Exception) {
            -1
        }
        val suffix = if (finished) {
            "[${P3Native.describeExit(code)}]"
        } else {
            "[timeout ${timeoutSeconds}s, killed tree: " +
                "${killed.size} descendants ${killed.joinToString(",")}; " +
                "${P3Native.describeExit(code)}]"
        }
        P3Native.appendDiag(
            stateDir,
            if (finished) "shell_exit" else "shell_timeout",
            mapOf(
                "cmd" to firstToken,
                "app_pid_before" to pidBefore,
                "app_pid_after" to P3Native.appPid(),
                "exit" to P3Native.describeExit(code),
                "killed_descendants" to killed.joinToString(","),
                "dropped_chars" to out.droppedChars,
                "status" to P3Native.readStatus(stateDir)
                    .optString("state", "absent")))
        return Result(
            code, out.text() + suffix + "\n",
            timedOut = !finished,
            droppedChars = out.droppedChars,
            killedDescendants = killed)
    }
}
