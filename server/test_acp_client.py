import json, os, sys, tempfile, unittest
sys.path.insert(0, os.path.dirname(__file__))
from acp_client import AcpClient, load_acp_registry_entries, resolve_acp_launch_spec

FAKE = r'''
import json,sys
for line in sys.stdin:
    m=json.loads(line); method=m.get("method"); mid=m.get("id")
    if method=="initialize":
        print(json.dumps({"jsonrpc":"2.0","id":mid,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":True},"authMethods":[]}}),flush=True)
    elif method=="session/new":
        print(json.dumps({"jsonrpc":"2.0","id":mid,"result":{"sessionId":"s1"}}),flush=True)
    elif method=="session/load":
        print(json.dumps({"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"hi"}}}}),flush=True)
        print(json.dumps({"jsonrpc":"2.0","id":mid,"result":{}}),flush=True)
    elif method in ("session/set_mode","session/set_model","authenticate"):
        print(json.dumps({"jsonrpc":"2.0","id":mid,"result":{}}),flush=True)
    elif method=="session/prompt" and m["params"]["prompt"][0]["text"]=="thought-test":
        for upd in ({"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"thinking aloud"}},
                    {"sessionUpdate":"tool_call","title":"secret tool text",
                     "content":{"type":"text","text":"tool text must not leak"},
                     "rawOutput":{"text":"raw tool output must not leak"}},
                    {"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"final answer"}}):
            print(json.dumps({"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":upd}}),flush=True)
        print(json.dumps({"jsonrpc":"2.0","id":mid,"result":{"stopReason":"end_turn"}}),flush=True)
    elif method=="session/prompt":
        print(json.dumps({"jsonrpc":"2.0","id":99,"method":"fs/write_text_file","params":{"path":m["params"]["prompt"][0]["text"],"content":"written"}}),flush=True)
        json.loads(sys.stdin.readline())
        print(json.dumps({"jsonrpc":"2.0","id":100,"method":"fs/read_text_file","params":{"path":m["params"]["prompt"][0]["text"]}}),flush=True)
        r=json.loads(sys.stdin.readline()); content=r.get("result",{}).get("content","")
        print(json.dumps({"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":content}}}}),flush=True)
        print(json.dumps({"jsonrpc":"2.0","id":mid,"result":{"stopReason":"end_turn"}}),flush=True)
    elif method=="session/cancel":
        pass
'''

class AcpClientTest(unittest.TestCase):
    def setUp(self):
        fd, self.fake = tempfile.mkstemp(suffix=".py"); os.write(fd, FAKE.encode()); os.close(fd)
        self.ws = tempfile.mkdtemp(); self.c = AcpClient([sys.executable, self.fake], cwd=self.ws)
    def tearDown(self):
        self.c.close(); os.unlink(self.fake)
    def test_full_lifecycle_and_fs(self):
        init = self.c.initialize()
        self.assertTrue(init["agentCapabilities"]["loadSession"])
        self.assertEqual(self.c.session_new(cwd="/tmp")["sessionId"], "s1")
        seen = []
        self.c.session_load("s1", cwd="/tmp", on_update=lambda t, p: seen.append(t))
        self.assertEqual(seen, ["hi"])
        self.c.session_set_mode("s1", "code")
        self.c.session_set_model("s1", "m1")
        self.c.authenticate("oauth")
        with tempfile.TemporaryDirectory(dir=self.ws) as d:
            path = os.path.join(d, "x.txt")
            out = self.c.session_prompt("s1", path)
            self.assertEqual(out["output"], "written")
            self.assertEqual(open(path).read(), "written")
        self.c.session_cancel("s1")
    def test_fs_escape_rejected(self):
        self.c.initialize(); self.c.session_new(cwd=self.ws)
        out = self.c.session_prompt("s1", "/etc/passwd")
        self.assertNotIn("root:", out["output"])
        link = os.path.join(self.ws, "link.txt")
        os.symlink("/etc/passwd", link)
        out = self.c.session_prompt("s1", link)
        self.assertNotIn("root:", out["output"])
    def test_thought_split_from_output(self):
        self.c.initialize(); self.c.session_new(cwd=self.ws)
        seen = []
        out = self.c.session_prompt("s1", "thought-test",
                                    on_update=lambda t, p: seen.append((t, p.get("updateKind"))))
        self.assertEqual(out["output"], "final answer")
        self.assertEqual(out["thought"], "thinking aloud")
        self.assertEqual(seen, [("thinking aloud", "thought"), ("final answer", "message")])
        self.assertNotIn("tool text must not leak", out["output"] + out["thought"])
        self.assertNotIn("raw tool output must not leak", out["output"] + out["thought"])
        self.assertNotIn("secret tool text", out["output"] + out["thought"])
    def test_registry_seed_resolves(self):
        entries = load_acp_registry_entries()
        self.assertTrue(entries)
        self.assertTrue(any(resolve_acp_launch_spec(e) for e in entries))


