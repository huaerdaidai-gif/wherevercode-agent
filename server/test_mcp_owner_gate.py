import unittest,time
from awm.mcp_owner_gate import issue_wake_approval
from awm.mcp_wake_authorization import WakeAuthorizations
class OwnerGateTests(unittest.TestCase):
    def test_owner_only(self):
        class Store:
            def authenticate(self,token,audience): return dict(id='o',enabled=True,scopes=['owner'] if token=='owner' else ['coordinator'])
        a=WakeAuthorizations(':memory:'); self.addCleanup(a.close)
        def issue(token,scope): return issue_wake_approval(Store(),a,token,'aud','r','a','p','c','s','m',time.time()+60,lambda *args:scope)
        self.assertRaises(PermissionError,issue,'coord',True)
        self.assertRaises(PermissionError,issue,'owner',False)
        self.assertEqual(issue('owner',True)['issued_by'],'o')
        self.assertTrue(a.consume('r','a','p','c','s','m'))
