import os
import tempfile
import unittest
import uuid

import platform as vp
import web_seat_sites


def token():
    return "v5_" + uuid.uuid4().hex + uuid.uuid4().hex[:11]


class UnifiedWebSeatTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = vp.Store(os.path.join(self.tmp.name, "v5.db"))
        self.store.create_agent("app", "App", "owner-cred",
                                ["agent", "owner"], [])
        self.channel = self.store.create_channel("app", "App", "WhereverCode", "open")

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def test_presets_are_not_a_cap_and_unverified_observe_only(self):
        for url, seat, provider in (
            ("https://claude.ai/new", "claude-web", "claude"),
            ("https://gemini.google.com/app", "gemini-web", "gemini"),
            ("https://chatgpt.com/", "gpt-web", "gpt"),
            ("https://www.meta.ai/", "meta-web", "meta"),
            ("https://grok.com/", "grok-web", "grok"),
            ("https://www.doubao.com/chat/", "doubao-web", "doubao"),
            ("https://chat.deepseek.com/", "deepseek-web", "deepseek"),
            ("https://www.qianwen.com/", "qwen-web", "qwen"),
            ("https://www.kimi.com/", "kimi-web", "kimi"),
        ):
            site = web_seat_sites.normalize_site({"entry_url": url})
            self.assertEqual(site["seat_id"], seat)
            self.assertEqual(site["provider_id"], provider)
            if provider != "claude":
                self.assertEqual(site["readiness"], "observe_only")
                self.assertEqual(
                    site["required_gates"],
                    ("login", "send", "extract", "completion"))
        meta = web_seat_sites.normalize_site(
            {"entry_url": "https://www.meta.ai/"})
        self.assertFalse(meta["connector_verified"])
        custom = web_seat_sites.normalize_site(
            {"name": "Mine", "entry_url": "https://example.com/chat"})
        self.assertEqual(custom["provider_id"], "custom")
        self.assertTrue(custom["seat_id"].startswith("web-example-com-"))

    def test_url_security_and_account_label_identity(self):
        for bad in ("javascript:alert(1)", "file:///etc/passwd",
                    "https://user:pass@example.com/chat",
                    "http://example.com/chat"):
            with self.assertRaises(web_seat_sites.WebSeatSiteError):
                web_seat_sites.normalize_site({"entry_url": bad})
        one = web_seat_sites.normalize_site({
            "entry_url": "https://gemini.google.com/app",
            "account_label": "免费号1"})
        two = web_seat_sites.normalize_site({
            "entry_url": "https://gemini.google.com/app",
            "account_label": "免费号2"})
        self.assertNotEqual(one["seat_id"], two["seat_id"])
        self.assertTrue(one["seat_id"].startswith("gemini-web-"))

    def test_upsert_same_account_same_seat_and_duty_profile(self):
        first = self.store.upsert_web_seat_site("app", {
            "entry_url": "https://gemini.google.com/app",
            "duty_role": "review"}, channel_ids=[self.channel["id"]])
        second = self.store.upsert_web_seat_site("app", {
            "entry_url": "https://gemini.google.com/app",
            "duty_role": "review"})
        self.assertEqual(first["seat_id"], "gemini-web")
        self.assertTrue(first["created_agent"])
        self.assertFalse(second["created_agent"])
        agent = self.store.get_agent("gemini-web")
        self.assertEqual(agent["roles"], "review")
        self.assertEqual(agent["tool_profile"], "worker_review")
        self.assertIn("gemini-web",
                      self.store.channel_member_ids(self.channel["id"]))

    def test_adopt_existing_requires_explicit_owner_confirmation(self):
        self.store.create_agent("gemini-web", "Gemini Web（MCP）", "cred",
                                ["agent"], ["dev", "review"])
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.upsert_web_seat_site("app", {
                "entry_url": "https://gemini.google.com/app"})
        self.assertEqual(ctx.exception.code, "web_seat_adopt_required")
        site = self.store.upsert_web_seat_site("app", {
            "entry_url": "https://gemini.google.com/app",
            "duty_role": "review"}, adopt_existing=True)
        self.assertEqual(site["seat_id"], "gemini-web")
        self.assertEqual(self.store.get_agent("gemini-web")["roles"], "review")

    def test_privileged_chatgpt_is_not_converged(self):
        self.store.create_agent("gpt-web", "GPT", "cred",
                                ["agent", "coordinator"], [])
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.upsert_web_seat_site("app", {
                "entry_url": "https://chatgpt.com/"}, adopt_existing=True)
        self.assertEqual(ctx.exception.code, "web_seat_privileged_seat")

    def test_merge_old_identity_canonicalizes_token_and_history(self):
        self.store.upsert_web_seat_site("app", {
            "entry_url": "https://gemini.google.com/app",
            "duty_role": "review"}, channel_ids=[self.channel["id"]])
        old_token = token()
        self.store.create_agent("web-custom-0bb600da", "Gemini（网页版）",
                                "old-cred", ["agent"], [])
        self.store.create_agent_token(
            "web-custom-0bb600da", "iPhone", old_token)
        self.store.add_channel_member(
            self.channel["id"], "web-custom-0bb600da")
        self.store.seat_register(
            "web-custom-0bb600da", "iphone-1", alias="iPhone",
            platform="ios", healthy=True, accepting=True)
        result = self.store.merge_web_seat_alias(
            "app", "web-custom-0bb600da", "gemini-web", "same account")
        self.assertTrue(result["ok"])
        authed = self.store.authenticate(old_token)
        self.assertEqual(authed["id"], "gemini-web")
        self.assertEqual(authed["alias_from"], "web-custom-0bb600da")
        self.assertEqual(
            self.store.resolve_seat_id("web-custom-0bb600da"), "gemini-web")
        instances = self.store.seat_instances("gemini-web")["instances"]
        self.assertEqual([i["instance_id"] for i in instances], ["iphone-1"])
        self.assertNotIn("web-custom-0bb600da",
                         self.store.channel_member_ids(self.channel["id"]))

    def test_duty_gate_standby_active_and_offline_no_failover(self):
        self.store.upsert_web_seat_site("app", {
            "entry_url": "https://gemini.google.com/app",
            "duty_role": "review"}, channel_ids=[self.channel["id"]])
        msg = self.store.post_message(
            "app", "App", self.channel["id"], "@Gemini（网页版） review")
        claim = self.store.claim_message(
            "gemini-web", self.channel["id"], msg["id"], instance="iphone-1")
        self.assertEqual(claim["state"], "standby")
        self.store.seat_register(
            "gemini-web", "iphone-1", alias="iPhone", platform="ios",
            healthy=True, accepting=True)
        self.store.seat_register(
            "gemini-web", "mac-1", alias="Mac", platform="mac",
            healthy=True, accepting=True)
        self.store.set_active_instance("gemini-web", "iphone-1", "app")
        standby = self.store.claim_message(
            "gemini-web", self.channel["id"], msg["id"], instance="mac-1")
        self.assertEqual(standby["state"], "standby")
        active = self.store.claim_message(
            "gemini-web", self.channel["id"], msg["id"], instance="iphone-1", origin=True)
        self.assertEqual(active["state"], "claimed")
        self.store.release_claim(
            "gemini-web", "Gemini", self.channel["id"], msg["id"],
            active["claim_version"], "not_submitted")
        self.store.seat_unregister("gemini-web", "iphone-1")
        offline = self.store.claim_message(
            "gemini-web", self.channel["id"], msg["id"], instance="iphone-1")
        self.assertEqual(offline["state"], "duty_offline")
        self.assertEqual(offline["semantics"], "no_automatic_failover")
        cleared = self.store.set_active_instance("gemini-web", "", "app")
        self.assertTrue(cleared["standby"])


    def test_global_preset_catalog_regions_and_levels(self):
        self.assertEqual(len(web_seat_sites.PRESETS), 26)
        regions = {p["region"] for p in web_seat_sites.PRESETS}
        self.assertTrue({"北美", "欧洲", "中东", "印度", "日本",
                         "中国", "全球"} <= regions)
        levels = {p["provider_id"]: p["verification_level"]
                  for p in web_seat_sites.PRESETS}
        for provider in ("claude", "gemini", "gpt"):
            self.assertEqual(levels[provider], "verified")
        for provider in ("mistral", "huggingchat", "deepseek", "doubao",
                         "qwen", "yuanbao", "kimi", "sakana"):
            self.assertEqual(levels[provider], "first_batch_unverified")
        self.assertTrue(all(
            level == "second_batch_unverified"
            for provider, level in levels.items()
            if level not in {"verified", "first_batch_unverified"}))
        self.assertNotIn("pi", levels)
        self.assertNotIn("cohere", levels)
        for url, seat in [
            ("https://copilot.microsoft.com/", "copilot-web"),
            ("https://chat.mistral.ai/", "mistral-web"),
            ("https://chat.sakana.ai/", "sakana-web"),
            ("https://yuanbao.tencent.com/", "yuanbao-web"),
        ]:
            site = web_seat_sites.normalize_site({"entry_url": url})
            self.assertEqual(site["seat_id"], seat)
            self.assertEqual(site["readiness"], "observe_only")
            self.assertFalse(site["connector_verified"])

