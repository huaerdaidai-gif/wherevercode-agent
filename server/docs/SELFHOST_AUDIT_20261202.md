# V5 平台服务端自托管前置审计（2026-12-02）

只读审计。对象是本机生产目录里的现行部署，对照私有仓
`wherevercode-v5-platform` 的 `main` `69b703223ac3be0c0f1a54f5806d7092d3b1767a`
（2026-12-02 07:58 +0800，合并 `feat/wake-webhook-autofeed-20261202`）。
没有改生产代码，没有重启服务，没有写生产库。本报告不写真实令牌、域名、
地址、人名或生产绝对路径。下文记号：

- `[prod]`：本机生产部署目录的绝对路径
- `[public-ip]`：文档与回退逻辑里的公网地址
- `[prod-origin]`：OAuth 发行者使用的生产 HTTPS 源
- `[prod-mcp]`：MCP 资源标识（`[prod-origin]` 加固定路径）
- `[rfc1918-bind]`：systemd 单元里的绑定地址（网卡 `ens17`，不是 tailnet）
- `[owner]`：机主称呼（源码注释里的真人名）

## 结论

1. 生产目录不是 git 检出。其中属于 `main` 的 82 个文件与 `69b70322` 逐字节一致，0 个不一致。另有 15 个 git 文件（README、契约、runbook、`.gitignore`）没有放进生产目录。
2. 运行中的 `v5-platform.service` 用系统 Python 3.12.3 直接跑 `v5_platform.py`。进程会加载的代码没有第三方 Python 包。
3. 唤醒引擎不在 `main`。生产盘 `wake/` 里 6 个源码文件与私有仓分支 `task/e5823b605b7c4d84952f3293c086d693` 的 `8c37b92841cdd973c55df49234deaa8aa61fc975` 逐字节一致。`main` 上 `test_mcp_wake_real.py` 钉死的引擎哈希对不上这块生产文件。
4. 源码里没有可用的真实令牌字面量。公开前必须清掉的是公网地址、生产域名、生产绝对路径和机主称呼。源码与部署单元里都没有 tailnet 地址（无 `100.64.0.0/10`，无 `*.ts.net`）。
5. 没有 `LICENSE`，没有 vendored 第三方树。空库没有独立迁移目录：打开 `Store` 或 `AgentWakeEngine` 时当场建表并做列补齐。

公开仓 `wherevercode-agent` 本次没有访问、没有推送。

## 1. 源码清单

记号：进包 = 自托管包 `server/v5/` 应包含；排除 = 不得进入公开包；待定 = 要机主定去留。
「进包」只表示归类，不表示可以原样公开。第 4 节的项要先改掉。

核对：对 `main` 的每个路径做 SHA-256，再对生产目录同相对路径比对。

### 1.1 进程会加载（进包，运行时）

`v5_platform.py` 的 `main()` 会构造 `Store`、`SeatRegistry`、`PersistentPlatformAdapter`。
`WebhookWakeOutbox` 被 import，但 `main()` 不实例化它。

| 路径 | 归类 | 说明 |
|---|---|---|
| `v5_platform.py` | 进包 | HTTP/MCP/频道/任务/SQLite 入口。版本常量 `1.3.0` |
| `v5_oauth.py` | 进包 | 自带 OAuth 2.1 授权码桥 |
| `v5_seats.py` | 进包 | App 席位与派发 outbox |
| `v5adm.py` | 进包 | 本机管理命令（发令牌、列任务）。不是常驻进程 |
| `p4_dispatch.py` | 进包 | AWM 派发票据的持久化包装 |
| `awm/__init__.py` | 进包 | 包初始化。`from awm...` 会加载 |
| `awm/webhook_wake_outbox.py` | 进包 | 被 import。现行 `main()` 不建表、不投递 |
| `awm/platform_adapter.py` | 进包 | 进程通过 `p4_dispatch` 加载 |
| `awm/evidence.py` | 进包 | 同上。打开 `data/awm/evidence.db` |
| `awm/keys.py` | 进包 | 同上 |
| `awm/relay.py` | 进包 | 同上。打开 `data/awm/relay.db` |
| `awm/statemachine.py` | 进包 | 同上 |
| `awm/store.py` | 进包 | 同上。打开 `data/awm/arbiter.db` |

