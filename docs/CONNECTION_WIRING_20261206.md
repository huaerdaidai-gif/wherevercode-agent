# 连接层接线盘点与收敛（任务 74c00bc7，2026-12-06）

基线：app 仓 main b4368f3f；平台仓 main 7dac5924（含 ee18af58，立单后 main 前移，配对分支从 7dac5924 建）。

## 一、盘点表（改前）

### iOS
| 项 | 存储/来源 | 写入方 | 读取/显示面 |
|---|---|---|---|
| 平台地址 | AppSettings.platformBaseURLString → UserDefaults `wherevercode.platformBaseURL`（SettingsStore） | SettingsView 表单 | 连接管理页、账户设置页、MCP 检查屏、SettingsView |
| 频道 ID | AppSettings.channelID → UserDefaults `wherevercode.channelID` | SettingsView 点选/手填、AppState.loadChannels 自动选中 | 频道与任务各链路 |
| 平台凭证 | KeychainStore（service wherevercode.agent / account platform-agent-token） | AppState.saveToken（SettingsView 粘贴、签发回存、MCP 检查屏粘贴——两处可写） | AppState.hasToken |
| 仓库授权 | KeychainStore accounts github-token / gitlab-token / gitee-token | 设置页 RepoAuthorizationSection 直连 KeychainStore | 仓库授权页、连接管理页（平铺同节） |
| 连接状态 | AppState.refreshConnectionStatus() 唯一计算 → connectionStatus | App 启动/保存/手动重检 | 显示口径多头：连接管理页自算「地址状态/平台状态」两行、账户设置页自算 validation 行、MCP 检查屏自带四态徽章、SettingsView 自算 tokenSectionStatus |

### Android
| 项 | 存储/来源 | 写入方 | 读取/显示面 |
|---|---|---|---|
| 平台地址 | 三源回落：SharedPreferences `platform_connection.platform_host`（PlatformConnectionStore）→ 第一条平台 Agent 记录 platformHost（AgentStore）→ BuildConfig.PLATFORM_HOST（公开构建为空） | 保存时双写（Agent 记录 + prefs） | resolvedPlatformHost() 全局唯一解析，但写有两处 |
| 频道 ID | SharedPreferences `team_channel_prefs`（active + local/cloud 分层三键）+ 内存 teamChannelActiveId + PlatformAgent.PLATFORM_CHANNEL_ID 写死回落 | 频道选择/手填 | 频道 feed、设置摘要 |
| 平台凭证 | PlatformAgentCredentialStore（BrainKeyStore 加密存储，ref `platform-agent:platform-token`） | 设置 TOKEN 块粘贴、平台 Agent 表单 | hasSavedPlatformToken() |
| 仓库授权 | GitHostCredentialStore（Keystore，按 GitHost 枚举） | 设置 REPOS 块 GitHostAuthRow | 同上 |
| 连接状态 | 无单一事实源：refreshPlatformConnectionSummary（5 行，连接状态取频道 feed 状态）、refreshPlatformConnectionFormStatus、refreshPlatformTokenStatus（按「有凭证+有地址」推断，与 iOS 真实探测口径不一致）、控制台服务连接卡自算 | 多处 refresh* | 设置摘要块、TOKEN 块、控制页卡 |

## 二、收敛（本单落地）

共同口径（双端一致）：
- 连接状态只给三行人话：连到哪（平台地址/未配置）、通不通（连接状态）、凭证（已保存/未保存）。每端只有一个拼装点：iOS = PlatformConnectionSummary（AppState.connectionSummary），Android = PlatformConnectionSummary.lines()。
- 删除的重复口径：iOS 连接管理页自算的「地址状态」「平台状态」行删除（5 行→3 行）；Android 摘要块「地址状态」「平台状态」两行删除（5 行→3 行）。
- 编辑面收敛：iOS 平台凭证粘贴框只保留高级层（SettingsView）一处，MCP 检查屏的粘贴框删除、改为只读三行 + 跳转连接管理；Android 地址/凭证编辑只在「高级设置」组（原 TOKEN 块改名）。

