# Hand 服务端协议（阶段 B，WhereverCode 远程设备 Agent 通信）

本文档是 App 侧 `core/mcp/HandClient` 与 VPS 侧 `server/hand_server.py`
之间的线协议。实现见 `hand_server.py`；测试见 `test_hand_server.py`。
协议思路参照老项目 `cross_device_mcp.py` / `cross_device_crypto.py` /
`cross_device_credentials.py`，源码全部自主写，不复用老代码。

## 传输与成帧

- TCP（Tailnet 内明文 TCP；认证/加密边界是密封信封本身，不另做 TLS）。
- 每帧 = 4 字节大端长度 + 负载；单帧上限 4MB。
- 一次调用一个新连接；一次 run 调用在连接上流式回 progress/result，
  终态后服务端关闭连接。

## 握手（明文 JSON，一帧来回，不执行任何操作）

App → VPS：

```json
{"type": "wherevercode_hello", "version": 1,
 "device_id": "<app 设备 id>", "public_key_b64": "<X25519 公钥 base64>"}
```

VPS → App（同 type/version，另附设备名、公钥、agent 列表）：

```json
{"type": "wherevercode_hello", "version": 1,
 "device_id": "<vps 设备 id>", "display_name": "<显示名>",
 "public_key_b64": "<X25519 公钥 base64>",
 "agents": [{"agent_id": "example-agent", "display_name": "Example Agent",
   "kind": "agent", "capabilities": ["dev"],
   "folder": "/workspace/example-project", "available": true,
   "repos": [{"path": "/workspace/example-project", "branch": "main",
     "commit": "a1b2c3d4e5f6"}]}]}
```

- `available` = 服务端检查过该 agent 可用（动态发现的 CLI Agent 经重试退避与四态判定，避免瞬态失败或版本升级误判）。
- 动态发现扩展字段（可选，向后兼容）：`source`（`agents-json` / `discovered` / `discovered+override`）、`binary`、`version`、`previous_version`、`probe_status`（`available` / `not_installed` / `not_logged_in` / `transient_failure` / `version_changed`）、`probe_reason`、`probed_at`、`models`、`selected_model`、`model_probe_source`。hello 顶层另附 `provider_probes` 列表汇报全部已知 CLI 探测目标状态。
- 应用层探活帧（明文 JSON，不写入 `paired_clients.json`）：客户端发 `{"type":"wherevercode_health","version":1}`，服务端回 `{"type":"wherevercode_health_ok","version":1,"device_id":…,"pid":…,"uptime_seconds":…,"agents_count":…}`，供看门狗检测进程假死。
- `repos`（P1 能力卡，2026-11-11）= 该 agent 工作文件夹的 git 检出
  信息（`[{path, branch, commit}]`，commit 为 12 位短哈希，只读
  `git rev-parse` 得来）；不是 git 仓库时为空数组；旧版服务端不发
  此字段，App 按未知处理，绝不编造分支/commit。
- hello 只交换公钥与 agent 列表；agent 列表不是秘密（执行仍需配对 +
  凭证），但绝不能仅凭 hello 就执行任何操作。

## 密钥推导（双方各自算出同一份密钥，不交换秘密）

- 会话密钥：X25519 + HKDF-SHA256，salt = SHA-256(两公钥排序后拼接)，
  info = `"wherevercode-cross-device/v1"`，输出 32 字节。
  互操作锚点：RFC 7748 §6.1 向量（Alice 私钥
  `77076d0a…92c2a`、Bob 私钥 `5dab087e…88e0eb`、共享密钥
  `4a5d9d5b…61742`）；Kotlin 侧 `RemoteCryptoInteropTest` 与 Python 侧
  `test_hand_server.py::test_rfc7748_vector` 双向锁定。
- 凭证签名密钥：HKDF-SHA256(sessionKey,
  salt = SHA-256(`"wherevercode-credential-signing/v1"`),
  info = `"wherevercode-credential-signing/v1"`, 32)。
- 密封：AES-256-GCM，输出 = 12 字节随机 nonce + 密文 + 16 字节 tag。

