package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawerGroupCollapseTest {

    @Test
    fun `groups are collapsed by default`() {
        val state = DrawerGroupCollapse()
        assertFalse(state.isExpanded("web-seats"))
        assertEquals("", state.encode())
    }

    @Test
    fun `toggle and encode are stable and sorted`() {
        val state = DrawerGroupCollapse()
        assertTrue(state.toggle("b-group"))
        assertTrue(state.toggle("a-group"))
        assertEquals("a-group,b-group", state.encode())
        assertTrue(state.toggle("a-group"))
        assertFalse(state.isExpanded("a-group"))
        assertEquals("b-group", state.encode())
    }

    @Test
    fun `decode restores state and drops unknown groups`() {
        val known = setOf("web-seats", "tools")
        val state = DrawerGroupCollapse.decode("tools,legacy-test-group,web-seats", known)
        assertTrue(state.isExpanded("tools"))
        assertTrue(state.isExpanded("web-seats"))
        assertFalse(state.isExpanded("legacy-test-group"))
        assertEquals("tools,web-seats", state.encode())
    }

    @Test
    fun `corrupt or empty encoding decodes to all collapsed`() {
        assertEquals("", DrawerGroupCollapse.decode(null).encode())
        assertEquals("", DrawerGroupCollapse.decode("").encode())
        assertEquals("", DrawerGroupCollapse.decode(" , ,").encode())
    }

    @Test
    fun `unknown and blank group ids are rejected when known set given`() {
        val state = DrawerGroupCollapse(setOf("web-seats"))
        assertFalse(state.setExpanded("nope", true))
        assertFalse(state.toggle(""))
        assertFalse(state.setExpanded(" ", true))
        assertTrue(state.setExpanded("web-seats", true))
        assertFalse(state.setExpanded("web-seats", true))
    }

    @Test
    fun `state is keyed by group not by site`() {
        // 切换站点不重置：同一状态对象在不同站点上下文下读数一致，
        // 编解码往返后不变。
        val state = DrawerGroupCollapse.decode("web-seats")
        val restored = DrawerGroupCollapse.decode(state.encode())
        assertTrue(restored.isExpanded("web-seats"))
        assertEquals(state.expandedGroupIds(), restored.expandedGroupIds())
    }
}
