//! 决策结果类型。

use crate::rule::RuleAction;

/// 决策结果。字段私有：只能由 [`crate::decide`] 产出，外部只能读。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Decision {
    pub(crate) action: RuleAction,
    pub(crate) matched_rule: Option<String>,
}

impl Decision {
    pub fn action(&self) -> RuleAction {
        self.action
    }

    /// 命中的规则说明；无规则命中时为 None
    pub fn matched_rule(&self) -> Option<&str> {
        self.matched_rule.as_deref()
    }
}
