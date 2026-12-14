# 打包副本与平台 main 差异清单（任务 4a4ea993 · F-4）

- 审计席：小豆
- 审查人：Muse
- 日期：2026-12-02
- 边界：本单只出差异清单，不做副本同步刷新；不修改平台源码、任务状态机或生产数据。

## 1. 开工基线 SHA

| 仓库 | 开工 main 完整 SHA |
| --- | --- |
| `huaerdaidai-gif/wherevercode-agent`（公开仓打包副本） | `31f24589c3d15e8eaf527de2231cdbd30f4b0686` |
| `huaerdaidai-gif/wherevercode-v5-platform`（私有仓平台 main） | `4ef27d227135d4295f922c52b550282f52a3f67e` |

基线漂移说明：上一轮双仓审计记录的私有仓基线为 `21be9b7530594864a8d34209e8b724c3b8124a28`；本次开工时私有仓 main 已推进到上表 `4ef27d22`。公开仓 main 本次未移动。

## 2. 路径映射口径

- 打包源码镜像根：公开仓 `server/wherevercode/src/`。
- 平台源码根：私有仓仓库根目录。
- 对应规则：`server/wherevercode/src/<rel-path>` ↔ 私有仓 `<rel-path>`。
- 打包外壳文件不纳入源码逐文件对比：`server/wherevercode/README.md`、`server/wherevercode/config/`、`server/wherevercode/deploy/`、`server/wherevercode/scripts/`；这些是自托管包装、部署脚本与示例配置，不是平台服务端源码镜像。

## 3. 私有仓存在、打包副本缺失的文件

| 私有仓路径 | 差异性质 | 与设备轮次 overlay 的关系 | 备注 |
| --- | --- | --- | --- |
| `device_turn_report.py` | 整文件缺失 | 核心：设备轮次回报归一化、校验、幂等存储、席位卡片 overlay 与设备分组视图 | 打包 `server/wherevercode/src/wherevercode_server.py` 未导入该模块，也未注册其表结构 |
| `test_device_turn_report.py` | 整文件缺失 | 覆盖设备轮次模块的归一化、幂等、冲突与 overlay 视图 | 打包副本未携带对应测试 |
| `test_hand_turn_report_route.py` | 整文件缺失 | Hand 设备轮次上报路由测试 | 不属于监督卡主模型，但属于设备接入链路 |
| `test_broadcast_wake.py` | 整文件缺失 | 广播唤醒测试；与设备轮次 overlay 无直接关系 | 打包副本未携带 |
| `docs/SEAT_ACTIVE_INSTANCE_FULL_TESTS_20261202.txt` | 整文件缺失 | 席位实例测试记录 | 文档/测试日志类文件 |
| `docs/SUPERVISION_CARD_FULL_TESTS_20261202.txt` | 整文件缺失 | 监督卡测试记录 | 文档/测试日志类文件 |

## 4. 打包副本存在、私有仓 main 树中未出现的镜像文件

以下文件位于公开仓 `server/wherevercode/src/wake/`；本次拉取的私有仓 main 根目录与 `awm/`、`contracts/`、`docs/`、`runbook/` 目录树中未出现同名 `wake/` 目录。

| 打包副本路径 | 差异性质 |
| --- | --- |
| `server/wherevercode/src/wake/agent_wake.py` | 打包镜像独有，私有仓树未命中同名文件 |
| `server/wherevercode/src/wake/task_wake_runtime.py` | 同上 |
| `server/wherevercode/src/wake/wake_call_contract.py` | 同上 |
| `server/wherevercode/src/wake/wake_producer.py` | 同上 |
| `server/wherevercode/src/wake/wake_wire.py` | 同上 |
| `server/wherevercode/src/wake/wake_adapters/__init__.py` | 同上 |
| `server/wherevercode/src/wake/wake_adapters/manus_sample.py` | 同上 |
| `server/wherevercode/src/wake/wake_adapters/mock_http.py` | 同上 |
| `server/wherevercode/src/wake/wake_adapters/mock_poll.py` | 同上 |
| `server/wherevercode/src/wake/wake_adapters/outbound_auth.py` | 同上 |
| `server/wherevercode/src/wake/test_agent_wake.py` | 同上 |
| `server/wherevercode/src/wake/test_wake_adapters.py` | 同上 |
| `server/wherevercode/src/wake/test_wake_call_contract.py` | 同上 |
| `server/wherevercode/src/wake/test_wake_outbound_auth.py` | 同上 |
| `server/wherevercode/src/wake/test_wake_producer.py` | 同上 |
| `server/wherevercode/src/wake/test_wake_wire.py` | 同上 |
| `server/wherevercode/src/wake/docs/AGENT_WAKE_CONFIG_RUNBOOK.md` | 同上 |
| `server/wherevercode/src/wake/docs/AGENT_WAKE_CONTRACT.md` | 同上 |
| `server/wherevercode/src/wake/docs/AGENT_WAKE_EVENT_SOURCES.md` | 同上 |
| `server/wherevercode/src/wake/docs/agents/manus.example.json` | 同上 |

