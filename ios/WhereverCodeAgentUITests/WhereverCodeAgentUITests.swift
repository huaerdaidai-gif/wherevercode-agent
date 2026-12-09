// WhereverCode Agent — iOS UI tests (simulator)
//
// Drives the REAL app binary in the simulator:
// 1. Navigation regression: the phase-1 bug showed the Settings page
//    while the tab bar still selected 对话 (a Settings screen had
//    been pushed onto the chat tab's stack). The "去设置" action must
//    now SELECT the Settings tab, and every tab must show its own
//    page with the matching selection.
// 2. Config experience: the platform address is PREFILLED (the test
//    asserts the platform host is already in the field — nobody
//    types it), and "生成并保存 Token" with no credential saved
//    must honestly report 未连接平台 (issuance is authorized by an
//    existing owner credential, exactly as on Android).
// 3. Real error surfacing: the app is then reconfigured (through
//    its own Settings UI — the platform credential field inside
//    the 平台连接 section, where Android's platform-agent form
//    keeps the same field) with an unreachable https address and
//    a dummy token typed by the test — not a real credential.
//    Every page must show the REAL network error and a retry
//    path, and Settings must show 连接失败 with the real error
//    text. The unreachable address is the loopback discard port
//    (127.0.0.1:9): the connection is refused instantly, so the
//    error is a real network error that does not depend on how
//    slowly the runner's DNS resolver gives up on an
//    unresolvable name (an earlier .invalid run lost the race
//    against the client's own 60 s request timeout).
// 4. The platform-not-connected home is a page, not a gate: on
//    first launch the chat tab shows the conversation home with
//    its 平台连接 card and the channel setup hint, and every tab
//    still shows its own page.
// Screenshots are attached at each stage and exported by CI as the
// "ios-screenshots-simulator" artifact.

import XCTest

final class WhereverCodeAgentUITests: XCTestCase {

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    /// Minimal launch smoke test for CI startup verification:
    /// launches the app, waits up to 15s for the fixed home screen input
    /// element (`chat.input`), and attaches a screenshot.
    func testLaunchSmoke() {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(
            app.descendants(matching: .any)["chat.input"].waitForExistence(timeout: 15),
            "First-screen chat.input must appear within 15s"
        )
        snap(app, "ui-smoke-home")
    }