### 1.2 同仓库库，服务进程不 import（进包，库）

这些模块有自己的测试，也可被 `python3 -m awm.mcp_run` 一类入口使用。
它们用独立的 sqlite 文件（调用方传入的 state 目录），不在 `v5.db` 里建表，除非测试把它们指到同一个库。

| 路径 | 归类 |
|---|---|
| `awm/mcp_action_journal.py` | 进包 |
| `awm/mcp_capability_audit.py` | 进包 |
| `awm/mcp_checkpoint.py` | 进包 |
| `awm/mcp_event_inbox.py` | 进包 |
| `awm/mcp_loop.py` | 进包 |
| `awm/mcp_owner_gate.py` | 进包 |
| `awm/mcp_recovery.py` | 进包 |
| `awm/mcp_run.py` | 进包 |
| `awm/mcp_scope.py` | 进包 |
| `awm/mcp_seat_health.py` | 进包 |
| `awm/mcp_supervisor.py` | 进包 |
| `awm/mcp_transport.py` | 进包 |
| `awm/mcp_wake_adapter.py` | 进包 |
| `awm/mcp_wake_authorization.py` | 进包 |
| `awm/mcp_wake_consumer.py` | 进包 |
| `awm/mcp_wake_dispatch.py` | 进包 |
| `awm/mcp_wake_gate.py` | 进包 |
| `awm/mcp_wake_intent.py` | 进包 |
| `awm/mcp_wake_reconcile.py` | 进包 |
| `awm/mcp_wake_service.py` | 进包 |

### 1.3 测试与证据脚本（进包，测试）

48 个 `test_*.py` 全部进包。它们只用标准库和本仓库模块。
`test_mcp_wake_real.py`、`test_owner_wake_chain.py` 在没有 `WC_WAKE_SOURCE` 时跳过真引擎。
`pagination_walk_evidence.py` 是分页走查脚本，不是迁移，进包（测试脚本）。

`test_coordinator.py`、`test_coordinator_decide.py`、`test_coordinator_decide2.py`、
`test_coordinator_defectfix.py`、`test_coordinator_remediation.py`、
`test_coordinator_rework.py`、`test_coordinator_round3.py`、
`test_event_binding.py`、`test_event_consumption_e2e.py`、
`test_evidence_binding.py`、`test_execution_generation.py`、
`test_mcp_action_journal.py`、`test_mcp_capability_audit.py`、
`test_mcp_checkpoint.py`、`test_mcp_event_inbox.py`、`test_mcp_https.py`、
`test_mcp_https_process.py`、`test_mcp_loop.py`、`test_mcp_owner_gate.py`、
`test_mcp_owner_https_process.py`、`test_mcp_process.py`、
`test_mcp_query_token_auth.py`、`test_mcp_recovery.py`、`test_mcp_run.py`、
`test_mcp_seat_health.py`、`test_mcp_server_integration.py`、
`test_mcp_supervisor.py`、`test_mcp_transport.py`、`test_mcp_wake_adapter.py`、
`test_mcp_wake_authorization.py`、`test_mcp_wake_consumer.py`、
`test_mcp_wake_dispatch.py`、`test_mcp_wake_gate.py`、`test_mcp_wake_real.py`、
`test_mcp_wake_reconcile.py`、`test_no12.py`、`test_owner_wake_chain.py`、
`test_review_discovery.py`、`test_seat_active_instance.py`、
`test_snapshot_bounds.py`、`test_snapshot_combination_bounds.py`、
`test_sqlite_concurrency.py`、`test_state_transitions.py`、
`test_supervision_card.py`、`test_v5_platform.py`、`test_verdict_txn_rollback.py`、
`test_webhook_wake_autofeed.py`、`test_wo03.py`、`pagination_walk_evidence.py`。

### 1.4 文档、契约、运维

