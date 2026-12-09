# MCP 治理收尾审计（2026-12-09）

## 1. 98 vs full54

`v5_platform.AGENT_TOOL_DEFS` 是完整 Agent 工具目录，`_WORKER_PROFILES["worker_full"]` 是 Worker 安全目录。两者不是同一个概念：full54 只表示 Worker 可见/可调用的最小全集，不能把 coordinator、owner、频道管理和席位管理工具误放进 Worker。

差集的完整 44 项由 `mcp_governance.catalog_gap_report(AGENT_TOOL_DEFS, _WORKER_PROFILES["worker_full"])` 按工具名排序生成；每项同时带稳定原因标签，避免手工维护清单漂移。原因分为：

- `github capability outside worker full profile`：超出 Worker full 的 GitHub 能力；
- `channel/seat administration outside worker full profile`：频道或席位管理；
- `seat administration outside worker full profile`：席位行政能力；
- `coordinator or evidence-repair control outside worker full profile`：协调/证据修复控制；
- `owner/coordinator control outside worker full profile`：负责人或协调者专属控制。

回归测试锁定总目录 98、Worker full 54、差集 44，并断言差集已排序且每项有原因。新增工具时测试会直接暴露数字或差集变化，而不会静默接受错误的“full”。

## 2. 席位指派与 tools/call 围栏

默认席位映射为：ChatGPT、小豆、TRAE → `worker_review`；Muse → `worker_code`；AGY、Manus → `worker_core`；管理席 → `worker_full`。支持带稳定实例后缀的席位 id（例如 `manus-2`、`agy-prod`），显式 `tool_profile` 仍优先；未知席位继续安全回退 `worker_full`。

`tools/list` 与 `tools/call` 共用 `_worker_tool_names`。因此隐藏工具不仅不展示，越权的 `tools/call` 也返回 `unknown_tool`，不会因为猜中工具名而绕过白名单。

## 3. 旧读折叠 / Prompt Cache 排查

仓库中未发现独立的 Prompt Cache 实现或会原地改写历史消息的折叠逻辑。频道归档、撤回和 DM 合并均保留历史或使用软状态；`awm/mcp_checkpoint.py` 使用 `(scope, stream, seq)` 主键和 compare-and-swap，只允许单调推进游标，旧读不会覆盖新读。

结论：无需对历史记录做原地修复；消费侧应继续以 checkpoint 作为读取边界。若未来加入折叠/缓存，必须按 scope+stream 写入新 checkpoint，禁止回写历史正文或降低 seq。
