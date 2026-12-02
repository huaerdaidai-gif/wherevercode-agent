import unittest
from awm.mcp_wake_adapter import enqueue_existing_mention

class Engine:
    def __init__(self): self.calls=[]
    def ingest_structured_mention(self,**kw):
        self.calls.append(kw)
        return dict(accepted=True,event_id='e',target_agent_id=kw['target_agent_id'],duplicate=len(self.calls)>1)

class AdapterTests(unittest.TestCase):
    def test_receipt_not_execution(self):
        e=Engine(); m=dict(id='m',channel_id='c',agent_id='a',mentions=['b'])
        for duplicate in (False,True):
            r=enqueue_existing_mention(e,m,'b',lambda *a:True)
            self.assertEqual(r['duplicate'],duplicate)
            self.assertFalse(r['execution_verified'])
        self.assertEqual(e.calls[0],e.calls[1])
    def test_denied(self):
        e=Engine(); m=dict(id='m',channel_id='c',agent_id='a',mentions=['b'])
        with self.assertRaises(PermissionError): enqueue_existing_mention(e,m,'b',lambda *a:False)
        with self.assertRaises(PermissionError): enqueue_existing_mention(e,dict(m,mentions=[]),'b',lambda *a:True)
        self.assertEqual(e.calls,[])
