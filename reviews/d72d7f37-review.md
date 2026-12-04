approve

## 结论概览

审查对象：`fix/hand-security-audit-d72d7f37`（3cdc763）相对 `main`（f241bd2）的全部改动。结论：F11（符号链接/路径逃逸）与 F2（运行权限、配对授权、未配对能力披露）的修复在双份 Hand 实现中真实成立，回归测试覆盖修复点且通过，未发现阻断性新问题。已实际运行 `PYTHONPATH=. python3 -m unittest server.test_hand_security_audit server.test_hand_server`：46 项全部通过；将同一回归测试文件放到 main 基线代码上复跑，得到 11 项子测试 FAIL，与报告 `docs/HAND_SECURITY_AUDIT_F11_F2.md` 声明一致，证明测试确实复现并覆盖了缺陷。

## ① F11 / F2 修复是否真实成立

### F11 符号链接与路径逃逸（双份实现均已修复）

- `server/hand_server.py:873-886` 与 `android/app/src/main/assets/install/hand_server.py:2096-2105` `_resolve_path`：新增 `\x00` NUL 字节、反斜杠/绝对路径前缀拦截，`..` 判定改为 `rel.replace("\\","/").split("/")`，并用 `os.path.realpath` + `_is_within_base` 做真实路径门禁，替换原先仅按 `os.sep` 拆分的词法检查。修复成立。
- `server/hand_server.py:890-906` 与 `android/.../hand_server.py:2112-2126` `_do_list`：目录项若为符号链接，先用 `os.path.realpath` + `_is_within_base(base, resolved)` 判定 `is_dir`，越界链接不再泄露 `is_dir: true`。修复成立。
- `server/hand_server.py:915-951` 与 `android/.../hand_server.py:2137-2175` `_do_read`：改用 `O_NOFOLLOW | O_NONBLOCK` 打开，`os.fstat` + `stat.S_ISREG` 校验普通文件，并二次校验读取字节数上限；FIFO/符号链接/字符设备不再被跟随或阻塞。修复成立。
- `server/hand_server.py:957-997` 与 `android/.../hand_server.py:2179-2229` `_do_write`：`os.makedirs` 后先二次 `_resolve_path` 复核再以 `O_NOFOLLOW` + `O_CREAT | O_TRUNC` 打开，`stat.S_ISREG` 校验后写入。修复成立。
- `android/.../hand_server.py:4264,4288,4316,4365` `_mcp_call_tool`：list/read/write/run 的文件夹门禁由词法 `canonical_folder(folder) not in _servable_folders(...)` 改为 `is_folder_authorized(folder, ...)`（`android/.../hand_server.py:515` 基于 `os.path.realpath`）。修复成立。

### F2 运行权限 / 配对授权 / 未配对披露（双份实现均已修复）

- `android/.../hand_server.py:1042-1072` `authorized_folders`：删除对 `resolve_adapters(...)[agent_id]["folder"]` 与 `agent_config(...)["folder"]` 的隐式自动授权，仅保留显式 `auth.json` + `project_grants.json`，与源码版对齐，封堵“空 auth.json 时自动回退授权整个 $HOME”的越权。修复成立。
- `server/hand_server.py:1024` 与 `android/.../hand_server.py:2258` `_do_run`：`len(argv) < 3` 收紧为 `len(argv) != 3`（`__control__` 分支在该检查之前，不受影响）。修复成立。
- `server/hand_server.py:787-820` 与 `android/.../hand_server.py:1747-1780` `_is_forbidden_grant_dir` + `_do_authorize_project_folder`：新增 NUL 拦截，并拒绝 `state_dir` 及其祖先/子目录、`/`、`/etc` `/proc` `/sys` `/dev` `/root` `/var` `/usr` `/bin` `/sbin` `/lib` `/boot` `~/.ssh`。修复成立。
- `android/.../hand_server.py:1546-1557` `_handle_pending_pairing`：`status == "REVOKED"` 现在在读取密封帧后、`check_pair_code` 之前拦截并返回 `ERR_PAIR_REVOKED`，不再消耗配对码。修复成立。
- `android/.../hand_server.py:1198-1205` `_handle_connection`：已 APPROVED 客户端重发 `cross_device_pair_confirm` 直接幂等返回 `cross_device_pair_approved`，不再调用 `check_pair_code`，不再误消耗/锁定配对码。修复成立。
- `server/hand_server.py:642-643` 与 `android/.../hand_server.py:1162-1169` hello 回包：新增 `client_status`，`agents` 仅在 `APPROVED` 时返回；打包版 `hand_version`/`update_supported`/`extensions` 同步仅在 `APPROVED` 时下发。修复成立。

