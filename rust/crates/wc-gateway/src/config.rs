//! 网关配置开关。

/// 网关配置开关
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct GatewayConfig {
    pub cn_direct_enabled: bool,
    pub foreign_node_enabled: bool,
    pub ad_block_enabled: bool,
}

impl Default for GatewayConfig {
    fn default() -> Self {
        GatewayConfig {
            cn_direct_enabled: true,
            foreign_node_enabled: true,
            ad_block_enabled: true,
        }
    }
}
