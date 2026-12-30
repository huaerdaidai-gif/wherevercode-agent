//! 出站网关规则引擎：纯决策逻辑，不做真实网络 IO。
//!
//! 模块划分：
//! - 根模块：规则定义、匹配优先级、决策函数（内部按 rule / config /
//!   decision / suffix / builtin / engine / table 拆分，根部 re-export，
//!   公开路径不变）
//! - [`subscription`]：订阅节点选择与故障转移
//! - [`validation`]：规则与节点配置的校验
//!
//! # 规则匹配优先级（从高到低）
//! 1. 用户规则（后缀匹配，后添加的覆盖先添加的）
//! 2. 内置广告拦截（Reject）
//! 3. 内置国外域名（Node）
//! 4. 内置国内域名（Direct）
//! 5. 兜底：直连

// unsafe 审计：本 crate 为纯决策逻辑，禁止引入任何 unsafe 代码，
// 由编译器在编译期强制保证（cargo-geiger / unsafe 审计的根因修复）。
#![forbid(unsafe_code)]

mod builtin;
mod config;
mod decision;
mod engine;
mod rule;
mod suffix;
mod table;

pub mod subscription;
pub mod validation;

pub use config::GatewayConfig;
pub use decision::Decision;
pub use engine::decide;
pub use rule::{Rule, RuleAction, RuleSource};
pub use table::UserRuleTable;

pub(crate) use suffix::normalize_suffix;
