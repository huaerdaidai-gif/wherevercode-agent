# Termux 实机验证步骤清单（Hand 正式托管 AGY CLI）

适用设备：Android Termux（如机主小米 12），已安装 Termux、Termux:Boot（开机自启）、Python 3.10+ 与 `~/.local/bin/agy`。

## 1. 一条命令安装（装齐 Hand + 看门狗 + Termux:Boot + wake-lock）

在仓库根目录执行：

```sh
sh server/install-hand.sh --port 18743 --device-id mi12-hand --display-name "Mi12 Hand"
```

（也可直接从安装包目录执行 `sh android/app/src/main/assets/install/install-hand.sh --version 1.5.7 --bundle-dir server --port 18743`。）

**预期输出**：
1. 打印 `已申请 Termux 唤醒锁 (termux-wake-lock)，防止手机锁屏休眠断网。`
2. 打印 `已注册 Termux:Boot 自启动脚本（~/.termux/boot/25-wherevercode-hand）与看门狗（.../wherevercode-hand-watchdog.sh）。`
3. 最后打印一行机读回执，且 `service=termux-watchdog`：
   ```text
   V5_HAND_INSTALLED device_id=mi12-hand fingerprint=<64位hex> pair_code=... port=18743 version=... state_dir=... python=... service=termux-watchdog
   ```

## 2. 验证安装资产与文件权限

```sh
ls -la ~/.termux/boot/25-wherevercode-hand \
  ~/.local/share/wherevercode/wherevercode-hand/wherevercode-hand \
  ~/.local/share/wherevercode/wherevercode-hand/wherevercode-hand-watchdog.sh \
  ~/.local/share/wherevercode/wherevercode-hand/hand.pid \
  ~/.local/share/wherevercode/wherevercode-hand/watchdog.pid
```

**预期输出**：
- 上述 5 个文件全部存在；脚本权限为 `0700`，PID 文件权限为 `0600`。
- `cat ~/.local/share/wherevercode/wherevercode-hand/watchdog.log` 中出现 `看门狗启动` 与 `已拉起 Hand 进程 pid=...`。

## 3. 验证应用层探活（health）与不污染配对表

```sh
wherevercode-hand health
wherevercode-hand pair-list
```

**预期输出**：
- `health` 返回 JSON 并退出码 `0`：
  ```json
  {"type": "wherevercode_health_ok", "version": 1, "device_id": "mi12-hand", "pid": 12345, "uptime_seconds": 12.3, "agents_count": 1}
  ```
- `pair-list` 仍为 `{}`（或仅含已配对设备），无探活产生的脏记录。

## 4. 验证 ACP 优先发现（即使 `~/.local/bin` 不在 `PATH`）与非 ACP 适配层

```sh
PATH="/data/data/com.termux/files/usr/bin:/usr/bin:/bin" wherevercode-hand discover
wherevercode-hand agents
```

**预期输出**：
- `discover` 直接消费官方 ACP Registry 条目格式（内置标准种子，或通过 `--acp-registry <registry.json>` / `state-dir/acp_registry.json` 载入官方 `registry.json`）：
  - `antigravity-acp`（本机 `~/.local/bin/agy` 原生支持 `agy acp --stdio`）：`protocol: "acp"`、`installed: true`、`available: true`、`version` 为 ACP `initialize` 返回的 `agentInfo.version`（如 `1.5.26`）、`probe_status: "available"`、`acp.protocolVersion: 1`、`acp.agentCapabilities` 非空。
  - 其他未安装的 ACP Registry Agent（`claude-acp`、`codex-acp`、`gemini`、`github-copilot-cli`、`opencode`、`qwen-code`、`grok-build` 等）明确上报 `probe_status: "not_installed"`、`available: false`，且不出现在 `agents` 登记列表中。
