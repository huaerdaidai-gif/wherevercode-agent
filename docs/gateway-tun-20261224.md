# 网关一包 C：安卓 TUN 全局模式 + 全浏览器面走网关

任务 `0e2c806f` round3 返修（GPT 终审 CHANGES_REQUESTED 三阻断），子分支 `feat/gateway-sub-tun-20261224`，
基线 main `5eae9ff2`（`5eae9ff2c93a0f10742b2392d262c66fa4da46be`）。
不合 main、不部署、不发版。真机 NOT_RUN。


## round2 返修（CHANGES_REQUESTED 四阻断逐条）

1. **真实转发**：新增 `GatewayTunForwarder.kt` 纯 Kotlin 用户态
   转发器（tun2socks 等价，无 native 组件）：TCP 在本进程终止
   重组（SYN/SYN-ACK/数据/ACK/FIN/RST、校验和、乱序 dup-ACK
   促重传），NODE 经本地内核 SOCKS5 CONNECT（域名透传）、
   DIRECT/BYPASS/豆包直连经 `protect()` 后直连、REJECT 回 RST；
   UDP 经 SOCKS5 UDP ASSOCIATE 或直连 DatagramSocket；
   任一拨号失败 RST/丢弃 fail-closed，NODE 绝不改直连兜底。
   `FORWARDER_AVAILABLE=true`，TUN 不再是黑洞。单测
   `GatewayTunForwarderTest` 以假 TUN sink + 回环上游 + 假
   SOCKS5 服务器验证全流程（见验证节）。
2. **覆盖边界**：`GatewayTunPolicy.coverageLines()` 用户可见
   清单进设置页与诊断：其他 App/外部浏览器/DownloadManager
   经 TUN 转发；内嵌 WebView 经本地代理；**本 App 非 WebView
   网络不覆盖**（防环排除本 uid，如实明示，不宣称全局全覆盖）；
   形态一下打开链接/CustomTabs/下载/其他 App 不覆盖计数。
   DNS fake-IP（198.18.0.0/15）应答使豆包域名规则在 TUN 层
   命中（fake IP 反查域名分流）；DoH 绕过时公网 IP 一律 NODE；
   IPv6 私网/链路本地 bypass、公网 NODE。系统单 VPN 与
   Tailscale 冲突警告进设置页（小米 12 host 先确认再开）。
3. **整合分叉**：round1 子分支头 `a0a60e8f` 已是整合分支
   `feat/gateway-subscription-20261224`（实查头 `f53e46f9`，
   ahead 16）的祖先，分叉已由协调线整合消解；本轮返修推
   子分支，协调线合入后以最终整合 SHA 重跑 Android
   Compile & Unit Tests + Gate（本席只推子分支，不动整合分支）。
4. **真机证据**：仍 **NOT_RUN**（本席无真机/节点）：小米真机
   VPN 授权/建立/撤销、TUN 收包转发、DNS、节点出口、切网/
   熄屏须真机验收后才可称全局已通；CI 绿只证明编译+单测。

## round3 返修（终审三阻断逐条）

1. **protect 防环**：TCP 直连、UDP 直连、UDP SOCKS5 三处
   `protect()`/`protect(DatagramSocket)` 返回值必查，false 即
   关闭已建 socket 并抛错 fail-closed，绝不 connect/send 未保护
   socket；单测捕获 socket 断言已关且服务端无连接。
2. **UDP SOCKS5 证据**：新增本地假 SOCKS5 UDP relay 单测，
   验 ASSOCIATE 握手、封装头 RSV/FRAG/ATYP=域名/端口/载荷、
   域名 ATYP 回包解封；ASSOCIATE 异常回复时 control 与
   DatagramSocket 均关闭（服务端读到 EOF 断言），NODE UDP
   失败不直连回退。
3. **TCP 可靠性**：下行最小重传队列——未确认段（含 FIN）
   保留、客户端 ACK 回收（部分确认裁剪）、RTO（默认 1s）
   重传最老段、3 dup-ACK 快重传、重试上限（默认 8）后 RST
   收敛关流、未确认字节 256KB 上限反压上游读；丢包重传与
   超时 RST 单测覆盖。仍为最小实现（无 SACK/拥塞控制），
   覆盖清单明示「实验预览、未经真机验收、不得视为已可用的
   生产级全局代理」。

转发器边界：TCP 重传最小实现（见上）、无窗口缩放（64K）、
IPv6 扩展头/分片丢弃、ICMP 丢弃计数、UDP 流上限 256、
fake-IP 池 4096。真机仍 NOT_RUN，不得合 main/打包/发布，
等 Funk 明确批准；整合后以最终整合 SHA 重跑 Android
Compile & Unit + Gate。

## round1 结论（历史，转发缺口已由 round2 补齐）