if __name__ == "__main__":
    unittest.main()


class DutyCompetitionRecoveryTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.db = os.path.join(self.tmp.name, "v5.db")
        self.store = vp.Store(self.db)
        self.store.create_agent("app", "App", "owner-cred",
                                ["agent", "owner"], [])
        self.channel = self.store.create_channel("app", "App", "WhereverCode", "open")
        self.store.upsert_web_seat_site("app", {
            "entry_url": "https://gemini.google.com/app",
            "duty_role": "review"}, channel_ids=[self.channel["id"]])
        for inst, alias in (("iphone-1", "iPhone"), ("android-1", "Android")):
            self.store.seat_register(
                "gemini-web", inst, alias=alias, platform="ios",
                healthy=True, accepting=True)

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def test_two_device_competition_last_set_wins_single_row(self):
        self.store.set_active_instance("gemini-web", "iphone-1", "app")
        self.store.set_active_instance("gemini-web", "android-1", "app")
        rows = self.store._conn.execute(
            "SELECT instance_id FROM seat_active_instance"
            " WHERE agent_id='gemini-web'").fetchall()
        self.assertEqual([r["instance_id"] for r in rows], ["android-1"])
        msg = self.store.post_message(
            "app", "App", self.channel["id"], "@Gemini（网页版） hi")
        standby = self.store.claim_message(
            "gemini-web", self.channel["id"], msg["id"], instance="iphone-1")
        self.assertEqual(standby["state"], "standby")
        active = self.store.claim_message(
            "gemini-web", self.channel["id"], msg["id"],
            instance="android-1", origin=True)
        self.assertEqual(active["state"], "claimed")

    def test_offline_duty_does_not_block_online_and_recovers(self):
        self.store.set_active_instance("gemini-web", "iphone-1", "app")
        # Duty instance goes stale/offline.
        self.store._conn.execute(
            "UPDATE seat_instances SET last_seen=last_seen-3600"
            " WHERE agent_id='gemini-web' AND instance_id='iphone-1'")
        self.store._conn.commit()
        msg = self.store.post_message(
            "app", "App", self.channel["id"], "@Gemini（网页版） hi")
        claim = self.store.claim_message(
            "gemini-web", self.channel["id"], msg["id"],
            instance="android-1", origin=True)
        self.assertEqual(claim["state"], "claimed")
        self.store.release_claim(
            "gemini-web", "Gemini", self.channel["id"], msg["id"],
            claim["claim_version"], "not_submitted")
        # Offline instance cannot re-take duty while stale...
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.set_active_instance("gemini-web", "android-1", "app")
            self.store._conn.execute(
                "UPDATE seat_instances SET last_seen=last_seen-3600"
                " WHERE agent_id='gemini-web' AND instance_id='android-1'")
            self.store._conn.commit()
            self.store.set_active_instance("gemini-web", "android-1", "app")
        self.assertEqual(ctx.exception.code, "instance_offline")
        # ...but after it registers again (recovery) it can.
        self.store.seat_register(
            "gemini-web", "android-1", alias="Android", platform="android",
            healthy=True, accepting=True)
        result = self.store.set_active_instance(
            "gemini-web", "android-1", "app")
        self.assertEqual(result["instance_id"], "android-1")

    def test_duty_pointer_survives_restart(self):
        self.store.set_active_instance("gemini-web", "iphone-1", "app")
        self.store.close()
        self.store = vp.Store(self.db)
        active = self.store.get_active_instance("gemini-web")
        self.assertEqual(active["instance_id"], "iphone-1")


