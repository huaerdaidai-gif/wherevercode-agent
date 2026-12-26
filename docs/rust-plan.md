# Rust 核心迁移计划

状态：提案（规划文档，未实现）。分支：`wb/rust-core-migration-plan`。

## 目标
将 wherevercode-agent 的核心能力逐步迁移到 Rust，形成跨平台共享内核，同时保持现有 UI 与部署形态不变：核心逻辑走 Rust 静态库/FFI，薄原生壳负责平台集成，WebSeat 继续用 DOM + JS。

## 迁移范围

| 模块 | 现状 | 目标形态 |
|---|---|---|
| core | 各端（Android/iOS）逻辑重复，会话调度、工具编排分散 | Rust `core` crate：会话调度、工具编排、状态机，导出 C ABI |
| Hand | `hand/` 目录，协议与手势逻辑各端实现 | Rust `hand` crate：手势识别与决策，输出统一事件流 |
| server | `server/` + `server.json`，各端独立实现 | Rust `server` crate：本地网关/调度服务，复用 core/hand |
| protocol | 消息与通道格式散落在 contracts 与各端代码 | Rust `protocol` crate：serde 模型为唯一真源，生成 TS 类型给 WebSeat |
| audit | 审计日志各端自行实现（见 docs/CHANNEL_GOVERNANCE_AUDIT.md 等） | Rust `audit` crate：统一审计事件管道，落盘与上报 |

## 架构原则

- **薄原生壳**：Android（Kotlin + JNI）、iOS（Swift + C FFI）只保留 UI、平台权限、生命周期集成；业务逻辑一律下沉 Rust。
- **WebSeat 不动**：WebSeat 继续使用 DOM + JS，通过 protocol crate 生成的 TS 类型与 core 交互，不引入 wasm 依赖（首阶段）。
- **单一代码路径**：core/hand/protocol/audit 逻辑只写一份，Android 与 iOS 共享同一静态库构建产物。
- **渐进迁移**：每阶段可独立交付，任何一步失败都可回退到现状。

## 阶段规划

1. **P0 — protocol crate**：梳理 `contracts/` 与 `docs/module-interfaces.json`，建 `protocol` crate，serde 模型 + TS 类型生成。验收：现有消息样例全部通过 round-trip 测试。
2. **P1 — audit crate**：统一审计事件模型与落盘。验收：Android/iOS 经 FFI 写入同一格式日志，可通过现有 SECRET_SCAN / governance 校验。
3. **P2 — core crate**：会话调度与工具编排下沉。验收：Android 壳以 FFI 调用完成一次完整会话，行为与现实现对齐（对照 docs/CONNECTION_WIRING_20261206.md）。
4. **P3 — hand crate**：手势逻辑下沉（参考 `docs/native-hand/`）。验收：事件流与旧实现对齐。
5. **P4 — server crate**：本地网关/调度下沉（参考 `docs/gateway-*.md`）。验收：gateway 主流程走 Rust，Android/iOS 复用同一实现。
6. **P5 — 清理**：删除各端重复实现，CI 增加 Rust 构建/测试（另行提案，不改现有 workflow）。

## 风险

- FCI/FFI 边界崩溃与内存安全：边界层最小化，全部走 owned handle + 显式 free。
- iOS 构建链（见 docs/gateway-ios-kernel-blocker-20261224.md）：P0/P1 先行验证 iOS toolchain，受阻则 iOS 暂缓。
- WebSeat 兼容：protocol 类型生成须与现有 TS 前端对齐，P0 阶段引入快照测试。

## 验证方式

- 每个 crate 独立 `cargo test`；跨端行为对齐用样例回放对比。
- 本 PR 仅提交本规划文档，不涉及任何代码改动，CI 应保持绿。