仓库**无 tun2socks / hev 类 IP 包级转发组件**：连接器
`github_search_code`（ref=基线）查 `tun2socks` 0 结果、
`hev-socks5-tunnel` 0 结果、`VpnService` 仅文档提及无实现。
shoes notices 提及的 GotaTun 是其 WireGuard 构建的传递依赖
（`docs/gateway-b1-kernel-20261223.md` 已记「本阶段不用
WireGuard」），无 TUN 入站可用。

因此本包 TUN 的真实状态是：**VpnService 授权/建立/撤销/互斥
切换/关闭回形态一/分流决策/按来源计数全部做实；IP 包转发
缺组件，建立后捕获的包一律 fail-closed 丢弃并计数**——不直连
泄漏，也**不声称全流量已通**。设置页与前台通知明示此警告。
补齐 tun2socks 后只需替换 `GatewayTunService.readLoop` 为转发器
（出站 socket 先 `protectSocket`，分流走
`GatewayTunPolicy.tunRoute/tunAction`，NODE 经本地代理/内核
SOCKS5、豆包/bypass 直连）并翻
`GatewayTunPolicy.FORWARDER_AVAILABLE`，状态机与计数不变。

## 浏览器面实查表（基线 5eae9ff2）

| 面 | 证据文件 | 形态一（APP 内嵌） | TUN 全局 | 本包处理 |
|---|---|---|---|---|
| 网页腿 WebSeatEngine WebView | `core/webseat/WebSeatEngine.kt` gatedLoad/gatedReload + `GatewayB2LoadGate`；`GatewayB2.kt` ProxyController 覆盖 | 走网关（加载门 fail-closed） | 本进程 self-exclusion 防环，仍经本地代理走网关 | 不动脚本/确认逻辑；CONNECT 计数记 EMBEDDED_WEBVIEW（见下不可分说明） |
| 通用内嵌 WebView | 仓库无通用内嵌浏览器 WebView（`WebView(` 命中仅 WebSeatEngine/探针/SeatOffscreenHost）；ProxyController 为进程级覆盖，任何本进程 WebView 都被覆盖 | 走网关（进程级） | 同上经本地代理 | 代理 CONNECT 按 EMBEDDED_WEBVIEW 计数 |
| 打开链接 ACTION_VIEW | `ui/ChatTurnView.kt:580`、`ui/TeamChannelController.kt:2349`、`MainActivity.kt:11711` | **不覆盖**（外部浏览器进程） | 被 TUN 捕获（转发缺失时 fail-closed 丢弃） | ChatTurnView/TeamChannelController 两处加 `recordSurface(OPEN_LINK)` 计数；MainActivity 处未加（巨型文件、非本包文件清单，计数缺口如实记） |
| CustomTabs | `MainActivity.kt:15334` CustomTabsIntent（SIWC 授权流） | **不覆盖**（浏览器进程渲染） | 被 TUN 捕获（同上） | 未加计数（同上）；覆盖判定与 OPEN_LINK 同口径 |
| 下载 DownloadManager | `ui/TeamChannelController.kt:2408` enqueue | **不覆盖**（系统服务进程下载） | 被 TUN 捕获（同上） | 加 `recordSurface(DOWNLOAD)` 计数 |
| 图片 BitmapFactory | `ui/ChatAttachment.kt:220-229` decodeFile 本地文件；`MainActivity.kt:4773` decodeByteArray 已有字节 | 非网络面（本地解码） | 非网络面 | 计数口径 LOCAL_NO_NETWORK，不打点不冒充走网关；图片字节的网络来源不在此面 |
| 本 App 非 WebView 网络（HttpURLConnection API 腿等） | `brain/*ApiClient.kt` 等多处 `URL.openConnection()` 无 Proxy 参数 | **不覆盖**（ProxyController 只覆盖 WebView） | **仍不覆盖**：self-exclusion 防环排除本 uid | 如实标注未补：补法为各客户端显式 `openConnection(Proxy)` 走本地代理，或内核进程分离 uid 后取消 self-exclusion；本包未动这些客户端（范围外） |
| 其他 App / 外部浏览器全流量 | 无既有实现 | 不覆盖 | 被 TUN 捕获（转发缺失时 fail-closed 丢弃+would-be 路由计数） | VpnService 全路由（v4 `0.0.0.0/0` + v6 `::/0` 防 v6 泄漏） |

计数不可分说明：网页腿与通用内嵌在本地代理 CONNECT 层无调用方
标识（同一 407 凭证），无法诚实拆分，故代理打点统一记
EMBEDDED_WEBVIEW；WEB_LEG 来源枚举与计数已备，待 WebSeatEngine
加载门处打点（本包不动网页腿）后启用。诊断行对每个来源给出
总/走网关/未覆盖直连/failClosed丢弃/本地无网络，未走网关的
如实计数，TUN 开启后打开链接/下载计入 fail-closed 丢弃
（转发补齐后自动计 VIA_TUN）。

