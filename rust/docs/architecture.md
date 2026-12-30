# 架构

快照基线：rust `main` `19ee996cb8b400b07e88b1de8ef629e153f3577d`
（2026-12-29）。未 100% 不拉回，见
[migration-and-pullback.md](migration-and-pullback.md)。

## 原则

能 Rust 全 Rust，壳只留系统强制层：一个 Rust core 供 Android / iOS /
桌面共用业务规则；SwiftUI / Compose 等壳只做 UI、权限、通知、WebView、
无障碍、Keychain/Keystore 与生命周期；WebSeat DOM 脚本保持 JavaScript。
开源、自部署、用户掌控；API key 只作用户自愿开启的兜底，不是主路线。

## 分层

```
┌─────────────────────────────────────────────────┐
│ 壳（薄，系统强制层）                             │
│  Android Compose · iOS SwiftUI · 桌面            │
│  UI / 权限 / 通知 / WebView / 无障碍 / 密钥保管  │
├─────────────────────────────────────────────────┤
│ wc-bindings（UniFFI FFI 边界）                   │
├─────────────────────────────────────────────────┤
│ Rust 纯逻辑层（本仓现状的主体）                  │
│  wc-task-core · wc-task-server · wc-channel     │
│  wc-audit · wc-hand · wc-storage                │
│  wc-gateway · wc-protocol                       │
├─────────────────────────────────────────────────┤
│ 运行时宿主层（尚未建成）                         │
│  网络传输 / 持久化 / 异步调度 / 设备执行器        │
│  MCP·ACP 适配 / 频道信令传输 / 网关真实出站      │
└─────────────────────────────────────────────────┘
```

现状判断：纯逻辑层已成形，运行时宿主层基本空白。现有 crate 普遍
「无 IO、无时钟、无网络」——时间戳、持久化、传输都由调用方注入。
这是刻意的沙盒阶段形态（可确定性测试），但也意味着离可运行产品
还差整层宿主，核账时不得把纯逻辑完成度当成产品完成度。

## Crate 清单（9 个产品 crate + 1 个测试 crate）

| Crate | 职责 | 依赖 | 形态 |
|---|---|---|---|
| `wc-task-core` | 任务状态机：`contracts/transitions.json` 转移表与校验 | 无 | 纯函数，无 IO |
| `wc-task-server` | 派单/领单/审查服务层：租约、fencing、幂等、内存台账 | `wc-task-core` | 内存服务，无网络无持久化 |
| `wc-channel` | 频道实时信令类型：mention/wake/presence、去重、序号、成员校验 | 无 | 纯类型+校验，无 IO |
| `wc-audit` | 追加式审计哈希链：条目、校验、检查点、WCA1 编解码 | 无 | 纯类型，无 IO；FNV-1a 非密码学 |
| `wc-hand` | 设备执行决策核：命令校验、审批门、急停闩，审计落账 | `wc-audit` | 决策核，执行器由壳注入，无设备 IO |
| `wc-storage` | 本地存储抽象：`Store` trait、内存与原子文件实现 | 无 | 唯一带真实文件 IO 的 crate |
| `wc-gateway` | 出站网关规则引擎：路由决策、订阅节点选择/故障转移、配置校验 | 无 | 纯决策，无网络 IO |
| `wc-protocol` | Agent 线协议：帧编解码（magic+版本+类型+长度+payload+CRC32） | 无 | 纯编解码 |
| `wc-bindings` | UniFFI FFI 边界：句柄生命周期、稳定错误码、任务状态校验 | `uniffi` 0.28、`wc-task-core` | cdylib/staticlib/rlib，未接壳 |
| `wc-integration-tests` | 跨 crate 集成测试（`publish = false`，无生产 API） | 8 个 crate（不含 `wc-gateway`） | 仅测试 |

依赖图刻意稀疏：除 `wc-task-server → wc-task-core`、
`wc-hand → wc-audit`、`wc-bindings → wc-task-core` 外无横向依赖。
好处是各 crate 可独立审查与拉回；代价是 crate 间真实接线
（如 task-server 落 `wc-storage` 持久化、channel 信令走
`wc-protocol` 传输、hand 审计持久化、gateway 决策接真实出站）
全部尚未发生，只在集成测试里做过有限组合验证，且 `wc-gateway`
尚未进入集成测试依赖。

## 模块化现状

- 每个 crate 已按域拆模块（`lib.rs` 只做 crate 文档、模块声明与
  `pub use` 重导出），公开路径不随内部拆分变化。
- 例外：`wc-task-server` 的 `service.rs` / `types.rs` / `review.rs`
  仍是 700–900 行级大文件，是模块化剩余项的第一位。
- workspace 统一 `version` / `edition` / `license` / `rust-version`
  （1.87）与 `[workspace.lints]`（`unsafe_code = "forbid"`）；
  共享依赖走 `[workspace.dependencies]`。
- 除 `wc-bindings` 的 `uniffi`（及可选 `camino`）外零第三方依赖；
  无 async 运行时、无 serde、无网络/DB 库——运行时选型尚未开始。

## 契约

- `contracts/spec.md` 与 `contracts/transitions.json` 复制自主仓
  `contracts/task-dispatch/`，SHA-256 记在
  `contracts/CONTRACT_HASHES.txt`；主仓契约变更时必须同步副本与哈希，
  否则状态机与生产语义会静默漂移。
- 线格式以金标向量锁定：`wc-protocol` 帧格式与 `wc-audit` WCA1
  序列化各有 golden 测试；其余 crate 无金标（见剩余清单）。

## CI 与构建

- `.github/workflows/rust.yml`：Linux / macOS / Windows 三平台跑
  `cargo fmt --check`、`cargo test --workspace`、
  `cargo clippy --all-targets -- -D warnings`、
  `RUSTDOCFLAGS="-D warnings" cargo doc --workspace --no-deps`。
- `.github/workflows/build-ios.yml` 只构建 `WhereverCodeWorker`
  测试 App 的未签名 IPA，**不构建 Rust 库、不链接 wc-bindings**，
  不能作为 iOS Rust 交叉编译证据。
- 无 Android / iOS Rust target 的交叉编译 CI，无发布工件流水线。

## 安全边界

- 全 workspace `unsafe_code = "forbid"`；FFI 面的 unsafe 只存在于
  UniFFI 生成代码内部，不在本仓手写代码中。
- `wc-audit` 的 FNV-1a 哈希链只防意外损坏与朴素篡改，攻击者可重算
  整链；对抗性防篡改需在其上加带密钥哈希或签名，未做。
- `wc-hand` 审批门规则：自家 App 内动作直行；他 App 危险动作与
  打开他 App 必须用户确认；密码字段永不采集填充；急停闩 fail-closed，
  审计失败即动作失败。
- 公开仓只放公开材料：无令牌、无私有频道数据、无设备配置。
