# 网关一包模块 A：订阅解析 / 节点测速切换（2026-12-24）

安卓先行，子分支 `feat/gateway-sub-nodes-20261224`，基线 main
`5eae9ff2c93a0f10742b2392d262c66fa4da46be`。整合（UI 入口、运行时
接线、合入整合分支）归协调线，本模块只交付数据层与纯逻辑。
不合 main、不出包，等 Funk 点头。真机/真实订阅 NOT_RUN。

## 文件

- `android/app/src/main/java/wherevercode/agent/core/gateway/GatewaySubscription.kt`
  - `GatewaySubscriptionParser`：base64 订阅（标准/urlsafe/缺 padding）、
    `anytls://`、`vless://`（仅 `security=reality`，与现有内核能力一致，
    其余如实拒绝）、Clash YAML `proxies:` 常见字段（含嵌套
    `reality-opts` 与单行 flow map）。逐条报错不整批丢；错误只带行号
    与原因类别，绝不回显含凭据原文。输入上限 2M 字符、节点上限 500，
    重复节点跳过并记错。
  - `GatewayNodeEntry`：名称 + 现有 `GatewayNodeConfig`；id 为
    type/server/port/sni/name 的 SHA-256 前缀，不含凭据。
  - `GatewayLatency`：测速结果排序（可达升序、不可达垫后）、并发
    测速（上限 8 线程，单点失败隔离）。
  - `GatewayNodeSelector`：手动优先（可达时不被更快节点抢走）、
    手动不可达故障切换且恢复后切回、无手动自动选最快（迟滞防抖）、
    全部不可达保持当前节点 fail-closed 绝不直连；切换留记录
    （时间/从/到/原因，不含凭据，上限 100 条）。
    `onTunnelInterrupted`：已建立隧道/上游中断时触发 failover
    切其余最快可达，手动偏好保留待恢复，全部失败保持当前拒绝
    直连；中断/切换/拒绝进 `diagnosticLog` 诊断记录。
  - `GatewayB2Proxy`（返修 A）：已建立 NODE 隧道 relay 异常中断
    （上游读 reset/超时、写上游 broken pipe，非正常 EOF、非
    客户端主动断开/切网/停止）经 `onNodeFailure` 触发节点
     failover，隧道关闭不改直连；新连接上游失败同样回调。
  - `GatewayNodeFailoverCoordinator` + `GatewayB2Runtime`（返修 A
    round2）：运行时 start 时把 `onNodeFailure` 接到协调器，单线程
    串行处理、过期重复故障忽略；故障时测速其余节点并强制故障节点
    不可达，切换成功持久化订阅 current/manual 与手填节点槽、
    dropUpstreams 并重启内核，后续连接走新节点，手动偏好保留；
    全部失败保持当前 fail-closed 不直连。无订阅备选时只记诊断。
  - `GatewaySubscriptionState/Codec/Updater`：订阅状态、JSON 编解码
    （损坏 fail-closed 返回 null）、自动更新（间隔 0=关、1..720 小时；
    拉取失败或解析无可用节点时保留旧节点与更新时间，只记脱敏错误
    供 UI 显示；成功保留仍存在的手动/当前选择）。
- `android/app/src/main/java/wherevercode/agent/core/gateway/GatewaySubscriptionStore.kt`
  - `GatewaySubscriptionStore`：整包状态（含订阅 URL 与节点凭据）
    经 AndroidKeyStore AES-GCM 加密落盘，口径同 `GatewayB2Store`。
  - `GatewaySubscriptionFetcher`：只许 https（订阅 URL 含 token），
    重定向最多 3 跳且每跳仍须 https，响应上限 2MB，错误不带 URL。
  - `GatewayTcpTlsLatencyProber`：TCP 连接 + TLS 握手计时，不发送
    节点凭据；仅 AnyTLS 节点被用户显式关校验
    （`skip-cert-verify`）时测速握手不校验证书，与节点口径一致。
- `android/app/src/test/java/wherevercode/agent/core/gateway/GatewaySubscriptionTest.kt`
  - 解析/排序/切换/更新失败保留/编解码单测含负例，全假数据。

## 边界

- 不内置节点/订阅/密钥；凭据不进日志/toString/频道/测试（假数据）。
- 不动网页腿脚本/确认逻辑，四腿独立。
- iOS 无 B2 网关、iOS TUN 需付费 Network Extension，本模块安卓
  专属；iOS 订阅/节点能力未做，如实标注 NOT_RUN。
- 未验：真实机场订阅格式全集、真实节点测速与切换、Keystore 真机
  读写、订阅自动更新的后台调度接线（归协调线整合时接
  AgentService/WorkManager 等宿主）。