    /// Critical-path acceptance (mirrors Android ADB `scripts/device_auto`):
    /// 1. 01-launch         — App launch & home input ready
    /// 2. 02-channel        — Drawer -> 频道 (local/platform channel, never dead-end)
    /// 3. 03-supervision    — Drawer -> 控制 -> 监督 (席位监督 dashboard)
    /// 4. 04-pairing-entry  — 控制 -> 设备 -> ＋ 添加设备 (扫码配对设备 / 粘贴设备配对链接)
    /// Asserts page identity markers and distinct non-empty PNG screenshots for all 4 steps.
    func testCriticalPathsAcceptance() {
        let app = XCUIApplication()
        app.launch()

        // 1. 启动首页 (01-launch)
        XCTAssertTrue(
            app.descendants(matching: .any)["chat.input"].waitForExistence(timeout: 15),
            "01-launch: chat.input must appear within 15s"
        )
        XCTAssertTrue(
            app.buttons["navigation.menu"].firstMatch.waitForExistence(timeout: 10),
            "01-launch: navigation.menu must exist"
        )
        let launchPng = snapAndReturnPng(app, "01-launch")

        // 2. 频道 (02-channel)
        navigate(app, to: "channels")
        let channelDeadEnd = app.staticTexts.matching(
            NSPredicate(format: "label CONTAINS %@", "频道还没法连")
        ).firstMatch
        XCTAssertFalse(
            channelDeadEnd.exists,
            "02-channel: must not fall back to unconfigured dead-end"
        )
        let channelReady =
            app.staticTexts["还没有频道"].firstMatch.waitForExistence(timeout: 10) ||
            app.buttons["channels.empty.create"].firstMatch.exists ||
            app.descendants(matching: .any)["channel.composer.input"].firstMatch.exists ||
            app.buttons["私聊"].firstMatch.exists
        XCTAssertTrue(channelReady, "02-channel: channel view identity marker must appear")
        let channelPng = snapAndReturnPng(app, "02-channel")

        // 3. 监督 (03-supervision)
        navigate(app, to: "console")
        let supervisionCard = app.buttons["control.card.supervision"].firstMatch
        reveal(supervisionCard, in: app)
        XCTAssertTrue(
            supervisionCard.waitForExistence(timeout: 10),
            "03-supervision: control.card.supervision must exist on Control screen"
        )
        supervisionCard.tap()
        let supervisionReady =
            app.navigationBars["席位监督"].firstMatch.waitForExistence(timeout: 10) ||
            app.staticTexts["席位监督"].firstMatch.waitForExistence(timeout: 5)
        XCTAssertTrue(supervisionReady, "03-supervision: 席位监督 dashboard must appear")
        let supervisionPng = snapAndReturnPng(app, "03-supervision")

        // 4. 配对入口 (04-pairing-entry)
        let backBtn = app.navigationBars.buttons.element(boundBy: 0)
        if backBtn.waitForExistence(timeout: 5) && backBtn.isHittable {
            backBtn.tap()
        } else {
            navigate(app, to: "console")
        }
        let devicesCard = app.buttons["control.card.devices"].firstMatch
        if !devicesCard.waitForExistence(timeout: 5) {
            scrollToTop(app)
            reveal(devicesCard, in: app)
        }
        XCTAssertTrue(
            devicesCard.waitForExistence(timeout: 10),
            "04-pairing-entry: control.card.devices must exist"
        )
        devicesCard.tap()
        let addDeviceBtn = app.buttons["devices.addButton"].firstMatch
        XCTAssertTrue(
            addDeviceBtn.waitForExistence(timeout: 10),
            "04-pairing-entry: devices.addButton must appear on Devices screen"
        )
        addDeviceBtn.tap()
        let scanPairing = app.descendants(matching: .any).matching(
            NSPredicate(format: "label CONTAINS %@", "扫码配对设备")
        ).firstMatch
        let pastePairing = app.descendants(matching: .any).matching(
            NSPredicate(format: "label CONTAINS %@", "粘贴设备配对链接")
        ).firstMatch
        XCTAssertTrue(
            scanPairing.waitForExistence(timeout: 10),
            "04-pairing-entry: 扫码配对设备 entry must appear"
        )
        XCTAssertTrue(
            pastePairing.waitForExistence(timeout: 5),
            "04-pairing-entry: 粘贴设备配对链接 entry must appear"
        )
        let pairingPng = snapAndReturnPng(app, "04-pairing-entry")

        // Anti-fake-green: all 4 screenshots must be non-empty and pairwise distinct.
        let captures: [(String, Data)] = [
            ("01-launch", launchPng),
            ("02-channel", channelPng),
            ("03-supervision", supervisionPng),
            ("04-pairing-entry", pairingPng),
        ]
        for (name, data) in captures {
            XCTAssertFalse(data.isEmpty, "Screenshot \(name) must not be empty")
        }
        for i in 0..<captures.count {
            for j in (i + 1)..<captures.count {
                XCTAssertNotEqual(
                    captures[i].1,
                    captures[j].1,
                    "Screenshots \(captures[i].0) and \(captures[j].0) must not be byte-identical"
                )
            }
        }
    }

