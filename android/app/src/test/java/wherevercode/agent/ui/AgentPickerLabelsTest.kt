package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import wherevercode.agent.brain.BrainKind
import wherevercode.agent.core.agent.AgentAccess
import wherevercode.agent.core.agent.AgentKind
import wherevercode.agent.core.agent.AgentRecord

/** A09：选择对话方行文案——本地/云端/远程设备分清，设为默认独立。 */
class AgentPickerLabelsTest {

    private fun agent(
        kind: AgentKind,
        brainKind: BrainKind,
        deviceId: String? = null,
        platformAgentId: String? = null,
        platformHost: String? = null,
        dispatchable: Boolean = true,
    ) = AgentRecord(
        agentId = "a1",
        displayName = "Agent One",
        kind = kind,
        access = AgentAccess.CLI,
        brainKind = brainKind,
        adapterId = "cli",
        dispatchable = dispatchable,
        deviceId = deviceId,
        platformAgentId = platformAgentId,
        platformHost = platformHost,
    )

    @Test
    fun `local cli and local model are labelled local not local-slash-cloud`() {
        val cli = agent(AgentKind.DEVICE, BrainKind.AGENT_RUNTIME)
        val model = agent(AgentKind.LOCAL_MODEL, BrainKind.MODEL_API)
        assertEquals("本地", AgentPickerLabels.placeLabel(cli))
        assertEquals("本地", AgentPickerLabels.placeLabel(model))
        assertFalse(AgentPickerLabels.subtitle(cli, isDefault = false).contains("本地/云端"))
    }

    @Test
    fun `cloud and platform agents are labelled cloud`() {
        val cloud = agent(AgentKind.CLOUD, BrainKind.CLOUD_AGENT)
        val platform = agent(
            AgentKind.CLOUD, BrainKind.PLATFORM_AGENT,
            platformAgentId = "example-agent", platformHost = "example.invalid",
        )
        assertEquals("云端", AgentPickerLabels.placeLabel(cloud))
        assertEquals("云端 · example.invalid", AgentPickerLabels.placeLabel(platform))
        assertEquals("平台 Agent", AgentPickerLabels.kindLabel(platform))
    }

    @Test
    fun `remote device agent is labelled remote with device id`() {
        val remote = agent(AgentKind.DEVICE, BrainKind.AGENT_RUNTIME, deviceId = "mac-1")
        assertEquals("远程设备 · mac-1", AgentPickerLabels.placeLabel(remote))
        assertEquals("设备 Agent · 远程设备 · mac-1", AgentPickerLabels.subtitle(remote, false))
    }

    @Test
    fun `default marker and set-default label are explicit`() {
        val cloud = agent(AgentKind.CLOUD, BrainKind.CLOUD_AGENT, dispatchable = false)
        assertEquals("云端 Agent · 云端 · 默认 Agent", AgentPickerLabels.subtitle(cloud, true))
        assertEquals("Agent One（仅对话）", AgentPickerLabels.title(cloud))
        assertEquals("设为默认", AgentPickerLabels.setDefaultLabel(isDefault = false))
        assertEquals("已设为默认", AgentPickerLabels.setDefaultLabel(isDefault = true))
    }
}
