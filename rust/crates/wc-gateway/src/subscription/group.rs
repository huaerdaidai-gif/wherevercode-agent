//! 订阅节点组：节点列表 + 选择策略 + 故障转移。

use super::health::HealthState;
use super::node::{SelectorStrategy, SubNode};
use super::selection::{available_indices, pick_index};

/// 订阅节点组：节点列表 + 选择策略 + 故障转移。
/// 字段私有：`health` 与 `nodes` 按下标一一对应，外部直接改写
/// `nodes` 会使两者错位；增节点只能经 [`SubscriptionGroup::add_node`]。
#[derive(Debug, Clone)]
pub struct SubscriptionGroup {
    pub(crate) name: String,
    pub(crate) nodes: Vec<SubNode>,
    pub(crate) strategy: SelectorStrategy,
    pub(crate) max_latency_ms: u32,
    /// 各节点健康状态，按 nodes 下标对应
    health: Vec<HealthState>,
    /// RoundRobin 游标
    rr_cursor: usize,
    /// 最近一次选中的节点下标（供故障转移时跳过）
    last_selected: Option<usize>,
}

impl SubscriptionGroup {
    pub fn new(
        name: &str,
        nodes: Vec<SubNode>,
        strategy: SelectorStrategy,
        max_latency_ms: u32,
    ) -> Self {
        let n = nodes.len();
        SubscriptionGroup {
            name: name.trim().to_string(),
            nodes,
            strategy,
            max_latency_ms,
            health: vec![HealthState::new(3); n],
            rr_cursor: 0,
            last_selected: None,
        }
    }

    /// 组名（恒为去首尾空白形式）
    pub fn name(&self) -> &str {
        &self.name
    }

    /// 节点列表（只读；增节点用 [`SubscriptionGroup::add_node`]）
    pub fn nodes(&self) -> &[SubNode] {
        &self.nodes
    }

    pub fn strategy(&self) -> SelectorStrategy {
        self.strategy
    }

    /// 延迟阈值（毫秒），超过视为不可用
    pub fn max_latency_ms(&self) -> u32 {
        self.max_latency_ms
    }

    /// 各节点健康状态（与 [`Self::nodes`] 按下标一一对应，只读）
    pub fn health(&self) -> &[HealthState] {
        &self.health
    }

    /// RoundRobin 游标：下一次轮询从此下标起找可用节点
    pub fn rr_cursor(&self) -> usize {
        self.rr_cursor
    }

    /// 最近一次选中的节点下标（故障转移时跳过）
    pub fn last_selected(&self) -> Option<usize> {
        self.last_selected
    }

