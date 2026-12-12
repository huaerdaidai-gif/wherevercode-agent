"""Regression tests for CSP form-action on the internal authorize page."""
import io
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from oauth import MCP_RESOURCE, V5OAuth, _form_action_source


GOOGLE_REDIRECT = (
    "https://oauth-redirect.googleusercontent.com/r/"
    "user_bound_custom-mcp-test123_v5_cococolo_xyz"
)
CODE_CHALLENGE = "A" * 43


class _Store:
    def __init__(self, redirect_uri=GOOGLE_REDIRECT):
        self.client = {
            "client_id": "v5client-test",
            "client_name": "Google",
            "redirect_uris": [redirect_uri],
            "grant_types": ["authorization_code", "refresh_token"],
        }

    def get_oauth_client(self, client_id):
        return self.client if client_id == "v5client-test" else None

    def touch_oauth_client(self, client_id):
        pass


class _Handler:
    def __init__(self):
        self.headers = {"Content-Length": "0"}
        self.rfile = io.BytesIO()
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

    def header(self, name):
        return dict(self.response_headers)[name]


def _params(redirect_uri=GOOGLE_REDIRECT):
    return {
        "client_id": ["v5client-test"],
        "redirect_uri": [redirect_uri],
        "response_type": ["code"],
        "code_challenge_method": ["S256"],
        "code_challenge": [CODE_CHALLENGE],
        "state": ["test-state"],
        "resource": [MCP_RESOURCE],
        "scope": ["v5"],
    }


class AuthorizeCspTests(unittest.TestCase):
    def test_google_callback_origin_is_allowed_exactly(self):
        handler = _Handler()
        V5OAuth(_Store())._authorize_page(handler, _params())

        self.assertEqual(handler.status, 200)
        csp = handler.header("Content-Security-Policy")
        self.assertIn(
            "form-action 'self' "
            "https://oauth-redirect.googleusercontent.com;",
            csp,
        )
        self.assertNotIn("form-action 'self' https:;", csp)

    def test_loopback_callback_keeps_explicit_port(self):
        redirect_uri = "http://127.0.0.1:49152/callback"
        handler = _Handler()
        V5OAuth(_Store(redirect_uri))._authorize_page(
            handler, _params(redirect_uri))

        self.assertEqual(handler.status, 200)
        self.assertIn(
            "form-action 'self' http://127.0.0.1:49152;",
            handler.header("Content-Security-Policy"),
        )

    def test_form_action_source_rejects_unsafe_authorities(self):
        self.assertEqual(
            _form_action_source("https://user@example.com/callback"), "")
        self.assertEqual(
            _form_action_source("https://example.com;form-action/callback"),
            "",
        )
        self.assertEqual(
            _form_action_source("javascript://example.com/callback"), "")


if __name__ == "__main__":
    unittest.main()
