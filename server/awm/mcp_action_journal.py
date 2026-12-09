"""Durable action reservation and receipt journal, not an authorization issuer."""
import sqlite3
import time

class ActionJournal:
    def __init__(self,path):
        self.db=sqlite3.connect(path,timeout=5)
        self.db.execute('CREATE TABLE IF NOT EXISTS mcp_actions (action_id TEXT PRIMARY KEY, project TEXT NOT NULL, seat TEXT NOT NULL, approval_ref TEXT NOT NULL, expires REAL NOT NULL, state TEXT NOT NULL, created REAL NOT NULL)')
        self.db.commit()
    def close(self): self.db.close()
    def reserve(self,action_id,project,seat,approval_ref,expires):
        now=time.time()
        if any(not isinstance(v,str) or not v.strip() for v in (action_id,project,seat,approval_ref)) or type(expires) not in (int,float) or not now < expires <= now+600:
            raise ValueError('invalid reservation')
        with self.db:
            cur=self.db.execute('INSERT OR IGNORE INTO mcp_actions VALUES (?,?,?,?,?,?,?)',(action_id,project,seat,approval_ref,expires,'reserved',now))
            return cur.rowcount==1
    def begin(self,action_id):
        with self.db:
            return self.db.execute("UPDATE mcp_actions SET state='unknown' WHERE action_id=? AND state='reserved' AND expires>?",(action_id,time.time())).rowcount==1
    def receipt(self,action_id,state):
        if state not in ('confirmed_applied','confirmed_not_applied'): raise ValueError('invalid receipt')
        with self.db:
            return self.db.execute("UPDATE mcp_actions SET state=? WHERE action_id=? AND state='unknown'",(state,action_id)).rowcount==1
    def state(self,action_id):
        row=self.db.execute('SELECT state FROM mcp_actions WHERE action_id=?',(action_id,)).fetchone()
        return row[0] if row else None
