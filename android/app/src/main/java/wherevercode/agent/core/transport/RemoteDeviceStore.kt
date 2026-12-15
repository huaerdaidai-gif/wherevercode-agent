package wherevercode.agent.core.transport

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import wherevercode.agent.core.security.PairingRecord
import wherevercode.agent.core.security.PairingState
import wherevercode.agent.core.security.PairingTrustStore

/**
 * 阶段 B（WhereverCode 紧急开发）：手动添加的远程设备。
 *
 * 远程设备不在局域网里，mDNS 发现够不着：用户手动填地址添加
 * （如远程设备 的 Tailscale IP + Hand 端口）。本记录只存地址与
 * 显示名，不存任何密钥、Token、密码；对端公钥只进配对记录
 * （[wherevercode.agent.core.security.PairingRecord]），
 * 本机私钥只进 [wherevercode.agent.core.security.DeviceIdentityStore]。
 */
data class RemoteDevice(
    val deviceId: String,
    val displayName: String,
    /** 主机：IP 或主机名，不含 scheme、不含端口。 */
    val host: String,
    val port: Int,
    /**
     * 公网直连地址（WhereverCode，2026-11-11，maintainer 点名通信走美国公网 IP）：
     * IP 或主机名，不含 scheme、不含端口，与 [host] 同端口。
     * 空 = 未填，只走 [host]（内网/Tailnet/LAN）。填了则连接优先
     * 走它，连不上（超时/拒绝）自动回落到 [host]，不用用户手动
     * 切换。只存地址，不存任何密钥、Token、密码；配对与密封协议
     * 不动，公网接口上配对同样生效（未配对照样被拒）。
     */
    val publicHost: String = "",
    val addedAtEpochSeconds: Long = 0,
    /**
     * 最后一次 hello 成功的时间（epoch 秒）。0 = 从未在线。
     * 只在真实 hello 成功时更新（配对/重新发现/探测），绝不拿添加
     * 时间冒充；没有心跳探测，所以它不等同于“现在在线”。
     */
    val lastSeenEpochSeconds: Long = 0,
    /**
     * 最后一次 hello 回包里的 client_status（服务端批准状态）：
     * "APPROVED" / "PENDING" / "REVOKED" / ""（旧版服务端没给，
     * 不知道）。设备列表由此显示“对方待批准”，不再靠猜。
     */
    val lastServerStatus: String = "",
    /**
     * Host 能力位（老项目 HOST_CAPABILITIES）。缺省全关（fail closed）：
     * 没有能力记录的旧设备一律当作不能托管项目，加项目流程不会向它
     * 提供入口。经 Hand 添加的设备取 [handServerCapabilities]。
     */
    val capabilities: HostCapabilities = HostCapabilities(),
    /** 协议能力（老项目 HOST_PROTOCOL_CAPABILITIES 的名字子集）。 */
    val protocolCapabilities: Set<String> = emptySet(),
    /**
     * Hand 自更新（2026-11-12）：上次 hello 见到的远端 Hand 代码版本
     * （文件内容 SHA-256 前 12 位）。"" = 未知（旧版 Hand 没报，或
     * 从未 hello 成功）。只在真实 hello 成功时更新，绝不编造。
     */
    val handVersion: String = "",
    /**
     * 默认授权目录 / 工作路径（A16 返修，与 iOS 手动连接「默认授权目录」
     * 一致）：添加设备（手动连接 / Hand 安装后配对）时填写，默认
     * ~/Projects；"" = 未填（旧记录或扫码/发现等无此字段的入口）。
     * 只存路径字符串，不代表已授权——真正授权仍走配对后的项目添加
     * 与设备详情授权流程。
     */
    val defaultFolder: String = "",
    /**
     * NAT 打洞中继地址 `host:port`（WCN1）。来源：hello 回包
     * `nat.relay` 自动记下（[withNatHello]），或用户手动配置。
     * "" = 无中继信息，TCP 连不上时不走打洞/中继转发。
     * UI 入口缺口：设备编辑页尚无此字段输入框，现只能靠 hello 自报
     * 填充——首次连接仍须 TCP 可达（同网/Tailnet/公网直连）才能学到。
     */
    val natRelayAddress: String = "",
    /**
     * 中继共享令牌（与 Hand 的 WHEREVERCODE_HAND_RELAY_TOKEN 一致，
     * 只用于注册 HMAC 证明，本身不上网）。注意：本记录存
     * SharedPreferences 明文 JSON，与本机私钥的加密存储不同级——
     * 它是中继的共享口令而非设备身份密钥，但仍应按秘密对待；
     * UI 入口缺口同 [natRelayAddress]（尚无输入框，hello 不下发令牌，
     * 令牌只能由用户配置，配置入口未接前打洞路径不会启用）。
     */
    val natRelayToken: String = "",
    /** Hand 的 UDP 监听端口（hello `nat.udp_port`）；0 = 未知。 */
    val natUdpPort: Int = 0,
    /** Hand 自报候选（hello `nat.candidates`），打洞时合并探。 */
    val natCandidates: List<String> = emptyList(),
    /** TCP 出站中继地址 host:port；"" = 未配置。 */
    val tcpRelayAddress: String = "",
    /** TCP 中继共享令牌（挑战应答，不上网；明文 JSON 存储同 natRelayToken）。 */
    val tcpRelayToken: String = "",
) {
    /** 是否填了公网直连地址。 */
    fun hasPublicAddress(): Boolean = publicHost.isNotBlank()

    /** 列表用的走线标记（只标公网/内网，不贴完整 IP）。 */
    fun routeLabel(): String = if (hasPublicAddress()) "公网优先" else "内网"

    /**
     * 配上配对记录里的指纹，拼成 Hand 层用的对端描述。
     * 填了公网直连地址时 peer.host = 公网地址（优先），
     * peer.fallbackHost = 原内网地址；没填时与以前完全一致。
     */
    fun toDiscoveredPeer(fingerprintSha256: String): DiscoveredPeer =
        DiscoveredPeer(
            deviceId = deviceId,
            displayName = displayName,
            host = publicHost.trim().ifBlank { host },
            port = port,
            fingerprintSha256 = fingerprintSha256,
            capabilities = listOf("hand"),
            fallbackHost = if (hasPublicAddress() && publicHost.trim() != host.trim()) host else null,
            natRelayAddress = natRelayAddress,
            natRelayToken = natRelayToken,
            natUdpPort = natUdpPort,
            natCandidates = natCandidates,
            tcpRelayAddress = tcpRelayAddress,
            tcpRelayToken = tcpRelayToken,
        )

    /**
     * 用一次成功 hello 的 `nat` 自报更新打洞信息：只用非空新值覆盖，
     * hello 没报的项保留旧值（旧版 Hand 不发 nat，不能把已学到的
     * 中继地址清掉）。调用方在 hello 成功后 saveDevice 落盘；
     * 现有调用点尚未接此更新（见交付报告 UI/接线缺口）。
     */
    fun withNatHello(nat: NatHelloInfo): RemoteDevice {
        if (nat.isEmpty) return this
        return copy(
            natRelayAddress = nat.relay.ifBlank { natRelayAddress },
            natUdpPort = if (nat.udpPort in 1..65535) nat.udpPort else natUdpPort,
            natCandidates = nat.candidates.ifEmpty { natCandidates },
        )
    }
}

