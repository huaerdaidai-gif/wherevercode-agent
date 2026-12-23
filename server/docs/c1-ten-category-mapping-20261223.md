# C1 十类逐类映射表（6eb80a77 续单补齐）

## 来源与对账口径

- 原始失败名清单：同目录 `c1-discover-original-20261223.log`，提取自原单 ea7d77a1 分支头 `cd9c586c` 的 hand-server-discover 工件 discover.log（四路 suite 分段与 FAIL/ERROR 行原样保留；末尾脱敏自测行已剔除，故行号以本仓文件为准）。该文件是失败名提取清单，不是含 traceback 的完整 CI 原始日志；逐类审计以失败用例名+计数+行锚点为准。
- 原始总量：root Ran 1154 FAILED (failures=40, errors=9, skipped=7)；wake Ran 86 FAILED (failures=7)；awm Ran 41 OK；scripts Ran 0 OK。合计 **47F+9E=56**（skipped 7 不计通过）。
- 十类合计 **35F+6E=41**；余项 12F+3E=15 不混入十类（loader 孤儿 2 测在余项内，保留未删）。41+15=56，与原始总量对上。
- 处置/复跑对账：十类已在原单 e1b0e806 分支 `fix/c1-hand-reds-e1b0e806-20261223` 修复；固定复跑头 `c3fdf5452df1545442788148b82d3199609261ef` 四路复跑（证据 `server/docs/c1-discover-evidence-20261223.md` 与 `c1-discover-r3-20261223.log`，在该分支头 `48410fc457a79c664dbd83dcb83f13ccaea31308`）：root Ran1154 errors=12 skipped=7、wake Ran86 failures=1、awm Ran41 OK、scripts Ran0 rc5，合计 1F+12E，**十类映射内逐类均为 0F+0E**，原 41 条消除。全量非全绿如实留账（余项+本地环境错误），不宣称全绿。
- 本续单只补映射表与原始失败名清单，不改业务代码、不删 loader 两测、不合 main、真机 NOT_RUN。

## 汇总

| 类 | FAIL | ERROR | 合计 | c3fdf545 复跑 |
|---|---:|---:|---:|---|
| 1 rebind evidence | 9 | 0 | 9 | 0F+0E |
| 2 turn report | 4 | 0 | 4 | 0F+0E |
| 3 reporter 集成 | 2 | 0 | 2 | 0F+0E |
| 4 composite GitHub | 9 | 0 | 9 | 0F+0E |
| 5 project status | 1 | 0 | 1 | 0F+0E |
| 6 governance seat alias | 1 | 0 | 1 | 0F+0E |
| 7 outbox | 4 | 6 | 10 | 0F+0E |
| 8 tools trim | 2 | 0 | 2 | 0F+0E |
| 9 OAuth CIMD | 1 | 0 | 1 | 0F+0E |
| 10 platform | 2 | 0 | 2 | 0F+0E |
| **十类合计** | **35** | **6** | **41** | **0F+0E** |
| 余项（不入十类） | 12 | 3 | 15 | 见原单证据留账 |
| 原始总量 | 47 | 9 | 56 | — |

## 1 rebind evidence（9F+0E=9）

- 定性：存量红（原始 discover 暴露，非本续单引入）。处置：原单 e1b0e806 分支已修复，c3fdf545 复跑本类 0F+0E。
- 日志锚点：`c1-discover-original-20261223.log` 下表行号。

| 结果 | 原始失败用例（全名） | 日志行 |
|---|---|---:|
| FAIL | `test_evidence_binding.TestRebind.test_concurrent_same_version_only_one_wins` | L17 |
| FAIL | `test_evidence_binding.TestRebind.test_event_anchor_form` | L18 |
| FAIL | `test_evidence_binding.TestRebind.test_idempotent_replay_writes_once` | L19 |
| FAIL | `test_evidence_binding.TestRebind.test_non40_sha_rejected` | L20 |
| FAIL | `test_evidence_binding.TestRebind.test_old_review_verdict_after_rebind_cannot_take_effect` | L21 |
| FAIL | `test_evidence_binding.TestRebind.test_rebind_success_invalidates_review_and_close_binds_new_sha` | L22 |
| FAIL | `test_evidence_binding.TestRebind.test_second_rebind_rejected` | L23 |
| FAIL | `test_evidence_binding.TestRebind.test_version_cas_conflict` | L24 |
| FAIL | `test_evidence_binding.TestRebind.test_wrong_anchor_rejected` | L25 |

