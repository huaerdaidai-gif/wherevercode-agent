# 原生 Hand 完整规范 v8（一次性写全，2026-12-16）

## 帧与中继
4 字节大端长度（含 kind）+kind+body；REGISTER=1 REGISTERED=2 DATA=3 PING=4 PONG=5 ERROR=6 CHALLENGE=7 PROOF=8；canonical 帧长上限 4 MiB = 4,194,304 bytes（长度含 kind、不含四字节长度前缀；4,194,304 允许、4,194,305 拒绝，见文末 F1 定版），REGISTER≤4096，非法长度断开。nonce 32B 随机单连接一次性，proof=hex(HMAC-SHA256(secret,nonce|role|device|target))，compare_digest。session_id 16B 服务端随机（v2，见文末更正定版），重注册顶旧连接，generation 防迟到污染。心跳 25s，75s 无 PONG 重连，退避 1/2/4/8/16/30。

## 密封与密钥
AES-256-GCM，12B 随机 nonce 前置 tag 后置；会话密钥 X25519+HKDF-SHA256，salt=SHA-256(两公钥排序拼接)，info=wherevercode-cross-device/v1；v2 方向密钥由 connection_key 派生（info=wherevercode-hand-connection/v2/h2c|c2h，见文末更正定版 KDF）；GCM 按方向密钥计明文字节与次数，加密前同锁原子预留额度，上限 2^36B 或 2^32 次先到轮换，轮换未确认 fail closed，崩溃重启新 session 新密钥计数不回退。v2 AAD 长度前缀 session_id|sender_device_id|direction|"2"|seq（device 一律发送方），v2 帧带 9B 明文帧头 [version=2][seq 8B BE]，未知版本拒绝。重放每会话每方向单调序号，检查推进同锁原子，最大前跳 1024，重复倒退拒绝（vectors 中 replay 仅为独立模型验证，不构成生产防重放证据）。凭证 MAC：signingKey 二次 HKDF（info=wherevercode-credential-signing/v1），mac_key=SHA-256(signingKey)，覆盖 canonical 全信封，v1 拒绝，校验序签名→过期→撤销→绑定。

## 握手与配对
transcript：LP(hand_device_id)|LP(client_device_id)|LP(SHA256(hand_pub))|LP(SHA256(client_pub))|LP(session_id 16B)|LP("1")|LP("hand")|LP(challenge 32B)，transcript_hash=hex(SHA256(transcript)) 双方互验，旧 session 拒绝，失败销毁（公式见文末更正定版）。配对码 6 位 5 分钟一次性，每挑战 5 次失败作废，设备+地址冷却 10 分钟落盘，挑战创建机主维度每小时 10 次，新挑战不重置额度。登记原子写 0600，冲突拒绝，重配对吊销旧钥旧会话。无前向保密披露。

## 撤销与轮换
撤销先失效设备与全部会话再清理，待执行命令执行前复查撤销，线性化：撤销与执行同锁，撤销先胜命令不执行。双密钥窗口 7 天自服务端切换起算，离线不延长，到期拒绝，服务端记录防回滚，单设备紧急吊销即断。

## 存储与备份
令牌 Keystore，迁移阶段落盘幂等，切换前不删唯一凭证。backup_rules.xml 已写（排除 hand_host prefs、journal、paired_clients、server_key、pair_code），muse2 附备份验证证据。用户停止落盘，重启不自动拉起。回滚=回退旧 APK 重新配对，正式包无 Chaquopy。

## 证据
golden vectors 文件 docs/native-hand/golden-vectors.json（含 seal_v2_corrected 组与 frame_limit 边界），三端内嵌值须与该共享 JSON 逐项一致，Python 脚本实际读取相邻 JSON 交叉验证，全组 muse4 三端执行。验收：逐帧一致、错签重放拒绝、真机配对、熄屏 90 分钟（已实测 125 分钟）、切网恢复、杀进程、限流、迁移中断、撤销竞态、回滚实测。

