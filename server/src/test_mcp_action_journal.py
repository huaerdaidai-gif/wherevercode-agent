import tempfile
import time
import unittest
from pathlib import Path
from awm.mcp_action_journal import ActionJournal

class JournalTests(unittest.TestCase):
    def test_restart_unknown(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d)/'a.db'; a=ActionJournal(p)
            self.assertTrue(a.reserve('id','p','seat','ref',time.time()+60))
            self.assertTrue(a.begin('id')); a.close()
            a=ActionJournal(p)
            try:
                self.assertEqual(a.state('id'),'unknown')
                self.assertFalse(a.begin('id'))
                self.assertFalse(a.reserve('id','p','seat','ref',time.time()+60))
                self.assertTrue(a.receipt('id','confirmed_applied'))
                self.assertFalse(a.receipt('id','confirmed_not_applied'))
            finally: a.close()
    def test_expired(self):
        a=ActionJournal(':memory:')
        try:
            with self.assertRaises(ValueError): a.reserve('id','p','s','ref',time.time()-1)
            self.assertFalse(a.begin('missing'))
        finally: a.close()
