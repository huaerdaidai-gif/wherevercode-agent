<div align="center">

# WhereverCode Agent

**One workspace. Every Agent.**

**把你已有的 AI Agent，变成一支随时可以协作的团队。**

一个开源原生 App，连接手机、电脑和你已有的 AI Agent。不替代你的 Agent，而是让它们协同工作。

开源 · Android / iOS 原生 · 本地优先

[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE) [![Release](https://img.shields.io/github/v/release/huaerdaidai-gif/wherevercode-agent)](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest)

[简体中文](README.md) · [English](README.en.md) · [日本語](README.ja.md)

</div>

![首页](docs/images/home.png) ![控制](docs/images/control.png) ![频道](docs/images/channel.png) ![席位监督](docs/images/supervision.png)

## 下载与快速开始

[最新 Release（v0.5.20 · Build 272）](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest)

最新发行：**v0.5.20（Build 272）**，旧发行版已清理，只保留最新版。Android 提供 APK；iOS 提供未签名 IPA，需使用 Sideloadly、AltStore 等方式自行签名侧载，并遵守 Apple 的限制。

1. 安装 App，在「控制」中配置所需的模型或 Agent。
2. 在要执行任务的电脑或兼容终端上，复制 App 提供的 Hand 安装命令，启动设备端组件，完成配对及授权。已有 CLI Agent 需要预先安装并登录。
3. 选择对话方，开始对话或派工；需要多人协作时创建频道，并按所需网络模式配置连接。

无需为基本本地使用购买 VPS。模型服务可能需要自己的账号或 API key，免费额度及可用性由服务商决定。

## 为什么 WhereverCode？

你可能已经在电脑上使用 Codex、Claude Code、Antigravity、Grok Build 或 Kiro，也有多个 AI 账号和设备。WhereverCode 不试图替代它们，而是提供统一的移动工作台，让已有 Agent 按任务协作。

我们的目标是：**用户负责目标、决策和审批，Agent 负责派工、执行、汇报与交付。** 不绑定固定厂商或永久角色；代码和工作区优先保留在用户控制的设备上。调用云端 AI 时，授权发送的上下文仍会由对应服务处理。

## 当前能力（v0.5.20 · Build 272）

| 模块 | 状态 |
| --- | --- |
| v0.5.20 / Build 272 | 双端频道、席位与私聊增删改，Webhook 入站与出站，任务中心对齐，公共组件统一；机主最高权限；令牌过期轮换、设备指纹绑定、删频道二次确认；GitHub App 短期令牌按仓隔离 | 最新发行；不代表所有场景均已完成端到端验收 |
| 对话与项目 | 原生移动工作台；对话方由用户手动选择（Agent 或已配置模型），无后台自动路由；项目及文件管理 |
| 设备与 Agent | Hand 一行命令安装、配对授权、设备与 Agent 分别管理（互不级联删除）；设备上的 CLI Agent 自动发现 |
| 模型 | 模型与 Agent、设备三者分离管理；常用/免费服务商预设（填地址或 Key 自动刷新模型列表）；智能路由默认只在免费模型间切换，付费模型须用户主动启用 |
| 协作频道 | 频道与私聊、成员、消息编辑/撤回、文件引用、定时发送、显式派发任务与结构化回执；频道页与单 Agent 对话共用同一对话框组件；频道本身不执行代码 |
| 任务监督 | 平台监督快照＋双端监督看板：席位与任务状态一处看全，停摆（>900 秒）与租约将尽（<600 秒）告警、席位详情与催办；设备侧 Hand 轮次回报（步骤级进度由服务端按可核验步骤重算，不采信自报百分比） |
| 局域网 | 双端 LAN 平台服务实现，可在无公网时于局域网内协作 |
| 云端协作 | 平台（MCP）接入：频道、任务队列（原子认领＋租约＋执行代次围栏）、席位在线状态、协调者裁定工具 |
| 自托管 | 平台服务端源码随仓发布（`server/`，含通用唤醒引擎、迁移与配置模板），可自行部署，不绑单一云厂商 |
| 安全 | 配对＋密封信封加密通信、任务凭证、执行权限分级与审批门；令牌过期自动轮换、设备指纹绑定、删频道二次确认；GitHub App 短期令牌按仓隔离 |

上述为主线源码与发行记录支持的能力范围，不代表每条路径均已完成真机端到端验收；已知限制见 Release 说明与仓库 Issues。

## 开发中（未发行，不属于当前版本）

| 事项 | 状态 |
| --- | --- |
| 网页 Agent 席位集成进 App（内嵌浏览器＋用户自登录） | 核心已实现，结构化门铃判定返工中 |
| 广播（@所有人）生产接线 | 平台装配修复评审中，未部署；部署后需真实广播验收 |
| 唤醒引擎毒事件根治 | 方案已定（Manus 方案＋审计映射），实现中 |
| 机主在 App 内裁定云端任务（监督页待决入口） | 开发中；当前待决任务由协调者代落裁定 |
| 平台便捷部署（初始化/升级/备份恢复各至多一行命令） | 源码包已发布，便捷脚本完善中 |

## 四类 Agent：一个工作台

| 席位 | 接入方式 | 状态 |
| --- | --- | --- |
| 设备 Agent | Hand 发现设备上的兼容 CLI Agent | 已有实现 |
| 平台 Agent | 平台连接与 Webhook | 已有接入实现，唤醒能力持续完善 |
| 云端 Agent | MCP 连接器 | 已有接入实现 |
| 网页 Agent | 用户自己的 ChatGPT、Claude、Gemini、Grok 等网页账号 | App 集成开发中 |

单 Agent 对话由用户选择对话方；模型池的智能路由与 Agent 席位选择分开。四类席位统一热插拔及即时开关是持续完善的目标。

## 三层网络架构

- **本地层**：App 内置本地平台与频道服务，单机即可完成对话、频道与任务管理，不依赖任何服务器。
- **局域网层**：局域网平台服务与 Hand 设备连接，按权限使用，无需固定公网服务器。
- **跨网络层**：连接 平台（MCP over HTTPS）实现跨设备、跨网络的频道协作与任务派发；平台服务端源码已随仓发布（`server/`），可自托管。

三层全功能一致、自动故障转移及无需 VPS 的跨网络自组网仍是目标，不是当前交付承诺。

## 路线图

- [ ] 将桌面网页席位验证成果集成进 App，遵守服务商账号与自动化规则。
- [x] 完成监督控制台与平台监督面上线（平台快照＋双端看板＋Hand 轮次回报）。
- [x] 平台服务端源码随仓发布（`server/`，可自托管）。
- [ ] 平台便捷自托管部署：初始化、升级、备份恢复各至多一行命令。
- [ ] 完善推送优先的协作信令与自主执行、审查、重试、恢复闭环（含 24 小时无人值守验收）。
- [ ] 实现额度感知、恢复时间报告与任务轮换；模型路由优先使用可用免费资源。
- [ ] 完成三层服务集成及无固定 VPS 的自组网。

开源免费不等于第三方 AI 服务无限免费；信令无需模型推理不等于任务执行不消耗 token。

## 开发与贡献

本仓库是独立 App 项目，不是旧版 `wherevercode` 平台。Android 使用 Kotlin/Gradle，iOS 使用 Swift/SwiftUI。

[Android 构建](android/README.md) · [iOS 构建](ios/README.md) · [Hand 服务](server/README.md) · [历史 P0 审计](docs/p0/README.md) · [安全政策](SECURITY.md) · [贡献指南](CONTRIBUTING.md) · [Apache-2.0](LICENSE)

欢迎试用、提交问题和贡献代码。请注明版本、设备与复现步骤；不要上传令牌、私钥、签名文件或私人工作区内容。

*独立开源项目；提及第三方产品不代表官方合作或背书。*
