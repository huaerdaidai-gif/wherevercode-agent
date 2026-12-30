//! 规则与订阅配置的校验：纯逻辑，不做真实网络 IO。
//!
//! 校验范围：
//! - 用户规则：后缀非空、字符合法、无空动作组合
//! - 订阅组：组名非空、节点列表非空、节点名非空
//!
//! 订阅组的校验入口也可经 [`crate::subscription::validate_group`] 调用，
//! 两者共用本模块的错误类型。
//!
//! 内部按 error / rule 拆分，本模块 re-export，公开路径不变。

mod error;
mod rule;

pub use error::ValidationError;
pub use rule::{validate_rule, validate_rule_source, validate_rules};
