import unittest
from awm.mcp_recovery import probe_readonly, mutation_recovery

class RecoveryTests(unittest.TestCase):
    def test_fallback(self):
        def fail(): raise TimeoutError('secret')
        r = probe_readonly([fail, lambda: 42])
        self.assertEqual((r.state,r.attempts,r.value,r.errors),('observed',2,42,('TimeoutError',)))
    def test_bound(self):
        calls=[]
        def fail():
            calls.append(1)
            raise ConnectionError()
        self.assertEqual(probe_readonly([fail]*5).state,'blocked')
        self.assertEqual(len(calls),3)
    def test_permission(self):
        def denied(): raise PermissionError()
        with self.assertRaises(PermissionError): probe_readonly([denied, lambda: 1])
    def test_unknown_mutation(self):
        for r in (None,'timeout','unknown','transport_accepted'):
            self.assertEqual(mutation_recovery(r),'reconcile_only')
        self.assertEqual(mutation_recovery('confirmed_not_applied'),'reauthorize')
        self.assertEqual(mutation_recovery('confirmed_applied'),'complete')
