# Hand 安全边界与双份实现审计报告（F11 / F2，任务 d72d7f37）

- **审计基线**：`origin/main` @ `f241bd2`
- **审计约束**：只补真实实现证据、安全回归测试与最小候选修复；**不扩权、不部署**。

## 1. 双份 Hand 实现核对与漂移盘点

| 实现位置 | 行数 / 大小 | 基线 SHA-256（前 16 位） | 说明 |
| --- | --- | --- | --- |
| `server/hand_server.py`（源码版） | 1,802 行 / 80,769 B | `1059f0c5fa3cedf1` | 含 `hand_turn_reporter` 集成与 38 项单测；缺少 `pair_code` / `_handle_pending_pairing` / WebSocket / MCP stdio / 扩展注册表 / 自更新。 |
| `android/app/src/main/assets/install/hand_server.py`（随 App 打包安装版） | 4,371 行 / 209,227 B | `862cf83aecd43421` | 实际安装到目标机的版本；含配对码、WebSocket `/events`、mDNS、自更新、`BUILTIN_EXTENSIONS` 与 `mcp_serve`。 |
| `android/app/src/main/assets/install/wherevercode-v5-hand-1.5.6.{tar.gz,zip}` 内 `hand_server.py` | 4,371 行 / 209,207 B | `75e82b6b22eff3cf` | **打包漂移**：较 `assets/install/hand_server.py` 落后 1 行（L1662 缺 `action == "run" and`）。本次按“不部署/不重打发版包”原则记录，待发版统一重打。 |
| `android/app/src/main/java/wherevercode/agent/core/mcp/HandServer.kt` + `SafePaths.kt`（交叉核查） | 560 行 + 124 行 | `9b8379551d818802` | Android 端 JVM stdio `LocalHand` + `HandServer`。 |

## 2. 四项安全边界审计证据与候选修复

### 2.1 符号链接逃逸（Symlink Escape）

- **真实实现证据**：
  1. 双份 `_resolve_path`（`server/hand_server.py:845`、`assets/install/hand_server.py:2084`）：未拦截 NUL 字节（`\x00` 触发未捕获 `ValueError` 导致连接异常断开），仅按 `os.sep` 拆分检查 `..`。
  2. 双份 `_do_list`（`server/hand_server.py:868-870`、`assets/install/hand_server.py:2107-2109`）：对目录项直接调用 `os.path.isdir(path)`，会跟随指向授权目录外的符号链接并泄露 `is_dir: true`。
  3. 双份 `_do_read` / `_do_write`（`server/hand_server.py:874-925`、`assets/install/hand_server.py:2113-2181`）：未使用 `O_NOFOLLOW` + `stat.S_ISREG` 防护，存在叶子符号链接/FIFO 阻塞及写入前 TOCTOU 风险。
  4. 打包版 `_mcp_call_tool`（`assets/install/hand_server.py:4211,4227,4242,4278`）：仅做词法 `canonical_folder(folder)` 比较，未做 `realpath` 门禁（`is_folder_authorized`）。
  5. 交叉核查 Android `SafePaths.kt:91-116`：`looksLikePath` 仅识别 `/`、`~`、`..`，对工作区内无分隔符的相对符号链接（如 `cat leak`，`leak -> /etc/passwd`）直接跳过 `argsEscapingRoot`。
- **候选修复**：
  - 双份 `_resolve_path` 增加 NUL 字节、反斜杠与绝对路径前缀校验；`_do_list` 对符号链接先验 `realpath` 是否在 `base` 内，越界一律不跟随；`_do_read` / `_do_write` 改用 `O_NOFOLLOW` + `O_NONBLOCK`（读）+ `stat.S_ISREG` 与写前二次 `_resolve_path` 复核。
  - 打包版 `_mcp_call_tool` 的 `list`/`read`/`write`/`run` 全部改用 `is_folder_authorized`（基于 `os.path.realpath`）及 `O_NOFOLLOW` + `S_ISREG`。
  - `SafePaths.kt` 的 `argsEscapingRoot` 对非选项相对参数检查 `Files.exists(..., NOFOLLOW_LINKS)`，若存在且 `resolveInside(root, candidate) == null` 则拒绝。

### 2.2 运行权限（`run`）