object RemoteDeviceValidation {
    /**
     * 服务端报的 device-id 原样采用：Hand 服务端 `--device-id` 默认取
     * 本机 hostname（如小米 12 的 `Android-x`），含大写字母与点；
     * 凭证的 target_device_id 须与服务端 id 严格一致，App 不能因为
     * 含大写就拒绝添加——否则这台设备永远加不上（2026-11-11 真机）。
     * id 只做 Room / SharedPreferences 的键与凭证字段，绝不拼文件
     * 路径，所以大写与点是安全的；空格仍拒绝。
     */
    private val ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")

    /** 校验。返回可读错误列表；空 = 合法。 */
    fun validate(device: RemoteDevice): List<String> {
        val errors = mutableListOf<String>()
        if (device.deviceId.isBlank()) errors += "设备 id 不能为空"
        else if (!ID_REGEX.matches(device.deviceId)) errors += "设备 id 只能用字母、数字、-、_、.，且以字母或数字开头"
        if (device.displayName.isBlank()) errors += "设备名字不能为空"
        validateHost(device.host, "设备地址", errors)
        // 公网直连地址可空（空 = 只走内网地址）；填了就按同一口径校验。
        if (device.publicHost.isNotBlank()) {
            validateHost(device.publicHost, "公网直连地址", errors)
        }
        if (device.port !in 1..65535) errors += "端口必须在 1~65535 之间"
        // 默认授权目录可空（旧记录/无此字段入口）；填了不许含换行，
        // 避免把多行文本当路径存下来。
        if (device.defaultFolder.any { it == '\n' || it == '\r' }) {
            errors += "默认授权目录不能含换行"
        }
        // NAT 打洞字段：可空（未配置）；填了必须合法，免得建连时才爆。
        if (device.natRelayAddress.isNotBlank() && !HostPort.isValid(device.natRelayAddress)) {
            errors += "中继地址应为 host:port（如 relay.example.com:3479）"
        }
        if (device.natRelayToken.any { it == '\n' || it == '\r' }) {
            errors += "中继令牌不能含换行"
        }
        if (device.natUdpPort !in 0..65535) errors += "UDP 端口必须在 0~65535 之间"
        if (device.natCandidates.any { !HostPort.isValid(it) }) {
            errors += "打洞候选应为 ip:port 形式"
        }
        return errors
    }

