//! 节点选择纯函数：可用性/健康过滤与策略挑选，select 与 failover 共用。

use super::health::HealthState;
use super::node::{SelectorStrategy, SubNode};

/// 可用节点下标：延迟在阈值内、健康、且不在排除位。
/// 健康记录缺失（下标越界）时视为健康，与原 select/failover 一致。
pub(crate) fn available_indices(
    nodes: &[SubNode],
    health: &[HealthState],
    max_latency_ms: u32,
    exclude: Option<usize>,
) -> Vec<usize> {
    (0..nodes.len())
        .filter(|&i| {
            Some(i) != exclude
                && nodes[i].is_available(max_latency_ms)
                && health.get(i).map(|h| h.is_healthy()).unwrap_or(true)
        })
        .collect()
}

/// 在非空可用下标中按策略挑选一个。
pub(crate) fn pick_index(
    strategy: SelectorStrategy,
    nodes: &[SubNode],
    available: &[usize],
    rr_cursor: usize,
) -> usize {
    match strategy {
        SelectorStrategy::Ordered => available[0],
        SelectorStrategy::LowestLatency => available
            .iter()
            .copied()
            .min_by_key(|&i| nodes[i].latency_ms.unwrap_or(u32::MAX))
            .unwrap(),
        SelectorStrategy::RoundRobin => {
            // 从游标开始找第一个可用位置
            let pos = available.iter().position(|&i| i >= rr_cursor).unwrap_or(0);
            available[pos]
        }
    }
}
