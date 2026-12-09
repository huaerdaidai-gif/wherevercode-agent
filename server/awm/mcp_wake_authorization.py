"""Server-side storage primitive; issuance must be gated by authenticated owner."""
import sqlite3
import time

class WakeAuthorizations:
    def __init__(self,path):
        self.db=sqlite3.connect(path,timeout=5)
        self.db.execute('CREATE TABLE IF NOT EXISTS wake_authorizations (request_id TEXT PRIMARY KEY, actor TEXT NOT NULL, project TEXT NOT NULL, channel TEXT NOT NULL, seat TEXT NOT NULL, message_id TEXT NOT NULL, expires REAL NOT NULL, state TEXT NOT NULL)')
        self.db.commit()
    def close(self): self.db.close()
    def record_owner_approval(self,request_id,actor,project,channel,seat,message_id,expires):
        values=(request_id,actor,project,channel,seat,message_id)
        now=time.time()
        if any(not isinstance(v,str) or not v.strip() for v in values) or type(expires) not in (int,float) or not now<expires<=now+600:
            raise ValueError('invalid approval')
        with self.db:
            self.db.execute('INSERT INTO wake_authorizations VALUES (?,?,?,?,?,?,?,?)',(*values,expires,'approved'))
    def revoke(self,request_id):
        with self.db:
            return self.db.execute("UPDATE wake_authorizations SET state='revoked' WHERE request_id=? AND state='approved'",(request_id,)).rowcount==1
    def consume(self,request_id,actor,project,channel,seat,message_id):
        with self.db:
            return self.db.execute("UPDATE wake_authorizations SET state='consumed' WHERE request_id=? AND actor=? AND project=? AND channel=? AND seat=? AND message_id=? AND expires>? AND state='approved'",(request_id,actor,project,channel,seat,message_id,time.time())).rowcount==1
    def pending_reconciliation(self):
        """Consumed approvals are not proof of delivery; return for read-only reconciliation."""
        rows=self.db.execute("SELECT request_id,actor,project,channel,seat,message_id FROM wake_authorizations WHERE state='consumed' ORDER BY request_id").fetchall()
        return [dict(zip(('request_id','actor','project','channel','seat','message_id'),row)) for row in rows]
