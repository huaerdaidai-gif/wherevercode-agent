"""Small generic OAuth 2.1 authorization-code bridge for the V5 MCP endpoint.

An existing V5 Agent credential authorizes a public MCP client once; the
server then issues short-lived, resource-bound OAuth credentials that resolve
back to that same Agent and its current permissions. It uses only the existing
V5 SQLite database.
"""

import base64
import hashlib
import html
import ipaddress
import json
import logging
import os
import re
import secrets
import threading
import time
from urllib.parse import parse_qs, urlencode, urlsplit

MCP_RESOURCE = os.environ.get("MCP_RESOURCE", "http://127.0.0.1:8765/api/open/v1/mcp")
PUBLIC_MCP_PATH = "/public/mcp"
PUBLIC_SCOPES = ("wherevercode.read", "wherevercode.messages.read")
OAUTH_ISSUER = os.environ.get("OAUTH_ISSUER", "http://127.0.0.1:8765")
PUBLIC_MCP_RESOURCE = os.environ.get(
    "PUBLIC_MCP_RESOURCE", OAUTH_ISSUER.rstrip("/") + PUBLIC_MCP_PATH)
RESOURCE_METADATA = OAUTH_ISSUER + "/.well-known/oauth-protected-resource"
ACCESS_TOKEN_SECONDS = 3600
REFRESH_TOKEN_SECONDS = 30 * 24 * 3600
AUTH_CODE_SECONDS = 300
AUTH_FORM_SECONDS = 300
MAX_OAUTH_BODY = 65_536
_PKCE_RE = re.compile(r"^[A-Za-z0-9._~-]{43,128}$")
_URI_CONTROL_RE = re.compile(r"[\x00-\x20\x7f\\]")
# Gemini registers six Google-hosted callbacks in one DCR request:
# production, sandbox, and test hosts, each with /r/ and /a/ paths.
# Keep a small hard cap while accepting that documented set.
MAX_DCR_REDIRECT_URIS = 10
# Gemini sends an opaque OAuth state of roughly 1.3 KB. Keep a hard
# bound, but do not reject that documented client behaviour.
MAX_AUTHORIZE_STATE_LENGTH = 4096
GOOGLE_REDIRECT_HOSTS = frozenset({
    "oauth-redirect.googleusercontent.com",
    "oauth-redirect-sandbox.googleusercontent.com",
    "oauth-redirect-test.googleusercontent.com",
})
_GOOGLE_REDIRECT_PATH_RE = re.compile(
    r"^/(?:r|a)/[A-Za-z0-9][A-Za-z0-9._~-]*$")
_oauth_log = logging.getLogger("v5-oauth-diagnostic")