## 任务凭证（v2，与 App 侧 TaskCredential 同款）

- 线格式：Base64url(JSON)，其中 `v=2`，字段 `user_id / task_id /
  attempt / source_device_id / target_device_id / agent_id / folder /
  iat / exp / jti / scope{agent_id, folder} / epoch / goal_version /
  sig_b64`；`sig_b64` 是标准 Base64（去填充）的 HMAC-SHA256。
- 签名：HMAC-SHA256，密钥 = SHA-256(signingKey)，签名字节 =
  以下字段以 `|` 连接的 UTF-8：
  `user_id|task_id|attempt|source_device_id|target_device_id|agent_id|
  folder|iat|exp|jti|scope_agent_id|scope_folder|epoch|goal_version`。
- Hand 校验凭证的 Agent、来源设备、目标设备和文件夹。来源设备须与
  已批准的配对公钥及信封一致。控制快照仍提供 goal_version 和 epoch。

## 调用信封（密封帧内 JSON）

```json
{"type": "cross_device_tool_call", "version": 1, "seq": 1,
 "task_id": "…", "agent_id": "example-agent",
 "source_device_id": "<app 设备 id>", "target_device_id": "<vps 设备 id>",
 "folder": "/workspace/example-project", "action": "list|read|write|run|authorize_project_folder|get_artifact",
 "args": {"credential": "<v2 凭证>", "argv": "[\"agent\",\"example-agent\",\"在吗\"]",
          "timeout": "600",
          "control": "{\"goal_version\": 1, \"epoch\": 1}"}}
```

- `args` 全是字符串；`argv` 是 JSON 数组字符串；`timeout` 是秒数字符串。
- `authorize_project_folder` 的信封 `folder` 与凭证仍绑定到该 Agent
  已授权的目录；`args.folder` 是用户明确批准、且必须已存在的绝对目录。
  Hand 只在配对、密封信封和任务凭证通过校验后，将其 canonical 路径
  加入 `project_grants.json` 中该配对设备与 Agent 的授权列表；回执包含原样 `requested_folder`、`agent_id`
  和 canonical `folder`，客户端须校验回执对应本次请求；重复授权幂等，
  不接受相对路径或不存在的目录。
- `control` 是执行栅栏快照（JSON 字符串）：改目标/撤销后服务端
  goal_version / epoch 已涨，旧快照的调用以 `stale_goal_version` /
  `stale_epoch` 拒绝，旧执行不复活。
- run 的 argv 只接受两种：`["agent", agentId, 文本]`（调注册的 agent
  命令）与 `["__control__", pause|resume|stop|change_goal,
  operationId, 新目标?]`（控制在途进程）。不接受任意 shell 命令。

## 任务产物

- 带 `args.attempt` 的 `run` 向 Agent 提供一次性目录中的固定文件
  `delivery.bin`。支持单个不超过 1 MiB 的普通文件。Hand 在返回前保存
  终态回执，回包附带 `artifact_present`、Base64 数据和 SHA-256。
- `get_artifact` 使用相同任务、设备、Agent、目录和 `args.attempt`。
  它返回已保存的回执。响应丢失时可重试此调用，无需再次执行 Agent。
- Android 在应用私有 `task-artifacts` 目录原子落盘，在任务结果中记录
  文件名。纯文本旧版 Hand 回执仍可解析。

## 回包（密封帧内 JSON，type 三种，终态后服务端关闭连接）

```json
{"type": "cross_device_progress", "version": 1, "seq": 2,
 "task_id": "…", "agent_id": "example-agent",
 "source_device_id": "<vps 设备 id>", "target_device_id": "<app 设备 id>",
 "folder": "…", "action": "run",
 "args": {"message": "一行输出", "percent": "…"}}
{"type": "cross_device_result", "version": 1, "seq": 9, …,
 "args": {"output": "完整输出（截断至 20000 字符）"}}
{"type": "cross_device_error", "version": 1, "seq": 9, …,
 "args": {"code": "remote_controlled_stop", "message": "已按控制指令停止。"}}
```