## ② 回归测试是否覆盖修复点

- `server/test_hand_security_audit.py` 新增 8 个测试，通过 `BOTH_MODULES` 同时覆盖源码版与打包版，逐项对应四类边界：符号链接逃逸（list/read/write/悬空链接/NUL/FIFO）、MCP 文件夹 realpath 门禁、空 auth 不自动授权、run 严格 argv、授权目录拒绝 state_dir/祖先/系统目录、REVOKED 不能自恢复、APPROVED 重确认不消耗配对码、未配对 hello 不泄露 agents/extensions。覆盖充分。
- `android/app/src/test/java/wherevercode/agent/core/security/SafePathsTest.kt:93-99` 新增用例覆盖 `argsEscapingRoot` 对“根内相对符号链接指向根外”的识别，与 `SafePaths.kt:97-106` 的新逻辑一一对应。
- `server/test_hand_server.py` 3 处（`test_hello_returns_agents_and_pending`、`test_hello_agents_include_git_repos`、`test_hello_agents_non_git_folder_repos_empty`）补充 `approve_client()` 并适配“未批准 hello 不返回 agents”的新行为，避免既有用例因行为变更失效。

## ③ 是否引入新问题

未发现阻断性新问题。以下为非阻断性观察，供合并后跟进：

- TOCTOU 残余窗口：`_do_write` 中“二次 `_resolve_path` 复核”与 `os.open` 之间仍可被交换中间目录，但叶子 `O_NOFOLLOW` + 复核已显著收窄；该限制已在 `SafePaths.kt:26-29` 明示，符合 fail-closed 原则。
- `SafePaths.kt:97-106` 对“根内悬空符号链接”也会判为逃逸（fail-closed 的过度收紧），属保守行为收紧，不产生安全回退。
- `_resolve_path` 拒绝含反斜杠的相对文件名（Linux 上合法的边角文件名），属 fail-closed 取舍，报告已注明。
- 未配对客户端不再收到 `hand_version`/`update_supported`/`extensions`；`android/.../transport/DirectTransport.kt:191-236` 以 `optString`/`optBoolean` 兜底缺失字段，不会崩溃，但自更新与扩展列表能力需待配对后方可见，属有意收紧。
- 报告 §2.2“风险登记”中 `update_hand` 仅核对客户端自报 sha256、`BUILTIN_EXTENSIONS` 默认追加 `-y/--always-approve/--dangerously-skip-permissions`、`run_cli_agent` 未加 `--` 分隔等，均为本次**未修复、显式登记供决策**的外部风险，非本分支引入，不构成本次回归。

## 实际读过的文件清单

- docs/HAND_SECURITY_AUDIT_F11_F2.md
- server/hand_server.py
- android/app/src/main/assets/install/hand_server.py
- server/test_hand_security_audit.py
- server/test_hand_server.py
- android/app/src/main/java/wherevercode/agent/core/security/SafePaths.kt
- android/app/src/test/java/wherevercode/agent/core/security/SafePathsTest.kt
- android/app/src/main/java/wherevercode/agent/core/transport/DirectTransport.kt
