//! [`PersistentGateway`]: the gateway decision state (config
//! switches, user rules and the subscription group with its
//! health / round-robin cursor / last-selected node) persisted
//! as one record, so a restart neither forgets a user `Reject`
//! rule nor resurrects a circuit-broken node.

use wc_gateway::subscription::{
    validate_group, HealthState, SelectorStrategy, SubNode, SubscriptionGroup,
};
use wc_gateway::validation::{validate_rules, ValidationError};
use wc_gateway::{decide, Decision, GatewayConfig, Rule, RuleAction, RuleSource};
use wc_storage::Store;

use crate::RuntimeError;

const NAMESPACE: &str = "runtime-gateway";
const PRIMARY_KEY: &str = "primary";
const BACKUP_KEY: &str = "backup";
const RECORD_MAGIC: &[u8; 4] = b"WCG1";
const CHECKSUM_LEN: usize = 8;

/// Most user rules one persisted gateway state may hold. The
/// cap is enforced on mutation and on decode alike, so a
/// crafted record cannot force an unbounded allocation and a
/// live state can never grow past what reopening accepts.
pub const MAX_GATEWAY_RULES: usize = 10_000;
/// Most subscription nodes one persisted gateway state may hold.
pub const MAX_GATEWAY_NODES: usize = 10_000;
/// Longest group or node name (bytes) in a persisted state.
pub const MAX_GATEWAY_NAME_LEN: usize = 1_024;

fn fnv1a(bytes: &[u8]) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

/// The whole decision state, cloned per mutation so a candidate
/// is persisted before it becomes visible in memory.
#[derive(Clone, Default)]
struct GatewayState {
    config: GatewayConfig,
    user_rules: Vec<Rule>,
    group: Option<SubscriptionGroup>,
}

fn action_byte(action: RuleAction) -> u8 {
    match action {
        RuleAction::Direct => 0,
        RuleAction::Node => 1,
        RuleAction::Reject => 2,
    }
}

fn strategy_byte(strategy: SelectorStrategy) -> u8 {
    match strategy {
        SelectorStrategy::Ordered => 0,
        SelectorStrategy::LowestLatency => 1,
        SelectorStrategy::RoundRobin => 2,
    }
}

fn put_str(out: &mut Vec<u8>, value: &str) {
    out.extend_from_slice(&(value.len() as u32).to_le_bytes());
    out.extend_from_slice(value.as_bytes());
}

/// Canonical `WCG1` encoding: magic + generation + config
/// switches + user rules + optional subscription group (nodes,
/// latency, health, cursor, last-selected), FNV-1a checksum
/// last. Every length is a u32 LE prefix; the checksum detects
/// corruption, not tampering (same stance as `WCD2` / `WCT1` /
/// `WCH1`).
fn encode_record(generation: u64, state: &GatewayState) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(RECORD_MAGIC);
    out.extend_from_slice(&generation.to_le_bytes());
    out.push(u8::from(state.config.cn_direct_enabled));
    out.push(u8::from(state.config.foreign_node_enabled));
    out.push(u8::from(state.config.ad_block_enabled));
    out.extend_from_slice(&(state.user_rules.len() as u32).to_le_bytes());
    for rule in &state.user_rules {
        put_str(&mut out, rule.suffix());
        out.push(action_byte(rule.action()));
        // Only user rules persist; decode rejects any other
        // source byte instead of reinterpreting it.
        out.push(1);
    }
    match &state.group {
        None => out.push(0),
        Some(group) => {
            out.push(1);
            put_str(&mut out, group.name());
            out.push(strategy_byte(group.strategy()));
            out.extend_from_slice(&group.max_latency_ms().to_le_bytes());
            out.extend_from_slice(&(group.nodes().len() as u32).to_le_bytes());
            for (node, health) in group.nodes().iter().zip(group.health()) {
                put_str(&mut out, node.name());
                match node.latency_ms() {
                    None => out.push(0),
                    Some(latency) => {
                        out.push(1);
                        out.extend_from_slice(&latency.to_le_bytes());
                    }
                }
                out.extend_from_slice(&health.consecutive_failures().to_le_bytes());
                out.extend_from_slice(&health.failure_threshold().to_le_bytes());
            }
            out.extend_from_slice(&(group.rr_cursor() as u64).to_le_bytes());
            match group.last_selected() {
                None => out.push(0),
                Some(idx) => {
                    out.push(1);
                    out.extend_from_slice(&(idx as u64).to_le_bytes());
                }
            }
        }
    }
    let checksum = fnv1a(&out);
    out.extend_from_slice(&checksum.to_le_bytes());
    out
}

