# 原生 Hand 完整规范 v8（一次性写全，2026-12-16）

## 帧与中继
4 字节大端长度（含 kind）+kind+body；REGISTER=1 REGISTERED=2 DATA=3 PING=4 PONG=5 ERROR=6 CHALLENGE=7 PROOF=8；上限 4MiB+1KiB，REGISTER≤4096，非法长度断开。nonce 32B 随机单连接一次性，proof=hex(HMAC-SHA256(secret,nonce|role|device|target))，compare_digest。session 8B 服务端随机，重注册顶旧连接，generation 防迟到污染。心跳 25s，75s 无 PONG 重连，退避 1/2/4/8/16/30。

## 密封与密钥
AES-256-GCM，12B 随机 nonce 前置 tag 后置；会话密钥 X25519+HKDF-SHA256，salt=SHA-256(两公钥排序拼接)，info=wherevercode-cross-device/v1；方向密钥 info 加 /h2c（hand→control）/c2h（新设计双端同批）；GCM 按方向密钥计明文字节与次数，加密前同锁原子预留额度，上限 2^36B 或 2^32 次先到轮换，轮换未确认 fail closed，崩溃重启新 session 新密钥计数不回退。AAD 长度前缀 session|device|direction|version|seq，字段取自登记与会话，未知版本拒绝。重放每会话每方向单调序号，检查推进同锁原子，最大前跳 1024，乱序窗口 64，重复倒退拒绝。凭证 MAC：signingKey 二次 HKDF（info=wherevercode-credential-signing/v1），mac_key=SHA-256(signingKey)，覆盖 canonical 全信封，v1 拒绝，校验序签名→过期→撤销→绑定。

## 握手与配对
transcript：hello 密封含双方 device_id、公钥指纹、session_id、版本、角色、32B 挑战，双方互验，旧 session 拒绝，失败销毁。配对码 6 位 5 分钟一次性，每挑战 5 次失败作废，设备+地址冷却 10 分钟落盘，挑战创建机主维度每小时 10 次，新挑战不重置额度。登记原子写 0600，冲突拒绝，重配对吊销旧钥旧会话。无前向保密披露。

## 撤销与轮换
撤销先失效设备与全部会话再清理，待执行命令执行前复查撤销，线性化：撤销与执行同锁，撤销先胜命令不执行。双密钥窗口 7 天自服务端切换起算，离线不延长，到期拒绝，服务端记录防回滚，单设备紧急吊销即断。

## 存储与备份
令牌 Keystore，迁移阶段落盘幂等，切换前不删唯一凭证。backup_rules.xml 已写（排除 hand_host prefs、journal、paired_clients、server_key、pair_code），muse2 附备份验证证据。用户停止落盘，重启不自动拉起。回滚=回退旧 APK 重新配对，正式包无 Chaquopy。

## 证据
golden vectors 文件 native-hand-golden-vectors.json（proof/frame/salt 样例），全组 muse4 三端执行。验收：逐帧一致、错签重放拒绝、真机配对、熄屏 90 分钟（已实测 125 分钟）、切网恢复、杀进程、限流、迁移中断、撤销竞态、回滚实测。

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
