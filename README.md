<div align="center">

# WhereverCode Agent

**One workspace. Every Agent.**

**把你已有的 AI Agent，变成一支随时可以协作的团队。**

WhereverCode 是一个开源免费的 AI 团队协作平台：用户决定方向，专业 AI 负责规划、编码、测试与审查。平台只做派单、调度与协作，没有自有算力，也不提供自有 Agent；你用自己已有的 AI 平台、订阅或免费额度，在 App 内登录即可。

开源 · Android / iOS 原生 · 本地优先 · 免费优先、付费可选

[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE) [![Release](https://img.shields.io/github/v/release/huaerdaidai-gif/wherevercode-agent)](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest)

[简体中文](README.md) · [English](README.en.md) · [日本語](README.ja.md)

</div>

| 首页 | 控制 | 频道 | 席位监督 |
| --- | --- | --- | --- |
| ![首页](docs/images/home.png) | ![控制](docs/images/control.png) | ![频道](docs/images/channel.png) | ![席位监督](docs/images/supervision.png) |

> 上图为仓库现有界面截图，用于说明信息架构，**不是 378 包真机截图**；378 真机效果图待真机验证后补充，补充前不以旧图冒充新版效果。

## 下载与快速开始

下载见 [GitHub Releases](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest)：公开下载以 Releases 页为准（Android 签名 APK 与 iOS 未签名 IPA，须自行侧载签名）。下文「现状」记录 382 内部验证包（2026-12-28，尚未公开发布）的能力与验证状态；标 `NOT_RUN` 的功能尚未真机验证，不承诺可用。

1. 安装 App，在 App 内登录你已有的 AI 平台账号，或配置所需的模型与 Agent。
2. 在要执行任务的设备上，按 App 提供的 Hand 流程完成配对与授权；已有 CLI Agent 需要预先安装并登录。也可以直接用本机当主机（见「现状」中已验证与未完成项的区分）。
3. 选择对话方，开始单聊或派工；需要多人协作时创建频道，把任务派给不同席位，并由独立审查席位验收。

无需为基本本地使用购买 VPS。公开版不绑定官方服务器，可自托管。模型与 Agent 服务使用你自己的账号、订阅或免费额度，免费额度及可用性由服务商决定；API 只是备用接入方式，不是默认路径。

## 为什么 WhereverCode？

你可能已经在电脑上使用 Codex、Claude Code、Antigravity、Grok Build 或 Kiro，也有多个 AI 账号和设备。WhereverCode 不试图替代它们，而是提供统一的移动工作台，让已有 Agent 按任务协作。

我们的分工是：**用户负责目标、方向、决策和审批，专业 AI 负责规划、编码、测试、审查与交付。** 平台只做派单、调度与协作，不提供算力，也不冒充 Agent。不绑定固定厂商或永久角色；设备、Agent 与模型严格分离管理，代码和工作区优先保留在用户控制的设备上。调用云端 AI 时，授权发送的上下文仍会由对应服务处理。

## 现状（382 内部验证包 · 2026-12-28）

以下按验证状态如实标注，分三档：**已验证**（有真机或等价实测证据）、**实验中**（代码已集成但真机未验，标 `NOT_RUN`）、**未支持**（尚未实现或未开放）。已真机验证的才写已通；不把「代码已写 / CI 绿」写成「已经能用」。378 新增的网关、订阅导入、串行网页腿与输入框抖动修复真机验证仍为 `NOT_RUN`；网页席位中未真机验证者只标候选，不承诺可用。

### 已实现并已验证

| 模块 | 状态 |
| --- | --- |
| 双端 App | Android / iOS 原生 App；频道、席位、私聊、任务中心与监督看板 |
| Hand 设备托管 | 基于 ACP 开放标准托管设备上的 Agent；设备、Agent、模型三者分离管理，互不级联删除 |
| 原生 Hand 服务端进 App | Hand 服务端已原生进入 App（已去除 Chaquopy 依赖），本机可当主机 |
| opencode ACP 托管 | opencode 经 ACP 托管已就绪（ready）；经中继的真活回复尚未验证，见下文 |
| 中继跨设备 | 跨设备 `health` / `hello` / `device_status` 与屏幕腿已真机通过 |
| 屏幕腿 | 无障碍节点树编号观察、元素点按；自家 App 全按钮直点已真机验证；操作其他 App 时，不可逆动作有确认门，并有急停与审计 |
| 频道实时 | WebSocket 推送 + 零额度本地监听；Muse 席位实时对话已验证 |
| 单聊内嵌直连（Claude） | Claude 单聊已在真机回复过 |
| 服务端 | 频道、任务、席位、派单、独立审查与 MCP 连接器；任务队列为原子认领 + 租约 + 执行代次围栏 |
| 任务监督 | 席位与任务状态一处看全，停摆与租约将尽告警、席位详情与催办 |
| 自托管 | 平台服务端源码随仓发布（`server/`），可自行部署；公开版不绑定官方服务器 |
| 网关（实验中） | AnyTLS 节点支持已集成；订阅导入、测速/自动最快/故障切换、规则、App DNS、Android TUN 与 iOS 内核代码已集成，真机 `NOT_RUN` |
| 网页腿串行 | 一次唤醒一条重腿、答后回收；网页提取修复与抖动修复进 378，真机轮转 `NOT_RUN` |
| 平台状态接口 | CPU 负载与进程内 HTTP 错误统计接口已集成，未部署验证 `NOT_RUN` |
| 安全 | 配对与密封信封加密通信、任务凭证、执行权限分级与审批门；令牌过期轮换、设备指纹绑定、删频道二次确认；GitHub App 短期令牌按仓隔离 |


### 正在加入（分支开发中，未合并、真机 `NOT_RUN`）

以下功能正在开发分支上推进，尚未进入公开版，不承诺可用；完成独立审查、合并与真机验证后才移入上表。

| 功能 | 状态 |
| --- | --- |
| 全手机控制（57 规范动作 + 4 别名） | 规范动作 57 个 + 别名 4 个（wake_front/screen_rotate/screen_lock/screen_wake）统一清单见 `docs/phone-capability-registry-20261229.md`；Android 已有 dispatch（截图/录屏、剪贴板与文件、通知/音量/亮度、应用管理、开关、手势、弹窗、OCR 等），逐项真机验收未全、未出新包标 `NOT_RUN`；iOS 无屏幕命令桥，57 规范动作全部 `NOT_IMPLEMENTED`（服务端对 iOS 目标显式拒绝），`screen_file_*` 仅沙盒内半成品逻辑不可下发 |
| 派单全流程时间线 | 监督面席位详情逐条显示派单、领单、进度、阻塞、交单与审查结论，分支开发中 |
| 原始坐标控制常开 | 诊断页 ON/OFF 双态开关：ON 为人工常开授权，OFF 直接解除并审计；急停/服务断连亦解除。真机开关验收 `NOT_RUN` |
| Android 系统入口 | 默认助手角色（长按电源/Home 唤醒）为已确认可行的方向，尚未开工 |
| iOS 入口 | App Intents、操作按钮与控制中心快捷入口为方向；iOS 不支持第三方替换系统助手，前台解锁时的回环控制为实验路线 |

### 未通 / 未验证（如实标注）

| 事项 | 状态 |
| --- | --- |
| 378 新增功能 | 网关订阅/节点/TUN、Gemini 提取、输入框抖动已集成，真机验证 `NOT_RUN`；四席 30 分钟串行轮转、熄屏不插电未验 |
| 网页腿长回复 | 长回复提取真机 `NOT_RUN` |
| opencode 经中继真活回复 | 未验证；注入修复已通过独立终审，待合入打包，合入后仍需真机复验 |
| NAT 打洞 | 未在真机上成功过 |
| iOS 前台主机 | 未做；iOS 目前不是前台主机形态 |
| 平台后端进 App | 未进 App；平台后端仍是独立服务端，可自托管部署 |

上述为主线源码与真机记录支持的现状，不代表每条路径都已完成端到端验收；已知限制见 Release 说明与仓库 Issues。

## 四类 Agent：一个工作台

| 席位 | 接入方式 | 状态 |
| --- | --- | --- |
| 设备 Agent | Hand（ACP）托管设备上的兼容 CLI Agent | 已有实现 |
| 平台 Agent | 平台连接与 Webhook | 已有接入实现，唤醒能力持续完善 |
| 云端 Agent | MCP 连接器 | 已有接入实现 |
| 网页 Agent | 用户自己的 ChatGPT、Claude、Gemini、Grok 等网页账号 | 单聊内嵌直连推进中；Claude 已真机回复，GPT / Gemini 回复 `NOT_RUN`（见上表） |

单 Agent 对话由用户选择对话方；模型池的智能路由与 Agent 席位选择分开，智能路由默认只在免费模型间切换，付费模型须用户主动启用。四类席位统一热插拔及即时开关是持续完善的目标。

## 三层网络架构

- **本地层**：App 内置本地平台与频道服务，本机当主机时单机即可完成对话、频道与任务管理，不依赖任何服务器（iOS 前台主机未做，见上表）。
- **局域网层**：局域网平台服务与 Hand 设备连接，按权限使用，无需固定公网服务器。
- **跨网络层**：经中继或连接平台服务端（MCP over HTTPS）实现跨设备、跨网络的频道协作与任务派发；平台服务端源码已随仓发布（`server/`），可自托管。NAT 打洞尚未真机成功，不作为当前承诺。

三层全功能一致、自动故障转移及无需 VPS 的跨网络自组网仍是目标，不是当前交付承诺。

## 路线图

路线图以 [ROADMAP.md](ROADMAP.md) 为唯一事实源（已完成 / 进行中 `NOT_RUN` / 计划中 / 非目标），本段不再复制条目，避免双处漂移。

开源免费不等于第三方 AI 服务无限免费；免费优先、付费可选，API 仅备用。信令无需模型推理，不等于任务执行不消耗 token。

## 开发与构建

本仓库是独立 App 项目。Android 使用 Kotlin/Gradle，iOS 使用 Swift/SwiftUI，平台服务端在 `server/`。

Android（需 JDK 17、Android SDK 34、Gradle 8.0，并设置 `JAVA_HOME` 与 `ANDROID_HOME`）：

```sh
./scripts/build-android-p0.sh
```

iOS：用 Xcode 打开 `ios/WhereverCodeAgent.xcodeproj` 构建（最低 iOS 17.0）。

自托管平台服务端：见 [服务端说明](server/README.md) 与[公开 MCP 自托管说明](docs/public-mcp-self-hosting.md)。公开构建不内置任何官方服务器地址；平台端点由用户在 App 内配置，或由自托管部署者提供，见 [开源构建配置](OPEN_SOURCE_CONFIGURATION.md)。

[Android 构建](android/README.md) · [iOS 构建](ios/README.md) · [Hand 与服务端](server/README.md) · [历史 P0 审计](docs/p0/README.md) · [安全政策](SECURITY.md) · [贡献指南](CONTRIBUTING.md) · [Apache-2.0](LICENSE)

欢迎试用、提交问题和贡献代码。请注明版本、设备与复现步骤；不要上传令牌、私钥、签名文件或私人工作区内容。

*独立开源项目；提及第三方产品不代表官方合作或背书。*