| 路径 | 归类 | 说明 |
|---|---|---|
| `.gitignore` | 进包 | 已排除 `data/`、`certs/`、`*.db*`、`backups/`、`*.bak-*`、`.deploy-*/`。生产目录里没有这个文件 |
| `README.md` | 进包 | 须先改生产路径。生产目录里没有 |
| `README.en.md` | 进包 | 同上 |
| `README.ja.md` | 进包 | 同上 |
| `contracts/PLATFORM_CONTRACTS.md` | 进包 | 契约。生产目录里没有 |
| `docs/EVIDENCE_BINDING_CONTRACT_20261201.md` | 进包 | 生产目录里没有 |
| `docs/EXECUTION_GENERATION.md` | 进包 | 生产目录里没有 |
| `docs/SEAT_ACTIVE_INSTANCE_20261202.md` | 进包 | 生产目录里没有 |
| `docs/SEAT_ACTIVE_INSTANCE_FULL_TESTS_20261202.txt` | 排除 | 测试日志，含本机绝对路径 |
| `docs/SUPERVISION_CARD_FULL_TESTS_20261202.txt` | 排除 | 同上 |
| `runbook/RUNBOOK.md` | 进包 | 四库备份回滚说明。公开前去掉生产任务号例子 |
| `runbook/backup_set.py` | 进包 | 只读备份脚本，标准库，无密钥。生产目录里没有 |
| `REPLAY_S0_WO03.md` | 待定 | 内部重放笔记，不是运行材料 |
| `S0_RERUN_EVIDENCE_20261130.txt` | 排除 | 测试输出 |
| `S1_DEPENDENCIES.md` | 待定 | 内部排期笔记，不是运行材料。标题里的「依赖」不是包依赖 |

### 1.5 唤醒引擎（不在 main）

现行 `v5_platform.py` 不 import `wake/`。`v5-platform.service` 也不启动它。
生产盘上的源码（不含库文件和 `__pycache__`）如下。

| 生产相对路径 | 归类 | 说明 |
|---|---|---|
| `wake/agent_wake.py` | 待定 | 引擎。SHA-256 `190f216484f43282abbdf28050796ac0f4e928d7c20b31a960790809d0be575c`，等于 `8c37b92` 上的同名文件 |
| `wake/wake_call_contract.py` | 待定 | 与 `8c37b92` 一致 |
| `wake/wake_adapters/__init__.py` | 待定 | 与 `8c37b92` 一致 |
| `wake/wake_adapters/outbound_auth.py` | 待定 | 与 `8c37b92` 一致 |
| `wake/wake_adapters/manus_sample.py` | 待定 | 示例适配器，与 `8c37b92` 一致。不读取环境变量 |
| `wake/docs/agents/manus.example.json` | 待定 | 示例。URL 是 `https://example.invalid/...`。声明密钥放在调用方环境，文件内不放 |
| `wake/secret.txt` | 排除 | 模式 `0600`，64 字节。本次未打开 |
| `wake/wake.db` | 排除 | 生产唤醒库 |
| `wake/wake.db-wal` | 排除 | 边车 |
| `wake/wake.db-shm` | 排除 | 边车 |
| `wake/__pycache__/` | 排除 | 字节码 |

`main` 的 `test_mcp_wake_real.py` 第 13 与 36 行把引擎钉成 SHA-256
`97da98a6044deafc5495c37976fa95f1a8389709abbe55fb00416f142aeb2db1`。
这个哈希出现在 `collab/wake-wire-20261130` 与 `task/05c8bfa0-agent-wake`，
不是生产盘上的文件。把生产 `wake/` 直接塞进包，这条测试会对不上。

`8c37b92` 上还有生产盘没有的文件：`wake_producer.py`、`wake_wire.py`、
`v5_task_wake_runtime.py`、`wake_adapters/mock_http.py`、
`wake_adapters/mock_poll.py`、`wake_adapters/v5_manus_bridge.py`，
以及 `test_agent_wake.py`、`test_wake_*.py`、`docs/AGENT_WAKE*.md`。
它们不在本次部署树里，归类随引擎一起待定，不要从旧分支默默抄进公开包。

引擎自己的迁移在 `agent_wake.py` 的 `_migrate`：`SCHEMA = 3`。
空文件打开后 `meta.schema` 写成 `3`。从 1 升到 2 补 `trigger_authorized`，
再升到 3 补 `slot_lease_seconds`。没有单独的迁移目录。

### 1.6 生产目录里不得进包的其余项（排除）

