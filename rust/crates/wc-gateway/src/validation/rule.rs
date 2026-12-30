//! 用户规则校验：后缀合法性、来源与规范化判重。

use super::error::ValidationError;
use crate::{Rule, RuleAction, RuleSource};

/// 域名字符合法性：字母、数字、点、连字符
fn is_valid_suffix_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || c == '.' || c == '-'
}

/// 校验一条用户规则
pub fn validate_rule(rule: &Rule) -> Result<(), ValidationError> {
    let s = rule.suffix.trim();
    if s.is_empty() {
        return Err(ValidationError::EmptyRuleSuffix);
    }
    if s.len() > 253 {
        return Err(ValidationError::RuleSuffixTooLong {
            suffix: s.to_string(),
        });
    }
    if !s.chars().all(is_valid_suffix_char) {
        return Err(ValidationError::InvalidRuleSuffix {
            suffix: s.to_string(),
        });
    }
    // 不允许以点结尾或出现连续点
    if s.ends_with('.') || s.contains("..") {
        return Err(ValidationError::InvalidRuleSuffix {
            suffix: s.to_string(),
        });
    }
    // 动作本身枚举封闭，这里仅确认来源为 User 时动作可任意；Builtin 不应走用户表
    let _ = (rule.action, rule.source);
    Ok(())
}

/// 校验用户规则列表：逐条合法、来源为 User、规范化后缀不重复
pub fn validate_rules(rules: &[Rule]) -> Result<(), ValidationError> {
    let mut seen = std::collections::HashSet::new();
    for r in rules {
        validate_rule(r)?;
        validate_rule_source(r)?;
        // 重复键必须与匹配层用同一完整规范化（trim + 去前导点 + lowercase），
        // 否则 `a.com` 与 ` a.com ` 会被判为不同键绕过判重
        let key = crate::normalize_suffix(&r.suffix);
        if key.is_empty() {
            return Err(ValidationError::EmptyRuleSuffix);
        }
        if !seen.insert(key) {
            // 重复后缀：后写覆盖先写是语义允许的，但校验层视为可疑配置
            return Err(ValidationError::InvalidRuleSuffix {
                suffix: r.suffix.clone(),
            });
        }
    }
    Ok(())
}

/// 校验动作与来源的组合合法性：用户规则表不应混入内置规则
pub fn validate_rule_source(rule: &Rule) -> Result<(), ValidationError> {
    if rule.source == RuleSource::Builtin {
        return Err(ValidationError::InvalidRuleSuffix {
            suffix: format!("builtin rule in user table: {}", rule.suffix),
        });
    }
    let _ = rule.action == RuleAction::Direct;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rule(suffix: &str) -> Rule {
        Rule::new(suffix, RuleAction::Direct, RuleSource::User)
    }

    #[test]
    fn valid_rule_passes() {
        assert!(validate_rule(&rule("google.com")).is_ok());
        assert!(validate_rule(&rule(".google.com")).is_ok());
    }

    #[test]
    fn empty_suffix_rejected() {
        assert_eq!(
            validate_rule(&rule("")),
            Err(ValidationError::EmptyRuleSuffix)
        );
        assert_eq!(
            validate_rule(&rule("   ")),
            Err(ValidationError::EmptyRuleSuffix)
        );
    }

    #[test]
    fn invalid_chars_rejected() {
        assert!(validate_rule(&rule("foo bar.com")).is_err());
        assert!(validate_rule(&rule("foo/bar.com")).is_err());
        assert!(validate_rule(&rule("中文.com")).is_err());
    }

    #[test]
    fn dot_edge_cases_rejected() {
        assert!(validate_rule(&rule("foo.com.")).is_err());
        assert!(validate_rule(&rule("foo..com")).is_err());
    }

    #[test]
    fn too_long_suffix_rejected() {
        let long = "a".repeat(254);
        assert!(matches!(
            validate_rule(&rule(&long)),
            Err(ValidationError::RuleSuffixTooLong { .. })
        ));
    }

    #[test]
    fn rules_reject_duplicates() {
        let rules = vec![rule("a.com"), rule(".a.com")];
        assert!(validate_rules(&rules).is_err());
    }

    #[test]
    fn rules_ok_when_unique() {
        let rules = vec![rule("a.com"), rule("b.com")];
        assert!(validate_rules(&rules).is_ok());
    }

    #[test]
    fn builtin_source_rejected_in_user_table() {
        let r = Rule::new("a.com", RuleAction::Direct, RuleSource::Builtin);
        assert!(validate_rule_source(&r).is_err());
        assert!(validate_rule_source(&rule("a.com")).is_ok());
    }

    #[test]
    fn validate_rules_rejects_builtin_source() {
        // 列表校验必须落实来源校验，Builtin 不得混入用户规则
        let rules = vec![
            rule("a.com"),
            Rule::new("b.com", RuleAction::Direct, RuleSource::Builtin),
        ];
        assert!(validate_rules(&rules).is_err());
        let only_builtin = vec![Rule::new("b.com", RuleAction::Direct, RuleSource::Builtin)];
        assert!(validate_rules(&only_builtin).is_err());
    }

    #[test]
    fn rules_reject_whitespace_variant_duplicate() {
        // 前后空白变体经完整规范化后与原后缀同键，必须判重
        let rules = vec![
            rule("a.com"),
            Rule {
                suffix: " a.com ".to_string(),
                action: RuleAction::Direct,
                source: RuleSource::User,
            },
        ];
        assert!(validate_rules(&rules).is_err());
        // 空白 + 前导点 + 大小写混合变体同样判重
        let rules = vec![
            rule("a.com"),
            Rule {
                suffix: " .A.com ".to_string(),
                action: RuleAction::Direct,
                source: RuleSource::User,
            },
        ];
        assert!(validate_rules(&rules).is_err());
    }

    #[test]
    fn normalized_empty_suffix_rejected() {
        // 规范化后为空（全空白 / 仅前导点）必须被拒绝
        assert_eq!(
            validate_rule(&rule("   ")),
            Err(ValidationError::EmptyRuleSuffix)
        );
        assert!(validate_rules(&[rule(" . ")]).is_err());
        assert!(validate_rules(&[rule("...")]).is_err());
        assert!(validate_rules(&[rule("   ")]).is_err());
    }

    #[test]
    fn rules_reject_leading_dot_duplicate_literal() {
        // 结构体字面量带前导点时，规范化后仍与无点形式判重
        let rules = vec![
            rule("a.com"),
            Rule {
                suffix: ".A.com".to_string(),
                action: RuleAction::Direct,
                source: RuleSource::User,
            },
        ];
        assert!(validate_rules(&rules).is_err());
    }
}
