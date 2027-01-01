//! iOS app gateway surface: the whole `wc_gateway::ios_app`
//! judgment block plus the core subscription-group / validation
//! judgments, exposed to the shells. This module only maps values
//! across the FFI boundary; every verdict stays in `wc-gateway`.
//! Node credentials cross only inside node configs the shell
//! already holds (subscription parse results); error strings never
//! echo them. Shells fall back to their legacy Swift path on any
//! binding failure.
//!
//! SPDX-License-Identifier: Apache-2.0

use crate::error::BindingError;
use crate::gateway::{GatewayAction, GatewayUserRule};
use wc_gateway::ios_app as app;

const MAX_TEXT_CHARS: usize = 2_000_000;
const MAX_ITEMS: usize = 4096;

fn check_text(text: &str) -> Result<(), BindingError> {
    if text.chars().count() > MAX_TEXT_CHARS {
        return Err(BindingError::InvalidArgument);
    }
    Ok(())
}

fn check_items<T>(items: &[T]) -> Result<(), BindingError> {
    if items.len() > MAX_ITEMS {
        return Err(BindingError::InvalidArgument);
    }
    Ok(())
}

#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum GatewayIosNodeType {
    VlessReality = 0,
    AnyTls = 1,
}

impl GatewayIosNodeType {
    fn to_core(self) -> app::IosNodeType {
        match self {
            Self::VlessReality => app::IosNodeType::VlessReality,
            Self::AnyTls => app::IosNodeType::AnyTls,
        }
    }
    fn from_core(v: app::IosNodeType) -> Self {
        match v {
            app::IosNodeType::VlessReality => Self::VlessReality,
            app::IosNodeType::AnyTls => Self::AnyTls,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosNodeConfig {
    pub server: String,
    pub port: i64,
    pub uuid: String,
    pub reality_public_key: String,
    pub short_id: String,
    pub sni: String,
    pub flow: String,
    pub core_socks_port: i64,
    pub node_type: GatewayIosNodeType,
    pub password: String,
    pub tls_verify: bool,
}

impl GatewayIosNodeConfig {
    fn to_core(&self) -> app::IosNodeConfig {
        app::IosNodeConfig {
            server: self.server.clone(),
            port: self.port,
            uuid: self.uuid.clone(),
            reality_public_key: self.reality_public_key.clone(),
            short_id: self.short_id.clone(),
            sni: self.sni.clone(),
            flow: self.flow.clone(),
            core_socks_port: self.core_socks_port,
            node_type: self.node_type.to_core(),
            password: self.password.clone(),
            tls_verify: self.tls_verify,
        }
    }
    fn from_core(v: app::IosNodeConfig) -> Self {
        Self {
            server: v.server,
            port: v.port,
            uuid: v.uuid,
            reality_public_key: v.reality_public_key,
            short_id: v.short_id,
            sni: v.sni,
            flow: v.flow,
            core_socks_port: v.core_socks_port,
            node_type: GatewayIosNodeType::from_core(v.node_type),
            password: v.password,
            tls_verify: v.tls_verify,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosSubscriptionNode {
    pub name: String,
    pub config: GatewayIosNodeConfig,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosSubscriptionParseResult {
    pub nodes: Vec<GatewayIosSubscriptionNode>,
    pub errors: Vec<String>,
}

#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum GatewayIosRuleKind {
    Domain = 0,
    DomainSuffix = 1,
    DomainKeyword = 2,
    IpCidr = 3,
}

impl GatewayIosRuleKind {
    fn to_core(self) -> app::IosRuleKind {
        match self {
            Self::Domain => app::IosRuleKind::Domain,
            Self::DomainSuffix => app::IosRuleKind::DomainSuffix,
            Self::DomainKeyword => app::IosRuleKind::DomainKeyword,
            Self::IpCidr => app::IosRuleKind::IpCidr,
        }
    }
    fn from_core(v: app::IosRuleKind) -> Self {
        match v {
            app::IosRuleKind::Domain => Self::Domain,
            app::IosRuleKind::DomainSuffix => Self::DomainSuffix,
            app::IosRuleKind::DomainKeyword => Self::DomainKeyword,
            app::IosRuleKind::IpCidr => Self::IpCidr,
        }
    }
}

fn action_to_core(action: GatewayAction) -> app::IosRuleAction {
    match action {
        GatewayAction::Direct => app::IosRuleAction::Direct,
        GatewayAction::Node => app::IosRuleAction::Node,
        GatewayAction::Reject => app::IosRuleAction::Reject,
    }
}

fn action_from_core(action: app::IosRuleAction) -> GatewayAction {
    match action {
        app::IosRuleAction::Direct => GatewayAction::Direct,
        app::IosRuleAction::Node => GatewayAction::Node,
        app::IosRuleAction::Reject => GatewayAction::Reject,
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosRule {
    pub kind: GatewayIosRuleKind,
    pub value: String,
    pub action: GatewayAction,
    pub source: String,
}

impl GatewayIosRule {
    fn to_core(&self) -> app::IosRule {
        app::IosRule {
            kind: self.kind.to_core(),
            value: self.value.clone(),
            action: action_to_core(self.action),
            source: self.source.clone(),
        }
    }
    fn from_core(v: app::IosRule) -> Self {
        Self {
            kind: GatewayIosRuleKind::from_core(v.kind),
            value: v.value,
            action: action_from_core(v.action),
            source: v.source,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosRuleTextParseResult {
    pub rules: Vec<GatewayIosRule>,
    pub errors: Vec<String>,
}

#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum GatewayIosRoute {
    Bypass = 0,
    Direct = 1,
    Node = 2,
    Reject = 3,
}

impl GatewayIosRoute {
    fn to_core(self) -> app::IosRoute {
        match self {
            Self::Bypass => app::IosRoute::Bypass,
            Self::Direct => app::IosRoute::Direct,
            Self::Node => app::IosRoute::Node,
            Self::Reject => app::IosRoute::Reject,
        }
    }
    fn from_core(v: app::IosRoute) -> Self {
        match v {
            app::IosRoute::Bypass => Self::Bypass,
            app::IosRoute::Direct => Self::Direct,
            app::IosRoute::Node => Self::Node,
            app::IosRoute::Reject => Self::Reject,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosRouteDecision {
    pub route: GatewayIosRoute,
    pub hit_rule: Option<GatewayIosRule>,
    pub fail_closed_reason: Option<String>,
}

#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum GatewayIosLoadGateKind {
    DirectAllowed = 0,
    ViaProxy = 1,
    FailClosed = 2,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosLoadGateDecision {
    pub kind: GatewayIosLoadGateKind,
    pub port: Option<u16>,
    pub reason: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosNodeLatency {
    pub node_name: String,
    pub latency_ms: Option<i64>,
    pub error: Option<String>,
}

impl GatewayIosNodeLatency {
    fn to_core(&self) -> app::IosNodeLatency {
        app::IosNodeLatency {
            node_name: self.node_name.clone(),
            latency_ms: self.latency_ms,
            error: self.error.clone(),
        }
    }
    fn from_core(v: app::IosNodeLatency) -> Self {
        Self {
            node_name: v.node_name,
            latency_ms: v.latency_ms,
            error: v.error,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosFailoverGate {
    pub threshold: i64,
    pub window_ms: i64,
    pub cooldown_ms: i64,
    pub failure_times_ms: Vec<i64>,
    pub last_triggered_ms: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosFailoverOutcome {
    pub gate: GatewayIosFailoverGate,
    pub should_failover: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosSwitchRecord {
    pub at_ms: i64,
    pub from_name: Option<String>,
    pub to_name: Option<String>,
    pub reason: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosSubscriptionCleanup {
    pub manual_name: Option<String>,
    pub auto_name: Option<String>,
    pub current_name: Option<String>,
    pub latency_names: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayIosSpeedSelection {
    pub auto_name: Option<String>,
    pub current_name: Option<String>,
}

pub(crate) fn gateway_ios_parse_subscription(
    text: String,
) -> Result<GatewayIosSubscriptionParseResult, BindingError> {
    check_text(&text)?;
    let result = app::ios_parse_subscription(&text);
    Ok(GatewayIosSubscriptionParseResult {
        nodes: result
            .nodes
            .into_iter()
            .map(|n| GatewayIosSubscriptionNode {
                name: n.name,
                config: GatewayIosNodeConfig::from_core(n.config),
            })
            .collect(),
        errors: result.errors,
    })
}

pub(crate) fn gateway_ios_validate_node(
    config: GatewayIosNodeConfig,
) -> Result<Option<String>, BindingError> {
    Ok(config.to_core().validate())
}

pub(crate) fn gateway_ios_region(name: String) -> Result<String, BindingError> {
    check_text(&name)?;
    Ok(app::ios_region_of(&name))
}

pub(crate) fn gateway_ios_parse_rule_text(
    text: String,
) -> Result<GatewayIosRuleTextParseResult, BindingError> {
    check_text(&text)?;
    let result = app::ios_parse_rule_text(&text);
    Ok(GatewayIosRuleTextParseResult {
        rules: result.rules.into_iter().map(GatewayIosRule::from_core).collect(),
        errors: result.errors,
    })
}

pub(crate) fn gateway_ios_rule_clash_line(
    rule: GatewayIosRule,
) -> Result<String, BindingError> {
    Ok(rule.to_core().clash_line())
}

pub(crate) fn gateway_ios_route_resolve(
    host: String,
    user_rules: Vec<GatewayIosRule>,
    ad_block_enabled: bool,
    kernel_available: bool,
    selected_node_name: Option<String>,
) -> Result<GatewayIosRouteDecision, BindingError> {
    check_text(&host)?;
    check_items(&user_rules)?;
    let rules: Vec<app::IosRule> = user_rules.iter().map(|r| r.to_core()).collect();
    let decision = app::ios_route_resolve(
        &host,
        &rules,
        ad_block_enabled,
        kernel_available,
        selected_node_name.as_deref(),
    );
    Ok(GatewayIosRouteDecision {
        route: GatewayIosRoute::from_core(decision.route),
        hit_rule: decision.hit_rule.map(GatewayIosRule::from_core),
        fail_closed_reason: decision.fail_closed_reason,
    })
}

pub(crate) fn gateway_ios_load_gate(
    enabled: bool,
    proxy_port: Option<u16>,
    proxy_applied: bool,
    route: GatewayIosRoute,
    kernel_available: bool,
    selected_node_name: Option<String>,
) -> Result<GatewayIosLoadGateDecision, BindingError> {
    let decision = app::ios_load_gate_decision(
        enabled,
        proxy_port,
        proxy_applied,
        route.to_core(),
        kernel_available,
        selected_node_name.as_deref(),
    );
    Ok(match decision {
        app::IosLoadGateDecision::DirectAllowed => GatewayIosLoadGateDecision {
            kind: GatewayIosLoadGateKind::DirectAllowed,
            port: None,
            reason: None,
        },
        app::IosLoadGateDecision::ViaProxy { port } => GatewayIosLoadGateDecision {
            kind: GatewayIosLoadGateKind::ViaProxy,
            port: Some(port),
            reason: None,
        },
        app::IosLoadGateDecision::FailClosed { reason } => GatewayIosLoadGateDecision {
            kind: GatewayIosLoadGateKind::FailClosed,
            port: None,
            reason: Some(reason),
        },
    })
}

pub(crate) fn gateway_ios_store_apply_succeeded(
    applied: bool,
    needs_confirm: bool,
    confirmed: bool,
) -> Result<bool, BindingError> {
    Ok(app::ios_store_apply_succeeded(
        applied,
        needs_confirm,
        confirmed,
    ))
}

pub(crate) fn gateway_ios_sort_latencies(
    latencies: Vec<GatewayIosNodeLatency>,
) -> Result<Vec<GatewayIosNodeLatency>, BindingError> {
    check_items(&latencies)?;
    let core: Vec<app::IosNodeLatency> =
        latencies.iter().map(|l| l.to_core()).collect();
    Ok(app::ios_sort_latencies(&core)
        .into_iter()
        .map(GatewayIosNodeLatency::from_core)
        .collect())
}

pub(crate) fn gateway_ios_pick_fastest(
    latencies: Vec<GatewayIosNodeLatency>,
) -> Result<Option<String>, BindingError> {
    check_items(&latencies)?;
    let core: Vec<app::IosNodeLatency> =
        latencies.iter().map(|l| l.to_core()).collect();
    Ok(app::ios_pick_fastest(&core))
}

pub(crate) fn gateway_ios_next_after_failure(
    current_name: Option<String>,
    latencies: Vec<GatewayIosNodeLatency>,
    failed_names: Vec<String>,
) -> Result<Option<String>, BindingError> {
    check_items(&latencies)?;
    check_items(&failed_names)?;
    let core: Vec<app::IosNodeLatency> =
        latencies.iter().map(|l| l.to_core()).collect();
    Ok(app::ios_next_after_failure(
        current_name.as_deref(),
        &core,
        &failed_names,
    ))
}

pub(crate) fn gateway_ios_active_node_name(
    current_name: Option<String>,
    manual_name: Option<String>,
    auto_name: Option<String>,
    available_names: Vec<String>,
) -> Result<Option<String>, BindingError> {
    check_items(&available_names)?;
    Ok(app::ios_active_node_name(
        current_name.as_deref(),
        manual_name.as_deref(),
        auto_name.as_deref(),
        &available_names,
    ))
}

fn gate_to_core(gate: &GatewayIosFailoverGate) -> app::IosFailoverGate {
    app::IosFailoverGate {
        threshold: gate.threshold.max(1),
        window_ms: gate.window_ms.max(1),
        cooldown_ms: gate.cooldown_ms.max(0),
        failure_times_ms: gate.failure_times_ms.clone(),
        last_triggered_ms: gate.last_triggered_ms,
    }
}

fn gate_from_core(gate: app::IosFailoverGate) -> GatewayIosFailoverGate {
    GatewayIosFailoverGate {
        threshold: gate.threshold,
        window_ms: gate.window_ms,
        cooldown_ms: gate.cooldown_ms,
        failure_times_ms: gate.failure_times_ms,
        last_triggered_ms: gate.last_triggered_ms,
    }
}

pub(crate) fn gateway_ios_failover_record_failure(
    gate: GatewayIosFailoverGate,
    now_ms: i64,
) -> Result<GatewayIosFailoverOutcome, BindingError> {
    check_items(&gate.failure_times_ms)?;
    let mut core = gate_to_core(&gate);
    let should_failover = core.record_failure(now_ms);
    Ok(GatewayIosFailoverOutcome {
        gate: gate_from_core(core),
        should_failover,
    })
}

pub(crate) fn gateway_ios_failover_record_success(
    gate: GatewayIosFailoverGate,
) -> Result<GatewayIosFailoverGate, BindingError> {
    let mut core = gate_to_core(&gate);
    core.record_success();
    Ok(gate_from_core(core))
}

pub(crate) fn gateway_ios_subscription_should_update(
    url: String,
    last_updated_at_ms: i64,
    interval_hours: i64,
    now_ms: i64,
) -> Result<bool, BindingError> {
    check_text(&url)?;
    Ok(app::ios_subscription_should_update(
        &url,
        last_updated_at_ms,
        interval_hours,
        now_ms,
    ))
}

pub(crate) fn gateway_ios_subscription_is_due(
    last_updated_at_ms: i64,
    interval_hours: i64,
    now_ms: i64,
) -> Result<bool, BindingError> {
    Ok(app::ios_subscription_is_due(
        last_updated_at_ms,
        interval_hours,
        now_ms,
    ))
}

pub(crate) fn gateway_ios_clamp_interval_hours(
    text: String,
    fallback: i64,
) -> Result<i64, BindingError> {
    check_text(&text)?;
    Ok(app::ios_clamp_interval_hours(&text, fallback))
}

pub(crate) fn gateway_ios_speed_test_precheck(
    server: String,
    port: i64,
    timeout_ms: i64,
) -> Result<Option<String>, BindingError> {
    Ok(app::ios_speed_test_precheck(&server, port, timeout_ms))
}

pub(crate) fn gateway_ios_speed_test_result(
    node_name: String,
    latency_ms: Option<i64>,
    error: Option<String>,
) -> Result<GatewayIosNodeLatency, BindingError> {
    Ok(GatewayIosNodeLatency::from_core(app::ios_speed_test_result(
        &node_name,
        latency_ms,
        error,
    )))
}

pub(crate) fn gateway_ios_switch_log_append(
    records: Vec<GatewayIosSwitchRecord>,
    record: GatewayIosSwitchRecord,
    capacity: i64,
) -> Result<Vec<GatewayIosSwitchRecord>, BindingError> {
    check_items(&records)?;
    let core: Vec<app::IosSwitchRecord> = records
        .into_iter()
        .map(|r| app::IosSwitchRecord {
            at_ms: r.at_ms,
            from_name: r.from_name,
            to_name: r.to_name,
            reason: r.reason,
        })
        .collect();
    let appended = app::ios_switch_log_append(
        &core,
        app::IosSwitchRecord {
            at_ms: record.at_ms,
            from_name: record.from_name,
            to_name: record.to_name,
            reason: record.reason,
        },
        capacity,
    );
    Ok(appended
        .into_iter()
        .map(|r| GatewayIosSwitchRecord {
            at_ms: r.at_ms,
            from_name: r.from_name,
            to_name: r.to_name,
            reason: r.reason,
        })
        .collect())
}

pub(crate) fn gateway_ios_switch_log_lines(
    records: Vec<GatewayIosSwitchRecord>,
) -> Result<Vec<String>, BindingError> {
    check_items(&records)?;
    let core: Vec<app::IosSwitchRecord> = records
        .into_iter()
        .map(|r| app::IosSwitchRecord {
            at_ms: r.at_ms,
            from_name: r.from_name,
            to_name: r.to_name,
            reason: r.reason,
        })
        .collect();
    Ok(app::ios_switch_log_lines(&core))
}

pub(crate) fn gateway_ios_subscription_cleanup(
    manual_name: Option<String>,
    auto_name: Option<String>,
    current_name: Option<String>,
    latency_names: Vec<String>,
    available_names: Vec<String>,
) -> Result<GatewayIosSubscriptionCleanup, BindingError> {
    check_items(&latency_names)?;
    check_items(&available_names)?;
    let cleanup = app::ios_subscription_cleanup(
        manual_name.as_deref(),
        auto_name.as_deref(),
        current_name.as_deref(),
        &latency_names,
        &available_names,
    );
    Ok(GatewayIosSubscriptionCleanup {
        manual_name: cleanup.manual_name,
        auto_name: cleanup.auto_name,
        current_name: cleanup.current_name,
        latency_names: cleanup.latency_names,
    })
}

pub(crate) fn gateway_ios_speed_selection(
    manual_name: Option<String>,
    current_name: Option<String>,
    latencies: Vec<GatewayIosNodeLatency>,
) -> Result<GatewayIosSpeedSelection, BindingError> {
    check_items(&latencies)?;
    let core: Vec<app::IosNodeLatency> =
        latencies.iter().map(|l| l.to_core()).collect();
    let selection = app::ios_speed_selection(
        manual_name.as_deref(),
        current_name.as_deref(),
        &core,
    );
    Ok(GatewayIosSpeedSelection {
        auto_name: selection.auto_name,
        current_name: selection.current_name,
    })
}

// MARK: Core wc-gateway judgments beyond `decide`

#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum GatewaySelectorStrategy {
    Ordered = 0,
    LowestLatency = 1,
    RoundRobin = 2,
}

impl GatewaySelectorStrategy {
    fn to_core(self) -> wc_gateway::subscription::SelectorStrategy {
        match self {
            Self::Ordered => wc_gateway::subscription::SelectorStrategy::Ordered,
            Self::LowestLatency => {
                wc_gateway::subscription::SelectorStrategy::LowestLatency
            }
            Self::RoundRobin => wc_gateway::subscription::SelectorStrategy::RoundRobin,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayCoreNode {
    pub name: String,
    pub latency_ms: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayCoreHealth {
    pub consecutive_failures: u32,
    pub failure_threshold: u32,
}

#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum GatewayCoreGroupOperation {
    Select = 0,
    Failover = 1,
    MarkSuccess = 2,
    MarkFailure = 3,
    ValidateOnly = 4,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GatewayCoreGroupResult {
    pub selected_index: Option<u32>,
    pub health: Vec<GatewayCoreHealth>,
    pub rr_cursor: u32,
    pub last_selected: Option<u32>,
    pub validation_error: Option<String>,
}

/// Restore a core subscription group from shell-held state, apply
/// one operation (select / failover / health mark / validate), and
/// return the new state. Structural restore errors and group
/// validation errors are reported, never guessed around.
#[allow(clippy::too_many_arguments)]
pub(crate) fn gateway_core_group_apply(
    group_name: String,
    nodes: Vec<GatewayCoreNode>,
    strategy: GatewaySelectorStrategy,
    max_latency_ms: u32,
    health: Vec<GatewayCoreHealth>,
    rr_cursor: u32,
    last_selected: Option<u32>,
    operation: GatewayCoreGroupOperation,
    operation_index: Option<u32>,
) -> Result<GatewayCoreGroupResult, BindingError> {
    check_items(&nodes)?;
    check_items(&health)?;
    let core_nodes: Vec<wc_gateway::subscription::SubNode> = nodes
        .iter()
        .map(|n| wc_gateway::subscription::SubNode::new(&n.name, n.latency_ms))
        .collect();
    let mut core_health: Vec<wc_gateway::subscription::HealthState> = Vec::new();
    for h in &health {
        match wc_gateway::subscription::HealthState::restore(
            h.consecutive_failures,
            h.failure_threshold,
        ) {
            Some(state) => core_health.push(state),
            None => {
                return Ok(GatewayCoreGroupResult {
                    selected_index: None,
                    health: health.clone(),
                    rr_cursor,
                    last_selected,
                    validation_error: Some(
                        "invalid restored health state: zero failure threshold"
                            .to_owned(),
                    ),
                });
            }
        }
    }
    let restored = wc_gateway::subscription::SubscriptionGroup::restore(
        &group_name,
        core_nodes,
        strategy.to_core(),
        max_latency_ms,
        core_health,
        rr_cursor as usize,
        last_selected.map(|i| i as usize),
    );
    let mut group = match restored {
        Ok(group) => group,
        Err(error) => {
            return Ok(GatewayCoreGroupResult {
                selected_index: None,
                health,
                rr_cursor,
                last_selected,
                validation_error: Some(error.to_string()),
            });
        }
    };
    let validation_error =
        wc_gateway::subscription::validate_group(&group).err().map(|e| e.to_string());
    let selected = match operation {
        GatewayCoreGroupOperation::Select => group.select(),
        GatewayCoreGroupOperation::Failover => group.failover(),
        GatewayCoreGroupOperation::MarkSuccess => {
            if let Some(idx) = operation_index {
                group.mark_success(idx as usize);
            }
            group.last_selected()
        }
        GatewayCoreGroupOperation::MarkFailure => {
            if let Some(idx) = operation_index {
                group.mark_failure(idx as usize);
            }
            group.last_selected()
        }
        GatewayCoreGroupOperation::ValidateOnly => group.last_selected(),
    };
    Ok(GatewayCoreGroupResult {
        selected_index: selected.map(|i| i as u32),
        health: group
            .health()
            .iter()
            .map(|h| GatewayCoreHealth {
                consecutive_failures: h.consecutive_failures(),
                failure_threshold: h.failure_threshold(),
            })
            .collect(),
        rr_cursor: group.rr_cursor() as u32,
        last_selected: group.last_selected().map(|i| i as u32),
        validation_error,
    })
}

fn core_user_rules(
    rules: &[GatewayUserRule],
) -> Result<Vec<wc_gateway::Rule>, BindingError> {
    check_items(rules)?;
    Ok(rules
        .iter()
        .map(|r| {
            wc_gateway::Rule::new(
                &r.suffix,
                match r.action {
                    GatewayAction::Direct => wc_gateway::RuleAction::Direct,
                    GatewayAction::Node => wc_gateway::RuleAction::Node,
                    GatewayAction::Reject => wc_gateway::RuleAction::Reject,
                },
                wc_gateway::RuleSource::User,
            )
        })
        .collect())
}

/// Core rule-list validation error, or `None` when valid.
pub(crate) fn gateway_validate_user_rules(
    rules: Vec<GatewayUserRule>,
) -> Result<Option<String>, BindingError> {
    let core = core_user_rules(&rules)?;
    Ok(wc_gateway::validation::validate_rules(&core)
        .err()
        .map(|e| e.to_string()))
}

/// Core user-rule table dedup (normalized suffix, later wins),
/// returned sorted by suffix.
pub(crate) fn gateway_dedup_user_rules(
    rules: Vec<GatewayUserRule>,
) -> Result<Vec<GatewayUserRule>, BindingError> {
    let core = core_user_rules(&rules)?;
    let mut table = wc_gateway::UserRuleTable::new();
    for rule in core {
        table.add(rule);
    }
    Ok(table
        .rules()
        .into_iter()
        .map(|r| GatewayUserRule {
            suffix: r.suffix().to_owned(),
            action: match r.action() {
                wc_gateway::RuleAction::Direct => GatewayAction::Direct,
                wc_gateway::RuleAction::Node => GatewayAction::Node,
                wc_gateway::RuleAction::Reject => GatewayAction::Reject,
            },
        })
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ios_subscription_and_route_cross_boundary() {
        let parsed = gateway_ios_parse_subscription(
            "anytls://secret@jp.example.com:443?sni=jp.example.com#JP-01".to_owned(),
        )
        .expect("parse");
        assert_eq!(parsed.nodes.len(), 1);
        let bad = gateway_ios_parse_subscription("proxies: []".to_owned())
            .expect("empty clash is a result, not a binding error");
        assert!(bad.nodes.is_empty());
        assert!(!bad.errors.is_empty());
        let decision = gateway_ios_route_resolve(
            "example.com".to_owned(),
            vec![],
            true,
            false,
            None,
        )
        .expect("route");
        assert_eq!(decision.route, GatewayIosRoute::Node);
        assert!(decision.fail_closed_reason.is_some());
    }

    #[test]
    fn core_group_health_failover_cross_boundary() {
        let nodes = vec![
            GatewayCoreNode {
                name: "a".to_owned(),
                latency_ms: Some(10),
            },
            GatewayCoreNode {
                name: "b".to_owned(),
                latency_ms: Some(20),
            },
        ];
        let health = vec![
            GatewayCoreHealth {
                consecutive_failures: 3,
                failure_threshold: 3,
            },
            GatewayCoreHealth {
                consecutive_failures: 0,
                failure_threshold: 3,
            },
        ];
        let result = gateway_core_group_apply(
            "g".to_owned(),
            nodes,
            GatewaySelectorStrategy::Ordered,
            500,
            health,
            0,
            Some(0),
            GatewayCoreGroupOperation::Failover,
            None,
        )
        .expect("group");
        assert_eq!(result.selected_index, Some(1));
        assert!(result.validation_error.is_none());
    }
}
