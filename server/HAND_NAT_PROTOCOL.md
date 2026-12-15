# Hand NAT 打洞协议（WCN1）

目标：App 与 Hand 不在同一局域网/Tailnet 时，优先 UDP 打洞直连，
失败走中继转发。加密边界不变：帧内仍是原有 hello + X25519/AES-256-GCM
密封信封；UDP 层只做可靠字节流，不新增明文秘密。中继只能看到
hello（与 TCP 路径同等暴露）与密封帧，打不开信封。

## UDP 可靠流包（WCN1）

固定头 26 字节，大端：
- magic 4B `WCN1`
- version 1B = 1
- type 1B：1 DATA / 2 ACK / 3 FIN / 4 PING / 5 PONG / 6 PROBE / 7 PROBE_ACK
- flags 2B（保留 0）
- session_id 8B（客户端随机生成，同一连接不变）
- seq 4B（DATA 字节流序号 = 该包首字节在流中的偏移；PROBE 时 0）
- ack 4B（累计确认：已连续收到的字节数；无数据时填当前累计值）
- payload_len 2B 后跟 payload（DATA ≤ 1100B；PROBE/PROBE_ACK payload = punch_id 原始字节）
- punch_id 统一定义（三端一致，Android/iOS/Python 同值）：16 字节随机数；
  信令 JSON 里 hex 编码为 32 字符，PROBE/PROBE_ACK payload 为 16 字节原始值。
  长度不符的 punch_request，Hand 不回 punch_accept、不登记预期 PROBE。

语义：发送端窗口 64 包，RTO 初始 300ms、超时重传未确认包、退避上限 2s；
接收端乱序缓存（上限 256 包），累计 ACK，每收 DATA 回 ACK；
FIN 表示发送端流结束，接收端读完缓存后 EOF；PING/PONG 保活（15s）。
字节流内容与 TCP 完全一致：4 字节大端长度 + 帧负载，hello 在前。

## STUN

RFC 5389 Binding Request（magic cookie 0x2112A442，随机 transaction id），
解析 XOR-MAPPED-ADDRESS（优先）/ MAPPED-ADDRESS 得反射候选 `ip:port`。
默认 STUN 服务器可配（Hand: 环境变量 `WHEREVERCODE_HAND_STUN`，
逗号分隔 host:port，空字符串禁用；App: 内置公共 STUN 清单，可失败跳过）。
STUN 只泄露本机公网映射地址给 STUN 服务器，不含身份与密钥。

## 中继（信令 + 转发兜底）

中继是 `hand_server.py relay --port <udp> --token <共享令牌>` 起的 UDP 服务。
信令为 UTF-8 JSON 数据报；转发为一行 JSON 头 + `\n` + 原始 WCN1 包。

- 注册：客户端发 `{"type":"register","device_id":…,"role":"hand|app"}`，
  中继回 `{"type":"challenge","nonce":hex}`，客户端回
  `{"type":"register_auth","device_id":…,"role":…,"proof":hex}`，
  proof = HMAC-SHA256(token, nonce_bytes + device_id_utf8)；
  中继回 `{"type":"registered","observed":"ip:port"}`。
  注册 30s 过期，客户端每 15s 重注册保活（同流程，challenge 可复用至过期）。
- 打洞请求：App 发 `{"type":"punch_request","from":app_id,"to":hand_id,
  "punch_id":hex32（16 字节）,"candidates":["ip:port",…]}`；中继转发给 Hand 并附
  `"observed":"ip:port"`（App 在中继看到的源地址）。Hand 回
  `{"type":"punch_accept","from":hand_id,"to":app_id,"punch_id":…,
  "candidates":[…]}`，中继转发给 App 并附 Hand observed。
- 双方收到对方候选后，立即向每个候选发 PROBE（payload=punch_id 字节），
  收到 PROBE 且 punch_id 与本端预期一致回 PROBE_ACK；收到 PROBE_ACK
  的候选即直连通道，后续 WCN1 DATA 走该地址。打洞窗口 5s。
- 转发兜底：直连失败时，App 把 WCN1 包以
  `{"type":"forward","from":app_id,"to":hand_id}\n<raw>` 发中继，
  中继按 device_id 注册表转发给 Hand；Hand 回包同理经中继。
  转发只认已注册 device_id，未注册/令牌错一律丢弃并限速。
- Hand 配置：`WHEREVERCODE_HAND_RELAY=host:port`、
  `WHEREVERCODE_HAND_RELAY_TOKEN=…`（或 state-dir 下 `nat.json`
  同名字段）。未配置中继时 Hand 只开 UDP 直连监听（局域网/已映射端口可用），
  hello 回包 `nat` 字段自报 `{udp_port, reflexive, candidates, relay}`，
  旧 App 忽略该字段。

## 连接顺序（App）

TCP 直连（现有）→ UDP 打洞直连（中继信令交换候选）→ 中继转发。
每级失败如实记录，不静默；密封/hello 失败不回落（对端已应答，
回落掩盖配对/鉴权错误，与 TCP 回落口径一致）。
