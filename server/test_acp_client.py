import json, os, sys, tempfile, time, unittest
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



FAKE2 = r"""
import json,sys
for line in sys.stdin:
    m=json.loads(line); method=m.get("method"); mid=m.get("id")
    def reply(result):
        print(json.dumps({"jsonrpc":"2.0","id":mid,"result":result}),flush=True)
    if method=="initialize":
        caps=m["params"]["clientCapabilities"]
        assert caps.get("terminal") is True and "elicitation" in caps, caps
        reply({"protocolVersion":1,"agentCapabilities":{"loadSession":True,
               "sessionCapabilities":{"list":{},"resume":{},"close":{},
                                      "delete":{},"fork":{}}},"authMethods":[]})
    elif method=="session/new":
        reply({"sessionId":"s1","modes":{"currentModeId":"code","availableModes":[]},
               "configOptions":[{"id":"model","category":"model","type":"select",
                                 "currentValue":"m1","options":[]}]})
    elif method=="session/list":
        reply({"sessions":[{"sessionId":"s1","cwd":"/tmp","title":"t"}]})
    elif method in ("session/resume","session/fork"):
        reply({"sessionId":"s2" if method=="session/fork" else m["params"]["sessionId"]})
    elif method in ("session/close","session/delete","session/set_config_option",
                    "logout","session/set_mode","session/set_model"):
        reply({})
    elif method=="session/prompt":
        # thought + plan + commands must not pollute answer text
        for upd in (
            {"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"THINK"}},
            {"sessionUpdate":"plan","entries":[{"content":"step","status":"pending","priority":"high"}]},
            {"sessionUpdate":"available_commands_update","availableCommands":[{"name":"compact","description":"c"}]},
            {"sessionUpdate":"tool_call","toolCallId":"t1","title":"run","status":"pending"},
        ):
            print(json.dumps({"jsonrpc":"2.0","method":"session/update",
                              "params":{"sessionId":"s1","update":upd}}),flush=True)
        print(json.dumps({"jsonrpc":"2.0","id":201,"method":"terminal/create",
                          "params":{"command":sys.executable,"args":["-c","print(42)"],
                                    "cwd":m["params"]["prompt"][0]["text"]}}),flush=True)
        r=json.loads(sys.stdin.readline()); tid=r["result"]["terminalId"]
        print(json.dumps({"jsonrpc":"2.0","id":202,"method":"terminal/wait_for_exit",
                          "params":{"terminalId":tid}}),flush=True)
        r=json.loads(sys.stdin.readline()); assert r["result"]["exitCode"]==0, r
        print(json.dumps({"jsonrpc":"2.0","id":203,"method":"terminal/output",
                          "params":{"terminalId":tid}}),flush=True)
        r=json.loads(sys.stdin.readline()); out=r["result"]["output"].strip()
        print(json.dumps({"jsonrpc":"2.0","id":204,"method":"terminal/release",
                          "params":{"terminalId":tid}}),flush=True)
        json.loads(sys.stdin.readline())
        print(json.dumps({"jsonrpc":"2.0","id":205,"method":"elicitation/create",
                          "params":{"mode":"form","message":"pick","requestedSchema":{}}}),flush=True)
        r=json.loads(sys.stdin.readline()); act=r["result"]["action"]
        print(json.dumps({"jsonrpc":"2.0","method":"session/update","params":{
            "sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk",
            "content":{"type":"text","text":out+"/"+act}}}}),flush=True)
        reply({"stopReason":"end_turn","usage":{"inputTokens":3,"outputTokens":2}})
"""


