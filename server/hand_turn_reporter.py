#!/usr/bin/env python3
"""WhereverCode Hand 设备侧轮次状态回报模块（监督三期）。

严格遵循设计基线 `docs/SUPERVISION_PHASE3_DESIGN.md`：
- 轮次状态只是监督视图上的展示叠加层，绝不回写任务状态机；
- 进度百分比只许来自开工时声明的可核验步骤清单（steps_done / steps_total），
  严禁通过耗时、租约剩余比例、消息长度、输出行数或心跳新鲜度推算；
- 停滞阈值（900s）与租约告急阈值（600s）保持不变；
- 设备（Hand）作为唯一回报主体，按每设备单调递增 sequence 与幂等键 report_id
  汇总本机各 Agent 状态，经 HTTPS 以设备令牌发往平台接收端；
- 状态迁移立即报、步骤进度逐步报、心跳默认 30 秒报；断网本地持久化排队重试，
  恢复后按 sequence 顺序补发，不丢不重。
"""

from __future__ import annotations

import ipaddress
import json
import os
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass, field
from typing import Any, Callable

SCHEMA_VERSION = 1
AGENT_RUNTIME_VERSION = "hand-server/1.5"
DEFAULT_REPORT_PATH = "/api/open/v1/hand/turn-reports"
DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 30.0
DEFAULT_HTTP_TIMEOUT_SECONDS = 10.0
DEFAULT_RETRY_BASE_SECONDS = 1.0
DEFAULT_RETRY_MAX_SECONDS = 30.0
DEFAULT_MAX_QUEUE_SIZE = 1000

# 设计基线 §0.5 固定阈值（只读常量，不修改既有口径）
STALLED_THRESHOLD_SECONDS = 900
LEASE_EXPIRING_THRESHOLD_SECONDS = 600

# 设计基线 §1.1 轮次状态全集
TURN_STATES = (
    "idle",
    "dispatched",
    "accepted",
    "preparing",
    "running",
    "waiting_blocked",
    "review_ready",
    "reviewing",
    "approved",
    "completed",
    "failed",
    "cancelled",
)
VALID_TURN_STATES = frozenset(TURN_STATES)
TERMINAL_TURN_STATES = frozenset({"completed", "failed", "cancelled"})
AGENT_REPORTABLE_NON_TERMINAL_STATES = frozenset({
    "preparing",
    "running",
    "waiting_blocked",
    "review_ready",
})
VALID_AGENT_KINDS = frozenset({"cli", "app", "webhook", "other"})

# 可选结构化 stdout 协议前缀，供本机 Agent 声明步骤清单与推进步骤
TURN_LINE_PREFIX = "@@HAND_TURN@@"


def normalize_agent_kind(kind: str | None) -> str:
    """将 agents.json 中的 kind 规范化到设计基线枚举：cli|app|webhook|other。"""
    if not isinstance(kind, str):
        return "cli"
    lowered = kind.strip().lower()
    if lowered in VALID_AGENT_KINDS:
        return lowered
    if lowered in ("agent", "local", "shell", "command"):
        return "cli"
    return "other"


def _is_loopback_host(hostname: str | None) -> bool:
    if not hostname:
        return False
    lowered = hostname.strip().lower()
    if lowered == "localhost":
        return True
    try:
        return ipaddress.ip_address(lowered).is_loopback
    except ValueError:
        return False


def build_report_url(platform_url: str, report_path: str = DEFAULT_REPORT_PATH) -> str:
    """将平台基地址拼装为轮次报告接收端 URL；若已含路径则保留完整路径。"""
    raw = platform_url.strip()
    parsed = urllib.parse.urlsplit(raw)
    if not parsed.scheme or not parsed.netloc:
        raise ValueError(f"invalid platform url: {platform_url!r}")
    if parsed.path and parsed.path != "/":
        return raw
    base = raw.rstrip("/")
    path = report_path if report_path.startswith("/") else "/" + report_path
    return base + path


def compute_verifiable_percent(steps_done: int | None, steps_total: int | None) -> int | None:
    """严格按设计基线 §3.1 计算可核验百分比；不可核验时返回 None。"""
    if steps_total is None or steps_done is None:
        return None
    if not isinstance(steps_total, int) or not isinstance(steps_done, int):
        return None
    if steps_total <= 0 or steps_done < 0 or steps_done > steps_total:
        return None
    pct = round(100 * steps_done / steps_total)
    return max(0, min(100, int(pct)))


