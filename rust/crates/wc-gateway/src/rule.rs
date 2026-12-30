//! 规则定义：动作、来源与一条规则。

use crate::suffix::normalize_suffix;

/// 规则命中后的动作
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RuleAction {
    /// 直连
    Direct,
    /// 走节点
    Node,
    /// 拒绝（如广告）
    Reject,
}

/// 规则来源
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RuleSource {
    Builtin,
    User,
}

/// 一条规则。字段私有：只能经 [`Rule::new`] 构造，`suffix` 恒为
/// 规范化形式（小写、无前导点、无首尾空白），外部无法用结构体
/// 字面量绕过规范化、也无法事后改写。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Rule {
    pub(crate) suffix: String,
    pub(crate) action: RuleAction,
    pub(crate) source: RuleSource,
}

impl Rule {
    pub fn new(suffix: &str, action: RuleAction, source: RuleSource) -> Self {
        Rule {
            suffix: normalize_suffix(suffix),
            action,
            source,
        }
    }

    /// 域名后缀，如 "google.com"（恒为规范化形式）
    pub fn suffix(&self) -> &str {
        &self.suffix
    }

    pub fn action(&self) -> RuleAction {
        self.action
    }

    pub fn source(&self) -> RuleSource {
        self.source
    }
}
