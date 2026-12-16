# 原生 Hand 重构方案（分工版）

## 目标
安卓 App 内嵌 Hand 从 Chaquopy Python 改原生 Kotlin 薄壳，摘 Python 运行时；iOS Swift 同协议前台主机。协议不变，外部设备 Python Hand 保留。

## 第一阶段：原生薄壳
- RelayClient.kt 中继帧/HMAC/心跳重连
- SealedCodec.kt 方向密钥/AAD/重放
- PairingAuth.kt 配对码/限流/登记
- KeystoreTokens.kt 令牌迁移幂等
- HandRuntime.kt 前台服务/WakeLock/health
- HandDiagnostics.kt 状态行/错误全显

## 第二阶段：原生 ACP 托管（另批）
CLI 进程托管、流式输出、权限门。

## 分工
- muse1：RelayClient + SealedCodec（协议冻结先行）
- muse2：PairingAuth + KeystoreTokens + backup_rules 验证
- muse3：HandRuntime + HandDiagnostics
- muse4：golden vectors 三端执行 + 竞态测试，不改实现凑绿
- Muse：协调、真机验收、合并出包（Funk 批准后）

## 验收
逐帧一致、错签重放拒绝、真机配对、熄屏 90 分钟、切网恢复、杀进程自恢复、Keystore 无明文、包体积对比 306 基线 32,308,716 字节、版本可追溯。CI 绿不等于真机过。

## 迁移回滚
旧令牌入 Keystore 确认后删旧文件，阶段落盘幂等；回滚回退旧 APK 重新配对，双密钥窗口 7 天。

## 按 GPT 十轮审查整改
- 方向密钥 h2c/c2h 隔离、AAD 含序号、重放同锁原子最大前跳1024
- 握手 transcript 双方互验、旧 session 拒绝、降级窗口外拒 v1
- 配对限流：每挑战5次作废、冷却10分钟、挑战创建每小时10次
- 撤销线性化同锁、待执行复查
- GCM 额度原子预留、轮换 fail closed
- backup 策略A完全禁止、规则双保险
- vectors 全组含负向、三端执行 muse4
- 熄屏证据原始日志、真实任务单独验

## 派单门槛整改（GPT 近20轮）
1. 字节级协议冻结：帧/HMAC/X25519/HKDF/方向密钥/transcript/AAD/GCM/协商/重放/轮换/撤销/迁移/负向，vectors 全组。
2. 主链路调用图：hello transcript_hash+seal_version、解密 open_sealed_any、回包 seal_v2、ReplayGuard、RevocationGuard 均已接入源码。
3. 原子边界：单连接 generation、撤销同锁、重放同锁。
4. 迁移状态机 pending→keystore_written→confirmed→old_deleted，故障注入 muse2。
5. Kotlin DeviceKeys.kt / Swift HandClient.swift 对应实现已落地，三端 vectors muse4 独立复算，禁止改生产实现。
6. 验收矩阵：熄屏证据规范、切网重连去重、杀进程恢复、畸形帧、资源耗尽、撤销竞态、包体积同口径基线。
