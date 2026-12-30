# 剩余清单与百分比依据（全口径核账）

快照基线：rust `main` `19ee996cb8b400b07e88b1de8ef629e153f3577d`
（2026-12-29 核账）。快照后合入的变更不在本轮内；引用百分比必须
连同基线。**未 100% 不拉回**（见 migration-and-pullback.md）。
真机 **NOT_RUN**，未出包。

## 100% 口径

100% = 可拉回状态：9 个产品 crate 模块化与接口定版、运行时宿主
接通、金标/兼容锁定、fuzz 与性能门建立、依赖与安全审计过门、
FFI 面覆盖核心且双端壳链接、交叉编译工件流水线建成、真机验收
通过。纯逻辑写完不等于 100%。

## 百分比总表（权重合计 100）

| 面 | 权重 | 得分 | 依据摘要 |
|---|---:|---:|---|
| 模块化 | 20 | 18 | 9 crate 按域拆模块、workspace 统一约定；`wc-task-server` 三大文件未拆、`wc-gateway` 未入集成测试 |
| 接口 | 12 | 9 | 结构化错误统一、构造即校验；无定版策略、协议 payload 语义未定、`wc-task-server` 公开面过大 |
| 运行时 | 20 | 6 | 内存服务层完整；无网络/持久化/异步宿主，crate 间真实接线为零 |
| 金标/兼容 | 8 | 5 | protocol+audit 金标、状态机契约锁定；其余 crate 无金标、无与生产实现差分 |
| fuzz/property | 8 | 4 | 确定性 property 测试覆盖 protocol/audit/channel；无 cargo-fuzz、无语料 CI |
| 性能 | 6 | 0 | 主线无任何 bench，无性能基线与回归门 |
| 审计/安全/依赖 | 8 | 5 | unsafe 全禁、近零依赖；无 cargo-audit/deny CI、审计哈希非密码学 |
| FFI/壳 | 10 | 5 | UniFFI 面+绑定生成+宿主 smoke；仅任务状态过 FFI，双端壳未链接 |
| 交叉编译/发布 | 4 | 2 | 三平台宿主 CI；无 Android/iOS Rust target 工件、无发布流水线 |
| 真机 | 4 | 0 | NOT_RUN，未出包 |
| **合计** | **100** | **54** | **约 54%** |

测试证据（基线本地实测）：`cargo test --workspace` 299 passed /
0 failed。CI（基线同头）：rust workflow Linux/macOS/Windows
test job 与 iOS 测试 App build job 均为 success；注意 iOS build
只编测试 App，不含 Rust 库，不作交叉编译证据。

## 逐面剩余清单

### 模块化（18/20）
已成：9 产品 crate + 1 集成测试 crate；各 crate 按域拆模块、
`lib.rs` 只声明与重导出；workspace 统一 version/edition/license/
rust-version/lints；零 TODO/FIXME/todo! 残留。
剩余：
- [ ] `wc-task-server` 的 `service.rs`/`types.rs`/`review.rs`
      （700–900 行级）按域拆分，公开路径不变。
- [ ] `wc-gateway` 补进 `wc-integration-tests` 依赖与跨 crate 用例。
- [ ] `wc-integration-tests` 补 crate README（现为唯一无 README 的 crate）。

### 接口（9/12）
已成：各 crate 结构化错误（Display + std::error::Error）；
构造即校验、字段私有；FFI 数值只追加纪律已写入文档。
剩余：
- [ ] 定版策略：版本号规则、破坏性变更流程、FFI 数值冻结清单。
- [ ] `wc-protocol` payload 业务编码（消息类型之外的语义）定义与版本协商。
- [ ] `wc-task-server` 公开面收窄审查（公开类型量全仓最大）。
- [ ] 各 crate 序列化格式（除 audit WCA1、protocol 帧外）逐一定义或明确不提供。

### 运行时（6/20）
已成：`wc-task-server` 内存台账语义完整（租约/fencing/幂等/清扫）；
`wc-storage` 文件实现真实落盘；决策层全部可确定性测试。
剩余：
- [ ] 宿主层：异步运行时选型与调度、真实时钟注入。
- [ ] 传输：MCP/ACP 适配、频道信令真实传输、协议帧走真实连接。
- [ ] 持久化接线：task-server 台账落 `wc-storage`（或选定 DB），
      含崩溃恢复与数据迁移。
