//! 用户规则表：按规范化后缀去重。

use std::collections::HashMap;

use crate::rule::Rule;
use crate::suffix::normalize_suffix;

/// 用户规则表辅助类型：按 suffix 去重
#[derive(Debug)]
pub struct UserRuleTable {
    map: HashMap<String, Rule>,
}

impl UserRuleTable {
    pub fn new() -> Self {
        UserRuleTable {
            map: HashMap::new(),
        }
    }

    pub fn add(&mut self, mut rule: Rule) {
        // Rule::new 已规范化 suffix；入表前再规范化一次是幂等的
        // 纵深防御，保证去重键恒为规范化形式。
        rule.suffix = normalize_suffix(&rule.suffix);
        self.map.insert(rule.suffix.clone(), rule);
    }

    pub fn rules(&self) -> Vec<Rule> {
        let mut v: Vec<Rule> = self.map.values().cloned().collect();
        v.sort_by(|a, b| a.suffix.cmp(&b.suffix));
        v
    }
}

impl Default for UserRuleTable {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{RuleAction, RuleSource};

    #[test]
    fn user_rule_table_dedups() {
        let mut t = UserRuleTable::new();
        t.add(Rule::new("a.com", RuleAction::Direct, RuleSource::User));
        t.add(Rule::new("a.com", RuleAction::Reject, RuleSource::User));
        assert_eq!(t.rules().len(), 1);
        assert_eq!(t.rules()[0].action, RuleAction::Reject);
    }

    #[test]
    fn user_rule_table_dedups_leading_dot() {
        let mut t = UserRuleTable::new();
        t.add(Rule::new(".a.com", RuleAction::Direct, RuleSource::User));
        t.add(Rule::new("a.com", RuleAction::Reject, RuleSource::User));
        assert_eq!(t.rules().len(), 1);
        assert_eq!(t.rules()[0].suffix, "a.com");
        assert_eq!(t.rules()[0].action, RuleAction::Reject);
    }
}