def _b64url(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode("ascii")


def _digest(value):
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def _first(params, name, default=""):
    values = params.get(name) or []
    return values[0] if values else default


def _no_store(handler):
    handler.send_header("Cache-Control", "no-store")
    handler.send_header("Pragma", "no-cache")
    handler.send_header("X-Content-Type-Options", "nosniff")
    handler.send_header("Referrer-Policy", "no-referrer")


def _write(handler, status, body, content_type, headers=()):
    handler.send_response(status)
    handler.send_header("Content-Type", content_type)
    handler.send_header("Content-Length", str(len(body)))
    _no_store(handler)
    for name, value in headers:
        handler.send_header(name, value)
    handler.end_headers()
    if body:
        handler.wfile.write(body)


def _json(handler, status, value, headers=()):
    body = json.dumps(value, ensure_ascii=False).encode("utf-8")
    _write(handler, status, body, "application/json; charset=utf-8", headers)


def _form(handler):
    try:
        size = int(handler.headers.get("Content-Length") or 0)
    except ValueError:
        size = 0
    if size <= 0 or size > MAX_OAUTH_BODY:
        return None
    raw = handler.rfile.read(size)
    try:
        return parse_qs(raw.decode("utf-8"), keep_blank_values=True,
                        strict_parsing=True)
    except (UnicodeDecodeError, ValueError):
        return None


def _redirect(handler, uri, params):
    separator = "&" if "?" in uri else "?"
    location = uri + separator + urlencode(params)
    handler.send_response(302)
    handler.send_header("Location", location)
    handler.send_header("Content-Length", "0")
    _no_store(handler)
    handler.end_headers()


def _is_google_redirect_relay(uri):
    """Return whether uri is one of Google's account-linking relays.

    The relay answers with a second redirect to another Google origin.
    Chrome and Safari apply the authorize page's CSP form-action to every
    hop in a form submission's redirect chain, so allowing only this
    first origin still leaves the browser on the authorize page.
    """
    try:
        parsed = urlsplit(uri)
        port = parsed.port
    except (TypeError, ValueError):
        return False
    return (
        parsed.scheme.lower() == "https"
        and (parsed.hostname or "").rstrip(".").lower()
        in GOOGLE_REDIRECT_HOSTS
        and port is None
        and parsed.username is None
        and parsed.password is None
        and not parsed.query
        and not parsed.fragment
        and bool(_GOOGLE_REDIRECT_PATH_RE.fullmatch(parsed.path))
    )


def _authorize_callback(handler, uri, params):
    """Send the browser to the validated OAuth callback.

    Ordinary clients keep the standard 302. Google's relay needs a
    non-form navigation because its own second redirect would otherwise
    be checked against the authorize page's form-action policy. The
    callback URI has already exact-matched the registered allow-list.
    """
    if not _is_google_redirect_relay(uri):
        _redirect(handler, uri, params)
        return "redirect_sent"
    separator = "&" if "?" in uri else "?"
    location = uri + separator + urlencode(params)
    escaped = html.escape(location, quote=True)
    document = f"""<!doctype html><html lang="en"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="refresh" content="0;url={escaped}">
<title>Continue authorization</title>
<style>body{{font:16px system-ui;max-width:34rem;margin:10vh auto;padding:1rem;color:#202124}}</style>
<p>Authorization complete. Continuing to Google…</p>
<p><a href="{escaped}">Continue</a></p></html>""".encode("utf-8")
    _write(handler, 200, document, "text/html; charset=utf-8", (
        ("Content-Security-Policy",
         "default-src 'none'; style-src 'unsafe-inline'; "
         "base-uri 'none'; frame-ancestors 'none'"),
        ("X-Frame-Options", "DENY"),
    ))
    return "relay_interstitial_sent"


def _form_action_source(redirect_uri):
    """Return the exact callback origin allowed after the authorize form.

    Browsers apply CSP form-action to the redirect that follows a form
    submission. The redirect URI has already exact-matched the client's
    registered allow-list; expose only its origin, never a broad scheme.
    """
    try:
        parsed = urlsplit(redirect_uri)
        scheme = parsed.scheme.lower()
        host = parsed.hostname
        port = parsed.port
    except (TypeError, ValueError):
        return ""
    if scheme not in ("https", "http") or not host:
        return ""
    if parsed.username is not None or parsed.password is not None:
        return ""
    host = host.rstrip(".").lower()
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        try:
            host = host.encode("idna").decode("ascii")
        except UnicodeError:
            return ""
        label = r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
        if not re.fullmatch(rf"{label}(?:\.{label})*", host):
            return ""
        authority = host
    else:
        authority = f"[{host}]" if address.version == 6 else host
    if port is not None:
        authority += f":{port}"
    return f"{scheme}://{authority}"


class V5OAuth:
    """OAuth endpoints bound to the existing V5 agent/token store."""

    def __init__(self, store):
        self.store = store
        self._lock = threading.RLock()
        self._forms = {}  # hashed, single-use form nonces -> validated request
        self._expired_forms = {}  # hashed -> expiration time, diagnostics only
        self._used_forms = {}  # hashed -> consumption time, diagnostics only
        # A mobile OAuth webview may resubmit a form after its first 302. Keep
        # the exact callback result briefly so that retry is idempotent.
        self._form_results = {}  # hashed nonce -> (expires, redirect URI, code, state)
        self._codes = {}  # hashed, single-use codes -> agent id + PKCE binding
        self.public = None  # PublicMCP, injected by platform.make_handler
        self._register_hits = {}  # client IP -> [timestamps], DCR rate limit

    @staticmethod
    def challenge(error=None):
        fields = [f'Bearer resource_metadata="{RESOURCE_METADATA}"', 'scope="v5"']
        if error:
            fields.append(f'error="{error}"')
        return ", ".join(fields)

    def get(self, handler, path, query_string):
        if (path == "/.well-known/oauth-protected-resource" + PUBLIC_MCP_PATH
                and self.public is not None):
            _json(handler, 200, self.public.resource_metadata())
            return True
        if path in ("/.well-known/oauth-protected-resource",
                    "/.well-known/oauth-protected-resource/api/open/v1/mcp"):
            _json(handler, 200, {
                "resource": MCP_RESOURCE,
                "authorization_servers": [OAUTH_ISSUER],
                "scopes_supported": ["v5"],
            })
            return True
        if path == "/.well-known/oauth-authorization-server":
            _json(handler, 200, {
                "issuer": OAUTH_ISSUER,
                "authorization_response_iss_parameter_supported": True,
                "authorization_endpoint": OAUTH_ISSUER + "/oauth/authorize",
                "token_endpoint": OAUTH_ISSUER + "/oauth/token",
                "registration_endpoint": OAUTH_ISSUER + "/oauth/register",
                "response_types_supported": ["code"],
                "grant_types_supported": ["authorization_code", "refresh_token"],
                "token_endpoint_auth_methods_supported": ["none"],
                "code_challenge_methods_supported": ["S256"],
                "client_id_metadata_document_supported": False,
                "scopes_supported": ["v5", *PUBLIC_SCOPES],
            })
            return True
        if path == "/oauth/authorize":
            params = parse_qs(query_string, keep_blank_values=True)
            if (_first(params, "resource") == PUBLIC_MCP_RESOURCE
                    and self.public is not None):
                self.public.authorize_page(handler, params)
            else:
                self._authorize_page(handler, params)
            return True
        return False

    def post(self, handler, path):
        if path == "/oauth/register":
            self._register(handler)
            return True
        if path == "/oauth/authorize":
            self._authorize_submit(handler)
            return True
        if path == "/oauth/authorize/complete" and self.public is not None:
            self.public.authorize_complete(handler)
            return True
        if path == "/oauth/token":
            self._token(handler)
            return True
        return False

    def _client_for(self, client_id, redirect_uri):
        client = self.store.get_oauth_client(client_id)
        if not client or not any(self._redirect_matches(registered, redirect_uri)
                                 for registered in client["redirect_uris"]):
            return None
        return client

    @staticmethod
    def _valid_redirect(uri):
        """Accept secure web callbacks and RFC 8252 loopback callbacks only.

        Redirects are still compared as the original strings in the client's
        exact DCR allow-list and again at the code exchange. No wildcard or
        prefix matching is performed here.
        """
        if (not isinstance(uri, str) or not uri or len(uri) > 2048
                or _URI_CONTROL_RE.search(uri) or "#" in uri):
            return False
        try:
            parsed = urlsplit(uri)
            scheme = parsed.scheme.lower()
            host = parsed.hostname
            port = parsed.port  # validates the numeric range
        except ValueError:
            return False
        if not parsed.netloc or not host or parsed.username is not None or parsed.password is not None:
            return False
        if "*" in host or "*" in uri:
            return False
        if scheme == "https":
            if host.rstrip(".").lower() in GOOGLE_REDIRECT_HOSTS:
                # Google callbacks are exact, app-specific paths. Do not
                # accept query strings, explicit ports, or path prefixes
                # on these hosts; DCR/authorize exact matching still
                # applies to the complete URI string.
                return (port is None and not parsed.query
                        and bool(_GOOGLE_REDIRECT_PATH_RE.fullmatch(
                            parsed.path)))
            # HTTPS callbacks may be hosted by any client. The server never
            # fetches the URL; exact string matching prevents redirect drift.
            if "%" in host:
                return False
            try:
                ipaddress.ip_address(host)
                return True
            except ValueError:
                try:
                    ascii_host = host.encode("idna").decode("ascii")
                except UnicodeError:
                    return False
                label = r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
                return bool(re.fullmatch(rf"{label}(?:\.{label})*\.?", ascii_host))
        if scheme != "http":
            return False
        host = host.rstrip(".").lower()
        if host == "localhost":
            return True
        try:
            return ipaddress.ip_address(host).is_loopback
        except ValueError:
            return False

    @classmethod
    def _redirect_matches(cls, registered, requested):
        """Exact match, with RFC 8252's variable-port loopback exception."""
        if registered == requested:
            return True
        if not cls._valid_redirect(registered) or not cls._valid_redirect(requested):
            return False
        try:
            original, actual = urlsplit(registered), urlsplit(requested)
            original_host = (original.hostname or "").lower()
            actual_host = (actual.hostname or "").lower()
            loopback = (original.scheme.lower() == actual.scheme.lower() == "http"
                        and original_host == actual_host
                        and original.path == actual.path
                        and original.query == actual.query)
            if not loopback:
                return False
            return ipaddress.ip_address(original_host).is_loopback
        except (ValueError, TypeError):
            return False

    def _register(self, handler):
        started = time.monotonic()
        ip = handler.client_address[0] if handler.client_address else "?"
        now = time.time()
        with self._lock:
            hits = [t for t in self._register_hits.get(ip, [])
                    if now - t < 3600]
            if len(hits) >= 30:
                self._register_hits[ip] = hits
                _json(handler, 429, {"error": "temporarily_unavailable"})
                return
            hits.append(now)
            self._register_hits[ip] = hits
        if self.public is not None:
            try:
                self.public.cleanup_expired_clients()
            except Exception:
                pass
        try:
            size = int(handler.headers.get("Content-Length") or 0)
            payload = json.loads(handler.rfile.read(size)) if 0 < size <= MAX_OAUTH_BODY else None
        except (ValueError, UnicodeDecodeError):
            payload = None
        if not isinstance(payload, dict):
            _json(handler, 400, {"error": "invalid_client_metadata"})
            return
        redirects = payload.get("redirect_uris")
        if (not isinstance(redirects, list) or not redirects
                or len(redirects) > MAX_DCR_REDIRECT_URIS
                or not all(self._valid_redirect(uri) for uri in redirects)
                or len(set(redirects)) != len(redirects)):
            self._diag("register", "invalid_redirect_uri", started)
            _json(handler, 400, {"error": "invalid_redirect_uri"})
            return
        if payload.get("token_endpoint_auth_method", "none") != "none":
            _json(handler, 400, {"error": "invalid_client_metadata"})
            return
        grants = payload.get("grant_types", ["authorization_code", "refresh_token"])
        responses = payload.get("response_types", ["code"])
        if (not isinstance(grants, list) or "authorization_code" not in grants
                or any(g not in ("authorization_code", "refresh_token") for g in grants)
                or not isinstance(responses, list) or responses != ["code"]):
            _json(handler, 400, {"error": "invalid_client_metadata"})
            return
        name = payload.get("client_name") or "MCP client"
        if not isinstance(name, str) or not name.strip() or len(name) > 100:
            _json(handler, 400, {"error": "invalid_client_metadata"})
            return
        client_id = self.store.register_oauth_client(name.strip(), redirects, grants)
        self._diag("register", "success", started)
        _json(handler, 201, {
            "client_id": client_id,
            "client_id_issued_at": int(time.time()),
            "client_name": name.strip(),
            "redirect_uris": redirects,
            "grant_types": grants,
            "response_types": responses,
            "token_endpoint_auth_method": "none",
            "application_type": "web",
            "client_name_verified": False,
        })

    def _authorize_values(self, params):
        client, request, error, _reason = self._authorize_values_detailed(params)
        return client, request, error

    def _authorize_values_detailed(self, params):
        client_id = _first(params, "client_id")
        redirect_uri = _first(params, "redirect_uri")
        client = self._client_for(client_id, redirect_uri)
        if not client:
            return None, None, "invalid_client", "client_or_redirect_mismatch"
        if _first(params, "response_type") != "code":
            return client, None, "invalid_request", "response_type_invalid"
        if _first(params, "code_challenge_method") != "S256":
            return client, None, "invalid_request", "pkce_method_invalid"
        if not _PKCE_RE.fullmatch(_first(params, "code_challenge")):
            return client, None, "invalid_request", "code_challenge_invalid"
        state = _first(params, "state")
        if not state:
            return client, None, "invalid_request", "state_missing"
        if len(state) > MAX_AUTHORIZE_STATE_LENGTH:
            return client, None, "invalid_request", "state_too_long"
        if _first(params, "resource") != MCP_RESOURCE:
            return client, None, "invalid_request", "resource_mismatch"
        self.store.touch_oauth_client(client_id)
        requested_scopes = _first(params, "scope", "v5").split()
        if requested_scopes != ["v5"]:
            return client, None, "invalid_scope", "scope_invalid"
        return client, {
            "client_id": client_id,
            "client_name": client["client_name"],
            "redirect_uri": redirect_uri,
            "state": state,
            "code_challenge": _first(params, "code_challenge"),
            "resource": MCP_RESOURCE,
            "scope": "v5",
        }, None, "ok"

    def _authorize_page(self, handler, params):
        started = time.monotonic()
        client, request, error, reason = self._authorize_values_detailed(params)
        if error:
            self._authorize_diag(params, bool(client), error, reason, started)
            if client:
                self._authorization_error(handler, _first(params, "redirect_uri"),
                                          _first(params, "state"), error)
            else:
                _json(handler, 400, {"error": error})
            return
        nonce = secrets.token_urlsafe(32)
        with self._lock:
            self._expire_locked()
            self._forms[_digest(nonce)] = (time.time() + AUTH_FORM_SECONDS, request)
        self._authorize_diag(params, True, "form_created", reason, started)
        client_name = html.escape(request["client_name"])
        nonce_html = html.escape(nonce, quote=True)
        document = f"""<!doctype html><html lang="en"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Authorize V5 MCP</title>
<style>body{{font:16px system-ui;max-width:34rem;margin:10vh auto;padding:1rem;color:#202124}}input{{box-sizing:border-box;width:100%;padding:.8rem;margin:.5rem 0 1rem}}button{{padding:.7rem 1rem}}.note{{color:#555}}</style>
<h1>Authorize {client_name}</h1>
<p class="note">Enter an existing V5 agent token. This grants only the permissions already assigned to that agent. The token is sent to V5 over HTTPS and is not placed in the URL.</p>
<form method="post" action="/oauth/authorize" autocomplete="off">
<input type="hidden" name="transaction" value="{nonce_html}">
<label>V5 agent token<input type="password" name="v5_token" required autocomplete="current-password" spellcheck="false"></label>
<button type="submit">Authorize V5 MCP</button></form></html>""".encode("utf-8")
        callback_source = _form_action_source(request["redirect_uri"])
        form_action = "'self'" + (f" {callback_source}" if callback_source else "")
        _write(handler, 200, document, "text/html; charset=utf-8", (
            ("Content-Security-Policy",
             "default-src 'none'; style-src 'unsafe-inline'; "
             f"form-action {form_action}; base-uri 'none'; "
             "frame-ancestors 'none'"),
            ("X-Frame-Options", "DENY"),
        ))

    def _authorize_submit(self, handler):
        started = time.monotonic()
        form = _form(handler)
        if not form:
            self._diag("authorize_post_parse", "invalid_form", started)
            _json(handler, 400, {"error": "invalid_request"})
            return
        nonce = _first(form, "transaction")
        token = _first(form, "v5_token")
        if not nonce:
            self._diag("authorize_post_fields", "transaction_missing", started)
            _json(handler, 400, {"error": "authorization_request_expired"})
            return
        if not token:
            self._diag("authorize_post_fields", "token_missing", started)
            _json(handler, 400, {"error": "invalid_request"})
            return
        digest = _digest(nonce)
        with self._lock:
            self._expire_locked()
            previous = self._form_results.get(digest)
            if previous:
                _, redirect_uri, previous_code, previous_state = previous
                result = "duplicate_replay"
            else:
                result = ""
            if previous:
                transaction = None
            else:
                transaction = self._forms.pop(digest, None)
                if transaction:
                    self._used_forms[digest] = time.time() + AUTH_FORM_SECONDS
                elif digest in self._expired_forms:
                    result = "transaction_expired"
                elif digest in self._used_forms:
                    result = "duplicate_submission"
                else:
                    result = "transaction_not_found"
        if previous:
            self._diag("authorize_post_transaction", result, started)
            mode = _authorize_callback(handler, redirect_uri, {
                "code": previous_code, "state": previous_state, "iss": OAUTH_ISSUER,
            })
            self._diag("authorize_post", "duplicate_" + mode, started)
            return
        if not transaction:
            self._diag("authorize_post_transaction", result, started)
            _json(handler, 400, {"error": "authorization_request_expired"})
            return
        if transaction[0] < time.time():
            with self._lock:
                self._expired_forms[digest] = time.time() + AUTH_FORM_SECONDS
            self._diag("authorize_post_transaction", "transaction_expired", started)
            _json(handler, 400, {"error": "authorization_request_expired"})
            return
        self._diag("authorize_post_transaction", "transaction_found", started)
        request = transaction[1]
        try:
            agent, source_token_id = self.store.authenticate_credential(token)
        except Exception:
            self._diag("authorize_post_token", "invalid_token", started)
            document = ("<!doctype html><html><meta charset=utf-8><title>V5 MCP</title>"
                        "<p>V5 token is invalid or disabled. Start authorization again.</p></html>")
            _write(handler, 401, document.encode("utf-8"), "text/html; charset=utf-8", (
                ("Content-Security-Policy", "default-src 'none'; base-uri 'none'; frame-ancestors 'none'"),
                ("X-Frame-Options", "DENY"),
            ))
            return
        self._diag("authorize_post_token", "valid_token", started)
        # The original V5 token is not retained in the OAuth flow. Only the
        # agent identity is recorded; newly issued OAuth tokens are separate.
        code = "v5code_" + secrets.token_urlsafe(32)
        code_record = {
            **request,
            "agent_id": agent["id"],
            "source_token_id": source_token_id,
            "expires_at": time.time() + AUTH_CODE_SECONDS,
        }
        with self._lock:
            self._expire_locked()
            if len(self._codes) >= 10_000:
                _json(handler, 503, {"error": "temporarily_unavailable"})
                return
            self._codes[_digest(code)] = code_record
            self._form_results[digest] = (
                time.time() + AUTH_FORM_SECONDS,
                request["redirect_uri"], code, request["state"])
        mode = _authorize_callback(handler, request["redirect_uri"], {
            "code": code, "state": request["state"], "iss": OAUTH_ISSUER,
        })
        self._diag("authorize_post", mode, started)

    def _authorization_error(self, handler, redirect_uri, state, error):
        values = {"error": error, "iss": OAUTH_ISSUER}
        if state:
            values["state"] = state
        _redirect(handler, redirect_uri, values)

    def _token(self, handler):
        started = time.monotonic()
        self._diag("token_post", "request_received", started)
        form = _form(handler)
        if not form:
            self._diag("token_post_parse", "invalid_form", started)
            _json(handler, 400, {"error": "invalid_request"})
            return
        grant = _first(form, "grant_type")
        client_id = _first(form, "client_id")
        resource = _first(form, "resource")
        if resource == PUBLIC_MCP_RESOURCE and self.public is not None:
            self.public.token(handler, form)
            return
        client = self.store.get_oauth_client(client_id)
        if not client or resource != MCP_RESOURCE:
            self._diag("token_post", "invalid_client_or_resource", started)
            _json(handler, 400, {"error": "invalid_client" if not client else "invalid_target"})
            return
        if grant not in client["grant_types"]:
            self._diag("token_post", "unsupported_grant", started)
            _json(handler, 400, {"error": "unsupported_grant_type"})
            return
        try:
            if grant == "authorization_code":
                code = _first(form, "code")
                redirect_uri = _first(form, "redirect_uri")
                verifier = _first(form, "code_verifier")
                with self._lock:
                    self._expire_locked()
                    record = self._codes.pop(_digest(code), None) if code else None
                if (not record or record["expires_at"] < time.time()
                        or record["client_id"] != client_id
                        or record["redirect_uri"] != redirect_uri
                        or record["resource"] != resource
                        or not _PKCE_RE.fullmatch(verifier)):
                    self._diag("token_exchange", "invalid_grant", started)
                    _json(handler, 400, {"error": "invalid_grant"})
                    return
                challenge = _b64url(hashlib.sha256(verifier.encode("ascii")).digest())
                if not secrets.compare_digest(challenge, record["code_challenge"]):
                    self._diag("token_exchange", "invalid_pkce", started)
                    _json(handler, 400, {"error": "invalid_grant"})
                    return
                agent = self.store.get_agent(record["agent_id"])
                if not agent or not agent["enabled"]:
                    _json(handler, 400, {"error": "invalid_grant"})
                    return
                access, refresh, access_exp = self.store.issue_oauth_tokens(
                    agent["id"], client_id, resource,
                    allow_refresh="refresh_token" in client["grant_types"],
                    source_token_id=record.get("source_token_id"))
            elif grant == "refresh_token":
                refresh_value = _first(form, "refresh_token")
                access, refresh, access_exp = self.store.rotate_oauth_refresh(
                    refresh_value, client_id, resource)
            else:
                _json(handler, 400, {"error": "unsupported_grant_type"})
                return
        except Exception:
            self._diag("token_exchange", "failed", started)
            _json(handler, 400, {"error": "invalid_grant"})
            return
        response = {
            "access_token": access,
            "token_type": "Bearer",
            "expires_in": max(0, int(access_exp - time.time())),
            "scope": "v5",
        }
        if refresh:
            response["refresh_token"] = refresh
        _json(handler, 200, response)
        self._diag("token_exchange", "success", started)

    @staticmethod
    def _authorize_diag(params, client_found, result, reason, started):
        # Diagnostic metadata only: presence, lengths, and match booleans.
        # Never log parameter values (state/code/token/secret/client data).
        def present(name):
            return str(bool(_first(params, name))).lower()

        def length(name):
            return len(_first(params, name))

        scope_ok = _first(params, "scope", "v5").split() == ["v5"]
        _oauth_log.info(
            "oauth_diag stage=authorize_get result=%s reason=%s "
            "client_found=%s client_id_present=%s client_id_len=%d "
            "redirect_uri_present=%s redirect_uri_len=%d "
            "response_type_present=%s response_type_len=%d response_type_ok=%s "
            "state_present=%s state_len=%d "
            "resource_present=%s resource_len=%d resource_match=%s "
            "code_challenge_present=%s code_challenge_len=%d "
            "code_challenge_valid=%s pkce_method_present=%s "
            "pkce_method_len=%d pkce_method_ok=%s "
            "scope_present=%s scope_len=%d scope_ok=%s "
            "duration_ms=%d pid=%d",
            result, reason, str(bool(client_found)).lower(),
            present("client_id"), length("client_id"),
            present("redirect_uri"), length("redirect_uri"),
            present("response_type"), length("response_type"),
            str(_first(params, "response_type") == "code").lower(),
            present("state"), length("state"),
            present("resource"), length("resource"),
            str(_first(params, "resource") == MCP_RESOURCE).lower(),
            present("code_challenge"), length("code_challenge"),
            str(bool(_PKCE_RE.fullmatch(
                _first(params, "code_challenge")))).lower(),
            present("code_challenge_method"),
            length("code_challenge_method"),
            str(_first(params, "code_challenge_method") == "S256").lower(),
            present("scope"), length("scope"), str(scope_ok).lower(),
            max(0, int((time.monotonic() - started) * 1000)), os.getpid())

    @staticmethod
    def _diag(stage, result, started):
        _oauth_log.info("oauth_diag stage=%s result=%s duration_ms=%d pid=%d",
                        stage, result,
                        max(0, int((time.monotonic() - started) * 1000)), os.getpid())

    def _expire_locked(self):
        now = time.time()
        expired = [key for key, value in self._forms.items() if value[0] < now]
        for key in expired:
            value = self._forms.pop(key)
            self._expired_forms[key] = value[0] + AUTH_FORM_SECONDS
        self._expired_forms = {key: value for key, value in self._expired_forms.items()
                               if value >= now}
        self._used_forms = {key: value for key, value in self._used_forms.items()
                            if value >= now}
        self._form_results = {key: value for key, value in self._form_results.items()
                              if value[0] >= now}
        self._codes = {key: value for key, value in self._codes.items()
                       if value["expires_at"] >= now}
