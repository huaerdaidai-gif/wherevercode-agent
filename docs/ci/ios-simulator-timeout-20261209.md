# iOS 模拟器单测超时调查（2026-12-09）

## 结论

现有日志**不能证明某个 XCTest 用例或 suite 稳定挂住**。可确认的失败点是 `xcodebuild test-without-building` 在启动/测试会话期间长时间没有输出，被 `.github/workflows/ios.yml` 的空闲 watchdog 以 `rc=124` 终止；同一测试清单在 PR 77 的 CI 重试中完整通过。更准确的根因表述是：模拟器/XCTest runner 会话存在间歇性静默窗口，而当前 75 秒 stdout-idle watchdog 将其作为 hang 杀掉；失败分支又删除了捕获日志，无法反推出静默期间的具体测试。

## 证据

- 主线 run [48322483684](https://github.com/huaerdaidai-gif/wherevercode-agent/actions/runs/48322483684)：模拟器到达 `Booted`，编译成功；首次 `xcodebuild` 在无输出 90 秒后被 watchdog 终止（该次耗时 95 秒）；重置模拟器后再次无输出 160 秒，`rc=124`（该次耗时 182 秒），单步最终耗时 335 秒。
- 主线 run [48325871074](https://github.com/huaerdaidai-gif/wherevercode-agent/actions/runs/48325871074)：同一 `Join pre-booted simulator & run simulator-only unit tests` 步失败；attempt 2 以 `rc=124` 结束（176 秒），单步总耗时 332 秒。两次主线运行的 iOS build、SPM tests、Contract & Wiring 检查均成功。
- PR 77 绿色 run [48322493675](https://github.com/huaerdaidai-gif/wherevercode-agent/actions/runs/48322493675)，提交 `14523de2c00387db8d01d00d32780c58cd93e717`：相同模拟器测试步骤最终在 attempt 2 成功（158 秒；步骤总计 306 秒）。XCTest 报告 113 tests、0 failures、实际测试执行 9.319 秒；输出的最慢 suite 为 `ScreenshotRenderTests=8.9s`，其他显示的 top suites 不超过 0.1 秒。因此没有证据把主线失败归因于 ScreenshotRenderTests 或任何单个测试。
- `ios.yml` 当前步骤（main `562d8133ca7ba83a85fce4f460203eb81306e1e5`，workflow blob `892e98d278e12356c4b84c48c7b954113409cc84`）设 `timeout-minutes: 10`；每次 xcodebuild 使用 `run_with_idle_cap 75 240`，启用 XCTest 单测时限 60/120 秒，并在 `rc=124` 后重置模拟器并重试一次。watchdog 的超时路径 `rm -f "$logf"` 后直接返回，没有先把该次日志复制到 `/tmp/ios-sim-test.log`；失败时未生成可用 `.xcresult` 覆盖率附件，因而失去了测试级证据。

## 后续建议（需 workflow 维护者实施）

1. watchdog 超时前先保留临时 xcodebuild stdout/stderr 和部分 `.xcresult`，并作为 CI artifact 上传；不要在采集前删除。
2. 为每个 `-only-testing` class 或小组打印明确起止标记并单独记录耗时，才能把下一次静默窗口关联到某个 suite。
3. 根据已观测的冷启动/重试时长校准 idle cap 和 job 总时限；不要只扩大总 timeout 而继续丢失失败日志。

## 本分支范围

WhereverCode 官方 GitHub 写入接口明确拒绝 `.github/workflows/` 路径，因此本分支只提交上述诊断记录；没有改动测试代码，也没有把无法证实的具体 XCTest 用例标成根因。要真正调整 watchdog 和日志保留，需要有权限的维护者修改 `ios.yml`。本 sandbox 为 Linux，未运行 Xcode/iOS 模拟器；验证依据为上述 PR/main 的真实 GitHub Actions 测试日志。
