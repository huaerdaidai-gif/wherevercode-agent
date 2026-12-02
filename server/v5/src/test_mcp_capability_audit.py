import unittest
from awm.mcp_capability_audit import audit_tools, GROUPS

class CapabilityAuditTests(unittest.TestCase):
    def test_empty(self):
        self.assertEqual(audit_tools({'tools': []})['queue']['missing'], list(GROUPS['queue']))
    def test_complete_not_authorized(self):
        names = sorted(set(sum(GROUPS.values(), ())))
        result = audit_tools({'tools': [{'name': n} for n in names]})
        self.assertTrue(all(not g['missing'] and not g['authorization_verified'] for g in result.values()))
    def test_invalid(self):
        for value in (None, {}, {'tools': [], 'nextCursor': 'x'}, {'tools': [{'name': 'x'}, {'name': 'x'}]}, {'tools': [{'name': 1}]}):
            with self.subTest(value=value), self.assertRaises(ValueError):
                audit_tools(value)
    def test_exact_names(self):
        self.assertNotIn('claim_task', audit_tools({'tools': [{'name': 'claim_task_extra'}]})['queue']['advertised'])