## TUN 设计

- 模式互斥状态机（`GatewayTunPolicy.decideSwitch`，纯逻辑）：
  OFF / APP_EMBEDDED / TUN_GLOBAL 三选一。TUN 只能从形态一
  进入（OFF 直跳拒绝）；形态一未就绪（开关/节点/内核 Ready/
  代理覆盖任一缺）拒绝建 TUN 留形态一 fail-closed；未授权先
  `VpnService.prepare` 拉系统授权页，授权前保持形态一；用户
  拒绝留在形态一并明示（PERMISSION_DENIED 计数）；关 TUN 回
  形态一（停服务+补设代理覆盖）；关网关全关（先停 TUN 再停
  形态一，`GatewayB2Runtime.setEnabled(false)` 内接线）；
  系统撤销（onRevoke）回形态一不回直连；establish 失败留
  形态一明示。
- VpnService（`GatewayTunService`）：Builder 建 TUN
  （MTU 1400、v4 `172.19.0.1/30`+全路由、v6 `fd00:7763::1/128`
  +全路由、DNS `172.19.0.2`、blocking），前台通知明示转发
  缺失警告；`protectSocket()` 为转发器出站预留防环。
- 防环与 self-exclusion：shoes 内核为子进程，其出站 socket
  无法由本进程 `VpnService.protect()`，故
  `addDisallowedApplication(本包名)` 排除本 uid（含内核子
  进程）；代价见实查表「本 App 非 WebView 网络」行。
- 分流决策层：复用 `GatewayB2RoutePolicy`——豆包域名直连、
  bypass（私网/回环/`*.ts.net`/平台域名）、其余节点。TUN 包
  只有 IP 时豆包域名规则无法命中（无 fake-ip DNS），公网 IP
  一律 NODE 绝不直连兜底；would-be 路由逐包计数
  （bypass/豆包直连/节点），实际动作转发缺失期一律
  DROP_FAIL_CLOSED。补转发器时豆包直连还需 fake-ip DNS 或
  域名嗅探才能在 TUN 层命中，此为后续缺口一并标注。
- Manifest：注册 `.core.gateway.GatewayTunService`，
  `exported=true` + `permission=BIND_VPN_SERVICE` +
  intent-filter `android.net.VpnService`（系统绑定硬性要求）；
  `foregroundServiceType=specialUse` + subtype property 与现有
  AgentService 同口径（targetSdk 28 不强制、Android 14+ 设备
  合规；`FOREGROUND_SERVICE_SPECIAL_USE` 权限已声明）。
  compileSdk 34 / minSdk 26 / targetSdk 28（build.gradle.kts 实查）。
- 设置页：TUN 开关（网关关时禁用并说明须先形态一）、
  ActivityResult 授权流程（无 activity-compose 依赖，launcher
  注册在 Activity、状态经 mutableState 传入）、权限拒绝提示、
  转发缺失警告文案、TUN 诊断行（模式/状态/包计数/would-be
  路由/按来源计数）。
- GatewayB2.kt 最小修改（3 处）：代理 CONNECT 按来源计数；
  Runtime 暴露 `proxyPort()/coreSocksPort()/logTunEvent()`；
  全关先停 TUN、开形态一同步模式。不动网页腿脚本/确认逻辑、
  不动加载门。

## 未验项（NOT_RUN）

- 真机（小米 12）VpnService 授权/建立/撤销、TUN 捕获其他 App
  流量、熄屏保活、切网：NOT_RUN（无本地 Android SDK/真机，
  靠 CI 编译+单测）。
- tun2socks 转发、真实节点出站、出口 IP、豆包 TUN 层直连
  命中（需 fake-ip DNS/嗅探）：NOT_RUN / 组件缺失，见上。
- iOS TUN：付费 Network Extension entitlement 做不了，本包
  不做 iOS；双端差异如实记（iOS 仍无 B2 网关、只有探针）。
- MainActivity 打开链接/CustomTabs 两处未加计数打点（覆盖
  判定口径已定，计数缺口）。

## 验证

- `GatewayTunTest`：模式互斥（OFF 直跳拒绝/未授权等待/未就绪
  拒绝/授权启动带缺口警告/关 TUN 回形态一/全关停两者）、
  权限拒绝/撤销/建立失败回形态一、分流（豆包直连/仿冒子域
  节点/其余节点/bypass/公网 IP 与 IPv6 节点）、fail-closed
  动作、覆盖判定逐来源逐模式、诊断计数来源区分、非网络 URL
  不计数、IPv4/IPv6 包头解析与垃圾包拒绝。假数据无密钥。
- CI 实质 job 以提交头实读为准（skipped/cancelled 不计通过），
  见交付帖。