整树排除，不逐文件展开历史副本：

- `data/v5.db` 及其 `-wal`、`-shm`、两份 `*.bak-*` 备份
- `data/awm/arbiter.db`、`evidence.db`、`relay.db` 及各自边车
- `certs/cert.pem`、`certs/key.pem`（私钥在 `key.pem`）
- `backups/` 整树（含旧源码、旧库、回滚说明）
- `.deploy-f4bd1c0/`（更早的三文件快照）
- 顶层 `v5_platform.py.bak-*`（11 个）、`v5_oauth.py.bak-20261121`
- 全部 `__pycache__/`

这些树里重复出现第 4 节的同类硬编码，也含生产数据。处理办法是整树不打包，而不是逐份打码后放进公开仓。

## 2. 运行时依赖

### Python

现行进程：`/usr/bin/python3`，CPython 3.12.3（GCC 13.3.0，2026-08-31）。
仓库没有 `python_requires`、没有 `requirements.txt`、没有项目虚拟环境。
入口文件没有 `match`，也没有在缺少 `from __future__ import annotations` 时使用 `X | Y`。
本审计没有把测试套件降到更旧的解释器上跑，因此自托管说明应写「按现网锁定 3.12」，不要猜一个更低的下限。

### 第三方 Python 包

无。对运行时闭包和 `awm/`、`wake/` 源码做了 import 扫描，顶层模块都在
`sys.stdlib_module_names` 或本仓库内。系统里即便装了别的 pip 包，这个进程也不 import 它们。

全表（版本列按「没有依赖」填写）：

| 包 | 版本 | 用途 |
|---|---|---|
| （无） | — | 服务端、管理命令、备份脚本、唤醒引擎源码均不 import 第三方包 |

### 系统依赖

| 组件 | 现网版本 | 用途 |
|---|---|---|
| CPython | 3.12.3 | 解释器 |
| OpenSSL | 3.0.13（`ssl.OPENSSL_VERSION`） | 进程内 TLS。标准库 `ssl`，证书由 `--cert` / `--key` 传入 |
| SQLite | 3.45.1（`sqlite3.sqlite_version`） | 标准库 `sqlite3`。WAL |
| systemd | 部署用 | 单元 `v5-platform.service`。源码不包含该单元 |

不需要编译器，不需要 nginx。健康检查路径是进程自己的
`GET /api/open/v1/mcp/health`。

### 外部服务（类别，不含地址）

| 类别 | 现状 |
|---|---|
| 入站 TLS | 进程自己终止 TLS。没有反向代理代码 |
| 入站隧道 | 旁边有独立单元 `cloudflared-wherevercode-v5-mcp.service`。配置不在本源码树，本次未读其凭证 |
| 身份提供者 | 无。OAuth 客户端动态注册，回调由代码校验，不指向固定 IdP |
| 出站唤醒 | URL 与口令存在 `wake.db` 的 `agents` 表，不在源码常量里。现行 `main()` 不打开这个库 |
| 旧平台 | 文件头写明不依赖旧平台库和旧令牌。但 OAuth 常量仍写死生产源，见第 4 节 |
| LLM / GitHub API / 付费 API | 无 |

## 3. 配置面

### 3.1 代码会读的环境变量

| 名称 | 位置 | 用途 | 敏感 |
|---|---|---|---|
| `V5_LEASE_SECONDS` | `v5_platform.py:8098` | 认领租约秒数。CLI `--lease-seconds` 优先，否则用它，否则常量 `7200` | 否 |
| `V5_DB` | `v5adm.py:157` | `v5adm.py --db` 的默认值。服务进程不读它，服务进程用 `--db` | 否（值是路径） |
| `V5_MCP_TOKEN` | `awm/mcp_run.py:34`、`awm/mcp_loop.py:29` | 监督循环的 Bearer。缺失则 CLI 直接失败。服务进程不读 | 是 |
| `WC_WAKE_SOURCE` | `test_mcp_wake_real.py:9,12,35`；`test_owner_wake_chain.py:35,84` | 仅测试。指向钉死的引擎文件。未设置则跳过 | 否（值是路径） |