struct Reader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn take(&mut self, len: usize) -> Result<&'a [u8], RuntimeError> {
        let end = self
            .pos
            .checked_add(len)
            .ok_or(RuntimeError::CorruptGateway(
                "gateway record length overflow",
            ))?;
        let slice = self
            .bytes
            .get(self.pos..end)
            .ok_or(RuntimeError::CorruptGateway("gateway record truncated"))?;
        self.pos = end;
        Ok(slice)
    }

    fn u8(&mut self) -> Result<u8, RuntimeError> {
        Ok(self.take(1)?[0])
    }

    fn boolean(&mut self) -> Result<bool, RuntimeError> {
        match self.u8()? {
            0 => Ok(false),
            1 => Ok(true),
            _ => Err(RuntimeError::CorruptGateway(
                "gateway record boolean byte invalid",
            )),
        }
    }

    fn u32(&mut self) -> Result<u32, RuntimeError> {
        Ok(u32::from_le_bytes(
            self.take(4)?.try_into().expect("4 bytes"),
        ))
    }

    fn u64(&mut self) -> Result<u64, RuntimeError> {
        Ok(u64::from_le_bytes(
            self.take(8)?.try_into().expect("8 bytes"),
        ))
    }

    fn string(&mut self, max_len: usize) -> Result<&'a str, RuntimeError> {
        let len = self.u32()? as usize;
        if len > max_len {
            return Err(RuntimeError::CorruptGateway(
                "gateway record string over limit",
            ));
        }
        std::str::from_utf8(self.take(len)?)
            .map_err(|_| RuntimeError::CorruptGateway("gateway record string not utf-8"))
    }
}

struct GatewayRecord {
    generation: u64,
    state: GatewayState,
}