- progress：run 的每行 stdout 各一条（App 侧记为任务步骤）。
- result：run 正常结束（退出码 0）或控制回执。控制回执的 output
  是 JSON：`{"control": "pause", "confirmed": true, "message": "…"}`；
  未在运行的控制回执 `confirmed: true`（no-op，不当错误）。
- error：code 与 message 见下表；服务端随后关闭连接。

## 错误码

| code | 含义 |
| --- | --- |
| `cross_device_not_authorized` | 未配对（PENDING）或配对已撤销 |
| `invalid_credential` | 凭证格式/签名不对 |
| `expired_credential` | 凭证已过期（TTL 900 秒） |
| `revoked_credential` | 凭证已被收回（当次运行被 stop/change_goal 撤销） |
| `wrong_task` | 凭证不属于本任务 |
| `wrong_target` | 凭证不属于本设备 |
| `wrong_folder` | 文件夹未授权给该 agent |
| `command_not_allowed` | 不支持的操作 / argv 格式不对 |
| `path_not_allowed` | 路径越界、文件太大或不可读 |
| `stale_goal_version` | 目标已变更，旧快照作废 |
| `stale_epoch` | 授权已变更，旧快照作废 |
| `agent_not_found` | 该设备上没有这个 Agent 或入口不存在 |
| `agent_timeout` | Agent 执行超时（已终止） |
| `remote_controlled_stop` | 运行被控制指令停掉（App 侧落 cancelled） |

## 执行语义（服务端）

- list/read/write：路径一律约束在凭证 folder 内（词法归一化后比较，
  `..` 逃出拒绝）；read/write 单文件上限 2MB。
- run：按 agents.json 的 command 模板启动子进程（`{prompt}` /
  `{task_id}` 占位替换），cwd = folder，stdout/stderr 合并流式回传；
  进程组启动（`start_new_session=True`），暂停 = SIGSTOP 进程组，
  继续 = SIGCONT，停止 = SIGTERM 进程组；change_goal = 停止旧进程 +
  服务端 goal_version +1，并撤销当次凭证（jti），新目标凭新凭证、
  新快照重新派发。
- 客户端断开：杀掉子进程，不再回包。
- 审计：`audit.jsonl` 只记元数据（task/agent/action/结果），绝不记
  凭证、密钥与命令正文密钥。
- 状态文件（`--state-dir`，默认 `~/.wherevercode/hand-server`）：
  `server_key.json`（0600）、`paired_clients.json`、
  `auth.json`、`agents.json`、`tasks.json`、`audit.jsonl`。

## 配对流程

1. App 发 hello → 服务端把该设备记为 PENDING（只存公钥）。
2. maintainer 在 VPS 上跑 `hand_server.py pair-approve <device-id>`。
3. App 用户在 App 内核对服务端指纹（`hand_server.py fingerprint`
   输出的 SHA-256）无误后确认配对。
4. 之后该设备的密封调用才会被受理；未配对设备的密封调用直接断开，
   不回包、不泄露原因细节。

## 设备侧轮次状态回报（监督三期）

实现见 `server/hand_turn_reporter.py`，集成于 `server/hand_server.py`，
遵循 `docs/SUPERVISION_PHASE3_DESIGN.md`：

- **上报通道**：当 `serve` 配置了 `--platform-url` 与 `--device-token`
  （或环境变量 `WHEREVERCODE_PLATFORM_URL` / `WHEREVERCODE_DEVICE_TOKEN`）
  时，Hand 以设备令牌（`Authorization: Bearer <device_token>`、
  `X-Device-Id`、`X-Idempotency-Key`）经 HTTPS POST 发往平台接收端
  （默认路径 `/api/open/v1/hand/turn-reports`；自托管自签证书可通过
  `--platform-ca-cert` 指定 CA）。
- **报告模式**：按设计基线 §2.3 / §2.4 组装“设备汇总 + Agent 明细”
  JSON（含 `schema_version`、`report_id`、每设备单调递增 `sequence`、
  `reported_at`、`device`、`device_summary` 与 `reports[]` 中各 Agent
  独立的 `agent`/`task`/`turn`/`progress`/`health`）。
