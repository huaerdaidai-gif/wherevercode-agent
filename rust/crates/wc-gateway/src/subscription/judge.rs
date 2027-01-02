//! Whole-gateway judgments beyond `decide`: node selection /
//! health / ranking, full route decision, rule import parsing,
//! TLS probe plan and public-address judgment. Pure logic.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SelectionNode {
    pub id: String,
    pub name: String,
    pub latency_ms: Option<u32>,
    pub consecutive_failures: u32,
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SelectionDecision {
    pub selected_id: Option<String>,
    pub reason: String,
    pub ranked_ids: Vec<String>,
    pub healthy_ids: Vec<String>,
    pub all_unreachable: bool,
}
pub fn judge_selection(
    nodes: &[SelectionNode],
    manual_id: Option<&str>,
    current_id: Option<&str>,
    failed_current: bool,
) -> SelectionDecision {
    // Single health predicate: failures>=3 is unhealthy even with stale latency.
    let healthy = |n: &SelectionNode| n.latency_ms.is_some() && n.consecutive_failures < 3;
    let mut ranked: Vec<&SelectionNode> = nodes.iter().collect();
    ranked.sort_by(|a, b| {
        healthy(b)
            .cmp(&healthy(a))
            .then(
                a.latency_ms
                    .unwrap_or(u32::MAX)
                    .cmp(&b.latency_ms.unwrap_or(u32::MAX)),
            )
            .then(a.name.cmp(&b.name))
    });
    let ranked_ids = ranked.iter().map(|n| n.id.clone()).collect();
    let healthy_ids = nodes
        .iter()
        .filter(|n| healthy(n))
        .map(|n| n.id.clone())
        .collect();
    let reachable = |id: Option<&str>| {
        id.and_then(|i| nodes.iter().find(|n| n.id == i))
            .filter(|n| healthy(n))
            .and_then(|n| n.latency_ms.map(|l| (n, l)))
    };
    let fastest = nodes
        .iter()
        .filter(|n| healthy(n))
        .filter(|n| !(failed_current && Some(n.id.as_str()) == current_id))
        .filter_map(|n| n.latency_ms.map(|l| (n, l)))
        .min_by_key(|(_, l)| *l);
    let (selected, reason, all) = match fastest {
        None => (current_id.map(str::to_owned), "KEEP_CURRENT".into(), true),
        Some((fast, fast_lat)) => {
            if failed_current {
                (Some(fast.id.clone()), "FAILOVER".into(), false)
            } else if let Some(manual) = manual_id.filter(|m| nodes.iter().any(|n| n.id == *m)) {
                if reachable(Some(manual)).is_some() {
                    (
                        Some(manual.to_owned()),
                        if current_id == Some(manual) {
                            "MANUAL".into()
                        } else {
                            "MANUAL_RECOVERY".into()
                        },
                        false,
                    )
                } else {
                    (Some(fast.id.clone()), "FAILOVER".into(), false)
                }
            } else {
                match reachable(current_id) {
                    None => (
                        Some(fast.id.clone()),
                        if current_id.is_none() {
                            "AUTO_FASTEST".into()
                        } else {
                            "FAILOVER".into()
                        },
                        false,
                    ),
                    Some((cur, cur_lat)) => {
                        let hyst = (cur_lat / 5).max(30);
                        if fast.id != cur.id && fast_lat + hyst < cur_lat {
                            (Some(fast.id.clone()), "AUTO_FASTEST".into(), false)
                        } else {
                            (Some(cur.id.clone()), "KEEP_CURRENT".into(), false)
                        }
                    }
                }
            }
        }
    };
    SelectionDecision {
        selected_id: selected,
        reason,
        ranked_ids,
        healthy_ids,
        all_unreachable: all,
    }
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CustomRule {
    pub rule_type: String,
    pub value: String,
    pub action: String,
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RouteDecision {
    pub route: String,
    pub rule: String,
}
fn norm_host(h: &str) -> String {
    h.trim()
        .to_lowercase()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .trim_end_matches('.')
        .to_owned()
}
fn suffix_hit<'a>(h: &str, list: &'a [String]) -> Option<&'a str> {
    list.iter()
        .find(|s| h == *s || h.ends_with(&format!(".{s}")))
        .map(|s| s.as_str())
}
fn parse_ipv4(h: &str) -> Option<[u8; 4]> {
    let p: Vec<&str> = h.split('.').collect();
    if p.len() != 4 {
        return None;
    }
    let mut o = [0; 4];
    for i in 0..4 {
        if p[i].is_empty() || p[i].len() > 3 || !p[i].bytes().all(|c| c.is_ascii_digit()) {
            return None;
        }
        o[i] = p[i].parse().ok()?
    }
    Some(o)
}
fn ip_in_cidr(h: &str, cidr: &str) -> bool {
    let Some((net, prefix)) = cidr.split_once('/') else {
        return false;
    };
    if net.ends_with('.') {
        return false;
    }
    let (Some(ip), Some(n), Ok(p)) = (parse_ipv4(h), parse_ipv4(net), prefix.parse::<u32>()) else {
        return false;
    };
    if p > 32 {
        return false;
    }
    let mask = if p == 0 { 0 } else { u32::MAX << (32 - p) };
    u32::from_be_bytes(ip) & mask == u32::from_be_bytes(n) & mask
}
fn valid_domain(d: &str) -> bool {
    !d.is_empty()
        && d.len() <= 253
        && d.split('.').all(|l| {
            !l.is_empty()
                && l.len() <= 63
                && !l.starts_with('-')
                && !l.ends_with('-')
                && l.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
        })
}
fn rule_matches(r: &CustomRule, h: &str) -> bool {
    match r.rule_type.as_str() {
        "DOMAIN" => h == norm_host(&r.value).trim_start_matches('.'),
        "DOMAIN_SUFFIX" => {
            let v = norm_host(&r.value)
                .trim_start_matches("*.")
                .trim_start_matches('.')
                .to_owned();
            valid_domain(&v) && (h == v || h.ends_with(&format!(".{v}")))
        }
        "DOMAIN_KEYWORD" => {
            let k = r.value.trim().to_lowercase();
            !k.is_empty()
                && !k.chars().any(|c| c.is_whitespace() || ",/*".contains(c))
                && parse_ipv4(h).is_none()
                && h.contains(&k)
        }
        "IP_CIDR" => ip_in_cidr(h, &r.value),
        _ => false,
    }
}
#[derive(Debug)]
pub struct RouteTables<'a> {
    pub bytedance: &'a [String],
    pub cn: &'a [String],
    pub foreign: &'a [String],
    pub ad: &'a [String],
}
pub fn judge_route(
    host: &str,
    cn_direct: bool,
    foreign_node: bool,
    ad_block: bool,
    custom: &[CustomRule],
    t: &RouteTables,
) -> RouteDecision {
    let h = norm_host(host);
    let d = |route: &str, rule: String| RouteDecision {
        route: route.into(),
        rule,
    };
    if h.is_empty() {
        return d("NODE", "final:NODE(empty-host)".into());
    }
    if h == "localhost"
        || h.ends_with(".local")
        || h.ends_with(".ts.net")
        || h == "cococolo.xyz"
        || h.ends_with(".cococolo.xyz")
    {
        return d("BYPASS", format!("builtin:bypass:{h}"));
    }
    if let Some(b) = parse_ipv4(&h) {
        let (a, c) = (b[0], b[1]);
        if a == 127
            || a == 10
            || (a == 172 && (16..=31).contains(&c))
            || (a == 192 && c == 168)
            || (a == 100 && (64..=127).contains(&c))
            || a == 0
            || (a == 169 && c == 254)
        {
            return d("BYPASS", format!("builtin:bypass:{h}"));
        }
    }
    if h.contains(':') {
        return if is_private_ipv6(&h) {
            d("BYPASS", format!("builtin:bypass:{h}"))
        } else {
            d("NODE", "final:NODE(ipv6)".into())
        };
    }
    if let Some(r) = custom.iter().find(|r| rule_matches(r, &h)) {
        let route = match r.action.as_str() {
            "DIRECT" => "DIRECT",
            "REJECT" => "REJECT",
            _ => "NODE",
        };
        return d(
            route,
            format!(
                "custom:{},{},{}",
                r.rule_type.replace('_', "-"),
                r.value,
                r.action
            ),
        );
    }
    if let Some(s) = suffix_hit(&h, t.bytedance) {
        return d("DOUBAO_DIRECT", format!("builtin:bytedance-direct:{s}"));
    }
    if ad_block {
        if let Some(s) = suffix_hit(&h, t.ad) {
            return d("REJECT", format!("builtin:ad-block:{s}"));
        }
    }
    let cn = suffix_hit(&h, t.cn)
        .map(str::to_owned)
        .or_else(|| h.ends_with(".cn").then(|| ".cn".to_owned()));
    if let Some(s) = cn {
        return if cn_direct {
            d("DIRECT", format!("builtin:cn-direct:{s}"))
        } else {
            d("NODE", format!("builtin:cn-direct-off:{s}"))
        };
    }
    if let Some(s) = suffix_hit(&h, t.foreign) {
        return if foreign_node {
            d("NODE", format!("builtin:foreign-node:{s}"))
        } else {
            d("DIRECT", format!("builtin:foreign-node-off:{s}"))
        };
    }
    d("NODE", "final:NODE".into())
}
pub fn is_private_ipv6(h: &str) -> bool {
    let h = h.to_lowercase();
    if h == "::1" || h == "::" {
        return true;
    }
    if let Some(v4) = h.strip_prefix("::ffff:") {
        if let Some(b) = parse_ipv4(v4) {
            return b[0] == 127
                || b[0] == 10
                || (b[0] == 172 && (16..=31).contains(&b[1]))
                || (b[0] == 192 && b[1] == 168)
                || (b[0] == 100 && (64..=127).contains(&b[1]))
                || b[0] == 0
                || (b[0] == 169 && b[1] == 254);
        }
    }
    let first = h.split(':').next().unwrap_or("");
    let Ok(v) = u32::from_str_radix(if first.is_empty() { "0" } else { first }, 16) else {
        return false;
    };
    (v & 0xfe00) == 0xfc00 || (v & 0xffc0) == 0xfe80
}
/// IANA IPv4 special-purpose ranges that are not globally reachable
/// (auditable CIDR table). 192.0.0.0/24 is denied whole, including
/// its few global anycast exceptions, and 192.88.99.0/24 (deprecated
/// 6to4 relay) likewise: this gate fails closed. Global special
/// ranges 192.31.196.0/24, 192.52.193.0/24 and 192.175.48.0/24
/// stay public. Android GatewayProbe mirrors this exact table.
const NON_GLOBAL_IPV4: &[([u8; 4], u8)] = &[
    ([0, 0, 0, 0], 8),       // "this host on this network"
    ([10, 0, 0, 0], 8),      // private
    ([100, 64, 0, 0], 10),   // shared address space (CGNAT)
    ([127, 0, 0, 0], 8),     // loopback
    ([169, 254, 0, 0], 16),  // link-local
    ([172, 16, 0, 0], 12),   // private
    ([192, 0, 0, 0], 24),    // IETF protocol assignments (incl. 192.0.0.8)
    ([192, 0, 2, 0], 24),    // TEST-NET-1 documentation
    ([192, 88, 99, 0], 24),  // deprecated 6to4 relay anycast
    ([192, 168, 0, 0], 16),  // private
    ([198, 18, 0, 0], 15),   // benchmarking
    ([198, 51, 100, 0], 24), // TEST-NET-2 documentation
    ([203, 0, 113, 0], 24),  // TEST-NET-3 documentation
    ([224, 0, 0, 0], 4),     // multicast
    ([240, 0, 0, 0], 4),     // reserved (incl. 255.255.255.255)
];
fn is_public_ipv4(b: [u8; 4]) -> bool {
    let ip = u32::from_be_bytes(b);
    !NON_GLOBAL_IPV4.iter().any(|(net, prefix)| {
        let mask = u32::MAX << (32 - prefix);
        ip & mask == u32::from_be_bytes(*net) & mask
    })
}
/// True only for globally reachable unicast addresses. IPv6 must
/// sit in 2000::/3 global unicast and outside every IANA
/// special-purpose range inside it: 2001::/23 IETF protocol
/// assignments (Teredo, benchmarking 2001:2::/48, ORCHID,
/// AMT, AS112; its few global exceptions are denied too,
/// fail-closed), 2001:db8::/32 documentation, 2002::/16 6to4
/// (embedded IPv4 not trusted) and 3fff::/20 documentation.
/// Everything outside 2000::/3 (loopback, ULA, link-local,
/// multicast, NAT64 64:ff9b::/96 + 64:ff9b:1::/48, discard
/// 100::/64, SRv6 5f00::/16, ...) is not public. IPv4-mapped
/// ::ffff:a.b.c.d is judged by the embedded IPv4 table.
/// Android GatewayProbe mirrors this exact table.
pub fn is_public_address(ip: &str) -> bool {
    let ip = ip.trim().trim_start_matches('[').trim_end_matches(']');
    if let Some(b) = parse_ipv4(ip) {
        // Reject leading zeros: other parsers read them as octal.
        if ip.split('.').any(|p| p.len() > 1 && p.starts_with('0')) {
            return false;
        }
        return is_public_ipv4(b);
    }
    let Ok(addr) = ip.parse::<std::net::Ipv6Addr>() else {
        return false;
    };
    if let Some(v4) = addr.to_ipv4_mapped() {
        return is_public_ipv4(v4.octets());
    }
    let s = addr.segments();
    if s[0] & 0xe000 != 0x2000 {
        return false;
    }
    !(s[0] == 0x2001 && s[1] <= 0x01ff // 2001::/23
        || (s[0] == 0x2001 && s[1] == 0x0db8) // documentation
        || s[0] == 0x2002 // 6to4
        || (s[0] == 0x3fff && s[1] < 0x1000)) // 3fff::/20 documentation
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TlsProbePlan {
    pub sni_host_name: Option<String>,
    pub endpoint_algorithm: Option<String>,
    pub peer_host: String,
}
fn valid_domain_opt(raw: &str) -> Option<String> {
    let h = raw.trim().trim_end_matches('.');
    if h.chars().all(|c| c.is_ascii_digit() || c == '.') {
        return None;
    }
    valid_domain(h).then(|| h.to_owned())
}
fn ip_literal(raw: &str) -> Option<String> {
    let h = raw.trim().trim_start_matches('[').trim_end_matches(']');
    if parse_ipv4(h).is_some() {
        return Some(h.to_owned());
    }
    if h.contains(':')
        && h.bytes()
            .all(|c| c.is_ascii_hexdigit() || c == b':' || c == b'.')
    {
        return Some(h.to_owned());
    }
    None
}
pub fn tls_probe_plan(server: &str, sni: &str, tls_verify: bool) -> TlsProbePlan {
    let (peer, sni_name) = if let Some(d) = valid_domain_opt(sni) {
        (d.clone(), Some(d))
    } else if let Some(ip) = ip_literal(sni) {
        (ip, None)
    } else if let Some(d) = valid_domain_opt(server) {
        (d.clone(), Some(d))
    } else if let Some(ip) = ip_literal(server) {
        (ip, None)
    } else {
        (server.trim().to_owned(), None)
    };
    TlsProbePlan {
        sni_host_name: sni_name,
        endpoint_algorithm: tls_verify.then(|| "HTTPS".into()),
        peer_host: peer,
    }
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RuleImport {
    pub rules: Vec<CustomRule>,
    pub errors: Vec<String>,
}
fn parse_action(s: &str) -> Option<&'static str> {
    match s.trim().to_uppercase().as_str() {
        "DIRECT" => Some("DIRECT"),
        "NODE" | "PROXY" => Some("NODE"),
        "REJECT" | "DROP" | "BLOCK" => Some("REJECT"),
        _ => None,
    }
}
fn make_rule(typ: &str, raw: &str, action: &str) -> Option<CustomRule> {
    let v = match typ {
        "DOMAIN" => {
            let d = norm_host(raw).trim_start_matches('.').to_owned();
            valid_domain(&d).then_some(d)?
        }
        "DOMAIN_SUFFIX" => {
            let d = norm_host(raw)
                .trim_start_matches("*.")
                .trim_start_matches('.')
                .to_owned();
            valid_domain(&d).then_some(d)?
        }
        "DOMAIN_KEYWORD" => {
            let k = raw.trim().to_lowercase();
            (!k.is_empty() && !k.chars().any(|c| c.is_whitespace() || ",/*".contains(c)))
                .then_some(k)?
        }
        "IP_CIDR" => {
            let (net, p) = raw.trim().split_once('/')?;
            parse_ipv4(net)?;
            let p: u32 = p.parse().ok()?;
            if p > 32 {
                return None;
            }
            format!("{net}/{p}")
        }
        _ => return None,
    };
    Some(CustomRule {
        rule_type: typ.into(),
        value: v,
        action: action.into(),
    })
}
fn json_strings(line: &str, key: &str) -> Vec<String> {
    let Some(pos) = line.find(&format!("\"{key}\"")) else {
        return vec![];
    };
    let rest = &line[pos..];
    let Some(open) = rest.find('[') else {
        return vec![];
    };
    let Some(close) = rest[open..].find(']') else {
        return vec![];
    };
    rest[open + 1..open + close]
        .split(',')
        .filter_map(|s| {
            let s = s.trim().trim_matches('"');
            (!s.is_empty()).then(|| s.to_owned())
        })
        .collect()
}
pub fn parse_rule_import(text: &str) -> RuleImport {
    let mut rules = Vec::new();
    let mut errors = Vec::new();
    for (idx, raw) in text.lines().enumerate() {
        let line = raw.trim().trim_start_matches("- ").trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with("//") {
            continue;
        }
        let err = |reason: String, errors: &mut Vec<String>| {
            errors.push(format!(
                "第{}行: {}（{}）",
                idx + 1,
                reason,
                line.chars().take(60).collect::<String>()
            ))
        };
        if line.starts_with('{') {
            let outbound = ["\"outbound\"", "\"action\""].iter().find_map(|k| {
                line.find(k)
                    .and_then(|p| line[p..].split(':').nth(1))
                    .map(|v| {
                        v.trim()
                            .trim_matches(|c| c == '"' || c == ',' || c == '}')
                            .to_owned()
                    })
            });
            let Some(action) = outbound.as_deref().and_then(|o| match o {
                "direct" => Some("DIRECT"),
                "proxy" | "node" => Some("NODE"),
                "block" | "reject" => Some("REJECT"),
                _ => None,
            }) else {
                err("sing-box outbound 无效".into(), &mut errors);
                continue;
            };
            let mut any = false;
            for (key, typ) in [
                ("domain", "DOMAIN"),
                ("domain_suffix", "DOMAIN_SUFFIX"),
                ("domain_keyword", "DOMAIN_KEYWORD"),
                ("ip_cidr", "IP_CIDR"),
            ] {
                for v in json_strings(line, key) {
                    any = true;
                    match make_rule(typ, &v, action) {
                        Some(r) => rules.push(r),
                        None => err(format!("值无效 {v}"), &mut errors),
                    }
                }
            }
            if !any {
                err("sing-box 行无可识别规则数组".into(), &mut errors)
            }
            continue;
        }
        let parts: Vec<&str> = line.split(',').map(|s| s.trim()).collect();
        if parts.len() < 2 {
            err("格式应为 类型,值,动作".into(), &mut errors);
            continue;
        }
        let typ = parts[0].to_uppercase().replace('_', "-");
        if typ == "IP-CIDR6" {
            err("IP-CIDR6 暂不支持".into(), &mut errors);
            continue;
        }
        let typ = match typ.as_str() {
            "DOMAIN" => "DOMAIN",
            "DOMAIN-SUFFIX" => "DOMAIN_SUFFIX",
            "DOMAIN-KEYWORD" => "DOMAIN_KEYWORD",
            "IP-CIDR" => "IP_CIDR",
            _ => {
                err(format!("不支持的规则类型 {}", parts[0]), &mut errors);
                continue;
            }
        };
        if parts.len() < 3 {
            err("缺动作（DIRECT/NODE/REJECT）".into(), &mut errors);
            continue;
        }
        let Some(action) = parse_action(parts[2]) else {
            err(format!("不认识的动作/策略组 {}", parts[2]), &mut errors);
            continue;
        };
        if parts[3..]
            .iter()
            .any(|e| !e.is_empty() && e.to_lowercase() != "no-resolve")
        {
            err("多余字段".into(), &mut errors);
            continue;
        }
        match make_rule(typ, parts[1], action) {
            Some(r) => rules.push(r),
            None => err(format!("值无效 {}", parts[1]), &mut errors),
        }
    }
    RuleImport { rules, errors }
}
#[cfg(test)]
mod tests {
    use super::*;
    fn n(id: &str, lat: Option<u32>) -> SelectionNode {
        SelectionNode {
            id: id.into(),
            name: id.into(),
            latency_ms: lat,
            consecutive_failures: 0,
        }
    }
    #[test]
    fn selection_manual_failover_empty() {
        assert_eq!(
            judge_selection(
                &[n("a", None), n("b", Some(10))],
                Some("a"),
                Some("a"),
                false
            )
            .selected_id
            .as_deref(),
            Some("b")
        );
        assert!(judge_selection(&[n("a", None)], None, Some("a"), false).all_unreachable);
        let mut sick = n("sick", Some(1));
        sick.consecutive_failures = 3;
        let d = judge_selection(
            &[sick.clone(), n("ok", Some(50))],
            Some("sick"),
            Some("sick"),
            false,
        );
        assert_eq!(d.selected_id.as_deref(), Some("ok"));
        assert_eq!(d.healthy_ids, vec!["ok".to_string()]);
        assert_eq!(d.ranked_ids[0], "ok");
        let d = judge_selection(&[n("cur", None), sick], None, Some("cur"), true);
        assert!(d.all_unreachable && d.healthy_ids.is_empty());
        assert_eq!(judge_selection(&[], None, None, false).selected_id, None)
    }
    #[test]
    fn route_and_import() {
        let t = RouteTables {
            bytedance: &["doubao.com".into()],
            cn: &["baidu.com".into()],
            foreign: &["google.com".into()],
            ad: &[],
        };
        assert_eq!(
            judge_route("x.doubao.com", true, true, false, &[], &t).route,
            "DOUBAO_DIRECT"
        );
        assert_eq!(
            judge_route("unknown.example", true, true, false, &[], &t).route,
            "NODE"
        );
        assert_eq!(
            parse_rule_import("DOMAIN-SUFFIX,example.com,PROXY\nBAD,x,DIRECT")
                .rules
                .len(),
            1
        )
    }
    #[test]
    fn public_address_special_purpose_boundaries() {
        // Same table asserted on Android (GatewayProbeTest).
        for ip in [
            "0.0.0.0",
            "0.1.2.3",
            "10.0.0.1",
            "100.64.0.1",
            "100.127.255.254",
            "127.0.0.1",
            "169.254.1.1",
            "172.16.0.1",
            "172.31.255.254",
            "192.0.0.0",
            "192.0.0.8",
            "192.0.0.9",
            "192.0.0.170",
            "192.0.0.255",
            "192.0.2.1",
            "192.88.99.1",
            "192.168.1.1",
            "198.18.0.1",
            "198.19.255.254",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "239.255.255.255",
            "240.0.0.1",
            "255.255.255.255",
            "010.0.0.1",
            "::",
            "::1",
            "::ffff:192.0.0.8",
            "::ffff:127.0.0.1",
            "64:ff9b::8.8.8.8",
            "64:ff9b:1::1",
            "100::1",
            "2001::1",
            "2001:1::1",
            "2001:2::1",
            "2001:3::1",
            "2001:4:112::1",
            "2001:20::1",
            "2001:db8::1",
            "2001:1ff:ffff::1",
            "2002:0808:0808::1",
            "3fff::1",
            "3fff:fff:ffff::1",
            "5f00::1",
            "fc00::1",
            "fd00::1",
            "fe80::1",
            "febf::1",
            "ff02::1",
            "4000::1",
            "not-an-ip",
        ] {
            assert!(!is_public_address(ip), "{ip} must not be public");
        }
        for ip in [
            "8.8.8.8",
            "93.184.216.34",
            "100.63.255.255",
            "100.128.0.1",
            "172.15.0.1",
            "172.32.0.1",
            "192.0.1.1",
            "192.31.196.1",
            "192.52.193.1",
            "192.175.48.1",
            "198.17.0.1",
            "198.20.0.1",
            "223.255.255.255",
            "::ffff:8.8.8.8",
            "2001:200::1",
            "2001:4860:4860::8888",
            "2606:4700:4700::1111",
            "2620:4f:8000::1",
            "3fff:1000::1",
        ] {
            assert!(is_public_address(ip), "{ip} must be public");
        }
    }
    #[test]
    fn health_public_tls() {
        assert!(!is_public_address("192.168.1.1"));
        assert!(is_public_address("8.8.8.8"));
        assert_eq!(
            tls_probe_plan("1.2.3.4", "bad host", true).peer_host,
            "1.2.3.4"
        )
    }
}