/// Strict decode: bad magic, truncation, trailing bytes,
/// checksum mismatch, generation zero, a boolean byte other
/// than 0/1, counts or names over the persisted caps, a rule
/// that is not canonical user-rule form, a group that fails
/// `validate_group`, health/cursor/last-selected that do not
/// restore, and non-canonical (untrimmed) names are all
/// corruption, never a partial state. Accepted bytes therefore
/// re-encode byte-for-byte.
fn decode_record(bytes: &[u8]) -> Result<GatewayRecord, RuntimeError> {
    if bytes.len() < RECORD_MAGIC.len() + 8 + CHECKSUM_LEN {
        return Err(RuntimeError::CorruptGateway("gateway record too short"));
    }
    let (body, checksum) = bytes.split_at(bytes.len() - CHECKSUM_LEN);
    if u64::from_le_bytes(checksum.try_into().expect("8 bytes")) != fnv1a(body) {
        return Err(RuntimeError::CorruptGateway(
            "gateway record checksum mismatch",
        ));
    }
    if &body[0..4] != RECORD_MAGIC {
        return Err(RuntimeError::CorruptGateway("bad gateway record magic"));
    }
    let mut reader = Reader {
        bytes: body,
        pos: 4,
    };
    let generation = reader.u64()?;
    if generation == 0 {
        return Err(RuntimeError::CorruptGateway(
            "gateway record generation is zero",
        ));
    }
    let config = GatewayConfig {
        cn_direct_enabled: reader.boolean()?,
        foreign_node_enabled: reader.boolean()?,
        ad_block_enabled: reader.boolean()?,
    };
    let rule_count = reader.u32()? as usize;
    if rule_count > MAX_GATEWAY_RULES {
        return Err(RuntimeError::CorruptGateway(
            "gateway record rule count over limit",
        ));
    }
    let mut user_rules = Vec::with_capacity(rule_count);
    for _ in 0..rule_count {
        let suffix = reader.string(253)?;
        let action = match reader.u8()? {
            0 => RuleAction::Direct,
            1 => RuleAction::Node,
            2 => RuleAction::Reject,
            _ => {
                return Err(RuntimeError::CorruptGateway(
                    "gateway record rule action invalid",
                ))
            }
        };
        if reader.u8()? != 1 {
            return Err(RuntimeError::CorruptGateway(
                "gateway record rule source is not user",
            ));
        }
        let rule = Rule::new(suffix, action, RuleSource::User);
        if rule.suffix() != suffix {
            return Err(RuntimeError::CorruptGateway(
                "gateway record rule suffix not canonical",
            ));
        }
        user_rules.push(rule);
    }
    validate_rules(&user_rules)
        .map_err(|_| RuntimeError::CorruptGateway("gateway record rules invalid"))?;

    let group = if reader.boolean()? {
        let name = reader.string(MAX_GATEWAY_NAME_LEN)?;
        if name.trim() != name {
            return Err(RuntimeError::CorruptGateway(
                "gateway record group name not canonical",
            ));
        }
        let strategy = match reader.u8()? {
            0 => SelectorStrategy::Ordered,
            1 => SelectorStrategy::LowestLatency,
            2 => SelectorStrategy::RoundRobin,
            _ => {
                return Err(RuntimeError::CorruptGateway(
                    "gateway record strategy invalid",
                ))
            }
        };
        let max_latency_ms = reader.u32()?;
        let node_count = reader.u32()? as usize;
        if node_count == 0 || node_count > MAX_GATEWAY_NODES {
            return Err(RuntimeError::CorruptGateway(
                "gateway record node count invalid",
            ));
        }
        let mut nodes = Vec::with_capacity(node_count);
        let mut health = Vec::with_capacity(node_count);
        for _ in 0..node_count {
            let node_name = reader.string(MAX_GATEWAY_NAME_LEN)?;
            if node_name.trim() != node_name {
                return Err(RuntimeError::CorruptGateway(
                    "gateway record node name not canonical",
                ));
            }
            let latency_ms = if reader.boolean()? {
                Some(reader.u32()?)
            } else {
                None
            };
            let failures = reader.u32()?;
            let threshold = reader.u32()?;
            let node_health = HealthState::restore(failures, threshold).ok_or(
                RuntimeError::CorruptGateway("gateway record health threshold invalid"),
            )?;
            nodes.push(SubNode::new(node_name, latency_ms));
            health.push(node_health);
        }
        let rr_cursor = usize::try_from(reader.u64()?)
            .map_err(|_| RuntimeError::CorruptGateway("gateway record cursor invalid"))?;
        let last_selected = if reader.boolean()? {
            Some(
                usize::try_from(reader.u64()?)
                    .map_err(|_| RuntimeError::CorruptGateway("gateway record last invalid"))?,
            )
        } else {
            None
        };
        let group = SubscriptionGroup::restore(
            name,
            nodes,
            strategy,
            max_latency_ms,
            health,
            rr_cursor,
            last_selected,
        )
        .map_err(|_| RuntimeError::CorruptGateway("gateway record group state invalid"))?;
        validate_group(&group)
            .map_err(|_| RuntimeError::CorruptGateway("gateway record group invalid"))?;
        Some(group)
    } else {
        None
    };
    if reader.pos != body.len() {
        return Err(RuntimeError::CorruptGateway(
            "trailing bytes after gateway record",
        ));
    }
    Ok(GatewayRecord {
        generation,
        state: GatewayState {
            config,
            user_rules,
            group,
        },
    })
}

fn check_group_caps(group: &SubscriptionGroup) -> Result<(), RuntimeError> {
    if group.name().len() > MAX_GATEWAY_NAME_LEN {
        return Err(ValidationError::StateTooLarge {
            what: "group name",
            limit: MAX_GATEWAY_NAME_LEN,
        }
        .into());
    }
    if group.nodes().len() > MAX_GATEWAY_NODES {
        return Err(ValidationError::StateTooLarge {
            what: "node count",
            limit: MAX_GATEWAY_NODES,
        }
        .into());
    }
    for node in group.nodes() {
        if node.name().len() > MAX_GATEWAY_NAME_LEN {
            return Err(ValidationError::StateTooLarge {
                what: "node name",
                limit: MAX_GATEWAY_NAME_LEN,
            }
            .into());
        }
    }
    Ok(())
}

