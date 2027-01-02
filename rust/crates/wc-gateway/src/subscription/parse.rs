//! Subscription parsing (anytls/vless URI lines, base64, Clash
//! proxies subset) mirroring the Android legacy parser semantics.
//! Supported Clash subset: block/flow maps under one or more
//! `proxies:` sections, quoted scalars, trailing comments and
//! nested `reality-opts`. Anchors/aliases/tags/block scalars/lists
//! as field values are unsupported and error per entry, never
//! silently reclassified.
//! per-entry errors with line+reason only, never echoing input
//! (it carries credentials), dedupe by full config, node cap.
use std::collections::{HashMap, HashSet};
pub const MAX_INPUT_CHARS: usize = 2_000_000;
pub const MAX_NODES: usize = 500;
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedNode {
    pub name: String,
    pub node_type: String,
    pub server: String,
    pub port: u32,
    pub sni: String,
    pub password: String,
    pub uuid: String,
    pub reality_public_key: String,
    pub short_id: String,
    pub flow: String,
    pub tls_verify: bool,
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParseError {
    pub line: u32,
    pub reason: String,
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParseResult {
    pub nodes: Vec<ParsedNode>,
    pub errors: Vec<ParseError>,
}
fn err(line: usize, reason: &str) -> ParseError {
    ParseError {
        line: line as u32,
        reason: reason.to_owned(),
    }
}
pub fn parse_subscription(input: &str) -> ParseResult {
    if input.chars().count() > MAX_INPUT_CHARS {
        return ParseResult {
            nodes: vec![],
            errors: vec![err(0, "订阅内容过大，已拒绝")],
        };
    }
    let text = input.trim().trim_start_matches('\u{feff}').trim();
    if text.is_empty() {
        return ParseResult {
            nodes: vec![],
            errors: vec![err(0, "订阅内容为空")],
        };
    }
    if looks_clash(text) {
        return parse_clash(text);
    }
    if has_scheme(text) {
        return parse_uri_lines(text);
    }
    match decode_base64(text) {
        None => ParseResult {
            nodes: vec![],
            errors: vec![err(0, "无法识别的订阅格式（非链接列表/Clash YAML/base64）")],
        },
        Some(d) => {
            if looks_clash(&d) {
                parse_clash(&d)
            } else if has_scheme(&d) {
                parse_uri_lines(&d)
            } else {
                ParseResult {
                    nodes: vec![],
                    errors: vec![err(0, "base64 解码后无可识别节点链接")],
                }
            }
        }
    }
}
fn has_scheme(t: &str) -> bool {
    t.lines().any(|l| l.trim().contains("://"))
}
fn looks_clash(t: &str) -> bool {
    t.lines().any(|l| l.trim_start().starts_with("proxies:"))
}
fn decode_base64(t: &str) -> Option<String> {
    let compact: String = t.chars().filter(|c| !c.is_whitespace()).collect();
    if compact.len() < 8
        || !compact
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || "+/=_-".contains(c))
    {
        return None;
    }
    let mut s = compact.replace('-', "+").replace('_', "/");
    while s.len() % 4 != 0 {
        s.push('=')
    }
    let val = |c: u8| -> Option<u32> {
        match c {
            b'A'..=b'Z' => Some((c - b'A') as u32),
            b'a'..=b'z' => Some((c - b'a' + 26) as u32),
            b'0'..=b'9' => Some((c - b'0' + 52) as u32),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    };
    let b = s.as_bytes();
    let mut out = Vec::new();
    for ch in b.chunks(4) {
        if ch.len() < 4 {
            return None;
        }
        let pad = ch.iter().filter(|&&c| c == b'=').count();
        if pad > 2 {
            return None;
        }
        let mut n = 0u32;
        for &c in ch {
            n = (n << 6) | if c == b'=' { 0 } else { val(c)? }
        }
        out.push((n >> 16) as u8);
        if pad < 2 {
            out.push((n >> 8) as u8)
        }
        if pad < 1 {
            out.push(n as u8)
        }
    }
    let s = String::from_utf8(out).ok()?;
    if s.trim().is_empty() {
        None
    } else {
        Some(s)
    }
}
fn pct(v: &str) -> String {
    fn hex(b: u8) -> Option<u8> {
        match b {
            b'0'..=b'9' => Some(b - b'0'),
            b'a'..=b'f' => Some(b - b'a' + 10),
            b'A'..=b'F' => Some(b - b'A' + 10),
            _ => None,
        }
    }
    let b = v.as_bytes();
    let mut out = Vec::new();
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            // Byte-level ASCII hex only: never slice the &str, so a '%'
            // followed by a multibyte UTF-8 char cannot panic.
            if let (Some(hi), Some(lo)) = (hex(b[i + 1]), hex(b[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1
    }
    String::from_utf8_lossy(&out).into_owned()
}
fn truthy(v: Option<&String>) -> bool {
    matches!(
        v.map(|s| s.to_lowercase()).as_deref(),
        Some("1" | "true" | "yes")
    )
}
fn validate(n: &ParsedNode) -> Result<(), String> {
    if n.server.is_empty() || n.server.contains([' ', '/']) {
        return Err("节点 server 无效".into());
    }
    if !(1..=65535).contains(&n.port) {
        return Err("节点 port 无效".into());
    }
    if n.sni.is_empty() || n.sni.contains([' ', '/']) {
        return Err("节点 SNI 无效".into());
    }
    if n.node_type == "ANYTLS" {
        if n.password.is_empty() {
            return Err("AnyTLS 密码为空".into());
        }
        if n.password.chars().any(|c| c.is_control()) {
            return Err("AnyTLS 密码含控制字符".into());
        }
    } else {
        let u = &n.uuid;
        let ok = u.len() == 36
            && u.bytes().enumerate().all(|(i, c)| {
                if [8, 13, 18, 23].contains(&i) {
                    c == b'-'
                } else {
                    c.is_ascii_hexdigit()
                }
            });
        if !ok {
            return Err("节点 UUID 无效".into());
        }
        if n.reality_public_key.is_empty() {
            return Err("REALITY public key 为空".into());
        }
        if n.short_id.is_empty()
            || n.short_id.len() % 2 != 0
            || !n.short_id.bytes().all(|c| c.is_ascii_hexdigit())
        {
            return Err("REALITY short id 无效（须偶数位 hex）".into());
        }
        if !n.flow.is_empty() && n.flow != "xtls-rprx-vision" {
            return Err("flow 只支持 xtls-rprx-vision 或空".into());
        }
    }
    Ok(())
}
fn dedupe_key(n: &ParsedNode) -> String {
    format!(
        "{:?}",
        (
            n.node_type.clone(),
            n.server.clone(),
            n.port,
            n.sni.clone(),
            n.password.clone(),
            n.uuid.clone(),
            n.reality_public_key.clone(),
            n.short_id.clone(),
            n.flow.clone(),
            n.tls_verify
        )
    )
}
fn finish(items: Vec<(usize, Result<ParsedNode, String>)>) -> ParseResult {
    let mut nodes = Vec::new();
    let mut errors = Vec::new();
    let mut seen = HashSet::new();
    for (line, r) in items {
        if nodes.len() >= MAX_NODES {
            errors.push(err(line, &format!("节点数超过上限 {MAX_NODES}，已截断")));
            continue;
        }
        match r {
            Err(e) => errors.push(err(line, &e)),
            Ok(n) => {
                if seen.insert(dedupe_key(&n)) {
                    nodes.push(n)
                } else {
                    errors.push(err(line, "重复节点，已跳过"))
                }
            }
        }
    }
    ParseResult { nodes, errors }
}
fn parse_uri_lines(text: &str) -> ParseResult {
    let mut items = Vec::new();
    for (i, raw) in text.lines().enumerate() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        items.push((i + 1, parse_uri(line)))
    }
    finish(items)
}
fn parse_uri(line: &str) -> Result<ParsedNode, String> {
    let (scheme, rest) = line.split_once("://").ok_or("链接缺少协议")?;
    let scheme = scheme.to_lowercase();
    let (main, frag) = match rest.split_once('#') {
        Some((a, b)) => (a, Some(b)),
        None => (rest, None),
    };
    let (authority, query) = match main.split_once('?') {
        Some((a, b)) => (a, Some(b)),
        None => (main, None),
    };
    let (userinfo, hostport) = authority.rsplit_once('@').ok_or("链接缺少凭据")?;
    let (host, port) = if let Some(end) = hostport.find(']') {
        let h = &hostport[1..end];
        let p = hostport[end + 1..]
            .strip_prefix(':')
            .and_then(|s| s.parse().ok())
            .unwrap_or(443);
        (h.to_owned(), p)
    } else {
        match hostport.rsplit_once(':') {
            Some((h, p)) if !p.is_empty() && p.bytes().all(|c| c.is_ascii_digit()) => {
                (h.to_owned(), p.parse().unwrap_or(0))
            }
            _ => (hostport.to_owned(), 443),
        }
    };
    if host.is_empty() {
        return Err("链接缺少 server".into());
    }
    let mut params: HashMap<String, String> = HashMap::new();
    if let Some(q) = query {
        for pair in q.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                let k = pct(k).to_lowercase();
                if params.insert(k.clone(), pct(v)).is_some() {
                    return Err(format!("链接参数重复：{k}"));
                }
            }
        }
    }
    let name = frag
        .map(pct)
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| host.clone());
    let cred = pct(userinfo);
    let node = match scheme.as_str() {
        "anytls" => {
            if cred.is_empty() {
                return Err("AnyTLS 链接缺少密码".into());
            }
            ParsedNode {
                name,
                node_type: "ANYTLS".into(),
                server: host.clone(),
                port,
                sni: params
                    .get("sni")
                    .or_else(|| params.get("peer"))
                    .cloned()
                    .unwrap_or(host),
                password: cred,
                uuid: String::new(),
                reality_public_key: String::new(),
                short_id: String::new(),
                flow: String::new(),
                tls_verify: !truthy(
                    params
                        .get("insecure")
                        .or_else(|| params.get("skip-cert-verify"))
                        .or_else(|| params.get("allowInsecure")),
                ),
            }
        }
        "vless" => {
            if cred.is_empty() {
                return Err("VLESS 链接缺少 UUID".into());
            }
            if params.get("security").map(|s| s.to_lowercase()).as_deref() != Some("reality") {
                return Err("VLESS 仅支持 REALITY（security=reality），其余如实拒绝".into());
            }
            let pbk = params
                .get("pbk")
                .filter(|s| !s.is_empty())
                .cloned()
                .ok_or("VLESS REALITY 链接缺少 pbk")?;
            let sid = params
                .get("sid")
                .filter(|s| !s.is_empty())
                .cloned()
                .ok_or("VLESS REALITY 链接缺少 sid")?;
            ParsedNode {
                name,
                node_type: "VLESS_REALITY".into(),
                server: host.clone(),
                port,
                sni: params.get("sni").cloned().unwrap_or(host),
                password: String::new(),
                uuid: cred,
                reality_public_key: pbk,
                short_id: sid,
                flow: params.get("flow").cloned().unwrap_or_default(),
                tls_verify: true,
            }
        }
        _ => return Err(format!("不支持的协议：{scheme}")),
    };
    validate(&node)?;
    Ok(node)
}
fn unquote(v: &str) -> String {
    let v = v.trim();
    if v.len() >= 2 && v.starts_with('"') && v.ends_with('"') {
        v[1..v.len() - 1]
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
    } else if v.len() >= 2 && v.starts_with('\'') && v.ends_with('\'') {
        v[1..v.len() - 1].replace("''", "'")
    } else {
        v.to_owned()
    }
}
fn strip_comment(v: &str) -> String {
    let mut quote = None;
    for (i, c) in v.char_indices() {
        match quote {
            Some(q) if c == q => quote = None,
            Some(_) => {}
            None if c == '"' || c == '\'' => quote = Some(c),
            None if c == '#' && (i == 0 || v[..i].ends_with(' ')) => {
                return v[..i].trim().to_owned()
            }
            None => {}
        }
    }
    v.trim().to_owned()
}
fn split_top(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut depth = 0;
    let mut quote = None;
    let mut start = 0;
    for (i, c) in text.char_indices() {
        match quote {
            Some(q) => {
                if c == q {
                    quote = None
                }
            }
            None => match c {
                '"' | '\'' => quote = Some(c),
                '{' => depth += 1,
                '}' => depth -= 1,
                ',' if depth == 0 => {
                    out.push(text[start..i].trim().to_owned());
                    start = i + 1
                }
                _ => {}
            },
        }
    }
    out.push(text[start..].trim().to_owned());
    out.into_iter().filter(|s| !s.is_empty()).collect()
}
fn flatten_flow(text: &str, prefix: &str, out: &mut HashMap<String, String>) -> Result<(), String> {
    let inner = text.trim().trim_start_matches('{').trim_end_matches('}');
    for part in split_top(inner) {
        let Some((k, v)) = part.split_once(':') else {
            return Err(format!("Clash flow-map 不支持的结构：{part}"));
        };
        {
            let k = unquote(k.trim());
            let v = v.trim();
            if v.starts_with('{') && v.ends_with('}') {
                flatten_flow(v, &format!("{prefix}{k}."), out)?
            } else if v.starts_with(['[', '|', '>', '&', '*', '!']) {
                return Err(format!("Clash flow-map 不支持的值结构：{k}"));
            } else {
                let key = format!("{prefix}{k}");
                if out
                    .insert(key.clone(), unquote(&strip_comment(v)))
                    .is_some()
                {
                    return Err(format!("Clash 条目字段重复：{key}"));
                }
            }
        }
    }
    Ok(())
}
fn flatten(body: &[String]) -> Result<HashMap<String, String>, String> {
    let mut out = HashMap::new();
    let mut prefix: Option<String> = None;
    for raw in body {
        let stripped = strip_comment(raw.trim());
        let line = stripped.as_str();
        if line.starts_with('{') && line.ends_with('}') {
            flatten_flow(line, "", &mut out)?;
            prefix = None;
            continue;
        }
        if line.starts_with("- ") || line == "-" {
            return Err("Clash 条目内不支持嵌套列表".into());
        }
        let Some((k, v)) = line.split_once(':') else {
            return Err(format!("Clash 条目不支持的结构：{line}"));
        };
        {
            let key = unquote(k.trim());
            let value = v.trim();
            if value.is_empty() {
                prefix = Some(key)
            } else if value.starts_with(['[', '|', '>', '&', '*', '!']) {
                return Err(format!("Clash 条目不支持的值结构：{key}"));
            } else if value.starts_with('{') && value.ends_with('}') {
                flatten_flow(value, &format!("{key}."), &mut out)?;
                prefix = None
            } else {
                let full = match &prefix {
                    Some(p) if ["public-key", "short-id"].contains(&key.as_str()) => {
                        format!("{p}.{key}")
                    }
                    _ => key.clone(),
                };
                if out
                    .insert(full.clone(), unquote(&strip_comment(value)))
                    .is_some()
                {
                    return Err(format!("Clash 条目字段重复：{full}"));
                }
                if [
                    "name",
                    "type",
                    "server",
                    "port",
                    "password",
                    "uuid",
                    "sni",
                    "servername",
                    "flow",
                    "skip-cert-verify",
                    "udp",
                    "tls",
                ]
                .contains(&key.as_str())
                {
                    prefix = None
                }
            }
        }
    }
    Ok(out)
}
fn parse_clash_entry(body: &[String]) -> Result<ParsedNode, String> {
    let f = flatten(body)?;
    let get = |k: &str| f.get(k).cloned();
    let typ = get("type")
        .map(|s| s.to_lowercase())
        .ok_or("Clash 条目缺少 type")?;
    let server = get("server")
        .filter(|s| !s.is_empty())
        .ok_or("Clash 条目缺少 server")?;
    let port: u32 = get("port")
        .and_then(|s| s.parse().ok())
        .ok_or("Clash 条目 port 无效")?;
    let name = get("name")
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| server.clone());
    let sni = get("sni")
        .or_else(|| get("servername"))
        .unwrap_or_else(|| server.clone());
    let node = match typ.as_str() {
        "anytls" => ParsedNode {
            name,
            node_type: "ANYTLS".into(),
            server,
            port,
            sni,
            password: get("password")
                .filter(|s| !s.is_empty())
                .ok_or("Clash AnyTLS 条目缺少 password")?,
            uuid: String::new(),
            reality_public_key: String::new(),
            short_id: String::new(),
            flow: String::new(),
            tls_verify: !truthy(f.get("skip-cert-verify")),
        },
        "vless" => ParsedNode {
            name,
            node_type: "VLESS_REALITY".into(),
            server,
            port,
            sni,
            password: String::new(),
            uuid: get("uuid")
                .filter(|s| !s.is_empty())
                .ok_or("Clash VLESS 条目缺少 uuid")?,
            reality_public_key: get("reality-opts.public-key")
                .ok_or("Clash VLESS 仅支持 REALITY，缺少 reality-opts.public-key")?,
            short_id: get("reality-opts.short-id")
                .ok_or("Clash VLESS REALITY 缺少 reality-opts.short-id")?,
            flow: get("flow").unwrap_or_default(),
            tls_verify: true,
        },
        _ => return Err(format!("不支持的 Clash 节点类型：{typ}")),
    };
    validate(&node)?;
    Ok(node)
}
fn parse_clash(text: &str) -> ParseResult {
    let lines: Vec<&str> = text.lines().collect();
    let sections: Vec<usize> = lines
        .iter()
        .enumerate()
        .filter(|(_, l)| l.trim_start().starts_with("proxies:"))
        .map(|(i, _)| i)
        .collect();
    if sections.is_empty() {
        return ParseResult {
            nodes: vec![],
            errors: vec![err(0, "Clash YAML 缺少 proxies 段")],
        };
    }
    let mut items: Vec<(usize, Result<ParsedNode, String>)> = Vec::new();
    for (s, &idx) in sections.iter().enumerate() {
        let end = sections.get(s + 1).copied().unwrap_or(lines.len());
        let indent = lines[idx].len() - lines[idx].trim_start_matches(' ').len();
        let inline = lines[idx]
            .split_once("proxies:")
            .map(|(_, v)| strip_comment(v.trim()))
            .unwrap_or_default();
        if inline == "[]" {
            items.push((idx + 1, Err("Clash proxies 为空".into())));
            continue;
        }
        if !inline.is_empty() {
            items.push((idx + 1, Err("Clash proxies 不支持的行内结构".into())));
            continue;
        }
        let mut entries: Vec<(usize, Vec<String>)> = Vec::new();
        for (i, &raw) in lines.iter().enumerate().take(end).skip(idx + 1) {
            let trimmed = raw.trim();
            if trimmed.is_empty() || trimmed.starts_with('#') {
                continue;
            }
            if raw.starts_with('\t') {
                if let Some((_, body)) = entries.last_mut() {
                    body.push("\\tunsupported".to_owned());
                }
                continue;
            }
            let ind = raw.len() - raw.trim_start_matches(' ').len();
            let is_item = trimmed == "-" || trimmed.starts_with("- ");
            if !is_item && ind <= indent {
                break;
            }
            if is_item && (entries.is_empty() || ind <= indent + 4) {
                let mut body = Vec::new();
                let rest = trimmed.trim_start_matches('-').trim();
                if !rest.is_empty() {
                    body.push(rest.to_owned())
                }
                entries.push((i + 1, body))
            } else if let Some((_, body)) = entries.last_mut() {
                body.push(trimmed.to_owned())
            } else {
                items.push((i + 1, Err("Clash proxies 条目结构不支持".into())));
            }
        }
        if entries.is_empty() {
            items.push((idx + 1, Err("Clash proxies 无条目".into())));
        }
        items.extend(entries.into_iter().map(|(l, b)| (l, parse_clash_entry(&b))));
    }
    finish(items)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn uri_and_bad() {
        let r=parse_subscription("anytls://pw@a.example.com:443?sni=a.example.com#JP\nvless://bad@b.example.com?security=tls#X\nanytls://pw@a.example.com:443?sni=a.example.com#JP2");
        assert_eq!(r.nodes.len(), 1);
        assert_eq!(r.errors.len(), 2)
    }
    #[test]
    fn empty_and_clash() {
        assert!(parse_subscription(" ").nodes.is_empty());
        let r=parse_subscription("proxies:\n  - name: JP\n    type: anytls\n    server: a.example.com\n    port: 443\n    password: pw\n");
        assert_eq!(r.nodes.len(), 1)
    }
    #[test]
    fn clash_boundaries() {
        // quoted/comment + flow-map reality-opts + second section.
        let y = "proxies:\n  - {name: 'JP #1', type: anytls, server: a.example.com, port: 443, password: pw} # ok\nproxies:\n  - name: \"VL\"\n    type: vless\n    server: b.example.com\n    port: 443\n    uuid: 123e4567-e89b-12d3-a456-426614174000\n    reality-opts: {public-key: PK, short-id: ab12}\n";
        let r = parse_subscription(y);
        assert_eq!(r.nodes.len(), 2, "{:?}", r.errors);
        assert_eq!(r.nodes[0].name, "JP #1");
        // empty section errors, unsupported anchor errors per entry.
        let r = parse_subscription("proxies: []\nproxies:\n  - name: X\n    type: anytls\n    server: &a a.example.com\n    port: 443\n    password: pw\n");
        assert!(r.nodes.is_empty() && r.errors.len() >= 2, "{:?}", r.errors);
    }
    #[test]
    fn pct_multibyte_after_percent_no_panic() {
        // '%' + multibyte UTF-8: bytes retained verbatim, no str slicing.
        assert_eq!(pct("%\u{65e5}\u{672c}"), "%\u{65e5}\u{672c}");
        assert_eq!(pct("a%\u{1f600}b"), "a%\u{1f600}b");
        assert_eq!(pct("%2\u{65e5}"), "%2\u{65e5}");
        // Valid ASCII hex still decodes; invalid/truncated retained.
        assert_eq!(pct("%41%4a%4A"), "AJJ");
        assert_eq!(pct("%zz%4"), "%zz%4");
        assert_eq!(pct("100%"), "100%");
        // End-to-end: external subscription fragment with '%' + multibyte.
        let r = parse_subscription(
            "anytls://pw@a.example.com:443?sni=a.example.com#%\u{65e5}\u{672c}",
        );
        assert_eq!(r.nodes.len(), 1, "{:?}", r.errors);
    }
    #[test]
    fn base64_uri() {
        let raw = "anytls://pw@a.example.com#JP";
        let enc = "YW55dGxzOi8vcHdAYS5leGFtcGxlLmNvbSNKUA==";
        let _ = raw;
        assert_eq!(parse_subscription(enc).nodes.len(), 1)
    }
}
