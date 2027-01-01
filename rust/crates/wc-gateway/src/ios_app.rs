//! iOS app gateway judgments, ported from the legacy Swift
//! `GatewayB2` pure-logic layer so the iOS shell can delegate the
//! whole gateway block to Rust and keep Swift only as fallback.
//!
//! Covered here, with the same semantics and user-visible error
//! strings as the Swift originals: node config validation, region
//! recognition, subscription parsing (link lists, base64, Clash
//! YAML), rule matching / rule-text parsing / rule engine, route
//! and load-gate decisions, latency sorting and node selection,
//! the failover trigger gate, subscription update scheduling, and
//! switch-log trimming/formatting. No network or file IO happens
//! here; secrets only pass through in node configs and are never
//! echoed into error strings.
//!
//! SPDX-License-Identifier: Apache-2.0

use std::collections::{HashMap, HashSet};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum IosNodeType {
    VlessReality,
    AnyTls,
}

impl IosNodeType {
    pub fn raw_value(self) -> &'static str {
        match self {
            Self::VlessReality => "VLESS_REALITY",
            Self::AnyTls => "ANYTLS",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IosNodeConfig {
    pub server: String,
    pub port: i64,
    pub uuid: String,
    pub reality_public_key: String,
    pub short_id: String,
    pub sni: String,
    pub flow: String,
    pub core_socks_port: i64,
    pub node_type: IosNodeType,
    pub password: String,
    pub tls_verify: bool,
}

impl IosNodeConfig {
    /// Validation failure reason (never contains secret values),
    /// mirroring `GatewayB2NodeConfig.validate`.
    pub fn validate(&self) -> Option<String> {
        if self.server.is_empty() || self.server.contains(' ') || self.server.contains('/') {
            return Some("节点 server 无效".to_owned());
        }
        if !(1..=65535).contains(&self.port) {
            return Some("节点 port 无效".to_owned());
        }
        if self.sni.is_empty() || self.sni.contains(' ') || self.sni.contains('/') {
            return Some(
                if self.node_type == IosNodeType::AnyTls {
                    "AnyTLS SNI 无效"
                } else {
                    "REALITY SNI 无效"
                }
                .to_owned(),
            );
        }
        if !(0..=65535).contains(&self.core_socks_port) {
            return Some("本地内核 SOCKS 端口无效".to_owned());
        }
        match self.node_type {
            IosNodeType::VlessReality => {
                if !is_uuid(&self.uuid) {
                    return Some("节点 UUID 无效".to_owned());
                }
                if self.reality_public_key.is_empty() {
                    return Some("REALITY public key 为空".to_owned());
                }
                let hex_ok = !self.short_id.is_empty()
                    && self.short_id.len() % 2 == 0
                    && self.short_id.bytes().all(|b| b.is_ascii_hexdigit());
                if !hex_ok {
                    return Some("REALITY short id 无效（须偶数位 hex）".to_owned());
                }
                if !self.flow.is_empty() && self.flow != "xtls-rprx-vision" {
                    return Some("flow 只支持 xtls-rprx-vision 或空".to_owned());
                }
                None
            }
            IosNodeType::AnyTls => {
                if self.password.is_empty() {
                    return Some("AnyTLS 密码为空".to_owned());
                }
                if self.password.chars().any(|c| c.is_control()) {
                    return Some("AnyTLS 密码含控制字符".to_owned());
                }
                None
            }
        }
    }
}

fn is_uuid(raw: &str) -> bool {
    let parts: Vec<&str> = raw.split('-').collect();
    if parts.len() != 5 {
        return false;
    }
    let lens = [8usize, 4, 4, 4, 12];
    parts
        .iter()
        .zip(lens)
        .all(|(p, n)| p.len() == n && p.bytes().all(|b| b.is_ascii_hexdigit()))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IosSubscriptionNode {
    pub name: String,
    pub config: IosNodeConfig,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct IosSubscriptionParseResult {
    pub nodes: Vec<IosSubscriptionNode>,
    pub errors: Vec<String>,
}

/// Region recognition from a node name (flag, then keyword, then
/// bounded region code), mirroring `GatewayB2Region.region`.
pub fn ios_region_of(name: &str) -> String {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return "其他".to_owned();
    }
    for (flag, region) in FLAG_REGIONS {
        if trimmed.contains(flag) {
            return (*region).to_owned();
        }
    }
    let lower = trimmed.to_lowercase();
    for (region, keywords, _) in REGION_RULES {
        if keywords.iter().any(|k| lower.contains(k)) {
            return (*region).to_owned();
        }
    }
    for (region, _, codes) in REGION_RULES {
        if codes.iter().any(|c| code_matches(trimmed, c)) {
            return (*region).to_owned();
        }
    }
    "其他".to_owned()
}

fn code_matches(name: &str, code: &str) -> bool {
    // Uppercase code bounded by non-letters: JP-01, [HK], SG 2.
    if bounded_code(name, code, false) {
        return true;
    }
    // Lowercase code only with separator/digit shape: sg-01, jp_2.
    bounded_code(name, &code.to_lowercase(), true)
}

fn bounded_code(name: &str, code: &str, lower_form: bool) -> bool {
    let bytes = name.as_bytes();
    let needle = code.as_bytes();
    if needle.is_empty() || needle.len() > bytes.len() {
        return false;
    }
    for start in 0..=(bytes.len() - needle.len()) {
        if &bytes[start..start + needle.len()] != needle {
            continue;
        }
        let before_ok = start == 0 || !bytes[start - 1].is_ascii_alphabetic();
        if !before_ok {
            continue;
        }
        let after = start + needle.len();
        if !lower_form {
            if after >= bytes.len() || !bytes[after].is_ascii_alphabetic() {
                return true;
            }
        } else {
            // (?=[-_ ]?[0-9]|[-_]|$)
            if after >= bytes.len() {
                return true;
            }
            let c = bytes[after];
            if c == b'-' || c == b'_' {
                return true;
            }
            if c.is_ascii_digit() {
                return true;
            }
            if c == b' ' && after + 1 < bytes.len() && bytes[after + 1].is_ascii_digit() {
                return true;
            }
        }
    }
    false
}

const DEFAULT_FLOW: &str = "xtls-rprx-vision";

struct Collector {
    nodes: Vec<IosSubscriptionNode>,
    errors: Vec<String>,
    seen_names: HashSet<String>,
    seen_endpoints: HashSet<String>,
}

impl Collector {
    fn new() -> Self {
        Self {
            nodes: Vec::new(),
            errors: Vec::new(),
            seen_names: HashSet::new(),
            seen_endpoints: HashSet::new(),
        }
    }
    fn add(&mut self, node: IosSubscriptionNode) {
        let name_key = node.name.trim().to_lowercase();
        let endpoint_key = format!(
            "{}:{}:{}",
            node.config.server.to_lowercase(),
            node.config.port,
            node.config.node_type.raw_value()
        );
        if self.seen_names.contains(&name_key) || self.seen_endpoints.contains(&endpoint_key) {
            return;
        }
        self.seen_names.insert(name_key);
        self.seen_endpoints.insert(endpoint_key);
        self.nodes.push(node);
    }
    fn result(self) -> IosSubscriptionParseResult {
        IosSubscriptionParseResult {
            nodes: self.nodes,
            errors: self.errors,
        }
    }
}

/// Parse a subscription body: Clash YAML, a node link list, or a
/// base64-wrapped form of either. Mirrors
/// `GatewayB2SubscriptionParser.parse`; per-item failures are
/// collected, never fatal to the batch, and error strings never
/// echo credentials.
pub fn ios_parse_subscription(text: &str) -> IosSubscriptionParseResult {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return IosSubscriptionParseResult {
            nodes: vec![],
            errors: vec!["订阅内容为空".to_owned()],
        };
    }
    if is_clash_yaml(trimmed) {
        return parse_clash(trimmed);
    }
    let lines = content_lines(trimmed);
    if lines.iter().any(|l| l.contains("://")) {
        return parse_link_lines(&lines);
    }
    let Some(decoded) = decode_base64(trimmed) else {
        return IosSubscriptionParseResult {
            nodes: vec![],
            errors: vec![
                "无法识别订阅格式：既不是节点链接列表、Clash YAML，也不是有效的 base64 订阅"
                    .to_owned(),
            ],
        };
    };
    let decoded_trimmed = decoded.trim();
    if decoded_trimmed.is_empty() {
        return IosSubscriptionParseResult {
            nodes: vec![],
            errors: vec!["base64 订阅解码后内容为空".to_owned()],
        };
    }
    if is_clash_yaml(decoded_trimmed) {
        return parse_clash(decoded_trimmed);
    }
    let decoded_lines = content_lines(decoded_trimmed);
    if decoded_lines.iter().any(|l| l.contains("://")) {
        return parse_link_lines(&decoded_lines);
    }
    IosSubscriptionParseResult {
        nodes: vec![],
        errors: vec!["base64 订阅解码后不是节点链接列表或 Clash YAML".to_owned()],
    }
}

fn content_lines(text: &str) -> Vec<String> {
    text.lines()
        .map(|l| l.trim().to_owned())
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .collect()
}

fn parse_link_lines(lines: &[String]) -> IosSubscriptionParseResult {
    let mut collector = Collector::new();
    for (index, line) in lines.iter().enumerate() {
        match parse_link(line, index + 1) {
            Ok(node) => collector.add(node),
            Err(message) => collector.errors.push(message),
        }
    }
    collector.result()
}

fn parse_link(line: &str, line_no: usize) -> Result<IosSubscriptionNode, String> {
    let Some(scheme_end) = line.find("://") else {
        return Err(format!(
            "第{line_no}行：无法识别的节点链接（缺少协议），已跳过"
        ));
    };
    if scheme_end == 0 {
        return Err(format!(
            "第{line_no}行：无法识别的节点链接（缺少协议），已跳过"
        ));
    }
    let scheme = line[..scheme_end].to_lowercase();
    if scheme != "anytls" && scheme != "vless" {
        let shown = if !scheme.is_empty()
            && scheme
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"+.-".contains(&b))
        {
            scheme.as_str()
        } else {
            "未知"
        };
        return Err(format!("第{line_no}行：不支持的协议 {shown}，已跳过"));
    }
    let rest = &line[scheme_end + 3..];
    let (main, raw_name) = match rest.split_once('#') {
        Some((m, n)) => (m, n),
        None => (rest, ""),
    };
    let (authority, query_text) = match main.split_once('?') {
        Some((a, q)) => (a, q),
        None => (main, ""),
    };
    let query =
        parse_query(query_text).map_err(|_| format!("第{line_no}行：链接参数重复，已跳过"))?;
    let Some(at) = authority.rfind('@') else {
        return Err(format!("第{line_no}行：{scheme} 链接缺少凭据部分，已跳过"));
    };
    let user_info = percent_decode(&authority[..at]);
    let host_port = authority[at + 1..].split('/').next().unwrap_or("");
    let (server, port) = parse_host_port(host_port, line_no)?;
    let decoded_name = percent_decode(raw_name).trim().to_owned();
    let name = if decoded_name.is_empty() {
        format!("{server}:{port}")
    } else {
        decoded_name
    };
    let tls_verify = !insecure_requested(&query);
    let config = if scheme == "anytls" {
        if user_info.trim().is_empty() {
            return Err(format!("第{line_no}行：anytls 链接缺少 password，已跳过"));
        }
        IosNodeConfig {
            server: server.clone(),
            port,
            uuid: String::new(),
            reality_public_key: String::new(),
            short_id: String::new(),
            sni: first_non_blank(&[query.get("sni"), query.get("servername")])
                .unwrap_or_else(|| server.clone()),
            flow: DEFAULT_FLOW.to_owned(),
            core_socks_port: 0,
            node_type: IosNodeType::AnyTls,
            password: user_info,
            tls_verify,
        }
    } else {
        if query.get("security").map(|s| s.to_lowercase()).as_deref() != Some("reality") {
            return Err(format!("第{line_no}行：vless 非 reality 节点，已跳过"));
        }
        if user_info.trim().is_empty() {
            return Err(format!("第{line_no}行：vless 链接缺少 uuid，已跳过"));
        }
        let Some(public_key) = first_non_blank(&[
            query.get("pbk"),
            query.get("public-key"),
            query.get("publickey"),
        ]) else {
            return Err(format!("第{line_no}行：vless reality 链接缺少 pbk，已跳过"));
        };
        IosNodeConfig {
            server: server.clone(),
            port,
            uuid: user_info,
            reality_public_key: public_key,
            short_id: first_non_blank(&[
                query.get("sid"),
                query.get("short-id"),
                query.get("shortid"),
            ])
            .unwrap_or_default(),
            sni: first_non_blank(&[query.get("sni"), query.get("servername")])
                .unwrap_or_else(|| server.clone()),
            flow: first_non_blank(&[query.get("flow")]).unwrap_or_else(|| DEFAULT_FLOW.to_owned()),
            core_socks_port: 0,
            node_type: IosNodeType::VlessReality,
            password: String::new(),
            tls_verify,
        }
    };
    validate_or_throw(&config, &format!("第{line_no}行"))?;
    Ok(IosSubscriptionNode { name, config })
}

fn parse_host_port(host_port: &str, line_no: usize) -> Result<(String, i64), String> {
    let (server, port_text) = if let Some(rest) = host_port.strip_prefix('[') {
        let Some(close) = rest.find(']') else {
            return Err(format!("第{line_no}行：服务器地址格式无效，已跳过"));
        };
        let server = rest[..close].to_owned();
        let remainder = &rest[close + 1..];
        let Some(port_text) = remainder.strip_prefix(':') else {
            return Err(format!("第{line_no}行：链接缺少端口，已跳过"));
        };
        (server, port_text.to_owned())
    } else {
        let Some(colon) = host_port.rfind(':') else {
            return Err(format!("第{line_no}行：链接缺少端口，已跳过"));
        };
        (
            percent_decode(&host_port[..colon]),
            host_port[colon + 1..].to_owned(),
        )
    };
    if server.is_empty() || server.chars().any(|c| c.is_whitespace()) {
        return Err(format!("第{line_no}行：服务器地址无效，已跳过"));
    }
    let Ok(port) = port_text.trim().parse::<i64>() else {
        return Err(format!("第{line_no}行：端口无效，已跳过"));
    };
    if !(1..=65535).contains(&port) {
        return Err(format!("第{line_no}行：端口超出范围，已跳过"));
    }
    Ok((server, port))
}

fn parse_query(query_text: &str) -> Result<HashMap<String, String>, ()> {
    let mut result: HashMap<String, String> = HashMap::new();
    for part in query_text.split('&').filter(|p| !p.is_empty()) {
        let (key_raw, value_raw) = match part.split_once('=') {
            Some((k, v)) => (k, v),
            None => (part, ""),
        };
        let key = key_raw.trim().to_lowercase();
        if key.is_empty() {
            continue;
        }
        if result.contains_key(&key) {
            return Err(());
        }
        result.insert(key, percent_decode(value_raw));
    }
    Ok(result)
}

fn insecure_requested(values: &HashMap<String, String>) -> bool {
    [
        "insecure",
        "allowinsecure",
        "allow-insecure",
        "skip-cert-verify",
        "skip_cert_verify",
        "skipcertverify",
    ]
    .iter()
    .any(|k| is_truthy(values.get(*k).map(String::as_str)))
}

fn first_non_blank(values: &[Option<&String>]) -> Option<String> {
    for value in values.iter().flatten() {
        let trimmed = value.trim();
        if !trimmed.is_empty() {
            return Some(trimmed.to_owned());
        }
    }
    None
}

fn is_truthy(value: Option<&str>) -> bool {
    match value {
        Some(v) => ["true", "1", "yes", "on"].contains(&v.trim().to_lowercase().as_str()),
        None => false,
    }
}

fn validate_or_throw(config: &IosNodeConfig, prefix: &str) -> Result<(), String> {
    let Some(problem) = config.validate() else {
        return Ok(());
    };
    let mut sanitized = problem;
    for secret in [&config.password, &config.uuid, &config.reality_public_key] {
        if !secret.is_empty() {
            sanitized = sanitized.replace(secret.as_str(), "***");
        }
    }
    Err(format!("{prefix}：节点配置无效：{sanitized}，已跳过"))
}

/// Percent-decode as UTF-8; `+` is not a space (password fidelity).
fn percent_decode(text: &str) -> String {
    if !text.contains('%') {
        return text.to_owned();
    }
    let chars: Vec<char> = text.chars().collect();
    let mut bytes: Vec<u8> = Vec::new();
    let mut i = 0;
    while i < chars.len() {
        if chars[i] == '%'
            && i + 2 < chars.len()
            && chars[i + 1].is_ascii_hexdigit()
            && chars[i + 2].is_ascii_hexdigit()
        {
            let hi = chars[i + 1].to_digit(16).unwrap() as u8;
            let lo = chars[i + 2].to_digit(16).unwrap() as u8;
            bytes.push(hi * 16 + lo);
            i += 3;
        } else {
            let mut buf = [0u8; 4];
            bytes.extend_from_slice(chars[i].encode_utf8(&mut buf).as_bytes());
            i += 1;
        }
    }
    String::from_utf8_lossy(&bytes).into_owned()
}

/// Base64 whole-body decode: standard/urlsafe, missing padding ok.
fn decode_base64(text: &str) -> Option<String> {
    let compact: String = text.chars().filter(|c| !c.is_whitespace()).collect();
    if compact.is_empty() {
        return None;
    }
    if !compact
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b"+/-_=".contains(&b))
    {
        return None;
    }
    let mut normalized = compact.trim_end_matches('=').to_owned();
    normalized = normalized.replace('-', "+").replace('_', "/");
    if normalized.len() % 4 == 1 {
        return None;
    }
    fn value(b: u8) -> Option<u32> {
        match b {
            b'A'..=b'Z' => Some((b - b'A') as u32),
            b'a'..=b'z' => Some((b - b'a' + 26) as u32),
            b'0'..=b'9' => Some((b - b'0' + 52) as u32),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let bytes = normalized.as_bytes();
    let mut out: Vec<u8> = Vec::new();
    let mut acc: u32 = 0;
    let mut acc_bits: u32 = 0;
    for &b in bytes {
        acc = (acc << 6) | value(b)?;
        acc_bits += 6;
        if acc_bits >= 8 {
            acc_bits -= 8;
            out.push((acc >> acc_bits) as u8);
        }
    }
    String::from_utf8(out).ok()
}
pub const IOS_DOUBAO_DIRECT_DOMAINS: &[&str] = &[
    "doubao.com",
    "doubao.cn",
    "byteimg.com",
    "zijieapi.com",
    "bytedance.com",
];
pub const IOS_CHINA_DIRECT_SUFFIXES: &[&str] = &[
    "doubao.com",
    "doubao.cn",
    "byteimg.com",
    "zijieapi.com",
    "bytedance.com",
    "cn",
    "gov.cn",
    "edu.cn",
    "12306.cn",
    "qq.com",
    "weixin.qq.com",
    "tencent.com",
    "tencentcloud.com",
    "qcloud.com",
    "myqcloud.com",
    "taobao.com",
    "tmall.com",
    "alibaba.com",
    "alipay.com",
    "aliyun.com",
    "aliyuncs.com",
    "fliggy.com",
    "youku.com",
    "amap.com",
    "dingtalk.com",
    "ele.me",
    "cainiao.com",
    "douyin.com",
    "toutiao.com",
    "ixigua.com",
    "feishu.cn",
    "volcengine.com",
    "volces.com",
    "snssdk.com",
    "pstatp.com",
    "baidu.com",
    "baidubce.com",
    "bcebos.com",
    "iqiyi.com",
    "163.com",
    "126.com",
    "netease.com",
    "icourse163.org",
    "jd.com",
    "pinduoduo.com",
    "vip.com",
    "suning.com",
    "dangdang.com",
    "xiaohongshu.com",
    "xiaomi.com",
    "mi.com",
    "huawei.com",
    "honor.com",
    "oppo.com",
    "vivo.com",
    "bilibili.com",
    "zhihu.com",
    "weibo.com",
    "douban.com",
    "kuaishou.com",
    "huya.com",
    "douyu.com",
    "hupu.com",
    "csdn.net",
    "gitee.com",
    "oschina.net",
    "cnblogs.com",
    "juejin.cn",
    "segmentfault.com",
    "36kr.com",
    "huxiu.com",
    "mgtv.com",
    "kugou.com",
    "kuwo.cn",
    "ximalaya.com",
    "sina.com",
    "sohu.com",
    "ifeng.com",
    "xinhuanet.com",
    "thepaper.cn",
    "caixin.com",
    "yicai.com",
    "meituan.com",
    "dianping.com",
    "didi.com",
    "didiglobal.com",
    "didichuxing.com",
    "ctrip.com",
    "qunar.com",
    "tuniu.com",
    "mafengwo.cn",
    "csair.com",
    "ceair.com",
    "hnair.com",
    "autohome.com.cn",
    "dongchedi.com",
    "bitauto.com",
    "10010.com",
    "qiniu.com",
    "qiniucdn.com",
    "upyun.com",
    "ucloud.cn",
    "wps.cn",
    "kdocs.cn",
    "shimo.im",
    "yuque.com",
    "eastmoney.com",
    "xueqiu.com",
    "unionpay.com",
    "xueersi.com",
    "yuanfudao.com",
    "zuoyebang.com",
    "haodf.com",
    "dxy.cn",
    "guahao.com",
    "lianjia.com",
    "ke.com",
    "anjuke.com",
    "fang.com",
    "zhaopin.com",
    "51job.com",
    "liepin.com",
    "bosszhipin.com",
    "lagou.com",
];
pub const IOS_AD_SUFFIXES: &[&str] = &[
    "doubleclick.net",
    "googlesyndication.com",
    "pagead2.googlesyndication.com",
    "googleadservices.com",
    "adservice.google.com",
    "googletagservices.com",
    "google-analytics.com",
    "analytics.google.com",
    "2mdn.net",
    "amazon-adsystem.com",
    "ads.yahoo.com",
    "adnxs.com",
    "adsrvr.org",
    "rubiconproject.com",
    "pubmatic.com",
    "openx.net",
    "casalemedia.com",
    "smartadserver.com",
    "criteo.com",
    "criteo.net",
    "taboola.com",
    "outbrain.com",
    "revcontent.com",
    "mgid.com",
    "adform.net",
    "adroll.com",
    "bidswitch.net",
    "indexww.com",
    "sharethrough.com",
    "triplelift.com",
    "teads.tv",
    "spotxchange.com",
    "springserve.com",
    "innovid.com",
    "serving-sys.com",
    "flashtalking.com",
    "sizmek.com",
    "mediamath.com",
    "everesttech.net",
    "moatads.com",
    "adsafeprotected.com",
    "connect.facebook.net",
    "ads.facebook.com",
    "analytics.twitter.com",
    "ads.twitter.com",
    "syndication.twitter.com",
    "ads.linkedin.com",
    "snap.licdn.com",
    "ads.pinterest.com",
    "ads.tiktok.com",
    "analytics.tiktok.com",
    "bat.bing.com",
    "scorecardresearch.com",
    "quantserve.com",
    "quantcast.com",
    "chartbeat.com",
    "hotjar.com",
    "mixpanel.com",
    "segment.io",
    "amplitude.com",
    "fullstory.com",
    "mouseflow.com",
    "clarity.ms",
    "bluekai.com",
    "demdex.net",
    "omtrdc.net",
    "adcolony.com",
    "applovin.com",
    "unityads.unity3d.com",
    "vungle.com",
    "chartboost.com",
    "inmobi.com",
    "smaato.net",
    "mobfox.com",
    "startapp.com",
    "popads.net",
    "popcash.net",
    "propellerads.com",
    "exoclick.com",
    "juicyads.com",
    "trafficjunky.com",
    "adsterra.com",
    "hilltopads.com",
    "clickadu.com",
    "pos.baidu.com",
    "union.baidu.com",
    "ad.qq.com",
    "e.qq.com",
    "pangolin-sdk-toutiao.com",
    "pangle.io",
];
const FLAG_REGIONS: &[(&str, &str)] = &[
    ("🇯🇵", "日本"),
    ("🇭🇰", "香港"),
    ("🇸🇬", "新加坡"),
    ("🇺🇸", "美国"),
    ("🇰🇷", "韩国"),
    ("🇹🇼", "台湾"),
    ("🇩🇪", "德国"),
    ("🇬🇧", "英国"),
    ("🇫🇷", "法国"),
    ("🇳🇱", "荷兰"),
    ("🇨🇦", "加拿大"),
    ("🇦🇺", "澳大利亚"),
    ("🇨🇳", "中国"),
    ("🇮🇳", "印度"),
    ("🇹🇭", "泰国"),
    ("🇻🇳", "越南"),
    ("🇲🇾", "马来西亚"),
    ("🇮🇩", "印度尼西亚"),
    ("🇵🇭", "菲律宾"),
    ("🇨🇭", "瑞士"),
    ("🇸🇪", "瑞典"),
    ("🇪🇸", "西班牙"),
    ("🇮🇹", "意大利"),
    ("🇷🇺", "俄罗斯"),
    ("🇹🇷", "土耳其"),
    ("🇧🇷", "巴西"),
    ("🇳🇿", "新西兰"),
    ("🇮🇪", "爱尔兰"),
    ("🇵🇱", "波兰"),
    ("🇫🇮", "芬兰"),
    ("🇦🇹", "奥地利"),
    ("🇦🇪", "阿联酋"),
    ("🇿🇦", "南非"),
];
const REGION_RULES: &[(&str, &[&str], &[&str])] = &[
    (
        "日本",
        &[
            "日本",
            "东京",
            "大阪",
            "名古屋",
            "福冈",
            "japan",
            "tokyo",
            "osaka",
            "nagoya",
            "fukuoka",
        ],
        &["JP"],
    ),
    ("香港", &["香港", "hong kong", "hongkong"], &["HK"]),
    ("新加坡", &["新加坡", "狮城", "singapore"], &["SG"]),
    (
        "台湾",
        &["台湾", "台北", "高雄", "taiwan", "taipei", "kaohsiung"],
        &["TW"],
    ),
    ("韩国", &["韩国", "首尔", "南韩", "korea", "seoul"], &["KR"]),
    (
        "美国",
        &[
            "美国",
            "洛杉矶",
            "纽约",
            "硅谷",
            "西雅图",
            "芝加哥",
            "达拉斯",
            "圣何塞",
            "凤凰城",
            "拉斯维加斯",
            "迈阿密",
            "波士顿",
            "休斯顿",
            "亚特兰大",
            "丹佛",
            "united states",
            "los angeles",
            "new york",
            "silicon valley",
            "seattle",
            "chicago",
            "dallas",
            "san jose",
            "phoenix",
            "las vegas",
            "miami",
            "boston",
            "houston",
            "atlanta",
            "denver",
            "austin",
            "indianapolis",
        ],
        &["US", "USA"],
    ),
    (
        "德国",
        &[
            "德国",
            "法兰克福",
            "柏林",
            "慕尼黑",
            "germany",
            "frankfurt",
            "berlin",
            "munich",
        ],
        &["DE"],
    ),
    (
        "英国",
        &["英国", "伦敦", "united kingdom", "london"],
        &["GB", "UK"],
    ),
    ("法国", &["法国", "巴黎", "france", "paris"], &["FR"]),
    (
        "荷兰",
        &["荷兰", "阿姆斯特丹", "netherlands", "amsterdam"],
        &["NL"],
    ),
    (
        "加拿大",
        &[
            "加拿大",
            "多伦多",
            "温哥华",
            "canada",
            "toronto",
            "vancouver",
        ],
        &["CA"],
    ),
    (
        "澳大利亚",
        &[
            "澳大利亚",
            "澳洲",
            "悉尼",
            "墨尔本",
            "australia",
            "sydney",
            "melbourne",
        ],
        &["AU"],
    ),
    ("印度", &["印度", "孟买", "india", "mumbai"], &["IN"]),
    ("泰国", &["泰国", "曼谷", "thailand", "bangkok"], &["TH"]),
    ("越南", &["越南", "胡志明", "vietnam"], &["VN"]),
    (
        "马来西亚",
        &["马来西亚", "吉隆坡", "malaysia", "kuala lumpur"],
        &["MY"],
    ),
    (
        "印度尼西亚",
        &["印度尼西亚", "印尼", "雅加达", "indonesia", "jakarta"],
        &["ID"],
    ),
    (
        "菲律宾",
        &["菲律宾", "马尼拉", "philippines", "manila"],
        &["PH"],
    ),
    (
        "瑞士",
        &["瑞士", "苏黎世", "switzerland", "zurich"],
        &["CH"],
    ),
    (
        "瑞典",
        &["瑞典", "斯德哥尔摩", "sweden", "stockholm"],
        &["SE"],
    ),
    ("西班牙", &["西班牙", "马德里", "spain", "madrid"], &["ES"]),
    ("意大利", &["意大利", "米兰", "italy", "milan"], &["IT"]),
    ("俄罗斯", &["俄罗斯", "莫斯科", "russia", "moscow"], &["RU"]),
    (
        "土耳其",
        &["土耳其", "伊斯坦布尔", "turkey", "istanbul"],
        &["TR"],
    ),
    ("巴西", &["巴西", "圣保罗", "brazil", "sao paulo"], &["BR"]),
    ("墨西哥", &["墨西哥", "mexico"], &["MX"]),
    (
        "新西兰",
        &["新西兰", "奥克兰", "new zealand", "auckland"],
        &["NZ"],
    ),
    (
        "爱尔兰",
        &["爱尔兰", "都柏林", "ireland", "dublin"],
        &["IE"],
    ),
    ("波兰", &["波兰", "华沙", "poland", "warsaw"], &["PL"]),
    (
        "芬兰",
        &["芬兰", "赫尔辛基", "finland", "helsinki"],
        &["FI"],
    ),
    ("挪威", &["挪威", "奥斯陆", "norway", "oslo"], &["NO"]),
    (
        "丹麦",
        &["丹麦", "哥本哈根", "denmark", "copenhagen"],
        &["DK"],
    ),
    (
        "奥地利",
        &["奥地利", "维也纳", "austria", "vienna"],
        &["AT"],
    ),
    (
        "比利时",
        &["比利时", "布鲁塞尔", "belgium", "brussels"],
        &["BE"],
    ),
    (
        "葡萄牙",
        &["葡萄牙", "里斯本", "portugal", "lisbon"],
        &["PT"],
    ),
    ("希腊", &["希腊", "雅典", "greece", "athens"], &["GR"]),
    ("捷克", &["捷克", "布拉格", "czech", "prague"], &["CZ"]),
    (
        "匈牙利",
        &["匈牙利", "布达佩斯", "hungary", "budapest"],
        &["HU"],
    ),
    (
        "罗马尼亚",
        &["罗马尼亚", "布加勒斯特", "romania", "bucharest"],
        &["RO"],
    ),
    (
        "保加利亚",
        &["保加利亚", "索非亚", "bulgaria", "sofia"],
        &["BG"],
    ),
    (
        "乌克兰",
        &["乌克兰", "基辅", "ukraine", "kyiv", "kiev"],
        &["UA"],
    ),
    (
        "以色列",
        &["以色列", "特拉维夫", "israel", "tel aviv"],
        &["IL"],
    ),
    ("阿联酋", &["阿联酋", "迪拜", "dubai"], &["AE"]),
    (
        "南非",
        &["南非", "约翰内斯堡", "south africa", "johannesburg"],
        &["ZA"],
    ),
    (
        "阿根廷",
        &["阿根廷", "布宜诺斯艾利斯", "argentina", "buenos aires"],
        &["AR"],
    ),
    ("智利", &["智利", "圣地亚哥", "chile", "santiago"], &["CL"]),
    (
        "哥伦比亚",
        &["哥伦比亚", "波哥大", "colombia", "bogota"],
        &["CO"],
    ),
    ("秘鲁", &["秘鲁", "利马", "peru", "lima"], &["PE"]),
    (
        "中国",
        &[
            "中国",
            "北京",
            "上海",
            "广州",
            "深圳",
            "china",
            "beijing",
            "shanghai",
            "guangzhou",
            "shenzhen",
        ],
        &["CN"],
    ),
];

// MARK: Clash YAML (scalar proxy fields only, no YAML dependency)

fn is_clash_yaml(text: &str) -> bool {
    text.lines().any(|l| proxies_line(l).is_some())
}

/// Match a `proxies:` line, returning (indent, inline value).
fn proxies_line(line: &str) -> Option<(usize, String)> {
    let trimmed = line.trim();
    let after = trimmed.strip_prefix("proxies")?.trim_start();
    let value = after.strip_prefix(':')?.trim();
    let indent = line
        .chars()
        .take_while(|c| *c == ' ' || *c == '\t')
        .map(|c| if c == '\t' { 2 } else { 1 })
        .sum();
    Some((indent, value.to_owned()))
}

fn parse_clash(text: &str) -> IosSubscriptionParseResult {
    let lines: Vec<&str> = text.lines().collect();
    let Some(proxies_index) = lines.iter().position(|l| proxies_line(l).is_some()) else {
        return IosSubscriptionParseResult {
            nodes: vec![],
            errors: vec!["Clash YAML 缺少 proxies 段".to_owned()],
        };
    };
    let (proxies_indent, inline_value) = proxies_line(lines[proxies_index]).unwrap();
    let items: Vec<HashMap<String, String>> = if inline_value == "[]" {
        Vec::new()
    } else if inline_value.starts_with('[') {
        parse_flow_list(&inline_value)
    } else {
        parse_clash_block_items(&lines, proxies_index + 1, proxies_indent)
    };
    let mut collector = Collector::new();
    if items.is_empty() {
        collector
            .errors
            .push("Clash proxies 段为空或无法解析".to_owned());
    }
    for (index, fields) in items.iter().enumerate() {
        match clash_node(fields, index + 1) {
            Ok(node) => collector.add(node),
            Err(message) => collector.errors.push(message),
        }
    }
    collector.result()
}

fn indent_of(line: &str) -> usize {
    let mut indent = 0;
    for ch in line.chars() {
        match ch {
            ' ' => indent += 1,
            '\t' => indent += 2,
            _ => break,
        }
    }
    indent
}

/// Parse only scalar fields of `proxies` list items; nested sections
/// other than `reality-opts` are skipped whole.
fn parse_clash_block_items(
    lines: &[&str],
    start_index: usize,
    proxies_indent: usize,
) -> Vec<HashMap<String, String>> {
    let mut items: Vec<HashMap<String, String>> = Vec::new();
    let mut item_indent: Option<usize> = None;
    let mut field_indent: Option<usize> = None;
    let mut nested_key: Option<String> = None;
    let mut nested_indent = 0usize;

    fn put_field(
        items: &mut [HashMap<String, String>],
        item_index: usize,
        content: &str,
        indent: usize,
        nested_key: &mut Option<String>,
        nested_indent: &mut usize,
    ) {
        let Some(colon) = content.find(':') else {
            return;
        };
        if colon == 0 {
            return;
        }
        let key = content[..colon].trim().to_lowercase();
        if key.is_empty()
            || !key
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-')
        {
            return;
        }
        let value = content[colon + 1..].trim();
        if value.is_empty() {
            *nested_key = Some(key);
            *nested_indent = indent;
        } else if value.starts_with('{') {
            *nested_key = None;
            for (sub_key, sub_value) in parse_flow_map(value) {
                items[item_index].insert(format!("{key}.{sub_key}"), sub_value);
            }
        } else {
            *nested_key = None;
            items[item_index].insert(key, parse_scalar(value));
        }
    }

    let mut index = start_index;
    while index < lines.len() {
        let raw = lines[index];
        index += 1;
        let content = raw.trim();
        if content.is_empty() || content.starts_with('#') {
            continue;
        }
        let indent = indent_of(raw);
        let is_dash = content == "-" || content.starts_with("- ");
        if is_dash && (item_indent.is_none() || indent <= item_indent.unwrap()) {
            if item_indent.is_none() && indent < proxies_indent {
                break;
            }
            item_indent = Some(indent);
            items.push(HashMap::new());
            nested_key = None;
            let remainder = content[1..].trim();
            if !remainder.is_empty() {
                let last = items.len() - 1;
                if remainder.starts_with('{') {
                    for (k, v) in parse_flow_map(remainder) {
                        items[last].insert(k, v);
                    }
                } else {
                    put_field(
                        &mut items,
                        last,
                        remainder,
                        indent + 2,
                        &mut nested_key,
                        &mut nested_indent,
                    );
                }
            }
            continue;
        }
        if items.is_empty() {
            continue;
        }
        if !is_dash
            && indent <= proxies_indent
            && indent < field_indent.unwrap_or(item_indent.unwrap_or(0) + 1)
        {
            break;
        }
        if !is_dash && nested_key.is_none() {
            if field_indent.is_none() || indent < field_indent.unwrap() {
                field_indent = Some(indent);
            }
        }
        if is_dash {
            continue;
        }
        if let Some(active_nested) = nested_key.clone() {
            if indent > nested_indent {
                if let Some(colon) = content.find(':') {
                    if colon > 0 {
                        let sub_key = content[..colon].trim().to_lowercase();
                        let sub_value = content[colon + 1..].trim();
                        if active_nested == "reality-opts"
                            && !sub_value.is_empty()
                            && !sub_value.starts_with('{')
                            && !sub_value.starts_with('[')
                        {
                            let last = items.len() - 1;
                            items[last]
                                .insert(format!("reality-opts.{sub_key}"), parse_scalar(sub_value));
                        }
                    }
                }
                continue;
            }
        }
        nested_key = None;
        let last = items.len() - 1;
        put_field(
            &mut items,
            last,
            content,
            indent,
            &mut nested_key,
            &mut nested_indent,
        );
    }
    items
}

fn clash_node(
    fields: &HashMap<String, String>,
    index: usize,
) -> Result<IosSubscriptionNode, String> {
    let prefix = format!("Clash 第{index}个节点");
    let type_raw = fields
        .get("type")
        .map(|s| s.trim().to_lowercase())
        .unwrap_or_default();
    if type_raw.is_empty() {
        return Err(format!("{prefix}：缺少 type，已跳过"));
    }
    if type_raw != "anytls" && type_raw != "vless" {
        let shown = if type_raw
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"+.-".contains(&b))
        {
            type_raw.as_str()
        } else {
            "未知"
        };
        let label = fields.get("name").map(|s| s.trim()).unwrap_or("");
        let who = if label.is_empty() {
            String::new()
        } else {
            format!("「{label}」")
        };
        return Err(format!("{prefix}{who}：不支持的类型 {shown}，已跳过"));
    }
    let server = fields.get("server").map(|s| s.trim()).unwrap_or("");
    if server.is_empty() || server.chars().any(|c| c.is_whitespace()) {
        return Err(format!("{prefix}：缺少或无效的 server，已跳过"));
    }
    let port = fields
        .get("port")
        .and_then(|s| s.trim().parse::<i64>().ok())
        .filter(|p| (1..=65535).contains(p));
    let Some(port) = port else {
        return Err(format!("{prefix}：缺少或无效的 port，已跳过"));
    };
    let raw_name = fields.get("name").map(|s| s.trim()).unwrap_or("");
    let name = if raw_name.is_empty() {
        format!("{server}:{port}")
    } else {
        raw_name.to_owned()
    };
    let sni = first_non_blank(&[fields.get("sni"), fields.get("servername")])
        .unwrap_or_else(|| server.to_owned());
    let skip_verify = is_truthy(fields.get("skip-cert-verify").map(String::as_str))
        || is_truthy(fields.get("insecure").map(String::as_str))
        || is_truthy(fields.get("allow-insecure").map(String::as_str));
    let config = if type_raw == "anytls" {
        let secret = fields.get("password").cloned().unwrap_or_default();
        if secret.trim().is_empty() {
            return Err(format!("{prefix}「{name}」：anytls 缺少 password，已跳过"));
        }
        IosNodeConfig {
            server: server.to_owned(),
            port,
            uuid: String::new(),
            reality_public_key: String::new(),
            short_id: String::new(),
            sni,
            flow: DEFAULT_FLOW.to_owned(),
            core_socks_port: 0,
            node_type: IosNodeType::AnyTls,
            password: secret,
            tls_verify: !skip_verify,
        }
    } else {
        let uuid = fields
            .get("uuid")
            .map(|s| s.trim().to_owned())
            .unwrap_or_default();
        if uuid.is_empty() {
            return Err(format!("{prefix}「{name}」：vless 缺少 uuid，已跳过"));
        }
        let Some(public_key) = first_non_blank(&[
            fields.get("reality-opts.public-key"),
            fields.get("public-key"),
            fields.get("pbk"),
        ]) else {
            return Err(format!(
                "{prefix}「{name}」：vless 缺少 reality-opts.public-key，非 reality 节点已跳过"
            ));
        };
        IosNodeConfig {
            server: server.to_owned(),
            port,
            uuid,
            reality_public_key: public_key,
            short_id: first_non_blank(&[
                fields.get("reality-opts.short-id"),
                fields.get("short-id"),
                fields.get("sid"),
            ])
            .unwrap_or_default(),
            sni,
            flow: first_non_blank(&[fields.get("flow")]).unwrap_or_else(|| DEFAULT_FLOW.to_owned()),
            core_socks_port: 0,
            node_type: IosNodeType::VlessReality,
            password: String::new(),
            tls_verify: !skip_verify,
        }
    };
    validate_or_throw(&config, &format!("{prefix}「{name}」"))?;
    Ok(IosSubscriptionNode { name, config })
}

fn parse_flow_map(text: &str) -> HashMap<String, String> {
    let mut inner = text.trim();
    if let Some(rest) = inner.strip_prefix('{') {
        inner = rest;
    }
    if let Some(rest) = inner.strip_suffix('}') {
        inner = rest;
    }
    let inner = inner.trim();
    let mut result: HashMap<String, String> = HashMap::new();
    if inner.is_empty() {
        return result;
    }
    for part in split_top_level(inner, ',') {
        let Some(colon) = index_of_top_level_colon(&part) else {
            continue;
        };
        if colon == 0 {
            continue;
        }
        let key = parse_scalar(part[..colon].trim()).to_lowercase();
        let value = part[colon + 1..].trim();
        if value.starts_with('{') {
            for (sub_key, sub_value) in parse_flow_map(value) {
                result.insert(format!("{key}.{sub_key}"), sub_value);
            }
        } else if value.starts_with('[') {
            continue;
        } else {
            result.insert(key, parse_scalar(value));
        }
    }
    result
}

fn parse_flow_list(text: &str) -> Vec<HashMap<String, String>> {
    let mut items = Vec::new();
    let mut depth = 0i32;
    let mut start: Option<usize> = None;
    let mut quote: Option<char> = None;
    for (idx, ch) in text.char_indices() {
        if let Some(active) = quote {
            if ch == active {
                quote = None;
            }
            continue;
        }
        match ch {
            '"' | '\'' => quote = Some(ch),
            '{' => {
                if depth == 0 {
                    start = Some(idx);
                }
                depth += 1;
            }
            '}' => {
                depth -= 1;
                if depth == 0 {
                    if let Some(begin) = start.take() {
                        items.push(parse_flow_map(&text[begin..=idx]));
                    }
                }
            }
            _ => {}
        }
    }
    items
}

fn split_top_level(text: &str, delimiter: char) -> Vec<String> {
    let mut parts = Vec::new();
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut start = 0usize;
    for (idx, ch) in text.char_indices() {
        if let Some(active) = quote {
            if ch == active {
                quote = None;
            }
            continue;
        }
        match ch {
            '"' | '\'' => quote = Some(ch),
            '{' | '[' => depth += 1,
            '}' | ']' => depth -= 1,
            c if c == delimiter && depth == 0 => {
                parts.push(text[start..idx].to_owned());
                start = idx + c.len_utf8();
            }
            _ => {}
        }
    }
    parts.push(text[start..].to_owned());
    parts
}

fn index_of_top_level_colon(text: &str) -> Option<usize> {
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    for (idx, ch) in text.char_indices() {
        if let Some(active) = quote {
            if ch == active {
                quote = None;
            }
            continue;
        }
        match ch {
            '"' | '\'' => quote = Some(ch),
            '{' | '[' => depth += 1,
            '}' | ']' => depth -= 1,
            ':' if depth == 0 => return Some(idx),
            _ => {}
        }
    }
    None
}

fn parse_scalar(raw: &str) -> String {
    let value = raw.trim();
    if value.len() >= 2 && value.starts_with('"') && value.ends_with('"') {
        return value[1..value.len() - 1]
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("\\\\", "\\");
    }
    if value.len() >= 2 && value.starts_with('\'') && value.ends_with('\'') {
        return value[1..value.len() - 1].replace("''", "'");
    }
    if let Some(comment) = value.find(" #") {
        return value[..comment].trim().to_owned();
    }
    value.to_owned()
}

// MARK: Rules, route policy, load gate

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum IosRuleAction {
    Direct,
    Node,
    Reject,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum IosRuleKind {
    Domain,
    DomainSuffix,
    DomainKeyword,
    IpCidr,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IosRule {
    pub kind: IosRuleKind,
    pub value: String,
    pub action: IosRuleAction,
    pub source: String,
}

impl IosRule {
    pub fn matches(&self, host: &str) -> bool {
        let normalized_host = ios_normalize_host(host);
        let normalized_value = ios_normalize_host(&self.value);
        if normalized_host.is_empty() || normalized_value.is_empty() {
            return false;
        }
        match self.kind {
            IosRuleKind::Domain => normalized_host == normalized_value,
            IosRuleKind::DomainSuffix => {
                normalized_host == normalized_value
                    || normalized_host.ends_with(&format!(".{normalized_value}"))
            }
            IosRuleKind::DomainKeyword => normalized_host.contains(&normalized_value),
            IosRuleKind::IpCidr => ios_matches_cidr(&normalized_host, &normalized_value),
        }
    }

    pub fn clash_line(&self) -> String {
        let type_text = match self.kind {
            IosRuleKind::Domain => "DOMAIN",
            IosRuleKind::DomainSuffix => "DOMAIN-SUFFIX",
            IosRuleKind::DomainKeyword => "DOMAIN-KEYWORD",
            IosRuleKind::IpCidr => "IP-CIDR",
        };
        let action_text = match self.action {
            IosRuleAction::Direct => "DIRECT",
            IosRuleAction::Node => "PROXY",
            IosRuleAction::Reject => "REJECT",
        };
        let value_text = if self.kind == IosRuleKind::IpCidr {
            self.value.clone()
        } else {
            ios_normalize_host(&self.value)
        };
        format!("{type_text},{value_text},{action_text}")
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IosRuleHit {
    pub rule: IosRule,
    pub action: IosRuleAction,
}

/// Trim, lowercase, strip trailing dots.
pub fn ios_normalize_host(raw: &str) -> String {
    raw.trim().to_lowercase().trim_end_matches('.').to_owned()
}

pub fn ios_normalize_host_stripping_port(raw: &str) -> String {
    let mut host = raw.trim().to_lowercase();
    let colons: Vec<usize> = host.match_indices(':').map(|(i, _)| i).collect();
    if colons.len() == 1 && colons[0] > 0 {
        let port_part = &host[colons[0] + 1..];
        if !port_part.is_empty() && port_part.bytes().all(|b| b.is_ascii_digit()) {
            host.truncate(colons[0]);
        }
    }
    host.trim_end_matches('.').to_owned()
}

pub fn ios_parse_ipv4(raw: &str) -> Option<u32> {
    let parts: Vec<&str> = raw.split('.').collect();
    if parts.len() != 4 {
        return None;
    }
    let mut result: u32 = 0;
    for part in parts {
        if part.is_empty() || part.len() > 3 {
            return None;
        }
        if !part.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        if part.len() > 1 && part.starts_with('0') {
            return None;
        }
        let octet: u32 = part.parse().ok()?;
        if octet > 255 {
            return None;
        }
        result = (result << 8) | octet;
    }
    Some(result)
}

pub fn ios_parse_ipv6(raw: &str) -> Option<Vec<u8>> {
    let mut text = raw.to_owned();
    if text.starts_with('[') && text.ends_with(']') && text.len() >= 2 {
        text = text[1..text.len() - 1].to_owned();
    }
    if text.is_empty() || !text.contains(':') {
        return None;
    }
    if text.contains('.') {
        let last_colon = text.rfind(':')?;
        let v4 = ios_parse_ipv4(&text[last_colon + 1..])?;
        text = format!(
            "{}{:x}:{:x}",
            &text[..=last_colon],
            (v4 >> 16) & 0xFFFF,
            v4 & 0xFFFF
        );
    }
    let halves: Vec<&str> = text.split("::").collect();
    if halves.len() > 2 {
        return None;
    }
    fn groups(part: &str) -> Option<Vec<u16>> {
        if part.is_empty() {
            return Some(Vec::new());
        }
        let mut out = Vec::new();
        for piece in part.split(':') {
            if piece.is_empty() || piece.len() > 4 {
                return None;
            }
            if !piece.bytes().all(|b| b.is_ascii_hexdigit()) {
                return None;
            }
            out.push(u16::from_str_radix(piece, 16).ok()?);
        }
        Some(out)
    }
    let head = groups(halves[0])?;
    let tail = if halves.len() == 2 {
        groups(halves[1])?
    } else {
        Vec::new()
    };
    let total: Vec<u16> = if halves.len() == 2 {
        let missing = 8usize.checked_sub(head.len() + tail.len())?;
        if missing < 1 {
            return None;
        }
        let mut v = head;
        v.extend(std::iter::repeat(0u16).take(missing));
        v.extend(tail);
        v
    } else {
        if head.len() != 8 {
            return None;
        }
        head
    };
    let mut bytes = Vec::with_capacity(16);
    for group in total {
        bytes.push((group >> 8) as u8);
        bytes.push((group & 0xFF) as u8);
    }
    Some(bytes)
}

pub fn ios_parse_cidr(cidr: &str) -> Option<(Vec<u8>, i64)> {
    let parts: Vec<&str> = cidr.split('/').collect();
    if parts.len() != 2 {
        return None;
    }
    let prefix_text = parts[1];
    if prefix_text.is_empty() || prefix_text.len() > 3 {
        return None;
    }
    if !prefix_text.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    if prefix_text.len() > 1 && prefix_text.starts_with('0') {
        return None;
    }
    let prefix: i64 = prefix_text.parse().ok()?;
    if let Some(v4) = ios_parse_ipv4(parts[0]) {
        if !(0..=32).contains(&prefix) {
            return None;
        }
        return Some((
            vec![
                (v4 >> 24) as u8,
                (v4 >> 16) as u8,
                (v4 >> 8) as u8,
                v4 as u8,
            ],
            prefix,
        ));
    }
    if let Some(v6) = ios_parse_ipv6(parts[0]) {
        if !(0..=128).contains(&prefix) {
            return None;
        }
        return Some((v6, prefix));
    }
    None
}

pub fn ios_is_valid_cidr(cidr: &str) -> bool {
    ios_parse_cidr(cidr).is_some()
}

pub fn ios_matches_cidr(host: &str, cidr: &str) -> bool {
    let Some((network, prefix)) = ios_parse_cidr(cidr) else {
        return false;
    };
    let address: Option<Vec<u8>> = if network.len() == 4 {
        ios_parse_ipv4(host).map(|v4| {
            vec![
                (v4 >> 24) as u8,
                (v4 >> 16) as u8,
                (v4 >> 8) as u8,
                v4 as u8,
            ]
        })
    } else {
        ios_parse_ipv6(host)
    };
    let Some(bytes) = address else {
        return false;
    };
    if bytes.len() != network.len() {
        return false;
    }
    let mut remaining = prefix;
    for i in 0..bytes.len() {
        if remaining <= 0 {
            break;
        }
        if remaining >= 8 {
            if bytes[i] != network[i] {
                return false;
            }
            remaining -= 8;
        } else {
            let mask = ((0xFFu16 << (8 - remaining)) & 0xFF) as u8;
            if (bytes[i] & mask) != (network[i] & mask) {
                return false;
            }
            remaining = 0;
        }
    }
    true
}

pub fn ios_doubao_direct(host: &str) -> bool {
    let normalized = ios_normalize_host_stripping_port(host);
    if normalized.is_empty() {
        return false;
    }
    IOS_DOUBAO_DIRECT_DOMAINS
        .iter()
        .any(|d| normalized == *d || normalized.ends_with(&format!(".{d}")))
}

fn suffix_rules(suffixes: &[&str], action: IosRuleAction, source: &str) -> Vec<IosRule> {
    suffixes
        .iter()
        .map(|s| IosRule {
            kind: IosRuleKind::DomainSuffix,
            value: (*s).to_owned(),
            action,
            source: source.to_owned(),
        })
        .collect()
}

/// Rule engine: user (first hit) > ad (when enabled) > doubao
/// direct > china direct > none (caller defaults to node).
pub fn ios_rule_engine_decide(
    host: &str,
    user_rules: &[IosRule],
    ad_block_enabled: bool,
) -> Option<IosRuleHit> {
    for rule in user_rules {
        if rule.matches(host) {
            return Some(IosRuleHit {
                rule: rule.clone(),
                action: rule.action,
            });
        }
    }
    if ad_block_enabled {
        for rule in suffix_rules(IOS_AD_SUFFIXES, IosRuleAction::Reject, "ad") {
            if rule.matches(host) {
                return Some(IosRuleHit {
                    action: rule.action,
                    rule,
                });
            }
        }
    }
    for rule in suffix_rules(IOS_DOUBAO_DIRECT_DOMAINS, IosRuleAction::Direct, "builtin") {
        if rule.matches(host) {
            return Some(IosRuleHit {
                action: rule.action,
                rule,
            });
        }
    }
    for rule in suffix_rules(IOS_CHINA_DIRECT_SUFFIXES, IosRuleAction::Direct, "builtin") {
        if rule.matches(host) {
            return Some(IosRuleHit {
                action: rule.action,
                rule,
            });
        }
    }
    None
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct IosRuleTextParseResult {
    pub rules: Vec<IosRule>,
    pub errors: Vec<String>,
}

/// Clash-style rule text import, one rule per line.
pub fn ios_parse_rule_text(text: &str) -> IosRuleTextParseResult {
    let mut rules = Vec::new();
    let mut errors = Vec::new();
    for (index, raw_line) in text.lines().enumerate() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let line_number = index + 1;
        let fields: Vec<&str> = line.split(',').map(|f| f.trim()).collect();
        if fields.len() < 3 {
            errors.push(format!(
                "line {line_number}: expected TYPE,value,ACTION: {line}"
            ));
            continue;
        }
        let kind = match fields[0].to_uppercase().replace('_', "-").as_str() {
            "DOMAIN" => IosRuleKind::Domain,
            "DOMAIN-SUFFIX" => IosRuleKind::DomainSuffix,
            "DOMAIN-KEYWORD" => IosRuleKind::DomainKeyword,
            "IP-CIDR" => IosRuleKind::IpCidr,
            _ => {
                errors.push(format!(
                    "line {line_number}: unsupported rule type '{}': {line}",
                    fields[0]
                ));
                continue;
            }
        };
        let action = match fields[2].to_uppercase().as_str() {
            "DIRECT" => IosRuleAction::Direct,
            "PROXY" | "NODE" => IosRuleAction::Node,
            "REJECT" => IosRuleAction::Reject,
            _ => {
                errors.push(format!(
                    "line {line_number}: unsupported action '{}': {line}",
                    fields[2]
                ));
                continue;
            }
        };
        let value = fields[1];
        if let Some(value_error) = validate_rule_value(kind, value) {
            errors.push(format!("line {line_number}: {value_error}: {line}"));
            continue;
        }
        rules.push(IosRule {
            kind,
            value: if kind == IosRuleKind::IpCidr {
                value.to_owned()
            } else {
                ios_normalize_host(value)
            },
            action,
            source: "user".to_owned(),
        });
    }
    IosRuleTextParseResult { rules, errors }
}

fn validate_rule_value(kind: IosRuleKind, value: &str) -> Option<String> {
    if value.is_empty() {
        return Some("empty value".to_owned());
    }
    match kind {
        IosRuleKind::IpCidr => {
            if ios_is_valid_cidr(value) {
                None
            } else {
                Some(format!("invalid IP CIDR '{value}'"))
            }
        }
        _ => {
            if value.chars().any(|c| c.is_whitespace()) {
                return Some(format!("value contains whitespace '{value}'"));
            }
            if value.contains("://") {
                return Some(format!("value must be a host, not a URL '{value}'"));
            }
            if value.contains('/') {
                return Some(format!("value must not contain '/' '{value}'"));
            }
            if ios_normalize_host(value).is_empty() {
                return Some("empty value".to_owned());
            }
            None
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum IosRoute {
    Bypass,
    Direct,
    Node,
    Reject,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IosRouteDecision {
    pub route: IosRoute,
    pub hit_rule: Option<IosRule>,
    pub fail_closed_reason: Option<String>,
}

pub const IOS_KERNEL_MISSING_REASON: &str =
    "iOS 出站内核缺失（无 libshoes 打包），节点路由 fail-closed，拒绝直连兜底";

pub fn ios_route_decide(host: &str) -> IosRoute {
    let normalized = ios_normalize_host(host);
    if normalized.is_empty() {
        return IosRoute::Node;
    }
    if normalized == "localhost"
        || normalized.ends_with(".local")
        || normalized.ends_with(".ts.net")
        || normalized == "cococolo.xyz"
        || normalized.ends_with(".cococolo.xyz")
    {
        return IosRoute::Bypass;
    }
    if let Some(v4) = ios_parse_ipv4(&normalized) {
        let a = (v4 >> 24) & 0xFF;
        let b = (v4 >> 16) & 0xFF;
        if a == 127
            || a == 10
            || (a == 172 && (16..=31).contains(&b))
            || (a == 192 && b == 168)
            || (a == 100 && (64..=127).contains(&b))
            || a == 0
            || (a == 169 && b == 254)
        {
            return IosRoute::Bypass;
        }
        return IosRoute::Node;
    }
    if normalized.contains(':') {
        return IosRoute::Node;
    }
    if ios_doubao_direct(&normalized) {
        return IosRoute::Direct;
    }
    IosRoute::Node
}

pub fn ios_route_decide_with_rules(
    host: &str,
    user_rules: &[IosRule],
    ad_block_enabled: bool,
) -> (IosRoute, Option<IosRule>) {
    let base = ios_route_decide(host);
    if base == IosRoute::Bypass {
        return (base, None);
    }
    let Some(hit) = ios_rule_engine_decide(host, user_rules, ad_block_enabled) else {
        return (base, None);
    };
    let route = match hit.action {
        IosRuleAction::Direct => IosRoute::Direct,
        IosRuleAction::Node => IosRoute::Node,
        IosRuleAction::Reject => IosRoute::Reject,
    };
    (route, Some(hit.rule))
}

pub fn ios_route_resolve(
    host: &str,
    user_rules: &[IosRule],
    ad_block_enabled: bool,
    kernel_available: bool,
    selected_node_name: Option<&str>,
) -> IosRouteDecision {
    let (route, hit_rule) = ios_route_decide_with_rules(host, user_rules, ad_block_enabled);
    if route != IosRoute::Node {
        return IosRouteDecision {
            route,
            hit_rule,
            fail_closed_reason: None,
        };
    }
    if !kernel_available {
        return IosRouteDecision {
            route,
            hit_rule,
            fail_closed_reason: Some(IOS_KERNEL_MISSING_REASON.to_owned()),
        };
    }
    let selected = selected_node_name.map(|s| s.trim()).unwrap_or("");
    if selected.is_empty() {
        return IosRouteDecision {
            route,
            hit_rule,
            fail_closed_reason: Some(
                "未选中可用节点，节点路由 fail-closed，拒绝直连兜底".to_owned(),
            ),
        };
    }
    IosRouteDecision {
        route,
        hit_rule,
        fail_closed_reason: None,
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum IosLoadGateDecision {
    DirectAllowed,
    ViaProxy { port: u16 },
    FailClosed { reason: String },
}

pub fn ios_load_gate_decision(
    enabled: bool,
    proxy_port: Option<u16>,
    proxy_applied: bool,
    route: IosRoute,
    kernel_available: bool,
    selected_node_name: Option<&str>,
) -> IosLoadGateDecision {
    if !enabled {
        return IosLoadGateDecision::DirectAllowed;
    }
    let Some(port) = proxy_port.filter(|p| *p > 0) else {
        return IosLoadGateDecision::FailClosed {
            reason: "网关开关开但本地代理未启动，拒绝直连加载（fail-closed）".to_owned(),
        };
    };
    if !proxy_applied {
        return IosLoadGateDecision::FailClosed {
            reason: "网关代理配置未设置成功，拒绝加载（fail-closed）".to_owned(),
        };
    }
    if route == IosRoute::Node {
        if !kernel_available {
            return IosLoadGateDecision::FailClosed {
                reason: IOS_KERNEL_MISSING_REASON.to_owned(),
            };
        }
        let selected = selected_node_name.map(|s| s.trim()).unwrap_or("");
        if selected.is_empty() {
            return IosLoadGateDecision::FailClosed {
                reason: "未选中可用节点，拒绝直连加载（fail-closed）".to_owned(),
            };
        }
    }
    if route == IosRoute::Reject {
        return IosLoadGateDecision::FailClosed {
            reason: "命中 REJECT 规则，拒绝连接".to_owned(),
        };
    }
    IosLoadGateDecision::ViaProxy { port }
}

pub fn ios_store_apply_succeeded(applied: bool, needs_confirm: bool, confirmed: bool) -> bool {
    applied && (!needs_confirm || confirmed)
}

// MARK: Latency, selection, failover gate, scheduling, switch log

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IosNodeLatency {
    pub node_name: String,
    pub latency_ms: Option<i64>,
    pub error: Option<String>,
}

impl IosNodeLatency {
    pub fn ok(&self) -> bool {
        self.latency_ms.map(|l| l >= 0).unwrap_or(false)
    }
}

/// Speed-test judgment around the shell's TCP connect: pre-check
/// error category, or `None` when the connect may proceed.
pub fn ios_speed_test_precheck(server: &str, port: i64, timeout_ms: i64) -> Option<String> {
    if timeout_ms <= 0 {
        return Some("invalid_timeout".to_owned());
    }
    if server.is_empty() || !(1..=65535).contains(&port) {
        return Some("invalid_config".to_owned());
    }
    None
}

/// Classify a measured latency; negative is invalid.
pub fn ios_speed_test_result(
    node_name: &str,
    latency_ms: Option<i64>,
    error: Option<String>,
) -> IosNodeLatency {
    match latency_ms {
        Some(latency) if latency < 0 => IosNodeLatency {
            node_name: node_name.to_owned(),
            latency_ms: None,
            error: Some("invalid_latency".to_owned()),
        },
        Some(latency) => IosNodeLatency {
            node_name: node_name.to_owned(),
            latency_ms: Some(latency),
            error: None,
        },
        None => IosNodeLatency {
            node_name: node_name.to_owned(),
            latency_ms: None,
            error,
        },
    }
}

pub fn ios_sort_latencies(results: &[IosNodeLatency]) -> Vec<IosNodeLatency> {
    let mut ok: Vec<IosNodeLatency> = results.iter().filter(|r| r.ok()).cloned().collect();
    ok.sort_by(|a, b| {
        let left = a.latency_ms.unwrap_or(i64::MAX);
        let right = b.latency_ms.unwrap_or(i64::MAX);
        left.cmp(&right).then_with(|| a.node_name.cmp(&b.node_name))
    });
    let mut failed: Vec<IosNodeLatency> = results.iter().filter(|r| !r.ok()).cloned().collect();
    failed.sort_by(|a, b| a.node_name.cmp(&b.node_name));
    ok.extend(failed);
    ok
}

pub fn ios_pick_fastest(latencies: &[IosNodeLatency]) -> Option<String> {
    latencies
        .iter()
        .filter(|r| r.ok() && !r.node_name.trim().is_empty())
        .min_by(|a, b| {
            let left = a.latency_ms.unwrap_or(i64::MAX);
            let right = b.latency_ms.unwrap_or(i64::MAX);
            left.cmp(&right).then_with(|| a.node_name.cmp(&b.node_name))
        })
        .map(|r| r.node_name.clone())
}

pub fn ios_next_after_failure(
    current_name: Option<&str>,
    latencies: &[IosNodeLatency],
    failed_names: &[String],
) -> Option<String> {
    let mut excluded: HashSet<&str> = failed_names.iter().map(String::as_str).collect();
    if let Some(current) = current_name {
        excluded.insert(current);
    }
    let remaining: Vec<IosNodeLatency> = latencies
        .iter()
        .filter(|r| !excluded.contains(r.node_name.as_str()))
        .cloned()
        .collect();
    ios_pick_fastest(&remaining)
}

pub fn ios_resolve_selection(
    manual_name: Option<&str>,
    auto_name: Option<&str>,
    available_names: &[String],
) -> Option<String> {
    let manual = manual_name.map(|s| s.trim()).unwrap_or("");
    if !manual.is_empty() && available_names.iter().any(|n| n == manual) {
        return Some(manual.to_owned());
    }
    let auto = auto_name.map(|s| s.trim()).unwrap_or("");
    if !auto.is_empty() && available_names.iter().any(|n| n == auto) {
        return Some(auto.to_owned());
    }
    None
}

/// Active node name: runtime current first, then manual, then auto;
/// names pointing at deleted nodes fall through.
pub fn ios_active_node_name(
    current_name: Option<&str>,
    manual_name: Option<&str>,
    auto_name: Option<&str>,
    available_names: &[String],
) -> Option<String> {
    if let Some(current) = current_name {
        if available_names.iter().any(|n| n == current) {
            return Some(current.to_owned());
        }
    }
    ios_resolve_selection(manual_name, auto_name, available_names)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IosFailoverGate {
    pub threshold: i64,
    pub window_ms: i64,
    pub cooldown_ms: i64,
    pub failure_times_ms: Vec<i64>,
    pub last_triggered_ms: Option<i64>,
}

impl Default for IosFailoverGate {
    fn default() -> Self {
        Self::new(3, 60_000, 30_000)
    }
}

impl IosFailoverGate {
    pub fn new(threshold: i64, window_ms: i64, cooldown_ms: i64) -> Self {
        Self {
            threshold: threshold.max(1),
            window_ms: window_ms.max(1),
            cooldown_ms: cooldown_ms.max(0),
            failure_times_ms: Vec::new(),
            last_triggered_ms: None,
        }
    }

    /// Record one node failure; true means fail over now.
    pub fn record_failure(&mut self, now_ms: i64) -> bool {
        if let Some(last) = self.last_triggered_ms {
            if now_ms - last < self.cooldown_ms {
                return false;
            }
        }
        self.failure_times_ms
            .retain(|t| now_ms - *t < self.window_ms && *t <= now_ms);
        self.failure_times_ms.push(now_ms);
        if (self.failure_times_ms.len() as i64) < self.threshold {
            return false;
        }
        self.failure_times_ms.clear();
        self.last_triggered_ms = Some(now_ms);
        true
    }

    pub fn record_success(&mut self) {
        self.failure_times_ms.clear();
    }
}

pub fn ios_subscription_is_due(last_updated_at_ms: i64, interval_hours: i64, now_ms: i64) -> bool {
    if interval_hours <= 0 {
        return false;
    }
    if last_updated_at_ms <= 0 {
        return true;
    }
    let interval_ms = interval_hours.saturating_mul(60 * 60 * 1000);
    now_ms - last_updated_at_ms >= interval_ms
}

pub fn ios_subscription_should_update(
    url: &str,
    last_updated_at_ms: i64,
    interval_hours: i64,
    now_ms: i64,
) -> bool {
    if url.trim().is_empty() {
        return false;
    }
    ios_subscription_is_due(last_updated_at_ms, interval_hours, now_ms)
}

pub fn ios_clamp_interval_hours(text: &str, fallback: i64) -> i64 {
    match text.trim().parse::<i64>() {
        Ok(value) if value >= 0 => value.min(720),
        _ => fallback,
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IosSwitchRecord {
    pub at_ms: i64,
    pub from_name: Option<String>,
    pub to_name: Option<String>,
    pub reason: String,
}

pub fn ios_switch_log_append(
    records: &[IosSwitchRecord],
    record: IosSwitchRecord,
    capacity: i64,
) -> Vec<IosSwitchRecord> {
    let capacity = capacity.max(1) as usize;
    let mut out = records.to_vec();
    out.push(record);
    if out.len() > capacity {
        out.drain(0..out.len() - capacity);
    }
    out
}

pub fn ios_switch_log_lines(records: &[IosSwitchRecord]) -> Vec<String> {
    fn one_line(value: Option<&str>) -> Option<String> {
        let flattened = value?
            .replace('\n', " ")
            .replace('\r', " ")
            .trim()
            .to_owned();
        if flattened.is_empty() {
            None
        } else {
            Some(flattened)
        }
    }
    records
        .iter()
        .map(|r| {
            format!(
                "{} {} -> {} : {}",
                r.at_ms,
                one_line(r.from_name.as_deref()).unwrap_or_else(|| "-".to_owned()),
                one_line(r.to_name.as_deref()).unwrap_or_else(|| "-".to_owned()),
                one_line(Some(&r.reason)).unwrap_or_default()
            )
        })
        .collect()
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IosSubscriptionCleanup {
    pub manual_name: Option<String>,
    pub auto_name: Option<String>,
    pub current_name: Option<String>,
    pub latency_names: Vec<String>,
}

/// After a subscription import, drop manual/auto/current/latency
/// entries that point at nodes no longer present.
pub fn ios_subscription_cleanup(
    manual_name: Option<&str>,
    auto_name: Option<&str>,
    current_name: Option<&str>,
    latency_names: &[String],
    available_names: &[String],
) -> IosSubscriptionCleanup {
    let keep = |name: Option<&str>| -> Option<String> {
        name.filter(|n| available_names.iter().any(|a| a == n))
            .map(str::to_owned)
    };
    IosSubscriptionCleanup {
        manual_name: keep(manual_name),
        auto_name: keep(auto_name),
        current_name: keep(current_name),
        latency_names: latency_names
            .iter()
            .filter(|n| available_names.iter().any(|a| a == *n))
            .cloned()
            .collect(),
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IosSpeedSelection {
    pub auto_name: Option<String>,
    pub current_name: Option<String>,
}

/// After a speed test: auto is fastest; a reachable manual node is
/// restored as current, with no manual current follows auto, and an
/// unreachable manual keeps the current failover choice.
pub fn ios_speed_selection(
    manual_name: Option<&str>,
    current_name: Option<&str>,
    results: &[IosNodeLatency],
) -> IosSpeedSelection {
    let auto_name = ios_pick_fastest(results);
    let reachable: HashSet<&str> = results
        .iter()
        .filter(|r| r.ok())
        .map(|r| r.node_name.as_str())
        .collect();
    let current = match manual_name {
        Some(manual) if reachable.contains(manual) => Some(manual.to_owned()),
        None => auto_name.clone(),
        _ => current_name.map(str::to_owned),
    };
    IosSpeedSelection {
        auto_name,
        current_name: current,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn anytls_link() -> String {
        "anytls://secret@jp.example.com:443?sni=jp.example.com#JP-01".to_owned()
    }

    #[test]
    fn parse_link_list_and_dedup() {
        let text = format!("{}\n{}\n", anytls_link(), anytls_link());
        let result = ios_parse_subscription(&text);
        assert_eq!(result.nodes.len(), 1);
        assert_eq!(result.nodes[0].name, "JP-01");
        assert!(result.errors.is_empty());
        assert_eq!(ios_region_of("JP-01"), "日本");
    }

    #[test]
    fn parse_bad_subscription_collects_errors() {
        let result = ios_parse_subscription("trojan://x@h:443#n\nnot a subscription!!!");
        assert!(result.nodes.is_empty());
        assert!(!result.errors.is_empty());
        let empty = ios_parse_subscription("  ");
        assert_eq!(empty.errors, vec!["订阅内容为空".to_owned()]);
        let empty_nodes = ios_parse_subscription("proxies: []");
        assert!(empty_nodes.nodes.is_empty());
        assert!(!empty_nodes.errors.is_empty());
    }

    #[test]
    fn parse_base64_and_clash() {
        // base64 of the anytls link above (standard alphabet).
        let encoded =
            "YW55dGxzOi8vc2VjcmV0QGpwLmV4YW1wbGUuY29tOjQ0Mz9zbmk9anAuZXhhbXBsZS5jb20jSlAtMDE=";
        let result = ios_parse_subscription(encoded);
        assert_eq!(result.nodes.len(), 1);
        let clash = "proxies:\n  - name: SG-01\n    type: anytls\n    server: sg.example.com\n    port: 8443\n    password: secret\n    sni: sg.example.com\n";
        let result = ios_parse_subscription(clash);
        assert_eq!(result.nodes.len(), 1);
        assert_eq!(result.nodes[0].config.port, 8443);
    }

    #[test]
    fn route_and_load_gate_fail_closed() {
        let decision = ios_route_resolve("example.com", &[], true, false, None);
        assert_eq!(decision.route, IosRoute::Node);
        assert!(decision.fail_closed_reason.is_some());
        let gate = ios_load_gate_decision(
            true,
            Some(18080),
            true,
            IosRoute::Node,
            false,
            Some("JP-01"),
        );
        assert!(matches!(gate, IosLoadGateDecision::FailClosed { .. }));
        assert_eq!(ios_route_decide("127.0.0.1"), IosRoute::Bypass);
        assert_eq!(ios_route_decide("www.doubao.com"), IosRoute::Direct);
    }

    #[test]
    fn selection_health_and_empty_nodes() {
        let latencies = vec![
            IosNodeLatency {
                node_name: "slow".to_owned(),
                latency_ms: Some(300),
                error: None,
            },
            IosNodeLatency {
                node_name: "fast".to_owned(),
                latency_ms: Some(50),
                error: None,
            },
            IosNodeLatency {
                node_name: "dead".to_owned(),
                latency_ms: None,
                error: Some("connect_failed".to_owned()),
            },
        ];
        assert_eq!(ios_pick_fastest(&latencies).as_deref(), Some("fast"));
        assert_eq!(
            ios_next_after_failure(Some("fast"), &latencies, &[]).as_deref(),
            Some("slow")
        );
        assert_eq!(ios_pick_fastest(&[]), None);
        let mut gate = IosFailoverGate::default();
        assert!(!gate.record_failure(0));
        assert!(!gate.record_failure(1000));
        gate.record_success();
        assert!(!gate.record_failure(2000));
        assert!(!gate.record_failure(3000));
        assert!(gate.record_failure(4000));
        assert!(!gate.record_failure(5000));
    }

    #[test]
    fn rule_text_and_engine() {
        let parsed = ios_parse_rule_text(
            "DOMAIN-SUFFIX,example.com,PROXY\nIP-CIDR,203.0.113.0/24,DIRECT\nBAD,x,DIRECT\n",
        );
        assert_eq!(parsed.rules.len(), 2);
        assert_eq!(parsed.errors.len(), 1);
        let hit =
            ios_rule_engine_decide("www.example.com", &parsed.rules, false).expect("user rule hit");
        assert_eq!(hit.action, IosRuleAction::Node);
        assert!(ios_matches_cidr("203.0.113.9", "203.0.113.0/24"));
        assert!(!ios_matches_cidr("203.0.114.9", "203.0.113.0/24"));
    }
}
