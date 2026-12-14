package wherevercode.agent.core.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.core.security.PairingRecord
import wherevercode.agent.core.security.PairingState

/**
 * 阶段 B（WhereverCode 紧急开发）：手动添加的远程设备（远程设备 等）。
 *
 * 红测试：RemoteDevice / RemoteDeviceStore / InMemoryRemoteDeviceStore /
 * RemoteDeviceValidation 尚不存在。
 *
 * 规则：设备是用户手动添加的（host + port），不是 mDNS 发现的；
 * 只存地址与显示名，不存任何密钥、Token、指纹以外的秘密；
 * host 不接受带 scheme 的地址（http://… 是配置错误，要明说）。
 */
class RemoteDeviceStoreTest {

    private fun vps() = RemoteDevice(
        deviceId = "remote-host",
        displayName = "远程设备",
        host = "192.0.2.10",
        port = 18743,
    )

    @Test
    fun `valid remote device passes validation`() {
        assertTrue(RemoteDeviceValidation.validate(vps()).isEmpty())
    }

    @Test
    fun `host with scheme is rejected`() {
        val errors = RemoteDeviceValidation.validate(vps().copy(host = "https://192.0.2.10"))
        assertTrue(errors.any { it.contains("http") || it.contains("地址") })
    }

    @Test
    fun `blank host is rejected`() {
        assertTrue(RemoteDeviceValidation.validate(vps().copy(host = "  ")).isNotEmpty())
    }

    @Test
    fun `port out of range is rejected`() {
        assertTrue(RemoteDeviceValidation.validate(vps().copy(port = 0)).isNotEmpty())
        assertTrue(RemoteDeviceValidation.validate(vps().copy(port = 70000)).isNotEmpty())
    }

    @Test
    fun `bad device id shape is rejected`() {
        assertTrue(RemoteDeviceValidation.validate(vps().copy(deviceId = "America VPS")).isNotEmpty())
        assertTrue(RemoteDeviceValidation.validate(vps().copy(deviceId = "")).isNotEmpty())
    }

    @Test
    fun `server-reported id with uppercase is accepted`() {
        // WhereverCode 加设备修复（2026-11-11）：小米 12 的 Hand 服务默认
        // device-id 取自 hostname，如 Android-x；服务端报什么 id，
        // App 就原样采用（凭证须与服务端 id 严格一致），不能因为
        // 含大写字母就拒绝添加。
        assertTrue(RemoteDeviceValidation.validate(vps().copy(deviceId = "Android-x")).isEmpty())
    }

    @Test
    fun `server-reported id with dot is accepted`() {
        assertTrue(RemoteDeviceValidation.validate(vps().copy(deviceId = "xiaomi-12.local")).isEmpty())
    }

    @Test
    fun `buildRemoteDeviceRows maps pairing states`() {
        val devices = listOf(
            vps().copy(deviceId = "remote-device", displayName = "远程设备"),
            vps().copy(deviceId = "Android-x", displayName = "小米 12"),
            vps().copy(deviceId = "mac-host", displayName = "Mac"),
        )
        val pairings = listOf(
            PairingRecord("remote-device", "远程设备", "aa".repeat(32), state = PairingState.CONFIRMED, updatedAtEpochSeconds = 1L),
            PairingRecord("Android-x", "小米 12", "bb".repeat(32), state = PairingState.PENDING, updatedAtEpochSeconds = 1L),
        )
        val rows = buildRemoteDeviceRows(devices, pairings)
        assertEquals(3, rows.size)
        assertEquals("已配对", rows[0].stateLabel)
        assertTrue(rows[0].paired)
        assertEquals("待确认（不可用）", rows[1].stateLabel)
        assertFalse(rows[1].paired)
        assertEquals("未配对（不可用）", rows[2].stateLabel)
        assertFalse(rows[2].paired)
    }

    @Test
    fun `buildRemoteDeviceRows marks outdated hand version`() {
        // Hand 自更新（2026-11-12）：远端版本与内置安装包不一致 → 可更新；
        // 一致 → 最新；没报版本 → 不知道，不算可更新（按钮另按空白出）。
        val devices = listOf(
            vps().copy(deviceId = "remote-device", handVersion = "237ad2080ea3"),
            vps().copy(deviceId = "Android-x", handVersion = "aaaa00000000"),
            vps().copy(deviceId = "mac-host", handVersion = ""),
        )
        val rows = buildRemoteDeviceRows(devices, emptyList(), bundledHandVersion = "237ad2080ea3")
        assertEquals("237ad2080ea3", rows[0].handVersion)
        assertFalse(rows[0].handUpdateAvailable)
        assertTrue(rows[1].handUpdateAvailable)
        assertFalse(rows[2].handUpdateAvailable)
        // 调用方不传内置版本：谁也不算可更新（不编造）。
        val rowsNoBundle = buildRemoteDeviceRows(devices, emptyList())
        assertTrue(rowsNoBundle.none { it.handUpdateAvailable })
    }

