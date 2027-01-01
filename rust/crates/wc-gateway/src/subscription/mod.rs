//! 订阅节点选择与故障转移：类型层实现，不做真实网络 IO。
//!
//! 核心概念：
//! - [`SubNode`]：一个订阅节点（名称、延迟、可用性）
//! - [`SelectorStrategy`]：选择策略（顺序 / 最快延迟 / 轮询加权）
//! - [`SubscriptionGroup`]：节点集合 + 策略 + 故障转移
//! - [`HealthState`]：节点健康状态，用于故障转移决策
//!
//! 内部按 node / health / selection / group / validate 拆分，
//! 本模块 re-export，公开路径不变。

mod group;
mod health;
pub mod judge;
mod node;
pub mod parse;
mod selection;
mod validate;

pub use group::SubscriptionGroup;
pub use health::HealthState;
pub use node::{SelectorStrategy, SubNode};
pub use validate::validate_group;