各端细项：
- iOS：地址/凭证存储本就单一，不动存储；仓库授权从连接管理页平铺改为一行汇总 + 二级页（RepoAuthorizationView 既有）。
- Android：平台地址改为单写——savePlatformConnectionAddress 只写 PlatformConnectionStore；Agent 记录中的 platformHost 降为只读回落（旧版本写过的值继续可读，迁移兼容），PlatformConnectionStore KDoc 写明唯一写入方。构建默认（BuildConfig）是打包期注入、非用户配置，保留为最后回落并在盘点中标注。
- 多平台档案：双端现状均为「单地址 + 单凭证」单档案模型，没有多档案列表（2026-11-21 定的多档案自由切换在双端均未落地）。本单不虚构档案列表：在盘点中如实标注为缺口，当前档案唯一生效这一条与现状一致；多档案另行立单。

## 三、页面重组（改前 → 改后）

连接管理页（双端同构）：
- 改前：一节平铺——状态 5 行 + 仓库授权三节（各带 token 粘贴框）+「平台连接与令牌签发」入口（进去是地址/凭证手填大表单）。
- 改后：三组——①「连接平台」：状态三行 + 未连接时两个大入口（扫码连接已有平台＝主路径、在本机使用＝诚实待开发引导）；②「代码仓授权」：一行汇总（各站 已配/未配）+ 进二级页配；③「高级设置」：手动地址、凭证粘贴、频道点选/手填、令牌签发、内网服务全降此层。第一屏零地址/Token 输入框。

## 五、第 2 轮返工（审查 70b1109d，2026-12-06 夜）

三项阻断补齐，双端同改：
1. **局域网发现点选**：平台起 UDP 48765 响应器（见平台分支说明）；App 广播探测 `WHEREVERCODE-DISCOVER/1`，回告 JSON `{"type":"wherevercode-platform","version":1,"name":...,"base_url":"http://<lan-ip>:<port>","requires_pairing":true}`。连接管理页进连接管理组即自动搜一次，点结果行即进配对码输入。探测与回告不含任何凭证。
2. **配对码输入入口**：连接平台组主入口之一。平台取点选/唯一发现结果，多平台先选平台；输码后走同一 redeem 端点与客户端（iOS PairingRedeemClient / Android PairingRedeemClient），成功收尾与扫码/粘贴共用。码格式先验 `pair_` 前缀。
3. **扫码降级**：扫码不再是前台主入口。连接管理第一屏主入口改为「发现附近的平台」＋「输入配对码」；扫码与粘贴配对链接并列进新增「更多方式」组（功能保留、流程不动）。

页面结构（改后，双端同构）：
- 「连接平台」：状态三行 + 发现附近的平台（主按钮）＋发现结果列表（点选进输码）＋输入配对码 ＋ 在本机使用；已连接时为重新检查连接＋当前频道。
- 「代码仓授权」：一行汇总＋二级页（不变）。
- 「更多方式」：扫码连接、粘贴配对链接（功能保留）。
- 「高级设置」：手动地址、凭证与令牌签发（不变）。

## 四、扫码配对契约

- 签发（平台，owner 工具 create_pairing_code）：生成一次性配对码 `pair_…`，服务端只存哈希，默认 10 分钟过期、用后作废；可附带平台地址组成配对链接 `wherevercode://pair?u=<base64url(平台地址)>&c=<配对码>`（二维码内容即此链接）。
- 兑换（平台，未认证 HTTP POST /api/open/v1/pairing/redeem，配对码本身即凭证）：校验哈希/时效/未用 → 原子作废 → 复用既有 create_agent_token 签发路径发正式令牌 → 令牌明文只在兑换响应里出现一次。
- App：扫码（iOS AVFoundation / Android Camera2+ZXing）或打开配对链接（深链）或粘贴链接 → 自动写地址 → 兑换 → 存凭证 → 刷新连接状态，全程零打字；失败按 404/410/网络给人话错误。
