"""Unified custom web-seat site definitions.

One provider account is one stable platform seat.  Devices are only
instances of that seat; a site definition therefore contains no login
state and no password.  Known providers are presets for the same custom
site form: they prefill a name/URL and select a driver definition, but do
not create a separate identity model.
"""

from __future__ import annotations

import hashlib
import ipaddress
import re
import unicodedata
from urllib.parse import urlsplit, urlunsplit


class WebSeatSiteError(ValueError):
    pass


# ``verified`` means the driver definition is the one already exercised by
# the existing embedded/bridge implementation.  Definition-layer presets
# are deliberately marked unverified where no embedded driver has passed a
# real send/extract/completion round in this repository.
PRESETS = (
    {
        "provider_id": "claude",
        "name": "Claude",
        "hosts": ("claude.ai",),
        "entry_url": "https://claude.ai/new",
        "driver_id": "claude-web",
        "seat_id": "claude-web",
        "verified": True,
        "region": "北美",
        "verification_level": "verified_driver",
    },
    {
        "provider_id": "gemini",
        "name": "Gemini",
        "hosts": ("gemini.google.com",),
        "entry_url": "https://gemini.google.com/app",
        "driver_id": "gemini-web",
        "seat_id": "gemini-web",
        "verified": False,
        "connector_verified": True,
        "region": "北美",
        "verification_level": "connector_verified_embedded_unverified",
    },
    {
        "provider_id": "gpt",
        "name": "GPT Chat",
        "hosts": ("chatgpt.com", "chat.openai.com"),
        "entry_url": "https://chatgpt.com/",
        "driver_id": "gpt-web",
        "seat_id": "gpt-web",
        "verified": False,
        "region": "北美",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "meta",
        "name": "Meta AI",
        "hosts": ("meta.ai", "www.meta.ai"),
        "entry_url": "https://www.meta.ai/",
        "driver_id": "meta-web",
        "seat_id": "meta-web",
        "verified": False,
        "region": "北美",
        "verification_level": "candidate_unverified",
        # No verified custom-MCP connector: chat/review replies only
        # until a connector proves claim/report/submit.
        "connector_verified": False,
    },
    {
        "provider_id": "grok",
        "name": "Grok",
        "hosts": ("grok.com",),
        "entry_url": "https://grok.com/",
        "driver_id": "grok-web",
        "seat_id": "grok-web",
        "verified": False,
        "region": "北美",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "doubao",
        "name": "豆包",
        "hosts": ("doubao.com", "www.doubao.com"),
        "entry_url": "https://www.doubao.com/chat/",
        "driver_id": "doubao-web",
        "seat_id": "doubao-web",
        "verified": False,
        "region": "中国",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "qwen",
        "name": "千问",
        "hosts": ("qianwen.com", "tongyi.aliyun.com"),
        "entry_url": "https://www.qianwen.com/",
        "driver_id": "qwen-web",
        "seat_id": "qwen-web",
        "verified": False,
        "region": "中国",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "kimi",
        "name": "Kimi",
        "hosts": ("kimi.com", "kimi.moonshot.cn"),
        "entry_url": "https://www.kimi.com/",
        "driver_id": "kimi-web",
        "seat_id": "kimi-web",
        "verified": False,
        "region": "中国",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "deepseek",
        "name": "DeepSeek",
        "hosts": ("chat.deepseek.com", "deepseek.com"),
        "entry_url": "https://chat.deepseek.com/",
        "driver_id": "deepseek-web",
        "seat_id": "deepseek-web",
        "verified": False,
        "region": "中国",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "copilot",
        "name": "Microsoft Copilot",
        "hosts": ('copilot.microsoft.com',),
        "entry_url": "https://copilot.microsoft.com/",
        "driver_id": "copilot-web",
        "seat_id": "copilot-web",
        "verified": False,
        "connector_verified": False,
        "region": "北美",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "perplexity",
        "name": "Perplexity",
        "hosts": ('perplexity.ai', 'www.perplexity.ai'),
        "entry_url": "https://www.perplexity.ai/",
        "driver_id": "perplexity-web",
        "seat_id": "perplexity-web",
        "verified": False,
        "connector_verified": False,
        "region": "北美",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "poe",
        "name": "Poe",
        "hosts": ('poe.com', 'www.poe.com'),
        "entry_url": "https://poe.com/",
        "driver_id": "poe-web",
        "seat_id": "poe-web",
        "verified": False,
        "connector_verified": False,
        "region": "北美",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "pi",
        "name": "Pi",
        "hosts": ('pi.ai', 'www.pi.ai'),
        "entry_url": "https://pi.ai/",
        "driver_id": "pi-web",
        "seat_id": "pi-web",
        "verified": False,
        "connector_verified": False,
        "region": "北美",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "you",
        "name": "You.com",
        "hosts": ('you.com', 'www.you.com'),
        "entry_url": "https://you.com/",
        "driver_id": "you-web",
        "seat_id": "you-web",
        "verified": False,
        "connector_verified": False,
        "region": "北美",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "cohere",
        "name": "Cohere Coral",
        "hosts": ('cohere.com', 'coral.cohere.com', 'chat.cohere.com'),
        "entry_url": "https://cohere.com/coral",
        "driver_id": "cohere-web",
        "seat_id": "cohere-web",
        "verified": False,
        "connector_verified": False,
        "region": "北美",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "mistral",
        "name": "Mistral Le Chat",
        "hosts": ('chat.mistral.ai', 'mistral.ai'),
        "entry_url": "https://chat.mistral.ai/",
        "driver_id": "mistral-web",
        "seat_id": "mistral-web",
        "verified": False,
        "connector_verified": False,
        "region": "欧洲",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "alephalpha",
        "name": "Aleph Alpha",
        "hosts": ('aleph-alpha.com', 'www.aleph-alpha.com'),
        "entry_url": "https://aleph-alpha.com/",
        "driver_id": "alephalpha-web",
        "seat_id": "alephalpha-web",
        "verified": False,
        "connector_verified": False,
        "region": "欧洲",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "huggingchat",
        "name": "HuggingChat",
        "hosts": ('huggingface.co',),
        "entry_url": "https://huggingface.co/chat/",
        "driver_id": "huggingchat-web",
        "seat_id": "huggingchat-web",
        "verified": False,
        "connector_verified": False,
        "region": "欧洲",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "falcon",
        "name": "Falcon / TII",
        "hosts": ('falconllm.tii.ae', 'tii.ae'),
        "entry_url": "https://falconllm.tii.ae/",
        "driver_id": "falcon-web",
        "seat_id": "falcon-web",
        "verified": False,
        "connector_verified": False,
        "region": "中东",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "g42",
        "name": "G42",
        "hosts": ('g42.ai', 'www.g42.ai'),
        "entry_url": "https://www.g42.ai/",
        "driver_id": "g42-web",
        "seat_id": "g42-web",
        "verified": False,
        "connector_verified": False,
        "region": "中东",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "krutrim",
        "name": "Krutrim / Kruti",
        "hosts": ('kruti.ai', 'www.kruti.ai', 'olakrutrim.com', 'chat.olakrutrim.com'),
        "entry_url": "https://www.kruti.ai/",
        "driver_id": "krutrim-web",
        "seat_id": "krutrim-web",
        "verified": False,
        "connector_verified": False,
        "region": "印度",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "sarvam",
        "name": "Sarvam",
        "hosts": ('sarvam.ai', 'www.sarvam.ai'),
        "entry_url": "https://www.sarvam.ai/",
        "driver_id": "sarvam-web",
        "seat_id": "sarvam-web",
        "verified": False,
        "connector_verified": False,
        "region": "印度",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "sakana",
        "name": "Sakana Chat",
        "hosts": ('chat.sakana.ai', 'sakana.ai'),
        "entry_url": "https://chat.sakana.ai/",
        "driver_id": "sakana-web",
        "seat_id": "sakana-web",
        "verified": False,
        "connector_verified": False,
        "region": "日本",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "rinna",
        "name": "rinna",
        "hosts": ('rinna.co.jp', 'www.rinna.co.jp'),
        "entry_url": "https://rinna.co.jp/",
        "driver_id": "rinna-web",
        "seat_id": "rinna-web",
        "verified": False,
        "connector_verified": False,
        "region": "日本",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "clova",
        "name": "NAVER HyperCLOVA X / CLOVA",
        "hosts": ('clovax.naver.com', 'clova.ai', 'www.clova.ai'),
        "entry_url": "https://clovax.naver.com/",
        "driver_id": "clova-web",
        "seat_id": "clova-web",
        "verified": False,
        "connector_verified": False,
        "region": "韩国",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "kakao",
        "name": "Kakao AI",
        "hosts": ('kakao.com', 'www.kakao.com', 'kakaocorp.com'),
        "entry_url": "https://www.kakaocorp.com/",
        "driver_id": "kakao-web",
        "seat_id": "kakao-web",
        "verified": False,
        "connector_verified": False,
        "region": "韩国",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "sea",
        "name": "Sea AI",
        "hosts": ('sea.com', 'www.sea.com'),
        "entry_url": "https://www.sea.com/",
        "driver_id": "sea-web",
        "seat_id": "sea-web",
        "verified": False,
        "connector_verified": False,
        "region": "东南亚",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "ai21",
        "name": "AI21",
        "hosts": ('ai21.com', 'www.ai21.com'),
        "entry_url": "https://www.ai21.com/",
        "driver_id": "ai21-web",
        "seat_id": "ai21-web",
        "verified": False,
        "connector_verified": False,
        "region": "以色列",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "zhipu",
        "name": "智谱清言",
        "hosts": ('chatglm.cn', 'www.chatglm.cn', 'z.ai'),
        "entry_url": "https://chatglm.cn/",
        "driver_id": "zhipu-web",
        "seat_id": "zhipu-web",
        "verified": False,
        "connector_verified": False,
        "region": "中国",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "wenxin",
        "name": "文心一言",
        "hosts": ('yiyan.baidu.com',),
        "entry_url": "https://yiyan.baidu.com/",
        "driver_id": "wenxin-web",
        "seat_id": "wenxin-web",
        "verified": False,
        "connector_verified": False,
        "region": "中国",
        "verification_level": "candidate_unverified",
    },
    {
        "provider_id": "yuanbao",
        "name": "腾讯元宝",
        "hosts": ('yuanbao.tencent.com',),
        "entry_url": "https://yuanbao.tencent.com/",
        "driver_id": "yuanbao-web",
        "seat_id": "yuanbao-web",
        "verified": False,
        "connector_verified": False,
        "region": "中国",
        "verification_level": "candidate_unverified",
    },
)

