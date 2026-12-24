"""Local small-model judge for the task watchdog.

The watchdog framework keeps scheduling, dedup, CAS reassign, candidate
eligibility and audit.  This module only answers one question for an
already-overdue task: wait, nudge, reassign (to a listed idle seat) or
escalate to the chair.  It runs a local GGUF model through llama-cli on
the same device (default Qwen3.5-2B on the Xiaomi 12 host); no network,
no cloud quota.

Fail-closed contract: any error, timeout or unparsable output returns
``{"action": "wait", ...}`` so a broken model can never spam the
channel -- the exact failure of the old timer-only watchdog.
"""
from __future__ import annotations

import json
import os
import re
import subprocess
import time

DEFAULT_BIN = "~/llama.cpp/build-vulkan/bin/llama-cli"
DEFAULT_MODEL = "~/models/Qwen3.5-2B-Q4_K_M.gguf"
ACTIONS = ("wait", "nudge", "reassign", "escalate")

_PROMPT = """你是任务调度判断员。只根据下面事实判断，不要编造。
事实: {facts}
规则:
- assignee 设备无法应答或长时间未领，且 idle_candidates 非空，优先 reassign 到其中一个。
- assignee 可能只是忙、刚有进展迹象或保留期内，选 wait 或 nudge，不要刷屏催。
- 没有合适空闲席位又必须有人处理，选 escalate。
- reassign 的 target 必须是 idle_candidates 里的席位；其它动作 target 留空。
只输出一行 JSON，不要解释:
{{"action":"wait|nudge|reassign|escalate","target":"","reason":"40字内"}}"""


def parse_decision(text):
    """Extract and validate the first JSON decision in model output."""
    if not text:
        return None
    # llama-cli echoes the prompt (which contains the facts JSON)
    # before the answer, so take the LAST object carrying an action.
    data = None
    for match in re.finditer(r"\{[^{}]*\}", text, re.S):
        try:
            candidate = json.loads(match.group(0))
        except (ValueError, TypeError):
            continue
        if str(candidate.get("action") or "").strip().lower() in ACTIONS:
            data = candidate
    if data is None:
        return None
    action = str(data.get("action") or "").strip().lower()
    return {
        "action": action,
        "target": str(data.get("target") or "").strip(),
        "reason": str(data.get("reason") or "").strip()[:80],
    }


class LocalModelJudge:
    """Callable judge(context) -> decision dict, via local llama-cli."""

    def __init__(self, *, bin_path=None, model_path=None, timeout=120,
                 threads=4, runner=None, clock=time.time):
        self.bin_path = os.path.expanduser(bin_path or DEFAULT_BIN)
        self.model_path = os.path.expanduser(model_path or DEFAULT_MODEL)
        self.timeout = float(timeout)
        self.threads = int(threads)
        self.runner = runner or subprocess.run
        self.clock = clock
        self.last_seconds = None
        self.last_raw = ""

    @classmethod
    def from_env(cls, environ=None):
        env = os.environ if environ is None else environ
        return cls(
            bin_path=env.get("V5_WATCHDOG_MODEL_BIN") or None,
            model_path=env.get("V5_WATCHDOG_MODEL_PATH") or None,
            timeout=float(env.get("V5_WATCHDOG_MODEL_TIMEOUT") or 120),
            threads=int(env.get("V5_WATCHDOG_MODEL_THREADS") or 4))

    def available(self):
        return (os.path.isfile(self.bin_path)
                and os.path.isfile(self.model_path))

    def __call__(self, context):
        facts = json.dumps(context, ensure_ascii=False)
        prompt = _PROMPT.format(facts=facts)
        cmd = [self.bin_path, "-m", self.model_path,
               "-dev", "none", "-t", str(self.threads),
               "-c", "2048", "-n", "96", "--temp", "0",
               "--reasoning", "off", "--no-display-prompt",
               "--log-disable", "-st", "-p", prompt]
        started = self.clock()
        try:
            proc = self.runner(cmd, capture_output=True, text=True,
                               timeout=self.timeout)
        except Exception as exc:  # timeout / missing binary: fail closed
            self.last_seconds = self.clock() - started
            return {"action": "wait", "target": "",
                    "reason": f"local model unavailable: {type(exc).__name__}",
                    "model_error": repr(exc)}
        self.last_seconds = self.clock() - started
        self.last_raw = (proc.stdout or "")[-2000:]
        if getattr(proc, "returncode", 1) != 0:
            return {"action": "wait", "target": "",
                    "reason": "local model exited non-zero",
                    "model_error": (proc.stderr or "")[-500:]}
        decision = parse_decision(proc.stdout)
        if decision is None:
            return {"action": "wait", "target": "",
                    "reason": "local model output unparsable",
                    "model_error": self.last_raw[-500:]}
        decision["model_seconds"] = round(self.last_seconds, 1)
        return decision