## 分工
muse1 中继编解码，muse2 鉴权 Keystore backup_rules，muse3 运行时 health，muse4 vectors 与独立验证。协议冻结先行，文件所有权分开。

## 原生薄壳模块划分（文件级）
- android/.../core/hand/RelayClient.kt：帧编解码、HMAC 证明、心跳重连（muse1）
- android/.../core/hand/SealedCodec.kt：方向密钥、AAD、重放（muse1）
- android/.../core/hand/PairingAuth.kt：配对码、限流、登记（muse2）
- android/.../core/hand/KeystoreTokens.kt：令牌迁移幂等（muse2）
- android/.../core/hand/HandRuntime.kt：前台服务、WakeLock、health（muse3）
- android/.../core/hand/HandDiagnostics.kt：状态行、错误全显（muse3）
- 测试与 vectors：muse4，不改实现凑绿
## 迁移与回滚
迁移：旧令牌读入 Keystore 落盘确认后才删旧文件，中断重启幂等续跑。回滚：回退旧 APK 重新配对，双密钥窗口 7 天。包体积基线：306 APK 32,308,716 字节，摘 Chaquopy 后对比上报。iOS 薄壳：Swift 同协议，前台主机，模块与安卓一一对应。

## 降级与迁移状态机（补）
降级：双密钥窗口内允许 v1，窗口外拒绝 v1；协商字段缺失按 v1 处理仅限窗口内。迁移状态机：pending→keystore_written→confirmed→old_deleted，每步落盘阶段标识，重启按阶段续跑，Keystore 异常停在当前阶段报错不删旧文件。撤销防回滚：服务端撤销记录优先于本地恢复状态。

## 密封 v2 更正定版（2026-12-16，唯一约定，覆盖上文冲突处）

依据频道更正定版（21:08）与开工批准（21:14）；此前 AAD device=接收方、无帧头、确定性 sessionId 的写法全部作废。字节级约定如下，三端（Python/Kotlin/Swift）必须逐字节一致，vectors 见 golden-vectors.json 的 `seal_v2_corrected` 组。

### 握手顺序与协商
1. 客户端每连接用 CSPRNG 生成 32B challenge（不缓存复用），建立连接后先发 hello：`seal_version=2`、`challenge_b64`（32B）、`device_id`、`public_key_b64`。
2. 服务端生成 16B 随机 session_id（CSPRNG，连接级），hello 回包带 `seal_version=2`、`session_id_b64`、`transcript_hash`、服务端 `device_id` 与 `public_key_b64`。禁止用双公钥确定性派生 sessionId。
3. 客户端验证：回包 seal_version 必须为 2、session_id 必须为 16B、服务端公钥与配对记录一致、transcript_hash 与本地按下面公式复算一致；任一不符拒绝连接。验证通过后才派生连接/方向密钥、建 SealedCodec、加密发送。普通调用、管理调用、WS token、配对确认、错误回包等所有密封路径都走同一约定。
4. v2 hello 缺 32B challenge 或 seal_version 不是 1/2：服务端拒绝连接，绝不静默降级 v1。v2 帧认证失败绝不回退 v1 尝试；v2 客户端永不接受 v1 响应。

### transcript
`transcript = LP(hand_device_id) | LP(client_device_id) | LP(SHA256(hand_pub)) | LP(SHA256(client_pub)) | LP(session_id) | LP("1") | LP("hand") | LP(challenge)`，其中 LP(x)=2B 大端长度前缀+x；"1" 是协议 VERSION（与 seal_version=2 不同，seal 版本由下面 KDF info 与 AAD 绑定）。`transcript_hash = hex(SHA256(transcript))`。

