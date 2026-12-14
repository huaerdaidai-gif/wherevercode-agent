# 私有仓秘密扫描报告（任务 4a4ea993 · F-6）

- 审计席：小豆
- 审查人：Muse
- 日期：2026-12-02
- 边界：只记录文件路径、行号与类别；报告中不抄录任何令牌、口令、密钥或私钥值。

## 1. 开工基线 SHA

| 仓库 | 开工 main 完整 SHA |
| --- | --- |
| `huaerdaidai-gif/wherevercode-v5-platform` | `4ef27d227135d4295f922c52b550282f52a3f67e` |
| `huaerdaidai-gif/wherevercode-agent`（打包副本交叉核对） | `31f24589c3d15e8eaf527de2231cdbd30f4b0686` |

## 2. 扫描方法

1. 通过 GitHub 连接器枚举私有仓 main 目录树，确认源码、测试、文档与运行簿文件范围。
2. GitHub Advanced Security / 仓库秘密扫描在当前仓库未启用；连接器返回「Repository does not have GitHub Advanced Security enabled」，因此本次使用本地静态正则规则补充扫描。
3. 规则类别：AWS 访问密钥前缀、GitHub 令牌前缀、PEM 私钥块、字面量口令赋值、字面量 secret 赋值、字面量 token 赋值。
4. 命中后区分：测试夹具、运行时生成并哈希存储、示例配置、疑似生产硬编码。报告不输出命中值。

## 3. 扫描范围与证据边界

### 3.1 已扫描的私有仓主源码

- `wherevercode_server.py`：本次从私有仓 main 拉取到审计环境后完成正则扫描。

### 3.2 打包副本交叉核对

公开仓 `server/wherevercode/src/` 中与私有仓同名的共享源码文件，作为打包副本侧交叉样本扫描；它只用于核对共享源码中的同类模式，不等同于私有仓未导出文件的逐字节扫描。

### 3.3 私有仓独有文件

F-4 清单中的私有仓独有文件（含 `device_turn_report.py`、设备轮次测试、Hand 路由测试、广播唤醒测试、测试日志文本）已在目录树层面枚举；已拉取到上下文的 `device_turn_report.py` 只包含表结构、归一化校验、幂等存储与 overlay 视图代码，未观察到字面量生产密钥、令牌、口令或私钥块。其余未逐行拉取的测试文件在本报告中标为未证，不推断为干净。

## 4. 扫描结果

### 4.1 高置信类别

| 类别 | 结果 |
| --- | --- |
| AWS 访问密钥（`AKIA...`） | 已扫描代码中未命中。 |
| GitHub 令牌（`ghp_...`、`github_pat_...`） | 已扫描代码中未命中。 |
| PEM 私钥块（`BEGIN ... PRIVATE KEY`） | 已扫描代码中未命中。 |

### 4.2 token / secret 正则命中分类

私有仓已拉取主源码 `wherevercode_server.py` 的命中：

| 文件 | 行号 | 类别 | 分类结论 |
| --- | --- | --- | --- |
| `wherevercode_server.py` | 1006 | token 赋值 | 运行时生成的替换令牌；代码路径后续按哈希存储，不是硬编码明文令牌。 |
| `wherevercode_server.py` | 3691 | secret 赋值 | 运行时生成的 Webhook secret；入库前经哈希处理，不是硬编码明文 secret。 |

打包副本共享源码交叉样本中的正则命中均位于测试夹具或运行时生成路径：

| 文件（打包副本相对路径） | 行号 | 类别 | 分类结论 |
| --- | --- | --- | --- |
| `test_mcp_https.py` | 23 | token 赋值 | 测试夹具。 |
| `test_mcp_https_process.py` | 85 | token 赋值 | 测试夹具。 |
| `test_mcp_query_token_auth.py` | 50 | token 赋值 | 测试夹具。 |
| `test_mcp_query_token_auth.py` | 65 | token 赋值 | 测试夹具。 |
| `test_mcp_wake_real.py` | 20 | secret 赋值 | 测试夹具。 |
| `test_mcp_wake_real.py` | 48 | secret 赋值 | 测试夹具。 |
| `test_owner_wake_chain.py` | 42 | secret 赋值 | 测试夹具。 |
| `test_wherevercode_server.py` | 199 | token 赋值 | 测试夹具。 |
| `test_wherevercode_server.py` | 262 | token 赋值 | 测试夹具。 |
| `test_wherevercode_server.py` | 615 | token 赋值 | 测试夹具。 |
| `test_wherevercode_server.py` | 747 | token 赋值 | 测试夹具。 |
| `wake/test_agent_wake.py` | 689 | secret 赋值 | 测试夹具。 |
| `wake/test_agent_wake.py` | 796 | secret 赋值 | 测试夹具。 |
| `wake/test_agent_wake.py` | 806 | secret 赋值 | 测试夹具。 |
| `wake/test_agent_wake.py` | 868 | secret 赋值 | 测试夹具。 |
| `wake/test_wake_call_contract.py` | 44 | secret 赋值 | 测试夹具。 |
| `wake/test_wake_call_contract.py` | 453 | token 赋值 | 测试夹具。 |
| `wake/test_wake_outbound_auth.py` | 31 | secret 赋值 | 测试夹具。 |
| `wake/test_wake_outbound_auth.py` | 32 | token 赋值 | 测试夹具。 |
| `wake/test_wake_outbound_auth.py` | 149 | token 赋值 | 测试夹具。 |
| `wake/test_wake_producer.py` | 33 | secret 赋值 | 测试夹具。 |
| `wake/test_wake_wire.py` | 32 | secret 赋值 | 测试夹具。 |

## 5. 未证与不覆盖项

- 被 `.gitignore` 排除的本地环境文件、密钥库、数据库文件不在源码扫描范围内。
- 运行态环境变量、进程环境、数据库行内令牌、CI 日志、构建产物与签名文件未在本单复核。
- 二进制、图片、压缩包及非文本资源未做秘密模式扫描。
- 未逐行拉取的私有仓测试与文档文本，不能仅凭目录树枚举判定为无秘密；发版前如需全量结论，应补齐这些文件的文本扫描。

## 6. 结论

本次已扫描代码未发现 AWS 访问密钥、GitHub 令牌或 PEM 私钥块；token/secret 正则命中属于测试夹具，或运行时生成后哈希存储的服务端凭证路径。报告未记录任何命中明文值。