class FsBoundaryExtraTests(unittest.TestCase):
    def test_middle_symlink_and_fd_release(self):
        import os, tempfile
        from acp_client import _open_workspace_file, AcpError
        with tempfile.TemporaryDirectory() as d:
            os.mkdir(os.path.join(d,"sub"))
            os.symlink("/etc", os.path.join(d,"sub","link"))
            with self.assertRaises(AcpError):
                _open_workspace_file(d, os.path.join(d,"sub","link","passwd"), False)
            before=len(os.listdir("/proc/self/fd")) if os.path.isdir("/proc/self/fd") else None
            for _ in range(5):
                with self.assertRaises(AcpError):
                    _open_workspace_file(d, os.path.join(d,"sub","link","passwd"), False)
            self.assertEqual(before, len(os.listdir("/proc/self/fd"))) if before is not None else None

if __name__ == "__main__":
    unittest.main()


class AcpRegistrySeedTests(unittest.TestCase):
    def test_seed_covers_registry_without_legacy_duplicates(self):
        entries = load_acp_registry_entries()
        ids = [e["id"] for e in entries]
        self.assertEqual(len(ids), len(set(ids)))
        # 44 official registry entries (46 read 2026-12-15 minus the
        # opencode-v2 / kimi legacy duplicates) + 5 documented non-registry
        # ACP CLIs preconfigured by Orca/Paseo.
        self.assertEqual(len(ids), 49)
        self.assertNotIn("opencode-v2", ids)
        self.assertNotIn("kimi", ids)
        for expected in ("kiro", "cursor", "cline", "codebuddy-code",
                         "kimi-code", "qoder", "trae-cli", "hermes",
                         "openclaw", "deepseek-harness", "fx", "muse-code"):
            self.assertIn(expected, ids)

    def test_unverified_seed_agents_are_candidates(self):
        from acp_client import acp_verification_level
        self.assertEqual(acp_verification_level("opencode"), "verified")
        for agent_id in ("kiro", "cursor", "trae-cli", "hermes", "claude-acp"):
            self.assertEqual(acp_verification_level(agent_id), "candidate")

    def test_local_cli_fallbacks_resolve_installed_clis(self):
        entries = {e["id"]: e for e in load_acp_registry_entries()}
        with tempfile.TemporaryDirectory() as d:
            for name in ("kiro-cli", "traecli", "cline", "dsh"):
                path = os.path.join(d, name)
                with open(path, "w") as fh:
                    fh.write("#!/bin/sh\n")
                os.chmod(path, 0o755)
            env = {"PATH": d}
            self.assertEqual(
                resolve_acp_launch_spec(entries["kiro"], search_dirs=(d,), env=env)[0][1:],
                ["acp"])
            self.assertEqual(
                resolve_acp_launch_spec(entries["trae-cli"], search_dirs=(d,), env=env)[0][1:],
                ["acp", "serve"])
            self.assertEqual(
                resolve_acp_launch_spec(entries["cline"], search_dirs=(d,), env=env)[0][1:],
                ["--acp"])
            self.assertEqual(
                resolve_acp_launch_spec(entries["deepseek-harness"], search_dirs=(d,), env=env)[0][1:],
                ["--profile", "acp"])

    def test_package_only_entry_needs_explicit_npx_opt_in(self):
        entries = {e["id"]: e for e in load_acp_registry_entries()}
        with tempfile.TemporaryDirectory() as d:
            npx = os.path.join(d, "npx")
            with open(npx, "w") as fh:
                fh.write("#!/bin/sh\n")
            os.chmod(npx, 0o755)
            env = {"PATH": d}
            argv, _ = resolve_acp_launch_spec(
                entries["deepagents"], search_dirs=(d,), env=env)
            self.assertIsNone(argv)
            argv, _ = resolve_acp_launch_spec(
                entries["deepagents"], search_dirs=(d,), env=env, allow_npx=True)
            self.assertEqual(argv[1:], ["-y", "deepagents-acp@0.1.7"])