/// The [`wc_gateway`] decision state persisted through a
/// [`Store`] in two generation-arbitrated slots as one `WCG1`
/// record: config switches, the validated user-rule table and
/// the subscription group (nodes, latency, health circuit
/// breakers, round-robin cursor, last-selected node) survive
/// restart as one unit. This wires the last pure crate into
/// the runtime; it still performs no network IO — subscription
/// fetching, node probing and traffic forwarding stay shell
/// work and are NOT_RUN here.
///
/// Every mutation clones the state, persists the candidate
/// backup-then-primary at the next generation, and only then
/// commits it to memory, so a reported change is durable and
/// a failed write never leaves memory ahead of disk. A
/// mutation that changes nothing (same config, re-marking an
/// already-healthy node, selecting the only node again) writes
/// nothing and burns no generation. A slot-write failure is an
/// ambiguous commit: the instance is poisoned, `decide` and
/// every mutation are refused with
/// [`RuntimeError::GatewayPoisoned`] until reopened — deciding
/// from possibly-stale memory could route around a `Reject`
/// rule that did land — and reopening arbitrates by
/// generation.
///
/// [`Self::open`] arbitrates like [`crate::ChannelInbox`]: the
/// higher generation wins and the stale/corrupt/missing slot
/// is repaired from it; equal generations with different
/// bytes, a single corrupt slot with no valid partner, and
/// both slots corrupt fail closed overwriting nothing —
/// starting fresh over a corrupt record could silently drop
/// every user rule back to built-in defaults.
///
/// This is not a cross-process lock: a host must still run a
/// single writer (share as `Arc<Mutex<PersistentGateway<_>>>`
/// within one process). The whole state is rewritten per
/// mutation (no incremental journal).
pub struct PersistentGateway<S: Store> {
    store: S,
    state: GatewayState,
    generation: u64,
    recovered_from_backup: bool,
    poisoned: bool,
}

impl<S: Store> PersistentGateway<S> {
    /// Open the persisted gateway, arbitrating the two slots.
    /// Neither slot present starts from the default config with
    /// no user rules and no subscription group, nothing written
    /// yet. Corrupt or diverged state fails closed and is left
    /// untouched for inspection/repair.
    pub fn open(store: S) -> Result<Self, RuntimeError> {
        let primary = store.get(NAMESPACE, PRIMARY_KEY)?;
        let backup = store.get(NAMESPACE, BACKUP_KEY)?;
        let primary_parsed = primary.as_deref().map(decode_record);
        let backup_parsed = backup.as_deref().map(decode_record);

        let winner: Option<(GatewayRecord, bool)> = match (primary_parsed, backup_parsed) {
            (None, None) => None,
            (Some(Ok(record)), None) | (Some(Ok(record)), Some(Err(_))) => Some((record, false)),
            (None, Some(Ok(record))) | (Some(Err(_)), Some(Ok(record))) => Some((record, true)),
            (Some(Ok(primary_record)), Some(Ok(backup_record))) => {
                if primary_record.generation == backup_record.generation {
                    if primary.as_deref() == backup.as_deref() {
                        Some((primary_record, false))
                    } else {
                        return Err(RuntimeError::CorruptGatewaySlots {
                            primary: format!(
                                "diverged gateway record at generation {}",
                                primary_record.generation
                            ),
                            backup: format!(
                                "diverged gateway record at generation {}",
                                backup_record.generation
                            ),
                        });
                    }
                } else if backup_record.generation > primary_record.generation {
                    Some((backup_record, true))
                } else {
                    Some((primary_record, false))
                }
            }
            (Some(Err(primary_err)), Some(Err(backup_err))) => {
                return Err(RuntimeError::CorruptGatewaySlots {
                    primary: primary_err.to_string(),
                    backup: backup_err.to_string(),
                });
            }
            (Some(Err(e)), None) | (None, Some(Err(e))) => return Err(e),
        };

        match winner {
            None => Ok(Self {
                store,
                state: GatewayState::default(),
                generation: 0,
                recovered_from_backup: false,
                poisoned: false,
            }),
            Some((record, recovered_from_backup)) => {
                let bytes = encode_record(record.generation, &record.state);
                if primary.as_deref() != Some(bytes.as_slice()) {
                    store.put(NAMESPACE, PRIMARY_KEY, bytes.clone())?;
                }
                if backup.as_deref() != Some(bytes.as_slice()) {
                    store.put(NAMESPACE, BACKUP_KEY, bytes)?;
                }
                Ok(Self {
                    store,
                    state: record.state,
                    generation: record.generation,
                    recovered_from_backup,
                    poisoned: false,
                })
            }
        }
    }