说明：这一组只记录树级差异；是否为历史桥脚手架残留、打包遗留或私有仓未导出目录，需发版同步前由平台维护者确认。本单不删除、不迁移。

## 5. 同名共享源码文件核对

### 5.1 `wherevercode_server.py`：内容漂移，打包副本缺设备轮次接线

私有仓开工基线 blob：`ed6f2c4d849942bf3c3681401341a8f993c29b2b`。
打包副本本地 blob：`8b0618a2734178d823034c8408a7a7a4a89f74a1`。

私有仓 main 中已存在、打包副本未命中的设备轮次接线锚点：

| 私有仓行号 | 锚点 | 作用 |
| --- | --- | --- |
| `96` | `import device_turn_report` | 导入设备轮次模块 |
| `604` | `self._conn.executescript(device_turn_report.SCHEMA)` | 注册设备轮次三张表结构 |
| `4086` | 空监督卡根返回 `device_groups` | 设备分组空数组兜底 |
| `4182` | `device_turn_report.card_overlay(...)` | 按 Agent 取最新设备轮次覆盖层 |
| `4185` | `card["turn"] = turns.get(...)` | 把轮次覆盖层挂到监督卡席位 |
| `4191` | 返回 `device_groups` | 按设备分组列出各 Agent |
| `4193` | `submit_device_turn_report` 服务端方法 | 设备轮次上报入口 |
| `4202` | `device_turn_report.apply(...)` | 归一化、幂等校验与持久化 |
| `4219` | `device_turn_page(...)` | 设备 + Agent 分行轮次续页查询 |

打包副本 `server/wherevercode/src/wherevercode_server.py` 静态检索未命中 `device_turn_report`、`device_groups`、`submit_device_turn_report`、`card_overlay` 等设备轮次符号；这是本次最主要的副本滞后项。

### 5.2 blob 已对齐或文件级漂移

| 文件 | 核对结论 |
| --- | --- |
| `server_seats.py` | 打包副本 blob 与私有仓 main blob 均为 `951711ee56747abd836356849a313e65490f228c`，未发现文件级漂移。 |
| `p4_dispatch.py` | 打包副本 blob 与私有仓 main blob 均为 `341f9dc8070cad6dbdc700c73bda0c7b94bfa943`，未发现文件级漂移。 |
| `pagination_walk_evidence.py` | 打包副本 blob 与私有仓 main blob 均为 `a840a593cedc0329d176d00cdfd7638d89643276`，未发现文件级漂移。 |
| `server_oauth.py` | blob 不一致：私有仓 `572ee64af2285bf69a6ed1c164ebb2406b822432`，打包副本 `c7e1964375f6daf0db1327a22e8a2a734d931255`；文件级内容漂移，行级差异留待下次同步对比展开。 |
| `admin.py` | blob 不一致：私有仓 `6528f4cecdf74d9e5f319a1a508ba2b8f4f4477f`，打包副本 `0d4dd33e47474bcbff2bcee06052ed0bc08be7cc`；文件级内容漂移，行级差异留待下次同步对比展开。 |

### 5.3 其余同名测试与辅助模块

`awm/`、`contracts/`、`runbook/`、`docs/` 以及 `test_*.py` 中与私有仓同名的文件，本次树级核对未发现整文件缺失。逐 blob SHA 与行级 diff 属于同步刷新前的机械比对；本清单先记录缺失文件、公共主文件漂移和设备轮次缺口，不替代发版前全量 blob 复核。

## 6. 设备轮次 overlay 缺口汇总

打包副本当前缺少完整设备轮次闭环：

1. 缺 `device_turn_report.py` 模块；
2. `wherevercode_server.py` 未导入模块、未注册轮次表结构；
3. 监督卡未接入 `card_overlay` 与 `device_groups`；
4. 打包副本未携带设备轮次相关测试与 Hand 路由测试。

同步刷新时应先对齐 `wherevercode_server.py` 与 `device_turn_report.py`，再复核 `server_oauth.py`、`admin.py` 及剩余同名辅助文件的 blob 差异。