@dataclass
class StepChecklist:
    """开工时声明的可核验步骤清单（声明后总数不可变，完成记录不可预填）。"""

    steps: tuple[str, ...]
    done_indices: set[int] = field(default_factory=set)

    @classmethod
    def from_steps(cls, raw_steps: Any) -> StepChecklist | None:
        if not isinstance(raw_steps, (list, tuple)):
            return None
        cleaned: list[str] = []
        for item in raw_steps:
            if isinstance(item, str):
                title = item.strip()
            elif isinstance(item, dict) and isinstance(item.get("title"), str):
                title = item["title"].strip()
            else:
                continue
            if title:
                cleaned.append(title[:200])
        if not cleaned:
            return None
        return cls(steps=tuple(cleaned))

    @property
    def steps_total(self) -> int:
        return len(self.steps)

    @property
    def steps_done(self) -> int:
        return len(self.done_indices)

    @property
    def percent(self) -> int | None:
        return compute_verifiable_percent(self.steps_done, self.steps_total)

    @property
    def current_step(self) -> str | None:
        for idx, title in enumerate(self.steps):
            if idx not in self.done_indices:
                return title
        return self.steps[-1] if self.steps else None

    def mark_done(
        self,
        *,
        step_index: int | None = None,
        step_name: str | None = None,
    ) -> bool:
        """标记一个已声明步骤为完成。返回 True 表示状态有实际新增变更。"""
        target_idx: int | None = None
        if step_index is not None:
            if isinstance(step_index, int) and not isinstance(step_index, bool):
                if 0 <= step_index < len(self.steps):
                    target_idx = step_index
        elif isinstance(step_name, str) and step_name.strip():
            wanted = step_name.strip()
            for idx, title in enumerate(self.steps):
                if title == wanted and idx not in self.done_indices:
                    target_idx = idx
                    break
        if target_idx is None or target_idx in self.done_indices:
            return False
        self.done_indices.add(target_idx)
        return True

    def to_progress(self, message: str | None = None) -> dict[str, Any]:
        done = self.steps_done
        total = self.steps_total
        return {
            "steps_total": total,
            "steps_done": done,
            "current_step": self.current_step,
            "percent": self.percent,
            "message": message if message is not None else f"已完成 {done}/{total} 个步骤",
        }


def parse_turn_marker(line: str) -> dict[str, Any] | None:
    """解析 Agent stdout 中的结构化轮次标记行 `@@HAND_TURN@@ {...}`。"""
    stripped = line.strip()
    if not stripped.startswith(TURN_LINE_PREFIX):
        return None
    body = stripped[len(TURN_LINE_PREFIX):].strip()
    if not body:
        return None
    try:
        parsed = json.loads(body)
    except (ValueError, TypeError):
        return None
    return parsed if isinstance(parsed, dict) else None


@dataclass
class AgentTurnRecord:
    """单个 Agent 在本机 Hand 中的当前轮次快照。"""

    agent_id: str
    agent_name: str
    agent_kind: str = "cli"
    task_id: str | None = None
    attempt_id: str | None = None
    turn_id: str | None = None
    state: str = "idle"
    stage: str | None = None
    paused: bool = False
    last_activity_at: float = field(default_factory=time.time)
    claimed_at: float | None = None
    lease_until: float | None = None
    checklist: StepChecklist | None = None
    current_step: str | None = None
    message: str | None = None
    online: bool = True
    healthy: bool = True

    def is_active(self) -> bool:
        return self.state not in ("idle", *TERMINAL_TURN_STATES)

    def reset_to_idle(self, now: float) -> None:
        self.task_id = None
        self.attempt_id = None
        self.turn_id = None
        self.state = "idle"
        self.stage = None
        self.paused = False
        self.last_activity_at = now
        self.claimed_at = None
        self.lease_until = None
        self.checklist = None
        self.current_step = None
        self.message = None

    def progress_payload(self) -> dict[str, Any]:
        if self.checklist is not None:
            return self.checklist.to_progress(message=self.message)
        # 严禁在无步骤清单时伪造百分比
        return {
            "steps_total": None,
            "steps_done": None,
            "current_step": self.current_step,
            "percent": None,
            "message": self.message,
        }