- 若需接入不讲 ACP 的私有/旧版 CLI，可在 `~/.wherevercode/hand-server/non_acp_adapters.json` 中仅填写启动命令与探测方式（`command` + `probe.args`），Hand 会将其转为与 ACP 相同的统一登记/状态模型（`protocol: "adapter"`、`source: "non-acp-adapter"`）。

> **核实结论**：
> - `agy`（Google Antigravity CLI）：**原生支持 ACP**（`agy acp --stdio`，且已收录于官方 ACP Registry `id: "antigravity-acp"`），实机 `initialize` 握手成功。
> - `grok build`（xAI Grok Build CLI）：**原生支持 ACP**（`grok agent stdio` / `@xai-official/grok`，且已收录于官方 ACP Registry `id: "grok-build"`）。

## 5. 验证看门狗：进程强杀自拉起

```sh
OLD_PID=$(cat ~/.local/share/wherevercode/wherevercode-hand/hand.pid)
kill -9 "$OLD_PID"
sleep 35
NEW_PID=$(cat ~/.local/share/wherevercode/wherevercode-hand/hand.pid)
echo "old=$OLD_PID new=$NEW_PID"
wherevercode-hand health
tail -n 10 ~/.local/share/wherevercode/wherevercode-hand/watchdog.log
```

**预期输出**：
- `NEW_PID` 非空且不等于 `OLD_PID`；
- `wherevercode-hand health` 返回 `wherevercode_health_ok` 且 `pid` 等于 `NEW_PID`；
- `watchdog.log` 记录 `检测到 Hand 进程未运行，自动拉起……` 与 `已拉起 Hand 进程 pid=<NEW_PID>`。

## 6. 验证看门狗：假死探活重启（SIGSTOP 冻结主进程）

（为加速验证，可先临时将环境变量 `WHEREVERCODE_HAND_HEALTH_INTERVAL=5` 重启看门狗，或等待默认 30s×3≈100s。）

```sh
STUCK_PID=$(cat ~/.local/share/wherevercode/wherevercode-hand/hand.pid)
kill -STOP "$STUCK_PID"
# 等待超过 3 个探活周期（默认约 105 秒）
sleep 105
RECOVERED_PID=$(cat ~/.local/share/wherevercode/wherevercode-hand/hand.pid)
echo "stuck=$STUCK_PID recovered=$RECOVERED_PID"
wherevercode-hand health
tail -n 15 ~/.local/share/wherevercode/wherevercode-hand/watchdog.log
```

**预期输出**：
- `watchdog.log` 依次记录 `Hand 探活失败（1/3）`、`（2/3）`、`（3/3）`、`连续探活失败达阈值，判定假死，重启 Hand`、`已拉起 Hand 进程 pid=<RECOVERED_PID>`；
- `RECOVERED_PID` 不等于 `STUCK_PID`；
- `wherevercode-hand health` 恢复正常返回 `wherevercode_health_ok`。

## 7. 验证 Termux:Boot 开机自启与锁屏保活

1. 手机系统设置中关闭 Termux 与 Termux:Boot 的电池优化（小米 MIUI/HyperOS 设为「无限制」并允许自启动）。
2. 手动模拟开机触发：`sh ~/.termux/boot/25-wherevercode-hand`（若已有看门狗在运行，单实例保护应确保不会出现重复看门狗进程：`ps -ef | grep wherevercode-hand-watchdog` 仅 1 条）。
3. 重启手机，解锁后等待 30 秒，在 Termux 中执行 `wherevercode-hand health`，预期直接返回 `wherevercode_health_ok`。
4. 锁屏 10 分钟后从另一台设备或 App 发起 hello/health，预期直连成功、未断网。

## 8. 卸载清理验证（可选）

```sh
sh android/app/src/main/assets/install/uninstall-hand.sh
```

**预期输出**：
- 看门狗与 Hand 进程均已停止（无残留进程复活 Hand）；
- `~/.termux/boot/25-wherevercode-hand` 已删除；
- 已生成授权映射备份文件，提示 `WhereverCode Hand 已卸载`。
