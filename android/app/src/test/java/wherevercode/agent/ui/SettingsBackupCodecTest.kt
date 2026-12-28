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
    @Test fun `control chars roundtrip`() {
        val v = "a\tb\rc\u0001d\\e\"f\ng"
        val json = SettingsBackupCodec.export(mapOf("project_context_rules" to v))
        assertEquals(v, SettingsBackupCodec.parse(json)!!["project_context_rules"])
    }
    @Test fun `illegal json rejected`() {
        assertNull(SettingsBackupCodec.parse("not json"))
        assertNull(SettingsBackupCodec.parse("{\"project_context_rules\":\"x\"} trailing"))
        assertNull(SettingsBackupCodec.parse("{\"project_context_rules\":\"x\",}"))
        assertNull(SettingsBackupCodec.parse("{}"))
        assertNull(SettingsBackupCodec.parse("{\"project_context_rules\":123}"))
        assertNull(SettingsBackupCodec.parse("{\"project_context_rules\":null}"))
    }
    @Test fun `unknown key rejected like ios`() {
        assertNull(SettingsBackupCodec.parse("{\"autonomy_full\":\"true\"}"))
        assertNull(SettingsBackupCodec.parse("{\"long_term_memory\":\"x\"}"))
        assertNull(SettingsBackupCodec.parse("{\"project_context_rules\":\"x\",\"unknown\":\"y\"}"))
    }
    @Test fun `hand auto sync bool accepted`() {
        assertEquals("true", SettingsBackupCodec.parse("{\"hand_auto_sync\":true}")!!["hand_auto_sync"])
    }
    @Test fun `strict json syntax`() {
        assertNull(SettingsBackupCodec.parse("{'project_context_rules':'x'}"))
        assertNull(SettingsBackupCodec.parse("{project_context_rules:\"x\"}"))
        assertNull(SettingsBackupCodec.parse("{\"project_context_rules\":x}"))
        for (bad in listOf("t", "f", "n", "tru", "fals", "nul", "truex", "nullx"))
            assertNull(SettingsBackupCodec.parse("{\"project_context_rules\":" + bad + "}"))
        assertEquals("x", SettingsBackupCodec.parse("{\"project_context_rules\":\"x\"}  \n")!!["project_context_rules"])
        assertEquals("x", SettingsBackupCodec.parse("  {\"project_context_rules\":\"x\"}")!!["project_context_rules"])
    }
}
