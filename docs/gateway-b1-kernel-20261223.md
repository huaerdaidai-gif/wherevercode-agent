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
选型证据先为公开 README 级别；其后 shoes 0.3.8 已在本机
实际运行并通过本地 VLESS+REALITY+Vision 串测（见文末
「本地节点实测」），leaf 未运行。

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

- 真实节点出站、真实出口 IP、节点域名走向：NOT_RUN
  （无真实参数，后续单独决策）。
- leaf 内核实际运行：NOT_RUN；shoes 本地 Vision 串测已跑
  （见文末），真实节点兼容仍 NOT_RUN。
- protect(fd) 在安卓 VpnService 真机：NOT_RUN（本阶段不做 TUN）。
- 两最小网页腿钩子（安卓 onReceivedHttpAuthRequest、iOS 数据仓
  设代理）：本单未动，后续单。
- 真机（小米 12 / iPhone）：NOT_RUN。

## 本地测试夹具（2026-12-23 23:48 主席位续报后补）

主席位 23:48 要求：等 github.com 网页审批期间先做不依赖审批与
真实节点参数的本地部分，逐项列明真卡项。本轮落地：

- `server/gateway_b1_fixture.py`：运行时生成 test-only 参数
  （新 UUID、纯标准库 X25519/REALITY 密钥对、随机 short id），
  渲染 Xray 格式服务端配置（VLESS 入站 + REALITY +
  `xtls-rprx-vision`）与客户端配置（回环 SOCKS5 入站 →
  VLESS+REALITY 出站到 127.0.0.1）。服务端可跑 Xray、客户端
  跑 shoes/leaf，正是 Vision 互通验证形态；shoes/leaf 客户端
  配置格式未核实前不臆造，拿到二进制与 schema 后再补渲染。
- 回环硬护栏：夹具配置只监听/只拨 127.0.0.1，非回环主机
  直接拒绝，生成参数不可能变生产节点。生成文件落调用方
  目录、模式 0600、带 test-only 标记；私钥不进 params.json、
  不进 Git/聊天/日志，CLI 只打印路径与端口。
- `server/test_gateway_b1_fixture.py` 8 例：RFC 7748 Alice
  向量、参数新鲜性/公私钥匹配、服务端/客户端配置形状、
  回环护栏拒公网主机、落盘 0600 且 params 无私钥、假
  SOCKS5 sidecar 全链路（CONNECT → route=node →
  Socks5Upstream 以 ATYP=domain 透传域名 → 本地 echo 回环，
  protect(fd) 在 node 拨号时触发）。

实测（本机，2026-12-23）：

```
$ python3 -m unittest test_gateway_b1 test_gateway_b1_fixture   # in server/
Ran 18 tests in 0.030s
OK
$ python3 gateway_b1_fixture.py --out /tmp/b1-fixture-out
fixture written (TEST-ONLY local fixture; never a production node)
  server 127.0.0.1:10443 socks 127.0.0.1:11080 flow=xtls-rprx-vision
# server.json/client.json/params.json 均 -rw-------，验后已删
```

### 本地节点实测（2026-12-24 CST，本机）

`server/gateway_b1_localtest.py --shoes <shoes-0.3.8>`：
运行时用 shoes 自生成 test-only UUID/REALITY 密钥对（临时
目录 0600、退出删除、不打印不落 Git），本机起 shoes
VLESS+REALITY+Vision 服务端（127.0.0.1:18443，dest 为本地
TLS 夹具 `localhost:18444` 自签 SNI 证书）+ shoes 客户端
（SOCKS5 127.0.0.1:11080 → REALITY 出站），网关 CONNECT
经 `Socks5Upstream` 串测。shoes 0.3.8 tarball sha256
`a964374ad1e6df2e15354ca9b239ee411560ed85b4a002e48877a00b5ce49128`
（下载校验一致；github.com 网页审批卡仍待 feng 批准，
本实测不依赖该审批、未重复触发审批）。

```
core: shoes 0.3.8
shoes check server.yaml: exit=0 Configuration valid
shoes check client.yaml: exit=0 Configuration valid
local node up: reality server 127.0.0.1:18443 vision=true, client socks 127.0.0.1:11080
no-auth -> HTTP/1.1 407 Proxy Authentication Required
auth <hostname>:18445 via local node -> HTTP/1.1 200 Connection Established
inner TLS: TLSv1.3 cipher=TLS_AES_256_GCM_SHA384 (self-signed local target, test-only)
inner HTTPS status: HTTP/1.1 200 OK
tunnel target saw source ip: 127.0.0.1 (local egress; real exit NOT_RUN)
protect(fd) calls: 1
LOCAL NODE TEST PASS
```

注：REALITY dest 必须是 hostname 形式（`127.0.0.1:端口`
被 shoes 拒 `REALITY requires a hostname destination`），
故 dest 用 `localhost:18444`；隧道目标用本机 hostname
（本机解析、非 bypass 名，网关按 node 路由，流量不出本机）。

### 仍卡项（逐项）

1. **github.com 网页审批卡**：仍待 feng 本人批准，主席位
   不能代批；本地部分已不依赖它推进，未重复触发审批。
2. **真实出口落点/出口 IP/真实节点 Vision 兼容**：
   NOT_RUN，后续单独决策，不挡 B1 本地验证 submit。
3. 真机 protect(fd)/TUN、两最小网页腿钩子：NOT_RUN，
   本阶段不做 TUN，钩子后续单。
