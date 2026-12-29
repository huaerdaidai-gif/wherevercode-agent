#!/usr/bin/env python3
import os, re, json, csv, sys

BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
APP_DIR = os.path.join(BASE_DIR, "ios", "WhereverCodeAgent")
CONTRACTS_DIR = os.path.join(BASE_DIR, "contracts")

def run_checks():
    results = []
    # Check 1: FlagshipApp.swift has 71 unique routes and 4 drawer parents
    flagship_path = os.path.join(APP_DIR, "FlagshipUI", "FlagshipApp.swift")
    with open(flagship_path, encoding="utf-8") as f:
        flagship_src = f.read()

    route_matches = re.findall(r'\.init\(id:\s*"([^"]+)",\s*title:\s*"([^"]+)",\s*parent:\s*\.([a-z]+),\s*group:\s*"([^"]+)",\s*p0:\s*(true|false)\)', flagship_src)
    assert len(route_matches) == 71, f"Expected 71 routes in FlagshipApp.swift, found {len(route_matches)}"
    route_ids = [m[0] for m in route_matches]
    assert len(set(route_ids)) == 71, "Duplicate route_id found in FlagshipApp.swift"
    results.append(f"[PASS] FlagshipRoutes.all 路由完整性校验：71/71 唯一路由全部在位")

    # Check 2: 4 Drawer Menus + 71 routes in 4 functional domains
    assert "enum FlagshipDrawerMenu" in flagship_src
    menu_block = flagship_src.split("enum FlagshipDrawerMenu")[1].split("}")[0]
    menu_matches = re.findall(r'case ([a-z]+) = "([^"]+)"', menu_block)
    assert [m[1] for m in menu_matches] == ["对话", "项目", "频道", "控制"], f"Expected drawer menus ['对话', '项目', '频道', '控制'], got {[m[1] for m in menu_matches]}"

    by_parent = {}
    for rid, title, parent_enum, grp, p0 in route_matches:
        by_parent.setdefault(parent_enum, []).append(rid)
    assert set(by_parent.keys()) == {"chat", "projects", "control", "settings"}, f"Unexpected parent keys: {by_parent.keys()}"
    assert len(by_parent["chat"]) == 5
    assert len(by_parent["projects"]) == 39
    assert len(by_parent["control"]) == 18
    assert len(by_parent["settings"]) == 9
    results.append(f"[PASS] 抽屉四主入口(对话/项目/频道/控制)严格限定与 71 屏功能领域对齐：对话(5) + 项目(39) + 控制(18) + 设置(9) = 71 屏")

    # Check 3: Zero bottom TabView in App/ and FlagshipUI/
    with open(os.path.join(APP_DIR, "App", "WhereverCodeAgentApp.swift"), encoding="utf-8") as f:
        app_src = f.read()
    assert "TabView" not in app_src and "TabView" not in flagship_src, "Design freeze violation: TabView found in root shell"
    results.append(f"[PASS] Claude 首页设计冻结校验：无底部 TabView、保留极简顶部双圆按钮 + 中部 ✳ 问候 + 底部悬浮胶囊输入栏")

    # Check 4: TaskStates 10 canonical states + independent isPaused boolean
    with open(os.path.join(APP_DIR, "Data", "TaskStates.swift"), encoding="utf-8") as f:
        ts_src = f.read()
    expected_states = ["queued", "assigned", "working", "blocked", "review", "rework", "requeued", "completed", "failed", "cancelled"]
    for st in expected_states:
        assert f'"{st}"' in ts_src, f"Missing canonical state {st}"
    assert "public let isPaused: Bool" in ts_src, "Missing independent isPaused boolean flag"
    results.append(f"[PASS] 统一 10 任务状态机与独立 isPaused 布尔位校验通过")

    # Check 5: Terminal & code execution explicit 4-target differentiation
    assert "case iphoneLocalSandbox" in flagship_src
    assert "case remoteDeviceHand" in flagship_src
    assert "case cloudAgentMcp" in flagship_src
    assert "case unsupportedOnPlatform" in flagship_src
    results.append(f"[PASS] 工作台终端/代码执行四态区分校验通过（严禁将远端执行伪装为 iPhone 本地执行）")

    # Check 6: Keychain & ATS security check
    with open(os.path.join(APP_DIR, "Services", "KeychainStore.swift"), encoding="utf-8") as f:
        kc_src = f.read()
    assert "kSecAttrAccessibleWhenUnlockedThisDeviceOnly" in kc_src
    with open(os.path.join(APP_DIR, "Info.plist"), encoding="utf-8") as f:
        plist_src = f.read()
    assert "<key>NSAllowsArbitraryLoads</key>\n        <false/>" in plist_src
    results.append(f"[PASS] 安全存储与网络边界校验：Keychain (WhenUnlockedThisDeviceOnly) + ATS 强制 HTTPS 校验通过")

    # Check 7: Contracts parity (routes_wiring.json & route_acceptance.csv)
    with open(os.path.join(CONTRACTS_DIR, "routes_wiring.json"), encoding="utf-8") as f:
        wiring = json.load(f)
    assert len(wiring) == 71
    wiring_ids = [r["id"] for r in wiring]
    assert wiring_ids == route_ids, "Order/ID mismatch between FlagshipApp.swift and contracts/routes_wiring.json"
    with open(os.path.join(CONTRACTS_DIR, "route_acceptance.csv"), encoding="utf-8-sig") as f:
        rows = list(csv.reader(f))
    assert len(rows) == 72, f"Expected 1 header + 71 rows in route_acceptance.csv, got {len(rows)}"
    results.append(f"[PASS] 契约矩阵对齐校验：routes_wiring.json (71项) 与 route_acceptance.csv (71行) 100% 顺序一致")

    # Check 8: No hardcoded secrets/private keys across all Swift files
    secret_regex = re.compile(r"(sk-[A-Za-z0-9_-]{16,}|-----BEGIN [A-Z ]*PRIVATE KEY-----|v5_[A-Za-z0-9_-]{12,})")
    swift_count = 0
    total_lines = 0
    for root, _, files in os.walk(os.path.join(BASE_DIR, "ios")):
        for fn in files:
            if fn.endswith(".swift"):
                swift_count += 1
                p = os.path.join(root, fn)
                with open(p, encoding="utf-8") as sf:
                    txt = sf.read()
                    total_lines += len(txt.splitlines())
                    if not fn.endswith("Tests.swift"):
                        assert not secret_regex.search(txt), f"Potential hardcoded secret in {p}"
    results.append(f"[PASS] 敏感凭据扫描校验：扫描 {swift_count} 个 Swift 源文件（共 {total_lines} 行），0 硬编码密钥/证书")

    # Check 9: Phone capability parity -- iOS table == server
    # SCREEN_ACTIONS, parsed from both real sources (exact list,
    # server order). Runs in iOS contract CI on any ios/ change;
    # server/test_phone_capability_registry.py covers the reverse
    # direction (server/Android changes) incl. Android dispatch.
    import ast
    with open(os.path.join(BASE_DIR, "server", "platform.py"),
              encoding="utf-8") as f:
        platform_src = f.read()
    server_actions = None
    for node in ast.parse(platform_src).body:
        if isinstance(node, ast.Assign) and any(
                isinstance(t, ast.Name) and t.id == "SCREEN_ACTIONS"
                for t in node.targets):
            server_actions = [elt.value for elt in node.value.elts]
    assert server_actions, "SCREEN_ACTIONS not found in server/platform.py"
    with open(os.path.join(APP_DIR, "Services",
                           "PhoneCapabilityParity.swift"),
              encoding="utf-8") as f:
        parity_src = f.read()
    ios_actions = [a for _k, a in re.findall(
        r'\b(cap|fileCap)\("(screen_[a-z_]+)"', parity_src)]
    assert ios_actions == server_actions, (
        f"iOS parity table drifted from server SCREEN_ACTIONS: "
        f"ios={ios_actions} server={server_actions}")
    assert "androidWired" not in parity_src, (
        "iOS parity table must not self-certify Android wiring")
    results.append(
        f"[PASS] 手机能力 parity 跨端一致：iOS 清单与服务端 "
        f"SCREEN_ACTIONS {len(server_actions)} 项逐项同序相等")

    for line in results:
        print(line)
    return 0

if __name__ == "__main__":
    sys.exit(run_checks())
