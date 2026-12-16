package wherevercode.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class P3ShellTest {
    @Test
    fun sandboxEnvPinsWritableDirsAndShellPath() {
        val state = File("/data/app/files/hand-host")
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
}
