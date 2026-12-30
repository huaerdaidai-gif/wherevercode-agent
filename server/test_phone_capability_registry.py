"""Phone capability registry consistency (57 canonical actions).

Registry (server/platform.py SCREEN_ACTIONS) == Android dispatch
(core/screenleg) == iOS parity table
(ios/.../Services/PhoneCapabilityParity.swift, exact list in server
order) == MCP agent_screen_command action list == doc table
(docs/phone-capability-registry-20261229.md). Aliases, iOS
NOT_IMPLEMENTED rejection and the iOS ScreenFileOps partial subset are
pinned here too so none of the surfaces can drift silently. The iOS
table carries no Android-wiring flag: Android wiring is proven only
by parsing the real ScreenLegHost dispatch table below.
"""
import glob
import os
import re
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import platform as pf

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCREENLEG = os.path.join(
    REPO, "android/app/src/main/java/wherevercode/agent/core/screenleg")
DOC = os.path.join(REPO, pf.SCREEN_CAPABILITY_DOC)


def android_dispatch_actions():
    texts = {}
    for path in glob.glob(os.path.join(SCREENLEG, "*.kt")):
        with open(path, encoding="utf-8") as fh:
            texts[os.path.basename(path)] = fh.read()
    consts = {}
    for text in texts.values():
        for name, val in re.findall(
                r'const val (\w+) = "(screen_[a-z_]+)"', text):
            consts[name] = val
    host = texts["ScreenLegHost.kt"]
    actions = set(re.findall(
        r'(?m)^\s*"(screen_[a-z_]+)"\s*(?:,|->)', host))
    # Second label of a two-label branch: "a", "screen_capture" ->
    actions |= set(re.findall(r'",\s*"(screen_[a-z_]+)"\s*->', host))
    actions |= set(re.findall(r'action == "(screen_[a-z_]+)"', host))
    for ref in re.findall(r'(?:\b\w+\.)?([A-Z_]+_ACTION)\s*->', host):
        if ref in consts:
            actions.add(consts[ref])
    for text in texts.values():
        for body in re.findall(r'val ACTIONS = setOf\((.*?)\)',
                               text, re.S):
            actions |= set(re.findall(r'"(screen_[a-z_]+)"', body))
            for ref in re.findall(r'\b([A-Z_]+)\b', body):
                if ref in consts:
                    actions.add(consts[ref])
    return actions