    pub fn config(&self) -> GatewayConfig {
        self.state.config
    }

    pub fn user_rules(&self) -> &[Rule] {
        &self.state.user_rules
    }

    pub fn subscription(&self) -> Option<&SubscriptionGroup> {
        self.state.group.as_ref()
    }

    /// Persistence generation of the current record. It advances
    /// by one per persisted mutation (a failed attempt also
    /// consumes its generation, so a retry can never recreate
    /// an equal-generation divergence) and is the
    /// slot-arbitration order on the next open.
    pub fn generation(&self) -> u64 {
        self.generation
    }

    /// Whether this open took the record from the backup slot
    /// (primary missing, corrupt, or stale behind backup).
    pub fn recovered_from_backup(&self) -> bool {
        self.recovered_from_backup
    }

    /// Whether a partial write poisoned this instance: disk may
    /// hold a record this instance did not confirm, and the
    /// gateway must be reopened before deciding or mutating.
    pub fn needs_reopen(&self) -> bool {
        self.poisoned
    }

    pub fn into_store(self) -> S {
        self.store
    }

    /// Decide one host against the persisted config and user
    /// rules. Refused while poisoned (see the type docs).
    pub fn decide(&self, host: &str) -> Result<Decision, RuntimeError> {
        if self.poisoned {
            return Err(RuntimeError::GatewayPoisoned);
        }
        Ok(decide(host, &self.state.config, &self.state.user_rules))
    }

    pub fn set_config(&mut self, config: GatewayConfig) -> Result<(), RuntimeError> {
        let mut candidate = self.state.clone();
        candidate.config = config;
        self.persist(candidate)?;
        Ok(())
    }

    /// Replace the user-rule table. The whole list must pass
    /// `validate_rules` (valid suffixes, user source, no
    /// normalized duplicates) and the persisted cap before
    /// anything is written.
    pub fn set_user_rules(&mut self, rules: Vec<Rule>) -> Result<(), RuntimeError> {
        if rules.len() > MAX_GATEWAY_RULES {
            return Err(ValidationError::StateTooLarge {
                what: "rule count",
                limit: MAX_GATEWAY_RULES,
            }
            .into());
        }
        validate_rules(&rules)?;
        let mut candidate = self.state.clone();
        candidate.user_rules = rules;
        self.persist(candidate)?;
        Ok(())
    }

    /// Replace (or clear, with `None`) the subscription group.
    /// A present group must pass `validate_group` and the
    /// persisted caps before anything is written.
    pub fn set_subscription(
        &mut self,
        group: Option<SubscriptionGroup>,
    ) -> Result<(), RuntimeError> {
        if let Some(group) = &group {
            validate_group(group)?;
            check_group_caps(group)?;
        }
        let mut candidate = self.state.clone();
        candidate.group = group;
        self.persist(candidate)?;
        Ok(())
    }

    /// Append one node to the subscription group (subscription
    /// refresh). Refused when no group is configured.
    pub fn add_node(&mut self, node: SubNode) -> Result<(), RuntimeError> {
        let mut candidate = self.state.clone();
        let group = candidate
            .group
            .as_mut()
            .ok_or(RuntimeError::Gateway(ValidationError::NoSubscriptionGroup))?;
        group.add_node(node);
        validate_group(group)?;
        check_group_caps(group)?;
        self.persist(candidate)?;
        Ok(())
    }