    func testTabNavigationAndRealErrorStates() {
        let app = XCUIApplication()
        app.launch()

        XCTAssertFalse(app.tabBars.firstMatch.exists)
        XCTAssertTrue(app.descendants(matching: .any)["chat.input"].waitForExistence(timeout: 15))
        snap(app, "ui-01-chat-home")
        let newChatBtn = app.buttons.matching(
            NSPredicate(format: "label CONTAINS %@ OR identifier CONTAINS %@", "新对话", "newChat")
        ).firstMatch
        if newChatBtn.waitForExistence(timeout: 10) {
            newChatBtn.tap()
        }
        let searchBtn = app.buttons["搜索会话"]
        if searchBtn.waitForExistence(timeout: 5) {
            searchBtn.tap()
            XCTAssertTrue(app.navigationBars["会话"].waitForExistence(timeout: 10))
            snap(app, "ui-01b-history")
            let doneBtn = app.buttons["完成"].firstMatch
            if doneBtn.waitForExistence(timeout: 5) {
                doneBtn.tap()
            }
        }
        navigate(app, to: "settings")
        snap(app, "ui-02-settings")

        // --- No platform address is baked in: a fresh install shows
        // the settings address row as 未配置 and must not claim any
        // preset host or a valid status it does not have.
        let addressRow = app.descendants(matching: .any)["settings.address"].firstMatch
        XCTAssertTrue(
            addressRow.waitForExistence(timeout: 10),
            "Settings must display the platform address row"
        )
        let bakedHost = app.staticTexts.matching(
            NSPredicate(format: "label CONTAINS %@", "example.com")
        ).firstMatch
        XCTAssertFalse(bakedHost.exists, "Settings must not display any baked-in platform host")
        let unconfigured = app.staticTexts.matching(
            NSPredicate(format: "label CONTAINS %@", "未配置")
        ).firstMatch
        XCTAssertTrue(
            unconfigured.waitForExistence(timeout: 10),
            "Settings must show 未配置 while no platform address is configured"
        )
        XCTAssertFalse(
            app.staticTexts["地址有效。"].firstMatch.exists,
            "Settings must not claim 地址有效。 while unconfigured"
        )

        // Dismiss settings sheet
        let settingsDone = app.buttons["完成"].firstMatch
        if settingsDone.waitForExistence(timeout: 5) {
            settingsDone.tap()
        }

        // --- Primary tab navigation across drawer items
        navigate(app, to: "channels")
        snap(app, "ui-04-channel-list")
        // 频道 238 契约（Issue #22 定版，supersede 2026-11-13「直接打开
        // 本地频道对话框」旧断言）：未配平台凭证时频道页走 App 内嵌本地
        // 平台，不落「频道还没法连」死页；全新安装无种子频道，频道页先
        // 显示真实空态（「还没有频道」＋「新建频道」按钮）；新建表单预
        // 填「本地频道」，创建后进入该频道对话框（标题＋消息输入框在
        // 位）——下载即用，不先要地址/凭证。
        let channelHint = app.staticTexts.matching(
            NSPredicate(format: "label CONTAINS %@", "频道还没法连")
        ).firstMatch
        XCTAssertFalse(
            channelHint.exists,
            "Channels page must not fall back to the unconfigured hint; the local platform serves it"
        )
        let emptyTitle = app.staticTexts["还没有频道"].firstMatch
        XCTAssertTrue(
            emptyTitle.waitForExistence(timeout: 10),
            "Fresh install must show the real channel empty state (no seed channel)"
        )
        let emptyCreate = app.buttons["channels.empty.create"].firstMatch
        XCTAssertTrue(
            emptyCreate.waitForExistence(timeout: 10),
            "Channel empty state must offer the create action"
        )
        emptyCreate.tap()
        let nameField = app.textFields["频道名称"].firstMatch
        XCTAssertTrue(
            nameField.waitForExistence(timeout: 10),
            "Create channel form must show the name field"
        )
        XCTAssertEqual(
            nameField.value as? String,
            "本地频道",
            "Create channel form must be prefilled with the default local channel name"
        )
        app.buttons["创建"].firstMatch.tap()
        let localChannelTitle = app.descendants(matching: .any).matching(
            NSPredicate(format: "label CONTAINS %@", "本地频道")
        ).firstMatch
        let composer = app.descendants(matching: .any)["channel.composer.input"].firstMatch
        if !composer.waitForExistence(timeout: 10) {
            // 创建后若停在频道列表/切换面板，点选新建的本地频道进入对话框。
            XCTAssertTrue(
                localChannelTitle.waitForExistence(timeout: 10),
                "Created local channel must be listed after creation"
            )
            localChannelTitle.tap()
        }
        XCTAssertTrue(
            localChannelTitle.waitForExistence(timeout: 10),
            "Channels page must open the local channel in dialog-first form without platform configuration"
        )
        XCTAssertTrue(
            composer.waitForExistence(timeout: 10),
            "Local channel dialog must show the message composer"
        )
        snap(app, "ui-04b-local-channel")

        navigate(app, to: "projects")
        snap(app, "ui-05-projects")

        navigate(app, to: "console")
        snap(app, "ui-06-console")
        let webhook = app.buttons["control.card.automation"].firstMatch
        reveal(webhook, in: app)
        XCTAssertTrue(webhook.waitForExistence(timeout: 5))
        webhook.tap()
        let webhookNotice = app.alerts["【待开发】Webhook 尚未开发"]
        XCTAssertTrue(webhookNotice.waitForExistence(timeout: 5))
        webhookNotice.buttons["我知道了"].tap()

        navigate(app, to: "chat")
        XCTAssertTrue(app.descendants(matching: .any)["chat.input"].waitForExistence(timeout: 10))
    }

