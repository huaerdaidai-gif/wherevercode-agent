import unittest,time
from awm.mcp_wake_dispatch import dispatch_approved
from awm.mcp_wake_authorization import WakeAuthorizations
class DispatchTests(unittest.TestCase):
    def test_consumed_on_uncertain_failure(self):
        class Engine:
            calls=0
            def ingest_structured_mention(self,**kw):
                self.calls+=1
                raise TimeoutError()
        a=WakeAuthorizations(':memory:'); self.addCleanup(a.close)
        a.record_owner_approval('r','a','p','c','s','m',time.time()+60)
        e=Engine(); m=dict(id='m',channel_id='c',agent_id='a',mentions=['s'])
        with self.assertRaises(PermissionError): dispatch_approved(e,a,'r','other','p',m,'s')
        self.assertEqual(dispatch_approved(e,a,'r','a','p',m,'s')['state'],'reconcile_only')
        with self.assertRaises(PermissionError): dispatch_approved(e,a,'r','a','p',m,'s')
        self.assertEqual(e.calls,1)
