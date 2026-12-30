//! `decide` 决策函数的单元测试（从 engine.rs 拆出，行为不变）。

use crate::config::GatewayConfig;
use crate::decision::Decision;
use crate::engine::decide;
use crate::rule::{Rule, RuleAction, RuleSource};
use crate::suffix::suffix_matches;

fn cfg() -> GatewayConfig {
    GatewayConfig::default()
}

#[test]
fn user_rule_overrides_builtin() {
    let users = vec![Rule::new(
        "google.com",
        RuleAction::Direct,
        RuleSource::User,
    )];
    let d = decide("mail.google.com", &cfg(), &users);
    assert_eq!(d.action, RuleAction::Direct);
    assert_eq!(d.matched_rule.as_deref(), Some("user rule: google.com"));
}

#[test]
fn user_reject_beats_builtin_foreign() {
    let users = vec![Rule::new(
        "github.com",
        RuleAction::Reject,
        RuleSource::User,
    )];
    let d = decide("gist.github.com", &cfg(), &users);
    assert_eq!(d.action, RuleAction::Reject);
}

#[test]
fn ad_reject_beats_builtin_foreign() {
    // ad.google.com 在广告表，也在 google.com 的国外表内
    let d = decide("ad.google.com", &cfg(), &[]);
    assert_eq!(d.action, RuleAction::Reject);
}

#[test]
fn suffix_boundary_no_false_match() {
    let users = vec![Rule::new(
        "example.com",
        RuleAction::Reject,
        RuleSource::User,
    )];
    let d = decide("badexample.com", &cfg(), &users);
    assert_eq!(d.matched_rule, None);
    assert_eq!(d.action, RuleAction::Direct);
}

#[test]
fn suffix_boundary_positive_match() {
    let users = vec![Rule::new(
        "example.com",
        RuleAction::Reject,
        RuleSource::User,
    )];
    assert_eq!(
        decide("www.example.com", &cfg(), &users).action,
        RuleAction::Reject
    );
    assert_eq!(
        decide("example.com", &cfg(), &users).action,
        RuleAction::Reject
    );
}

#[test]
fn reject_builtin_ad_hit() {
    let d = decide("ads.doubleclick.net", &cfg(), &[]);
    assert_eq!(d.action, RuleAction::Reject);
    assert_eq!(d.matched_rule.as_deref(), Some("builtin ad-block"));
}

#[test]
fn builtin_foreign_goes_node() {
    let d = decide("docs.google.com", &cfg(), &[]);
    assert_eq!(d.action, RuleAction::Node);
    assert_eq!(d.matched_rule.as_deref(), Some("builtin foreign -> node"));
}

#[test]
fn builtin_cn_goes_direct() {
    let d = decide("www.baidu.com", &cfg(), &[]);
    assert_eq!(d.action, RuleAction::Direct);
    assert_eq!(d.matched_rule.as_deref(), Some("builtin cn -> direct"));
}

#[test]
fn foreign_node_disabled_falls_back() {
    let c = GatewayConfig {
        foreign_node_enabled: false,
        ..GatewayConfig::default()
    };
    let d = decide("docs.google.com", &c, &[]);
    assert_eq!(d.action, RuleAction::Direct);
    assert_eq!(d.matched_rule, None);
}

#[test]
fn ad_block_disabled_skips_reject() {
    // 新预期：ad_block_disabled 时 ad.google.com 不再 Reject，
    // 落到下一优先级——内置国外域名 google.com，走 Node。
    let c = GatewayConfig {
        ad_block_enabled: false,
        ..GatewayConfig::default()
    };
    let d = decide("ad.google.com", &c, &[]);
    assert_eq!(d.action, RuleAction::Node);
    assert_eq!(d.matched_rule.as_deref(), Some("builtin foreign -> node"));
}

#[test]
fn reject_action_works_for_user_rule() {
    let users = vec![Rule::new(
        "example.com",
        RuleAction::Reject,
        RuleSource::User,
    )];
    let d = decide("www.example.com", &cfg(), &users);
    assert_eq!(d.action, RuleAction::Reject);
    assert_eq!(d.matched_rule.as_deref(), Some("user rule: example.com"));
}

#[test]
fn cn_suffix_direct() {
    let d = decide("www.example.cn", &cfg(), &[]);
    assert_eq!(d.action, RuleAction::Direct);
    assert_eq!(d.matched_rule.as_deref(), Some("builtin cn -> direct"));
    let d = decide("example.cn", &cfg(), &[]);
    assert_eq!(d.action, RuleAction::Direct);
    assert_eq!(d.matched_rule.as_deref(), Some("builtin cn -> direct"));
}

#[test]
fn cn_direct_disabled_falls_back() {
    let c = GatewayConfig {
        cn_direct_enabled: false,
        ..GatewayConfig::default()
    };
    let d = decide("www.baidu.com", &c, &[]);
    assert_eq!(d.action, RuleAction::Direct);
    assert_eq!(d.matched_rule, None);
    let d = decide("www.example.cn", &c, &[]);
    assert_eq!(d.action, RuleAction::Direct);
    assert_eq!(d.matched_rule, None);
}

#[test]
fn leading_dot_suffix_matches() {
    // 校验层接受 ".google.com"，匹配层必须同样规范化后命中。
    assert!(suffix_matches("google.com", ".google.com"));
    assert!(suffix_matches("mail.google.com", ".google.com"));
    assert!(suffix_matches("mail.google.com", "google.com"));
    assert!(!suffix_matches("badgoogle.com", ".google.com"));
    // 结构体字面量绕过 Rule::new 时同样成立
    let users = vec![Rule {
        suffix: ".google.com".to_string(),
        action: RuleAction::Reject,
        source: RuleSource::User,
    }];
    assert_eq!(
        decide("mail.google.com", &cfg(), &users).action,
        RuleAction::Reject
    );
    assert_eq!(
        decide("google.com", &cfg(), &users).action,
        RuleAction::Reject
    );
}

#[test]
fn unknown_host_defaults_direct() {
    let d = decide("some-unknown-host.example.org", &cfg(), &[]);
    assert_eq!(d.action, RuleAction::Direct);
    assert_eq!(d.matched_rule, None);
}