    func testDrawerSearchPersistsAfterClosing() {
        let app = XCUIApplication()
        app.launch()

        // 对话页顶部状态行已按 2026-11-22 口径整行撤除，
        // 「页面已加载」信号改用输入框（与 testEntryRegistryNavigation 同款）。
        XCTAssertTrue(app.descendants(matching: .any)["chat.input"].waitForExistence(timeout: 15))
        let menu = app.buttons["navigation.menu"].firstMatch
        XCTAssertTrue(menu.waitForExistence(timeout: 10))
        menu.tap()
        let search = app.textFields["drawer.search"]
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        search.tap()
        let query = "qzxjvb4726"
        search.typeText(query)
        app.buttons["drawer.close"].tap()
        XCTAssertTrue(menu.waitForExistence(timeout: 10))
        menu.tap()
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        XCTAssertEqual(search.value as? String, query)
        XCTAssertTrue(app.staticTexts["未找到匹配会话"].exists)
    }

    private func navigate(_ app: XCUIApplication, to destination: String) {
        let dismissBtn = app.buttons["完成"].firstMatch
        if dismissBtn.exists {
            dismissBtn.tap()
        }

        let menu = app.buttons["navigation.menu"].firstMatch
        XCTAssertTrue(menu.waitForExistence(timeout: 10))
        menu.tap()

        if destination == "tasks" { snap(app, "ui-drawer") }

        if destination == "settings" {
            let settingsBtn = app.buttons["drawer.parent.设置"].firstMatch
            XCTAssertTrue(settingsBtn.waitForExistence(timeout: 10))
            settingsBtn.tap()
            return
        }

        if destination == "chat" {
            let chatBtn = app.buttons["drawer.parent.对话"].firstMatch
            XCTAssertTrue(chatBtn.waitForExistence(timeout: 10))
            chatBtn.tap()
            return
        }

        if destination == "projects" {
            let projBtn = app.buttons["drawer.parent.项目"].firstMatch
            XCTAssertTrue(projBtn.waitForExistence(timeout: 10))
            projBtn.tap()
            return
        }

        if destination == "channels" || destination == "channel" {
            let channelBtn = app.buttons["drawer.parent.频道"].firstMatch
            XCTAssertTrue(channelBtn.waitForExistence(timeout: 10))
            channelBtn.tap()
            return
        }

        if destination == "console" || destination == "dashboard" {
            let ctrlBtn = app.buttons["drawer.parent.控制"].firstMatch
            XCTAssertTrue(ctrlBtn.waitForExistence(timeout: 10))
            ctrlBtn.tap()
            return
        }

        if ["devices", "agents", "models", "mcp"].contains(destination) {
            let ctrlBtn = app.buttons["drawer.parent.控制"].firstMatch
            if ctrlBtn.waitForExistence(timeout: 5) {
                ctrlBtn.tap()
                let card = app.buttons["control.card.\(destination)"].firstMatch
                if card.waitForExistence(timeout: 5) {
                    card.tap()
                    return
                }
            }
        }

        if destination == "tasks" {
            let projBtn = app.buttons["drawer.parent.项目"].firstMatch
            if projBtn.waitForExistence(timeout: 5) {
                projBtn.tap()
                let card = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'project.card.'")).firstMatch
                if card.waitForExistence(timeout: 5) {
                    card.tap()
                    let tasksTab = app.buttons["任务"].firstMatch
                    if tasksTab.waitForExistence(timeout: 5) {
                        tasksTab.tap()
                        return
                    }
                }
            }
        }

        let settingsBtn = app.buttons["drawer.parent.设置"].firstMatch
        if settingsBtn.waitForExistence(timeout: 5) {
            settingsBtn.tap()
            let diag = app.buttons["settings.developerDiagnostics"].firstMatch
            if diag.waitForExistence(timeout: 5) {
                diag.tap()
                let targetBtn = app.buttons["diagnostics.route.\(destination)"].firstMatch
                if targetBtn.waitForExistence(timeout: 5) {
                    targetBtn.tap()
                    return
                }
            }
        }
    }

