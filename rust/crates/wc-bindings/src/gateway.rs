//! Gateway routing decision exposed to the shells.
//!
//! Whole gateway: decide, subscription parsing, node
//! selection/health, route, rule import, TLS/IP judgments.
//!
//! This is the minimal `wc-gateway` shell contract: one pure
//! `decide` call (host + rule-set switches + user suffix rules ->
//! action + matched-rule explanation). Subscription parsing, node
//! selection, health checks and the config/subscription contract
//! deliberately do not cross this boundary, and no node or
//! subscription data is accepted here, so nothing sensitive can
//! leak into shell logs through this surface. Inputs are validated
//! and rejected with [`BindingError::InvalidArgument`] without
//! echoing them back; verdicts stay in `wc-gateway` and this
//! module only maps values across the FFI boundary. Shells treat
//! recoverable runtime/binding failures as no verdict and fall
//! back to their legacy decision; fatal errors are not swallowed.
//!
//! SPDX-License-Identifier: Apache-2.0

use crate::error::BindingError;

/// Routing action decided by `wc-gateway`, with stable wire values
/// (append-only; never renumber).
#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum GatewayAction {
    Direct = 0,
    Node = 1,
    Reject = 2,
}

impl GatewayAction {
    fn to_core(self) -> wc_gateway::RuleAction {
        match self {
            GatewayAction::Direct => wc_gateway::RuleAction::Direct,
            GatewayAction::Node => wc_gateway::RuleAction::Node,
            GatewayAction::Reject => wc_gateway::RuleAction::Reject,
        }
    }

    fn from_core(action: wc_gateway::RuleAction) -> Self {
        match action {
            wc_gateway::RuleAction::Direct => GatewayAction::Direct,
            wc_gateway::RuleAction::Node => GatewayAction::Node,
            wc_gateway::RuleAction::Reject => GatewayAction::Reject,
        }
    }
}

/// One user suffix rule. Later rules override earlier ones on the
/// same suffix, matching `wc_gateway::decide`.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayUserRule {
    pub suffix: String,
    pub action: GatewayAction,
}

/// Owned copy of one `wc-gateway` decision.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayDecision {
    pub action: GatewayAction,
    /// Explanation of the matched rule; `None` for the fallback.
    pub matched_rule: Option<String>,
}

/// Cap on user rules per call, so a hostile shell payload cannot
/// turn one decision into unbounded work.
const MAX_USER_RULES: usize = 512;

/// Normalize and validate one host or rule suffix: lowercase, no
/// leading `*.`/`.` (suffix spelling), no trailing dot, labels of
/// `[a-z0-9-]` not starting or ending with `-`. Anything else
/// (empty, whitespace, `/`, `:`, `*`, non-ASCII, oversized) is
/// rejected without echoing the input.
fn normalize_domain(raw: &str) -> Result<String, BindingError> {
    let lowered = raw.trim().to_lowercase();
    let stripped = lowered
        .strip_prefix("*.")
        .or_else(|| lowered.strip_prefix('.'))
        .unwrap_or(&lowered);
    let domain = stripped.strip_suffix('.').unwrap_or(stripped);
    if domain.is_empty() || domain.len() > 253 {
        return Err(BindingError::InvalidArgument);
    }
    for label in domain.split('.') {
        if label.is_empty()
            || label.len() > 63
            || label.starts_with('-')
            || label.ends_with('-')
            || !label
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        {
            return Err(BindingError::InvalidArgument);
        }
    }
    Ok(domain.to_owned())
}

/// Decide routing for `host` via `wc_gateway::decide`.
pub(crate) fn gateway_decide(
    host: String,
    cn_direct_enabled: bool,
    foreign_node_enabled: bool,
    ad_block_enabled: bool,
    user_rules: Vec<GatewayUserRule>,
) -> Result<GatewayDecision, BindingError> {
    let host = normalize_domain(&host)?;
    if user_rules.len() > MAX_USER_RULES {
        return Err(BindingError::InvalidArgument);
    }
    let mut rules = Vec::with_capacity(user_rules.len());
    for rule in user_rules {
        let suffix = normalize_domain(&rule.suffix)?;
        rules.push(wc_gateway::Rule::new(
            &suffix,
            rule.action.to_core(),
            wc_gateway::RuleSource::User,
        ));
    }
    let config = wc_gateway::GatewayConfig {
        cn_direct_enabled,
        foreign_node_enabled,
        ad_block_enabled,
    };
    let decision = wc_gateway::decide(&host, &config, &rules);
    Ok(GatewayDecision {
        action: GatewayAction::from_core(decision.action()),
        matched_rule: decision.matched_rule().map(str::to_owned),
    })
}