- [ ] `wc-hand` 真实执行器（双端）与急停/恢复闭环。
- [ ] `wc-gateway` 真实出站：订阅拉取、节点测速、流量转发接线。
- [ ] crate 间接线：channel↔protocol、hand 审计持久化等组合路径。

### 金标/兼容（5/8）
已成：`wc-protocol` 帧金标、`wc-audit` 哈希链与 WCA1 金标；
状态机与 `contracts/transitions.json` 契约锁定，契约副本带 SHA-256。
剩余：
- [ ] 其余 crate（channel/hand/gateway/storage/task-server/bindings）
      关键编码与裁决的金标向量。
- [ ] 与主仓生产实现的差分测试（同输入双实现对账）。
- [ ] 契约同步机制：主仓契约变更时自动提醒/校验副本哈希。

### fuzz/property（4/8）
已成：种子 PRNG 确定性 property 测试（protocol 帧往返、
audit 链校验、channel 序号），零新依赖；负例测试覆盖非法输入拒绝。
剩余：
- [ ] cargo-fuzz/libFuzzer 目标（帧解码、WCA1 解码、订阅/规则解析优先）。
- [ ] 语料库与 CI 定时 fuzz；崩溃样本回灌为回归测试。
- [ ] property 覆盖扩到 gateway/hand/task-server 状态序列。

### 性能（0/6）
剩余：
- [ ] bench 套件（帧编解码、审计校验、规则匹配、状态转移、
      task-server 热路径）与基线记录。
- [ ] 性能回归门（阈值与 CI 策略）；包体积（cdylib/staticlib）测量。

### 审计/安全/依赖（5/8）
已成：全 workspace `unsafe_code = "forbid"`；除 uniffi/camino
外零第三方依赖；公开仓无令牌与私有数据；hand 审批门 fail-closed。
剩余：
- [ ] cargo-audit / cargo-deny 进 CI，依赖许可证与漏洞门。
- [ ] `wc-audit` 对抗性防篡改方案（带密钥哈希/签名）定案与实现。
- [ ] FFI 生成代码与 uniffi 版本升级策略审查。
- [ ] 威胁模型文档（信令伪造、租约抢占、订阅投毒等）。

### FFI/壳（5/10）
已成：UniFFI 导出面、稳定错误码、句柄生命周期、Kotlin/Swift
绑定生成脚本、宿主 shell smoke 测试。
剩余：
- [ ] FFI 面扩到 channel/audit/hand/gateway/storage/task-server
      核心裁决（或逐项记录不导出的理由）。
- [ ] 异步与生命周期探针（回调、取消、壳重启恢复）。
- [ ] Android 壳链接 cdylib、iOS 壳链接 XCFramework 并跑通冒烟。

### 交叉编译/发布（2/4）
已成：Linux/macOS/Windows 宿主 CI（fmt/test/clippy/doc 四门）。
剩余：
- [ ] Android 各 ABI 与 iOS device/simulator Rust target 交叉编译 CI。
- [ ] 工件流水线：库文件+生成绑定打包、体积记录、CHANGELOG。
- [ ] 发布检查清单（许可证、公开材料、版本冻结）。

### 真机（0/4）
- [ ] Android 真机：壳链接 Rust 库后验收（状态校验、急停、恢复）。
- [ ] iOS 真机：同上（前台口径如实标注，不冒充熄屏）。
- [ ] 熄屏/断网/重启恢复等场景逐项验收，NOT_RUN 清零或 owner 豁免记录。

## 核账说明

- 本表只认已合入 rust `main` 基线的证据；在飞分支（未合、未审）
  一律不计分，合入后下一轮核账再计。
- 百分比是拉回口径的完成度，不是代码量占比；运行时与真机权重
  高，是因为纯逻辑离可运行产品差的正是这两层。
- 每轮核账更新基线 SHA 与日期，旧数字不沿用。
