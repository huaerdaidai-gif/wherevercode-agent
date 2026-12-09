import unittest,time,tempfile,os
from awm.mcp_wake_authorization import WakeAuthorizations
class WakeAuthorizationTests(unittest.TestCase):
    def test_scope_and_single_use(self):
        with tempfile.TemporaryDirectory() as d:
            a=WakeAuthorizations(os.path.join(d,'a.db'))
            args=('r','actor','project','channel','seat','msg')
            a.record_owner_approval(*args,time.time()+60)
            for i in range(6):
                wrong=list(args); wrong[i]='other'
                self.assertFalse(a.consume(*wrong))
            self.assertTrue(a.consume(*args)); self.assertFalse(a.consume(*args)); a.close()
    def test_revoke(self):
        a=WakeAuthorizations(':memory:'); args=('r','a','p','c','s','m')
        a.record_owner_approval(*args,time.time()+60)
        self.assertTrue(a.revoke('r')); self.assertFalse(a.consume(*args)); a.close()
    def test_expiry_and_restart(self):
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as d:
            path=os.path.join(d,'a.db'); args=('r','a','p','c','s','m')
            a=WakeAuthorizations(path)
            with patch('awm.mcp_wake_authorization.time.time',return_value=100):
                a.record_owner_approval(*args,110)
            a.close(); a=WakeAuthorizations(path)
            with patch('awm.mcp_wake_authorization.time.time',return_value=110):
                self.assertFalse(a.consume(*args))
            a.close()
    def test_concurrent_consumption(self):
        from concurrent.futures import ThreadPoolExecutor
        from threading import Barrier
        with tempfile.TemporaryDirectory() as d:
            path=os.path.join(d,'a.db'); args=('r','a','p','c','s','m')
            a=WakeAuthorizations(path); a.record_owner_approval(*args,time.time()+60); a.close()
            barrier=Barrier(2)
            def consume():
                b=WakeAuthorizations(path)
                try:
                    barrier.wait(timeout=5); return b.consume(*args)
                finally: b.close()
            with ThreadPoolExecutor(2) as pool:
                self.assertEqual(sorted(pool.map(lambda _:consume(),range(2))),[False,True])
            a=WakeAuthorizations(path); self.assertFalse(a.consume(*args)); a.close()
    def test_consumed_reconciliation_survives_restart(self):
        with tempfile.TemporaryDirectory() as d:
            path=os.path.join(d,'a.db'); args=('r','a','p','c','s','m')
            a=WakeAuthorizations(path); a.record_owner_approval(*args,time.time()+60)
            self.assertEqual(a.pending_reconciliation(),[])
            self.assertTrue(a.consume(*args)); a.close()
            a=WakeAuthorizations(path)
            self.assertEqual(a.pending_reconciliation(),[dict(zip(('request_id','actor','project','channel','seat','message_id'),args))])
            self.assertFalse(a.consume(*args)); a.close()
