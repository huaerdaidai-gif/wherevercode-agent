"""Optional runtime assembly for the WhereverCode-to-Manus wake adapter.

Kept outside platform.py so the platform Store/MCP core does not import
the wake engine or vendor-specific adapter. The caller controls the wake DB
path and whether a separate engine pump is allowed to deliver.
"""

from agent_wake import AgentWakeEngine
from wake_adapters.manus_bridge import PlatformManusTaskWakeBridge


def build_runtime(db_path, store):
    engine = AgentWakeEngine(db_path)
    return engine, PlatformManusTaskWakeBridge(store, engine)