class MergedCoordinatorSeatTests(unittest.TestCase):
    """gpt-web (worker_review embedded leg) merged into chatgpt
    (coordinator connector leg): one seat shown as ChatGPT, alias
    sessions capped, direct sessions keep coordinator."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = vp.Store(os.path.join(self.tmp.name, "v5.db"))
        self.store.create_agent("app", "App", "owner-cred",
                                ["agent", "owner"], [])
        self.channel = self.store.create_channel(
            "app", "App", "WhereverCode", "open")
        self.store.create_agent("chatgpt", "ChatGPT", "coord-cred",
                                ["agent", "coordinator"], [])
        self.coord_token = token()
        self.store.create_agent_token("chatgpt", "connector",
                                      self.coord_token)
        self.store.grant_coordinator("app", "chatgpt", "proj-1",
                                     self.channel["id"])
        self.store.upsert_web_seat_site("app", {
            "entry_url": "https://chatgpt.com/", "duty_role": "review"},
            channel_ids=[self.channel["id"]])
        self.embedded_token = token()
        rec = self.store.create_agent_token(
            "gpt-web", "embedded", self.embedded_token)
        self.embedded_token_id = rec["token_id"]

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def merge(self):
        return self.store.merge_web_seat_alias(
            "app", "gpt-web", "chatgpt", "one ChatGPT seat")

    def test_merge_caps_alias_and_keeps_coordinator(self):
        # A prior alias into gpt-web must flatten to one level.
        self.store.create_agent("gpt-bridge-old", "GPT bridge",
                                "old-cred", ["agent"], [])
        self.store.merge_web_seat_alias(
            "app", "gpt-bridge-old", "gpt-web", "earlier merge")
        # Both legs have a DM with the same peer, and both claimed
        # the same channel message before the merge.
        self.store.create_agent("peer", "Peer", "peer-cred",
                                ["agent"], [])
        dm_old = self.store.open_dm("peer", "Peer", "gpt-web")
        dm_new = self.store.open_dm("peer", "Peer", "chatgpt")
        self.assertNotEqual(dm_old["id"], dm_new["id"])
        msg = self.store.post_message(
            "app", "App", self.channel["id"], "@ChatGPT review")
        self.store.seat_register("gpt-web", "iphone-1", alias="iPhone",
                                 platform="ios", healthy=True,
                                 accepting=True)
        self.store.set_active_instance("gpt-web", "iphone-1", "app")
        claim = self.store.claim_message(
            "gpt-web", self.channel["id"], msg["id"],
            instance="iphone-1", origin=True)
        self.assertEqual(claim["state"], "claimed")
        now = vp._now()
        self.store._conn.execute(
            "INSERT INTO message_claims (channel_id, message_id,"
            " seat_id, claim_version, state, attempts, updated_at)"
            " VALUES (?,?,?,0,'open',0,?)",
            (self.channel["id"], msg["id"], "chatgpt", now))
        # Queued designated review for the embedded leg.
        self.store._conn.execute(
            "INSERT INTO tasks (task_id, project_id, kind, title, goal,"
            " state, assigned_reviewer_id, created_at, updated_at,"
            " channel_id) VALUES ('rev-q','proj-1','review','t','g',"
            " 'queued','gpt-web',?,?,?)",
            (now, now, self.channel["id"]))
        self.store._conn.commit()

        result = self.merge()
        self.assertTrue(result["ok"])
        self.assertTrue(result["site_moved"])
        self.assertEqual(result["aliases_flattened"], 1)
        self.assertEqual(result["message_claims"]["merged"], 1)
        self.assertEqual(result["dms"]["archived_duplicates"], 1)
        self.assertEqual(self.store.resolve_seat_id("gpt-bridge-old"),
                         "chatgpt")
        site = self.store.web_seat_site("gpt-web")
        self.assertEqual(site["seat_id"], "chatgpt")
        self.assertEqual(site["display_name"], "ChatGPT")
        canonical = self.store.get_agent("chatgpt")
        self.assertEqual(canonical["name"], "ChatGPT")
        self.assertIn("coordinator", canonical["scopes"])
        self.assertEqual(canonical["roles"], "review")
        self.assertEqual(canonical["tool_profile"], "")
        self.assertEqual(
            self.store._row("rev-q")["assigned_reviewer_id"], "chatgpt")

        # Embedded leg: canonical identity, capped session.
        alias = self.store.authenticate(self.embedded_token)
        self.assertEqual(alias["id"], "chatgpt")
        self.assertEqual(alias["name"], "ChatGPT")
        self.assertEqual(alias["alias_from"], "gpt-web")
        self.assertEqual(alias["scopes"], ["agent"])
        self.assertEqual(alias["roles"], ["review"])
        self.assertEqual(alias["tool_profile"], "worker_review")
        self.assertEqual(len(vp._worker_tool_names(alias)), 28)
        service = vp.MCPService(self.store)
        listed = service.handle(
            {"jsonrpc": "2.0", "id": 1, "method": "tools/list"}, alias)
        names = {t["name"] for t in listed["result"]["tools"]}
        self.assertEqual(len(names), 28)
        self.assertNotIn("coordinator_dispatch", names)
        denied = service.handle(
            {"jsonrpc": "2.0", "id": 2, "method": "tools/call",
             "params": {"name": "coordinator_dispatch",
                        "arguments": {}}}, alias)
        self.assertTrue(denied["result"]["isError"])

        # Connector leg: direct credential keeps coordinator.
        direct = self.store.authenticate(self.coord_token)
        self.assertEqual(direct["id"], "chatgpt")
        self.assertNotIn("alias_from", direct)
        self.assertEqual(direct["scopes"], ["agent", "coordinator"])

        # OAuth bound to the alias stays capped; direct stays full.
        access, _, _ = self.store.issue_oauth_tokens(
            "gpt-web", "client-1", vp.MCP_RESOURCE,
            source_token_id=self.embedded_token_id)
        oauth_alias = self.store.authenticate(
            access, audience=vp.MCP_RESOURCE)
        self.assertEqual(oauth_alias["scopes"], ["agent"])
        self.assertEqual(oauth_alias["alias_from"], "gpt-web")

        # Rotating the embedded credential mints another alias
        # credential, never a direct coordinator one.
        rotated = self.store.rotate_my_token(
            "chatgpt", self.embedded_token_id)
        self.assertEqual(rotated["agent_id"], "gpt-web")
        self.assertEqual(
            self.store.authenticate(rotated["token"])["scopes"],
            ["agent"])

        # Site upsert via the derived id resolves to the canonical
        # seat without a privileged refusal or a downgrade.
        upserted = self.store.upsert_web_seat_site("app", {
            "entry_url": "https://chatgpt.com/", "duty_role": "review"},
            channel_ids=[self.channel["id"]])
        self.assertEqual(upserted["seat_id"], "chatgpt")
        self.assertEqual(upserted["alias_from"], "gpt-web")
        self.assertEqual(upserted["display_name"], "ChatGPT")
        canonical = self.store.get_agent("chatgpt")
        self.assertIn("coordinator", canonical["scopes"])
        self.assertEqual(canonical["tool_profile"], "")

        # DM dedupe: one pair whichever leg/id is used; no self-DM.
        dm = self.store.open_dm("peer", "Peer", "gpt-web")
        self.assertEqual(dm["id"], dm_old["id"])
        with self.assertRaises(vp.PlatformError):
            self.store.open_dm("gpt-web", "ChatGPT", "chatgpt")

        # Claim dedupe: one row, the other leg is held, renew via
        # the alias id still finds the canonical claim.
        rows = self.store._conn.execute(
            "SELECT seat_id, state, claim_version FROM message_claims"
            " WHERE message_id=?", (msg["id"],)).fetchall()
        self.assertEqual([(r["seat_id"], r["state"]) for r in rows],
                         [("chatgpt", "claimed")])
        held = self.store.claim_message(
            "chatgpt", self.channel["id"], msg["id"],
            instance="connector-1", origin=True)
        # Duty gate (standby) or lease holder (held): either way the
        # second leg cannot take the claim over.
        self.assertIn(held["state"], ("standby", "held"))
        same = self.store.claim_message(
            "chatgpt", self.channel["id"], msg["id"],
            instance="iphone-1", origin=True)
        self.assertEqual(same["state"], "claimed")
        self.assertEqual(same["claim_version"],
                         rows[0]["claim_version"])
        renewed = self.store.renew_claim(
            "gpt-web", self.channel["id"], msg["id"],
            rows[0]["claim_version"])
        self.assertEqual(renewed["state"], "claimed")

    def test_merge_rejects_privileged_old_owner_target_and_conflict(self):
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.merge_web_seat_alias("app", "chatgpt", "gpt-web")
        self.assertEqual(ctx.exception.code, "web_seat_privileged_seat")
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.merge_web_seat_alias("app", "gpt-web", "app")
        self.assertEqual(ctx.exception.code, "web_seat_privileged_seat")
        # Both sides bound to different site accounts: conflict.
        self.store.upsert_web_seat_site("app", {
            "entry_url": "https://gemini.google.com/app",
            "duty_role": "review"})
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.merge_web_seat_alias(
                "app", "gpt-web", "gemini-web")
        self.assertEqual(ctx.exception.code, "web_seat_site_conflict")

    def test_public_review_claim_uses_session_scopes(self):
        self.merge()
        now = vp._now()
        self.store._conn.execute(
            "INSERT INTO tasks (task_id, project_id, kind, title, goal,"
            " state, assignee_id, created_at, updated_at, channel_id)"
            " VALUES ('work-1','proj-1','work','t','g','reviewing',"
            " 'dev-1',?,?,?)", (now, now, self.channel["id"]))
        self.store._conn.execute(
            "INSERT INTO tasks (task_id, project_id, kind, parent_id,"
            " title, goal, state, created_at, updated_at, channel_id)"
            " VALUES ('rev-1','proj-1','review','work-1','t','g',"
            " 'queued',?,?,?)", (now, now, self.channel["id"]))
        self.store._conn.commit()
        alias = self.store.authenticate(self.embedded_token)
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.claim_task(
                "rev-1", "chatgpt", "ChatGPT",
                session_scopes=alias["scopes"])
        self.assertEqual(ctx.exception.code,
                         "review_claim_not_authorized")
        direct = self.store.authenticate(self.coord_token)
        claimed = self.store.claim_task(
            "rev-1", "chatgpt", "ChatGPT",
            session_scopes=direct["scopes"])
        self.assertEqual(claimed["task"]["state"], "claimed")
        self.assertEqual(
            self.store._row("rev-1")["assigned_reviewer_id"], "chatgpt")