class AcpFullSurfaceTests(unittest.TestCase):
    def setUp(self):
        fd, self.fake = tempfile.mkstemp(suffix=".py"); os.write(fd, FAKE2.encode()); os.close(fd)
        self.ws = tempfile.mkdtemp(); self.c = AcpClient([sys.executable, self.fake], cwd=self.ws)
    def tearDown(self):
        self.c.close(); os.unlink(self.fake)
    def test_session_lifecycle_and_config(self):
        self.c.initialize()
        sess = self.c.session_new(cwd=self.ws)
        self.assertEqual(sess["configOptions"][0]["id"], "model")
        self.assertEqual(self.c.session_list(cwd=self.ws)["sessions"][0]["sessionId"], "s1")
        self.assertEqual(self.c.session_resume("s1", cwd=self.ws)["sessionId"], "s1")
        self.assertEqual(self.c.session_fork("s1", cwd=self.ws)["sessionId"], "s2")
        self.c.session_set_config_option("s1", "model", "m2")
        self.c.session_close("s1"); self.c.session_delete("s1"); self.c.logout()
        self.c.cancel_request(999)
    def test_terminal_elicitation_and_event_split(self):
        self.c.initialize(); self.c.session_new(cwd=self.ws)
        kinds = []
        out = self.c.session_prompt(
            "s1", self.ws,
            on_update=lambda t, p: kinds.append(p["_acp_event"]["kind"]))
        self.assertEqual(out["output"], "42/cancel")  # no thought/plan pollution
        self.assertEqual(out["usage"]["inputTokens"], 3)
        for k in ("agent_thought_chunk", "plan", "available_commands_update",
                  "tool_call", "agent_message_chunk"):
            self.assertIn(k, kinds)
    def test_terminal_cwd_escape_rejected(self):
        self.c.initialize(); self.c.session_new(cwd=self.ws)
        with self.assertRaises(Exception):
            self.c._handle_terminal("terminal/create",
                                    {"command": "echo", "cwd": "/etc"})
    def test_terminal_release_kills_sigterm_ignoring_group(self):
        # Leader ignores SIGTERM and spawns a child: release must escalate
        # to SIGKILL for the whole group and only then drop the record.
        script = ("import signal,subprocess,sys,time;"
                  "signal.signal(signal.SIGTERM, signal.SIG_IGN);"
                  "c=subprocess.Popen([sys.executable,'-c',"
                  "'import time;time.sleep(60)']);"
                  "print(c.pid, flush=True); time.sleep(60)")
        r = self.c._handle_terminal("terminal/create",
            {"command": sys.executable, "args": ["-c", script], "cwd": self.ws})
        tid = r["terminalId"]; term = self.c._terminals[tid]
        child_pid = None
        for _ in range(100):
            text, _trunc = term.output()
            if text.strip():
                child_pid = int(text.strip().splitlines()[0]); break
            time.sleep(0.05)
        self.assertIsNotNone(child_pid)
        self.c._handle_terminal("terminal/release", {"terminalId": tid})
        self.assertNotIn(tid, self.c._terminals)
        self.assertIsNotNone(term.proc.poll())
        with self.assertRaises(OSError):
            os.kill(child_pid, 0)
    def test_terminal_kill_waits_for_exit(self):
        r = self.c._handle_terminal("terminal/create",
            {"command": sys.executable,
             "args": ["-c", "import time;time.sleep(60)"], "cwd": self.ws})
        tid = r["terminalId"]
        self.c._handle_terminal("terminal/kill", {"terminalId": tid})
        self.assertIsNotNone(self.c._terminals[tid].proc.poll())
        self.c._handle_terminal("terminal/release", {"terminalId": tid})
        self.assertNotIn(tid, self.c._terminals)
    def test_authorized_roots_extend_terminal_and_fs(self):
        with tempfile.TemporaryDirectory() as extra:
            self.c.authorized_roots = [extra]
            self.assertEqual(self.c._authorized_root_for(extra),
                             os.path.realpath(extra))
            self.assertIsNone(self.c._authorized_root_for("/etc"))
            r = self.c._handle_terminal("terminal/create",
                {"command": sys.executable, "args": ["-c", "pass"],
                 "cwd": extra})
            self.c._handle_terminal("terminal/release",
                                    {"terminalId": r["terminalId"]})
    def test_permission_deny_policy(self):
        self.c.permission_policy = "deny"
        self.assertEqual(self.c.permission_policy, "deny")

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