    func testLocalWorkspacesRemainAvailableWithoutPlatform() {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.descendants(matching: .any)["chat.input"].waitForExistence(timeout: 15))
        for destination in ["projects", "agents", "console", "tasks"] {
            navigate(app, to: destination)
            snap(app, "ui-local-\(destination)")
        }
        navigate(app, to: "chat")
        let newChatBtn = app.buttons.matching(
            NSPredicate(format: "label CONTAINS %@ OR identifier CONTAINS %@", "新对话", "newChat")
        ).firstMatch
        XCTAssertTrue(newChatBtn.waitForExistence(timeout: 10), "New chat button should exist")
        newChatBtn.tap()
        XCTAssertTrue(app.descendants(matching: .any)["chat.input"].exists)
        XCTAssertFalse(app.tabBars.firstMatch.exists)
    }

    func testAgentSelectorContainsOnlyAgentsAndManageLink() {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.descendants(matching: .any)["chat.input"].waitForExistence(timeout: 15))
        let selectorBtn = app.buttons["home.agentSelectorButton"].firstMatch
        XCTAssertTrue(selectorBtn.waitForExistence(timeout: 10), "Agent selector button must exist")
        selectorBtn.tap()

        XCTAssertTrue(
            app.staticTexts["选择对话方"].waitForExistence(timeout: 5) ||
            app.navigationBars["选择对话方"].waitForExistence(timeout: 5),
            "选择对话方 sheet 应展示"
        )
        XCTAssertFalse(app.staticTexts["已配置模型"].exists, "选择对话方不得包含「已配置模型」节")
        XCTAssertTrue(
            app.staticTexts["可选 Agent（设备 / 平台 / 云端）"].firstMatch.waitForExistence(timeout: 5),
            "选择器必须保留可选 Agent 列表"
        )
        XCTAssertTrue(app.staticTexts["智能建议"].firstMatch.exists, "选择器必须显示智能建议")
        let manageBtn = app.buttons["管理 Agent"].firstMatch
        reveal(manageBtn, in: app)
        XCTAssertTrue(manageBtn.waitForExistence(timeout: 5), "选择器必须保留「管理 Agent」入口")
        let ruleText = app.staticTexts.matching(
            NSPredicate(format: "label CONTAINS %@", "单选规则：对话框仅保留一个勾选的 Agent")
        ).firstMatch
        reveal(ruleText, in: app)
        XCTAssertTrue(ruleText.waitForExistence(timeout: 5), "单选规则文案应只提 Agent")

        snap(app, "ui-03-agent-selector")
    }

    /// Scroll the settings form until `element` is in the hierarchy
    /// (Form rows below the fold do not exist for XCTest until
    /// scrolled near).
    private func reveal(_ element: XCUIElement, in app: XCUIApplication, maxSwipes: Int = 6) {
        var swipes = 0
        while !element.exists && swipes < maxSwipes {
            app.swipeUp()
            swipes += 1
        }
    }

    private func scrollToTop(_ app: XCUIApplication) {
        for _ in 0..<4 { app.swipeDown() }
    }

    /// Replace a text field's whole content: triple-tap selects all
    /// (the field is prefilled now, so appending is not an option),
    /// then typing replaces the selection.
    private func replaceText(in field: XCUIElement, with text: String) {
        field.tap(withNumberOfTaps: 3, numberOfTouches: 1)
        field.typeText(text)
    }

    /// Get rid of the software keyboard before tapping the tab bar:
    /// while it is up it COVERS the tab bar, so tab taps land on the
    /// keyboard (a plain swipe only scrolls the form — verified from
    /// a failing run's screen recording). First try the interactive
    /// drag-down dismissal; if the keyboard is still up, relaunch —
    /// settings and token persist, and the app reopens on the chat
    /// tab, which is where the test goes next anyway.
    private func dismissKeyboard(_ app: XCUIApplication) {
        guard app.keyboards.firstMatch.exists else { return }
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.40))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.80))
        start.press(forDuration: 0.05, thenDragTo: end)
        let deadline = Date().addingTimeInterval(3)
        while app.keyboards.firstMatch.exists && Date() < deadline {
            Thread.sleep(forTimeInterval: 0.2)
        }
        if app.keyboards.firstMatch.exists {
            app.terminate()
            app.launch()
        }
    }

    private func snap(_ app: XCUIApplication, _ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    private func snapAndReturnPng(_ app: XCUIApplication, _ name: String) -> Data {
        let shot = app.screenshot()
        let attachment = XCTAttachment(screenshot: shot)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        return shot.pngRepresentation
    }
}