`wake/docs/agents/manus.example.json` 里的 `secret_env` 示例名是 `MANUS_WAKE_SECRET`。
`agent_wake.py` 与 `manus_sample.py` 都不读环境。调用方自己取完再传入。
这个名字不是服务端已实现的配置项。

### 3.2 命令行

服务进程（`v5_platform.py`）：

| 旗标 | 默认 | 用途 | 敏感 |
|---|---|---|---|
| `--host` | `0.0.0.0` | 监听地址。生产单元改成 `[rfc1918-bind]` | 否。生产值是内网地址 |
| `--port` | `443` | 监听端口 | 否 |
| `--db` | `[prod]/data/v5.db` | SQLite 路径 | 否。默认值是生产路径 |
| `--cert` | `[prod]/certs/cert.pem` | TLS 证书 | 文件内容是生产证书 |
| `--key` | `[prod]/certs/key.pem` | TLS 私钥 | 是 |
| `--no-tls` | 关 | 明文 HTTP。注释写明只给本机测试 | 否 |
| `--lease-seconds` | 空 | 覆盖租约 | 否 |

`v5adm.py` 只有 `--db`（环境变量 `V5_DB`，否则 `[prod]/data/v5.db`）。
子命令会在终端打印一次明文令牌，代码路径不把令牌写入仓库。

`awm/mcp_run.py`：`--project`、`--state-dir`、`--endpoint`，另加环境变量 `V5_MCP_TOKEN`。

`runbook/backup_set.py`：三个位置参数 `db_dir`、`out_dir`、`source_commit`。无默认生产路径。

### 3.3 模块常量（今天不是环境变量）

| 名称 | 位置 | 用途 | 敏感 |
|---|---|---|---|
| `MCP_RESOURCE` | `v5_oauth.py:22` | OAuth 资源标识 | 否。值是生产 URL |
| `OAUTH_ISSUER` | `v5_oauth.py:23` | 发行者 | 否。值是生产源 |
| `RESOURCE_METADATA` | `v5_oauth.py:24` | 由发行者拼接 | 否 |
| `ACCESS_TOKEN_SECONDS` | `v5_oauth.py:25` | 3600 | 否 |
| `REFRESH_TOKEN_SECONDS` | `v5_oauth.py:26` | 30 天 | 否 |
| `AUTH_CODE_SECONDS` / `AUTH_FORM_SECONDS` | `v5_oauth.py:27-28` | 300 | 否 |
| `LEASE_SECONDS` | `v5_platform.py:104` | 7200 | 否 |
| `CLAIM_*` / `PRESENCE_*` / `SUPERVISION_*` / `RATE_PER_MINUTE` | `v5_platform.py:105-117` | 席位与监督时限、每分钟 60 次 | 否 |
| `V5_CHANNEL_NAME` | `v5_platform.py:129` | 种子频道名 `V5` | 否 |
| A2A 回退主机 | `v5_platform.py:4808`、`7862` | 请求没有 Host 时用 `[public-ip]` | 否。值是生产地址 |
| `SCHEMA` | `wake/agent_wake.py:48` | 唤醒库版本 3。仅当采纳该引擎 | 否 |

### 3.4 `.env.example` 应含键名

只列键名。没有值。

```
V5_BIND_HOST
V5_BIND_PORT
V5_DB
V5_TLS_CERT
V5_TLS_KEY
V5_LEASE_SECONDS
V5_PUBLIC_HOST
OAUTH_ISSUER
MCP_RESOURCE
V5_MCP_TOKEN
WC_WAKE_SOURCE
```

其中代码今天会读的只有 `V5_DB`、`V5_LEASE_SECONDS`、`V5_MCP_TOKEN`、`WC_WAKE_SOURCE`。
其余五个是第 4 节那些硬编码在进公开包之前必须外置的键。现在写成 `.env` 不会生效，
除非后续改动去读它们。`V5_MCP_TOKEN` 与 `WC_WAKE_SOURCE` 不是服务常驻进程的必需项。

## 4. 敏感与硬编码清扫

扫描范围：`main` 全部文本，加生产盘 `wake/` 的源码与示例 JSON。
没有打开 `certs/key.pem`、`wake/secret.txt`、任何数据库的行。
令牌样式（`v5_` 前缀加长随机串、`ghp_`、`sk-` 等）在源码里没有命中真实令牌。
`v5_platform` 这个模块名会被粗扫误认，已剔除。

