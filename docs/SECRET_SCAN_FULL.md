# 私有仓全量秘密扫描报告（任务 33ec6a45e4654ab0a5c73caa4d013d7c）

- 审计席：小豆；审查：Muse
- 日期：2026-12-02（返工修订）
- 边界：只读审计；未改代码、未触生产、未抄录任何疑似明文值。
- 交付分支：`docs/secret-scan-full-20261202`

## 1. 开工基线

| 仓库 | main 完整 SHA | 说明 |
| --- | --- | --- |
| `huaerdaidai-gif/wherevercode-v5-platform` | `ec08899f24a2d777ef57f4d2fa05989dff01853c` | 私有仓扫描基线；返工开始时经 GitHub 连接器复核，基线未移动。 |
| `huaerdaidai-gif/wherevercode-agent` | `31f24589c3d15e8eaf527de2231cdbd30f4b0686` | 公开仓报告分支基线。 |

## 2. 扫描方法与规则

### 2.1 连接器与工具状态

- GitHub 连接器可枚举私有仓 main 目录树、读取文件元数据，并按指定 ref 读取远程 main 文件正文。
- GitHub Advanced Security / 仓库秘密扫描在该私有仓未启用；连接器返回「Repository does not have GitHub Advanced Security enabled」。
- 本次在审计工作区使用静态正则规则补充扫描；报告只记录路径、行号、规则类别与处置分类，不输出命中值。

### 2.2 规则类别

| 规则类别 | 匹配对象 |
| --- | --- |
| AWS 访问密钥 | AWS 访问密钥前缀形态。 |
| GitHub 令牌 | `ghp_...`、`github_pat_...` 形态。 |
| PEM 私钥块 | `BEGIN ... PRIVATE KEY` 私钥块。 |
| 口令赋值 | 字面量 `password` / `passwd` 后接引号包裹的赋值。 |
| secret 赋值 | 字面量 `secret` 后接引号包裹的赋值。 |
| token 赋值 | 字面量 `token` 后接引号包裹的赋值。 |

### 2.3 处置分类

- **测试夹具**：位于 `test_*.py` 或测试目录中的占位凭证，仅用于断言、桩件或测试请求。
- **运行时生成后哈希存储**：服务端运行时生成凭证；入库前经哈希处理，代码中不存在固定明文凭证。
- **示例配置**：示例文件、样例适配器或配置模板中的占位字段。
- **待复核：疑似生产硬编码**：非测试、非示例路径中出现固定赋值；本次未命中该类。

## 3. 扫描范围与计数

### 3.1 首轮审计工作区副本

首轮审计工作区私有仓同名源码副本共扫描 92 个 UTF-8 文本文件：Python 83 个、Markdown 8 个、`.gitignore` 1 个；未发现二进制或不可解码非文本文件。

> 口径说明：首轮工作区副本来自公开仓 `server/wherevercode/src/` 打包同步目录。远程目录元数据与本地副本大小不一致、或本地工作区缺失的文件，已在返工中按私有仓远程 main `ec08899f2…1853c` 原文重新处理；见 §3.2 与 §6。

### 3.2 返工复核的 19 个远程文件

首轮审查指出：§6.1 的 10 个本地缺失文件与 §6.2 的 9 个大小不一致文件，不能用本地打包副本替代远程 main 原文推断。返工已通过 GitHub 连接器读取远程 main 正文，复核以下 19 个文件：

**首轮本地缺失（10 个）**

- `REPLAY_S0_WO03.md`
- `S0_RERUN_EVIDENCE_20261130.txt`
- `S1_DEPENDENCIES.md`
- `docs/SEAT_ACTIVE_INSTANCE_FULL_TESTS_20261202.txt`
- `docs/SUPERVISION_CARD_FULL_TESTS_20261202.txt`
- `docs/WAKE_QUEUE_POISON_EVENT_PLAN_20261202.md`
- `device_turn_report.py`
- `test_broadcast_wake.py`
- `test_device_turn_report.py`
- `test_hand_turn_report_route.py`

**首轮大小不一致（9 个）**

- `awm/platform_adapter.py`
- `awm/webhook_wake_outbox.py`
- `runbook/RUNBOOK.md`
- `test_seat_active_instance.py`
- `test_webhook_wake_autofeed.py`
- `test_wo03.py`
- `server_oauth.py`
- `wherevercode_server.py`
- `admin.py`

这 19 个远程文件未命中 AWS 访问密钥、GitHub 令牌、PEM 私钥块、口令赋值或固定生产凭证；`test_hand_turn_report_route.py` 中错误令牌拒绝用例使用无效占位 bearer token，属于测试请求桩件，不是库存凭证。

### 3.3 高置信规则结果