class HttpsTurnReportTransport:
    """通过 HTTPS + 设备令牌向平台接收端 POST 轮次状态报告。"""

    def __init__(
        self,
        endpoint_url: str,
        device_token: str,
        device_id: str,
        *,
        ca_cert_path: str | None = None,
        timeout_seconds: float = DEFAULT_HTTP_TIMEOUT_SECONDS,
        allow_insecure_http: bool = False,
    ):
        if not device_token or not isinstance(device_token, str):
            raise ValueError("device_token is required for turn report transport")
        parsed = urllib.parse.urlsplit(endpoint_url)
        if parsed.scheme == "https":
            pass
        elif parsed.scheme == "http":
            if not (allow_insecure_http and _is_loopback_host(parsed.hostname)):
                raise ValueError(
                    "turn report endpoint must use HTTPS "
                    "(insecure HTTP is only allowed for loopback when explicitly enabled)"
                )
        else:
            raise ValueError(f"unsupported URL scheme: {parsed.scheme!r}")

        self.endpoint_url = endpoint_url
        self._device_token = device_token
        self.device_id = device_id
        self.timeout_seconds = max(1.0, float(timeout_seconds))
        self._is_loopback = _is_loopback_host(parsed.hostname)
        self._ssl_context: ssl.SSLContext | None = None
        if parsed.scheme == "https":
            if ca_cert_path:
                self._ssl_context = ssl.create_default_context(cafile=ca_cert_path)
            else:
                self._ssl_context = ssl.create_default_context()

    def send(self, payload: dict[str, Any]) -> tuple[int, str]:
        """发送一份报告，返回 (http_status, body_preview)。网络异常抛出 OSError。"""
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = {
            "Content-Type": "application/json; charset=utf-8",
            "Authorization": f"Bearer {self._device_token}",
            "X-Device-Id": self.device_id,
            "X-Idempotency-Key": str(payload.get("report_id", "")),
        }
        req = urllib.request.Request(
            self.endpoint_url,
            data=body,
            headers=headers,
            method="POST",
        )
        handlers: list[Any] = []
        if self._is_loopback:
            # 环回地址不经系统 HTTP/SOCKS 代理
            handlers.append(urllib.request.ProxyHandler({}))
        if self._ssl_context is not None:
            handlers.append(urllib.request.HTTPSHandler(context=self._ssl_context))
        opener = urllib.request.build_opener(*handlers)
        try:
            with opener.open(req, timeout=self.timeout_seconds) as resp:
                status = int(getattr(resp, "status", resp.getcode()))
                text = resp.read(1024).decode("utf-8", errors="replace")
                return status, text
        except urllib.error.HTTPError as exc:
            text = ""
            try:
                text = exc.read(1024).decode("utf-8", errors="replace")
            except Exception:
                pass
            finally:
                try:
                    exc.close()
                except Exception:
                    pass
            return int(exc.code), text


