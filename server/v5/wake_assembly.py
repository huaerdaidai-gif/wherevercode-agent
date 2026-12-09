"""Wake-outbox assembly for the production entrypoint.

Kept out of ``v5_platform.py`` on purpose: the platform core must not
reference the wake engine (see the wake tests' decoupling pins), so the
wiring lives here and ``main()`` imports it lazily.
"""

import logging
import os

from awm.webhook_wake_outbox import WebhookWakeOutbox

_log = logging.getLogger(__name__)


def _engine_registered_probe(engine):
    """Probe the wake engine's own agent registry for the outbox.

    The engine has no ``is_registered`` method; its registry answers
    through ``quota`` (raises WakeRouteError for an unknown agent).
    Existence alone is not enough: a revoked seat, or one whose scopes
    lack ``mention``, is rejected by the engine at ingest time, so
    classifying it as registered would only earn a failed dispatch row
    and a retry loop. Both read as unregistered here, which the outbox
    records as a terminal skip for broadcast targets.

    Only the engine's own "unknown agent" answer maps to False. Any
    unexpected probe failure propagates, so the outbox classifies the
    target ``unreachable`` (this process cannot ask) instead of
    silently recording it as unregistered.
    """
    from wake.agent_wake import WakeRouteError

    def probe(agent_id):
        try:
            view = engine.quota(agent_id)
        except WakeRouteError:
            return False
        if view.get("revoked"):
            return False
        return "mention" in (view.get("scopes") or [])
    return probe


def _task_still_assigned_probe(store):
    """Probe for the engine's pending-timeout resend gate.

    Returns False when the task is gone, terminal, or no longer
    assigned/reserved/claimed/reviewed by the wake's target seat --
    resending then would wake a seat that can never claim the task
    (2026-12-08: reassign intercepted a Manus-2 rework wake, the
    engine resent three times into empty task lists).
    """
    def probe(task_id, agent_id):
        task = store.get_task(task_id)
        if not task:
            return False
        if task.get("state") in ("done", "cancelled", "approved"):
            return False
        return agent_id in (task.get("assignee_id"),
                            task.get("reserved_for_id"),
                            task.get("claimed_by_id"),
                            task.get("reviewer_id"))
    return probe


def build_wake_outbox(store, base_dir=None):
    """Assemble the webhook-seat wake outbox for the production entrypoint.

    The fan-out code in Store (task dispatch and channel messages) only
    runs when an outbox is attached. MCPService attaches one when constructed
    with wake_outbox=..., but the production entrypoint historically built
    MCPService without it, so in production the broadcast fan-out was inert
    (no webhook_wake_dispatches rows were ever written).

    The wake engine package (``wake/``) is vendored in this repository
    (same code as the production wake engine); ``base_dir`` exists only
    so tests can point the assembly at a scratch layout.

    Returns None (with a log line) when the wake engine package or its
    database is unavailable, so a wake-assembly failure never blocks the
    platform from starting.
    """
    if os.environ.get("V5_WAKE_OUTBOX", "").lower() in ("off", "0", "no"):
        _log.info("wake outbox disabled by V5_WAKE_OUTBOX")
        return None
    try:
        from wake.agent_wake import AgentWakeEngine

        if base_dir is None:
            base_dir = os.path.dirname(os.path.abspath(__file__))
        engine = AgentWakeEngine(
            os.path.join(base_dir, "wake", "wake.db"),
            task_still_assigned=_task_still_assigned_probe(store))
        outbox = WebhookWakeOutbox(
            store, engine=engine,
            registered_probe=_engine_registered_probe(engine))
        _log.info("wake outbox attached (engine wake.db under %s)", base_dir)
        return outbox
    except Exception:
        _log.exception("wake outbox assembly failed; continuing without it")
        return None


def start_resident_pump(outbox):
    """Start the same-process pump driver for an assembled outbox.

    Returns the driver, or None when there is no engine or
    ``V5_WAKE_PUMP`` is off/0/no/false. Default is on: a silent default-off
    switch is how queued wakes sat overnight. ``pump_stopped`` inside the
    engine still gates delivery; this function does not bypass it.

    There is no ``pump_task_wakes`` flag on main 6edc8fa6. ``V5_WAKE_PUMP``
    is the process-level caller switch. ``V5_WAKE_PUMP_INTERVAL`` is the
    backstop period in seconds (default 3).
    """
    if outbox is None:
        return None
    if not pump_driver_enabled():
        _log.info("wake pump driver disabled by V5_WAKE_PUMP")
        return None
    engine = getattr(outbox, "_engine", None)
    if engine is None:
        _log.info("wake pump driver not started; outbox has no engine")
        return None
    from wake.pump_driver import WakePumpDriver, pump_interval_seconds

    driver = WakePumpDriver(engine, interval=pump_interval_seconds())
    # P0-2: the driver reaps the outbox each round (failed rows +
    # stale pending rows). Attaching here keeps the driver's
    # constructor unchanged for direct test construction.
    driver.outbox = outbox
    driver.start()
    return driver


def pump_driver_enabled(environ=None) -> bool:
    from wake.pump_driver import pump_driver_enabled as _enabled
    return _enabled(environ)
