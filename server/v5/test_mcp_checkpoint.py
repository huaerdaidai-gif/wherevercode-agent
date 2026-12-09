import tempfile
import unittest
from pathlib import Path
from awm.mcp_checkpoint import Checkpoints

class CheckpointTests(unittest.TestCase):
    def test_restart_and_stale_writer(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d)/'state.db'
            a, b = Checkpoints(path), Checkpoints(path)
            try:
                self.assertTrue(a.advance('project-a','events',0,12))
                self.assertFalse(b.advance('project-a','events',0,15))
                self.assertEqual(b.read('project-a','events'),12)
                self.assertEqual(b.read('project-b','events'),0)
                self.assertEqual(b.read('project-a','other'),0)
            finally:
                a.close(); b.close()
            c = Checkpoints(path)
            try: self.assertEqual(c.read('project-a','events'),12)
            finally: c.close()
    def test_invalid(self):
        a = Checkpoints(':memory:')
        try:
            for expected, delivered in [(1,0),(False,1),(0,2**63),(0,-1)]:
                with self.assertRaises(ValueError): a.advance('p','s',expected,delivered)
            with self.assertRaises(ValueError): a.read('', 's')
        finally: a.close()