class PhoneCapabilityRegistryTest(unittest.TestCase):
    def test_registry_is_57_unique(self):
        self.assertEqual(len(pf.SCREEN_ACTIONS), 57)
        self.assertEqual(len(set(pf.SCREEN_ACTIONS)), 57)
        self.assertEqual(pf.Store._SCREEN_ACTIONS,
                         frozenset(pf.SCREEN_ACTIONS))

    def test_android_dispatch_matches_registry(self):
        self.assertEqual(android_dispatch_actions(),
                         set(pf.SCREEN_ACTIONS))

    def test_ios_parity_table_matches_registry(self):
        # Parse the real iOS source (not a hardcoded copy): every
        # cap()/fileCap() entry in PhoneCapabilityParity.all, in
        # file order, must equal SCREEN_ACTIONS exactly.
        path = os.path.join(
            REPO, "ios/WhereverCodeAgent/Services/"
                  "PhoneCapabilityParity.swift")
        with open(path, encoding="utf-8") as fh:
            src = fh.read()
        entries = re.findall(
            r'\b(cap|fileCap)\("(screen_[a-z_]+)"', src)
        self.assertEqual([a for _kind, a in entries],
                         list(pf.SCREEN_ACTIONS))
        self.assertEqual(
            {a for kind, a in entries if kind == "fileCap"},
            set(pf.SCREEN_IOS_PARTIAL_ACTIONS))
        # No self-certifying Android-wiring flag on the iOS table.
        self.assertNotIn("androidWired", src)

    def test_mcp_action_list_matches_registry(self):
        tool = next(t for t in pf.AGENT_TOOL_DEFS
                    if t["name"] == "agent_screen_command")
        desc = tool["description"]
        listed = desc.split("action（57 个规范动作）: ", 1)[1] \
                     .split("。", 1)[0].split("/")
        self.assertEqual(listed, list(pf.SCREEN_ACTIONS))
        # dialog guidance appears exactly once (was duplicated)
        self.assertEqual(desc.count("dialog 用 op=observe"), 1)
        self.assertIn("screen_capture", listed)

    def test_doc_table_matches_registry(self):
        with open(DOC, encoding="utf-8") as fh:
            doc = fh.read()
        canonical = doc.split("## 别名", 1)[0]
        table = re.findall(r'(?m)^\| `(screen_[a-z_]+)` \|', canonical)
        self.assertEqual(len(table), 57)
        self.assertEqual(set(table), set(pf.SCREEN_ACTIONS))
        for alias in pf.SCREEN_ACTION_ALIASES:
            self.assertIn("`%s`" % alias, doc)

    def test_aliases_registered_not_canonical(self):
        self.assertEqual(
            set(pf.SCREEN_ACTION_ALIASES),
            {"wake_front", "screen_rotate", "screen_lock", "screen_wake"})
        self.assertFalse(set(pf.SCREEN_ACTION_ALIASES)
                         & set(pf.SCREEN_ACTIONS))
        for canonical, _name, _arg in pf.SCREEN_ACTION_ALIASES.values():
            self.assertIn(canonical, pf.SCREEN_ACTIONS)
        tool = next(t for t in pf.AGENT_TOOL_DEFS
                    if t["name"] == "agent_screen_command")
        for alias in pf.SCREEN_ACTION_ALIASES:
            self.assertIn(alias, tool["description"])

    def test_ios_not_implemented_registry_and_partial(self):
        self.assertEqual(pf.SCREEN_IOS_NOT_IMPLEMENTED_ACTIONS,
                         frozenset(pf.SCREEN_ACTIONS))
        self.assertEqual(
            pf.SCREEN_IOS_PARTIAL_ACTIONS,
            frozenset(a for a in pf.SCREEN_ACTIONS
                      if a.startswith("screen_file_")))
        with open(DOC, encoding="utf-8") as fh:
            doc = fh.read()
        self.assertIn("NOT_IMPLEMENTED", doc)
        self.assertIn("半成品", doc)

    def _queue_count(self, store):
        return store._conn.execute(
            "SELECT COUNT(*) FROM screen_commands").fetchone()[0]

    def test_ios_target_rejected_explicitly(self):
        # Declared iOS / unknown platform: rejected before queueing.
        with tempfile.TemporaryDirectory() as tmp:
            store = pf.Store(os.path.join(tmp, "v5.db"))
            store.seat_register("app", "inst-a", platform="android")
            for action in ("screen_observe", "screen_file_list",
                           "wake_front", "screen_lock"):
                with self.assertRaises(pf.PlatformError) as ctx:
                    store.screen_command_create(
                        "muse", action, {}, wait_seconds=0,
                        target_platform="ios")
                self.assertEqual(ctx.exception.code,
                                 "screen_not_implemented_ios")
            with self.assertRaises(pf.PlatformError):
                store.screen_command_create(
                    "muse", "screen_observe", {}, wait_seconds=0,
                    target_platform="windows")
            self.assertEqual(self._queue_count(store), 0)

    def test_ios_registration_rejects_all_actions_undeclared(self):
        # Trusted registration says iOS: omitting target_platform,
        # passing an empty value, or forging "android" must not queue
        # any of the 57 canonical actions or the 4 aliases (the
        # screen_file_* subset included).
        with tempfile.TemporaryDirectory() as tmp:
            store = pf.Store(os.path.join(tmp, "v5.db"))
            store.seat_register("app", "inst-ios", platform="ios")
            for action in list(pf.SCREEN_ACTIONS) + \
                    list(pf.SCREEN_ACTION_ALIASES):
                with self.assertRaises(pf.PlatformError) as ctx:
                    store.screen_command_create(
                        "muse", action, {}, wait_seconds=0)
                self.assertEqual(ctx.exception.code,
                                 "screen_not_implemented_ios", action)
            for declared in ("", "android"):
                for action in ("screen_observe", "screen_file_list",
                               "screen_file_share", "wake_front",
                               "screen_rotate", "screen_lock",
                               "screen_wake"):
                    args = ({"direction": "portrait"}
                            if action == "screen_rotate" else {})
                    with self.assertRaises(pf.PlatformError) as ctx:
                        store.screen_command_create(
                            "muse", action, args, wait_seconds=0,
                            target_platform=declared)
                    self.assertEqual(ctx.exception.code,
                                     "screen_not_implemented_ios",
                                     (declared, action))
            self.assertEqual(self._queue_count(store), 0)

    def test_unconfirmed_platform_fails_closed(self):
        # No registration, empty platform, or only a stale Android
        # registration: platform cannot be confirmed, so nothing
        # queues -- an omitted declaration is not Android.
        with tempfile.TemporaryDirectory() as tmp:
            store = pf.Store(os.path.join(tmp, "v5.db"))
            for declared in (None, "", "android"):
                with self.assertRaises(pf.PlatformError) as ctx:
                    store.screen_command_create(
                        "muse", "screen_observe", {}, wait_seconds=0,
                        target_platform=declared)
                self.assertEqual(ctx.exception.code,
                                 "screen_platform_unconfirmed")
            store.seat_register("app", "inst-x", platform="")
            with self.assertRaises(pf.PlatformError) as ctx:
                store.screen_command_create(
                    "muse", "screen_observe", {}, wait_seconds=0)
            self.assertEqual(ctx.exception.code,
                             "screen_platform_unconfirmed")
            store.seat_register("app", "inst-x", platform="android")
            store._conn.execute(
                "UPDATE seat_instances SET last_seen=last_seen-3600"
                " WHERE agent_id='app'")
            store._conn.commit()
            with self.assertRaises(pf.PlatformError) as ctx:
                store.screen_command_create(
                    "muse", "screen_observe", {}, wait_seconds=0)
            self.assertEqual(ctx.exception.code,
                             "screen_platform_unconfirmed")
            self.assertEqual(self._queue_count(store), 0)

    def test_mixed_fresh_ios_and_android_rejected(self):
        # Both platforms fresh under one device seat: the claim
        # target is ambiguous, so queueing is refused.
        with tempfile.TemporaryDirectory() as tmp:
            store = pf.Store(os.path.join(tmp, "v5.db"))
            store.seat_register("app", "inst-a", platform="android")
            store.seat_register("app", "inst-ios", platform="ios")
            with self.assertRaises(pf.PlatformError) as ctx:
                store.screen_command_create(
                    "muse", "screen_observe", {}, wait_seconds=0)
            self.assertEqual(ctx.exception.code,
                             "screen_not_implemented_ios")
            self.assertEqual(self._queue_count(store), 0)

    def test_android_registration_queues_as_before(self):
        # Android path unchanged: fresh Android registration queues
        # with or without a declaration; a stale iOS row does not
        # block it.
        with tempfile.TemporaryDirectory() as tmp:
            store = pf.Store(os.path.join(tmp, "v5.db"))
            store.seat_register("app", "inst-old-ios", platform="ios")
            store._conn.execute(
                "UPDATE seat_instances SET last_seen=last_seen-3600"
                " WHERE instance_id='inst-old-ios'")
            store._conn.commit()
            store.seat_register("app", "inst-a", platform="android")
            r1 = store.screen_command_create(
                "muse", "screen_observe", {}, wait_seconds=0)
            self.assertEqual(r1["state"], "queued")
            r2 = store.screen_command_create(
                "muse", "screen_file_list", {}, wait_seconds=0,
                target_platform="android")
            self.assertEqual(r2["state"], "queued")
            self.assertEqual(self._queue_count(store), 2)

    def test_screen_permission_args_strict(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = pf.Store(os.path.join(tmp, "v5.db"))
            store.seat_register("app", "inst-a", platform="android")
            ok = store.screen_command_create(
                "muse", "screen_permission",
                {"name": "write-settings", "op": "request",
                 "confirm": True}, wait_seconds=0)
            self.assertEqual(ok["state"], "queued")
            for bad in ({}, {"name": "camera"},
                        {"name": "nfc", "op": "grant"},
                        {"name": "nfc", "confirm": "true"},
                        {"name": "nfc", "extra": 1},
                        {"name": "nfc", "op": "status",
                         "confirm": True}):
                with self.assertRaises(pf.PlatformError) as ctx:
                    store.screen_command_create(
                        "muse", "screen_permission", bad,
                        wait_seconds=0)
                self.assertEqual(ctx.exception.code,
                                 "screen_bad_args", bad)
            self.assertEqual(self._queue_count(store), 1)


if __name__ == "__main__":
    unittest.main()

# screen_permission is canonical action 57.

# screen_permission is canonical action 57.

# screen_permission is canonical action 57.
