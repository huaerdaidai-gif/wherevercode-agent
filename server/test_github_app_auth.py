# Tests for GitHub App auth (2026-12-12): per-repo short-lived
# installation tokens replace the shared PAT. HTTP is faked at
# platform._github_http; the RSA key is a throwaway generated per run.
import base64
import json
import os
import subprocess
import tempfile
import unittest
from unittest import mock

import platform as vp

REPO = "huaerdaidai-gif/wherevercode-agent"
OTHER = "huaerdaidai-gif/wherevercode-v5-platform"


class TestGitHubAppAuth(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.key = os.path.join(self.tmp.name, "app.pem")
        proc = subprocess.run(
            ["openssl", "genrsa", "-out", self.key, "2048"],
            capture_output=True)
        if proc.returncode != 0:
            self.skipTest("openssl unavailable")
        self.calls = []

        def fake_http(method, path, credential, payload=None):
            self.calls.append((method, path, credential, payload))
            repo = payload["repositories"][0]
            mode = payload["permissions"]["contents"]
            return {"token": "ghs_" + repo + "_" + mode,
                    "expires_at": "2999-01-01T00:00:00Z"}, {}

        patch = mock.patch.object(vp, "_github_http", fake_http)
        patch.start()
        self.addCleanup(patch.stop)
        vp._GITHUB_APP_TOKEN_CACHE.clear()
        self.addCleanup(vp._GITHUB_APP_TOKEN_CACHE.clear)
        env = mock.patch.dict(os.environ, {
            "V5_GITHUB_APP_ID": "12345",
            "V5_GITHUB_APP_INSTALLATION_ID": "67890",
            "V5_GITHUB_APP_PRIVATE_KEY_PATH": self.key,
            "V5_GITHUB_TOKEN": "shared-pat-must-be-ignored",
        })
        env.start()
        self.addCleanup(env.stop)

    def test_token_scoped_to_one_repo_and_mode(self):
        read = vp._github_token(REPO)
        write = vp._github_token(REPO, write=True)
        other = vp._github_token(OTHER)
        self.assertEqual(read, "ghs_wherevercode-agent_read")
        self.assertEqual(write, "ghs_wherevercode-agent_write")
        self.assertEqual(other, "ghs_wherevercode-v5-platform_read")
        for method, path, jwt, payload in self.calls:
            self.assertEqual(method, "POST")
            self.assertEqual(
                path, "/app/installations/67890/access_tokens")
            self.assertEqual(len(payload["repositories"]), 1)
            header, claims, _sig = jwt.split(".")
            pad = "=" * (-len(claims) % 4)
            body = json.loads(base64.urlsafe_b64decode(claims + pad))
            self.assertEqual(body["iss"], "12345")
            self.assertLessEqual(body["exp"] - body["iat"], 600)

    def test_token_cached_until_near_expiry(self):
        vp._github_token(REPO)
        vp._github_token(REPO)
        self.assertEqual(len(self.calls), 1)

    def test_require_app_fails_closed_without_app(self):
        with mock.patch.dict(os.environ, {
                "V5_GITHUB_REQUIRE_APP": "1"}):
            for name in ("V5_GITHUB_APP_ID",
                         "V5_GITHUB_APP_INSTALLATION_ID",
                         "V5_GITHUB_APP_PRIVATE_KEY_PATH"):
                os.environ.pop(name, None)
            with self.assertRaises(vp.PlatformError):
                vp._github_token(REPO)

    def test_pat_fallback_only_when_app_absent(self):
        for name in ("V5_GITHUB_APP_ID",
                     "V5_GITHUB_APP_INSTALLATION_ID",
                     "V5_GITHUB_APP_PRIVATE_KEY_PATH"):
            os.environ.pop(name, None)
        self.assertEqual(vp._github_token(REPO),
                         "shared-pat-must-be-ignored")
        self.assertEqual(self.calls, [])


if __name__ == "__main__":
    unittest.main()