    @Test
    fun `blank display name is rejected`() {
        assertTrue(RemoteDeviceValidation.validate(vps().copy(displayName = "")).isNotEmpty())
    }

    @Test
    fun `hostname is accepted not only ip`() {
        assertTrue(RemoteDeviceValidation.validate(vps().copy(host = "remote-host")).isEmpty())
    }

    @Test
    fun `in-memory store round trips save get list delete`() {
        val store: RemoteDeviceStore = InMemoryRemoteDeviceStore()
        assertTrue(store.listDevices().isEmpty())
        assertNull(store.getDevice("remote-host"))

        store.saveDevice(vps())
        assertEquals(vps().host, store.getDevice("remote-host")?.host)
        assertEquals(1, store.listDevices().size)

        store.saveDevice(vps().copy(displayName = "远程设备（开发）"))
        assertEquals(1, store.listDevices().size)
        assertEquals("远程设备（开发）", store.getDevice("remote-host")?.displayName)

        store.deleteDevice("remote-host")
        assertTrue(store.listDevices().isEmpty())
    }

    @Test
    fun `in-memory store rejects invalid device on save`() {
        val store: RemoteDeviceStore = InMemoryRemoteDeviceStore()
        try {
            store.saveDevice(vps().copy(port = 0))
            org.junit.Assert.fail("非法设备应拒绝保存")
        } catch (_: IllegalArgumentException) {
            // 预期。
        }
        assertTrue(store.listDevices().isEmpty())
    }

    @Test
    fun `public host defaults to blank and route is internal`() {
        val device = vps()
        assertEquals("", device.publicHost)
        assertFalse(device.hasPublicAddress())
        assertEquals("内网", device.routeLabel())
        val peer = device.toDiscoveredPeer(fingerprintSha256 = "cd".repeat(32))
        assertEquals("192.0.2.10", peer.host)
        assertNull(peer.fallbackHost)
        assertEquals(listOf("192.0.2.10"), peer.hostsInPriorityOrder())
    }

    @Test
    fun `public host is preferred peer with internal as fallback`() {
        val device = vps().copy(publicHost = "203.0.113.10")
        assertTrue(device.hasPublicAddress())
        assertEquals("公网优先", device.routeLabel())
        val peer = device.toDiscoveredPeer(fingerprintSha256 = "cd".repeat(32))
        assertEquals("203.0.113.10", peer.host)
        assertEquals("192.0.2.10", peer.fallbackHost)
        assertEquals(listOf("203.0.113.10", "192.0.2.10"), peer.hostsInPriorityOrder())
        assertEquals(18743, peer.port)
    }

    @Test
    fun `public host equal to internal host has no fallback`() {
        val device = vps().copy(publicHost = "192.0.2.10")
        val peer = device.toDiscoveredPeer(fingerprintSha256 = "cd".repeat(32))
        assertNull(peer.fallbackHost)
        assertEquals(listOf("192.0.2.10"), peer.hostsInPriorityOrder())
    }

    @Test
    fun `public host with scheme is rejected, blank is allowed`() {
        assertTrue(
            RemoteDeviceValidation.validate(vps().copy(publicHost = "https://203.0.113.10"))
                .any { it.contains("公网直连地址") },
        )
        assertTrue(
            RemoteDeviceValidation.validate(vps().copy(publicHost = "203.0.113.10/24")).isNotEmpty(),
        )
        assertTrue(RemoteDeviceValidation.validate(vps().copy(publicHost = "")).isEmpty())
        assertTrue(RemoteDeviceValidation.validate(vps().copy(publicHost = "203.0.113.10")).isEmpty())
    }

    @Test
    fun `in-memory store round trips public host`() {
        val store: RemoteDeviceStore = InMemoryRemoteDeviceStore()
        store.saveDevice(vps().copy(publicHost = "203.0.113.10"))
        val restored = store.getDevice("remote-host")
        assertEquals("203.0.113.10", restored?.publicHost)
        assertEquals("192.0.2.10", restored?.host)
    }

