//! 节点健康状态：连续失败熔断。

/// 节点健康状态：连续失败达到阈值视为不健康，触发故障转移。
/// 字段私有：阈值只能经 [`HealthState::new`] 设定（恒 >= 1），
/// 失败计数只能经 record_success / record_failure 变化。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HealthState {
    pub(crate) consecutive_failures: u32,
    pub(crate) failure_threshold: u32,
}

impl HealthState {
    pub fn new(failure_threshold: u32) -> Self {
        HealthState {
            consecutive_failures: 0,
            failure_threshold: failure_threshold.max(1),
        }
    }

    /// Rehydrate a persisted health state. A zero threshold is
    /// rejected (`None`) instead of silently clamped: bytes on
    /// disk that no live [`HealthState`] could have produced are
    /// corruption, not a state to repair by guessing.
    pub fn restore(consecutive_failures: u32, failure_threshold: u32) -> Option<Self> {
        if failure_threshold == 0 {
            return None;
        }
        Some(HealthState {
            consecutive_failures,
            failure_threshold,
        })
    }

    /// 连续失败次数
    pub fn consecutive_failures(&self) -> u32 {
        self.consecutive_failures
    }

    /// 判定不健康的失败阈值（恒 >= 1）
    pub fn failure_threshold(&self) -> u32 {
        self.failure_threshold
    }

    pub fn record_success(&mut self) {
        self.consecutive_failures = 0;
    }

    pub fn record_failure(&mut self) {
        self.consecutive_failures = self.consecutive_failures.saturating_add(1);
    }

    pub fn is_healthy(&self) -> bool {
        self.consecutive_failures < self.failure_threshold
    }
}
