# 统一自定义网页席位模型

## 模型

- 公开版所有网页席位统一从“自定义站点”入口添加。已知站点预设只预填
  名称/网址并识别驱动定义，不再形成特殊身份模型。
- 一个平台账号 = 一个稳定席位；手机、平板、Mac 只是同一席位的实例。
- 站点定义保存在服务端并跨设备同步；登录态只留在各设备自己的网页
  配置中。密码只在服务商网页输入，App 与服务端都不接收、不保存密码。
- 同一平台多个账号用“账号备注”区分。备注是标签，不是密码；无备注的
  已知站点使用固定席位 ID，有备注时派生带短哈希的稳定 ID。未知站点按
  origin（有备注时含备注）派生稳定 ID，不再生成随机 `web-custom-*`。
- 职责三档：审查（`review` / `worker_review`）、开发
  （`dev` / `worker_code`）、聊天（`chat` / `worker_chat`）。
- 连接器、频道 @、领单、提交、审计使用同一席位身份。没有已验证自定义
  MCP 连接器的站点只能聊天/审查回帖，不能宣称可真领单提交。

## 预设与实测门

预设不是硬上限，自定义入口不限名单。当前目录按地区覆盖 31 个候选：

- 北美：Claude、Gemini、GPT Chat、Meta AI、Grok、Microsoft Copilot、
  Perplexity、Poe、Pi、You.com、Cohere Coral。
- 欧洲：Mistral Le Chat、Aleph Alpha、HuggingChat。
- 中东：Falcon / TII、G42。
- 印度：Krutrim / Kruti、Sarvam。
- 日本：Sakana Chat、rinna。
- 韩国：NAVER HyperCLOVA X / CLOVA、Kakao AI。
- 东南亚：Sea AI。
- 以色列：AI21。
- 中国：豆包、DeepSeek、通义千问、Kimi、智谱清言、文心一言、腾讯元宝。

实测等级只有三档：

- `verified_driver`：Claude，专用内嵌驱动已实测。
- `connector_verified_embedded_unverified`：Gemini，连接器已实测，
  内嵌通用驱动仍须过四门。
- `candidate_unverified`：其余全部候选。包括无公开聊天网页、只有企业/
  API/应用入口的平台；预设只预填名称/网址并识别身份，出生
  `ready=false`、`observe_only`，不得标可用。

通用驱动席位出生只观察。登录、发送、抽取、完成判定四门全过后才
自动应答；任一门未过都不抢答。没有已验证连接器的站点只能聊天/
审查回帖，不能真领单提交。

## 当值语义

- 统一席位未设当值：全部实例待命，不自动应答。
- 只有当值实例可触碰输入框并生成；待命实例在门禁处直接返回。
- 当值查询失败：失败关闭，不猜测自己当值。
- 当值设备离线：默认不自动切换，服务端认领返回 `duty_offline`，
  由机主在 App 中改选。取消当值即回到全部待命。
- 生成中途改当值不打断已持有认领的实例；新消息按新当值执行。
- 每实例使用独立网页线程/上下文；任务上下文从平台任务与频道恢复，
  防止同账号跨设备串话。

## 安全

- 入口/登录网址只允许 HTTP(S)；公网站点必须 HTTPS，HTTP 只保留给
  本机/局域网。拒绝 URL 内用户名/密码、控制字符、危险 scheme、
  链路本地/组播地址；服务端从不抓取用户填写的网址。
- 已有稳定 ID 只有机主显式 `adopt_existing=true` 才能收养，防自定义
  网址劫持既有席位。
- 别名合并只允许机主执行；旧/目标任一带 owner/coordinator 权限即
  拒绝，防旧 worker 令牌借别名获得特权。旧身份有进行中任务时拒绝
  合并；排队/阻塞任务、频道成员、实例、当值指针迁到目标，终局历史
  保留旧 ID，审计保留合并事件。旧令牌经别名解析到目标身份。
- 站点 upsert、别名合并、当值设置/清除均写审计。

## 生产迁移顺序（合并部署后，仍须机主逐项批准）

本分支不执行以下任何生产动作。

1. 备份生产库，部署服务端与双端包，确认新表与工具可见。
2. Gemini：以审查职责 upsert Gemini 站点并显式收养既有 `gemini-web`。
   注意这会把其角色从 `dev,review` 收窄为 `review`、工具档从
   `worker_code` 改为 `worker_review`。随后把内嵌旧
   `web-custom-*` 与 Mac 桥 `gemini-chat` 逐个别名合并到
   `gemini-web`，在 App 中选定当值实例，再做频道 @ 与审查领单实测。
3. GPT：新建/收养普通 worker 席位 `gpt-web`；现有特权协调身份
   `chatgpt` 不并入、不降权、不混用。Mac 桥 `gpt-chat` 与内嵌旧
   `web-custom-*` 只在确认其无特权且机主批准后合并到 `gpt-web`。
   正式协调审查继续走 `chatgpt`，网页聊天/审查回帖走 `gpt-web`。
4. Claude：upsert 并收养 `claude-web`；`claude-chat` 仅在确认无特权、
   账号可用且机主批准时合并。账号不可用时不登录、不测试、不设当值。
5. Grok/豆包/DeepSeek/千问/Kimi/Meta AI：先建定义与实例登记，
   保持 observe-only，逐站过四门后再允许自动应答；连接器能力逐站
   单独实测，不由聊天成功推导领单能力。
6. Mac 四桥按 `tools/webseat-bridge/README.md` 接入门禁；重启生产桥
   须机主批准。桥身份迁移与当值设置完成前不要启用新门禁。
7. 回滚：停止新包自动应答并取消当值；服务端回滚代码前保留
   `web_seat_sites` / `web_seat_aliases` 表与审计。别名合并不可简单
   删除旧行回滚，须按审计逐项恢复成员/实例/任务指针。

## 已知边界

- `server/src/platform.py` 是旧部署示例副本，本分支只改现行
  `server/platform.py`，未双写示例副本。
- worker_code 与 worker_full 当前工具集相同：同一身份既要连接器领单
  又要实例登记/心跳/认领/当值查询，席位运行工具因此进入开发档。
  合并前应由机主确认这一权限面，或另拆更窄的开发档。
- 双端真机登录与各站四门、Mac 桥重启验证均未在本分支完成。