- **节奏与离线队列**：状态迁移立即报、可核验步骤完成逐步报、心跳默认
  30 秒报；每设备 `sequence` 与未确认队列原子落盘于 `state-dir` 下的
  `turn_reporter_state.json` 与 `turn_report_outbox.json`，断网指数退避
  重试，重发保持原 `report_id` 与 `sequence`，不丢不重。
- **硬口径**：轮次状态仅作监督视图展示叠加层，不回写任务状态机；
  `progress.percent` 只在开工声明了可核验步骤清单（通过 `args["steps"]`
  或 stdout 结构化行 `@@HAND_TURN@@ {"event":"steps_declare","steps":[...]}`
  及 `step_done`）时按 `round(100 * steps_done / steps_total)` 计算，否则
  必须为 `null`，严禁用耗时、租约比例或输出长度推算。

## 设备控制（吸收 power-king 独有能力）

Hand 吸收 power-king（gpt-bridge）与 Hand 不重叠的四块能力：
屏幕/GUI（`screen_capture/click/type/key/scroll/drag`）、窗口
（`window_list/app_activate`）、设备自报（`device_status/
device_capabilities`）、事件队列与心跳（`events_list/events_ack/
events_test/agent_heartbeat`）。文件/Agent/任务类能力 Hand 本来
就有，不重复。任意 shell（power-king 的 `device_exec`）不吸收：
Hand 只跑注册 Agent，不开任意命令面。

入口复用既有已认证通道，不另开公网口：

- MCP stdio 工具（`hand_server.py mcp`，本机可信调用方）；
- `wherevercode_device_admin` 密封动作（已配对 APPROVED 客户端），
  动作名同上，结果走 `wherevercode_device_admin_reply`；
- hello 回包新增可选字段 `device_control`（能力自报，旧 App 忽略）。

安全口径：GUI 写动作必须 `confirmed=true`（MCP 侧参数名
`confirm`），否则结构化拒绝；每次调用写审计且绝不记输入文本；
后端缺失/无权限如实报 `unavailable`。后端：macOS
screencapture + 内嵌 Swift CGEvent helper（首次编译到 state-dir
缓存）+ osascript 窗口；Linux xdotool + scrot/gnome-screenshot/
import + wmctrl；Android 优先无线调试 adb 自连
（`adb shell /system/bin/input|screencap|dumpsys`，shell uid 才有
截图/注入权限；Termux App uid 直连会被 Android 拒）。adb 目标
（含回环）必须过本机身份校验才认：序列号双方一致，或序列号
缺失时指纹+android_id 双因子一致，证据不足拒绝；用户声明目标
（env/配对落盘）优先且只认声明目标，无声明时自动候选恰好一个
才考虑、多个拒绝擅自挑选。截图与输入分别实测（exec-out
screencap 验 PNG、input keyevent 0 验注入），不用身份探针推断
全部能力；root/shell 直连同样真跑探针。hello/device_status
不等待 adb 探针（返回缓存/占位、后台单飞刷新，失败缓存 10 秒
快速重试），真正执行动作才同步探。无 adb 时直连 `/system/bin/*`
绝对路径且过真权限探针才报 available，不再只看二进制存在。
`adb_pair` 动作（confirmed=true）用无线调试配对码在本机配对+
连接：`connect_target` 必填且与 `pair_target` 同主机（只许端口
不同），自证只针对本次 connect_target，失败断开并清落盘；配对码
走 stdin、不落盘、不进审计，只落盘 connect target；输入仅 ASCII；
其余平台如实不可用。事件与心跳落 state-dir 的
`device_events.json` / `device_heartbeats.json`，心跳超时
600 秒生成去重的 `heartbeat_missed` 事件。

## Hand 自更新（update_hand，可同批带 acp_client.py）

入口：`wherevercode_device_admin` 密封动作 `action="update_hand"`，
须 `confirmed=true`，`args.phase` 三段式：

