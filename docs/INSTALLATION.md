# 安装与配置 / Installation & Configuration

WhereverCode 是开源免费（Apache-2.0，见 [`LICENSE`](../LICENSE)）的 AI 团队协作平台：
平台只做派单、调度与协作，不提供自有算力或自有 Agent。你使用自己已有的
AI 平台账号、订阅或免费额度；免费额度与可用性由各服务商决定，API 只是
备用接入方式，不是默认路径。公开版不绑定官方服务器，可自托管。

本文档对应源码基线 `main`（含 332 合包）。**332 真机功能（四家频道、
设置、opencode、熄屏）仍为 `NOT_RUN`**：本文只写代码与既有记录能证明的
事，未真机验证的能力一律标「实验中」或 `NOT_RUN`，不写成已验证。

## 先看清：现在能下载到什么

- 下载入口是 [GitHub Releases](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest)。
  截至本文写作时，最新公开 release `v0.5.20` **未附带二进制附件**，
  尚无可直接下载的 Android APK 或 iOS 未签名 IPA；请以 Releases 页面的
  实际附件为准，不要从第三方站点下载来路不明的安装包。
- 因此当前可复现的路径是**从源码构建**（见下文 Android / iOS / 服务端），
  或等待带附件的正式 release。源码构建成功不等于真机验证通过。

## 能力状态一览

| 能力 | 状态 |
| --- | --- |
| Android / iOS 原生 App（频道、席位、私聊、任务中心、监督） | 已实现；332 构建真机 `NOT_RUN` |
| Hand 设备托管（ACP）、设备 / Agent / 模型分离管理 | 已实现 |
| 原生 Hand 服务端进 App、本机当主机（Android） | 已实现并有真机记录（318 包口径）；332 复验 `NOT_RUN` |
| 中继跨设备 `health` / `hello` / `device_status`、屏幕腿 | 已有真机记录；332 复验 `NOT_RUN` |
| Claude 单聊内嵌直连回复 | 已有真机回复记录 |
| GPT / Gemini 单聊回复 | 实验中，`NOT_RUN`（登录、发送、抽取、完成四道门未全过，不接单） |
| opencode 经中继真活回复 | 实验中，未验证 |
| 27 家网页 Agent | 候选；未真机验的只标候选，不承诺可用 |
| NAT 打洞 | 未支持（未在真机成功过） |
| iOS 前台主机 | 未支持（未做） |
| 平台后端进 App | 未支持；平台后端是独立服务端，可自托管 |
| Google Play / App Store 上架 | 未支持；Android 为侧载 APK，iOS 为未签名 IPA 自签侧载 |
| 零配置首次使用（不手填地址 / 频道 ID / Token） | **未满足（当前阻塞）**，见下节 |

## 首次连接：Android 与 iOS 的配置口径不同

> **当前阻塞：不满足零配置首次使用验收。** 本项目的验收口径是
> 「下载 App 不要求用户把平台地址 / 频道 ID / Agent Token 手填作为
> 正常路径」。当前实现尚未达到这一口径：Android 公开构建首次使用
> 仍须手填平台 hostname 与 channel ID（见下），双端首次连接仍须
> 手工粘贴已有的 Agent Token（见下）。下面写的是**当前实际可行的
> 过渡路径，不是零配置正常路径，也不是已获批准的正式例外**；
> 若要把手填保留为正式例外，须由负责人明确调整验收口径，文档
> 作者不能自行豁免。
>
> 产品侧依赖（满足后本文再改写为零配置路径）：① Android 公开构建
> 预填公开端点并自动拉取 / 点选频道（与 iOS 现有口径对齐），或
> 提供扫码 / 深链等免手填配对方式；② 服务端部署
> `issue_agent_token`，并提供无凭证新装可用的配对 / 自助签发
> 流程（或经 owner 批准的配对流程），使用户不必粘贴 Token。
> 在此之前的替代方案只有过渡性的：自托管 / 私有构建由部署者
> 预置或提供 hostname 与 channel ID，用户手工粘贴部署者签发的
> 现有 Agent Token——这仍是手填，不计入零配置验收通过。

两个平台当前不一样，不要把一端的便利泛化到另一端：

- **iOS**：平台地址已预填平台公开端点（可改；用户保存过的地址
  不会被预填覆盖）；连接后频道列表自动拉取、点选，只有一个频道
  时自动选中，手填频道 ID 只是折叠的高级兜底。
