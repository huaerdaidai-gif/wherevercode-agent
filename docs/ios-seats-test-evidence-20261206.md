# fb50bab5 iOS 半测试证据（Mac 本地实跑）

- 被测提交（代码树）: baf5dd7fb2651d67c2d41b950f971c4376e84c2e
  （分支 feat/app-seats-ios-20261206；本证据提交的父提交即该 SHA，
  本提交仅新增 docs/ 下两份证据文件，代码树与被测提交逐字节一致，
  可用 compare 核验）
- 环境: Mac 本地 xcodebuild test（非 CI；CI 两次均未跑完测试步，
  故按机主指令改走本地实跑补证据）
  - DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer（Xcode 15.2）
  - 模拟器: ChannelAlignment238-20261126
    (UDID E5B47D53-D215-46EE-A077-BE58E4121868, iOS 17.2)
  - 独立 worktree 检出: /tmp/seats-ios-20261206（detached @ baf5dd7），
    derivedDataPath 在 worktree 内；Mac 主克隆的工作区未提交改动未触碰
- 命令: xcodebuild test -project ios/WhereverCodeAgent.xcodeproj
  -scheme WhereverCodeAgent -configuration Debug
  -destination 'platform=iOS Simulator,id=E5B47D53-D215-46EE-A077-BE58E4121868'
  -parallel-testing-enabled NO
  -resultBundlePath /tmp/seats-unit.xcresult
  -only-testing:WhereverCodeAgentTests
  CODE_SIGNING_ALLOWED=YES CODE_SIGN_IDENTITY="-"
- 结果: ** TEST SUCCEEDED **
  - 全量: Executed 382 tests, with 1 test skipped and 0 failures
  - WebSeatTests: Executed 48 tests, 0 failures
  - SeatUplinkTests: Executed 12 tests, 0 failures
- 原始日志: docs/seats-unit-baf5dd7.log（5,573,501 字节，
  与 Mac /tmp/seats-unit.log 同一份）
- 结果包: Mac /tmp/seats-unit.xcresult（未入仓，可按需取）
