//! 订阅组配置校验（复用 validation 的错误类型）。

use super::group::SubscriptionGroup;

/// 校验订阅组配置（复用 validation 的错误类型）
pub fn validate_group(group: &SubscriptionGroup) -> Result<(), crate::validation::ValidationError> {
    use crate::validation::ValidationError;
    if group.name.trim().is_empty() {
        return Err(ValidationError::EmptyGroupName);
    }
    if group.nodes.is_empty() {
        return Err(ValidationError::EmptyNodeList {
            group: group.name.clone(),
        });
    }
    if group.max_latency_ms == 0 {
        return Err(ValidationError::ZeroMaxLatency {
            group: group.name.clone(),
        });
    }
    for node in &group.nodes {
        if node.name.trim().is_empty() {
            return Err(ValidationError::EmptyNodeName {
                group: group.name.clone(),
            });
        }
    }
    Ok(())
}
