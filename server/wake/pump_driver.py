"""Same-process resident driver for the wake engine pump.

The engine's ``pump()`` and ``sweep()`` are complete. On main 6edc8fa6
nothing in the running service called them: ``main()`` only assembled
the outbox, which enqueues. There is no ``pump_task_wakes`` flag and no
``MCPService._drain_task_wake_outbox`` on that baseline.

This driver is the missing caller. It does not open a second auth path.
``engine.pump()`` still refuses leases while ``stop_pump`` is set, and
still requires ``trigger_authorized`` plus the transport gates. The
process switch ``V5_WAKE_PUMP`` (default on, ``off``/``0``/``no``/``false``
skips the thread) only decides whether this caller is started. It does
not replace ``pump_stopped``.

Rejected-queue isolation (小豆 7ff68115) is not on this baseline. A
permanently invalid minimal-payload event can still sit at its agent's
queue head inside ``_lease_batch``. ``queue_head_seam`` is the only
place a later change should turn that head into a terminal rejected
state. Today the seam observes and does not mutate.
"""

from __future__ import annotations

import logging
import os
import threading
import time

_log = logging.getLogger("wake.pump_driver")

DEFAULT_INTERVAL_SECONDS = 3.0
STALE_QUEUED_SECONDS = 60.0
_OFF = frozenset(("off", "0", "no", "false"))
# 7ff68115 is not an ancestor of main 6edc8fa6. Do not flip this from a
# driver round; the isolation change has to land in the engine first.
REJECTED_ISOLATION_LANDED = False


def pump_driver_enabled(environ=None) -> bool:
    env = os.environ if environ is None else environ
    raw = env.get("V5_WAKE_PUMP", "on")
    if not isinstance(raw, str):
        return True
    return raw.strip().lower() not in _OFF


def pump_interval_seconds(environ=None) -> float:
    env = os.environ if environ is None else environ
    raw = env.get("V5_WAKE_PUMP_INTERVAL", "")
    if not isinstance(raw, str) or not raw.strip():
        return DEFAULT_INTERVAL_SECONDS
    try:
        value = float(raw.strip())
    except ValueError:
        _log.warning(
            "V5_WAKE_PUMP_INTERVAL invalid (%s); using %s",
            raw, DEFAULT_INTERVAL_SECONDS)
        return DEFAULT_INTERVAL_SECONDS
    if value < 0.2 or value > 300:
        _log.warning(
            "V5_WAKE_PUMP_INTERVAL out of range (%s); using %s",
            raw, DEFAULT_INTERVAL_SECONDS)
        return DEFAULT_INTERVAL_SECONDS
    return value


def queue_head_seam(engine, now=None) -> dict:
    """Observe the oldest queued event. Do not lease, send, or delete.

    When rejected isolation lands, this function is the hook that should
    move a permanently invalid head to a terminal state and write one
    audit row. Until then it reports ``isolated`` false.
    """
    status = engine.pump_status(now=now)
    return {
        "isolated": False,
        "landed": REJECTED_ISOLATION_LANDED,
        "reason": "rejected_isolation_not_landed",
        "oldest_queued_event_id": status.get("oldest_queued_event_id"),
        "oldest_queued_age_seconds": status.get("oldest_queued_age_seconds"),
    }


