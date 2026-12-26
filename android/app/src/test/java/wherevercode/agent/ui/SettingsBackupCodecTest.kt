package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// 09165bfa 设置对齐
class SettingsBackupCodecTest {
    @Test fun `export parse roundtrip whitelist only`() {
        val json = SettingsBackupCodec.export(mapOf(
            "project_context_rules" to "规则\"A\"\n第二行",
            "agent_preferences" to "简洁",
            "hand_auto_sync" to "true",
            "autonomy_full" to "true",
        ))
        val parsed = SettingsBackupCodec.parse(json)!!
        assertEquals("规则\"A\"\n第二行", parsed["project_context_rules"])
        assertEquals("简洁", parsed["agent_preferences"])
        assertEquals(null, parsed["autonomy_full"])
    }
    @Test fun `illegal json rejected`() {
        assertNull(SettingsBackupCodec.parse("not json"))
    }
}