    @Test
    fun `default folder defaults blank round trips and rejects newline`() {
        // A16：手动连接工作路径（默认授权目录）落盘；旧记录缺省空。
        assertEquals("", vps().defaultFolder)
        val store: RemoteDeviceStore = InMemoryRemoteDeviceStore()
        store.saveDevice(vps().copy(defaultFolder = "~/Projects"))
        assertEquals("~/Projects", store.getDevice("remote-host")?.defaultFolder)
        assertTrue(
            RemoteDeviceValidation.validate(vps().copy(defaultFolder = "~/a\n~/b"))
                .any { it.contains("默认授权目录") },
        )
        assertTrue(RemoteDeviceValidation.validate(vps().copy(defaultFolder = "~/Work")).isEmpty())
    }

    @Test
    fun `buildRemoteDeviceRows carries route label`() {
        val rows = buildRemoteDeviceRows(
            listOf(vps().copy(publicHost = "203.0.113.10")),
            emptyList(),
        )
        assertEquals("公网优先", rows[0].routeLabel)
        val plain = buildRemoteDeviceRows(listOf(vps()), emptyList())
        assertEquals("内网", plain[0].routeLabel)
    }

    @Test
    fun `remote device converts to discovered peer with pairing fingerprint`() {
        val peer = vps().toDiscoveredPeer(fingerprintSha256 = "cd".repeat(32))
        assertEquals("remote-host", peer.deviceId)
        assertEquals("远程设备", peer.displayName)
        assertEquals("192.0.2.10", peer.host)
        assertEquals(18743, peer.port)
        assertEquals("cd".repeat(32), peer.fingerprintSha256)
        assertTrue(peer.capabilities.contains("hand"))
    }

    @Test
    fun `capabilities default to all off - fail closed`() {
        // 老项目规矩：注册本身不产生任何位置；没有能力记录的设备
        // 一律当作不能托管项目，加项目流程不会向它提供入口。
        val device = vps()
        assertFalse(device.capabilities.projectHost)
        assertFalse(device.capabilities.executionHost)
        assertTrue(device.protocolCapabilities.isEmpty())
    }

    @Test
    fun `hand server capabilities mark a device as project host`() {
        val device = vps().copy(
            capabilities = handServerCapabilities(),
            protocolCapabilities = handServerProtocolCapabilities(),
        )
        assertTrue(device.capabilities.projectHost)
        assertTrue(device.capabilities.workspaceRead)
        assertTrue(device.capabilities.workspaceWrite)
        assertFalse(device.capabilities.controlPlane)
        assertTrue(device.protocolCapabilities.contains("open_project_root"))
    }

    @Test
    fun `in-memory store round trips capabilities`() {
        val store: RemoteDeviceStore = InMemoryRemoteDeviceStore()
        val device = vps().copy(
            capabilities = handServerCapabilities(),
            protocolCapabilities = handServerProtocolCapabilities(),
        )
        store.saveDevice(device)
        val restored = store.getDevice("remote-host")
        assertEquals(handServerCapabilities(), restored?.capabilities)
        assertEquals(handServerProtocolCapabilities(), restored?.protocolCapabilities)
    }

    @Test
    fun `rows carry last seen capability count and server status`() {
        val devices = listOf(
            vps().copy(
                deviceId = "remote-device",
                displayName = "远程设备",
                lastSeenEpochSeconds = 1794000000,
                lastServerStatus = "APPROVED",
                capabilities = handServerCapabilities(),
            ),
            vps().copy(deviceId = "Android-x", displayName = "小米 12"),
        )
        val pairings = listOf(
            PairingRecord("remote-device", "远程设备", "aa".repeat(32), state = PairingState.CONFIRMED, updatedAtEpochSeconds = 1L),
        )
        val rows = buildRemoteDeviceRows(devices, pairings)
        assertEquals(1794000000L, rows[0].lastSeenEpochSeconds)
        assertEquals(5, rows[0].capabilityCount)
        assertEquals("APPROVED", rows[0].serverStatus)
        assertTrue(rows[0].capabilityNames.contains("托管项目"))
        assertEquals(0L, rows[1].lastSeenEpochSeconds)
        assertEquals(0, rows[1].capabilityCount)
        assertEquals("", rows[1].serverStatus)
    }

    @Test
    fun `in-memory store round trips last seen and server status`() {
        val store: RemoteDeviceStore = InMemoryRemoteDeviceStore()
        val device = vps().copy(lastSeenEpochSeconds = 1794000000, lastServerStatus = "PENDING")
        store.saveDevice(device)
        val restored = store.getDevice("remote-host")
        assertEquals(1794000000L, restored?.lastSeenEpochSeconds)
        assertEquals("PENDING", restored?.lastServerStatus)
    }