## 2 turn report（4F+0E=4）

- 定性：存量红（原始 discover 暴露，非本续单引入）。处置：原单 e1b0e806 分支已修复，c3fdf545 复跑本类 0F+0E。
- 日志锚点：`c1-discover-original-20261223.log` 下表行号。

| 结果 | 原始失败用例（全名） | 日志行 |
|---|---|---:|
| FAIL | `test_device_turn_report.TestDeviceTurnIngest.test_batch_keeps_agents_separate_and_empty_does_not_clear` | L11 |
| FAIL | `test_device_turn_report.TestDeviceTurnIngest.test_idempotent_replay_sequence_and_no_task_write` | L12 |
| FAIL | `test_device_turn_report.TestDeviceTurnIngest.test_stranger_cannot_report_and_registered_instance_can` | L13 |
| FAIL | `test_hand_turn_report_route.TestHandTurnReportRoute.test_route_errors_match_the_tool` | L26 |

## 3 reporter 集成（2F+0E=2）

- 定性：存量红（原始 discover 暴露，非本续单引入）。处置：原单 e1b0e806 分支已修复，c3fdf545 复跑本类 0F+0E。
- 日志锚点：`c1-discover-original-20261223.log` 下表行号。

| 结果 | 原始失败用例（全名） | 日志行 |
|---|---|---:|
| FAIL | `test_hand_turn_reporter.HandServerIntegrationTest.test_control_pause_resume_stop_turn_reports` | L27 |
| FAIL | `test_hand_turn_reporter.HandServerIntegrationTest.test_step_agent_and_plain_agent_end_to_end` | L28 |

## 4 composite GitHub（9F+0E=9）

- 定性：存量红（原始 discover 暴露，非本续单引入）。处置：原单 e1b0e806 分支已修复，c3fdf545 复跑本类 0F+0E。
- 日志锚点：`c1-discover-original-20261223.log` 下表行号。

| 结果 | 原始失败用例（全名） | 日志行 |
|---|---|---:|
| FAIL | `test_mcp_composite_tools.TestCompositeMcpE2E.test_single_mcp_call_checks_pr_end_to_end` | L29 |
| FAIL | `test_mcp_composite_tools.TestCompositeToolRegistrationAndFences.test_audit_logging_for_github_composite_tools` | L30 |
| FAIL | `test_mcp_composite_tools.TestCompositeToolRegistrationAndFences.test_token_missing_fails_closed` | L31 |
| FAIL | `test_mcp_composite_tools.TestCompositeToolRegistrationAndFences.test_works_when_writes_disabled` | L32 |
| FAIL | `test_mcp_composite_tools.TestGithubCheckPr.test_403_on_check_runs_degrades_gracefully_to_workflow_runs` | L33 |
| FAIL | `test_mcp_composite_tools.TestGithubCheckPr.test_double_403_degrades_to_unavailable_without_error` | L34 |
| FAIL | `test_mcp_composite_tools.TestGithubCheckPr.test_happy_path_aggregates_pr_checks_comments_and_readiness` | L35 |
| FAIL | `test_mcp_composite_tools.TestGithubCheckPr.test_merge_readiness_blockers` | L36 |
| FAIL | `test_mcp_composite_tools.TestGithubCheckPr.test_non_403_error_still_surfaces` | L37 |

## 5 project status（1F+0E=1）

- 定性：存量红（原始 discover 暴露，非本续单引入）。处置：原单 e1b0e806 分支已修复，c3fdf545 复跑本类 0F+0E。
- 日志锚点：`c1-discover-original-20261223.log` 下表行号。

| 结果 | 原始失败用例（全名） | 日志行 |
|---|---|---:|
| FAIL | `test_mcp_composite_tools.TestProjectStatus.test_snapshot_defaults_and_merges_filter` | L38 |

## 6 governance seat alias（1F+0E=1）

- 定性：存量红（原始 discover 暴露，非本续单引入）。处置：原单 e1b0e806 分支已修复，c3fdf545 复跑本类 0F+0E。
- 日志锚点：`c1-discover-original-20261223.log` 下表行号。

