package wherevercode.agent.ui.flagship

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 双端 71 屏路由注册表对齐测试（对应 iOS FlagshipRoutesParityTests 与 contracts/routes_wiring.json）。
 */
class FlagshipRoutesParityTest {

    @Test
    fun `flagship routes has exactly 71 unique routes including supervision`() {
        val all = FlagshipRoutes.all
        assertEquals("功能路由不得删减，必须严格为 71 个", 71, all.size)
        assertEquals("所有 route_id 必须全局唯一", 71, all.map { it.id }.toSet().size)

        val supervision = FlagshipRoutes.find("supervision")
        assertEquals("supervision", supervision.id)
        assertEquals("监督", supervision.title)
        assertEquals("系统", supervision.group)
        assertEquals(false, supervision.p0)

        val ids = all.map { it.id }
        val dashboardIndex = ids.indexOf("dashboard")
        val supervisionIndex = ids.indexOf("supervision")
        val activityIndex = ids.indexOf("activity")
        assertEquals(dashboardIndex + 1, supervisionIndex)
        assertEquals(supervisionIndex + 1, activityIndex)
    }

    @Test
    fun `flagship route order matches 71-route cross-platform contract`() {
        val expectedIds = listOf(
            "chat", "conversation", "history", "search",
            "compose", "tasks", "taskdetail", "plan", "queue", "approvals", "review", "artifacts",
            "projects", "projectdetail", "files", "editor", "diff", "terminal", "git", "preview",
            "team", "channels", "channel", "agents", "agentdetail", "delegate",
            "devices", "devicedetail", "models", "mcp", "skills", "connections",
            "dashboard", "supervision", "activity", "settings", "onboarding",
            "connectmodel", "modelroute", "agentimport", "agentresume",
            "autoloop", "loopguard",
            "memory", "skillsmarket", "skillbuilder", "context", "research",
            "browser", "testmatrix", "agentcompare", "orchestrator", "handoff",
            "audit", "notifications", "voice", "personas", "usage", "templates",
            "sync", "recovery", "automation", "automaker", "triggers", "wakepolicy",
            "network", "routes", "extensions", "extensiondetail", "harness", "baseline",
        )
        assertEquals(expectedIds, FlagshipRoutes.all.map { it.id })
    }
}