产品名与席位名（WhereverCode、Grok、Muse、Claude、Codex、Manus、ChatGPT）
不当作真人姓名。唯一记下的真人称呼是 `[owner]`。

### 4.1 必须改掉才能公开的源码项

| 位置 | 类别 | 处理办法 |
|---|---|---|
| `v5_platform.py:4` | 公网地址 `[public-ip]` | 删掉文件头里的现网地址与主机角色 |
| `v5_platform.py:6` | 生产域名（旧平台主机名，无 scheme） | 改成「旧平台」这类说法，不写主机名 |
| `v5_platform.py:19` | 真人名 `[owner]` | 改成 owner / 机主 |
| `v5_platform.py:21` | 真人名 `[owner]` | 同上 |
| `v5_platform.py:60` | 公网地址 `[public-ip]`（写在 SAN 说明里） | 改成「部署时自备证书」，不写 SAN 的现网值 |
| `v5_platform.py:69` | 生产绝对路径 `[prod]/data/v5.db` | 用法示例改成相对路径或环境变量 |
| `v5_platform.py:70` | 生产绝对路径 `[prod]/certs/cert.pem` | 同上 |
| `v5_platform.py:71` | 生产绝对路径 `[prod]/certs/key.pem` | 同上 |
| `v5_platform.py:4808` | 公网地址回退 `[public-ip]` | 无 Host 时失败或读 `V5_PUBLIC_HOST`，不要回退到现网地址 |
| `v5_platform.py:7862` | 公网地址回退 `[public-ip]` | 同上 |
| `v5_platform.py:8088` | 生产绝对路径，`--db` 默认值 | 默认改成相对 `data/v5.db`，或必填 |
| `v5_platform.py:8089` | 生产绝对路径，`--cert` 默认值 | 去掉生产默认值 |
| `v5_platform.py:8090` | 生产绝对路径，`--key` 默认值 | 去掉生产默认值 |
| `v5_oauth.py:22` | 生产 URL `[prod-mcp]` | 改读 `MCP_RESOURCE` |
| `v5_oauth.py:23` | 生产 URL `[prod-origin]` | 改读 `OAUTH_ISSUER` |
| `v5adm.py:22` | 真人名 `[owner]` | 改成凭证保管者，不写人名 |
| `v5adm.py:37` | 生产绝对路径 | `DEFAULT_DB` 改成相对路径 |
| `awm/platform_adapter.py:41` | 真人名 `[owner]` | 决策注释只留日期 |
| `README.md:13` | 生产绝对路径 | 改成「部署目录由安装者选择」 |
| `README.md:158` | 生产绝对路径 `.../wake/` | 引擎位置改成包内相对路径，或删掉现网句子 |
| `README.en.md:14` | 生产绝对路径 | 同 `README.md:13` |
| `README.en.md:167` | 生产绝对路径 | 同 `README.md:158` |
| `README.ja.md:10` | 生产绝对路径 | 同 `README.md:13` |
| `README.ja.md:139` | 生产绝对路径 | 同 `README.md:158` |

### 4.2 测试日志里的本机绝对路径（这些文件建议排除，见 1.4）

`docs/SEAT_ACTIVE_INSTANCE_FULL_TESTS_20261202.txt`：
266、269、272、275、278、285、288、291、294、347。
路径前缀是本机另一个工作目录，不是 `[prod]`。

`docs/SUPERVISION_CARD_FULL_TESTS_20261202.txt`：
319、322、325、328、331、338、341、344、347、400。
同上。

处理办法：不要把这两份日志放进公开包。若要留证据，改放到私有仓并删掉绝对路径。

### 4.3 测试夹具，不是生产令牌

`test_mcp_wake_real.py:20` 与 `:48` 有一枚固定测试口令（长度 27，localhost URL）。
类别：测试夹具。处理办法：可留在测试里，或改成测试当场生成。不要把它当成已泄漏的生产口令。

### 4.4 不在 git 树里、但部署在用

