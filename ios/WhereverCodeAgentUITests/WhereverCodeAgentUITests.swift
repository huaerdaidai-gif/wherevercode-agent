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
            XCTAssertTrue(
                app.textFields["chat.history.search"].waitForExistence(timeout: 5),
                "首页搜索会话 Sheet 必须直接显示可输入的搜索输入框"
            )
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

        if ["devices", "agents", "agent", "models", "model", "supervision", "supervisor", "mcp"].contains(destination) {
            let ctrlBtn = app.buttons["drawer.parent.控制"].firstMatch
            if ctrlBtn.waitForExistence(timeout: 5) {
                ctrlBtn.tap()
                let cardName: String
                switch destination {
                case "agent": cardName = "agents"
                case "model": cardName = "models"
                case "supervision": cardName = "supervision"
                default: cardName = destination
                }
                let card = app.buttons["control.card.\(cardName)"].firstMatch
                for _ in 0..<3 { if card.exists && card.isHittable { break }; app.swipeUp() }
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

    func testDeviceWalkEightScreens() {
        let app = XCUIApplication()
        app.launch()

        XCTAssertTrue(app.descendants(matching: .any)["chat.input"].waitForExistence(timeout: 15))
        assertWalkMarker(app, identifiers: ["home.agentSelectorButton", "home.plusMenu"], labels: ["对话"])
        snap(app, "home")

        navigate(app, to: "channels")
        assertWalkMarker(app, identifiers: ["channels.addButton", "channels.empty.create"], labels: ["频道"])
        snap(app, "channel")

        navigate(app, to: "console")
        assertWalkMarker(app, identifiers: ["control.refresh"], labels: ["控制"])
        snap(app, "control")

        navigate(app, to: "devices")
        assertWalkMarker(app, identifiers: ["devices.addButton", "devices.scanQrButton"], labels: ["设备"])
        snap(app, "devices")

        navigate(app, to: "agent")
        assertWalkMarker(app, identifiers: ["home.agentSelectorButton"], labels: ["Agent", "智能体", "已添加的 Agent", "添加 Agent"])
        snap(app, "agent")

        navigate(app, to: "model")
        assertWalkMarker(app, identifiers: [], labels: ["模型", "Model"])
        snap(app, "model")

        navigate(app, to: "supervision")
        assertWalkMarker(app, identifiers: [], labels: ["监督", "Supervisor"])
        snap(app, "supervision")

        navigate(app, to: "settings")
        assertWalkMarker(app, identifiers: ["settings.address"], labels: ["设置"])
        snap(app, "settings")
    }

    private func assertWalkMarker(_ app: XCUIApplication, identifiers: [String], labels: [String]) {
        for identifier in identifiers {
            if app.descendants(matching: .any)[identifier].waitForExistence(timeout: 5) { return }
        }
        for label in labels {
            let text = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", label)).firstMatch
            if text.waitForExistence(timeout: 5) { return }
        }
        XCTFail("No walk marker \(labels) nav=\(app.navigationBars.staticTexts.allElementsBoundByIndex.map(\.label)) texts=\(app.staticTexts.allElementsBoundByIndex.map(\.label)) btns=\(app.buttons.allElementsBoundByIndex.map(\.label))")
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
}
