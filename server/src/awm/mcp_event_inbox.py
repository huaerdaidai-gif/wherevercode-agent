"""Durable deduplicated supervision inbox; no external side effects."""
import json
import sqlite3

class EventInbox:
    def __init__(self, path):
        self.db = sqlite3.connect(path, timeout=5)
        self.db.execute('CREATE TABLE IF NOT EXISTS mcp_event_inbox (project TEXT NOT NULL, seq INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(project,seq))')
        self.db.commit()

    def close(self):
        self.db.close()

    def consume(self, project, event):
        if not isinstance(project,str) or not project.strip() or not isinstance(event,dict):
            raise ValueError('invalid event scope')
        seq = event.get('seq')
        if type(seq) is not int or not 0 < seq <= 2**63-1:
            raise ValueError('invalid event sequence')
        payload = json.dumps(event,sort_keys=True,separators=(',',':'),allow_nan=False)
        with self.db:
            self.db.execute('INSERT OR IGNORE INTO mcp_event_inbox VALUES (?,?,?)',(project,seq,payload))
            stored = self.db.execute('SELECT payload FROM mcp_event_inbox WHERE project=? AND seq=?',(project,seq)).fetchone()[0]
            if stored != payload:
                raise ValueError('event identity conflict')

    def read(self, project, after=0, limit=100):
        if not isinstance(project,str) or not project.strip() or type(after) is not int or not 0 <= after <= 2**63-1 or type(limit) is not int or not 1 <= limit <= 200:
            raise ValueError('invalid inbox query')
        return [json.loads(row[0]) for row in self.db.execute('SELECT payload FROM mcp_event_inbox WHERE project=? AND seq>? ORDER BY seq LIMIT ?',(project,after,limit))]
