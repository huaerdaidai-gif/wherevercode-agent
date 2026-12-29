# 网关 iOS parity 审计（2026-12-29）

基线 main `68a00ed561767401c55fa8195ac92c73b6d07505`，分支
`feat/gateway-ios-parity-20261229`。真机 NOT_RUN，未合 main、未出包。

## 实证缺口与修复

| 项 | 安卓 | iOS 审计前 | 本分支 |
|---|---|---|---|
| 本地固定代理 | `GatewayLocalProxy` HTTP 18080 / SOCKS5 18081，`startLocal` 任一绑定失败全关抛错、不换随机端口 | 仅临时端口 + 调用方凭证，无固定监听 | 对齐：`GatewayLocalProxy` 18080/18081，`GatewayLoopbackProxy.startLocal` 双监听（HTTP 无凭证 CONNECT/绝对 URI + SOCKS5 无认证 CONNECT），占用 fail-closed 全关、不留半开 |
| 路由判定 | 同一 `GatewayB2RoutePolicy`，内核不可用 fail-closed | 主代理同一判定 | 本地入口复用同一 `routeHandler`，不直连兜底 |
| 本地失败口径 | 记 `localProxyError`，WebView 入口不受影响 | 无字段 | 运行时 snapshot `localHttpPort/localSocksPort/localProxyError` + 诊断页透出，本地失败不拖垮 WebView 入口 |
| 关网关 | 关本地监听 | 停主代理 | `stop()` 先 `stopLocal()` |

## NOT_RUN 清单（不假装已通）

- iOS 订阅导入/自动更新、节点测速/failover、规则保存自动生效：代码在
  `GatewayB2.swift`/`GatewayB2View.swift`，真机与真实订阅账号 NOT_RUN。
- iOS 节点出站（shoes 内核 SOCKS）：CI 编译/单测证据不等于真机出口，
  真实节点出口 IP NOT_RUN。
- iOS TUN：App 内形态，无系统级 TUN（与安卓 TUN 全局不同，平台限制），
  未实现、未宣称。
- WKWebView 出口：`proxyConfigurations` 接线与加载门在代码层，
  四腿真机流量覆盖 NOT_RUN。
- 本地固定端口同机其他 App 可达性、后台存活：真机 NOT_RUN；
  iOS 后台挂起时监听不保证存活，诊断不宣称常驻。