    @Test
    fun `last seen defaults to never online`() {
        assertEquals(0L, vps().lastSeenEpochSeconds)
        assertEquals("", vps().lastServerStatus)
    }

    // ── 双记录合并（2026-11-19，197/199 真机复现） ──────────────────

    private fun pairing(deviceId: String, name: String, state: PairingState = PairingState.CONFIRMED) =
        PairingRecord(deviceId, name, "aa".repeat(32), state = state, updatedAtEpochSeconds = 1L)

    @Test
    fun `standalonePairings drops pairings that have a remote device record`() {
        // 同一台小米 12：配对记录与远程设备记录 deviceId 相同（都是
        // hello 报的服务端 id）→ 配对记录并入远程卡，不再单独出卡。
        val devices = listOf(vps().copy(deviceId = "Android-x", displayName = "小米 12"))
        val pairings = listOf(pairing("Android-x", "小米 12"))
        assertTrue(standalonePairings(pairings, devices).isEmpty())
    }

    @Test
    fun `standalonePairings keeps pairings without a remote device record`() {
        val devices = listOf(vps().copy(deviceId = "Android-x", displayName = "小米 12"))
        val pairings = listOf(
            pairing("Android-x", "小米 12"),
            pairing("mac-host", "Mac", PairingState.PENDING),
        )
        val standalone = standalonePairings(pairings, devices)
        assertEquals(1, standalone.size)
        assertEquals("mac-host", standalone[0].deviceId)
    }

    @Test
    fun `nearby discovery drops paired device by deviceId and by fingerprint`() {
        // 真机双卡：localhost 已配对（远程记录 + 配对记录都在），
        // mDNS 又发现它——附近列表不得再出“未配对”卡。deviceId
        // 相同、或 deviceId 不同但指纹相同，都算同一台。
        val devices = listOf(vps().copy(deviceId = "localhost", displayName = "localhost"))
        val pairings = listOf(pairing("localhost", "localhost"))
        val sameId = peer("localhost", "localhost")
        val sameFingerprint = peer("other-id", "localhost")
            .copy(fingerprintSha256 = "AA".repeat(32))
        val stranger = peer("new-host", "新设备")
        val nearby = unregisteredDiscoveredPeers(
            listOf(sameId, sameFingerprint, stranger),
            pairings,
            devices,
        )
        assertEquals(listOf("new-host"), nearby.map { it.deviceId })
    }

    @Test
    fun `nearby discovery dedupes same peer broadcast twice`() {
        val nearby = unregisteredDiscoveredPeers(
            listOf(peer("host-a", "A"), peer("host-a", "A"), peer("host-b", "B")),
            emptyList(),
            emptyList(),
        )
        // peer() 指纹相同：同指纹只留第一条，host-b 与 host-a 同指纹被并掉。
        assertEquals(listOf("host-a"), nearby.map { it.deviceId })
    }

    // ── 聊天「选设备」对话框名单组装（与设备页同一合并口径） ──────

    private fun peer(deviceId: String, name: String) = DiscoveredPeer(
        deviceId = deviceId,
        displayName = name,
        host = "192.0.2.20",
        port = 18743,
        fingerprintSha256 = "bb".repeat(32),
        capabilities = listOf("hand"),
    )

    @Test
    fun `device picker shows one row when pairing and remote record are the same device`() {
        // 同一台小米 12：配对记录 + 远程设备记录 + 局域网发现三处都有它，
        // 对话框只出一行，且是远程设备行（按 deviceId 关联配对状态）。
        val devices = listOf(vps().copy(deviceId = "Android-x", displayName = "小米 12"))
        val pairings = listOf(pairing("Android-x", "小米 12"))
        val discovered = listOf(peer("Android-x", "小米 12"))
        val rows = buildDevicePickerRows(pairings, discovered, devices)
        val deviceRows = rows.filter { it.remoteDeviceId != DEVICE_PICKER_ADD_ID }
        assertEquals(1, deviceRows.size)
        assertEquals("Android-x", deviceRows[0].remoteDeviceId)
        assertTrue(deviceRows[0].enabled)
        assertTrue(deviceRows[0].label.contains("已配对"))
        assertTrue(deviceRows[0].label.contains("远程"))
        // 末行恒为添加入口。
        assertEquals(DEVICE_PICKER_ADD_ID, rows.last().remoteDeviceId)
    }

