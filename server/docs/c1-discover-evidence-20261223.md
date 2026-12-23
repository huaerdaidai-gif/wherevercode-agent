# C1 四路全量 discover 复跑证据（e1b0e806 返修）

- 固定头：`2fc645d32a8fa745f33a1fc030cb33f89d323985`（分支 `fix/c1-hand-reds-e1b0e806-20261223`）
- 原始日志：同目录 `c1-discover-20261223.log`（仅脱敏 token 指纹与本地路径）
- 环境：本地 VM，Python 3.12.3，cryptography 46.0.7；命令与 main `server.yml`
  hand-server-discover job 四路一致：
  `PYTHONPATH=server:. python -m unittest discover -s <dir> -p 'test_*.py'`

## 四路结果（原始返回码见日志 rc_* 行）

| 路 | Ran | 结果 | rc |
|---|---|---|---|
| root `-s server` | 1154 | FAILED (failures=1, errors=11, skipped=7)，745.463s | 1 |
| wake `-s server/wake` | 86 | FAILED (failures=1) | 1 |
| awm `-s server/awm/tests` | 41 | OK | 0 |
| scripts `-s server/scripts` | 0 | NO TESTS RAN | 5 |

合计：**2F + 11E = 13**（skipped 7 不计通过）。

## 下降对账

原始（cd9c586c 日志，GPT 审查口径）：总量 47F+9E=56；十类 35F+6E=41；余项 12F+3E=15。

本次按同一十类映射（main server.yml 类别规则）逐条核对 13 条 FAIL/ERROR：
**十类映射内 0F+0E，41 条全部消除**，与逐类修复计数对得上。

余项口径须如实说明，不做干净的 15→13 对减：本次 13 条全部在十类映射外，
其中 7 条为本地沙盒环境错误（UDP `PermissionError: [Errno 1] Operation not
permitted`：test_discovery×3、test_hand_nat×3、test_hand_server UDP×1），
原始 CI 日志无此环境限制，故 ERROR 总数 9→11 是环境注入、非回归。
非环境余项 6 条：

1. loader 孤儿 2（保留不删，见下）。
2. seat_rename ERROR 1（traceback 见下，单独追踪）。
3. `test_dispatched_connector_claim.test_repeat_claim_is_idempotent_for_owner`
   ERROR `KeyError: 'execution_generation'`（单独复跑亦红，余项留账）。
4. `test_seat_active_instance.test_catalog_boundary` FAIL `73 != 71`：
   本分支工具注册 71→73 的漏改断言，本次提交同步为 73，单文件复跑
   Ran 10 OK。修后非环境余项为 5 条。
5. wake `test_wake_call_contract` FAIL：payload 新增 `assignee_id` 与
   契约断言 `{task_id, channel_id, wake_attempt}` 不符（余项留账，
   契约变更须审查裁定，不在本单擅自改断言）。

## loader 孤儿两测（保留，未删，未降门槛）

```
ERROR: test_embedded_python_control (unittest.loader._FailedTest.test_embedded_python_control)
FileNotFoundError: [Errno 2] No such file or directory: '<repo>/android/app/src/main/python/agent_runner.py'

ERROR: test_p3_opencode (unittest.loader._FailedTest.test_p3_opencode)
ModuleNotFoundError: No module named 'p3_opencode'
```

被测文件/模块已不存在。按 GPT 裁定不批准删除，作为独立余项保留，
在全量 discover 中如实计为未解决错误；删测须单独取得明确审查批准。

## seat_rename ERROR traceback（单独追踪）

全量 discover 内：

```
ERROR: test_owner_mcp_rename_migrates_references_keeps_token_and_alias (test_seat_rename.SeatRenameTest.test_owner_mcp_rename_migrates_references_keeps_token_and_alias)
Traceback (most recent call last):
  File "<repo>/server/test_seat_rename.py", line 257, in test_owner_mcp_rename_migrates_references_keeps_token_and_alias
    self.engine.register_agent(
  File "<repo>/server/wake/agent_wake.py", line 885, in register_agent
    raise WakeConfigError(
wake.agent_wake.WakeConfigError: agent_id is reserved by an active old-id alias
```

单独复跑 `PYTHONPATH=server:. python -m unittest server.test_seat_rename -v`：
Ran 5 tests OK。定性：顺序依赖/跨测状态污染（先行测试留下的 old-id alias
占用），非本测自身逻辑红。根因未闭环，继续单独跟踪；它阻止宣称
全量 discover 全绿，不并入十类计数，不以 continue-on-error 隐藏。

## 结论边界

十类 41 条消除有四路原始日志为据；全量仍非全绿（余项+环境如上）。
未合 main、未出包、未部署、未装机，真机 NOT_RUN。

## round3 固定头复跑（审查打回整改）

- 固定头：`c3fdf5452df1545442788148b82d3199609261ef`（交付头，非父提交；
  上轮四路实跑于父提交 `2fc645d3`，本轮在交付头原命令复跑）
- 原始日志：同目录 `c1-discover-r3-20261223.log`（仅脱敏 token 指纹与本地路径；
  含四路 Ran/FAILED/rc_* 行）
- 环境：本地 VM，Python 3.12.3，cryptography 46.0.7；命令同上四路
  `PYTHONPATH=server:. python -m unittest discover -s <dir> -p 'test_*.py'`

| 路 | Ran | 结果 | rc |
|---|---|---|---|
| root `-s server` | 1154 | FAILED (errors=12, skipped=7)，641.569s | 1 |
| wake `-s server/wake` | 86 | FAILED (failures=1) | 1 |
| awm `-s server/awm/tests` | 41 | OK | 0 |
| scripts `-s server/scripts` | 0 | NO TESTS RAN | 5 |

合计：**1F + 12E = 13**（skipped 7 不计通过）。与父提交轮 2F+11E 对账：
catalog 断言 FAIL（73 != 71）已在交付头同步为 73，本轮消失（-1F）；
root 新增 1E 为 `test_no_v5_residue.test_cleaned_surfaces` 本地缺根目录
`OPEN_SOURCE_CONFIGURATION.md` 的 FileNotFound（本地下载子集环境误差，
仓内该文件存在于固定头，非代码红；补齐后单测验证见交付帖）。
其余 11E+1F 与上轮逐条一致：本地沙盒 UDP PermissionError 7
（discovery×3、hand_nat×3、hand_server UDP×1）、loader 孤儿 2
（保留不删）、seat_rename 1（顺序依赖，单独追踪）、
dispatched_claim 1（KeyError execution_generation，余项留账）、
wake 契约 FAIL 1（assignee_id，余项留账）。

十类映射内仍 **0F+0E，41 条全部消除**；全量仍非全绿，不宣称全绿。
未合 main、未出包、未部署、未装机，真机 NOT_RUN。
