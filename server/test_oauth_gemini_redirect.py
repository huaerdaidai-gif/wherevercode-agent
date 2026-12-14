"""Regression tests for Gemini's six-callback DCR registration."""
import io
import json
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from oauth import MAX_DCR_REDIRECT_URIS, PlatformOAuth


CONNECTOR_ID = "user_bound_custom-mcp-test123_cococolo_xyz"
GOOGLE_REDIRECTS = [
    f"https://{host}/{kind}/{CONNECTOR_ID}"
    for host in (
        "oauth-redirect.googleusercontent.com",
        "oauth-redirect-sandbox.googleusercontent.com",
        "oauth-redirect-test.googleusercontent.com",
    )
    for kind in ("r", "a")
]


class _Store:
    def __init__(self):
        self.registered = None
        self.client = None

    def register_oauth_client(self, name, redirects, grants):
        self.registered = (name, list(redirects), list(grants))
        return "client-test"

    def get_oauth_client(self, client_id):
        return self.client if client_id == "client-test" else None


class _Handler:
    def __init__(self, payload):
        body = json.dumps(payload).encode("utf-8")
        self.headers = {"Content-Length": str(len(body))}
        self.rfile = io.BytesIO(body)
        self.wfile = io.BytesIO()
        self.client_address = ("127.0.0.1", 12345)
        self.status = None
        self.response_headers = []

    def send_response(self, status):
        self.status = status

    def send_header(self, name, value):
        self.response_headers.append((name, value))

    def end_headers(self):
        pass

    def json_body(self):
        return json.loads(self.wfile.getvalue().decode("utf-8"))


def _payload(redirects):
    return {
        "client_name": "Gemini",
        "redirect_uris": redirects,
        "grant_types": ["authorization_code", "refresh_token"],
        "response_types": ["code"],
        "token_endpoint_auth_method": "none",
    }


class GeminiRedirectTests(unittest.TestCase):
    def test_six_google_callbacks_register_exactly(self):
        store = _Store()
        handler = _Handler(_payload(GOOGLE_REDIRECTS))

        PlatformOAuth(store)._register(handler)

        self.assertEqual(handler.status, 201)
        self.assertEqual(handler.json_body()["redirect_uris"],
                         GOOGLE_REDIRECTS)
        self.assertEqual(store.registered[1], GOOGLE_REDIRECTS)

    def test_google_callback_shape_is_strict(self):
        valid = GOOGLE_REDIRECTS[0]
        invalid = [
            valid.replace("https://", "http://"),
            valid.replace("/r/", "/x/"),
            valid.rsplit("/", 1)[0] + "/",
            valid + "/extra",
            valid + "?next=https://example.com",
            valid.replace(".com/", ".com:443/"),
            valid.replace(CONNECTOR_ID, "*"),
            valid + "#fragment",
        ]
        self.assertTrue(PlatformOAuth._valid_redirect(valid))
        for uri in invalid:
            with self.subTest(uri=uri):
                self.assertFalse(PlatformOAuth._valid_redirect(uri))

    def test_redirect_count_cap_and_duplicates(self):
        too_many = [
            f"https://example.com/callback/{index}"
            for index in range(MAX_DCR_REDIRECT_URIS + 1)
        ]
        for redirects in (too_many, GOOGLE_REDIRECTS + GOOGLE_REDIRECTS[:1]):
            store = _Store()
            handler = _Handler(_payload(redirects))
            PlatformOAuth(store)._register(handler)
            self.assertEqual(handler.status, 400)
            self.assertEqual(handler.json_body(),
                             {"error": "invalid_redirect_uri"})
            self.assertIsNone(store.registered)

    def test_authorize_lookup_requires_exact_registered_uri(self):
        store = _Store()
        store.client = {
            "client_id": "client-test",
            "client_name": "Gemini",
            "redirect_uris": GOOGLE_REDIRECTS,
            "grant_types": ["authorization_code", "refresh_token"],
        }
        oauth = PlatformOAuth(store)

        self.assertIsNotNone(
            oauth._client_for("client-test", GOOGLE_REDIRECTS[0]))
        altered = GOOGLE_REDIRECTS[0].replace("test123", "other123")
        self.assertIsNone(oauth._client_for("client-test", altered))


if __name__ == "__main__":
    unittest.main()