    /** 主机字段的通用校验（内网地址与公网直连地址同一口径）。 */
    private fun validateHost(value: String, label: String, errors: MutableList<String>) {
        val host = value.trim()
        if (host.isEmpty()) errors += "${label}不能为空"
        else if (host.contains("://")) errors += "${label}不要带 http:// 或 https://：只填 IP 或主机名（如 192.0.2.10）"
        else if (host.any { it.isWhitespace() }) errors += "${label}不能含空白字符"
        else if (host.contains("/")) errors += "${label}不能含 /：只填 IP 或主机名，端口填在端口栏"
    }
}

interface RemoteDeviceStore {
    fun listDevices(): List<RemoteDevice>
    fun getDevice(deviceId: String): RemoteDevice?
    fun saveDevice(device: RemoteDevice)
    fun deleteDevice(deviceId: String)
}

/** 内存实现（单测与无持久化场景用；不跨进程、不跨重启）。 */
class InMemoryRemoteDeviceStore : RemoteDeviceStore {
    private val lock = Any()
    private val devices = LinkedHashMap<String, RemoteDevice>()

    override fun listDevices(): List<RemoteDevice> =
        synchronized(lock) { devices.values.toList() }

    override fun getDevice(deviceId: String): RemoteDevice? =
        synchronized(lock) { devices[deviceId] }

    override fun saveDevice(device: RemoteDevice) {
        val errors = RemoteDeviceValidation.validate(device)
        require(errors.isEmpty()) { errors.joinToString("；") }
        synchronized(lock) { devices[device.deviceId] = device }
    }

    override fun deleteDevice(deviceId: String) {
        synchronized(lock) { devices.remove(deviceId) }
    }
}

