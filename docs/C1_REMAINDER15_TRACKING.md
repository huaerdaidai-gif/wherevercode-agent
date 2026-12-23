# C1 十类外余项 15 跟踪清单（2026-12-23）

来源与证据锚点：

- C1 单 `e1b0e8068bc243b78e8ec5dea12ecb73`（十类范围，余项不并入其验收，主席位裁定另行跟踪：频道帖 `51326d8ad7674a1989162edd7b21a656`）。
- 原始日志：Hand run `51176407882`（头 `cd9c586c`）discover job `158059373454`，工件 `hand-server-discover-cd9c586c`（ID `17596448797`，166983B）。总量 47F+9E=56，十类 35F+6E=41，余项 12F+3E=15（频道对账帖 `705bd8b3355c47f78b39043e3ec112f2`）。下表用例名逐条取自该 job 日志 warning 行，不臆造。
- C1 分支 `fix/c1-hand-reds-e1b0e806-20261223` 固定头 `2fc645d32a8fa745f33a1fc030cb33f89d323985`，submit 附录（频道帖 `2c3cf95817c04e4bab0ff3f1e9c67a5b`）：wake7/discovery2/dispatched1/no12 1 已顺手修，annotations 代码修；loader 孤儿 2 + seat_rename ERROR 1 未动。discover 不在 C1 分支 workflow 内，余项清零须待合入后 discover 复跑确认，本清单不冒充已验证清零。
- 真机 NOT_RUN；不合 main、不部署、不出包。

| # | 测试名 | 失败类型 | 根因分类 | 处置建议 | 优先级 |
|---|---|---|---|---|---|
| 1 | test_discovery.DiscoveryContractTests.test_announcement_shape | FAIL | 断言过期：announcement name 已改 `WhereverCode`，断言仍 `WhereverCode-Platform` | 修（C1 头已改断言）；保留追踪至 discover 复跑确认 | P3 |
| 2 | test_discovery.DiscoveryResponderTests.test_answers_probe_with_announcement | FAIL | 断言过期：同上 name 口径 | 修（C1 头已改断言）；保留追踪至 discover 复跑确认 | P3 |
| 3 | test_dispatched_connector_claim.TestDispatchedConnectorClaim.test_repeat_claim_is_idempotent_for_owner | FAIL（仍未清零） | `c3fdf545` 全量 discover 复跑仍报 `KeyError: 'execution_generation'`，此前「已修待复跑」不成立 | 继续追踪：单独查 execution_generation 缺失根因，复跑清零前不关闭 | P2 |
| 4 | test_mcp_governance.GovernanceCatalogTests.test_annotations_are_additive_and_safe | FAIL | 存量代码红：github_ 前缀工具 destructive 判定漏剥前缀 | 修（C1 头 mcp_governance 已修）；保留追踪至 discover 复跑确认。不与⑥governance alias 混计 | P2 |
| 5 | test_no12.TestNo12.test_history_visible_switch_and_joined_at_stability | FAIL | fixture/scope：频道管理工具不在 worker allowlist，建频道者须 owner scope | 修（C1 头 fixture 改 owner scope）；保留追踪至 discover 复跑确认 | P3 |
| 6 | test_agent_wake.WakeEngineTest.test_no_vendor_branch_and_hooks_exclude_mcp_and_inbound_webhook | FAIL | 存量代码红：wake core 含 vendor 专有分支/命名 | 修（C1 附录称 wake7 已顺手修，agent_wake scheme 保留通用化）；保留追踪至 discover 复跑逐条确认 | P2 |
| 7 | test_agent_wake.WakeEngineTest.test_webhook_config_document_has_no_secret_and_no_vendor_branch | FAIL | 存量代码红：webhook 配置文档 vendor 分支 | 同上 | P2 |
| 8 | test_wake_adapters.TwoMockAdaptersTest.test_core_has_no_vendor_fields_and_capabilities_start_closed | FAIL | 存量代码红：core vendor 字段/能力默认开 | 同上 | P2 |
| 9 | test_wake_call_contract.CallContractTest.test_manus_is_the_first_target_and_mock_stops_before_a_live_trigger | FAIL（仍未清零） | `c3fdf545` wake discover 仍 FAIL：payload 多出 `assignee_id` 与契约断言不符 | 待契约裁定/单独追踪：裁定 payload 是否应含 assignee_id 后再修，复跑清零前不关闭 | P2 |
| 10 | test_wake_call_contract.CallContractTest.test_self_report_bearer_mock_budget_and_no_blind_retry | FAIL | 存量代码红：Bearer scheme 硬编码（agent_wake 已改保留 prior scheme 通用化） | 同上 | P2 |
| 11 | test_wake_outbound_auth.OutboundAuthAndCapsTest.test_docs_name_the_knobs_and_core_stays_generic | FAIL | 存量代码红：docs/core generic 口径不一致 | 同上 | P2 |
| 12 | test_wake_producer.ProducerBridgeTest.test_sources_stay_generic | FAIL | 存量代码红：producer 源码 vendor 命名 | 同上 | P2 |
| 13 | unittest.loader._FailedTest.test_embedded_python_control | ERROR | loader 孤儿：模块导入失败占位（原文无 traceback 附录） | 保留追踪：GPT 已裁不批准删除，标注保留，不删测；单独建单查导入根因 | P1 |
| 14 | unittest.loader._FailedTest.test_p3_opencode | ERROR | loader 孤儿：模块导入失败占位（原文无 traceback 附录） | 保留追踪：GPT 已裁不批准删除，标注保留，不删测；单独建单查导入根因 | P1 |
| 15 | test_seat_rename.SeatRenameTest.test_owner_mcp_rename_migrates_references_keeps_token_and_alias | ERROR | 根因已定位未闭环：`WakeConfigError: agent_id is reserved by an active old-id alias`，旧 ID alias 顺序污染（顺序依赖/跨测状态污染）；traceback 已补全于 C1 固定头 `c3fdf5452df1545442788148b82d3199609261ef` 的 `server/docs/c1-discover-evidence-20261223.md`；独跑 `server.test_seat_rename` Ran 5 OK 不等于全量已修 | 单独追踪顺序污染：保留全量 discover ERROR 状态，不再要求补 traceback，不与十类混计；根治前不关闭 | P1 |

## 处置汇总

- 已在 C1 头 `2fc645d3` 顺手修待复跑确认（10 项：#1、#2、#4–#8、#10–#12）：未确认前保留追踪，不关闭。#3/#9 经 `c3fdf545` 证据复跑仍未清零（#3 `KeyError: 'execution_generation'`；#9 payload 多 `assignee_id` 与契约不符），改列继续追踪/待契约裁定，不再计入已修。`c3fdf545` 全量运行另有 7 个本地沙盒 UDP PermissionError 环境错误，与真实余项区分，不把新 FAIL/ERROR 数等同原始 15 项减少量。
- 未动（3 项：#13–#15）：loader 孤儿 2 测保留不删（GPT 裁定）；seat_rename 根因已定位（WakeConfigError 旧 ID alias 顺序污染，锚定 `c3fdf545` 证据文件 `server/docs/c1-discover-evidence-20261223.md`）但未闭环，保留全量 discover ERROR 单独追踪顺序污染；建议主席位各建一单（loader 导入根因一单、seat_rename 顺序污染一单）。
- 本清单建立单 `fbc02e326eeb4da0a6bafb095f0dabcf`，送 ChatGPT 审查。