DUTY_ROLES = {
    # Funk's current default for quota-limited web seats is review.
    "review": {"roles": "review", "tool_profile": "worker_review"},
    "dev": {"roles": "dev,review", "tool_profile": "worker_code"},
    "chat": {"roles": "", "tool_profile": "worker_chat"},
}

_CONTROL_RE = re.compile(r"[\x00-\x1f\x7f]")
_SLUG_RE = re.compile(r"[^a-z0-9]+")


def _clean_text(value, field, maximum, *, required=True):
    if value is None:
        value = ""
    if not isinstance(value, str):
        raise WebSeatSiteError(f"{field} 必须是文本")
    value = unicodedata.normalize("NFKC", value).strip()
    if _CONTROL_RE.search(value):
        raise WebSeatSiteError(f"{field} 不能包含控制字符")
    if required and not value:
        raise WebSeatSiteError(f"{field} 不能为空")
    if len(value) > maximum:
        raise WebSeatSiteError(f"{field} 不能超过 {maximum} 个字符")
    return value


def normalize_url(value, field="入口网址"):
    """Normalize a user-entered chat URL without fetching it.

    The server never dereferences this URL.  Validation still rejects
    credential-bearing and non-web schemes so a synced definition cannot
    smuggle ``javascript:``/``file:``/userinfo tricks to another device.
    Plain HTTP is retained only for loopback/LAN-style hosts; public chat
    sites must use HTTPS.
    """
    raw = _clean_text(value, field, 2048)
    if any(ch.isspace() for ch in raw):
        raise WebSeatSiteError(f"{field} 不能包含空格")
    try:
        parts = urlsplit(raw)
        port = parts.port
    except ValueError as exc:
        raise WebSeatSiteError(f"{field} 格式无效") from exc
    scheme = parts.scheme.lower()
    if scheme not in {"https", "http"}:
        raise WebSeatSiteError(f"{field} 只允许 https://（本机/局域网可用 http://）")
    if parts.username or parts.password:
        raise WebSeatSiteError(f"{field} 不能包含用户名或密码")
    host = (parts.hostname or "").strip().rstrip(".").lower()
    if not host:
        raise WebSeatSiteError(f"{field} 必须带域名")
    try:
        host = host.encode("idna").decode("ascii")
    except UnicodeError as exc:
        raise WebSeatSiteError(f"{field} 域名无效") from exc
    is_loopback = host in {"localhost", "127.0.0.1", "::1"}
    is_private = False
    try:
        address = ipaddress.ip_address(host)
        is_loopback = is_loopback or address.is_loopback
        is_private = address.is_private
        if address.is_link_local or address.is_multicast or address.is_unspecified:
            raise WebSeatSiteError(f"{field} 不能指向链路本地/组播地址")
    except ValueError:
        pass
    if scheme == "http" and not (is_loopback or is_private):
        raise WebSeatSiteError(f"{field} 公网站点必须使用 https://")
    if port is not None and not (1 <= port <= 65535):
        raise WebSeatSiteError(f"{field} 端口无效")
    default_port = 443 if scheme == "https" else 80
    netloc = f"[{host}]" if ":" in host else host
    if port is not None and port != default_port:
        netloc = f"{netloc}:{port}"
    path = parts.path or "/"
    if not path.startswith("/"):
        path = "/" + path
    # Fragments are local UI state, not part of a synced site definition.
    normalized = urlunsplit((scheme, netloc, path, parts.query, ""))
    origin = f"{scheme}://{netloc}"
    return normalized, origin, host


