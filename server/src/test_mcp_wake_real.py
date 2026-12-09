import hashlib
import importlib.util
import os
import tempfile
import unittest
from pathlib import Path
from awm.mcp_wake_adapter import enqueue_existing_mention

@unittest.skipUnless(os.environ.get('WC_WAKE_SOURCE'), 'external pinned engine required')
class RealWakeTests(unittest.TestCase):
    def test_real_engine_dedup(self):
        path=Path(os.environ['WC_WAKE_SOURCE'])
        self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(),'97da98a6044deafc5495c37976fa95f1a8389709abbe55fb00416f142aeb2db1')
        spec=importlib.util.spec_from_file_location('pinned_wake',path)
        module=importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with tempfile.TemporaryDirectory() as d:
            engine=module.AgentWakeEngine(str(Path(d)/'isolated.db'))
            try:
                engine.register_agent('test-seat',webhook_url='https://localhost:8443/wake',secret='isolated-test-secret-12345')
                m=dict(id='test-msg',channel_id='test-channel',agent_id='test-sender',mentions=['test-seat'])
                with self.assertRaises(PermissionError):
                    enqueue_existing_mention(engine,m,'test-seat',lambda *args:False)
                a=enqueue_existing_mention(engine,m,'test-seat',lambda *args:True)
                b=enqueue_existing_mention(engine,m,'test-seat',lambda *args:True)
                self.assertEqual(a['state'],'enqueued')
                self.assertFalse(a['duplicate'])
                self.assertEqual(a['event_id'],b['event_id'])
                self.assertTrue(b['duplicate'])
                self.assertFalse(b['execution_verified'])
            finally:
                engine._conn.close()

    def test_quota_revoke_timeout(self):
        path=Path(os.environ['WC_WAKE_SOURCE'])
        self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(),'97da98a6044deafc5495c37976fa95f1a8389709abbe55fb00416f142aeb2db1')
        spec=importlib.util.spec_from_file_location('pinned_wake',path)
        module=importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
        class Transport:
            calls=0
            def send(self,*args):
                self.calls+=1
                return {'http_status':202}
        with tempfile.TemporaryDirectory() as d:
            transport=Transport()
            engine=module.AgentWakeEngine(str(Path(d)/'isolated.db'),transport=transport)
            try:
                engine.register_agent('seat',webhook_url='https://localhost:8443/wake',secret='isolated-test-secret-12345',max_calls=1)
                def add(i):
                    return enqueue_existing_mention(engine,dict(id=i,channel_id='c',agent_id='a',mentions=['seat']),'seat',lambda *a:True)
                first=add('m1')
                result=engine.pump()[0]
                self.assertEqual(result['state'],'transport_accepted')
                self.assertFalse(result['execution_complete'])
                self.assertEqual(engine.quota('seat')['calls_started'],1)
                self.assertEqual(add('m2')['state'],'enqueued')
                self.assertIn(first['event_id'],engine.sweep(now=9999999999)['unknown'])
                self.assertEqual(engine.pump(),[])
                engine.revoke('seat')
                self.assertEqual(add('m3')['state'],'not_confirmed')
                self.assertEqual(engine.pump(),[])
                self.assertEqual(transport.calls,1)
            finally:
                engine._conn.close()