/** SharedPreferences 实现（生产用；与 AgentStore 同款 JSON 数组写法）。 */
class SharedPreferencesRemoteDeviceStore(context: Context) : RemoteDeviceStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun listDevices(): List<RemoteDevice> {
        val json = prefs.getString(KEY_DEVICES, null) ?: return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { parseDevice(array.optJSONObject(it)) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun getDevice(deviceId: String): RemoteDevice? =
        listDevices().firstOrNull { it.deviceId == deviceId }

    override fun saveDevice(device: RemoteDevice) {
        val errors = RemoteDeviceValidation.validate(device)
        require(errors.isEmpty()) { errors.joinToString("；") }
        val others = listDevices().filter { it.deviceId != device.deviceId }
        persist(others + device)
    }

    override fun deleteDevice(deviceId: String) {
        persist(listDevices().filter { it.deviceId != deviceId })
    }

    private fun persist(devices: List<RemoteDevice>) {
        val array = JSONArray()
        for (device in devices) {
            val obj = JSONObject()
            obj.put("deviceId", device.deviceId)
            obj.put("displayName", device.displayName)
            obj.put("host", device.host)
            obj.put("publicHost", device.publicHost)
            obj.put("defaultFolder", device.defaultFolder)
            obj.put("natRelayAddress", device.natRelayAddress)
        obj.put("tcpRelayAddress", device.tcpRelayAddress)
        obj.put("tcpRelayToken", device.tcpRelayToken)
            obj.put("natRelayToken", device.natRelayToken)
            obj.put("natUdpPort", device.natUdpPort)
            val natCandidates = JSONArray()
            device.natCandidates.forEach { natCandidates.put(it) }
            obj.put("natCandidates", natCandidates)
            obj.put("port", device.port)
            obj.put("addedAtEpochSeconds", device.addedAtEpochSeconds)
            obj.put("lastSeenEpochSeconds", device.lastSeenEpochSeconds)
            obj.put("lastServerStatus", device.lastServerStatus)
            obj.put("capabilities", device.capabilities.toJson())
            val protocol = JSONArray()
            HostProtocolCapabilities.valid(device.protocolCapabilities).forEach { protocol.put(it) }
            obj.put("protocolCapabilities", protocol)
            array.put(obj)
        }
        prefs.edit().putString(KEY_DEVICES, array.toString()).apply()
    }

    private fun parseDevice(obj: JSONObject?): RemoteDevice? {
        if (obj == null) return null
        return try {
            val protocol = mutableSetOf<String>()
            val protocolArray = obj.optJSONArray("protocolCapabilities")
            if (protocolArray != null) {
                for (i in 0 until protocolArray.length()) {
                    protocol += protocolArray.optString(i, "")
                }
            }
            RemoteDevice(
                deviceId = obj.optString("deviceId", ""),
                displayName = obj.optString("displayName", ""),
                host = obj.optString("host", ""),
                publicHost = obj.optString("publicHost", ""),
                // 旧记录没有默认授权目录时缺省 ""，不伪造、不迁移失败。
                defaultFolder = obj.optString("defaultFolder", ""),
                // 旧记录没有 NAT 字段时缺省空/0（未配置），不伪造。
                natRelayAddress = obj.optString("natRelayAddress", ""),
                tcpRelayAddress = obj.optString("tcpRelayAddress", ""),
                tcpRelayToken = obj.optString("tcpRelayToken", ""),
                natRelayToken = obj.optString("natRelayToken", ""),
                natUdpPort = obj.optInt("natUdpPort", 0),
                natCandidates = parseNatCandidates(obj.optJSONArray("natCandidates")),
                port = obj.optInt("port", 0),
                addedAtEpochSeconds = obj.optLong("addedAtEpochSeconds", 0),
                // 旧记录没有这两个字段时缺省 0 / ""（从未在线 / 状态未知），
                // 不伪造、不迁移失败。
                lastSeenEpochSeconds = obj.optLong("lastSeenEpochSeconds", 0),
                lastServerStatus = obj.optString("lastServerStatus", ""),
                capabilities = HostCapabilities.fromJson(obj.optJSONObject("capabilities")),
                protocolCapabilities = HostProtocolCapabilities.valid(protocol),
            ).takeIf { RemoteDeviceValidation.validate(it).isEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseNatCandidates(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val candidate = array.optString(i, "").trim()
            if (candidate.isNotEmpty()) out += candidate
        }
        return out
    }

    companion object {
        const val PREFS_NAME: String = "wherevercode_remote_devices"
        const val KEY_DEVICES: String = "devices_json"
    }
}

/**
 * 设备页 / 选设备对话框共用的展示行：手动添加的远程设备 + 它的配对
 * 状态 + 最后在线 + 能力数。纯函数，可单测；状态文案与选设备对话框
 * 的标记一致（非“已配对”一律缀“（不可用）”，绝不显示假在线态）。
 *
 * 离线只灰显保留、永不自动删除：本行只展示，不删记录；删除只走
 * 用户显式操作，离线多久都不自动删。
 */
data class RemoteDeviceRow(
    val device: RemoteDevice,
    val stateLabel: String,
    val paired: Boolean,
    /** 走线标记：公网优先 / 内网（只标走线，不贴完整 IP）。 */
    val routeLabel: String,
    /** 最后一次 hello 成功的时间（epoch 秒），0 = 从未在线。 */
    val lastSeenEpochSeconds: Long = 0,
    /** 已开的能力数（0 = 未知，不编造）。 */
    val capabilityCount: Int = 0,
    /** 已开的能力中文名（列表里展开显示）。 */
    val capabilityNames: List<String> = emptyList(),
    /** 服务端批准状态（hello 回包的 client_status）："" = 未知。 */
    val serverStatus: String = "",
    /** Hand 自更新（2026-11-12）：上次见到的远端 Hand 版本（"" = 未知）。 */
    val handVersion: String = "",
    /** Hand 自更新：远端 Hand 版本落后于 App 内置安装包，需要更新。 */
    val handUpdateAvailable: Boolean = false,
    /**
     * 这台设备承载的 Agent 数（按 AgentRecord.deviceId 归属计数，
     * 与控制台 ConsoleDeviceRow.agentCount 同一口径；清单 2.4）。
     * 0 是真实值（设备上没登记 Agent），照实显示“0 个 Agent”。
     */
    val agentCount: Int = 0,
)

fun buildRemoteDeviceRows(
    devices: List<RemoteDevice>,
    pairings: List<PairingRecord>,
    /**
     * Hand 自更新（2026-11-12）：App 内置安装包的 Hand 版本（SHA-256
     * 前 12 位）。"" = 调用方不知道/不关心，不算 handUpdateAvailable。
     */
    bundledHandVersion: String = "",
    /**
     * 每台设备承载的 Agent 数（见 [agentCountsByDevice]）。缺省空表 =
     * 调用方不关心，行里记 0；设备页调用方必须传真实计数，不许缺省。
     */
    agentCounts: Map<String, Int> = emptyMap(),
): List<RemoteDeviceRow> {
    return devices.map { device ->
        val record = pairings.firstOrNull { it.deviceId == device.deviceId }
        val (label, paired) = when (record?.state) {
            PairingState.CONFIRMED -> "已配对" to true
            PairingState.PENDING -> "待确认（不可用）" to false
            PairingState.REJECTED -> "已拒绝（不可用）" to false
            PairingState.REVOKED -> "已撤销（不可用）" to false
            null -> "未配对（不可用）" to false
        }
        RemoteDeviceRow(
            device,
            label,
            paired,
            routeLabel = device.routeLabel(),
            lastSeenEpochSeconds = device.lastSeenEpochSeconds,
            capabilityCount = device.capabilities.enabledCount(),
            capabilityNames = device.capabilities.enabledNames(),
            serverStatus = device.lastServerStatus,
            handVersion = device.handVersion,
            handUpdateAvailable = bundledHandVersion.isNotBlank() &&
                device.handVersion.isNotBlank() &&
                device.handVersion != bundledHandVersion,
            agentCount = agentCounts[device.deviceId] ?: 0,
        )
    }
}

/**
 * 设备身份合并（2026-11-19，197/199 真机双记录修复）：同一台设备在
 * 两个存储里各有一条记录——配对成功时 confirmRemoteDevice 同时写
 * RemoteDevice（[RemoteDeviceStore]，deviceId = hello 报的服务端 id）
 * 与 PairingRecord（[PairingTrustStore]，deviceId 同为 hello id；
 * mDNS TXT 的 id 也是同一个服务端 id）。两条记录的身份键都是
 * deviceId，所以按 deviceId 精确相等即可判定同一台。
 *
 * “已添加设备”列表的口径：一台设备只出一张卡——有 RemoteDevice
 * 的以远程设备卡为准（它已经按 deviceId 关联了配对状态），配对记录
 * 不再单独出卡；只有配对记录、没有 RemoteDevice 的（旧版本流程留
 * 下的记录，或远程记录已被删）才单独出配对卡。本函数返回后者。
 * 纯展示/聚合层合并，不改任何存储结构、不迁移数据。
 */
fun standalonePairings(
    pairings: List<PairingRecord>,
    devices: List<RemoteDevice>,
): List<PairingRecord> {
    val deviceIds = devices.map { it.deviceId }.toSet()
    return pairings.filter { it.deviceId !in deviceIds }
}

/**
 * 附近发现去重（2026-12-15 真机双卡修复）：已配对/已添加的设备
 * 不再以“未配对”身份出现在附近列表——同一台 localhost 配对完成
 * 后，mDNS 仍发现它，设备页便同时出“附近未配对”与“已添加已配对”
 * 两张卡。判定只认稳定身份：deviceId 与配对/远程记录相等，或
 * 指纹（非空、不分大小写）与配对记录相等；不按名称/IP 猜测，
 * 同名同 IP 的另一台设备照常显示。发现结果内部同 deviceId/同
 * 指纹也只留第一条（多地址广播同一台 Hand）。
 */
fun unregisteredDiscoveredPeers(
    discovered: List<DiscoveredPeer>,
    pairings: List<PairingRecord>,
    devices: List<RemoteDevice>,
): List<DiscoveredPeer> {
    val registeredIds = pairings.map { it.deviceId }.toSet() + devices.map { it.deviceId }
    val registeredFingerprints = pairings
        .map { it.fingerprintSha256.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSet()
    val seenIds = mutableSetOf<String>()
    val seenFingerprints = mutableSetOf<String>()
    return discovered.filter { peer ->
        val fingerprint = peer.fingerprintSha256.trim().lowercase()
        if (peer.deviceId in registeredIds) return@filter false
        if (fingerprint.isNotEmpty() && fingerprint in registeredFingerprints) return@filter false
        if (!seenIds.add(peer.deviceId)) return@filter false
        if (fingerprint.isNotEmpty() && !seenFingerprints.add(fingerprint)) return@filter false
        true
    }
}

/**
 * 聊天「选设备」对话框的一行（组装级纯数据，主 Activity 只负责渲染）。
 * [remoteDeviceId] 与对话框点击回调一一对应：null = 局域网/配对行，
 * [DEVICE_PICKER_ADD_ID] = 添加远程设备入口，其余 = 远程设备 id。
 */
data class DevicePickerRow(
    val label: String,
    val enabled: Boolean,
    val remoteDeviceId: String?,
)

/** 「＋ 添加远程设备…」行的 [DevicePickerRow.remoteDeviceId] 标记。 */
const val DEVICE_PICKER_ADD_ID = "ADD"

/**
 * 聊天「选设备」对话框的名单组装（与设备页同一合并口径）：配对记录
 * 与远程设备记录是同一台设备的两份名单——有远程设备记录的配对不再
 * 单独出行（由远程设备行承载，它同样按 deviceId 关联配对状态），
 * 只有配对单有的设备才出配对行（[standalonePairings]）；局域网发现
 * 的设备若已在配对/远程名单里也不重复出行。同 deviceId 只出一行。
 * 状态文案不伪造在线态：未配对/待确认/已拒绝一律标“不可用”。
 * 纯函数，不读存储；调用方取名单失败时传空名单即可。
 */
fun buildDevicePickerRows(
    pairings: List<PairingRecord>,
    discovered: List<DiscoveredPeer>,
    devices: List<RemoteDevice>,
): List<DevicePickerRow> {
    val rows = mutableListOf<DevicePickerRow>()
    standalonePairings(pairings, devices).forEach { record ->
        val stateLabel = when (record.state) {
            PairingState.CONFIRMED -> "已配对"
            PairingState.PENDING -> "待确认（不可用）"
            else -> "已拒绝（不可用）"
        }
        rows += DevicePickerRow(
            label = "${record.displayName} · $stateLabel",
            enabled = record.state == PairingState.CONFIRMED,
            remoteDeviceId = null,
        )
    }
    unregisteredDiscoveredPeers(discovered, pairings, devices)
        .forEach { peer ->
            rows += DevicePickerRow(
                label = "${peer.displayName} · 未配对（不可用）",
                enabled = false,
                remoteDeviceId = null,
            )
        }
    devices.forEach { device ->
        val record = pairings.firstOrNull { it.deviceId == device.deviceId }
        val stateLabel = when (record?.state) {
            PairingState.CONFIRMED -> "已配对"
            PairingState.PENDING -> "待确认（不可用）"
            else -> "未配对（不可用）"
        }
        // WhereverCode 公网直连（2026-11-11）：列表只标走线（公网/内网），
        // 不贴完整 IP；两个地址在设备页“编辑地址”里看改。
        val route = if (device.hasPublicAddress()) "公网" else "内网"
        rows += DevicePickerRow(
            label = "${device.displayName} · $stateLabel（远程·$route）",
            enabled = record?.state == PairingState.CONFIRMED,
            remoteDeviceId = device.deviceId,
        )
    }
    rows += DevicePickerRow(
        label = "＋ 添加远程设备…",
        enabled = true,
        remoteDeviceId = DEVICE_PICKER_ADD_ID,
    )
    return rows
}

/**
 * 按设备归属数 Agent：入参是全部 Agent 记录的 deviceId（云端/平台
 * Agent 为 null，不归任何设备）。口径与 Agent 页按设备过滤、控制台
 * ConsoleDeviceRow.agentCount 一致：AgentRecord.deviceId 与设备
 * deviceId 精确相等才算这台设备承载。
 */
fun agentCountsByDevice(agentDeviceIds: List<String?>): Map<String, Int> =
    agentDeviceIds.filterNotNull().groupingBy { it }.eachCount()

/**
 * 删除设备的全部语义（2026-11-19，合并卡之后写清）：删的是“这台
 * 设备自己的记录”——[RemoteDeviceStore] 里的设备条目 + [PairingTrustStore]
 * 里同 deviceId 的配对信任记录（两者合起来才是这台设备在 App 里的
 * 完整登记；只删设备条目会让配对卡在下次刷新时单独冒出来，等于
 * 没删干净）。绝不级联：该设备上的 Agent 记录（AgentStore）、项目、
 * 会话一概不动（概念分离硬规则：删设备只删设备、删 Agent 只
 * 删 Agent；设备重加后，原有 Agent 记录按 deviceId 仍归这台设备）。
 * 返回 true = 原本确有一条设备条目被删。
 */
fun deleteDeviceRecords(
    deviceId: String,
    devices: RemoteDeviceStore,
    pairings: PairingTrustStore,
): Boolean {
    val hadDevice = devices.getDevice(deviceId) != null
    devices.deleteDevice(deviceId)
    pairings.remove(deviceId)
    return hadDevice
}