    /// Select a node by the group's strategy, persisting the
    /// advanced cursor / last-selected before returning the
    /// pick, so a restart does not replay it. `Ok(None)` when
    /// no group is configured or no node is available; that
    /// changes nothing and writes nothing.
    pub fn select(&mut self) -> Result<Option<usize>, RuntimeError> {
        self.pick(false)
    }

    /// Fail over from the last-selected node, with the same
    /// durability contract as [`Self::select`].
    pub fn failover(&mut self) -> Result<Option<usize>, RuntimeError> {
        self.pick(true)
    }

    fn pick(&mut self, failover: bool) -> Result<Option<usize>, RuntimeError> {
        if self.poisoned {
            return Err(RuntimeError::GatewayPoisoned);
        }
        let mut candidate = self.state.clone();
        let picked = match candidate.group.as_mut() {
            None => return Ok(None),
            Some(group) => {
                if failover {
                    group.failover()
                } else {
                    group.select()
                }
            }
        };
        if picked.is_none() {
            return Ok(None);
        }
        self.persist(candidate)?;
        Ok(picked)
    }

    /// Record a successful probe of node `idx`, persisted
    /// before it is visible. Returns whether health changed;
    /// an unknown index or missing group is `Ok(false)`.
    pub fn mark_success(&mut self, idx: usize) -> Result<bool, RuntimeError> {
        self.mark(idx, true)
    }

    /// Record a failed probe of node `idx`; reaching the
    /// failure threshold circuit-breaks the node durably, so a
    /// restart does not resurrect it. Same return contract as
    /// [`Self::mark_success`].
    pub fn mark_failure(&mut self, idx: usize) -> Result<bool, RuntimeError> {
        self.mark(idx, false)
    }

    fn mark(&mut self, idx: usize, success: bool) -> Result<bool, RuntimeError> {
        if self.poisoned {
            return Err(RuntimeError::GatewayPoisoned);
        }
        let mut candidate = self.state.clone();
        match candidate.group.as_mut() {
            None => return Ok(false),
            Some(group) => {
                if idx >= group.nodes().len() {
                    return Ok(false);
                }
                if success {
                    group.mark_success(idx);
                } else {
                    group.mark_failure(idx);
                }
            }
        }
        self.persist(candidate)
    }

    /// Persist a candidate state backup-then-primary and commit
    /// it to memory only on success. Returns whether the state
    /// actually changed; an unchanged candidate writes nothing.
    /// Any slot-write failure poisons the instance (ambiguous
    /// commit) and leaves memory at the previous state.
    fn persist(&mut self, candidate: GatewayState) -> Result<bool, RuntimeError> {
        if self.poisoned {
            return Err(RuntimeError::GatewayPoisoned);
        }
        if encode_record(self.generation, &candidate) == encode_record(self.generation, &self.state)
        {
            return Ok(false);
        }
        let next = match self.generation.checked_add(1) {
            Some(next) => next,
            None => {
                self.poisoned = true;
                return Err(RuntimeError::GatewayGenerationExhausted);
            }
        };
        // Consume the generation even if a slot write fails
        // ambiguously (see `generation()`).
        self.generation = next;
        let bytes = encode_record(next, &candidate);
        if let Err(error) = self.store.put(NAMESPACE, BACKUP_KEY, bytes.clone()) {
            self.poisoned = true;
            return Err(error.into());
        }
        if let Err(error) = self.store.put(NAMESPACE, PRIMARY_KEY, bytes) {
            self.poisoned = true;
            return Err(error.into());
        }
        self.state = candidate;
        Ok(true)
    }
}

impl<S: Store> std::fmt::Debug for PersistentGateway<S> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PersistentGateway")
            .field("generation", &self.generation)
            .field("user_rules", &self.state.user_rules.len())
            .field("nodes", &self.state.group.as_ref().map(|g| g.nodes().len()))
            .field("recovered_from_backup", &self.recovered_from_backup)
            .field("poisoned", &self.poisoned)
            .finish_non_exhaustive()
    }
}