class WakePumpDriver:
    """Background thread: pump, sweep, heartbeat, stale-queue alarm.

    ``kick`` (also wired from the engine enqueue listener) runs the next
    round without waiting out the interval. The interval remains the
    backstop for events that were queued before the thread started and
    for lease sweep.
    """

    def __init__(self, engine, *, interval=None, clock=None):
        if engine is None:
            raise ValueError("wake pump driver needs an engine")
        if interval is None:
            interval = DEFAULT_INTERVAL_SECONDS
        interval = float(interval)
        if interval < 0.05:
            interval = 0.05
        self.engine = engine
        self.interval = interval
        self._clock = clock or time.time
        self._stop = threading.Event()
        self._wake = threading.Event()
        self._thread = None
        self._listening = False
        self._gate = threading.Lock()
        self._warned = {}
        self.rounds = 0

    def start(self) -> None:
        with self._gate:
            if self._thread is not None and self._thread.is_alive():
                return
            if not self._listening:
                self.engine.add_enqueue_listener(self._on_enqueued)
                self._listening = True
            self._stop.clear()
            self._thread = threading.Thread(
                target=self._loop, name="wake-pump-driver", daemon=True)
            self._thread.start()
        _log.info("wake pump driver started interval=%.3fs", self.interval)

    def stop(self, timeout=5) -> None:
        self._stop.set()
        self._wake.set()
        with self._gate:
            thread = self._thread
        if thread is not None and thread is not threading.current_thread():
            thread.join(timeout)
        _log.info("wake pump driver stopped")

    def kick(self) -> None:
        self._wake.set()

    def _on_enqueued(self, event_id) -> None:
        self._wake.set()

    def _loop(self) -> None:
        while not self._stop.is_set():
            self.run_round()
            if self._stop.is_set():
                break
            if self._wake.is_set():
                self._wake.clear()
                continue
            self._wake.wait(self.interval)
            self._wake.clear()

    def run_round(self, now=None) -> dict:
        """One pump plus one sweep. A failure is logged and does not stick.

        The heartbeat is written even when pump or sweep raises, so a
        living thread is visible while a dead thread goes stale.
        """
        stamp = self._clock() if now is None else float(now)
        pumped = []
        swept = {"released": [], "transport_timed_out": [],
                 "pending_timed_out": [], "resent": [], "abandoned": []}
        reaped = []
        drained = {"drained": [], "failed": []}
        error = None
        try:
            pumped = self.engine.pump(now=stamp)
            swept = self.engine.sweep(now=stamp)
        except Exception as exc:
            error = type(exc).__name__
            _log.exception("wake pump round failed")
        try:
            # P0-2: reap the webhook wake outbox (failed rows + stale
            # pending rows whose deliverer died mid-flight). The driver
            # only knows the engine; the outbox is attached by
            # wake_assembly.start_resident_pump when one exists.
            # A reap failure never breaks the round.
            outbox = getattr(self, "outbox", None)
            if outbox is not None:
                reaped = outbox.reap_wake_outbox()
        except Exception:
            _log.exception("wake outbox reap failed")
        try:
            # r4 (ChatGPT review): drain platform claim-resolution
            # intents every round. This is the independent periodic
            # retry: an intent orphaned by an engine outage is
            # delivered once the engine recovers, without waiting for
            # the next claim. A drain failure never breaks the round.
            outbox = getattr(self, "outbox", None)
            if outbox is not None:
                drained = outbox.deliver_claim_resolutions()
        except Exception:
            _log.exception("wake claim-resolution drain failed")
        try:
            self.engine.note_driver_heartbeat(stamp)
        except Exception:
            _log.exception("wake pump heartbeat write failed")
        try:
            status = self.engine.pump_status(now=stamp)
        except Exception:
            _log.exception("wake pump status read failed")
            status = {}
        self._maybe_warn(status, stamp)
        try:
            seam = queue_head_seam(self.engine, now=stamp)
        except Exception:
            _log.exception("wake queue-head seam failed")
            seam = {
                "isolated": False,
                "landed": REJECTED_ISOLATION_LANDED,
                "reason": "seam_failed",
            }
        self.rounds += 1
        return {
            "pumped": pumped,
            "swept": swept,
            "reaped": reaped,
            "drained": drained,
            "status": status,
            "seam": seam,
            "error": error,
        }

    def _maybe_warn(self, status, stamp) -> None:
        if not status or not status.get("accepting"):
            return
        age = status.get("oldest_queued_age_seconds")
        event_id = status.get("oldest_queued_event_id")
        if age is None or event_id is None or age <= STALE_QUEUED_SECONDS:
            return
        last = self._warned.get(event_id)
        if last is not None and stamp - last < STALE_QUEUED_SECONDS:
            return
        self._warned[event_id] = stamp
        _log.warning(
            "wake pump accepting but oldest queued event %s is %.0fs old "
            "(threshold %.0fs)",
            event_id, age, STALE_QUEUED_SECONDS)
