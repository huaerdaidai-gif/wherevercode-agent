# SPEC 与现实现一致性矩阵（2026-12-16 终版交叉对比）
| GPT P0 | 状态 |
|---|---|
| 方向密钥/AAD | 代码落地，主链路解密接入，加密回包 v2 接入 |
| 重放 | ReplayGuard 接入主链路 |
| transcript | 函数落地，hello transcript_hash 接入 |
| 配对限流 | 阈值写死，代码部分 |
| 撤销线性化 | RevocationGuard 落地 |
| 三端 vectors | Python 全组，Kotlin/Swift 代码落地，执行 muse4 |
| 迁移回滚 | 状态机文档，代码 muse2 |
| 熄屏证据 | 181 分钟 health，真实任务未验 |
| backup | allowBackup=false 策略A |
| 分工 | 文件级 muse1-4 |
