//! 决策引擎：按优先级（用户规则 > 广告拦截 > 国外节点 > 国内直连 > 兜底直连）决策。

use crate::builtin::{BUILTIN_AD, BUILTIN_CN, BUILTIN_FOREIGN};
use crate::config::GatewayConfig;
use crate::decision::Decision;
use crate::rule::{Rule, RuleAction};
use crate::suffix::{normalize_suffix, suffix_matches};

/// 决策函数：按模块文档所述优先级返回决策。
pub fn decide(host: &str, config: &GatewayConfig, user_rules: &[Rule]) -> Decision {
    let host_l = host.to_lowercase();

    // 1. 用户规则优先（后写覆盖先写）
    for rule in user_rules.iter().rev() {
        if suffix_matches(&host_l, &rule.suffix) {
            return Decision {
                action: rule.action,
                matched_rule: Some(format!("user rule: {}", normalize_suffix(&rule.suffix))),
            };
        }
    }

    // 2. 内置广告拦截
    if config.ad_block_enabled && BUILTIN_AD.iter().any(|s| suffix_matches(&host_l, s)) {
        return Decision {
            action: RuleAction::Reject,
            matched_rule: Some("builtin ad-block".to_string()),
        };
    }

    // 3. 国外节点
    if config.foreign_node_enabled && BUILTIN_FOREIGN.iter().any(|s| suffix_matches(&host_l, s)) {
        return Decision {
            action: RuleAction::Node,
            matched_rule: Some("builtin foreign -> node".to_string()),
        };
    }

    // 4. 国内直连
    if config.cn_direct_enabled && BUILTIN_CN.iter().any(|s| suffix_matches(&host_l, s)) {
        return Decision {
            action: RuleAction::Direct,
            matched_rule: Some("builtin cn -> direct".to_string()),
        };
    }

    // 5. 兜底直连
    Decision {
        action: RuleAction::Direct,
        matched_rule: None,
    }
}