- **真实实现证据**：
  1. 打包版 `authorized_folders`（`assets/install/hand_server.py:1059-1064`）叠加 `adapter_folder`（`L3749-3753`）与 `is_folder_authorized`（`L528` 前缀放行子目录）：当 `auth.json` 为空且无 `~/workspace` 时，内置 adapter 默认目录自动回退到整个 `$HOME`，导致**未配置任何 `auth.json` 授权即可越权访问整个 `$HOME`（含 `~/.ssh` 与 `state_dir/server_key.json`）**。
  2. 双份 `_do_run`（`server/hand_server.py:949`、`assets/install/hand_server.py:2205`）：仅校验 `len(argv) < 3`，未拒绝 `["agent", agent_id, prompt, ...]` 之外的多余参数。
  3. **风险登记（未擅自改外部 CLI 行为，供审查人决策）**：
     - 打包版 `BUILTIN_EXTENSIONS`（`L3363,3375,3401`）默认附带 `-y`、`--always-approve`、`--dangerously-skip-permissions`，且 `run_cli_agent` 未在 positional `{prompt}` 前加 `--` 分隔。
     - 打包版 `wherevercode_device_admin` 的 `update_hand`（`L1865-1883`）仅核对客户端自报 `sha256`，缺乏独立代码签名验真，已配对客户端可直接替换执行任意 Python 代码。
- **候选修复**：
  - 移除打包版 `authorized_folders()` 对 `reg["folder"]` 和 `cfg["folder"]` 的隐式自动授权，与源码版对齐：仅认显式 `auth.json` 与 `project_grants.json`。
  - 双份 `_do_run` 严格要求 `len(argv) == 3`。

### 2.3 配对与授权（Pairing & Authorization）

- **真实实现证据**：
  1. 双份 `_do_authorize_project_folder`（`server/hand_server.py:786-816`、`assets/install/hand_server.py:1762-1790`）：仅拒绝 `/`，允许任意已配对客户端自授权 `self.state.dir` 本身（或其祖先目录）以及 `/etc`、`~/.ssh` 等敏感目录；一旦授权 `state_dir`，即可 `read` `server_key.json` 窃取服务端私钥，或 `write` `agents.json`/`auth.json` 提权。
  2. 打包版 `_handle_pending_pairing`（`assets/install/hand_server.py:1568-1598`）：与文档注释（`L1193,1542`“已撤销的客户端不接受配对确认，须先在服务端 `pair-approve`”）矛盾，代码仅在非配对确认帧时检查 `status == "REVOKED"`，导致 `REVOKED` 客户端仍可用配对码自行恢复 `APPROVED`。
  3. 打包版 `_handle_connection`（`L1215-1231`）：已 `APPROVED` 客户端重发 `cross_device_pair_confirm` 时仍调用 `check_pair_code`，误消耗当前活跃一次性配对码或触发锁定。
- **候选修复**：
  - 双份新增 `_is_forbidden_grant_dir`，拒绝 `self.state.dir` 及其祖先/子目录、`/` 及敏感系统目录（`/etc`、`/proc`、`/sys`、`/dev`、`/root`、`/var`、`/usr`、`/bin`、`/sbin`、`/lib`、`/boot`、`~/.ssh`）。
  - 打包版 `_handle_pending_pairing` 在验码前拦截 `status == "REVOKED"` 并返回 `ERR_PAIR_REVOKED`（不消耗配对码）。
  - 打包版已 `APPROVED` 客户端重发 `cross_device_pair_confirm` 直接幂等返回 `cross_device_pair_approved`，不再调用 `check_pair_code`。

### 2.4 未配对时的能力披露（Unpaired Capability Disclosure）

- **真实实现证据**：
  1. 源码版 `_handle_connection`（`server/hand_server.py:635-645`）：对 `PENDING`/`REVOKED`/`KEY_MISMATCH` 客户端仍在明文 `wherevercode_hello` 中返回完整 `agents`（含本机绝对目录、`available`、并触发 `git_repos_for_folder` 泄露分支与 commit），且缺少 `client_status`。
  2. 打包版 `_handle_connection`（`assets/install/hand_server.py:1161-1186`）：对未配对客户端同样明文泄露完整 `agents`（实测直接暴露 `/data/data/com.termux/files/home` 与已安装的 `codex`/`agy`），外加完整 `extensions`（含 `check_login()` 登录态与自定义扩展）及 `hand_version`/`update_supported`。
- **候选修复**：
  - 双份 `wherevercode_hello` 均返回 `client_status`；仅当 `status == "APPROVED"` 时返回真实 `agents`（打包版同时返回 `extensions`/`hand_version`/`update_supported`）；未批准一律返回 `"agents": []` 且不返回 `extensions`/`hand_version`/`update_supported`（与 Android `DirectTransport.kt:191-236` 完全兼容）。

## 3. 安全回归测试与验证结果

新增回归测试文件：`server/test_hand_security_audit.py`（同时覆盖 `server/hand_server.py` 与 `android/app/src/main/assets/install/hand_server.py`）：

- **修复前复现**：`PYTHONPATH=. python3 -m unittest server.test_hand_security_audit -v` -> **11 项子测试 FAIL**，完整复现四类问题。
- **修复后回归**：`PYTHONPATH=. python3 -m unittest server.test_hand_security_audit server.test_hand_server -v` -> 全量通过。
