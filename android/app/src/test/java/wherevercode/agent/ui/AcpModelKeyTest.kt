package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** 通用模型切换返修：合法设备复合 ID 归一、其他命名空间隔离、空清单。 */
@RunWith(RobolectricTestRunner::class)
class AcpModelKeyTest {

    @Test
    fun legitDeviceCompositeSharesAcrossDevices() {
        val a = ChatViewModel.acpModelKey("deviceA:opencode", "deviceA", "opencode")
        val b = ChatViewModel.acpModelKey("deviceB:opencode", "deviceB", "opencode")
        assertEquals("opencode", a)
        assertEquals(a, b)
    }

    @Test
    fun otherNamespaceColonIdIsNotNormalized() {
        // vendorA 不是该记录的 deviceId：不得与纯 codex 碰撞共享。
        val vendor = ChatViewModel.acpModelKey("vendorA:codex", "deviceA", "codex")
        assertEquals("vendorA:codex", vendor)
        assertNotEquals("codex", vendor)
        // 无 deviceId 上下文时带冒号 ID 一律原样。
        assertEquals("vendorA:codex", ChatViewModel.acpModelKey("vendorA:codex"))
    }

    @Test
    fun pureIdUnchangedAndAdapterMismatchKept() {
        assertEquals("opencode", ChatViewModel.acpModelKey("opencode", "deviceA", "opencode"))
        assertEquals(
            "deviceA:other",
            ChatViewModel.acpModelKey("deviceA:other", "deviceA", "opencode"),
        )
        assertEquals(
            "deviceA:a:b",
            ChatViewModel.acpModelKey("deviceA:a:b", "deviceA", "a:b"),
        )
    }

    @Test
    fun missingAdapterIdIsNotNormalized() {
        // adapterId 缺失（null/空/空白）时身份不完整：保留原始
        // 复合 ID，不得归一成纯 codex 与纯 ID 选择状态碰撞。
        for (adapter in listOf<String?>(null, "", "   ")) {
            val key = ChatViewModel.acpModelKey("deviceA:codex", "deviceA", adapter)
            assertEquals("deviceA:codex", key)
            assertNotEquals("codex", key)
        }
    }

    @Test
    fun currentOnlyChoiceHasEmptySelectableList() {
        // current-only：只有当前模型、无可选清单时选择器不展示
        // （MainActivity 以 models.isEmpty() 隐藏芯片）。
        val vm = ChatViewModel()
        vm.noteAcpModels("opencode", emptyList(), "only-current")
        val choice = vm.acpModelChoice(
            wherevercode.agent.core.agent.AgentRecord(
                agentId = "opencode",
                displayName = "OpenCode",
                kind = wherevercode.agent.core.agent.AgentKind.DEVICE,
                access = wherevercode.agent.core.agent.AgentAccess.CLI,
                brainKind = wherevercode.agent.brain.BrainKind.AGENT_RUNTIME,
                adapterId = "opencode",
            ),
        )
        assertTrue(choice.models.isEmpty())
        assertEquals("only-current", choice.currentModel)
    }
}
