//! 决策引擎：按优先级（用户规则 > 广告拦截 > 国外节点 > 国内直连 > 兜底直连）决策。
//!
//! 模块结构：决策逻辑仅暴露 [`decide`]；内置表匹配收敛到 [`builtin_hit`]，
//! 单元测试移至 `engine_tests.rs`（同目录，仅测试构建时编译）。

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
    if config.ad_block_enabled {
        if let Some(d) = builtin_hit(&host_l, BUILTIN_AD, RuleAction::Reject, "builtin ad-block") {
            return d;
        }
    }

    // 3. 国外节点
    if config.foreign_node_enabled {
        if let Some(d) =
            builtin_hit(&host_l, BUILTIN_FOREIGN, RuleAction::Node, "builtin foreign -> node")
        {
            return d;
        }
    }

    // 4. 国内直连
    if config.cn_direct_enabled {
        if let Some(d) = builtin_hit(&host_l, BUILTIN_CN, RuleAction::Direct, "builtin cn -> direct")
        {
            return d;
        }
    }

    // 5. 兜底直连
    Decision {
        action: RuleAction::Direct,
        matched_rule: None,
    }
}

/// 内置后缀表命中判定：命中则返回带 `label` 的决策，否则 `None`。
fn builtin_hit(host_l: &str, table: &[&str], action: RuleAction, label: &str) -> Option<Decision> {
    if table.iter().any(|s| suffix_matches(host_l, s)) {
        Some(Decision {
            action,
            matched_rule: Some(label.to_string()),
        })
    } else {
        None
    }
}

#[cfg(test)]
#[path = "engine_tests.rs"]
mod tests;