- `stage`：`args` 需 `content_b64`（Base64url）+ `sha256` + `version`
  （= sha256 前 12 位）。可同批带 acp_client.py：另加可选
  `acp_content_b64` + `acp_sha256`（必须同时提供或都不提供；可选
  `acp_version` 若提供须等于 acp_sha256 前 12 位）。两份载荷都验
  大小上限（各 2 MiB）、sha256 与 Python 语法，全部通过才暂存到
  live 同目录 `hand_server.py.new` / `acp_client.py.new`；任一失败
  不留半套暂存、不动正在跑的版本。旧 App 只发 hand 本体时保持兼容，
  且服务端会清掉上一轮遗留的 `acp_client.py.new`，避免新 hand 与
  陈旧 acp 拼套。回复 `{"staged": true, "version", "size"}`，带 acp
  时另加 `{"acp_version", "acp_size"}`。
- `apply`：先把备份落齐再原子替换（acp 先、hand 后，hand 替换失败
  则 acp 恢复原样，不留半套；只有确认 acp 已恢复旧版本、或原本
  不存在且已确认删除后才清 journal/watchdog，恢复失败保留两者并
  明确报「回滚失败」）。备份为 `hand_server.py.bak-<更新前
  hand 版本>` 与同后缀 `acp_client.py.bak-<同后缀>`；更新前本无
  acp_client.py 时落 `acp_client.py.bak-<后缀>.absent` 标记。随后
  stage 最后原子写事务 manifest（state dir
  `update-transaction.json`，含 txn id 与两份 sha），apply 校验
  manifest 与暂存文件一致才继续；apply 在第一次替换前先写
  phase=applying journal 并启动看门狗，两份 replace 之间中断/断电
  时，启动恢复（serve 入口）与看门狗都凭 journal 原子恢复两份
  备份并验旧版本，恢复失败保留 journal/watchdog 不报成功；新版
  健康启动后清 journal。随后回包、退出重载；新版起不来时看门狗
  把 hand 与 acp 一并恢复（.absent 时删掉新装的 acp）。回复 `{"applied": true,
  "version", "backup"}`，带 acp 时另加 `{"acp_version", "acp_backup"}`。
- `rollback`：按 `args.version`（可选）或最新 `.bak-*` 恢复 hand，
  同后缀 acp 备份在则一并恢复、`.absent` 标记在则删掉新装的 acp、
  两者皆无（旧 App 只更新本体的那次）则 acp 不动。回复
  `{"rolled_back": true, "backup"}`，恢复了 acp 时另加
  `{"acp_backup", "acp_version"}`，删掉 acp 时另加 `{"acp_removed": true}`。

hello 回包另带可选 `acp_version`（同目录 acp_client.py 内容
SHA-256 前 12 位；没装 acp_client.py 时不带此字段），App 凭
`hand_version` + `acp_version` 判断两件套是否都已同步到位。

## 内置非 ACP 适配（默认表）

`DEFAULT_NON_ACP_ADAPTERS` 内置两个真实非 ACP CLI（用户
`non_acp_adapters.json` / `WHEREVERCODE_NON_ACP_ADAPTERS` 同 id
可覆盖）：

- `aider`：探针 `aider --version`；运行
  `aider --no-suggest-shell-commands --no-detect-urls
  --no-auto-commits --message {prompt}`（单条非交互 fail-closed，
  绝不 `--yes-always`，env `AIDER_YES_ALWAYS=false`），模型走
  `--model <model>`。已装但无模型/凭证证据时
  `installed=true, available=false,
  probe_status="installed_unverified"`，不冒充可运行。
- `ollama`：探针 `ollama --version` + `ollama list` 列本地已拉
  模型；运行 `ollama run {model} {prompt}`。探不到已拉模型（未
  pull / 服务没起）时 `available=false`，不显示可用。

没装的 CLI 探针如实 `probe_status="not_installed"`、`available=false`。
Copilot CLI 已有 ACP 注册（`github-copilot-cli`，`copilot --acp`），
不在非 ACP 默认表重复造席位。

## 通用模型切换（ACP session/set_model）

所有 ACP Agent 共用同一套，不做厂家专有分支：