| 结果 | 原始失败用例（全名） | 日志行 |
|---|---|---:|
| FAIL | `test_mcp_governance.GovernanceCatalogTests.test_named_seat_aliases_include_instance_suffixes` | L40 |

## 7 outbox（4F+6E=10）

- 定性：存量红（原始 discover 暴露，非本续单引入）。处置：原单 e1b0e806 分支已修复，c3fdf545 复跑本类 0F+0E。
- 日志锚点：`c1-discover-original-20261223.log` 下表行号。

| 结果 | 原始失败用例（全名） | 日志行 |
|---|---|---:|
| ERROR | `test_mcp_outbox_idempotency.OutboxIdempotencyTests.test_duplicate_github_open_pr_same_key_returns_same_pr` | L3 |
| ERROR | `test_mcp_outbox_idempotency.OutboxIdempotencyTests.test_github_open_pr_422_falls_back_to_existing_pr` | L4 |
| ERROR | `test_mcp_outbox_idempotency.OutboxIdempotencyTests.test_github_open_pr_same_key_different_body_conflicts` | L5 |
| ERROR | `test_mcp_outbox_idempotency.OutboxIdempotencyTests.test_github_open_pr_same_key_different_title_conflicts` | L6 |
| ERROR | `test_mcp_outbox_idempotency.OutboxIdempotencyTests.test_github_open_pr_without_store_ignores_key` | L7 |
| ERROR | `test_mcp_outbox_idempotency.OutboxIdempotencyTests.test_stale_pending_pr_reservation_reclaimed` | L8 |
| FAIL | `test_mcp_outbox_idempotency.OutboxIdempotencyTests.test_concurrent_same_key_different_body_one_gets_409` | L41 |
| FAIL | `test_mcp_outbox_idempotency.OutboxIdempotencyTests.test_concurrent_same_key_same_body_single_post` | L42 |
| FAIL | `test_mcp_outbox_idempotency.OutboxIdempotencyTests.test_github_open_pr_422_different_body_conflicts` | L43 |
| FAIL | `test_mcp_outbox_idempotency.OutboxIdempotencyTests.test_stale_pending_pr_different_body_conflicts` | L44 |

## 8 tools trim（2F+0E=2）

- 定性：存量红（原始 discover 暴露，非本续单引入）。处置：原单 e1b0e806 分支已修复，c3fdf545 复跑本类 0F+0E。
- 日志锚点：`c1-discover-original-20261223.log` 下表行号。

| 结果 | 原始失败用例（全名） | 日志行 |
|---|---|---:|
| FAIL | `test_mcp_tools_trim.ToolsListTrimTests.test_empty_allowlist_config_falls_back_to_default` | L45 |
| FAIL | `test_mcp_tools_trim.ToolsListTrimTests.test_worker_gets_curated_catalog` | L46 |

## 9 OAuth CIMD（1F+0E=1）

- 定性：存量红（原始 discover 暴露，非本续单引入）。处置：原单 e1b0e806 分支已修复，c3fdf545 复跑本类 0F+0E。
- 日志锚点：`c1-discover-original-20261223.log` 下表行号。

| 结果 | 原始失败用例（全名） | 日志行 |
|---|---|---:|
| FAIL | `test_oauth_cimd.CimdFetchGuardTests.test_fetch_rejects_redirect_status_and_non_json` | L48 |

## 10 platform（2F+0E=2）

- 定性：存量红（原始 discover 暴露，非本续单引入）。处置：原单 e1b0e806 分支已修复，c3fdf545 复跑本类 0F+0E。
- 日志锚点：`c1-discover-original-20261223.log` 下表行号。

| 结果 | 原始失败用例（全名） | 日志行 |
|---|---|---:|
| FAIL | `test_platform.TestAuthAndProtocol.test_initialize_and_ping_no_auth` | L49 |
| FAIL | `test_platform.TestAuthAndProtocol.test_rate_limit` | L50 |

## 余项边界（不混入十类）

余项 12F+3E=15 条原始失败名同样在 `c1-discover-original-20261223.log` 中（十类 41 条之外的 FAIL/ERROR 行），含 loader 孤儿 `test_embedded_python_control`、`test_p3_opencode` 两测——保留未删、未降门槛，删测须单独审查批准。余项处置与留账见原单证据，不在本表逐类展开，也不计入十类计数。