- **Android（公开构建）**：`platformHost` / `platformChannel`
  默认不注入、为空，App 不内置官方服务器地址；使用对应功能前，
  你需要先在 App 里配置平台 hostname 与 channel ID（自托管时
  地址由部署者提供，频道 ID 由部署者 / 频道管理员提供）。这是
  当前 Android 公开构建的实际要求，不是可选的高级兜底，也是
  上述零配置验收未满足的阻塞项之一。维护者私有构建可用未跟踪
  的本地 Gradle 属性预置默认值，见
  [`OPEN_SOURCE_CONFIGURATION.md`](../OPEN_SOURCE_CONFIGURATION.md)；
  切勿把令牌、密码或签名凭据写进这些字段。
- **令牌（双端相同边界）**：App 内「生成并保存 Token」调用的是
  owner 工具 `issue_agent_token`，但**该工具的服务端补丁尚待
  部署、截至本文核实未上线**（见
  [`ios/README.md`](../ios/README.md)「设置」一节），所以
  **App 内签发当前不可用**：即使 App 里已有 owner 权限凭证，
  也不能绕过缺失的服务端工具，点生成会如实报「未知工具」类
  错误。**当前唯一可行的引导路径是在「高级」区手工粘贴已有的
  Agent Token**（由平台 / 部署者签发）；无凭证全新安装不能
  自助签发。这同样是上述零配置验收未满足的阻塞项。服务端部署
  该工具并提供无凭证配对流程后，本文再更新为 App 内签发路径。

大致顺序：

1. 安装 App（见下文各平台）。
2. 在 App 内登录你已有的 AI 平台账号，或按 App 引导配置模型与 Agent。
3. 按上面分平台的口径完成平台 / 频道配置，并在「高级」区手工
   粘贴已有的 Agent Token（当前唯一可行的首次引导路径，见上节阻塞说明）。
4. 在要执行任务的设备上，按 App 提供的 Hand 流程完成配对与授权；
   设备上的 CLI Agent 需要预先安装并登录（见「Agent / 设备 / 模型配置」）。
5. 选择对话方开始单聊或派工；多人协作时创建频道、把任务派给不同席位，
   并由独立审查席位验收。

## Android 安装与首次启动

### 前置条件

- 设备：Android 8.0+（`minSdk 26`，见 `android/app/build.gradle.kts`），
  默认 `arm64-v8a`；x86_64 仅用于模拟器显式构建。
- 分发方式：侧载 APK，不走 Google Play（`targetSdk 28` 是为让 App 沙箱内
  安装的 Agent CLI 保持可执行，代价是上不了 Play，见
  [`android/README.md`](../android/README.md)）。
- 升级注意：正式包名 `wherevercode.agent`；应用内安装前会校验包名、严格
  更高版本与签名一致。签名不一致时不要靠卸载旧版硬装，先确认安装包来源
  与签名；debug 包 `wherevercode.agent.ci` 与正式包数据隔离。

### 从源码构建（当前可复现路径）

需 JDK 17、Android SDK 34、Gradle 8.2.1，并设置 `JAVA_HOME` 与
`ANDROID_HOME`：

```sh
./scripts/build-android-p0.sh
# x86_64 模拟器双 ABI（可选）：
./scripts/build-android-p0.sh -PandroidAbis=arm64-v8a,x86_64
```

构建产物与测试记录是开发证据；编译成功不等于真机可用，Node CLI 运行时
等仍需按 App 内流程配置并实测。公开构建默认不含平台地址、频道 ID、证书
指纹或更新源；维护者私有构建的注入方式见
[`OPEN_SOURCE_CONFIGURATION.md`](../OPEN_SOURCE_CONFIGURATION.md)，
切勿把令牌、密码或签名凭据写进这些字段或提交进仓库。

### 首次启动

1. 打开 App，按引导登录已有 AI 平台账号或配置模型 / Agent。
2. 配置平台连接（公开构建必做）：公开构建的 `platformHost` /
   `platformChannel` 默认为空、不内置官方地址，使用对应功能前
   须在 App 里填写平台 hostname 与 channel ID（自托管时地址由
   部署者提供，频道 ID 由部署者 / 频道管理员提供）；维护者私有
    构建若已用本地 Gradle 属性预置默认值，核对无误即可。这一步
   手填是当前阻塞、不是零配置正常路径（见上节）。令牌边界见
   上文：`issue_agent_token` 服务端补丁未部署，App 内签发当前
   不可用，第一次只能在「高级」区手工粘贴已有的 Agent Token。