// ---- Whole-gateway surface (subscription/selection/route) ----
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayParsedNode {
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
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayParseError {
    pub line: u32,
    pub reason: String,
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewaySubscriptionParse {
    pub nodes: Vec<GatewayParsedNode>,
    pub errors: Vec<GatewayParseError>,
}
pub(crate) fn gateway_parse_subscription(
    input: String,
) -> Result<GatewaySubscriptionParse, BindingError> {
    if input.chars().count() > 2_000_000 {
        return Err(BindingError::InvalidArgument);
    }
    let r = wc_gateway::subscription::parse::parse_subscription(&input);
    Ok(GatewaySubscriptionParse {
        nodes: r
            .nodes
            .into_iter()
            .map(|n| GatewayParsedNode {
                name: n.name,
                node_type: n.node_type,
                server: n.server,
                port: n.port,
                sni: n.sni,
                password: n.password,
                uuid: n.uuid,
                reality_public_key: n.reality_public_key,
                short_id: n.short_id,
                flow: n.flow,
                tls_verify: n.tls_verify,
            })
            .collect(),
        errors: r
            .errors
            .into_iter()
            .map(|e| GatewayParseError {
                line: e.line,
                reason: e.reason,
            })
            .collect(),
    })
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewaySelectionNode {
    pub id: String,
    pub name: String,
    pub latency_ms: Option<u32>,
    pub consecutive_failures: u32,
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewaySelectionDecision {
    pub selected_id: Option<String>,
    pub reason: String,
    pub ranked_ids: Vec<String>,
    pub healthy_ids: Vec<String>,
    pub all_unreachable: bool,
}
pub(crate) fn gateway_judge_selection(
    nodes: Vec<GatewaySelectionNode>,
    manual_id: Option<String>,
    current_id: Option<String>,
    failed_current: bool,
) -> Result<GatewaySelectionDecision, BindingError> {
    if nodes.len() > 500 {
        return Err(BindingError::InvalidArgument);
    }
    let ns: Vec<_> = nodes
        .into_iter()
        .map(|n| wc_gateway::subscription::judge::SelectionNode {
            id: n.id,
            name: n.name,
            latency_ms: n.latency_ms,
            consecutive_failures: n.consecutive_failures,
        })
        .collect();
    let d = wc_gateway::subscription::judge::judge_selection(
        &ns,
        manual_id.as_deref(),
        current_id.as_deref(),
        failed_current,
    );
    Ok(GatewaySelectionDecision {
        selected_id: d.selected_id,
        reason: d.reason,
        ranked_ids: d.ranked_ids,
        healthy_ids: d.healthy_ids,
        all_unreachable: d.all_unreachable,
    })
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayCustomRule {
    pub rule_type: String,
    pub value: String,
    pub action: String,
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayRouteDecision {
    pub route: String,
    pub rule: String,
}
#[allow(clippy::too_many_arguments)]
pub(crate) fn gateway_judge_route(
    host: String,
    cn_direct: bool,
    foreign_node: bool,
    ad_block: bool,
    custom: Vec<GatewayCustomRule>,
    bytedance: Vec<String>,
    cn: Vec<String>,
    foreign: Vec<String>,
    ad: Vec<String>,
) -> Result<GatewayRouteDecision, BindingError> {
    if host.len() > 512
        || custom.len() > 512
        || bytedance.len() + cn.len() + foreign.len() + ad.len() > 100_000
    {
        return Err(BindingError::InvalidArgument);
    }
    let cs: Vec<_> = custom
        .into_iter()
        .map(|r| wc_gateway::subscription::judge::CustomRule {
            rule_type: r.rule_type,
            value: r.value,
            action: r.action,
        })
        .collect();
    let t = wc_gateway::subscription::judge::RouteTables {
        bytedance: &bytedance,
        cn: &cn,
        foreign: &foreign,
        ad: &ad,
    };
    let d = wc_gateway::subscription::judge::judge_route(
        &host,
        cn_direct,
        foreign_node,
        ad_block,
        &cs,
        &t,
    );
    Ok(GatewayRouteDecision {
        route: d.route,
        rule: d.rule,
    })
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayRuleImport {
    pub rules: Vec<GatewayCustomRule>,
    pub errors: Vec<String>,
}
pub(crate) fn gateway_parse_rule_import(input: String) -> Result<GatewayRuleImport, BindingError> {
    if input.chars().count() > 2_000_000 {
        return Err(BindingError::InvalidArgument);
    }
    let r = wc_gateway::subscription::judge::parse_rule_import(&input);
    Ok(GatewayRuleImport {
        rules: r
            .rules
            .into_iter()
            .map(|x| GatewayCustomRule {
                rule_type: x.rule_type,
                value: x.value,
                action: x.action,
            })
            .collect(),
        errors: r.errors,
    })
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayTlsProbePlan {
    pub sni_host_name: Option<String>,
    pub endpoint_algorithm: Option<String>,
    pub peer_host: String,
}
pub(crate) fn gateway_tls_probe_plan(
    server: String,
    sni: String,
    tls_verify: bool,
) -> GatewayTlsProbePlan {
    let p = wc_gateway::subscription::judge::tls_probe_plan(&server, &sni, tls_verify);
    GatewayTlsProbePlan {
        sni_host_name: p.sni_host_name,
        endpoint_algorithm: p.endpoint_algorithm,
        peer_host: p.peer_host,
    }
}
pub(crate) fn gateway_is_public_address(ip: String) -> bool {
    wc_gateway::subscription::judge::is_public_address(&ip)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rule(suffix: &str, action: GatewayAction) -> GatewayUserRule {
        GatewayUserRule {
            suffix: suffix.to_owned(),
            action,
        }
    }

    #[test]
    fn user_rule_decides_and_explains() {
        let d = gateway_decide(
            "Mail.Example.COM.".to_owned(),
            true,
            true,
            false,
            vec![rule("*.example.com", GatewayAction::Reject)],
        )
        .expect("valid input");
        assert_eq!(d.action, GatewayAction::Reject);
        assert_eq!(d.matched_rule.as_deref(), Some("user rule: example.com"));
    }

    #[test]
    fn later_user_rule_overrides_earlier() {
        let d = gateway_decide(
            "a.example.com".to_owned(),
            true,
            true,
            false,
            vec![
                rule("example.com", GatewayAction::Direct),
                rule("example.com", GatewayAction::Node),
            ],
        )
        .expect("valid input");
        assert_eq!(d.action, GatewayAction::Node);
    }

    #[test]
    fn suffix_boundary_no_false_match() {
        let d = gateway_decide(
            "notexample.com".to_owned(),
            true,
            true,
            false,
            vec![rule("example.com", GatewayAction::Reject)],
        )
        .expect("valid input");
        assert_ne!(d.action, GatewayAction::Reject);
        assert_ne!(d.matched_rule.as_deref(), Some("user rule: example.com"));
    }

    #[test]
    fn invalid_inputs_are_rejected_not_echoed() {
        for bad in [
            "",
            " ",
            "a b.com",
            "http://x.com",
            "x.com:443",
            "*.com..",
            "-x.com",
            "x-.com",
            "排队.com",
        ] {
            assert_eq!(
                gateway_decide(bad.to_owned(), true, true, false, vec![]),
                Err(BindingError::InvalidArgument),
                "host must be rejected"
            );
        }
        assert_eq!(
            gateway_decide(
                "a.example.com".to_owned(),
                true,
                true,
                false,
                vec![rule("bad suffix", GatewayAction::Direct)],
            ),
            Err(BindingError::InvalidArgument)
        );
        let too_many = vec![rule("example.com", GatewayAction::Direct); MAX_USER_RULES + 1];
        assert_eq!(
            gateway_decide("a.example.com".to_owned(), true, true, false, too_many),
            Err(BindingError::InvalidArgument)
        );
    }

    #[test]
    fn whole_gateway_parse_select_route() {
        let p = gateway_parse_subscription("anytls://pw@a.example.com#JP\nbad".into()).unwrap();
        assert_eq!(p.nodes.len(), 1);
        assert_eq!(p.errors.len(), 1);
        assert!(gateway_parse_subscription(" ".into())
            .unwrap()
            .nodes
            .is_empty());
        let d = gateway_judge_selection(
            vec![GatewaySelectionNode {
                id: "a".into(),
                name: "a".into(),
                latency_ms: None,
                consecutive_failures: 3,
            }],
            None,
            Some("a".into()),
            false,
        )
        .unwrap();
        assert!(d.all_unreachable);
        let r = gateway_judge_route(
            "unknown.example".into(),
            true,
            true,
            false,
            vec![],
            vec![],
            vec![],
            vec![],
            vec![],
        )
        .unwrap();
        assert_eq!(r.route, "NODE");
    }
}
