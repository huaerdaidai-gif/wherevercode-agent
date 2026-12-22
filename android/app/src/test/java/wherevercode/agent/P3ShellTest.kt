package wherevercode.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class P3ShellTest {
    @Test
    fun sandboxEnvPinsWritableDirsAndShellPath() {
        // Real temp dir: port persist failure now throws (round3 B),
        // so a fake unwritable path can no longer build an env.
        val state = java.nio.file.Files
            .createTempDirectory("p3shell-env").toFile()
        val env = P3Shell.sandboxEnv(state, mapOf("PATH" to "/custom"))
        assertEquals(state.absolutePath, env["HOME"])
        assertTrue(env.getValue("TMPDIR").startsWith(state.absolutePath))
        assertTrue(env.getValue("XDG_CONFIG_HOME").startsWith(state.absolutePath))
        assertEquals("/system/bin/sh", env["SHELL"])
        val parts = env.getValue("PATH").split(":")
        assertTrue(parts[0].endsWith("p3/bin"))
        assertTrue("/system/bin" in parts)
        assertTrue("/custom" in parts)
    }

    @Test
    fun doctorCommandRunsLiveScriptViaSh() {
        val state = File("/data/app/files/hand-host")
        assertEquals("sh \"/data/app/files/hand-host/p3/bin/doctor\"",
            P3Shell.effectiveCommand(state, "doctor"))
        assertEquals("pwd", P3Shell.effectiveCommand(state, "pwd"))
    }

    @Test
    fun deliveryGuardBlocksDismissedDialog() {
        assertTrue(P3Shell.shouldDeliver(false, false, true))
        assertFalse(P3Shell.shouldDeliver(false, false, false))
        assertFalse(P3Shell.shouldDeliver(true, false, true))
        assertFalse(P3Shell.shouldDeliver(false, true, true))
    }

    @Test
    fun runExecutesRealShellAndDoctorSeesLiveState() {
        val sh = File("/bin/sh")
        if (!sh.canExecute()) return // device CI has /system/bin/sh
        val state = java.nio.file.Files.createTempDirectory("p3shell").toFile()
        try {
            val r = P3Shell.run(state, "echo shell-ok", sh.absolutePath)
            assertEquals(0, r.exitCode)
            assertTrue(r.output.contains("shell-ok"))
            // Doctor script must reflect state changed after it was written.
            val bin = File(state, "p3/bin").apply { mkdirs() }
            File(bin, "doctor").writeText(
                AppDoctor.doctorScript(state.parent, state.absolutePath))
            File(state, "p3-status.json").writeText("{\"state\":\"first\"}")
            val first = P3Shell.run(state, "doctor", sh.absolutePath)
            assertTrue(first.output.contains("first"))
            File(state, "p3-status.json").writeText("{\"state\":\"second\"}")
            val second = P3Shell.run(state, "doctor", sh.absolutePath)
            assertTrue(second.output.contains("second"))
            assertFalse(second.output.contains("first"))
        } finally {
            state.deleteRecursively()
        }
    }

    @Test fun terminalLifecycleConcurrency() {
        var p = P3Shell.Phase.OPEN
        p = P3Shell.nextPhase(p, "run"); assertEquals(P3Shell.Phase.RUNNING, p)
        // close during run: no delivery after
        p = P3Shell.nextPhase(p, "close"); assertFalse(P3Shell.canDeliver(p))
        p = P3Shell.nextPhase(p, "done"); assertEquals(P3Shell.Phase.CLOSED, p)
        p = P3Shell.nextPhase(p, "reopen"); assertTrue(P3Shell.canDeliver(p))
        p = P3Shell.nextPhase(p, "destroy"); assertFalse(P3Shell.canDeliver(p))
        assertEquals(P3Shell.Phase.DESTROYED, P3Shell.nextPhase(p, "reopen"))
        // repeated open/run/done cycles
        repeat(5) { var q = P3Shell.Phase.OPEN
            q = P3Shell.nextPhase(q, "run"); q = P3Shell.nextPhase(q, "done")
            assertEquals(P3Shell.Phase.OPEN, q) }
    }

    @Test fun busyMessageExplicitWhenRunning() {
        assertTrue(P3Shell.busyMessage(P3Shell.Phase.OPEN) == null)
        assertTrue(P3Shell.busyMessage(P3Shell.Phase.RUNNING)!!
            .contains("未执行"))
        assertTrue(P3Shell.busyMessage(P3Shell.Phase.CLOSED)!!
            .contains("未执行"))
    }

    @Test
    fun runCapsOutputLogsDiagAndTimeoutKillsTree() {
        val sh = File("/bin/sh")
        if (!sh.canExecute()) return
        val state = java.nio.file.Files.createTempDirectory("p3shell2").toFile()
        try {
            val capped = P3Shell.run(
                state,
                "i=0; while [ \$i -lt 200 ]; do echo 0123456789; " +
                    "i=\$((i+1)); done",
                sh.absolutePath, maxOutputChars = 100)
            assertEquals(0, capped.exitCode)
            assertTrue(capped.droppedChars > 0)
            assertTrue(capped.output.contains("output truncated"))
            assertTrue(capped.output.contains("[exit=0]"))
            val diag = File(state, "p3/diag.log").readText()
            assertTrue(diag.contains("event=shell_start"))
            assertTrue(diag.contains("event=shell_exit"))
            assertTrue(diag.contains("app_pid_before="))
            // Sandbox env port: allocated, never container 49374.
            val env = P3Shell.sandboxEnv(state)
            val port = env.getValue("P3_OPENCODE_PORT").toInt()
            assertTrue(port != 49374)
            assertTrue(port in 49375..49474)
            // Timeout kills background grandchild too.
            val pidFile = File(state, "child.pid")
            val timed = P3Shell.run(
                state, "sleep 30 & echo \$! > ${pidFile.absolutePath}; wait",
                sh.absolutePath, timeoutSeconds = 1)
            assertTrue(timed.timedOut)
            assertTrue(timed.output.contains("killed tree"))
            val childPid = pidFile.readText().trim().toLong()
            var childGone = false
            repeat(40) {
                val stat = File("/proc/$childPid/stat")
                if (!stat.exists() ||
                    stat.readText().substringAfterLast(')')
                        .trim().startsWith("Z")) {
                    childGone = true
                    return@repeat
                }
                Thread.sleep(100)
            }
            assertTrue(childGone)
            assertTrue(File(state, "p3/diag.log").readText()
                .contains("event=shell_timeout"))
        } finally {
            state.deleteRecursively()
        }
    }


    @Test
    fun singleLineHugeOutputCappedAndProxyConfigFileReachable() {
        val sh = File("/bin/sh")
        if (!sh.canExecute()) return
        val state = java.nio.file.Files
            .createTempDirectory("p3shell4").toFile()
        try {
            val capped = P3Shell.run(
                state, "printf '%200000s' '' | tr ' ' x",
                sh.absolutePath, maxOutputChars = 1000)
            assertEquals(0, capped.exitCode)
            assertTrue(capped.droppedChars > 0)
            assertTrue(capped.output.length < 1400)
            assertTrue(capped.output.contains("output truncated"))
            // Proxy probe switch via state config file (Shell-reachable:
            // HOME is the state dir), no env injection.
            val cfg = File(state, "p3/proxy-probe.json")
            cfg.parentFile.mkdirs()
            cfg.writeText(
                "{\"enabled\":true," +
                    "\"proxy_url\":\"http://127.0.0.1:18080\"}")
            val env = P3Shell.sandboxEnv(state)
            assertEquals("http://127.0.0.1:18080", env["HTTPS_PROXY"])
            assertEquals("127.0.0.1,localhost", env["NO_PROXY"])
        } finally {
            state.deleteRecursively()
        }
    }

    @Test
    fun concurrentRunRefusedExplicitlyNotSilently() {
        val sh = File("/bin/sh")
        if (!sh.canExecute()) return
        val state = java.nio.file.Files.createTempDirectory("p3shell3").toFile()
        try {
            val worker = Thread {
                P3Shell.run(state, "sleep 3", sh.absolutePath)
            }.apply { isDaemon = true; start() }
            Thread.sleep(500)
            val second = P3Shell.run(state, "echo nope", sh.absolutePath)
            assertTrue(second.busy)
            assertTrue(second.output.contains("未执行"))
            worker.join(10_000)
            val third = P3Shell.run(state, "echo after", sh.absolutePath)
            assertEquals(0, third.exitCode)
            assertTrue(third.output.contains("after"))
        } finally {
            state.deleteRecursively()
        }
    }

    @Test
    fun portAllocFailureThrowsInsteadOfPortlessEnv() {
        val state = java.nio.file.Files
            .createTempDirectory("p3shell-portfail").toFile()
        try {
            // Port file path is a directory: persist rename+copy
            // fail, sandboxEnv must throw, never return port-less.
            val portAsDir = File(state, "p3/opencode-port.json")
            portAsDir.mkdirs()
            File(portAsDir, "keep").writeText("x")
            try {
                P3Shell.sandboxEnv(state)
                error("expected port allocation failure")
            } catch (e: wherevercode.agent.core.hand.P3Native.P3Error) {
                assertTrue(e.message!!.contains("persist"))
            }
            assertTrue(File(state, "p3/diag.log").readText()
                .contains("event=port_alloc_failed"))
        } finally {
            state.deleteRecursively()
        }
    }
}