def detect_preset(host):
    host = (host or "").lower().rstrip(".")
    for preset in PRESETS:
        for known in preset["hosts"]:
            if host == known or host.endswith("." + known):
                return dict(preset)
    return None


def _account_key(account_label):
    return unicodedata.normalize("NFKC", account_label or "").strip().casefold()


def stable_seat_id(provider_id, origin, account_label, preset=None):
    label_key = _account_key(account_label)
    if preset and not label_key:
        return preset["seat_id"]
    if provider_id and provider_id != "custom":
        base = f"{provider_id}-web"
    else:
        host = urlsplit(origin).hostname or "site"
        slug = _SLUG_RE.sub("-", host).strip("-")[:40] or "site"
        base = f"web-{slug}"
    if not label_key:
        # Unknown sites still need a collision-resistant stable id; the
        # same origin on every device derives the same seat.
        digest = hashlib.sha256(origin.encode("utf-8")).hexdigest()[:8]
        return f"{base}-{digest}"
    digest = hashlib.sha256(
        f"{origin}\n{label_key}".encode("utf-8")).hexdigest()[:8]
    return f"{base}-{digest}"


def normalize_site(payload):
    if not isinstance(payload, dict):
        raise WebSeatSiteError("站点定义必须是对象")
    entry_url, origin, host = normalize_url(payload.get("entry_url"))
    login_raw = payload.get("login_url")
    if login_raw is None or (isinstance(login_raw, str) and not login_raw.strip()):
        login_url = entry_url
    else:
        login_url, login_origin, _ = normalize_url(login_raw, "登录网址")
        # A login page may legitimately be on an IdP origin.  Keep it as
        # data only; drivers must still start from the entry origin and
        # follow the site's own login flow.
        _ = login_origin
    preset = detect_preset(host)
    provider_id = preset["provider_id"] if preset else "custom"
    name = _clean_text(
        payload.get("name") or (preset or {}).get("name") or host,
        "名称", 80)
    account_label = _clean_text(
        payload.get("account_label") or "", "账号备注", 60, required=False)
    duty_role = _clean_text(
        payload.get("duty_role") or "review", "职责", 20).lower()
    if duty_role not in DUTY_ROLES:
        raise WebSeatSiteError("职责只能是 review、dev 或 chat")
    driver_id = preset["driver_id"] if preset else "generic-web"
    seat_id = stable_seat_id(provider_id, origin, account_label, preset)
    site_key = hashlib.sha256(
        f"{origin}\n{_account_key(account_label)}".encode("utf-8")
    ).hexdigest()
    display_name = name if name.endswith("（网页版）") else f"{name}（网页版）"
    if account_label:
        display_name = f"{display_name} · {account_label}"
    return {
        "seat_id": seat_id,
        "site_key": site_key,
        "name": name,
        "display_name": display_name,
        "entry_url": entry_url,
        "login_url": login_url,
        "origin": origin,
        "provider_id": provider_id,
        "driver_id": driver_id,
        "driver_verified": bool(preset and preset["verified"]),
        # Eight first-batch presets are not a cap.  Every site, preset or
        # custom, starts observe-only until its own login/send/extract/
        # completion gates pass on that device/account instance.
        "readiness": "ready" if preset and preset["verified"] else "observe_only",
        "required_gates": ("login", "send", "extract", "completion"),
        "connector_verified": bool(preset and preset.get("connector_verified", False)),
        "region": (preset or {}).get("region", "自定义"),
        "verification_level": (preset or {}).get(
            "verification_level", "candidate_unverified"),
        "account_label": account_label,
        "duty_role": duty_role,
        "roles": DUTY_ROLES[duty_role]["roles"],
        "tool_profile": DUTY_ROLES[duty_role]["tool_profile"],
        "preset": preset,
    }
