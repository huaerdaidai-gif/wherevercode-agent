import tempfile
from test_coordinator_rework import Base
from awm.mcp_run import run_cycle
from awm.mcp_event_inbox import EventInbox
from pathlib import Path

class TestMcpServerIntegration(Base):
    def test_real_server_acl_and_resume(self):
        self.grant(channel=self.chan_a)
        hidden=self.owner_task(channel=self.chan_b,agent=self.bdev_id)
        visible=self.owner_task(channel=self.chan_a)
        def transport(name,args):
            err,page=self.call(self.coord,name,args)
            self.assertFalse(err,self.msg(page))
            return page
        with tempfile.TemporaryDirectory() as d:
            first=run_cycle('proj-x',d,[transport])
            self.assertGreater(first['events'],0)
            second=run_cycle('proj-x',d,[transport])
            self.assertEqual(second['events'],0)
            inbox=EventInbox(Path(d)/'events.db')
            try:
                ids={e['task_id'] for e in inbox.read('proj-x')}
                self.assertIn(visible,ids)
                self.assertNotIn(hidden,ids)
            finally: inbox.close()
            with self.assertRaises(PermissionError): run_cycle('ungranted',d,[transport])

    def test_loop_restart_real_server(self):
        from threading import Event
        from awm.mcp_loop import supervise_loop
        self.grant(channel=self.chan_a)
        first=self.owner_task(channel=self.chan_a)
        def transport(name,args):
            err,page=self.call(self.coord,name,args)
            self.assertFalse(err,self.msg(page)); return page
        with tempfile.TemporaryDirectory() as d:
            def cycle():
                stop=Event(); reports=[]
                def report(result):
                    reports.append(result); stop.set()
                self.assertEqual(supervise_loop('proj-x',d,[transport],stop,report),'stopped')
                return reports[0]
            a=cycle(); self.assertGreater(a['events'],0)
            b=cycle(); self.assertEqual(b['events'],0); self.assertEqual(a['cursor'],b['cursor'])
            second=self.owner_task(channel=self.chan_a)
            c=cycle(); self.assertGreater(c['cursor'],b['cursor'])
            inbox=EventInbox(Path(d)/'events.db')
            try:
                events=inbox.read('proj-x'); self.assertEqual(len(events),len({e['seq'] for e in events})); self.assertTrue({first,second}<={e['task_id'] for e in events})
            finally: inbox.close()

    def test_real_owner_authentication_gate(self):
        import time
        from awm.mcp_owner_gate import issue_wake_approval
        from awm.mcp_wake_authorization import WakeAuthorizations
        from platform import PlatformError
        a=WakeAuthorizations(':memory:'); self.addCleanup(a.close)
        def issue(token,scope=True):
            return issue_wake_approval(self.store,a,token,None,'r',self.coord_id,'proj-x',self.chan_a,self.dev_id,'m',time.time()+60,lambda *args:scope)
        for token in (self.coord,self.dev):
            with self.assertRaises(PermissionError): issue(token)
        with self.assertRaises(PlatformError): issue('invalid-token')
        with self.assertRaises(PermissionError): issue(self.owner,False)
        self.assertEqual(issue(self.owner)['issued_by'],self.owner_id)
        self.assertTrue(a.consume('r',self.coord_id,'proj-x',self.chan_a,self.dev_id,'m'))

    def test_real_wake_scope(self):
        from awm.mcp_scope import verify_scope
        self.grant(channel=self.chan_a)
        err,_=self.call(self.owner,'agent_channel_add_member',dict(channel_id=self.chan_a,agent_id=self.coord_id)); self.assertFalse(err)
        err,msg=self.call(self.coord,'agent_channel_post',dict(channel_id=self.chan_a,text='test',mentions=[self.dev_id])); self.assertFalse(err,self.msg(msg))
        args=(self.coord_id,'proj-x',self.chan_a,self.dev_id,msg['id'])
        self.assertTrue(verify_scope(self.store,*args))
        self.assertFalse(verify_scope(self.store,self.coord_id,'other',self.chan_a,self.dev_id,msg['id']))
        self.assertFalse(verify_scope(self.store,self.coord_id,'proj-x',self.chan_a,self.rev_id,msg['id']))
        self.store.revoke_coordinator(self.coord_id,'proj-x',self.chan_a)
        self.assertFalse(verify_scope(self.store,*args))

    def test_service_rechecks_revocation(self):
        import time
        from awm.mcp_wake_service import issue,dispatch
        from awm.mcp_wake_authorization import WakeAuthorizations
        self.grant(channel=self.chan_a)
        self.call(self.owner,'agent_channel_add_member',dict(channel_id=self.chan_a,agent_id=self.coord_id))
        err,msg=self.call(self.coord,'agent_channel_post',dict(channel_id=self.chan_a,text='test',mentions=[self.dev_id])); self.assertFalse(err)
        a=WakeAuthorizations(':memory:'); self.addCleanup(a.close)
        issue(self.store,a,self.owner,None,'r',self.coord_id,'proj-x',self.chan_a,self.dev_id,msg['id'],time.time()+60)
        self.store.revoke_coordinator(self.coord_id,'proj-x',self.chan_a)
        with self.assertRaises(PermissionError): dispatch(self.store,a,None,self.coord,None,'r','proj-x',self.chan_a,self.dev_id,msg['id'])
        self.assertEqual(a.pending_reconciliation(),[])

    def test_transaction_intent_dedup_and_revocation(self):
        from awm.mcp_wake_intent import commit_intent
        self.grant(channel=self.chan_a)
        self.call(self.owner,'agent_channel_add_member',dict(channel_id=self.chan_a,agent_id=self.coord_id))
        err,msg=self.call(self.coord,'agent_channel_post',dict(channel_id=self.chan_a,text='test',mentions=[self.dev_id])); self.assertFalse(err)
        args=(self.coord_id,'proj-x',self.chan_a,self.dev_id,msg['id'])
        self.assertTrue(commit_intent(self.store,'r',*args))
        self.assertFalse(commit_intent(self.store,'r2',*args))
        self.store.revoke_coordinator(self.coord_id,'proj-x',self.chan_a)
        with self.assertRaises(PermissionError): commit_intent(self.store,'r3',*args)
        self.assertEqual(self.store._conn.execute('SELECT count(*) FROM mcp_wake_intents').fetchone()[0],1)
