import unittest
from awm.mcp_wake_gate import wake_preflight

class WakeGateTests(unittest.TestCase):
    def test_complete(self):
        data=dict.fromkeys(('offline_verified','tasks_clear','claims_clear','wake_clear','scope_verified','quota_verified'),True)
        self.assertTrue(wake_preflight(data)['eligible_for_authorization'])
        self.assertFalse(wake_preflight(data)['executed'])
        for key in data:
            for value in (False,None,1):
                self.assertFalse(wake_preflight(dict(data,**{key:value}))['eligible_for_authorization'])
    def test_missing(self):
        self.assertEqual(len(wake_preflight({})['blockers']),6)