| 位置 | 类别 | 处理办法 |
|---|---|---|
| `v5-platform.service` 的 `ExecStart`（单元文件第 8 行） | 内网地址 `[rfc1918-bind]`（`ens17`，不是 tailscale）加三条 `[prod]` 路径 | 不要把这个单元原样放进公开包。绑定地址、库、证书都改成安装参数 |
| `[prod]/certs/key.pem` | 私钥文件 | 排除。本次未读取内容 |
| `[prod]/certs/cert.pem` | 生产自签证书 | 排除。现网 SAN 说明见 `v5_platform.py:60` |
| `[prod]/wake/secret.txt` | 口令文件，0600，64 字节 | 排除。本次未打开 |
| `[prod]/data/*.db` 与 `wake/wake.db` | 生产数据库 | 排除。只读看了表结构 |
| `backups/`、`*.bak-*`、`.deploy-f4bd1c0/` | 历史源码与旧库，含同类硬编码 | 整树排除 |

### 4.5 tailnet

源码、三份 README、runbook、生产 `wake/` 源码、以及 `v5-platform.service` 都没有
tailnet 地址。绑定地址在普通网卡 `ens17` 上，归类为内网生产地址，见 4.4。

### 4.6 其他生产痕迹

`runbook/RUNBOOK.md:48` 举了一个生产任务号（8 位十六进制前缀）当回收例子。
不是令牌。公开前改成虚构 id。

## 5. 分发条件

- 仓库根目录没有 `LICENSE`、`NOTICE`、`SPDX`。抽查运行时文件头，没有第三方版权块，也没有「copied from」的 vendored 树。
- `v5_platform.py` 文件头写明协议形状是学来的，代码是重写的，不是复制旧平台。本次没有在树里看到旧平台源码。
- A2A 只实现了发现卡和三个方法的形状，没有引入官方 A2A SDK。
- OAuth 是本仓库自己的授权码桥，不是某个厂商 SDK。
- 唤醒示例适配器只引用席位名和 `example.invalid`，不携带厂商 SDK。
- Python 标准库、OpenSSL、SQLite 是操作系统组件，不是本仓库 vendoring。只分发源码时由安装者的系统 Python 提供。若以后打二进制，要另附 PSF、OpenSSL（Apache-2.0）、SQLite（公有领域）的许可证文本。
- `README.md` 已写明：未做脱敏审查不得公开。本报告第 4 节就是这份审查的清单，清单上的项还没改。
- 因此现在不能把 `main` 放进公开仓 `wherevercode-agent` 的 `server/v5/`。缺的是机主选定的许可证，加上第 4 节的改动。本单没有做这两件事。

## 6. 数据库初始化

没有 `migrations/` 目录，没有 `PRAGMA user_version`（现网 `v5.db` 与 `wake.db` 都是 0）。
`v5.db` 的 `meta` 表当前没有行，不用它记 schema 版本。
建表发生在打开连接时：`CREATE TABLE IF NOT EXISTS`，再用 `PRAGMA table_info` 决定要不要 `ALTER TABLE`。
可以重复执行。空文件和已有库走同一段代码。

本次用临时空文件调用了 `Store()` 和 `AgentWakeEngine()`，用完即删。没有打开生产库的写连接。
生产库只用 `mode=ro` 读了 `sqlite_master` 和 `meta` 的键。

### 6.1 `v5.db`

空库只调用 `Store()`：26 张表。`user_version` 仍是 0。
服务进程还会在 `MCPService` 里构造 `SeatRegistry`，执行 `v5_seats.py` 的
`_SEAT_SCHEMA`，补上 `app_seat_mappings` 与 `app_seat_events`
（`app_seat_dispatches` 在 `Store()` 里已经建了）。补完是 28 张表，与现网 `v5.db` 的表集合一致。

现网 28 张表：`agent_polls`、`agent_status_reports`、`agent_tokens`、`agents`、
`app_seat_dispatches`、`app_seat_events`、`app_seat_mappings`、`channel_members`、
`channel_webhooks`、`channels`、`coordinator_grants`、`delivery_pages`、
`idempotency`、`message_claims`、`message_reactions`、`messages`、`meta`、
`oauth_clients`、`oauth_tokens`、`read_markers`、`seat_active_instance`、
`seat_instances`、`seat_session_presence`、`submission_corrections`、
`task_events`、`task_idempotency`、`tasks`、`webhook_effects`。
另有 12 个非 sqlite 内部索引。

