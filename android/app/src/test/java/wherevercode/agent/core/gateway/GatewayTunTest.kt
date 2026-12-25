// WhereverCode Agent — Android tests
//
// 网关一包 C TUN 纯逻辑：模式互斥状态机、启停/切换决策、权限
// 拒绝、撤销回形态一、分流（豆包直连/其余节点/bypass，复用
// GatewayB2RoutePolicy）、fail-closed（转发组件缺失一律丢弃）、
// 诊断计数按来源区分、TUN 包头解析。假数据，无密钥；真机 NOT_RUN。

package wherevercode.agent.core.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayTunTest {

    // ---- 模式互斥 / 启停切换 ----

    @Test
    fun offToTunDirectJumpRejected() {
        val d = GatewayTunPolicy.decideSwitch(
            GatewayMode.OFF, GatewayMode.TUN_GLOBAL,
            permissionGranted = true, gatewayReady = true,
        )
        assertFalse(d.allowed)
        assertEquals(GatewayMode.OFF, d.nextMode)
        assertTrue(d.effects.isEmpty())
    }

    @Test
    fun embeddedToTunWithoutPermissionAwaitsAndStaysEmbedded() {
        val d = GatewayTunPolicy.decideSwitch(
            GatewayMode.APP_EMBEDDED, GatewayMode.TUN_GLOBAL,
            permissionGranted = false, gatewayReady = true,
        )
        assertTrue(d.allowed)
        // 授权前保持形态一，不泄漏、不假装 TUN 已开。
        assertEquals(GatewayMode.APP_EMBEDDED, d.nextMode)
        assertEquals(GatewayTunState.AWAITING_PERMISSION, d.nextState)
        assertEquals(
            listOf(GatewayTunEffect.REQUEST_VPN_PERMISSION), d.effects,
        )
    }

    @Test
    fun embeddedToTunGatewayNotReadyRejectedFailClosed() {
        val d = GatewayTunPolicy.decideSwitch(
            GatewayMode.APP_EMBEDDED, GatewayMode.TUN_GLOBAL,
            permissionGranted = true, gatewayReady = false,
        )
        assertFalse(d.allowed)
        assertEquals(GatewayMode.APP_EMBEDDED, d.nextMode)
        assertEquals(GatewayTunState.FAILED, d.nextState)
        assertFalse(d.effects.contains(GatewayTunEffect.START_VPN_SERVICE))
    }

    @Test
    fun embeddedToTunGrantedStartsServiceWithGapWarning() {
        val d = GatewayTunPolicy.decideSwitch(
            GatewayMode.APP_EMBEDDED, GatewayMode.TUN_GLOBAL,
            permissionGranted = true, gatewayReady = true,
        )
        assertTrue(d.allowed)
        assertEquals(GatewayMode.TUN_GLOBAL, d.nextMode)
        assertEquals(GatewayTunState.STARTING, d.nextState)
        assertTrue(d.effects.contains(GatewayTunEffect.START_VPN_SERVICE))
        // 转发组件缺失时必须带警告副作用，不得静默假装全流量已通。
        if (!GatewayTunPolicy.FORWARDER_AVAILABLE) {
            assertTrue(
                d.effects.contains(GatewayTunEffect.SHOW_FORWARDER_GAP_WARNING),
            )
        }
    }

    @Test
    fun tunStopReturnsToEmbedded() {
        val d = GatewayTunPolicy.decideSwitch(
            GatewayMode.TUN_GLOBAL, GatewayMode.APP_EMBEDDED,
            permissionGranted = true, gatewayReady = true,
        )
        assertTrue(d.allowed)
        assertEquals(GatewayMode.APP_EMBEDDED, d.nextMode)
        assertTrue(d.effects.contains(GatewayTunEffect.STOP_VPN_SERVICE))
        assertTrue(d.effects.contains(GatewayTunEffect.REAPPLY_PROXY_OVERRIDE))
        assertFalse(d.effects.contains(GatewayTunEffect.STOP_EMBEDDED))
    }

    @Test
    fun tunToOffStopsBoth() {
        val d = GatewayTunPolicy.decideSwitch(
            GatewayMode.TUN_GLOBAL, GatewayMode.OFF,
            permissionGranted = true, gatewayReady = true,
        )
        assertEquals(GatewayMode.OFF, d.nextMode)
        assertTrue(d.effects.contains(GatewayTunEffect.STOP_VPN_SERVICE))
        assertTrue(d.effects.contains(GatewayTunEffect.STOP_EMBEDDED))
    }

    @Test
    fun sameModeIsNoOp() {
        val d = GatewayTunPolicy.decideSwitch(
            GatewayMode.APP_EMBEDDED, GatewayMode.APP_EMBEDDED,
            permissionGranted = false, gatewayReady = false,
        )
        assertTrue(d.allowed)
        assertTrue(d.effects.isEmpty())
    }

    // ---- 权限拒绝 / 撤销 / 建立失败 ----

    @Test
    fun permissionDeniedStaysEmbeddedWithNotice() {
        val d = GatewayTunPolicy.onPermissionResult(
            granted = false, gatewayReady = true,
        )
        assertFalse(d.allowed)
        assertEquals(GatewayMode.APP_EMBEDDED, d.nextMode)
        assertEquals(GatewayTunState.PERMISSION_DENIED, d.nextState)
        assertEquals(
            listOf(GatewayTunEffect.SHOW_PERMISSION_DENIED), d.effects,
        )
    }

    @Test
    fun permissionGrantedThenGatewayNotReadyStillRejected() {
        val d = GatewayTunPolicy.onPermissionResult(
            granted = true, gatewayReady = false,
        )
        assertFalse(d.allowed)
        assertEquals(GatewayMode.APP_EMBEDDED, d.nextMode)
    }

    @Test
    fun revokedFallsBackToEmbeddedNotDirect() {
        val d = GatewayTunPolicy.onRevoked()
        assertEquals(GatewayMode.APP_EMBEDDED, d.nextMode)
        assertEquals(GatewayTunState.REVOKED, d.nextState)
        assertTrue(d.effects.contains(GatewayTunEffect.REAPPLY_PROXY_OVERRIDE))
        assertFalse(d.effects.contains(GatewayTunEffect.STOP_EMBEDDED))
    }

    @Test
    fun establishFailedStaysEmbedded() {
        val d = GatewayTunPolicy.onEstablishFailed("establish null")
        assertFalse(d.allowed)
        assertEquals(GatewayMode.APP_EMBEDDED, d.nextMode)
        assertEquals(GatewayTunState.FAILED, d.nextState)
    }

    // ---- 分流：豆包直连 / 其余节点 / bypass ----

    @Test
    fun tunRouteDoubaoDirectOthersNodeBypassPrivate() {
        assertEquals(
            GatewayRoute.DOUBAO_DIRECT,
            GatewayTunPolicy.tunRoute("www.doubao.com"),
        )
        assertEquals(
            GatewayRoute.DOUBAO_DIRECT,
            GatewayTunPolicy.tunRoute("doubao.cn"),
        )
        // 仿冒子域不直连（与形态一同口径）。
        assertEquals(
            GatewayRoute.NODE,
            GatewayTunPolicy.tunRoute("doubao.com.evil.example.com"),
        )
        assertEquals(
            GatewayRoute.NODE,
            GatewayTunPolicy.tunRoute("gemini.google.com"),
        )
        assertEquals(
            GatewayRoute.BYPASS,
            GatewayTunPolicy.tunRoute("192.168.1.1"),
        )
        assertEquals(
            GatewayRoute.BYPASS,
            GatewayTunPolicy.tunRoute("host.ts.net"),
        )
        // TUN 包只有公网 IP、判不出域名时一律节点，绝不直连兜底。
        assertEquals(
            GatewayRoute.NODE,
            GatewayTunPolicy.tunRoute("203.0.113.10"),
        )
        assertEquals(
            GatewayRoute.NODE,
            GatewayTunPolicy.tunRoute("2001:db8:0:0:0:0:0:1"),
        )
    }

    @Test
    fun tunActionFailClosedWhileForwarderMissing() {
        if (!GatewayTunPolicy.FORWARDER_AVAILABLE) {
            // 缺口期：含豆包 would-be 直连在内一律丢弃，不泄漏。
            assertEquals(
                GatewayTunAction.DROP_FAIL_CLOSED,
                GatewayTunPolicy.tunAction(GatewayRoute.DOUBAO_DIRECT),
            )
            assertEquals(
                GatewayTunAction.DROP_FAIL_CLOSED,
                GatewayTunPolicy.tunAction(GatewayRoute.NODE),
            )
            assertEquals(
                GatewayTunAction.DROP_FAIL_CLOSED,
                GatewayTunPolicy.tunAction(GatewayRoute.BYPASS),
            )
        } else {
            assertEquals(
                GatewayTunAction.DIRECT_PROTECTED,
                GatewayTunPolicy.tunAction(GatewayRoute.DOUBAO_DIRECT),
            )
            assertEquals(
                GatewayTunAction.VIA_CORE_SOCKS,
                GatewayTunPolicy.tunAction(GatewayRoute.NODE),
            )
        }
    }

    // ---- 覆盖判定（全浏览器面） ----

    @Test
    fun coverageBySourceAndMode() {
        // 网页腿/通用内嵌：形态一与 TUN（self-exclusion+本地代理）都走网关。
        for (source in listOf(
            GatewayTrafficSource.WEB_LEG,
            GatewayTrafficSource.EMBEDDED_WEBVIEW,
        )) {
            assertEquals(
                GatewayCoverage.DIRECT_NOT_COVERED,
                GatewayTunPolicy.coverage(source, GatewayMode.OFF),
            )
            assertEquals(
                GatewayCoverage.VIA_EMBEDDED_PROXY,
                GatewayTunPolicy.coverage(source, GatewayMode.APP_EMBEDDED),
            )
            assertEquals(
                GatewayCoverage.VIA_EMBEDDED_PROXY,
                GatewayTunPolicy.coverage(source, GatewayMode.TUN_GLOBAL),
            )
        }
        // 打开链接/下载/其他 App：形态一不覆盖，TUN 捕获
        // （转发缺失时如实记 fail-closed 丢弃而非 VIA_TUN）。
        for (source in listOf(
            GatewayTrafficSource.OPEN_LINK,
            GatewayTrafficSource.DOWNLOAD,
            GatewayTrafficSource.OTHER_APP,
            GatewayTrafficSource.TUN_GLOBAL,
        )) {
            assertEquals(
                GatewayCoverage.DIRECT_NOT_COVERED,
                GatewayTunPolicy.coverage(source, GatewayMode.APP_EMBEDDED),
            )
            val tun = GatewayTunPolicy.coverage(source, GatewayMode.TUN_GLOBAL)
            if (GatewayTunPolicy.FORWARDER_AVAILABLE) {
                assertEquals(GatewayCoverage.VIA_TUN, tun)
            } else {
                assertEquals(GatewayCoverage.FAIL_CLOSED_DROPPED, tun)
            }
        }
        // 图片本地解码：任何模式都不是网络面。
        for (mode in GatewayMode.values()) {
            assertEquals(
                GatewayCoverage.LOCAL_NO_NETWORK,
                GatewayTunPolicy.coverage(GatewayTrafficSource.IMAGE, mode),
            )
        }
    }

    // ---- 诊断计数按来源区分 ----

    @Test
    fun sourceCountersDistinguishSourcesAndCoverage() {
        val counters = GatewaySourceCounters()
        counters.record(
            GatewayTrafficSource.WEB_LEG, GatewayCoverage.VIA_EMBEDDED_PROXY,
        )
        counters.record(
            GatewayTrafficSource.EMBEDDED_WEBVIEW,
            GatewayCoverage.VIA_EMBEDDED_PROXY,
        )
        counters.record(
            GatewayTrafficSource.OPEN_LINK,
            GatewayCoverage.DIRECT_NOT_COVERED,
        )
        counters.record(
            GatewayTrafficSource.DOWNLOAD,
            GatewayCoverage.FAIL_CLOSED_DROPPED,
        )
        counters.record(
            GatewayTrafficSource.IMAGE, GatewayCoverage.LOCAL_NO_NETWORK,
        )
        counters.record(
            GatewayTrafficSource.TUN_GLOBAL,
            GatewayCoverage.FAIL_CLOSED_DROPPED,
        )
        counters.record(
            GatewayTrafficSource.OTHER_APP,
            GatewayCoverage.DIRECT_NOT_COVERED,
        )
        val snap = counters.snapshot()
        assertEquals(1L, snap[GatewayTrafficSource.WEB_LEG]?.viaGateway)
        assertEquals(
            1L, snap[GatewayTrafficSource.EMBEDDED_WEBVIEW]?.viaGateway,
        )
        assertEquals(
            1L, snap[GatewayTrafficSource.OPEN_LINK]?.directNotCovered,
        )
        assertEquals(
            1L, snap[GatewayTrafficSource.DOWNLOAD]?.failClosedDropped,
        )
        assertEquals(
            1L, snap[GatewayTrafficSource.IMAGE]?.localNoNetwork,
        )
        assertEquals(
            1L, snap[GatewayTrafficSource.TUN_GLOBAL]?.failClosedDropped,
        )
        assertEquals(
            1L, snap[GatewayTrafficSource.OTHER_APP]?.directNotCovered,
        )
        // 未打点来源不出现在快照，lines 仍逐来源给出零计数行。
        assertEquals(GatewayTrafficSource.values().size, counters.lines().size)
    }

    @Test
    fun recordSurfaceSkipsNonNetworkUrls() {
        val before = GatewayTrafficDiag.counters.snapshot()
        val coverage = GatewayTrafficDiag.recordSurface(
            GatewayTrafficSource.OPEN_LINK,
            "content://com.example.provider/file/1",
            GatewayMode.APP_EMBEDDED,
        )
        assertEquals(GatewayCoverage.LOCAL_NO_NETWORK, coverage)
        assertEquals(before, GatewayTrafficDiag.counters.snapshot())
        val network = GatewayTrafficDiag.recordSurface(
            GatewayTrafficSource.OPEN_LINK,
            "https://example.com/page",
            GatewayMode.APP_EMBEDDED,
        )
        assertEquals(GatewayCoverage.DIRECT_NOT_COVERED, network)
    }

    // ---- TUN 包头解析 ----

    private fun ipv4Packet(
        protocol: Int, dst: IntArray, dstPort: Int,
    ): ByteArray {
        val bytes = ByteArray(40)
        bytes[0] = 0x45
        bytes[9] = protocol.toByte()
        for (i in 0..3) bytes[16 + i] = dst[i].toByte()
        bytes[22] = (dstPort shr 8).toByte()
        bytes[23] = dstPort.toByte()
        return bytes
    }

    @Test
    fun parseIpv4TcpAndUdp() {
        val tcp = GatewayTunPacket.parse(
            ipv4Packet(6, intArrayOf(203, 0, 113, 10), 443), 40,
        )
        assertEquals(4, tcp?.version)
        assertEquals("203.0.113.10", tcp?.dstHost)
        assertEquals(443, tcp?.dstPort)
        val udp = GatewayTunPacket.parse(
            ipv4Packet(17, intArrayOf(192, 168, 1, 1), 53), 40,
        )
        assertEquals("192.168.1.1", udp?.dstHost)
        assertEquals(53, udp?.dstPort)
        // 私网 DNS 包 would-be bypass，公网 TCP would-be node。
        assertEquals(
            GatewayRoute.BYPASS,
            GatewayTunPolicy.tunRoute(udp!!.dstHost),
        )
        assertEquals(
            GatewayRoute.NODE, GatewayTunPolicy.tunRoute(tcp!!.dstHost),
        )
    }

    @Test
    fun parseIpv6AndRejectsGarbage() {
        val bytes = ByteArray(60)
        bytes[0] = 0x60
        bytes[6] = 6
        bytes[24] = 0x20; bytes[25] = 0x01
        bytes[26] = 0x0d; bytes[27] = 0xb8.toByte()
        bytes[39] = 0x01
        bytes[42] = 0x01; bytes[43] = 0xbb.toByte() // 443
        val parsed = GatewayTunPacket.parse(bytes, 60)
        assertEquals(6, parsed?.version)
        assertEquals("2001:db8:0:0:0:0:0:1", parsed?.dstHost)
        assertEquals(443, parsed?.dstPort)
        assertNull(GatewayTunPacket.parse(ByteArray(0), 0))
        assertNull(GatewayTunPacket.parse(byteArrayOf(0x45), 1))
        assertNull(GatewayTunPacket.parse(byteArrayOf(0x70), 1))
    }

    @Test
    fun onPacketNullCountsFailClosedDroppedNotNode() {
        val before = GatewayTrafficDiag.counters.snapshot()
        GatewayTunRuntime.onPacket(null)
        val after = GatewayTrafficDiag.counters.snapshot()
        val b = before[GatewayTrafficSource.TUN_GLOBAL]?.failClosedDropped ?: 0
        val a = after[GatewayTrafficSource.TUN_GLOBAL]?.failClosedDropped ?: 0
        assertEquals(b + 1, a)
        val bg = before[GatewayTrafficSource.TUN_GLOBAL]?.viaGateway ?: 0
        val ag = after[GatewayTrafficSource.TUN_GLOBAL]?.viaGateway ?: 0
        assertEquals(bg, ag)
    }
}
