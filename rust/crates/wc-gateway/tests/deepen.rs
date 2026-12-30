//! wc-gateway 深化负例测试：非法输入拒绝、边界、序列化（规范化）往返。
//!
//! 仅使用公开 API（lib.rs / validation / subscription），不动实现代码。

use wc_gateway::subscription::{
    validate_group, HealthState, SelectorStrategy, SubNode, SubscriptionGroup,
};
use wc_gateway::validation::{
    validate_rule, validate_rule_source, validate_rules, ValidationError,
};
use wc_gateway::{decide, GatewayConfig, Rule, RuleAction, RuleSource, UserRuleTable};

// ---------- 非法输入拒绝：单条规则 ----------

#[test]
fn reject_suffix_with_illegal_chars() {
    for bad in [
        "foo bar.com",
        "foo/bar.com",
        "foo\\bar.com",
        "foo_bar.com",
        "foo@bar.com",
        "中文.com",
        "foo!.com",
        "foo com",
    ] {
        let r = Rule::new(bad, RuleAction::Direct, RuleSource::User);
        assert_eq!(
            validate_rule(&r),
            Err(ValidationError::InvalidRuleSuffix {
                suffix: bad.to_string()
            }),
            "expected reject: {bad}"
        );
    }
}

#[test]
fn reject_suffix_dot_edges() {
    // Rule::new 先规范化（trim + 去前导点 + 小写）：
    // 纯点串规范化为空 -> EmptyRuleSuffix；其余点边 -> InvalidRuleSuffix(规范化后后缀)
    for (bad, expected) in [
        (
            "foo.com.",
            ValidationError::InvalidRuleSuffix {
                suffix: "foo.com.".to_string(),
            },
        ),
        (
            "foo..com",
            ValidationError::InvalidRuleSuffix {
                suffix: "foo..com".to_string(),
            },
        ),
        (".", ValidationError::EmptyRuleSuffix),
        ("..", ValidationError::EmptyRuleSuffix),
        ("...", ValidationError::EmptyRuleSuffix),
        (
            ".foo..com",
            ValidationError::InvalidRuleSuffix {
                suffix: "foo..com".to_string(),
            },
        ),
    ] {
        let r = Rule::new(bad, RuleAction::Direct, RuleSource::User);
        assert_eq!(validate_rule(&r), Err(expected), "expected reject: {bad}");
    }
}

#[test]
fn reject_suffix_whitespace_only() {
    for bad in ["", "   ", "\t", "\n"] {
        let r = Rule::new(bad, RuleAction::Direct, RuleSource::User);
        assert_eq!(validate_rule(&r), Err(ValidationError::EmptyRuleSuffix));
    }
}

#[test]
fn reject_suffix_at_length_boundary() {
    // 253 = 合法上限
    let ok = Rule::new(&"a".repeat(253), RuleAction::Direct, RuleSource::User);
    assert!(validate_rule(&ok).is_ok());
    // 254 = 超限
    let too_long = Rule::new(&"a".repeat(254), RuleAction::Direct, RuleSource::User);
    assert!(matches!(
        validate_rule(&too_long),
        Err(ValidationError::RuleSuffixTooLong { .. })
    ));
}

// ---------- 非法输入拒绝：规则列表 ----------

#[test]
fn rules_reject_builtin_source() {
    let r = Rule::new("a.com", RuleAction::Direct, RuleSource::Builtin);
    let expected = Err(ValidationError::InvalidRuleSuffix {
        suffix: "builtin rule in user table: a.com".to_string(),
    });
    assert_eq!(validate_rule_source(&r), expected);
    assert_eq!(validate_rules(std::slice::from_ref(&r)), expected);
}

#[test]
fn rules_reject_each_illegal_entry_among_valid() {
    let good = Rule::new("a.com", RuleAction::Direct, RuleSource::User);
    let bad = Rule::new("bad!.com", RuleAction::Direct, RuleSource::User);
    assert_eq!(
        validate_rules(&[good.clone(), bad]),
        Err(ValidationError::InvalidRuleSuffix {
            suffix: "bad!.com".to_string()
        })
    );
    // good 自身仍可通过
    assert!(validate_rules(&[good]).is_ok());
}

#[test]
fn rules_reject_duplicates_after_normalization() {
    let variants: Vec<(&str, &str)> = vec![
        ("a.com", "a.COM"),
        ("a.com", " .a.com "),
        ("a.com", "A.com"),
        ("a.com", ".a.com"),
    ];
    for (a, b) in variants {
        // Fields are private: Rule::new is the only construction path
        // and normalizes every variant to the same suffix, which the
        // duplicate check then rejects.
        let rules = vec![
            Rule::new(a, RuleAction::Direct, RuleSource::User),
            Rule::new(b, RuleAction::Direct, RuleSource::User),
        ];
        assert_eq!(
            validate_rules(&rules),
            Err(ValidationError::InvalidRuleSuffix {
                suffix: "a.com".to_string()
            }),
            "duplicate pair: {a} vs {b}"
        );
    }
}

// ---------- 边界：匹配层 ----------

fn cfg() -> GatewayConfig {
    GatewayConfig::default()
}

#[test]
fn match_boundary_no_substring_false_positive() {
    let users = vec![Rule::new(
        "example.com",
        RuleAction::Reject,
        RuleSource::User,
    )];
    for host in ["badexample.com", "example.com.evil.org", "xexample.com"] {
        let d = decide(host, &cfg(), &users);
        assert_eq!(d.matched_rule(), None, "false match on {host}");
        assert_eq!(d.action(), RuleAction::Direct);
    }
}

