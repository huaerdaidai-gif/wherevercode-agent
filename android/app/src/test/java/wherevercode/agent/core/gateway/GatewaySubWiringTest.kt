// WhereverCode Agent — Android tests
//
// 网关整合接线单测：订阅导入 fetch→parse→save→refresh、
// 失败保留旧节点、展示项不含密钥、手动选择落状态、TUN
// 开关错误透传。全假数据，真机/真实订阅 NOT_RUN。

package wherevercode.agent.core.gateway

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewaySubWiringTest {

    private val line1 =
        "anytls://fake-pass-1@jp.example.com:443?sni=jp.example.com#JP%2001"
    private val line2 =
        "anytls://fake-pass-2@us.example.com:443?sni=us.example.com#US%2001"

    private class Harness(
        var fetchBody: String = "",
        var fetchError: Exception? = null,
    ) {
        var state: GatewaySubscriptionState? = null
        var refreshes = 0
        val core = GatewaySubWiringCore(
            loadState = { state },
            saveState = { state = it },
            fetch = { fetchError?.let { e -> throw e }; fetchBody },
            refreshCoordinator = { refreshes++ },
            clock = { 1_700_000_000_000L },
        )
    }

    @Test
    fun importFetchesParsesSavesAndRefreshes() {
        val h = Harness(fetchBody = "$line1\n$line2")
        val error = h.core.importSubscription("https://sub.example.com/x")
        assertNull(error)
        assertEquals(2, h.state?.nodes?.size)
        assertEquals(1, h.refreshes)
        assertEquals(1_700_000_000_000L, h.state?.updatedAtMs)
    }

    @Test
    fun importFailureKeepsOldNodesAndReturnsError() {
        val h = Harness(fetchBody = line1)
        assertNull(h.core.importSubscription("https://sub.example.com/x"))
        val oldIds = h.state!!.nodes.map { it.id }
        h.fetchError = IOException("订阅拉取 HTTP 500")
        val error = h.core.importSubscription("https://sub.example.com/x")
        assertNotNull(error)
        assertTrue(error!!.contains("保留旧节点"))
        assertEquals(oldIds, h.state!!.nodes.map { it.id })
        assertEquals(1, h.refreshes) // 失败不刷新协调器
    }

    @Test
    fun importWithoutUrlFailsPlainly() {
        val h = Harness()
        val error = h.core.importSubscription("")
        assertNotNull(error)
        assertNull(h.state)
    }

    @Test
    fun nodeEntriesCarryNoSecrets() {
        val h = Harness(fetchBody = "$line1\n$line2")
        assertNull(h.core.importSubscription("https://sub.example.com/x"))
        val entries = h.core.nodeEntries()
        assertEquals(2, entries.size)
        assertEquals("订阅", entries[0].source)
        val shown = entries.joinToString { it.displayLine() }
        assertFalse(shown.contains("fake-pass"))
    }

    @Test
    fun selectManualPersistsPreferenceAndClearRestoresAuto() {
        val h = Harness(fetchBody = "$line1\n$line2")
        assertNull(h.core.importSubscription("https://sub.example.com/x"))
        val target = h.state!!.nodes[1].id
        assertNull(h.core.selectManual(target))
        assertEquals(target, h.state!!.manualId)
        assertEquals(target, h.state!!.currentId)
        assertNotNull(h.core.selectManual("no-such-id"))
        assertNull(h.core.clearManual())
        assertNull(h.state!!.manualId)
    }

    @Test
    fun tunApplierDelegatesAndSurfacesErrors() {
        var started = false
        val core = GatewaySubWiringCore(
            loadState = { null },
            saveState = {},
            fetch = { "" },
            tunStart = { started = true; "VPN 授权被拒绝" },
            tunStop = { null },
        )
        assertEquals("VPN 授权被拒绝", core.applyTun(true))
        assertTrue(started)
        assertNull(core.applyTun(false))
    }

    @Test
    fun tunStartFailureRollsBackHostAndEntriesShowLatency() {
        var stops = 0
        val h = Harness(fetchBody = line1)
        assertNull(h.core.importSubscription("https://sub.example.com/x"))
        val id = h.state!!.nodes.single().id
        val core = GatewaySubWiringCore(
            loadState = { h.state },
            saveState = { h.state = it },
            fetch = { line1 },
            tunStart = { "VPN 授权被拒绝" },
            tunStop = { stops++; null },
            latencies = {
                listOf(GatewayNodeLatency(id, 33, null, 1_000))
            },
        )
        assertEquals("VPN 授权被拒绝", core.applyTun(true))
        assertEquals(1, stops)
        assertEquals(33, core.nodeEntries().single().latencyMs)
    }

    @Test
    fun autoUpdateTriggersWhenDueAndSyncsSettings() {
        val h = Harness(fetchBody = "$line1\n$line2")
        var saved: GatewaySubscriptionSettings? = null
        val settings = GatewaySubscriptionSettings(
            url = "https://sub.example.com/x",
            autoUpdate = true,
            intervalHours = 12,
            lastUpdatedAtMs = 1_700_000_000_000L - 13 * 3_600_000L,
        )
        val triggered = h.core.autoUpdateIfDue(
            settings,
            nowMs = 1_700_000_000_000L,
            saveSettings = { saved = it },
        )
        assertTrue(triggered)
        assertEquals(2, h.state?.nodes?.size)
        assertEquals(12, h.state?.intervalHours)
        assertEquals(1_700_000_000_000L, saved?.lastUpdatedAtMs)
        assertNull(saved?.lastError)
        assertEquals(1, h.refreshes)
    }

    @Test
    fun autoUpdateSkipsWhenNotDueOrDisabled() {
        var fetches = 0
        val core = GatewaySubWiringCore(
            loadState = { null },
            saveState = {},
            fetch = { fetches++; line1 },
            clock = { 1_700_000_000_000L },
        )
        val fresh = GatewaySubscriptionSettings(
            url = "https://sub.example.com/x",
            autoUpdate = true,
            intervalHours = 24,
            lastUpdatedAtMs = 1_700_000_000_000L - 3_600_000L,
        )
        assertFalse(
            core.autoUpdateIfDue(fresh, nowMs = 1_700_000_000_000L),
        )
        assertFalse(
            core.autoUpdateIfDue(
                fresh.copy(
                    autoUpdate = false,
                    lastUpdatedAtMs = 0L,
                ),
                nowMs = 1_700_000_000_000L,
            ),
        )
        assertEquals(0, fetches)
    }

    @Test
    fun autoUpdateFailureKeepsOldNodesAndRecordsError() {
        val h = Harness(fetchBody = line1)
        assertNull(h.core.importSubscription("https://sub.example.com/x"))
        val oldIds = h.state!!.nodes.map { it.id }
        h.fetchError = IOException("订阅拉取 HTTP 500")
        var saved: GatewaySubscriptionSettings? = null
        val settings = GatewaySubscriptionSettings(
            url = "https://sub.example.com/x",
            autoUpdate = true,
            intervalHours = 24,
            lastUpdatedAtMs = 1L,
        )
        val triggered = h.core.autoUpdateIfDue(
            settings,
            nowMs = 1_700_000_000_000L,
            saveSettings = { saved = it },
        )
        assertTrue(triggered)
        assertEquals(oldIds, h.state!!.nodes.map { it.id })
        // 失败不推进 lastUpdatedAtMs，只记错误。
        assertEquals(1L, saved?.lastUpdatedAtMs)
        assertNotNull(saved?.lastError)
    }
}