class TurnReportOutbox:
    """持久化每设备单调序号与断网重发队列（原子落盘，重启不丢不重）。"""

    STATE_FILE = "turn_reporter_state.json"
    OUTBOX_FILE = "turn_report_outbox.json"

    def __init__(self, state_dir: str, max_queue_size: int = DEFAULT_MAX_QUEUE_SIZE):
        self.state_dir = os.path.expanduser(state_dir)
        os.makedirs(self.state_dir, exist_ok=True)
        self.max_queue_size = max(1, int(max_queue_size))
        self._lock = threading.RLock()
        self._sequence = self._load_sequence()
        self._queue: list[dict[str, Any]] = self._load_outbox()

    def _path(self, name: str) -> str:
        return os.path.join(self.state_dir, name)

    def _atomic_write_json(self, name: str, data: Any) -> None:
        path = self._path(name)
        tmp = f"{path}.{os.getpid()}.{threading.get_ident()}.tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)

    def _load_sequence(self) -> int:
        try:
            with open(self._path(self.STATE_FILE), "r", encoding="utf-8") as f:
                raw = json.load(f)
            seq = int(raw.get("sequence", 0))
            return max(0, seq)
        except (FileNotFoundError, ValueError, TypeError, json.JSONDecodeError):
            return 0

    def _load_outbox(self) -> list[dict[str, Any]]:
        try:
            with open(self._path(self.OUTBOX_FILE), "r", encoding="utf-8") as f:
                raw = json.load(f)
            if isinstance(raw, list):
                items = [x for x in raw if isinstance(x, dict) and isinstance(x.get("payload"), dict)]
                items.sort(key=lambda x: int(x.get("sequence", 0)))
                return items
        except (FileNotFoundError, ValueError, TypeError, json.JSONDecodeError):
            pass
        return []

    def next_sequence(self) -> int:
        with self._lock:
            self._sequence += 1
            self._atomic_write_json(self.STATE_FILE, {"sequence": self._sequence})
            return self._sequence

    @property
    def current_sequence(self) -> int:
        with self._lock:
            return self._sequence

    def enqueue(self, payload: dict[str, Any], trigger: str) -> dict[str, Any]:
        with self._lock:
            entry = {
                "report_id": payload["report_id"],
                "sequence": int(payload["sequence"]),
                "trigger": trigger,
                "enqueued_at": time.time(),
                "attempts": 0,
                "payload": payload,
            }
            self._queue.append(entry)
            self._trim_if_needed()
            self._atomic_write_json(self.OUTBOX_FILE, self._queue)
            return entry

    def _trim_if_needed(self) -> None:
        while len(self._queue) > self.max_queue_size:
            # 优先淘汰最旧的心跳报告，保住状态迁移和步骤进度报告
            hb_idx = next(
                (i for i, item in enumerate(self._queue) if item.get("trigger") == "heartbeat"),
                None,
            )
            if hb_idx is not None:
                self._queue.pop(hb_idx)
            else:
                self._queue.pop(0)

    def peek(self) -> dict[str, Any] | None:
        with self._lock:
            return self._queue[0] if self._queue else None

    def ack(self, report_id: str) -> bool:
        with self._lock:
            for idx, item in enumerate(self._queue):
                if item.get("report_id") == report_id:
                    self._queue.pop(idx)
                    self._atomic_write_json(self.OUTBOX_FILE, self._queue)
                    return True
            return False

    def record_attempt(self, report_id: str) -> None:
        with self._lock:
            for item in self._queue:
                if item.get("report_id") == report_id:
                    item["attempts"] = int(item.get("attempts", 0)) + 1
                    item["last_attempt_at"] = time.time()
                    self._atomic_write_json(self.OUTBOX_FILE, self._queue)
                    return

    def pending_count(self) -> int:
        with self._lock:
            return len(self._queue)

    def snapshot_pending(self) -> list[dict[str, Any]]:
        with self._lock:
            return list(self._queue)


