//! Deterministic property tests for wc-gateway (seeded PRNG, no
//! external fuzz/property dependency): random user-rule sets over
//! `.invalid` hosts (which no builtin rule can match) checked
//! against a last-matching-rule-wins model, plus case / leading-dot
//! invariance and suffix-boundary non-matches.

use wc_gateway::{decide, GatewayConfig, Rule, RuleAction, RuleSource, UserRuleTable};

struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_f491_4f6c_dd1d)
    }
    fn below(&mut self, bound: usize) -> usize {
        (self.next() % bound as u64) as usize
    }
}

const ACTIONS: [RuleAction; 3] = [RuleAction::Direct, RuleAction::Node, RuleAction::Reject];

/// Random label from a small alphabet so suffix collisions between
/// independently generated hosts and rules actually happen.
fn label(rng: &mut Rng) -> String {
    let len = 1 + rng.below(4);
    (0..len)
        .map(|_| (b'a' + rng.below(4) as u8) as char)
        .collect()
}

fn host(rng: &mut Rng) -> String {
    let labels = 1 + rng.below(3);
    let mut parts: Vec<String> = (0..labels).map(|_| label(rng)).collect();
    parts.push("invalid".to_string());
    parts.join(".")
}

/// Suffix-boundary match, restated independently of the crate.
fn model_matches(host: &str, suffix: &str) -> bool {
    let suffix = suffix.trim().trim_start_matches('.').to_lowercase();
    !suffix.is_empty() && (host == suffix || host.ends_with(&format!(".{suffix}")))
}

#[test]
fn last_matching_user_rule_wins() {
    let mut rng = Rng(0x6a7e_0001_2026_1229);
    let config = GatewayConfig::default();
    for _ in 0..512 {
        let rule_count = rng.below(6);
        let mut rules = Vec::new();
        for _ in 0..rule_count {
            // Rules sometimes carry a leading dot / upper case;
            // Rule::new normalizes them away.
            let mut suffix = host(&mut rng);
            if rng.below(3) == 0 {
                suffix = format!(".{suffix}");
            }
            if rng.below(3) == 0 {
                suffix = suffix.to_uppercase();
            }
            rules.push(Rule::new(
                &suffix,
                ACTIONS[rng.below(ACTIONS.len())],
                RuleSource::User,
            ));
        }
        let target = host(&mut rng);
        let decision = decide(&target, &config, &rules);
        // Model: scan in reverse, first boundary match wins; with
        // no user match an .invalid host falls through every builtin
        // table to the Direct default with no matched rule.
        let expected = rules
            .iter()
            .rev()
            .find(|rule| model_matches(&target, rule.suffix()));
        match expected {
            Some(rule) => {
                assert_eq!(decision.action(), rule.action(), "{target} vs {rules:?}");
                let normalized = rule.suffix().trim().trim_start_matches('.').to_lowercase();
                assert_eq!(
                    decision.matched_rule(),
                    Some(format!("user rule: {normalized}").as_str())
                );
            }
            None => {
                assert_eq!(decision.action(), RuleAction::Direct, "{target}");
                assert_eq!(decision.matched_rule(), None, "{target} vs {rules:?}");
            }
        }
    }
}

#[test]
fn host_case_and_rule_decoration_do_not_change_decision() {
    let mut rng = Rng(0x6a7e_0002_2026_1229);
    let config = GatewayConfig::default();
    for _ in 0..512 {
        let suffix = host(&mut rng);
        let action = ACTIONS[rng.below(ACTIONS.len())];
        let plain = vec![Rule::new(&suffix, action, RuleSource::User)];
        let decorated = vec![Rule::new(
            &format!(".{}", suffix.to_uppercase()),
            action,
            RuleSource::User,
        )];
        // Hosts that match (exact / subdomain) and one that must not
        // (same ending, no label boundary).
        for (target, should_match) in [
            (suffix.clone(), true),
            (format!("www.{suffix}"), true),
            (format!("bad{suffix}"), false),
        ] {
            let expected = decide(&target, &config, &plain);
            assert_eq!(decide(&target.to_uppercase(), &config, &plain), expected);
            assert_eq!(decide(&target, &config, &decorated), expected);
            if should_match {
                assert!(expected.matched_rule().is_some(), "{target} vs {suffix}");
            } else {
                assert_eq!(expected.matched_rule(), None, "{target} vs {suffix}");
            }
        }
    }
}

#[test]
fn user_rule_table_dedups_by_normalized_suffix_last_wins() {
    let mut rng = Rng(0x6a7e_0003_2026_1229);
    for _ in 0..256 {
        let mut table = UserRuleTable::new();
        // Model: normalized suffix -> last action added.
        let mut model: std::collections::HashMap<String, RuleAction> =
            std::collections::HashMap::new();
        for _ in 0..32 {
            let mut suffix = host(&mut rng);
            if rng.below(2) == 0 {
                suffix = format!(".{suffix}");
            }
            if rng.below(2) == 0 {
                suffix = suffix.to_uppercase();
            }
            let action = ACTIONS[rng.below(ACTIONS.len())];
            model.insert(suffix.trim().trim_start_matches('.').to_lowercase(), action);
            table.add(Rule::new(&suffix, action, RuleSource::User));
        }
        let rules = table.rules();
        assert_eq!(rules.len(), model.len());
        // Sorted by suffix, each carrying the last action added.
        let mut sorted = rules.clone();
        sorted.sort_by(|a, b| a.suffix().cmp(b.suffix()));
        assert_eq!(rules, sorted);
        for rule in &rules {
            assert_eq!(model.get(rule.suffix()), Some(&rule.action()));
        }
    }
}
