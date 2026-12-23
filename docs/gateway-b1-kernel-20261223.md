# 网关阶段 B1 内核验证（无密钥部分）

任务 `e087ac1fed1c45a993ac78ee8c42bf06`，分支
`feat/gateway-b1-kernel-20261223`，基线 main
`b12ae3e929b82aa4f7b8c31c20667a8294c81e8a`。
不合 main、不部署、不发版。真机 NOT_RUN。

## 阻塞（首报已落 report_progress）

节点参数未收到。VLESS+REALITY 出站需要主席位/Funk 经安全渠道提供：
server、port、UUID、REALITY public key、short id、SNI、flow
（预期 `xtls-rprx-vision`）。本单不自编节点、不写任何密钥进
Git/聊天/日志；参数到后存 Keystore/Keychain（宿主 App 侧）。
因此出口 IP / 节点域名走向实测 **NOT_RUN**，等参数。

## leaf / shoes 选型（2026-12-23 查公开 README）

| 项 | leaf (eycorsican/leaf) | shoes (cfal/shoes) |
|---|---|---|
| 语言/形态 | Rust，CLI + C ABI 库 + 插件 crate | Rust，多协议代理服务器，预编译 Linux/macOS 二进制 |
| 许可证 | Apache-2.0 | MIT（Unix WireGuard 构建含 MPL-2.0 GotaTun，须保留 notices；本阶段不用 WireGuard） |
| VLESS 出站 | ✅（outbound only） | ✅ |
| REALITY 出站 | ✅ Xray Reality（outbound only） | ✅ XTLS Reality（hybrid X25519MLKEM768、ML-DSA-65 可选） |
| Vision `xtls-rprx-vision` | ⚠️ README 协议表未明示 Vision，兼容性未证 | ✅ README 明示 XTLS Vision (for VLESS)，且有与 Xray 的 Vision 互通测试矩阵 |
| HTTP 入站 | ✅ | ✅（HTTP/HTTPS、mixed） |
| protect(fd) 嵌入 | C ABI 存在，但 protect 回调面未核实 | 服务器形态，嵌入/protect 回调面未核实 |

结论：**先验 shoes**（Vision 明示 + MIT）；leaf 的 Vision 兼容是
未证风险，若 shoes 嵌入/protect 不通再验 leaf；两者都不通则
证据化后退 Xray-core（MPL-2.0）方案报主席位。不链接 GPL sing-box。
选型证据为公开 README 级别，**未实际运行任一内核**（无节点参数），
Vision 实际兼容 NOT_RUN。

## 本单交付（无密钥内核）

`server/gateway_b1.py`（Python 标准库，桌面 CLI）：

- HTTP CONNECT 入站（loopback），407 `Proxy-Authenticate: Basic`
  认证，口令只经环境变量注入、不进 argv/日志；非 CONNECT 405。
- 路由 `RoutePolicy.decide`：回环 / `100.64.0.0/10` / `10.0.0.0/8` /
  `*.ts.net` / 平台域名（`*.cococolo.xyz`）→ bypass 直连；
  豆包域名（`doubao.com`/`doubao.cn` 及子域）→ doubao-direct；
  其余 → node。**不 addDirect**：node 上游不可用时 502
  fail-closed，永不静默直连。
- 可替换上游接口 `Upstream.dial(host, port, protect)`：
  `DirectUpstream`（系统出口）、`Socks5Upstream`（连本地
  leaf/shoes/Xray 的 SOCKS5 入站，目的地以 ATYP=domain 原样
  传递，DNS 交远端解析、不本地钉 IP）、`NodeUpstream`
  （参数未到占位，抛 `NodeParamsMissing`）。
- `protect(fd)` 回调：每个出站 socket connect 前调用，
  桌面默认 no-op，安卓 VpnService 宿主后续注入。

`server/test_gateway_b1.py`：10 例单测（路由表、407 缺失/错误
认证、bypass 隧道+protect 调用、node 无参数 502 fail-closed、
非 CONNECT 拒绝、SOCKS5 域名透传、NodeUpstream 抛错）。

## 桌面实测日志（2026-12-23，本机）

```
$ python3 server/gateway_b1.py route-check 127.0.0.1 100.64.1.2 10.0.0.5 box.ts.net v5.cococolo.xyz www.doubao.com example.com chatgpt.com
127.0.0.1 -> bypass
100.64.1.2 -> bypass
10.0.0.5 -> bypass
box.ts.net -> bypass
v5.cococolo.xyz -> bypass
www.doubao.com -> doubao-direct
example.com -> node
chatgpt.com -> node

no-auth example.com:443 -> HTTP/1.1 407 Proxy Authentication Required
auth example.com:443 (node, no params) -> HTTP/1.1 502 Bad Gateway
auth www.doubao.com:443 (doubao-direct) -> HTTP/1.1 200 Connection Established
gateway-b1 listening 127.0.0.1:18080
407 CONNECT example.com:443 reason=auth
502 CONNECT example.com:443 route=node upstream=node reason=NodeParamsMissing: node parameters not supplied (secure channel only); refusing to fall back to direct
CONNECT www.doubao.com:443 route=doubao-direct upstream=direct ok

$ python3 -m unittest test_gateway_b1 -v   # in server/
Ran 10 tests in 0.009s
OK
```

## 未验项（NOT_RUN）

- VLESS+REALITY 节点出站、出口 IP、节点域名走向：NOT_RUN（无参数）。
- leaf/shoes 任一内核实际运行与 Vision 兼容：NOT_RUN。
- protect(fd) 在安卓 VpnService 真机：NOT_RUN（本阶段不做 TUN）。
- 两最小网页腿钩子（安卓 onReceivedHttpAuthRequest、iOS 数据仓
  设代理）：本单未动，后续单。
- 真机（小米 12 / iPhone）：NOT_RUN。
