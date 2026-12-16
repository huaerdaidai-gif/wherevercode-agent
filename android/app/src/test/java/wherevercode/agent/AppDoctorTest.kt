package wherevercode.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDoctorTest {
    private fun inputs(ok: Boolean) = AppDoctor.Inputs(
        notificationsGranted = ok, cameraGranted = ok, installGranted = ok,
        batteryIgnored = ok, hostEnabled = ok,
        relayAddr = if (ok) "192.168.1.5:18744" else "",
        hostError = "", p3State = if (ok) "ready" else "absent",
        p3Available = ok, p3Error = if (ok) "" else "rc=1",
        updateSource = "GitHub Releases（公开）",
        freeBytes = if (ok) 2L shl 30 else 100L * 1024 * 1024,
        versionName = "0.5.8",
    )

    @Test
    fun allOkHasOnlyUpdateFix() {
        val checks = AppDoctor.checks(inputs(true))
        assertTrue(checks.all { it.ok })
        assertEquals(listOf("update"), checks.mapNotNull { it.fix })
    }

    @Test
    fun renderTextForShellDoctorCommand() {
        val text = AppDoctor.renderText(AppDoctor.checks(inputs(false)))
        assertTrue(text.contains("[FAIL] opencode / ACP"))
        assertTrue(text.contains("修复:"))
        assertTrue(text.contains("[OK] 版本"))
    }

    @Test
    fun brokenHasFixForEachSubsystem() {
        val fixes = AppDoctor.checks(inputs(false)).mapNotNull { it.fix }.toSet()
        assertTrue(fixes.containsAll(
            setOf("permissions", "install", "battery", "host",
                "opencode", "update", "storage")))
    }

    @Test
    fun everyFailureHasKnownFixEntry() {
        val checks = AppDoctor.checks(inputs(false))
        checks.filter { !it.ok }.forEach { c ->
            assertTrue(c.name + " missing fix", c.fix != null)
            assertTrue(c.name + " unknown fix " + c.fix,
                c.fix in AppDoctor.FIX_KEYS)
            assertTrue(c.name + " missing fix label", c.fixLabel != null)
        }
    }

    @Test
    fun doctorScriptIsLiveNotSnapshot() {
        val script = AppDoctor.doctorScript("/data/files", "/data/files/hand-host")
        // Reads current state at run time...
        assertTrue(script.contains("p3-status.json"))
        assertTrue(script.contains("acp-probe.log"))
        assertTrue(script.contains("hand-host-error.txt"))
        assertTrue(script.contains("date"))
        assertTrue(script.contains("--version"))
        // ...and embeds no check results from write time. Live conditional
        // echoes (e.g. "[FAIL] opencode wrapper absent") are fine; the
        // snapshot renderText form "[FAIL] opencode / ACP: ..." is not.
        assertFalse(script.contains("[FAIL] opencode / ACP"))
        assertFalse(script.contains("0.5.8"))
        assertFalse(script.contains("cat <<"))
    }

    @Test fun mcpProbeStrictValidation() {
        val good = """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2024-11-05","capabilities":{},"serverInfo":{"name":"WhereverCode","version":"1"}}}"""
        assertTrue(AppDoctor.validateMcpInitialize(good, 1).first)
        // substring "result" alone must fail
        assertFalse(AppDoctor.validateMcpInitialize("""{"result":{}}""", 1).first)
        assertFalse(AppDoctor.validateMcpInitialize(good, 2).first)
        assertFalse(AppDoctor.validateMcpInitialize(
            """{"jsonrpc":"2.0","id":1,"error":{"message":"no"}}""", 1).first)
        assertFalse(AppDoctor.validateMcpInitialize("not json", 1).first)
        val tools = """{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"agent_channel_messages"},{"name":"agent_channel_post"},{"name":"start_task"}]}}"""
        assertTrue(AppDoctor.validateMcpTools(tools, 2,
            listOf("agent_channel_messages", "start_task")).first)
        assertFalse(AppDoctor.validateMcpTools(tools, 2,
            listOf("nonexistent_tool")).first)
        assertFalse(AppDoctor.validateMcpTools(
            """{"jsonrpc":"2.0","id":2,"result":{"tools":[]}}""", 2,
            listOf("start_task")).first)
    }

    @Test fun parseHostPortForms() {
        assertEquals("example.com" to 443, AppDoctor.parseHostPort("https://example.com", 18744))
        assertEquals("example.com" to 8443, AppDoctor.parseHostPort("https://example.com:8443/x", 443))
        assertEquals("192.168.1.5" to 18744, AppDoctor.parseHostPort("192.168.1.5:18744", 443))
        assertEquals("192.168.1.5" to 18744, AppDoctor.parseHostPort("192.168.1.5", 18744))
        assertEquals("example.com" to 80, AppDoctor.parseHostPort("http://example.com", 443))
        assertEquals(null, AppDoctor.parseHostPort("", 443))
        assertTrue(AppDoctor.layered(true, true, false).contains("API鉴权失败"))
    }
}
