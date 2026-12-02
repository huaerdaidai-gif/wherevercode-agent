import unittest
from awm.mcp_wake_reconcile import reconcile
class ReconcileTests(unittest.TestCase):
    def test_transport_not_completion(self):
        a=dict(message_id='m',actor='a',seat='s',channel='c')
        e=dict(kind='mention',source_ref='msg:m',source_agent_id='a',target_agent_id='s',payload=dict(channel_id='c',message_id='m'),state='transport_accepted',http_status=202)
        self.assertEqual(reconcile(a,e),'transport_accepted')
        self.assertEqual(reconcile(a,e,True),'platform_execution_verified')
        self.assertEqual(reconcile(a,dict(e,target_agent_id='other'),True),'evidence_mismatch')
        self.assertEqual(reconcile(a,dict(e,state='completed',execution_complete=True)),'engine_completion_reported')
        self.assertEqual(reconcile(a,dict(e,state='unknown')),'reconcile_only')
