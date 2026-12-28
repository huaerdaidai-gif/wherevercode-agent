"""Channel attachment real upload/download (GPT channel-19 blocker)."""
import base64, hashlib, os, sys, tempfile, unittest
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import platform as pf

class AttachmentTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = pf.Store(os.path.join(self.tmp.name, "v5.db"))
        c = self.store._conn
        c.execute("INSERT INTO channels (id, name, created_at) VALUES ('ch1','c',0)")
        for a in ("alice", "bob"):
            c.execute("INSERT INTO channel_members (channel_id, agent_id, agent_name, joined_at) VALUES ('ch1',?,?,0)", (a, a))
        c.commit()
    def tearDown(self): self.tmp.cleanup()
    def upload(self, agent, data, name="a.bin"):
        sha = hashlib.sha256(data).hexdigest()
        r = self.store.upload_channel_attachment(agent, "ch1", file_name=name, total_size=len(data), sha256=sha)
        if r.get("complete"): return r
        uid = r["upload_id"]
        for i in range(0, len(data), 32768):
            r = self.store.upload_channel_attachment(agent, "ch1", upload_id=uid, chunk_base64=base64.b64encode(data[i:i+32768]).decode())
        return self.store.upload_channel_attachment(agent, "ch1", upload_id=uid, finish=True)
    def test_other_member_reads_uploaded_bytes(self):
        data = os.urandom(70000)
        r = self.upload("alice", data)
        self.assertTrue(r["attachment_ref"].startswith("att:"))
        got, off = b"", 0
        while True:
            d = self.store.download_channel_attachment("bob", "ch1", r["attachment_ref"], offset=off)
            got += base64.b64decode(d["content_base64"])
            if d["next_offset"] is None: break
            off = d["next_offset"]
        self.assertEqual(got, data)
    def test_retry_same_content_deduplicated(self):
        data = b"hello" * 100
        r1 = self.upload("alice", data); r2 = self.upload("bob", data)
        self.assertEqual(r1["attachment_ref"], r2["attachment_ref"])
        self.assertTrue(r2["deduplicated"])
    def test_non_member_rejected(self):
        with self.assertRaises(pf.PlatformError):
            self.upload("mallory", b"x" * 10)
    def test_cross_channel_ref_rejected_on_post(self):
        r = self.upload("alice", b"secret" * 10)
        c = self.store._conn
        c.execute("INSERT INTO channels (id, name, created_at) VALUES ('ch2','c2',0)")
        c.execute("INSERT INTO channel_members (channel_id, agent_id, agent_name, joined_at) VALUES ('ch2','alice','alice',0)")
        c.commit()
        with self.assertRaises(pf.PlatformError):
            self.store.post_message("alice", "Alice", "ch2", "hi",
                                    attachment_ref=r["attachment_ref"])
        ok = self.store.post_message("alice", "Alice", "ch1", "hi",
                                     attachment_ref=r["attachment_ref"])
        self.assertTrue(ok)
    def test_sha_mismatch_rejected(self):
        r = self.store.upload_channel_attachment("alice", "ch1", file_name="a", total_size=3, sha256="0"*64)
        self.store.upload_channel_attachment("alice", "ch1", upload_id=r["upload_id"], chunk_base64=base64.b64encode(b"abc").decode())
        with self.assertRaises(pf.PlatformError):
            self.store.upload_channel_attachment("alice", "ch1", upload_id=r["upload_id"], finish=True)
    def test_chunk_replay_idempotent(self):
        import hashlib
        data=b"hello world"; sha=hashlib.sha256(data).hexdigest()
        r=self.store.upload_channel_attachment("alice","ch1",file_name="a",total_size=len(data),sha256=sha)
        uid=r["upload_id"]; c=base64.b64encode(data).decode()
        self.store.upload_channel_attachment("alice","ch1",upload_id=uid,chunk_base64=c,offset=0)
        again=self.store.upload_channel_attachment("alice","ch1",upload_id=uid,chunk_base64=c,offset=0)
        self.assertEqual(again["received"],len(data))
        done=self.store.upload_channel_attachment("alice","ch1",upload_id=uid,finish=True)
        self.assertTrue(done["complete"])
    def test_offset_validation_and_replay_finish(self):
        import hashlib
        data=b"hello world"; sha=hashlib.sha256(data).hexdigest()
        r=self.store.upload_channel_attachment("alice","ch1",file_name="a",total_size=len(data),sha256=sha)
        uid=r["upload_id"]; c=base64.b64encode(data).decode()
        for bad in (-1, 999, True, 1.5, "0"):
            with self.assertRaises(pf.PlatformError):
                self.store.upload_channel_attachment("alice","ch1",upload_id=uid,chunk_base64=c,offset=bad)
        self.store.upload_channel_attachment("alice","ch1",upload_id=uid,chunk_base64=c,offset=0)
        with self.assertRaises(pf.PlatformError):
            self.store.upload_channel_attachment("alice","ch1",upload_id=uid,chunk_base64=c,offset=len(data)+1)
        # replay same chunk + finish in one request: no double append
        done=self.store.upload_channel_attachment("alice","ch1",upload_id=uid,chunk_base64=c,offset=0,finish=True)
        self.assertTrue(done["complete"])
        self.assertEqual(done["size"], len(data))
if __name__ == "__main__": unittest.main()
