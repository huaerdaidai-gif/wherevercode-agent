# wc-audit

追加式审计日志哈希链：纯类型 + 校验，无真实 IO，零依赖。
License: Apache-2.0。

## 用法

```rust
use wc_audit::AuditLog;

let mut log = AuditLog::new();
log.append(1_700_000_000_000, "alice", "login", "from 10.0.0.1");
log.append(1_700_000_001_000, "alice", "arm", "raw control");

assert_eq!(log.len(), 2);
assert_eq!(log.entries()[1].prev_hash(), log.entries()[0].hash());
assert_eq!(log.verify(), Ok(()));
```

从存储恢复时，用 `AuditEntry::from_parts(...)` 重建条目、
`AuditLog::from_entries(...)` 组链，再 `verify()` 全链校验；
校验失败返回 `Err(seq)`，`seq` 为首个坏条目的期望序号。

## 设计

- `AuditEntry` 字段：`seq` / `at` / `actor` / `action` / `detail` /
  `prev_hash` / `hash`，全部私有，只读访问器同名。
- `seq` 从 0 起单调递增（等于链中位置）；`at` 由调用方提供
  （如 Unix 毫秒），本 crate 不读时钟、不校验 `at` 单调性。
- 首条 `prev_hash = GENESIS_PREV_HASH = 0`；`append` 自动链
  `prev_hash` 并计算 `hash`。
- 哈希选型：**FNV-1a 64 位**，自实现、零依赖。规范字节布局依次为
  `seq`、`at`、`prev_hash` 的 u64 小端字节，随后 `actor`、`action`、
  `detail` 各自的 u64 小端字节长度 + UTF-8 字节；长度前缀保证字段
  边界无歧义（`actor="ab", action="c"` 与 `actor="a", action="bc"`
  哈希不同）。
- `verify()` 逐条校验 `seq` 等于位置、`prev_hash` 等于上一条
  `hash`、`hash` 可由字段重算，返回首个坏 `seq`。

## 边界

FNV-1a 不是密码学哈希：本链能检出意外损坏与朴素篡改，但能改写
条目的攻击者也能重算整链。需要对抗性防篡改时，应在其上叠加带
密钥哈希或签名。持久化（落盘格式、追加写、截断恢复）由调用方负责，
本 crate 不做 IO。

## 测试

```sh
cargo test -p wc-audit
```

覆盖空链、追加链 `prev_hash`/`hash` 衔接、序号单调、篡改
`detail`/`actor`/`at`/`prev_hash`/`hash`/`seq` 检出、首个坏
`seq` 报告、字段边界无歧义、存储恢复后校验。