### KDF（跨连接密钥隔离）
- 会话密钥（不变）：X25519 共享秘密（全零拒绝）→ HKDF-SHA256，salt=SHA256(两公钥排序拼接)，info=`wherevercode-cross-device/v1`，L=32。
- 连接密钥：HKDF-SHA256，ikm=会话密钥，salt=SHA256(session_id | transcript)，info=`wherevercode-hand-connection/v2`，L=32。session_id 与 transcript 必须参与派生：同设备重连必换连接密钥，旧连接帧在新连接下 AEAD 必然失败，GCM 额度不能靠换 session 重置同一把密钥的计数。
- 方向密钥：HKDF-SHA256，ikm=连接密钥，info=`wherevercode-hand-connection/v2/c2h` 或 `.../h2c`，salt=SHA256(info)，L=32。c2h=App→Hand，h2c=Hand→App。

### 帧格式与 AAD
- v2 帧 = 9B 明文帧头 `[version=2:1B][seq:8B 大端]` + 12B nonce + AES-256-GCM 密文 + 16B tag。version 与 seq 同时进 AAD；帧头 seq 必须与解密后信封 seq 一致，不一致拒绝；version!=2 拒绝且不回退 v1。
- AAD = `LP(session_id) | LP(sender_device_id) | LP(direction) | LP("2") | LP(seq 十进制字符串)`。device 一律发送方：c2h=App device_id，h2c=Hand device_id（Python outbound=self.device_id、inbound=client_id；Android/Swift outbound=own、inbound=peer）。
- nonce：12B CSPRNG 随机，每帧新生成，不由 seq 构造（防同 seq 重封时 nonce 复用）；唯一性靠每连接新方向密钥 + 额度上限（随机 nonce 调用次数上限 2^32，明文字节上限 2^36，先到者 fail closed 强制重握手换密钥）。额度按真实方向密钥计（服务端以 SHA256(方向密钥) 为计数键），加密前同锁原子预留。
- seq：每连接每方向从 1 起单调递增（当前主链路每连接一帧请求 seq=1，回包 seq=请求 seq+1 起递增）。接收端维护每 session+方向已见最大 seq，拒绝 seq<=已见最大值（不接受乱序），最大前跳 1024；检查推进在 AEAD 通过后、任何副作用前同锁原子完成，未认证帧不烧序号。

### v1 兼容策略（明确隔离）
- 仅当 hello 未声明 seal_version 或声明为 1 时才进入 v1 路径（旧帧格式 nonce+ct+tag、会话密钥直封、无 AAD），且受服务端显式开关 `WHEREVERCODE_HAND_ALLOW_V1` 控制（默认开=双密钥窗口内；窗口到期运营置 0 后旧客户端一律拒绝）。
- 声明 v2 的连接永不降级：协商失败、challenge 缺失、帧认证失败都直接拒绝，不尝试 v1。v1 路径不产生 v2 帧，v2 路径不接受 v1 帧。

### F1 帧上限裁定（2026-12-16 定版，覆盖上文冲突处）

- canonical max frame length 统一为 **4 MiB = 4,194,304 bytes**。长度字段计 kind 字节，不计四字节长度前缀。边界：length=4,194,304 允许；length=4,194,305 拒绝（非法长度断开）。
- 理由：hand_server.py 实际硬上限为 4 MiB，端到端上限取所有解析端共同可接受的最小值，不能让 relay 接受而 hand parser 拒绝。旧 SPEC/relay 的 4MiB+1KiB（4,195,328）口径作废，不得再作为有效上限。
- 向量：golden-vectors.json `frame_limit` 组与 `negative.oversize_frame_len_hex=00400001`（4,194,305）；三端 vectors 断言 4,194,304 允许、4,194,305 拒绝。
- 实现状态（如实记录，非规范例外）：本分支 relay 生产常量仍为 4*1024*1024+1024（RelayClient.kt、RelayTransport.kt、relay_server.py），与本裁定不一致；本测试任务不擅自改生产实现，relay 常量统一须另开实现任务落实。在该任务完成前，不得声称 relay 已统一到 4 MiB。
