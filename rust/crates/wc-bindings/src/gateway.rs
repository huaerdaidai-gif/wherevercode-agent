//! Gateway routing decision exposed to the shells.
//!
//! Minimal decide scope only: subscription parsing, node
//! selection and health checks are separate tasks.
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
}
