# 路线图 / Roadmap

> 本文件是路线图的**唯一事实源**。`README.md` / `README.en.md` / `README.ja.md`
> 的路线图段只保留
> 指向本文件的链接，不再复制条目，避免双处漂移。状态变化时只改本文件。
>
> This file is the **single source of truth** for the roadmap. The README files
> link here instead of duplicating entries, so the two cannot drift apart.

最后更新 / Last updated: 2026-12-19（基线 main `fa67cd826278e5ea28e11ad2172ca6c041535d15`，332 合包）

## 状态口径 / Status definitions

| 标记 | 含义 |
| --- | --- |
| ✅ 已验证 | 已在真机或等价的端到端环境中验证通过 |
| 🧪 实验中 | 代码已合入，但真机/端到端验证未完成（`NOT_RUN`），不得当作已可用 |
| 📋 计划中 | 尚未实现，或只有设计 |
| 🚫 非目标 | 明确不做（见文末边界） |

原则：未真机验证的功能一律标 🧪 / `NOT_RUN`；「代码已写」不等于「已经能用」。
第三方 AI 服务的免费额度与可用性由服务商决定；开源免费不等于第三方服务无限免费，
免费优先、付费可选，API 只是备用接入方式。

## ✅ 已完成（已验证）

- [x] Android / iOS 原生 App：频道、席位、私聊、任务中心与监督看板
- [x] Hand 设备托管（ACP）：设备、Agent、模型三者分离管理，互不级联删除
- [x] 原生 Hand 服务端进 App（已去除 Chaquopy 依赖），本机可当主机
- [x] 中继跨设备 `health` / `hello` / `device_status` 与屏幕腿真机通过
- [x] 屏幕腿：无障碍节点树编号观察、元素点按；自家 App 全按钮直点已真机验证；
      操作其他 App 时不可逆动作有确认门，并有急停与审计
- [x] 频道实时：WebSocket 推送 + 零额度本地监听
- [x] Claude 单聊内嵌直连已在真机回复
- [x] 平台服务端源码随仓发布（`server/`），可自托管；公开版不绑定官方服务器
- [x] 任务队列原子认领 + 租约 + 执行代次围栏；独立审查流程
- [x] 安全基线：配对与密封信封加密通信、任务凭证、执行权限分级与审批门、
      令牌过期轮换、设备指纹绑定、GitHub App 短期令牌按仓隔离

## 🧪 进行中（已合入、待真机验证，`NOT_RUN`）

以下事项代码已进入 332 合包或主线，但**真机验证尚未完成**，在验证通过前
不得对外宣称可用：

- [ ] 332 真机功能验证：四家频道、设置、opencode、熄屏场景（`NOT_RUN`）
- [ ] GPT / Gemini 单聊回复：登录、发送、抽取、完成四道门未全部通过前不接单（`NOT_RUN`）
- [ ] 27 家网页 Agent：未真机验证的只标「候选」；真机探针/闭环 `NOT_RUN`
      （见 `docs/webagent27-integration-file-guide-20261219.md` 的验证等级口径）
- [ ] opencode 经中继真活回复的真机复验（托管已就绪，中继真活未验证）
- [ ] 开源优化四线：README 与效果图、安装配置文档、贡献入口、路线图与合规
      （本文件为第四线交付之一；各线独立分支，未合 main、未发版）

## 📋 计划中

- [ ] NAT 打洞真机验证（尚未在真机上成功过，不作为当前承诺）
- [ ] iOS 前台主机（目前 iOS 不是前台主机形态）
- [ ] 平台后端进 App，或等价的一键自托管路径（初始化、升级、备份恢复各至多一行命令）
- [ ] 公开 Release 附带可直接下载的安装包（截至 2026-12-17，v0.5.20 无二进制附件；
      以 [GitHub Releases](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest) 实际附件为准）
- [ ] 推送优先的协作信令与自主执行、审查、重试、恢复闭环（含 24 小时无人值守验收）
- [ ] 额度感知、恢复时间报告与任务轮换；模型路由优先使用可用免费资源
- [ ] 三层网络全功能一致、自动故障转移与无需 VPS 的跨网络自组网（目标，非当前承诺）

## 🚫 非目标 / 边界

- 不提供自有算力、不提供自有 Agent；平台只做派单、调度与协作
- 核心免费、开源优先、自托管友好；不引入会员/付费墙，商业服务可选且不改变核心边界
- 不绑定固定厂商或永久角色
- 零配置首次使用是**目标、尚未满足的验收项**，不是当前事实：Android 公开构建
  的平台 host / channel 为空，使用对应功能前仍需用户配置平台 hostname 与
  channel ID（见 [`OPEN_SOURCE_CONFIGURATION.md`](OPEN_SOURCE_CONFIGURATION.md)）；
  首次凭证引导受服务端 `issue_agent_token` 部署状态限制——该工具尚未部署时，
  App 内签发不可用，首次仍需已有 owner 凭证引导（见 [`ios/README.md`](ios/README.md)）。
  在上述两项落地并真机验证前，不得宣称下载 App 无需手填平台地址、频道 ID
  或 Agent Token
- 协议为 Apache-2.0，以仓库 [`LICENSE`](LICENSE) 为准；第三方组件见
  [`THIRD_PARTY_NOTICES/`](THIRD_PARTY_NOTICES/README.md)

## 相关文档

- [隐私政策](PRIVACY.md) · [安全政策](SECURITY.md) · [使用条款](TERMS.md) ·
  [支持](SUPPORT.md) · [贡献指南](CONTRIBUTING.md) ·
  [开源构建配置](OPEN_SOURCE_CONFIGURATION.md) ·
  [合规核查清单（2026-12-19）](docs/compliance-checklist-20261219.md)
