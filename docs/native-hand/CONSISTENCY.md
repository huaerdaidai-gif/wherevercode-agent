# SPEC 与现实现一致性矩阵（2026-12-16）
| 项 | 现实现 | SPEC v8 | 状态 |
|---|---|---|---|
| 帧/HMAC/session | relay_server.py | 同 | 一致 |
| AES-GCM/X25519/HKDF | hand_server.py | 同 | 一致 |
| 方向密钥 h2c/c2h | 无 | 新增 | 协议变更，muse1 实施 |
| AAD 结构化 | 无（None） | 新增 | 协议变更，muse1 实施 |
| transcript 互验 | hello 密封 | 扩展字段 | 协议变更，muse1 实施 |
| 重放序号 | seq 字段已有 | 状态机 | 部分，muse1 补 |
| 配对限流 | 码过期一次性锁定 | 阈值写死 | 部分，muse2 补 |
| 撤销线性化 | 删登记断会话 | 同锁复查 | 部分，muse2 补 |
| backup | allowBackup=false | 规则文件双保险 | 策略A完全禁止备份，规则保留防误开 |
| 熄屏 | 306 真机 153 分钟以上 health | 验收 90 分钟 | 已实测，真实任务未验 |
