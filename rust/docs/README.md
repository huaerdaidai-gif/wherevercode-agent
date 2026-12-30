# WhereverCode Rust Lab — 文档索引

> **2026-12-31 owner批准拉回**：workspace已拉回主仓`rust/`（源rust-lab main `0c681ca5`）。真机验收仍NOT_RUN、双跑未开始；下文拉回门为历史口径，真机/双跑门在接壳前继续有效。

本目录是 rust-lab 沙盒的架构、API、迁移与完成度核账文档。

**历史默认门：未 100% 不拉回；2026-12-31 owner豁免批准本次提前拉回，不代表100%门满足，真机与双跑门仍未通过。** 本仓全部 crate 只留在
`huaerdaidai-gif/wherevercode-rust-lab` 开发验证；在
[剩余清单与百分比依据](remaining-checklist.md) 的 100% 口径全部达成、
并经外部审查 APPROVE 与 owner 批准之前，不把任何 crate 拉回主仓
`wherevercode-agent`，不与主仓代码混编，不出包、不部署、不上真机冒充交付。

| 文档 | 内容 |
|---|---|
| [architecture.md](architecture.md) | 分层、9 个产品 crate 的职责与依赖图、纯逻辑边界、运行时缺口 |
| [api.md](api.md) | 各 crate 公开 API 面、错误模型、FFI 面、兼容与版本规则 |
| [migration-and-pullback.md](migration-and-pullback.md) | 迁移原则、拉回前置门、拉回顺序、双跑与回滚 |
| [dependency-audit.md](dependency-audit.md) | syn 双版本去重：serde 家族锁文件钉版、CI --locked 与取舍 |
| [rustsec-audit.md](rustsec-audit.md) | RustSec 已知漏洞审计门、ignore 策略与诚实边界 |
| [unsafe-dependency-audit.md](unsafe-dependency-audit.md) | unsafe 禁令与直接依赖白名单审计 |
| [remaining-checklist.md](remaining-checklist.md) | 全口径剩余清单、百分比权重与依据、快照基线 |

核账快照基线：rust `main`
`19ee996cb8b400b07e88b1de8ef629e153f3577d`（2026-12-29）。
快照之后合入 main 的变更不在本轮核账内，引用百分比时必须连同基线一起引用。
真机验证：**NOT_RUN**。未出包。