class HandTurnReporter:
    """Hand 设备侧轮次状态采集与回报器。"""

    def __init__(
        self,
        *,
        state_dir: str,
        device_id: str,
        device_name: str,
        agents_provider: Callable[[], list[dict[str, Any]]] | None = None,
        transport: Callable[[dict[str, Any]], tuple[int, str]] | None = None,
        audit_fn: Callable[[dict[str, Any]], None] | None = None,
        heartbeat_interval: float = DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
        retry_base_seconds: float = DEFAULT_RETRY_BASE_SECONDS,
        retry_max_seconds: float = DEFAULT_RETRY_MAX_SECONDS,
        max_queue_size: int = DEFAULT_MAX_QUEUE_SIZE,
        clock: Callable[[], float] = time.time,
        runtime_version: str = AGENT_RUNTIME_VERSION,
    ):
        self.device_id = device_id
        self.device_name = device_name
        self.runtime_version = runtime_version
        self._agents_provider = agents_provider
        self._transport = transport
        self._audit_fn = audit_fn
        self.heartbeat_interval = max(0.05, float(heartbeat_interval))
        self.retry_base_seconds = max(0.01, float(retry_base_seconds))
        self.retry_max_seconds = max(self.retry_base_seconds, float(retry_max_seconds))
        self._clock = clock

        self.outbox = TurnReportOutbox(state_dir, max_queue_size=max_queue_size)
        self._lock = threading.RLock()
        self._cond = threading.Condition(self._lock)
        self._agents: dict[str, AgentTurnRecord] = {}
        self._task_to_agent: dict[str, str] = {}
        self._running = False
        self._thread: threading.Thread | None = None
        self._was_offline = False
        self._healthy = True
        self._consecutive_failures = 0
        self._next_retry_at = 0.0
        self._next_heartbeat_at = self._clock() + self.heartbeat_interval

    # -- 配置工厂 ------------------------------------------------------------

    @classmethod
    def from_endpoint(
        cls,
        *,
        state_dir: str,
        device_id: str,
        device_name: str,
        platform_url: str,
        device_token: str,
        agents_provider: Callable[[], list[dict[str, Any]]] | None = None,
        audit_fn: Callable[[dict[str, Any]], None] | None = None,
        ca_cert_path: str | None = None,
        allow_insecure_http: bool = False,
        heartbeat_interval: float = DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
        timeout_seconds: float = DEFAULT_HTTP_TIMEOUT_SECONDS,
    ) -> HandTurnReporter:
        endpoint = build_report_url(platform_url)
        transport = HttpsTurnReportTransport(
            endpoint,
            device_token=device_token,
            device_id=device_id,
            ca_cert_path=ca_cert_path,
            timeout_seconds=timeout_seconds,
            allow_insecure_http=allow_insecure_http,
        )
        return cls(
            state_dir=state_dir,
            device_id=device_id,
            device_name=device_name,
            agents_provider=agents_provider,
            transport=transport.send,
            audit_fn=audit_fn,
            heartbeat_interval=heartbeat_interval,
        )

    # -- Agent 注册与同步 ----------------------------------------------------

    def _sync_registered_agents_locked(self) -> None:
        if self._agents_provider is None:
            return
        try:
            discovered = self._agents_provider() or []
        except Exception:
            return
        now = self._clock()
        for info in discovered:
            if not isinstance(info, dict):
                continue
            aid = str(info.get("agent_id", "")).strip()
            if not aid:
                continue
            name = str(info.get("display_name") or aid)
            kind = normalize_agent_kind(info.get("kind"))
            available = bool(info.get("available", True))
            rec = self._agents.get(aid)
            if rec is None:
                self._agents[aid] = AgentTurnRecord(
                    agent_id=aid,
                    agent_name=name,
                    agent_kind=kind,
                    last_activity_at=now,
                    online=True,
                    healthy=available,
                )
            else:
                rec.agent_name = name
                rec.agent_kind = kind
                rec.healthy = available

    def _get_or_create_agent_locked(
        self,
        agent_id: str,
        *,
        agent_name: str | None = None,
        agent_kind: str | None = None,
    ) -> AgentTurnRecord:
        self._sync_registered_agents_locked()
        rec = self._agents.get(agent_id)
        if rec is None:
            rec = AgentTurnRecord(
                agent_id=agent_id,
                agent_name=agent_name or agent_id,
                agent_kind=normalize_agent_kind(agent_kind),
                last_activity_at=self._clock(),
            )
            self._agents[agent_id] = rec
        else:
            if agent_name:
                rec.agent_name = agent_name
            if agent_kind:
                rec.agent_kind = normalize_agent_kind(agent_kind)
        return rec

    # -- 轮次状态迁移与步骤进度 API ------------------------------------------

    def on_turn_accepted(
        self,
        *,
        agent_id: str,
        task_id: str,
        attempt_id: str | None = None,
        turn_id: str | None = None,
        claimed_at: float | None = None,
        lease_until: float | None = None,
        steps: list[str] | None = None,
        stage: str | None = "accepted",
        message: str | None = None,
        agent_name: str | None = None,
        agent_kind: str | None = None,
    ) -> dict[str, Any]:
        """任务被 Hand 受理开始新一轮次，立即上报 accepted。"""
        now = self._clock()
        with self._cond:
            rec = self._get_or_create_agent_locked(
                agent_id, agent_name=agent_name, agent_kind=agent_kind
            )
            rec.task_id = task_id
            rec.attempt_id = attempt_id or None
            rec.turn_id = turn_id or f"turn-{uuid.uuid4().hex[:12]}"
            rec.state = "accepted"
            rec.stage = stage
            rec.paused = False
            rec.claimed_at = claimed_at if claimed_at is not None else now
            rec.lease_until = lease_until
            rec.last_activity_at = now
            rec.checklist = StepChecklist.from_steps(steps) if steps else None
            rec.current_step = rec.checklist.current_step if rec.checklist else None
            rec.message = message
            self._task_to_agent[task_id] = agent_id
            return self._enqueue_report_locked(trigger="state_transition")

    def on_state_transition(
        self,
        agent_id: str,
        new_state: str,
        *,
        task_id: str | None = None,
        attempt_id: str | None = None,
        stage: str | None = None,
        message: str | None = None,
        lease_until: float | None = None,
    ) -> dict[str, Any]:
        """轮次状态迁移：立即入队上报；终态上报后复位 Agent 至 idle。"""
        if new_state not in VALID_TURN_STATES:
            raise ValueError(f"invalid turn state: {new_state!r}")
        now = self._clock()
        with self._cond:
            rec = self._get_or_create_agent_locked(agent_id)
            if task_id is not None:
                rec.task_id = task_id
                self._task_to_agent[task_id] = agent_id
            if attempt_id is not None:
                rec.attempt_id = attempt_id or None
            if lease_until is not None:
                rec.lease_until = lease_until
            rec.state = new_state
            if stage is not None:
                rec.stage = stage
            elif new_state in TERMINAL_TURN_STATES:
                rec.stage = new_state
            if message is not None:
                rec.message = message
            if new_state in TERMINAL_TURN_STATES:
                rec.paused = False
            rec.last_activity_at = now

            report = self._enqueue_report_locked(trigger="state_transition")

            if new_state in TERMINAL_TURN_STATES:
                if rec.task_id:
                    self._task_to_agent.pop(rec.task_id, None)
                rec.reset_to_idle(now)
            return report

    def on_task_state_transition(
        self,
        task_id: str,
        new_state: str,
        *,
        stage: str | None = None,
        message: str | None = None,
    ) -> dict[str, Any] | None:
        """按 task_id 触发状态迁移（找不到对应 Agent 时安全返回 None）。"""
        with self._cond:
            agent_id = self._task_to_agent.get(task_id)
            if not agent_id:
                return None
            return self.on_state_transition(
                agent_id,
                new_state,
                task_id=task_id,
                stage=stage,
                message=message,
            )

    def on_paused_changed(
        self,
        task_id: str,
        paused: bool,
        *,
        message: str | None = None,
    ) -> dict[str, Any] | None:
        """派生覆盖态 paused 变化（不修改主状态，立即上报）。"""
        now = self._clock()
        with self._cond:
            agent_id = self._task_to_agent.get(task_id)
            if not agent_id or agent_id not in self._agents:
                return None
            rec = self._agents[agent_id]
            rec.paused = bool(paused)
            rec.stage = "paused" if paused else "executing"
            if message is not None:
                rec.message = message
            rec.last_activity_at = now
            return self._enqueue_report_locked(trigger="state_transition")

    def declare_steps(self, agent_id: str, steps: list[str]) -> dict[str, Any] | None:
        """开工时声明步骤清单（每轮只允许声明一次，运行中不可篡改口径）。"""
        now = self._clock()
        with self._cond:
            rec = self._agents.get(agent_id)
            if rec is None or not rec.is_active():
                return None
            if rec.checklist is not None:
                # 防止运行中动态篡改步骤清单口径
                return None
            checklist = StepChecklist.from_steps(steps)
            if checklist is None:
                return None
            rec.checklist = checklist
            rec.current_step = checklist.current_step
            rec.last_activity_at = now
            return self._enqueue_report_locked(trigger="step_progress")

    def complete_step(
        self,
        agent_id: str,
        *,
        step_index: int | None = None,
        step_name: str | None = None,
        message: str | None = None,
    ) -> dict[str, Any] | None:
        """标记可核验步骤完成，并立即逐步上报。"""
        now = self._clock()
        with self._cond:
            rec = self._agents.get(agent_id)
            if rec is None or rec.checklist is None or not rec.is_active():
                return None
            changed = rec.checklist.mark_done(step_index=step_index, step_name=step_name)
            if not changed:
                return None
            rec.current_step = rec.checklist.current_step
            rec.message = message
            rec.last_activity_at = now
            return self._enqueue_report_locked(trigger="step_progress")

    def on_agent_output_line(self, agent_id: str, line: str) -> dict[str, Any] | None:
        """处理 Agent 的一行 stdout：
        - 普通日志只刷新 last_activity_at（不上报高频日志、绝不推算 %）；
        - 结构化 `@@HAND_TURN@@` 行按事件更新步骤清单或非终态阶段并按节奏上报。
        """
        now = self._clock()
        marker = parse_turn_marker(line)
        if marker is None:
            with self._cond:
                rec = self._agents.get(agent_id)
                if rec is not None and rec.is_active():
                    rec.last_activity_at = now
                    text = line.strip()
                    if text:
                        rec.message = text[:200]
            return None

        event = str(marker.get("event", "")).strip()
        if event == "steps_declare":
            raw_steps = marker.get("steps")
            if isinstance(raw_steps, list):
                return self.declare_steps(agent_id, raw_steps)
            return None
        if event == "step_done":
            return self.complete_step(
                agent_id,
                step_index=marker.get("step_index"),
                step_name=marker.get("step"),
                message=marker.get("message") if isinstance(marker.get("message"), str) else None,
            )
        if event == "state":
            state = marker.get("state")
            if isinstance(state, str) and state in AGENT_REPORTABLE_NON_TERMINAL_STATES:
                stage = marker.get("stage") if isinstance(marker.get("stage"), str) else None
                msg = marker.get("message") if isinstance(marker.get("message"), str) else None
                return self.on_state_transition(agent_id, state, stage=stage, message=msg)
            return None
        if event == "stage":
            with self._cond:
                rec = self._agents.get(agent_id)
                if rec is not None and rec.is_active():
                    if isinstance(marker.get("stage"), str) and marker["stage"].strip():
                        rec.stage = marker["stage"].strip()[:64]
                    if isinstance(marker.get("message"), str):
                        rec.message = marker["message"][:200]
                    rec.last_activity_at = now
            return None
        return None

    def emit_heartbeat(self) -> dict[str, Any]:
        """生成并入队一份心跳报告（不修改任务进度语义）。"""
        with self._cond:
            return self._enqueue_report_locked(trigger="heartbeat")

    # -- 报告组装（严格对齐 §2.3 & §2.4）-------------------------------------

    def _build_device_report_locked(self, *, trigger: str) -> dict[str, Any]:
        self._sync_registered_agents_locked()
        now = self._clock()
        seq = self.outbox.next_sequence()
        envelope_report_id = f"urn:uuid:{uuid.uuid4()}"

        device_info = {
            "device_id": self.device_id,
            "device_name": self.device_name,
            "agent_runtime_version": self.runtime_version,
        }

        reports: list[dict[str, Any]] = []
        active_count = 0
        for aid in sorted(self._agents.keys()):
            rec = self._agents[aid]
            if rec.is_active():
                active_count += 1
            agent_report = {
                "schema_version": SCHEMA_VERSION,
                "report_id": f"{envelope_report_id}:{aid}",
                "reported_at": now,
                "sequence": seq,
                "device": dict(device_info),
                "agent": {
                    "agent_id": rec.agent_id,
                    "agent_name": rec.agent_name,
                    "agent_kind": rec.agent_kind,
                },
                "task": {
                    "task_id": rec.task_id,
                    "attempt_id": rec.attempt_id,
                    "turn_id": rec.turn_id,
                },
                "turn": {
                    "state": rec.state,
                    "stage": rec.stage,
                    "paused": rec.paused,
                    "last_activity_at": rec.last_activity_at,
                    "claimed_at": rec.claimed_at,
                    "lease_until": rec.lease_until,
                },
                "progress": rec.progress_payload(),
                "health": {
                    "online": rec.online,
                    "healthy": rec.healthy,
                },
            }
            reports.append(agent_report)

        return {
            "schema_version": SCHEMA_VERSION,
            "report_id": envelope_report_id,
            "reported_at": now,
            "sequence": seq,
            "trigger": trigger,
            "device": device_info,
            "device_summary": {
                "device_id": self.device_id,
                "device_name": self.device_name,
                "online": True,
                "healthy": self._healthy,
                "agent_count": len(reports),
                "active_agent_count": active_count,
                "last_report_at": now,
            },
            "reports": reports,
        }

    def _enqueue_report_locked(self, *, trigger: str) -> dict[str, Any]:
        payload = self._build_device_report_locked(trigger=trigger)
        self.outbox.enqueue(payload, trigger=trigger)
        self._cond.notify_all()
        return payload

    # -- 发送与重试循环 ------------------------------------------------------

    def _audit(self, event: dict[str, Any]) -> None:
        if self._audit_fn is None:
            return
        try:
            self._audit_fn(event)
        except Exception:
            pass

    def send_next_once(self) -> bool:
        """尝试发送队头报告。返回 True 表示已处理（成功或丢弃不可恢复 4xx），False 表示需重试或无待发。"""
        if self._transport is None:
            return False
        item = self.outbox.peek()
        if item is None:
            return False

        report_id = item["report_id"]
        seq = item["sequence"]
        trigger = item.get("trigger", "unknown")
        payload = item["payload"]
        self.outbox.record_attempt(report_id)

        try:
            status, _body = self._transport(payload)
        except Exception as exc:
            self._on_send_failure(report_id, seq, trigger, error=type(exc).__name__)
            return False

        if 200 <= status < 300:
            self.outbox.ack(report_id)
            with self._cond:
                recovered = self._was_offline
                self._was_offline = False
                self._consecutive_failures = 0
                self._next_retry_at = 0.0
                self._cond.notify_all()
            self._audit({
                "event": "turn_report_sent",
                "report_id": report_id,
                "sequence": seq,
                "trigger": trigger,
                "status_code": status,
                "recovered": recovered,
            })
            return True

        # 4xx（除 401/403/408/429 外）属于客户端不可重试格式错误，避免永久堵死队列
        if 400 <= status < 500 and status not in (401, 403, 408, 429):
            self.outbox.ack(report_id)
            self._audit({
                "event": "turn_report_dropped",
                "report_id": report_id,
                "sequence": seq,
                "trigger": trigger,
                "status_code": status,
            })
            with self._cond:
                self._cond.notify_all()
            return True

        self._on_send_failure(report_id, seq, trigger, status_code=status)
        return False

    def _on_send_failure(
        self,
        report_id: str,
        seq: int,
        trigger: str,
        *,
        status_code: int | None = None,
        error: str | None = None,
    ) -> None:
        with self._cond:
            self._was_offline = True
            self._consecutive_failures += 1
            delay = min(
                self.retry_max_seconds,
                self.retry_base_seconds * (2 ** (self._consecutive_failures - 1)),
            )
            self._next_retry_at = self._clock() + delay
            self._cond.notify_all()
        audit_ev: dict[str, Any] = {
            "event": "turn_report_retry",
            "report_id": report_id,
            "sequence": seq,
            "trigger": trigger,
            "backoff_seconds": round(delay, 2),
        }
        if status_code is not None:
            audit_ev["status_code"] = status_code
        if error is not None:
            audit_ev["error"] = error
        self._audit(audit_ev)

    def start(self) -> None:
        """启动后台心跳与队列发送线程。"""
        with self._cond:
            if self._running:
                return
            self._running = True
            self._next_heartbeat_at = self._clock() + self.heartbeat_interval
            self._thread = threading.Thread(
                target=self._loop,
                name=f"hand-turn-reporter-{self.device_id}",
                daemon=True,
            )
            self._thread.start()

    def stop(self, flush_timeout: float = 2.0) -> None:
        """优雅停止后台线程（先短暂尝试刷空待发队列）。"""
        if flush_timeout > 0 and self._transport is not None:
            self.flush(timeout=flush_timeout)
        with self._cond:
            self._running = False
            self._cond.notify_all()
            thread = self._thread
        if thread is not None and thread.is_alive():
            thread.join(timeout=2.0)

    def flush(self, timeout: float = 5.0) -> bool:
        """等待队列清空（返回 True 表示已清空，False 表示超时仍有积压）。"""
        deadline = self._clock() + timeout
        with self._cond:
            # 触发立即重试
            self._next_retry_at = 0.0
            self._cond.notify_all()
            while self.outbox.pending_count() > 0:
                if not self._running:
                    # 未启动后台线程时同步尝试发送
                    self._lock.release()
                    try:
                        if not self.send_next_once():
                            return False
                    finally:
                        self._lock.acquire()
                    continue
                remaining = deadline - self._clock()
                if remaining <= 0:
                    return False
                self._cond.wait(timeout=min(0.1, remaining))
            return True

    def _loop(self) -> None:
        while True:
            with self._cond:
                if not self._running:
                    return
                now = self._clock()
                if now >= self._next_heartbeat_at:
                    self._enqueue_report_locked(trigger="heartbeat")
                    self._next_heartbeat_at = now + self.heartbeat_interval

                has_pending = self.outbox.pending_count() > 0
                can_send_now = (
                    has_pending
                    and self._transport is not None
                    and now >= self._next_retry_at
                )
                if not can_send_now:
                    wait_until = self._next_heartbeat_at
                    if has_pending and self._transport is not None and self._next_retry_at > now:
                        wait_until = min(wait_until, self._next_retry_at)
                    timeout = max(0.01, wait_until - now)
                    self._cond.wait(timeout=timeout)
                    continue
            # 在锁外执行网络 IO
            self.send_next_once()