    /// Rehydrate a persisted group with its health, round-robin
    /// cursor and last-selected index, so a restart neither
    /// resurrects a circuit-broken node nor replays the same
    /// round-robin pick. Only structural invariants are checked
    /// here (health aligns with nodes, cursor / last-selected in
    /// range); name / node / latency validity stays with
    /// [`crate::subscription::validate_group`], exactly as
    /// [`Self::new`] leaves it to the caller.
    #[allow(clippy::too_many_arguments)]
    pub fn restore(
        name: &str,
        nodes: Vec<SubNode>,
        strategy: SelectorStrategy,
        max_latency_ms: u32,
        health: Vec<HealthState>,
        rr_cursor: usize,
        last_selected: Option<usize>,
    ) -> Result<Self, crate::validation::ValidationError> {
        use crate::validation::ValidationError;
        let group = name.trim().to_string();
        let invalid = |why: &'static str| ValidationError::InvalidRestoredState {
            group: group.clone(),
            why,
        };
        if health.len() != nodes.len() {
            return Err(invalid("health record count differs from node count"));
        }
        if nodes.is_empty() {
            if rr_cursor != 0 {
                return Err(invalid("round-robin cursor set with no nodes"));
            }
            if last_selected.is_some() {
                return Err(invalid("last-selected set with no nodes"));
            }
        } else {
            if rr_cursor >= nodes.len() {
                return Err(invalid("round-robin cursor out of range"));
            }
            if let Some(idx) = last_selected {
                if idx >= nodes.len() {
                    return Err(invalid("last-selected index out of range"));
                }
            }
        }
        Ok(SubscriptionGroup {
            name: group,
            nodes,
            strategy,
            max_latency_ms,
            health,
            rr_cursor,
            last_selected,
        })
    }

    /// 按策略选择一个可用节点；全部不可用时返回 None
    pub fn select(&mut self) -> Option<usize> {
        self.pick(None)
    }

    /// 故障转移：排除最近一次选中的节点，再按策略选一个。
    ///
    /// 健康熔断是硬排除：unhealthy 节点不得被自动重选，包括
    /// “只剩 last_selected 且它已 unhealthy”时也返回 None，
    /// 不做无条件回退。选择策略与 select() 一致：
    /// Ordered 取第一个，LowestLatency 取延迟最低，
    /// RoundRobin 从游标位置起轮转。
    pub fn failover(&mut self) -> Option<usize> {
        self.pick(self.last_selected)
    }

    /// select / failover 共用的选择路径：可用性与健康过滤、策略挑选、
    /// 游标与 last_selected 更新只写一处，保证两条路径语义一致。
    fn pick(&mut self, exclude: Option<usize>) -> Option<usize> {
        let n = self.nodes.len();
        if n == 0 {
            return None;
        }
        let available = available_indices(&self.nodes, &self.health, self.max_latency_ms, exclude);
        if available.is_empty() {
            return None;
        }
        let idx = pick_index(self.strategy, &self.nodes, &available, self.rr_cursor);
        self.rr_cursor = (idx + 1) % n;
        self.last_selected = Some(idx);
        Some(idx)
    }

    /// 记录某节点探测成功
    pub fn mark_success(&mut self, idx: usize) {
        if let Some(h) = self.health.get_mut(idx) {
            h.record_success();
        }
    }

    /// 记录某节点探测失败
    pub fn mark_failure(&mut self, idx: usize) {
        if let Some(h) = self.health.get_mut(idx) {
            h.record_failure();
        }
    }

    /// 追加节点（订阅刷新）
    pub fn add_node(&mut self, node: SubNode) {
        self.health.push(HealthState::new(3));
        self.nodes.push(node);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::subscription::validate_group;

    fn nodes() -> Vec<SubNode> {
        vec![
            SubNode::new("jp-01", Some(80)),
            SubNode::new("us-01", Some(150)),
            SubNode::new("sg-01", Some(50)),
        ]
    }

    #[test]
    fn ordered_selects_first_available() {
        let mut g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::Ordered, 500);
        assert_eq!(g.select(), Some(0));
    }

    #[test]
    fn lowest_latency_selects_fastest() {
        let mut g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::LowestLatency, 500);
        assert_eq!(g.select(), Some(2));
    }

    #[test]
    fn latency_over_threshold_unavailable() {
        let mut g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::LowestLatency, 100);
        // us-01 (150) 超阈值不可用
        assert_eq!(g.select(), Some(2));
        let mut g2 = SubscriptionGroup::new(
            "g",
            vec![SubNode::new("slow", Some(999))],
            SelectorStrategy::Ordered,
            100,
        );
        assert_eq!(g2.select(), None);
    }

    #[test]
    fn unprobed_node_is_available() {
        let mut g = SubscriptionGroup::new(
            "g",
            vec![SubNode::new("unknown", None)],
            SelectorStrategy::Ordered,
            100,
        );
        assert_eq!(g.select(), Some(0));
    }

    #[test]
    fn round_robin_rotates() {
        let mut g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::RoundRobin, 500);
        let a = g.select();
        let b = g.select();
        let c = g.select();
        assert_ne!(a, b);
        assert_ne!(b, c);
        assert_ne!(a, c);
    }

    #[test]
    fn failover_skips_last_selected() {
        let mut g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::Ordered, 500);
        let first = g.select().unwrap();
        let next = g.failover().unwrap();
        assert_ne!(first, next);
    }

    #[test]
    fn consecutive_failures_mark_unhealthy_then_trigger_failover() {
        let mut g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::Ordered, 500);
        let idx = g.select().unwrap();
        for _ in 0..3 {
            g.mark_failure(idx);
        }
        assert!(!g.health[idx].is_healthy());
        let alt = g.failover().unwrap();
        assert_ne!(idx, alt);
    }

    #[test]
    fn success_resets_health() {
        let mut g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::Ordered, 500);
        let idx = g.select().unwrap();
        g.mark_failure(idx);
        g.mark_failure(idx);
        g.mark_success(idx);
        assert!(g.health[idx].is_healthy());
    }

    #[test]
    fn empty_group_select_none() {
        let mut g = SubscriptionGroup::new("g", vec![], SelectorStrategy::Ordered, 500);
        assert_eq!(g.select(), None);
    }

    #[test]
    fn add_node_extends() {
        let mut g = SubscriptionGroup::new("g", vec![], SelectorStrategy::Ordered, 500);
        g.add_node(SubNode::new("x", None));
        assert_eq!(g.select(), Some(0));
    }

    #[test]
    fn validate_group_ok_and_errors() {
        let mut g = SubscriptionGroup::new("ok", nodes(), SelectorStrategy::Ordered, 500);
        assert!(validate_group(&g).is_ok());
        g.name = "  ".to_string();
        assert!(validate_group(&g).is_err());
        g.name = "empty".to_string();
        g.nodes.clear();
        assert!(validate_group(&g).is_err());
        g.nodes.push(SubNode::new("  ", None));
        assert!(validate_group(&g).is_err());
    }

    #[test]
    fn validate_group_rejects_zero_max_latency() {
        let g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::Ordered, 0);
        assert_eq!(
            validate_group(&g),
            Err(crate::validation::ValidationError::ZeroMaxLatency {
                group: "g".to_string()
            })
        );
    }

    #[test]
    fn failover_never_reselects_unhealthy() {
        // 全部节点 unhealthy：返回 None，不回退重选熔断节点
        let mut g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::Ordered, 500);
        let idx = g.select().unwrap();
        for i in 0..g.nodes.len() {
            for _ in 0..3 {
                g.mark_failure(i);
            }
        }
        assert!(!g.health[idx].is_healthy());
        assert_eq!(g.failover(), None);
    }

    #[test]
    fn failover_none_when_only_last_selected_unhealthy_remains() {
        // 仅剩 last_selected（其余延迟超阈值不可用）且它已 unhealthy：
        // 旧回退分支会重选它，现必须返回 None
        let mut g = SubscriptionGroup::new(
            "g",
            vec![
                SubNode::new("only", Some(10)),
                SubNode::new("slow", Some(999)),
            ],
            SelectorStrategy::Ordered,
            100,
        );
        let idx = g.select().unwrap();
        assert_eq!(idx, 0);
        for _ in 0..3 {
            g.mark_failure(idx);
        }
        assert_eq!(g.failover(), None);
    }

    #[test]
    fn round_robin_failover_follows_cursor() {
        let mut g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::RoundRobin, 500);
        assert_eq!(g.select(), Some(0));
        // 游标在 1，failover 应顺游标取 1，而不是 available[0] 之外的固定值；
        // 连续 failover 依次轮转 1 -> 2 -> 0
        assert_eq!(g.failover(), Some(1));
        assert_eq!(g.failover(), Some(2));
        assert_eq!(g.failover(), Some(0));
    }

    #[test]
    fn round_robin_failover_skips_unhealthy_from_cursor() {
        let mut g = SubscriptionGroup::new("g", nodes(), SelectorStrategy::RoundRobin, 500);
        assert_eq!(g.select(), Some(0));
        for _ in 0..3 {
            g.mark_failure(1);
        }
        // 游标指向 1，但 1 已熔断，顺游标跳到 2
        assert_eq!(g.failover(), Some(2));
    }
}
