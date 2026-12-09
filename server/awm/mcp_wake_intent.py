"""Platform transaction boundary for durable wake intent; never sends network traffic."""
from .mcp_scope import verify_scope

def commit_intent(store, request_id, actor, project, channel, seat, message_id):
    store._begin_atomic()
    ok=False
    try:
        store._conn.execute('CREATE TABLE IF NOT EXISTS mcp_wake_intents (request_id TEXT PRIMARY KEY, actor TEXT NOT NULL, project TEXT NOT NULL, channel TEXT NOT NULL, seat TEXT NOT NULL, message_id TEXT NOT NULL, state TEXT NOT NULL, UNIQUE(channel,message_id,seat))')
        if not verify_scope(store,actor,project,channel,seat,message_id):
            raise PermissionError('scope revoked or invalid')
        cur=store._conn.execute('INSERT OR IGNORE INTO mcp_wake_intents VALUES (?,?,?,?,?,?,?)',(request_id,actor,project,channel,seat,message_id,'pending_reconciliation'))
        ok=True
        return cur.rowcount==1
    finally:
        store._end_atomic(ok=ok)