    @Test
    fun `device picker keeps pairing-only device as one selectable row`() {
        // 只有配对记录、没有远程设备记录的设备照常出行且可选。
        val pairings = listOf(pairing("mac-host", "Mac"))
        val rows = buildDevicePickerRows(pairings, emptyList(), emptyList())
        val deviceRows = rows.filter { it.remoteDeviceId != DEVICE_PICKER_ADD_ID }
        assertEquals(1, deviceRows.size)
        assertNull(deviceRows[0].remoteDeviceId)
        assertTrue(deviceRows[0].enabled)
        assertTrue(deviceRows[0].label.startsWith("Mac"))
        assertTrue(deviceRows[0].label.contains("已配对"))
    }

    @Test
    fun `device picker shows two rows for two different devices`() {
        // 一台配对单有 + 一台远程设备（含自己的配对记录）= 两行，不互相吞。
        val devices = listOf(vps().copy(deviceId = "remote-host", displayName = "远程设备"))
        val pairings = listOf(
            pairing("mac-host", "Mac"),
            pairing("remote-host", "远程设备"),
        )
        val rows = buildDevicePickerRows(pairings, emptyList(), devices)
        val deviceRows = rows.filter { it.remoteDeviceId != DEVICE_PICKER_ADD_ID }
        assertEquals(2, deviceRows.size)
        assertNull(deviceRows[0].remoteDeviceId)
        assertTrue(deviceRows[0].label.startsWith("Mac"))
        assertEquals("remote-host", deviceRows[1].remoteDeviceId)
        assertTrue(deviceRows[1].enabled)
    }

    @Test
    fun `agentCountsByDevice counts per device and ignores cloud agents`() {
        val counts = agentCountsByDevice(listOf("Android-x", "Android-x", "mac-host", null, null))
        assertEquals(2, counts["Android-x"])
        assertEquals(1, counts["mac-host"])
        assertEquals(2, counts.size)
        assertTrue(agentCountsByDevice(emptyList()).isEmpty())
    }

    @Test
    fun `buildRemoteDeviceRows carries agent counts with zero default`() {
        val devices = listOf(
            vps().copy(deviceId = "Android-x", displayName = "小米 12"),
            vps().copy(deviceId = "mac-host", displayName = "Mac"),
        )
        val rows = buildRemoteDeviceRows(devices, emptyList(), agentCounts = mapOf("Android-x" to 3))
        assertEquals(3, rows[0].agentCount)
        // 没登记 Agent 的设备照实 0（卡片显示“0 个 Agent”），不缺省成未知。
        assertEquals(0, rows[1].agentCount)
    }

    @Test
    fun `deleteDeviceRecords removes device and pairing but never agents`() {
        val devices: RemoteDeviceStore = InMemoryRemoteDeviceStore()
        val pairings = wherevercode.agent.core.security.InMemoryPairingTrustStore()
        val agents = wherevercode.agent.core.agent.InMemoryAgentStore()
        devices.saveDevice(vps().copy(deviceId = "Android-x", displayName = "小米 12"))
        devices.saveDevice(vps().copy(deviceId = "mac-host", displayName = "Mac"))
        pairings.save(pairing("Android-x", "小米 12"))
        pairings.save(pairing("mac-host", "Mac"))
        // 这台设备承载的 Agent：删设备绝不级联删它（概念分离硬规则）。
        agents.saveAgent(
            wherevercode.agent.core.agent.AgentRecord(
                agentId = "agy-on-mi12",
                displayName = "AGY",
                kind = wherevercode.agent.core.agent.AgentKind.DEVICE,
                access = wherevercode.agent.core.agent.AgentAccess.CLI,
                brainKind = wherevercode.agent.brain.BrainKind.AGENT_RUNTIME,
                adapterId = "cli",
                binary = "agy",
                deviceId = "Android-x",
            ),
        )
        assertTrue(deleteDeviceRecords("Android-x", devices, pairings))
        assertNull(devices.getDevice("Android-x"))
        assertNull(pairings.load("Android-x"))
        // 别的设备两条记录都不动。
        assertEquals("Mac", devices.getDevice("mac-host")?.displayName)
        assertEquals("Mac", pairings.load("mac-host")?.displayName)
        // Agent 记录原样保留，仍按 deviceId 归这台（已删的）设备。
        assertEquals(1, agents.listAgents().size)
        assertEquals("Android-x", agents.listAgents()[0].deviceId)
        // 重复删不报错，返回 false（本来就没有设备条目）。
        assertFalse(deleteDeviceRecords("Android-x", devices, pairings))
    }
}
