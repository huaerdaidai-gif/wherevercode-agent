"""Phone capability registry consistency (54 canonical actions).

Registry (server/platform.py SCREEN_ACTIONS) == Android dispatch
(core/screenleg) == MCP agent_screen_command action list == doc table
(docs/phone-capability-registry-20261229.md). Aliases, iOS
NOT_IMPLEMENTED rejection and the iOS ScreenFileOps partial subset are
pinned here too so none of the four surfaces can drift silently.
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
    def test_registry_is_54_unique(self):
        self.assertEqual(len(pf.SCREEN_ACTIONS), 54)
        self.assertEqual(len(set(pf.SCREEN_ACTIONS)), 54)
        self.assertEqual(pf.Store._SCREEN_ACTIONS,
                         frozenset(pf.SCREEN_ACTIONS))

    def test_android_dispatch_matches_registry(self):
        self.assertEqual(android_dispatch_actions(),
                         set(pf.SCREEN_ACTIONS))

    def test_mcp_action_list_matches_registry(self):
        tool = next(t for t in pf.AGENT_TOOL_DEFS
                    if t["name"] == "agent_screen_command")
        desc = tool["description"]
        listed = desc.split("action（54 个规范动作）: ", 1)[1] \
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
        self.assertEqual(len(table), 54)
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

    def test_ios_target_rejected_explicitly(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = pf.Store(os.path.join(tmp, "v5.db"))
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


if __name__ == "__main__":
    unittest.main()