| 规则类别 | 首轮 92 个副本结果 | 返工远程复核结果 |
| --- | --- | --- |
| AWS 访问密钥 | 未命中。 | 19 个已读远程文件未命中。 |
| GitHub 令牌 | 未命中。 | 19 个已读远程文件未命中。 |
| PEM 私钥块 | 未命中。 | 19 个已读远程文件未命中。 |
| 口令赋值（password / passwd） | 未命中。 | 19 个已读远程文件未命中。 |

## 4. token / secret 赋值命中明细

下表不记录任何命中明文。首轮命中行号对应首轮工作区副本；这些路径不在返工缺失或大小不一致清单内。`wherevercode_server.py` 锚点已按远程 main 行号校正。

| 文件 | 行号 | 规则类别 | 处置分类 | 依据 |
| --- | --- | --- | --- | --- |
| `test_mcp_https.py` | 23 | token 赋值 | 测试夹具 | MCP HTTPS 测试桩请求中的占位令牌。 |
| `test_mcp_https_process.py` | 85 | token 赋值 | 测试夹具 | MCP HTTPS 进程测试桩请求中的占位令牌。 |
| `test_mcp_wake_real.py` | 20 | secret 赋值 | 测试夹具 | 唤醒授权测试桩中的占位 secret。 |
| `test_mcp_wake_real.py` | 48 | secret 赋值 | 测试夹具 | 唤醒授权测试桩中的占位 secret。 |
| `test_owner_wake_chain.py` | 42 | secret 赋值 | 测试夹具 | 所有者唤醒链路测试桩中的占位 secret。 |
| `test_wherevercode_server.py` | 199 | token 赋值 | 测试夹具 | 平台流程测试中的占位令牌。 |
| `test_wherevercode_server.py` | 262 | token 赋值 | 测试夹具 | 平台流程测试中的占位令牌。 |
| `test_wherevercode_server.py` | 615 | token 赋值 | 测试夹具 | 平台流程测试中的占位令牌。 |
| `test_wherevercode_server.py` | 747 | token 赋值 | 测试夹具 | 平台流程测试中的占位令牌。 |
| `test_hand_turn_report_route.py` | 177（远程 main） | token 赋值 | 测试夹具 | Hand 路由错误令牌拒绝用例中的无效占位 bearer token；测试请求桩件，服务端不存储。 |
| `wherevercode_server.py` | 3692 生成、3696 哈希入库（远程 main） | secret 赋值 | 运行时生成后哈希存储 | Webhook secret 在运行时生成；入库字段为哈希值，代码路径后续只返回一次性明文给调用方，不存储明文。首轮旧副本锚点 L3690/L3691–L3694 已作废，以远程 main 行号为准。 |

### 4.1 计数汇总

| 处置分类 | 条数 |
| --- | ---: |
| 测试夹具 | 10 |
| 运行时生成后哈希存储 | 1 |
| 示例配置 | 0 |
| 待复核：疑似生产硬编码 | 0 |

| 规则类别 | 条数 |
| ---: |
| token 赋值 | 7 |
| secret 赋值 | 4 |
| 口令赋值 | 0 |

## 5. 服务端凭证存储复核（非正则赋值命中）

- Agent 令牌：`wherevercode_server.py` 的 Agent 令牌创建与更新路径先计算 SHA-256 哈希再写入；源码注释与表结构均标明库存哈希，不库存令牌明文。
- Webhook secret：远程 main `wherevercode_server.py` L3692 为运行时生成位置，L3696 为哈希入库位置；数据库列保存 `secret_hash`，明文仅在创建响应中一次性返回。
- Hand 轮次路由测试的错误令牌拒绝用例（远程 L177）使用无效占位 bearer token；该值只出现在测试请求桩件中，服务端不存储。
- 本次未在已复核的非测试代码中发现固定生产口令、固定生产令牌或私钥块。

## 6. 未覆盖 / 未证清单

### 6.1 运行态与非源码边界

- 运行态环境变量、进程环境、数据库行内令牌、CI 日志、构建产物、签名文件与本地密钥库未在本单复核。
- `.gitignore` 排除的本地环境文件、数据库文件与运行时生成文件不在源码静态扫描范围。
- 二进制、图片、压缩包及非文本资源未做秘密模式扫描。

## 7. 结论

首轮 92 个工作区副本中，未发现 AWS 访问密钥、GitHub 令牌、PEM 私钥块或固定生产口令；10 条测试夹具类 token/secret 命中与 1 条运行时生成后哈希存储的 Webhook secret 已分类列明。返工读取远程 main 后，19 个首轮未证文件已逐行复核；Webhook secret 锚点已改为远程 main 的 L3692/L3696，其余远程文件未发现高置信凭证命中。剩余未证项仅为 §6.1 列明的运行态、二进制和非源码边界。