列名集合：空库 `Store()` 与现网共有的表，列名集合一致。顺序不同，因为现网是
`ALTER TABLE ... ADD COLUMN` 把新列加在末尾，空库则按今天的 `CREATE TABLE` 一次建成。
代码按列名访问。这不是缺列。涉及顺序差异的表：`channels`、`messages`、
`message_claims`、`tasks`。`tasks` 上现网已经有 `bound_generation` 与
`generation_nonce`，说明这段迁移在现网跑过。

`webhook_wake_dispatches` 不在现网 `v5.db` 里。它只在 `WebhookWakeOutbox.__init__`
里创建，而 `v5_platform.py` 的 `main()`（约 8121–8123 行）没有构造这个对象。
所以「把进程拉起来」不会初始化自动唤醒 outbox。

种子数据：`Store._seed_channel()` 保证有一条名为 `V5` 的频道。空库因此不是完全空白，会有这一行。本次没有把生产频道 id 读出来。

### 6.2 旁边三个 AWM 库

`main()` 构造 `PersistentPlatformAdapter` 时使用 `[prod]/data/awm/`。
现网四个文件是一套（runbook 这么定义），其中三个小库的表现状：

| 文件 | 表 | 谁创建 |
|---|---|---|
| `data/awm/arbiter.db` | `claims`、`effects`、`meta` | `awm/store.py` |
| `data/awm/evidence.db` | `effect_env`、`evidence` | `awm/evidence.py` |
| `data/awm/relay.db` | `inbox`、`outbox`、`relay_meta` | `awm/relay.py` |

`v5.db` 是第四个。`runbook/backup_set.py` 的 `DBS` 只列这四个，不含 `wake.db`。
空目录上第一次启动进程就会把这三个文件建出来。本次没有去数行。

### 6.3 `wake.db`

不由 `v5_platform.py` 创建。`AgentWakeEngine(path)` 跑 `_SCHEMA` 再跑 `_migrate`。

空库与现网表集合一致，共 7 张：`meta`、`agents`、`events`、`deliveries`、
`receipts`、`audit`、`read_cursors`。
空库 `meta.schema` 为 `3`。现网 `meta` 的键有 `schema`（值 `3`）、`seq`、
`pump_generation`、`pump_phase`、`pump_stopped`、`outbound:manus`。
键名里的席位名是生产注册留下的，值没有读取。

`agents.slot_lease_seconds` 在空库的 `CREATE TABLE` 里位于 `created_at` 之前，
在现网位于末尾。这是版本 3 的 `ALTER` 痕迹。列名集合一致。

现网 `agents.secret` 列存的是唤醒口令。打包与备份都不得带上这个文件。

### 6.4 自托管时空库的实际路径

1. 准备一个空目录，不要拷贝 `[prod]/data` 或 `wake.db`。
2. 运行 `v5_platform.py --db <空路径> --no-tls`（以及安装者自己的证书旗标）。`Store` 加 `SeatRegistry` 得到与现网同集合的 28 张表，并种子化频道 `V5`。适配器同时建好三个 AWM 库。
3. `webhook_wake_dispatches` 仍不会出现，除非以后的组装代码构造 `WebhookWakeOutbox`。
4. 若采纳唤醒引擎：对一个新路径构造 `AgentWakeEngine`。不要拷贝现网 `wake.db` 或 `secret.txt`。新库 schema 为 3。
5. 没有单独的「迁移命令」。旧库靠同一次打开里的 `ALTER` 补列。降级或跳级（唤醒库 `schema` 既不是 1–3 的升级路径、也不等于 3）会在引擎里失败；平台库没有版本号可拒绝过新的库。

## 需要机主定的事

1. `wake/` 进不进 `server/v5/`。它不在 `main`，现行进程也不加载它。若进，以哪一个提交为准：生产盘对应 `8c37b92`，而 `main` 的测试钉的是另一个哈希。
2. 公开包用什么许可证。现在没有。
3. 第 4 节的改动由哪一单做。本单只审计，没有改那些默认值。
