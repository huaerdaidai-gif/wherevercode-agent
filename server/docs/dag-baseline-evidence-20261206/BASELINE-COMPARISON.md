# 37e4903b / 91eead6e 恢复 DAG — 基线对照证据

补 ChatGPT 审查缺口：分支头全量 139 项测试的 2 项失败是否为既有失败，
以及此前日志头部基线 c1d1ae6e 与申报基线 7c839bfd 不符的问题。
本证据用**申报基线 7c839bfd**与分支头在**同一条命令**下重跑全量，
原始日志随附。

## 两个 checkout

| | SHA（完整） | 说明 |
|---|---|---|
| 基线 | 7c839bfd57f5d2b0823ccbcff9ccadb9ee5a520e | "Add S1 dependencies and parallel-work note for task 35f548f9"（纯文档提交） |
| 分支头 | 95fabab3a06734e11f89abb95e872823f9f01f12 | feat/recovery-dag-20261204 头（Round-3 rework，91eead6e 审查返工） |

## 命令（两边完全相同）

```
python3 -m unittest discover -s . -p "test_*.py"
```

各 checkout 由 Git Data API 干净物化（逐 blob base64 落盘），无本地改动。
运行环境：本机 VM，Python 3.12。基线 2026-12-05 23:25 UTC 起跑，
分支头 23:26 UTC 起跑。

## 汇总行

| | Ran | 结果 |
|---|---|---|
| 基线 7c839bfd | 116 tests in 73.107s | FAILED (failures=2) |
| 分支头 95fabab3 | 139 tests in 73.981s | FAILED (failures=2) |

## 失败集合对照

| 失败测试 | 基线 | 分支头 | 同因核对 |
|---|---|---|---|
| test_tools_list_agent_vs_owner (test_v5_platform.TestAuthAndProtocol) | FAIL | FAIL | 同行 test_v5_platform.py:198，`assertEqual(len(names), 13)`，均为 `AssertionError: 37 != 13`（测试期望 13 个工具，服务端现暴露 37 个——旧断言未跟上工具集增长） |
| test_unknown_tool_is_error_envelope (test_v5_platform.TestAuthAndProtocol) | FAIL | FAIL | 同行 test_v5_platform.py:216，`assertEqual(status, 200)`，均为 `AssertionError: 409 != 200` |

（两份原始日志中失败体仅 checkout 目录路径不同，断言行与数值完全一致。）

## 新增测试与回归

- 分支头比基线多 23 项测试（116 → 139），来自新增的 test_recovery_dag.py
  与 taskflow.py，**全部通过**。
- 分支头**无基线之外的新增失败**：失败集合与基线完全相同（2 项，同名同因）。

## 结论

分支头 95fabab3 的 2 项失败是**既有失败**：在申报基线 7c839bfd 的
同命令全量重跑中以同名、同行、同断言、同数值复现。分支改动本身
引入 0 回归、新增 23 项测试全过。

## 文件

- baseline-7c839bfd-raw.log — 基线原始输出（含头部 CHECKOUT_SHA / 命令 / 时间）
- head-95fabab3-raw.log — 分支头原始输出（同上）
- BASELINE-COMPARISON.md — 本文件
