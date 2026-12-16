package wherevercode.agent

import org.junit.Assert.assertEquals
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
}