3. 本机当主机：原生 Hand 服务端已进 App，可按 App 内流程启用；切后台 /
   熄屏保活受系统电池策略限制——如遇被杀，在系统设置里把本 App 的电池
   策略设为无限制并允许自启动（各厂商菜单不同），这只能尽量保活，
   不能保证永不被杀。332 熄屏真机验证 `NOT_RUN`。
4. 连接其他设备：在目标设备上完成 Hand 配对（见下文），完成上述
   平台 / 频道配置后开始协作；不要把配对码或令牌发给任何人。

## iOS 当前支持范围与限制

- 最低 iOS 17.0，Bundle ID `wherevercode.agent`。
- **没有 App Store 版**。当前形态是未签名 IPA 自签侧载：CI 在
  `macos-15` runner 上构建 unsigned IPA 并上传 Artifact（保留 30 天）；
  下载 `WhereverCodeAgent-unsigned-ipa` 后，用
  [Sideloadly](https://sideloadly.io/) 或 AltStore 以自己的 Apple ID
  签名安装。免费签名约 7 天需重签，这是 Apple 免费签名的固有限制。
  也可以用 Xcode 打开 `ios/WhereverCodeAgent.xcodeproj`、选自己的 Team
  签名后 Run（需 macOS + iOS 17 SDK 以上）。
- 首次启动去「设置」完成连接检查：平台地址已预填平台公开端点
  （可改；用户保存过的地址不会被预填覆盖）、只接受 `https`；
  频道列表连接后自动拉取、点选，只有一个频道时自动选中，手填
  频道 ID 只是折叠的高级兜底。令牌方面：App 内「生成并保存
  Token」依赖的 `issue_agent_token` 服务端补丁尚待部署、未上线，
  App 内签发当前不可用（已有 owner 凭证也不能绕过）；当前唯一
  可行路径是在「高级」区手工粘贴已有的 Agent Token 并存
  Keychain，无凭证全新安装不能自助签发。
- **前台限制**：iOS 目前不是前台主机形态（iOS 前台主机未做）；它做的是
  频道读 / 发、任务领取与交付、设置与连接状态。审批、暂停 / 恢复 / 停止、
  改目标、设备管理等服务端无对应接口的能力，界面会明确标注阻塞中 /
  未实现，不冒充已实现。细节见 [`ios/README.md`](../ios/README.md)。
- 模拟器截图与 CI 编包只是模拟器 / 编译证据，不冒充真机验证。

## Agent / 设备 / 模型配置

三者严格分离管理，互不级联删除：

- **设备**：实际执行任务的机器（本机、电脑、另一台手机等）。通过 Hand
  （ACP）托管接入；按 App 流程配对授权，不可逆动作有确认门，并有急停
  与审计。App 沙箱与 Termux 等其他环境互不可见，设备上已登录的 CLI
  不能自动被 App 沙箱复用，可能需要在对应环境里重新登录一次。
- **Agent**：设备上预先安装并登录的兼容 CLI Agent，或平台 / 云端（MCP
  连接器）/ 网页 Agent 席位。登录走你自己的账号；有凭据文件不等于
  已登录，以一次真实运行结果为准。网页 Agent 中只有 Claude 单聊有真机
  回复记录，GPT / Gemini 回复 `NOT_RUN`，其余候选未真机验不承诺。
- **模型**：在 App 内登录已有平台账号或配置模型；智能路由默认只在免费
  模型间切换，付费模型须你主动启用。开源免费不等于第三方 AI 服务无限
  免费；API 只是备用接入，不是默认路径。

安全底线：令牌只进系统安全存储与 `Authorization` 请求头，不进聊天、
代码、普通文件、日志或 issue；不要上传令牌、私钥、签名文件或私人
工作区内容。安全问题按 [`SECURITY.md`](../SECURITY.md) 报告。

## 自托管部署与必要依赖

基本本地使用不需要购买 VPS；需要跨设备 / 跨网络协作时，可自托管平台
服务端（源码在 [`server/`](../server/README.md)）。

### 依赖

- Python 3.12+（含标准库 `sqlite3`）；服务端以 SQLite 为数据库
  （主库 + AWM 侧库，备份 / 恢复必须整套协同，见 `server/README.md`）。
- 对外提供服务需要域名与 TLS 证书（PEM）；OAuth / MCP 客户端不会连
  明文 HTTP 公网端点（loopback 本地测试除外）。
- 可选：GitHub App（GitHub 工具按仓隔离的短期令牌，见
  `server/docs/GITHUB_APP_SETUP.md`）；未配置仓库白名单时 GitHub 工具
  一律拒绝。

### 安装（可复现步骤）

```sh
# 在源码检出目录执行；安装脚本要求 Python 3.12+，且不能从安装目录本身运行
sh server/scripts/install.sh            # 默认装到 /opt/wherevercode-wherevercode/server/wherevercode
# 自定义位置：sh server/scripts/install.sh <INSTALL_DIR>
# 数据目录可用 V5_DATA_DIR 指定（默认 /var/lib/wherevercode-wherevercode）
```

脚本会暂存源码、生成 `config/env`（来自 `server/config/env.example`，
权限 600；数据目录 700），并在条件满足时（Linux + systemd + root，或
macOS + launchd）安装并启用服务。随后编辑 `config/env`，至少替换：

- `V5_BIND_HOST` / `V5_PORT`：监听地址与端口；
- `V5_DB_PATH`：SQLite 主库路径；
- `V5_TLS_CERT` / `V5_TLS_KEY`：TLS 证书与私钥（`--no-tls` 仅限本地测试）；
- `V5_PUBLIC_HOST`、`OAUTH_ISSUER`、`MCP_RESOURCE`：你的公开域名；
- 可选的 GitHub App 与 webhook 主密钥等，见 `env.example` 内注释。

`config/env` 可能含秘密，必须保持私有、绝不提交进仓库；`data/`、
`certs/`、备份与快照同样禁止提交。升级、备份、恢复脚本在
`server/scripts/`（`upgrade.sh` / `backup.sh` / `restore.sh`）；
恢复时源码与配对数据库集必须一起恢复，绝不原地覆盖线上数据库。
完整部署 / 回滚与冒烟验证（频道读写、任务认领、私聊）见
[`server/README.md`](../server/README.md)。

只读公开 MCP 入口（`/public/mcp`，OAuth 2.1 + PKCE、七个只读工具、
需在 App 内批准配对）见
[`docs/public-mcp-self-hosting.md`](public-mcp-self-hosting.md)；
它不是任何应用商店 / 插件目录的上架，公开令牌不能调用内部工具。

> 本文档作者未在本轮实际部署自托管实例：上述步骤按仓库脚本与配置样例
> 核对整理，真实部署验证为 `NOT_RUN`（见文末清单）。

## 常见问题与故障排查

**Releases 页没有 APK / IPA 可下？**
当前 `v0.5.20` 未附带二进制附件，这是已知现状，不是你找错了地方。
请从源码构建，或等待带附件的 release；不要用第三方转载包。

**Android 安装失败 / 无法覆盖升级？**
先核对：系统是否 Android 8.0+、架构是否 arm64、包名是否为
`wherevercode.agent`（debug 包是 `wherevercode.agent.ci`，数据隔离）、
新版本是否严格更高、签名是否与已装版本一致。签名不一致时停下来确认
来源，不要卸载重装了事（会丢数据，也掩盖来源问题）。

**切后台 / 熄屏后任务停了？**
Android 保活受电池策略限制：把 App 电池策略设为无限制、允许自启动，
并确认前台服务通知还在。仍被杀时记录机型、系统版本与复现步骤提 issue；
332 熄屏真机验证 `NOT_RUN`，不要假设已修好。

**iOS 装不上 / 过几天打不开？**
确认 iOS 17.0+；未签名 IPA 必须自签侧载，免费签名约 7 天过期需重签。
CI Artifact 保留 30 天，过期需重新构建 / 下载。iOS 不是前台主机，
不要按 Android 主机形态排查它。

**连接不上平台 / 频道列表为空？**
分平台先查配置：Android 公开构建的平台 hostname 与 channel ID
默认为空，须先在 App 里配置（自托管地址由部署者提供，频道 ID 由
部署者 / 频道管理员提供），不配置就连不上；iOS 确认预填的平台
地址没被改错、频道已在列表里点选。双端再看设置页的真实连接检查
结果与错误原文：地址是否 `https` 且可达、凭证是否有效。
`issue_agent_token` 服务端补丁未部署，App 内生成 Token 当前
不可用、会报「未知工具」类错误，这不是你配错了；当前只能在
「高级」区手工粘贴已有的 Agent Token（见上文阻塞说明）。
不要把令牌贴到 issue 或聊天里求助。

**Agent 显示在，但派工没回复？**
有凭据文件不等于已登录；先在设备上手动跑一次该 CLI 确认登录与额度。
网页 Agent 只有 Claude 单聊有真机回复记录，GPT / Gemini 为 `NOT_RUN`，
候选席位未真机验——没回复可能就是尚未接通，如实标注，不要反复重试
烧额度。

**自托管起不来？**
依次查：Python 是否 3.12+ 且含 `sqlite3`；`config/env` 占位符是否
全部替换；TLS 证书 / 私钥路径是否可读；端口是否被占用；数据目录
权限是否为 700、配置文件是否为 600。日志里不要打印令牌原文。

**提 issue 时带什么？**
App 构建号、平台（Android / iOS / 服务端）、预期与实际、复现步骤，
见 [`SUPPORT.md`](../SUPPORT.md)。切勿粘贴令牌、密码、私钥或私人对话。

## 验证记录与 NOT_RUN 清单

本轮（文档变更）实际核对：

- 版本与前置条件取自源码：`android/app/build.gradle.kts`
  （`minSdk 26` / `targetSdk 28` / `compileSdk 34` / 默认 `arm64-v8a`）、
  `ios/README.md`（iOS 17.0、未签名 IPA、7 天重签）、
  `server/scripts/install.sh`（Python 3.12+）、
  `server/config/env.example`（必填配置项）。
- 文内相对链接目标均在基线仓库树中存在（`LICENSE`、`SECURITY.md`、
  `SUPPORT.md`、`OPEN_SOURCE_CONFIGURATION.md`、`android/README.md`、
  `ios/README.md`、`server/README.md`、
  `docs/public-mcp-self-hosting.md`）；外部链接仅 GitHub Releases 与
  Sideloadly 官网（与 `ios/README.md` 既有链接一致）。
- 能力状态与任务基线说明一致：332 真机 `NOT_RUN`、Release `v0.5.20`
  无安装包、27 家未真机验只标候选。
- 平台连接口径按源码拆分核对：Android 公开构建 host/channel 为空、
  需用户手填（`OPEN_SOURCE_CONFIGURATION.md`），明确标为不满足
  零配置首次使用验收的当前阻塞；iOS 预填公开端点、频道列表自动
  拉取（`ios/README.md`）；`issue_agent_token` 服务端补丁尚待
  部署、未上线（`ios/README.md`「设置」），故双端 App 内签发
  当前不可用、手工粘贴现有 Agent Token 为唯一当前引导路径，
  与 `ios/README.md` 口径一致、无矛盾表述。

`NOT_RUN`（本轮未实测，不写通过）：

- Android APK 真机安装 / 覆盖升级 / 首次启动全流程；
- iOS 未签名 IPA 自签侧载与真机首启；
- 自托管服务端真实部署、升级、备份恢复演练；
- 332 四家频道 / 设置 / opencode / 熄屏真机功能；
- GPT / Gemini 单聊回复、opencode 经中继真活回复、NAT 打洞。

---

English summary: WhereverCode is Apache-2.0 open source and free to
self-host; you bring your own AI accounts/subscriptions. As of writing,
release `v0.5.20` has no downloadable APK/IPA attached, so the
reproducible path is building from source (Android 8.0+, JDK 17 /
SDK 34; iOS 17.0+, unsigned IPA sideloaded with your own Apple ID,
~7-day free-signing expiry; server needs Python 3.12+ and TLS).
On iOS the platform address is prefilled with the public endpoint
(editable; a saved address is never overwritten) and the channel is
picked from the auto-fetched list. On Android public builds
`platformHost` / `platformChannel` are empty by default, so you must
configure the platform hostname and channel ID in the app first
(for self-hosting, the deployer provides the address) — that is a
current requirement, not an optional fallback. **Zero-configuration
first use is therefore not yet met (a current blocker, not an
approved exception):** Android still requires hand-entering the
hostname / channel ID, and on both platforms the server-side
`issue_agent_token` patch is not deployed yet, so in-app token
generation is currently unavailable (an existing owner credential
cannot bypass the missing server tool) and manually pasting an
existing Agent Token is the only current bootstrap path. Product-side
fixes needed: prefilled endpoint + channel discovery (or QR / deep-link
pairing) on Android, and deploying `issue_agent_token` with a
credential-less pairing flow.
Build 332 real-device verification is `NOT_RUN`; unverified capabilities are labelled
experimental / candidate / unsupported, never as verified.