- **清单来源**：Hand 从 ACP `session/new` 回包的模型状态学习可选
  模型（标准 `models.availableModels/currentModelId`，兼容
  `configOptions` 里 category/id 为 `model` 的选项），以及
  `session/update` 的 `current_model_update`。`currentModelId`
  只表示当前模型状态，不是可选清单：清单只能来自
  `availableModels` 或 model `configOptions` 的 `options`；
  current-only 时清单为空，双端不展示选择器。发现阶段若尚无清单，
  节流（每 Agent 每小时至多一次）开一个临时会话学习，探测后显式
  `session/close` 清理临时会话再关客户端，失败不影响
  Agent 可用性。App 侧选择按 Agent 记：只归一合法设备复合 ID
  （`<deviceId>:<adapterId>` 与记录对得上）实现跨设备共用，
  其他命名空间的带冒号 ID 原样隔离。清单缓存进发现记录，hello 的每个 Agent 带
  `acp_models`（`[{modelId,name}]`）、`models`（id 数组，兼容旧
  字段）与 `selected_model`（当前模型）。
- **切换透传**：App 单聊选模型后，run args 带 `model_id`；Hand 在
  ACP 会话建立后、`session/prompt` 前调 `session/set_model`
  （`{sessionId, modelId}`）。已是当前模型不重复调用；切换失败
  明确报错终止本轮，绝不静默用旧模型冒充已切换。未选模型不下发
  `model_id`，用 Agent 默认。
- **结果回填**：`cross_device_result` args 带 `acp_models_json`
  （清单 JSON 字符串）与 `acp_current_model`，App 据此刷新选择器；
  同一对话的缓存会话记住当前模型，换模型在下一轮生效。

## ACP 全功能面（v1）

Hand 作为 ACP client 实现 v1 稳定面：`initialize`（宣告
fs/terminal/elicitation 能力）、`authenticate`、`logout`、
`session/new|load|resume|fork|list|close|delete`、
`session/prompt`（text/image/audio/resource 内容块）、
`session/cancel`、`$/cancel_request`、`session/set_mode`、
`session/set_model`、`session/set_config_option`；反向请求
`session/request_permission`（`permission_policy=deny` 时一律
cancelled，默认 auto 选首个 allow）、`fs/read_text_file`、
`fs/write_text_file`（授权工作区边界内）、
`terminal/create|output|wait_for_exit|kill|release`（cwd 限授权
工作区、输出有界截断；`outputByteLimit` 由服务端硬钳制在
1KiB–4MiB，超大钳到上限、负数钳到下限、非法类型显式报错）、`elicitation/create|complete`
（无回调时 cancel，不假装用户已答）。

`session/update` 按 kind 分流：只有 `agent_message_chunk` 是
答复文本；thought/plan/tool_call/available_commands/
current_mode/config_option/session_info/usage 以结构化
`acp_event` 随 `cross_device_progress` 发给 App，双端格式化为
一行过程摘要，不混入正文。run 的 `acp_options`（JSON 字符串）
可带 `session_op/session_id/mode_id/model_id/config_options/
prompt_blocks/permission_policy/additional_directories`；结果 `acp` 字段带
sessionId/modes/models/configOptions/stopReason/usage/events。
语义：未知 `session_op`、生命周期操作缺 `session_id`、非法
`permission_policy`（含显式空字符串/null，只有缺失字段才默认
`auto`）一律显式报错，禁止静默回退 `session/new` 或默认策略；
同一对话缓存会话每轮重新应用本轮 `permission_policy` 与
mode/model/config，生命周期操作（list/close/delete/logout/
load/resume/fork）不被缓存绕过，close/delete 命中缓存会话或
logout 时清缓存并关客户端；`additional_directories` 逐项过
授权项目目录检查（越权拒绝），通过后透传
`additionalDirectories` 并扩展 fs/terminal 授权根；
`terminal/kill|release` 与客户端 close 保证整个进程组真退出
（SIGTERM 后轮询确认进程组消失，超时强杀 SIGKILL 再轮询确认，
leader 先退出而子进程忽略 SIGTERM 同样处理，僵尸成员视为已退出），
release 只在进程组确认消失后才删记录，未确认抛错并保留记录。
实验面（providers/nes/document/mcp/message、v2 Preview）未实现，
不宣告、不假装。