#[test]
fn match_boundary_case_and_dot_insensitive() {
    let users = vec![Rule::new(
        "Example.COM",
        RuleAction::Reject,
        RuleSource::User,
    )];
    assert_eq!(
        decide("WWW.EXAMPLE.COM", &cfg(), &users).action(),
        RuleAction::Reject
    );
    let users2 = vec![Rule::new(
        ".example.com",
        RuleAction::Reject,
        RuleSource::User,
    )];
    assert_eq!(
        decide("example.com", &cfg(), &users2).action(),
        RuleAction::Reject
    );
    assert_eq!(
        decide("EXAMPLE.com", &cfg(), &users2).action(),
        RuleAction::Reject
    );
}

#[test]
fn match_empty_host_and_empty_rule_never_panic() {
    let users = vec![Rule::new("", RuleAction::Reject, RuleSource::User)];
    let d = decide("", &cfg(), &users);
    assert_eq!(d.action(), RuleAction::Direct);
    assert_eq!(
        decide("anything.example", &cfg(), &[]).action(),
        RuleAction::Direct
    );
}

#[test]
fn roundtrip_rule_new_normalization_is_idempotent() {
    for input in ["a.com", ".a.com", "  A.COM  ", ".A.com"] {
        let r1 = Rule::new(input, RuleAction::Direct, RuleSource::User);
        let r2 = Rule::new(r1.suffix(), RuleAction::Direct, RuleSource::User);
        assert_eq!(
            r1.suffix(),
            r2.suffix(),
            "normalization not idempotent for {input}"
        );
        assert_eq!(r1.suffix(), "a.com");
    }
}

#[test]
fn user_rule_table_roundtrip_preserves_normalized_rules() {
    let mut t = UserRuleTable::new();
    for s in ["b.com", ".a.com", " A.COM "] {
        t.add(Rule::new(s, RuleAction::Node, RuleSource::User));
    }
    let rules = t.rules();
    assert_eq!(rules.len(), 2);
    assert!(rules
        .iter()
        .all(|r| r.suffix() == r.suffix().to_lowercase()));
    // 再经 validate_rules 往返仍合法且不重复
    assert!(validate_rules(&rules).is_ok());
}

// ---------- 边界：订阅组 ----------

#[test]
fn latency_boundary_equal_threshold_is_available() {
    let mut g = SubscriptionGroup::new(
        "g",
        vec![SubNode::new("edge", Some(100))],
        SelectorStrategy::Ordered,
        100,
    );
    assert_eq!(g.select(), Some(0));
    let mut g2 = SubscriptionGroup::new(
        "g",
        vec![SubNode::new("over", Some(101))],
        SelectorStrategy::Ordered,
        100,
    );
    assert_eq!(g2.select(), None);
}

#[test]
fn health_threshold_boundary() {
    let mut h = HealthState::new(1);
    assert!(h.is_healthy());
    h.record_failure();
    assert!(!h.is_healthy());
    h.record_success();
    assert!(h.is_healthy());
    // 阈值 0 被钳制为 1
    let mut h0 = HealthState::new(0);
    h0.record_failure();
    assert!(!h0.is_healthy());
}

#[test]
fn health_failure_counter_saturates() {
    let mut h = HealthState::new(3);
    for _ in 0..1000 {
        h.record_failure();
    }
    assert!(!h.is_healthy());
    h.record_success();
    assert!(h.is_healthy());
}

#[test]
fn validate_group_rejects_all_empty_variants() {
    let nodes = vec![SubNode::new("x", None)];
    let g = SubscriptionGroup::new("", nodes.clone(), SelectorStrategy::Ordered, 100);
    assert_eq!(validate_group(&g), Err(ValidationError::EmptyGroupName));
    let g = SubscriptionGroup::new("   ", nodes.clone(), SelectorStrategy::Ordered, 100);
    assert_eq!(validate_group(&g), Err(ValidationError::EmptyGroupName));
    let g = SubscriptionGroup::new("g", vec![], SelectorStrategy::Ordered, 100);
    assert_eq!(
        validate_group(&g),
        Err(ValidationError::EmptyNodeList {
            group: "g".to_string()
        })
    );
    let g = SubscriptionGroup::new(
        "g",
        vec![SubNode::new("  ", None)],
        SelectorStrategy::Ordered,
        100,
    );
    assert_eq!(
        validate_group(&g),
        Err(ValidationError::EmptyNodeName {
            group: "g".to_string()
        })
    );
    let g = SubscriptionGroup::new("g", nodes, SelectorStrategy::Ordered, 0);
    assert_eq!(
        validate_group(&g),
        Err(ValidationError::ZeroMaxLatency {
            group: "g".to_string()
        })
    );
}

#[test]
fn failover_all_nodes_over_latency_returns_none() {
    let mut g = SubscriptionGroup::new(
        "g",
        vec![SubNode::new("slow", Some(999))],
        SelectorStrategy::Ordered,
        100,
    );
    assert_eq!(g.select(), None);
    assert_eq!(g.failover(), None);
}

#[test]
fn node_name_whitespace_trimmed_on_new() {
    let n = SubNode::new("  jp-01  ", None);
    assert_eq!(n.name(), "jp-01");
    let g = SubscriptionGroup::new(
        " g ",
        vec![SubNode::new("  x ", None)],
        SelectorStrategy::Ordered,
        100,
    );
    assert_eq!(g.name(), "g");
    assert_eq!(g.nodes()[0].name(), "x");
}
