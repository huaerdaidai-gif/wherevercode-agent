//! 订阅节点与选择策略。

/// 一个订阅节点。字段私有：只能经 [`SubNode::new`] 构造，
/// `name` 恒为去首尾空白形式。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SubNode {
    pub(crate) name: String,
    pub(crate) latency_ms: Option<u32>,
}

impl SubNode {
    pub fn new(name: &str, latency_ms: Option<u32>) -> Self {
        SubNode {
            name: name.trim().to_string(),
            latency_ms,
        }
    }

    /// 节点名称，如 "jp-01"
    pub fn name(&self) -> &str {
        &self.name
    }

    /// 最近一次探测延迟（毫秒）；None = 未探测/不可测
    pub fn latency_ms(&self) -> Option<u32> {
        self.latency_ms
    }

    /// 节点是否可用：有名字且（未探测 或 延迟在阈值内）
    pub fn is_available(&self, max_latency_ms: u32) -> bool {
        if self.name.is_empty() {
            return false;
        }
        match self.latency_ms {
            None => true,
            Some(l) => l <= max_latency_ms,
        }
    }
}

/// 节点选择策略
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SelectorStrategy {
    /// 固定顺序，取第一个可用节点
    Ordered,
    /// 取延迟最低的可用节点
    LowestLatency,
    /// 轮询（在可用节点间依次轮转）
    RoundRobin,
}
