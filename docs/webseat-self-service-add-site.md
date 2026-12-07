# 公开版自助加站（一期）

任务 272cfe8c 一期：让用户在 App 里自己填一个目录外站点，生成
网页席位。双端（Android + iOS）同构实现。

## 做了什么

### ① 名单数据化

- 内置目录不变（现为 Claude 一站，`WebSeatSite.all` / `WebSeatSite.ALL`）。
- 新增用户自定义条目 `WebSeatCustomSite`（名称 + 入口网址 + 登录网址），
  存本机独立键（iOS kv `webseats.custom-sites.v1`、Android
  SharedPreferences 同名键），界面标「自定义」。
- 删除互不影响：删席位不动条目；删条目会先删绑定它的席位，
  不动内置席位与其他条目。
- 「添加 Agent / 添加席位」里有「＋ 自定义站点（填网址添加）」表单；
  校验：名称非空、网址必须是带主机的 http(s) 地址，登录网址可空
  （空 = 用入口网址）。
- 自定义席位的平台身份由 App 生成（`web-custom-<随机>`），令牌照旧
  用机主凭证签发、只存本机钥匙串，流程与内置席位完全一致。

### ② 通用兜底驱动

- 目录外站点共用一份启发式驱动 `generic-web`：
  - 输入框：第一个可见、可用、非只读的 `textarea` /
    `input[type=text]` / `[contenteditable]`；
  - 输入：原生 value setter + input 事件（框架受控组件），
    contenteditable 走选区 + insertText，失败降级 paste 事件；
  - 发送：可见可用且 aria-label/文本/值命中
    /send|发送|提交|submit/i 的按钮，没有则合成回车兜底；
  - 抽取：候选消息块（`[data-testid*=message]`、`[data-message]`、
    `[class*=message/markdown/prose]`，兜底扫 main 下的叶子块），
    回复 = 相对发送前快照新出现的那一块（按出现次数判定，
    重复文本也算新）；完成 = 停止控件消失且正文连稳两次。
- 安全门不绕：新站出生三项实测全 false（verifiedSend /
  verifiedExtract / verifiedCompletion），状态「待实测」，引擎只
  登记跳过（probe-only）、平台登记 accepting=false，绝不自动应答。
- 验证动作产品化：席位卡上有「实测验证（一轮真实收发）」按钮——
  先在「打开 / 登录」里登录，再点实测；App 用本站页面真实问一轮，
  发送确认、回复抽取、稳定完成三个阶段逐项记账（后段失败也保留
  已达成的项，都是真观察到的），三项全过即晋升为可自动应答。

### ③ 驱动脚本可刷新（最小可用版）

- 驱动脚本从代码拆成数据：`WebSeatScriptSet`（probe / focusProbe /
  insert / send / sendEnter / confirm / extract / health 八段），
  内置版即版本 1；会话只经脚本集取脚本，不再直引站点常量。
- 脚本包 `WebSeatScriptPackage`：`{version, checksum, drivers:
  {driverId: {字段覆盖}}}`，覆盖按字段合并，未给的字段沿用内置。
- 完整性校验：checksum = SHA-256（小写 hex），覆盖一份双端逐字
  一致的规范串（`v=<版本>` + 驱动编号排序 + 八字段定序），
  双端有同一固定测试向量钉住算法。
- 拉取：App 启动时从平台端点同源的
  `/api/open/v1/webseat-drivers.json` 拉取；只装「校验通过且版本
  严格更新」的包；存储内容每次读都复验。任何失败（离线、404、
  坏包、旧包）静默回退当前脚本（内置版）。

## ③ 的边界（如实说明）

- **服务端发布端点尚未上线**：平台侧目前没有发布
  `webseat-drivers.json` 的接口/静态文件，App 拉取会 404 并回退
  内置脚本——客户端机制已就绪，服务端发布是后续工作。
- **校验和只是完整性校验，不是发布者签名**：它防传输损坏与误装，
  不防「有人能往端点写文件」级别的替换；真签名（如 Ed25519）留待
  服务端发布方案定版时一起做。本期威胁模型：端点本身是机主自己
  的平台（HTTPS），与 App 更新同信任级。
- 覆盖只作用于已知 driverId 的页面脚本，且只在该席位自己的
  WebView 里执行；脚本包不能新增驱动种类、不能改 App 代码路径。

## 验收口径

- 双端单测：自定义条目校验/增删与分离存储、旧记录 JSON 兼容、
  挑选器（新回复/只回显问题/重复块/空白）、脚本内容契约、
  校验和固定向量、安装门与回退。
- 真机走查：小米 12 上装 CI 包，自填一个目录外测试站 →
  内嵌打开 → 登录页到达 → 实测验证一轮收发三项全过 →
  频道 @ 席位自动应答（证据见任务交付）。
