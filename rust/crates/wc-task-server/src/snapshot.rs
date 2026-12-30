//! Versioned whole-ledger snapshot codec (`WCT1`).
//!
//! [`TaskService`] is an in-memory ledger; this module is the
//! migration-compatible byte form a host persists so the ledger
//! survives a process restart with leases, fencing epochs and both
//! idempotency indexes intact. The layout is frozen for version 1:
//!
//! ```text
//! "WCT1" | generation u64 LE | next_seq u64 LE | has_pack_agent u8
//! known_agents: count u64 LE, then strings in sorted order
//! tasks:        count u64 LE, then records in creation order
//! events:       count u64 LE, then events in append order
//! dispatch:     count u64 LE, then entries sorted by (channel, key)
//! action:       count u64 LE, then entries sorted by
//!               (task_id, epoch, action, attempt_id)
//! checksum:     u64 LE FNV-1a over every preceding byte
//! ```
//!
//! Strings are `u64 LE length + UTF-8 bytes`; optional strings and
//! the optional verdict carry a `0`/`1` tag byte first. All other
//! integers are little-endian fixed width. `generation` is supplied
//! by the persisting host (see `wc-runtime`'s two-slot store): it
//! is covered by the checksum so slot arbitration can trust it.
//!
//! Decoding is strict and fail-closed. Besides the structural
//! checks (magic, version, truncation, trailing bytes, UTF-8,
//! checksum, canonical index ordering), every record is checked
//! against the invariants the service methods maintain — id shape
//! and sequence, known-agent references, parent/kind/state
//! combinations, field length caps, delivery bounds, index
//! references — so corrupt or hand-crafted bytes cannot resurrect
//! a ledger the service itself could never have produced. The
//! checksum detects corruption; it is not authentication, and a
//! host that needs tamper evidence must sign snapshots itself.
//! A future format change bumps the version digit; version 1
//! decoders reject other digits instead of guessing.

use std::collections::{HashMap, HashSet};
use std::fmt;

use wc_task_core::{is_terminal, Kind, State};

use crate::service::TaskService;
use crate::types::{
    validate_id, validate_len, ActionKey, DispatchFingerprint, DispatchKey, Evidence, TaskEvent,
    TaskRecord, Verdict, MAX_DELIVERY_BYTES, MAX_DELIVERY_PAGES, MAX_GOAL_CHARS, MAX_SUMMARY_CHARS,
    MAX_TITLE_CHARS,
};

/// Magic + version of the snapshot format.
pub const SNAPSHOT_MAGIC: &[u8; 4] = b"WCT1";

/// Event text cap: the longest event text the service writes is a
/// reopen snapshot embedding an 8,000-char summary, so 20,000
/// chars is a generous but finite bound for crafted input.
const MAX_EVENT_TEXT_CHARS: usize = 20_000;
/// Record title cap: work titles are capped at
/// [`MAX_TITLE_CHARS`], subtask titles append a kind suffix.
const MAX_RECORD_TITLE_CHARS: usize = MAX_TITLE_CHARS + 16;

/// Why [`TaskService::from_snapshot_bytes`] rejected its input.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum SnapshotError {
    /// The first three bytes are not `WCT`.
    BadMagic,
    /// A `WCT` snapshot of an unknown version digit.
    UnsupportedVersion(u8),
    /// Input ended before the snapshot was complete, or a count /
    /// length cannot fit in the remaining bytes.
    Truncated,
    /// Extra bytes after the checksum.
    TrailingBytes,
    /// A string field is not valid UTF-8.
    InvalidUtf8,
    /// The trailing FNV-1a checksum does not match the body.
    ChecksumMismatch,
    /// Structurally complete bytes that violate a ledger
    /// invariant; the payload names the violated rule.
    InvalidValue(&'static str),
}

impl fmt::Display for SnapshotError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::BadMagic => f.write_str("bad task snapshot magic"),
            Self::UnsupportedVersion(v) => {
                write!(f, "unsupported task snapshot version {}", char::from(*v))
            }
            Self::Truncated => f.write_str("truncated task snapshot"),
            Self::TrailingBytes => f.write_str("trailing bytes after task snapshot"),
            Self::InvalidUtf8 => f.write_str("invalid UTF-8 in task snapshot"),
            Self::ChecksumMismatch => f.write_str("task snapshot checksum mismatch"),
            Self::InvalidValue(why) => write!(f, "invalid task snapshot: {why}"),
        }
    }
}

impl std::error::Error for SnapshotError {}

fn invalid<T>(why: &'static str) -> Result<T, SnapshotError> {
    Err(SnapshotError::InvalidValue(why))
}

fn fnv1a(bytes: &[u8]) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

// ---------------------------------------------------------------------------
// Encoding
// ---------------------------------------------------------------------------

struct Writer(Vec<u8>);

impl Writer {
    fn u8(&mut self, v: u8) {
        self.0.push(v);
    }
    fn u32(&mut self, v: u32) {
        self.0.extend_from_slice(&v.to_le_bytes());
    }
    fn u64(&mut self, v: u64) {
        self.0.extend_from_slice(&v.to_le_bytes());
    }
    fn boolean(&mut self, v: bool) {
        self.u8(u8::from(v));
    }
    fn string(&mut self, v: &str) {
        self.u64(v.len() as u64);
        self.0.extend_from_slice(v.as_bytes());
    }
    fn opt_string(&mut self, v: Option<&str>) {
        match v {
            None => self.u8(0),
            Some(s) => {
                self.u8(1);
                self.string(s);
            }
        }
    }
}

fn kind_code(kind: Kind) -> u8 {
    match kind {
        Kind::Work => 0,
        Kind::Review => 1,
        Kind::Pack => 2,
    }
}

fn state_code(state: State) -> u8 {
    match state {
        State::Queued => 0,
        State::Claimed => 1,
        State::Reviewing => 2,
        State::Approved => 3,
        State::NeedsDecision => 4,
        State::Done => 5,
        State::Cancelled => 6,
    }
}

impl TaskService {
    /// Serialize the whole ledger as a `WCT1` snapshot stamped
    /// with the host's persistence `generation`. Encoding is
    /// canonical: the same ledger and generation always produce
    /// the same bytes, and
    /// [`TaskService::from_snapshot_bytes`] re-encodes accepted
    /// input byte-for-byte.
    pub fn to_snapshot_bytes(&self, generation: u64) -> Vec<u8> {
        let mut w = Writer(Vec::new());
        w.0.extend_from_slice(SNAPSHOT_MAGIC);
        w.u64(generation);
        w.u64(self.next_seq);
        w.boolean(self.has_pack_agent);

        // Canonical order: registration order is not ledger
        // state, so the same logical ledger encodes to the same
        // bytes in every process.
        let mut agents: Vec<&String> = self.known_agents.iter().collect();
        agents.sort();
        w.u64(agents.len() as u64);
        for agent in agents {
            w.string(agent);
        }

        w.u64(self.order.len() as u64);
        for id in &self.order {
            let t = &self.tasks[id];
            w.string(&t.task_id);
            w.u8(kind_code(t.kind));
            w.opt_string(t.parent_id.as_deref());
            w.string(&t.project_id);
            w.opt_string(t.channel_id.as_deref());
            w.string(&t.title);
            w.string(&t.goal);
            w.u8(state_code(t.state));
            w.u32(t.round);
            w.u32(t.max_rounds);
            w.u64(t.epoch);
            w.u64(t.version);
            w.string(&t.assignee_id);
            w.opt_string(t.reviewer_id.as_deref());
            w.opt_string(t.claimed_by_id.as_deref());
            w.opt_string(t.reserved_for_id.as_deref());
            w.u64(t.reserved_until);
            w.u64(t.lease_until);
            w.opt_string(t.summary.as_deref());
            w.opt_string(t.branch.as_deref());
            w.opt_string(t.commit_sha.as_deref());
            w.opt_string(t.pr_url.as_deref());
            match t.verdict {
                None => w.u8(0),
                Some(Verdict::Approve) => {
                    w.u8(1);
                    w.u8(0);
                }
                Some(Verdict::ChangesRequested) => {
                    w.u8(1);
                    w.u8(1);
                }
            }
            w.opt_string(t.feedback.as_deref());
            w.opt_string(t.decision_reason.as_deref());
            w.u32(t.delivery_total_pages);
            w.u32(t.delivery_pages);
            w.boolean(t.delivery_truncated);
            w.u64(t.delivery_bytes as u64);
            w.opt_string(t.attempt_id.as_deref());
            w.u64(t.deleted_at);
            w.opt_string(t.deleted_by.as_deref());
            w.u64(t.created_at);
            w.u64(t.updated_at);
        }

        w.u64(self.events.len() as u64);
        for e in &self.events {
            w.string(&e.task_id);
            w.string(e.kind);
            w.string(&e.text);
            w.u64(e.at);
        }

        let mut dispatch: Vec<(&DispatchKey, &(String, DispatchFingerprint))> =
            self.dispatch_index.iter().collect();
        dispatch.sort_by(|a, b| (a.0.channel_id(), a.0.key()).cmp(&(b.0.channel_id(), b.0.key())));
        w.u64(dispatch.len() as u64);
        for (key, (task_id, fp)) in dispatch {
            w.opt_string(key.channel_id());
            w.string(key.key());
            w.string(task_id);
            w.string(&fp.agent_id);
            w.string(&fp.goal);
            w.string(&fp.project_id);
            w.opt_string(fp.reviewer_id.as_deref());
            w.string(&fp.title);
        }

        let mut action: Vec<(&ActionKey, &(String, String))> = self.action_index.iter().collect();
        action.sort_by(|a, b| {
            (a.0.task_id(), a.0.epoch(), a.0.action(), a.0.attempt_id()).cmp(&(
                b.0.task_id(),
                b.0.epoch(),
                b.0.action(),
                b.0.attempt_id(),
            ))
        });
        w.u64(action.len() as u64);
        for (key, (task_id, caller)) in action {
            w.string(key.task_id());
            w.u64(key.epoch());
            w.string(key.action());
            w.string(key.attempt_id());
            w.string(task_id);
            w.string(caller);
        }

        let checksum = fnv1a(&w.0);
        w.u64(checksum);
        w.0
    }
}

// ---------------------------------------------------------------------------
// Decoding
// ---------------------------------------------------------------------------

struct Cursor<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl Cursor<'_> {
    fn remaining(&self) -> usize {
        self.bytes.len() - self.pos
    }
    fn take(&mut self, n: usize) -> Result<&[u8], SnapshotError> {
        let end = self.pos.checked_add(n).ok_or(SnapshotError::Truncated)?;
        let slice = self
            .bytes
            .get(self.pos..end)
            .ok_or(SnapshotError::Truncated)?;
        self.pos = end;
        Ok(slice)
    }
    fn u8(&mut self) -> Result<u8, SnapshotError> {
        Ok(self.take(1)?[0])
    }
    fn u32(&mut self) -> Result<u32, SnapshotError> {
        let b = self.take(4)?;
        Ok(u32::from_le_bytes(b.try_into().expect("4 bytes")))
    }
    fn u64(&mut self) -> Result<u64, SnapshotError> {
        let b = self.take(8)?;
        Ok(u64::from_le_bytes(b.try_into().expect("8 bytes")))
    }
    fn boolean(&mut self) -> Result<bool, SnapshotError> {
        match self.u8()? {
            0 => Ok(false),
            1 => Ok(true),
            _ => invalid("boolean byte is not 0 or 1"),
        }
    }
    fn string(&mut self) -> Result<String, SnapshotError> {
        let len = self.u64()?;
        let len = usize::try_from(len).map_err(|_| SnapshotError::Truncated)?;
        let b = self.take(len)?;
        String::from_utf8(b.to_vec()).map_err(|_| SnapshotError::InvalidUtf8)
    }
    fn opt_string(&mut self) -> Result<Option<String>, SnapshotError> {
        match self.u8()? {
            0 => Ok(None),
            1 => Ok(Some(self.string()?)),
            _ => invalid("option tag is not 0 or 1"),
        }
    }
    /// Read a section count, rejecting counts that cannot fit in
    /// the remaining bytes at `min_each` bytes per entry before
    /// allocating anything sized by the count.
    fn count(&mut self, min_each: usize) -> Result<usize, SnapshotError> {
        let count = self.u64()?;
        if count > (self.remaining() / min_each.max(1)) as u64 {
            return Err(SnapshotError::Truncated);
        }
        usize::try_from(count).map_err(|_| SnapshotError::Truncated)
    }
}

/// Every event kind the service writes. Unknown kinds are
/// rejected so a newer writer's events fail closed here instead
/// of being silently dropped or misread.
const EVENT_KINDS: &[&str] = &[
    "approved",
    "changes_requested",
    "claimed",
    "created",
    "decided",
    "deleted",
    "lease_expired",
    "pack_done",
    "pack_skipped",
    "progress",
    "reassigned",
    "released",
    "reopened",
    "review_opened",
    "rounds_exceeded",
    "submitted",
    "updated",
    "verdict",
    "withdrawn",
];

/// Every action-idempotency action the service records.
const ACTION_KINDS: &[&str] = &["claim_task"];

/// Every decision reason the service writes.
const DECISION_REASONS: &[&str] = &[
    "no_reviewer",
    "released",
    "review_released",
    "rounds_exceeded",
];

fn event_kind(s: &str) -> Result<&'static str, SnapshotError> {
    EVENT_KINDS
        .iter()
        .find(|k| **k == s)
        .copied()
        .ok_or(SnapshotError::InvalidValue("unknown event kind"))
}

fn action_kind(s: &str) -> Result<&'static str, SnapshotError> {
    ACTION_KINDS
        .iter()
        .find(|k| **k == s)
        .copied()
        .ok_or(SnapshotError::InvalidValue("unknown action kind"))
}

fn check_id(value: &str, why: &'static str) -> Result<(), SnapshotError> {
    validate_id("snapshot", value).map_err(|_| SnapshotError::InvalidValue(why))
}

fn check_opt_id(value: &Option<String>, why: &'static str) -> Result<(), SnapshotError> {
    match value {
        Some(v) => check_id(v, why),
        None => Ok(()),
    }
}

fn check_len(value: &str, max: usize, why: &'static str) -> Result<(), SnapshotError> {
    validate_len("snapshot", value, max).map_err(|_| SnapshotError::InvalidValue(why))
}

/// The numeric sequence of a service-generated task id
/// (`task_000001`), or `None` for any other shape. Ids are
/// zero-padded to six digits and grow past that naturally.
fn task_seq(task_id: &str) -> Option<u64> {
    let digits = task_id.strip_prefix("task_")?;
    if digits.len() < 6 || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let seq: u64 = digits.parse().ok()?;
    if format!("task_{seq:06}") != task_id {
        return None;
    }
    Some(seq)
}

impl TaskService {
    /// Parse a `WCT1` snapshot produced by
    /// [`TaskService::to_snapshot_bytes`], returning the restored
    /// ledger and the generation it was stamped with. Strict:
    /// see the module docs for every rejection class. Nothing is
    /// repaired or defaulted — corrupt bytes fail closed.
    pub fn from_snapshot_bytes(bytes: &[u8]) -> Result<(Self, u64), SnapshotError> {
        let mut cur = Cursor { bytes, pos: 0 };
        let magic = cur.take(4)?;
        if &magic[..3] != b"WCT" {
            return Err(SnapshotError::BadMagic);
        }
        if magic[3] != b'1' {
            return Err(SnapshotError::UnsupportedVersion(magic[3]));
        }
        let generation = cur.u64()?;
        let next_seq = cur.u64()?;
        if next_seq == 0 || next_seq == u64::MAX {
            return invalid("next_seq out of range");
        }
        let has_pack_agent = cur.boolean()?;

        let agent_count = cur.count(9)?;
        let mut known_agents: Vec<String> = Vec::with_capacity(agent_count);
        let mut known_set: HashSet<String> = HashSet::with_capacity(agent_count);
        for _ in 0..agent_count {
            let agent = cur.string()?;
            check_id(&agent, "known agent id is invalid")?;
            if known_agents.last().is_some_and(|last| *last >= agent) {
                return invalid("known agents are not in canonical order");
            }
            if !known_set.insert(agent.clone()) {
                return invalid("duplicate known agent");
            }
            known_agents.push(agent);
        }
        let known: HashSet<&str> = known_set.iter().map(String::as_str).collect();
        let require_known = |id: &str, why: &'static str| -> Result<(), SnapshotError> {
            if known.contains(id) {
                Ok(())
            } else {
                invalid(why)
            }
        };

        let task_count = cur.count(64)?;
        let mut tasks: HashMap<String, TaskRecord> = HashMap::with_capacity(task_count);
        let mut order: Vec<String> = Vec::with_capacity(task_count);
        let mut last_seq = 0u64;
        for _ in 0..task_count {
            let record = read_record(&mut cur)?;
            let seq = task_seq(&record.task_id)
                .ok_or(SnapshotError::InvalidValue("task id shape is invalid"))?;
            if seq == 0 || seq >= next_seq || seq <= last_seq {
                return invalid("task ids are not increasing below next_seq");
            }
            last_seq = seq;
            validate_record(&record, &tasks, &require_known)?;
            order.push(record.task_id.clone());
            tasks.insert(record.task_id.clone(), record);
        }
        // Records are never removed from the ledger, so the next
        // sequence is exactly one past the last created task.
        if next_seq != last_seq + 1 {
            return invalid("next_seq does not follow the last task");
        }

        let event_count = cur.count(25)?;
        let mut events: Vec<TaskEvent> = Vec::with_capacity(event_count);
        for _ in 0..event_count {
            let task_id = cur.string()?;
            let kind = event_kind(&cur.string()?)?;
            let text = cur.string()?;
            let at = cur.u64()?;
            if !tasks.contains_key(&task_id) {
                return invalid("event references an unknown task");
            }
            check_len(&text, MAX_EVENT_TEXT_CHARS, "event text is too long")?;
            events.push(TaskEvent {
                task_id,
                kind,
                text,
                at,
            });
        }

        let dispatch_count = cur.count(49)?;
        let mut dispatch_index: HashMap<DispatchKey, (String, DispatchFingerprint)> =
            HashMap::with_capacity(dispatch_count);
        let mut last_dispatch: Option<(Option<String>, String)> = None;
        for _ in 0..dispatch_count {
            let channel_id = cur.opt_string()?;
            let key = cur.string()?;
            let task_id = cur.string()?;
            let fingerprint = DispatchFingerprint {
                agent_id: cur.string()?,
                goal: cur.string()?,
                project_id: cur.string()?,
                reviewer_id: cur.opt_string()?,
                title: cur.string()?,
            };
            let sort_key = (channel_id.clone(), key.clone());
            if last_dispatch.as_ref().is_some_and(|last| *last >= sort_key) {
                return invalid("dispatch index is not in canonical order");
            }
            last_dispatch = Some(sort_key);
            let dispatch_key = DispatchKey::new(channel_id.as_deref(), &key)
                .map_err(|_| SnapshotError::InvalidValue("dispatch key is invalid"))?;
            let task = tasks.get(&task_id).ok_or(SnapshotError::InvalidValue(
                "dispatch index references an unknown task",
            ))?;
            if task.kind != Kind::Work || task.channel_id != channel_id {
                return invalid("dispatch index task kind or channel mismatch");
            }
            check_id(&fingerprint.agent_id, "fingerprint agent id is invalid")?;
            require_known(&fingerprint.agent_id, "fingerprint agent is not known")?;
            check_id(&fingerprint.project_id, "fingerprint project id is invalid")?;
            check_opt_id(
                &fingerprint.reviewer_id,
                "fingerprint reviewer id is invalid",
            )?;
            if let Some(reviewer) = &fingerprint.reviewer_id {
                require_known(reviewer, "fingerprint reviewer is not known")?;
            }
            if fingerprint.goal.trim().is_empty() {
                return invalid("fingerprint goal is empty");
            }
            check_len(
                &fingerprint.goal,
                MAX_GOAL_CHARS,
                "fingerprint goal is too long",
            )?;
            check_len(
                &fingerprint.title,
                MAX_TITLE_CHARS,
                "fingerprint title is too long",
            )?;
            dispatch_index.insert(dispatch_key, (task_id, fingerprint));
        }

        let action_count = cur.count(41)?;
        let mut action_index: HashMap<ActionKey, (String, String)> =
            HashMap::with_capacity(action_count);
        let mut last_action: Option<(String, u64, String, String)> = None;
        for _ in 0..action_count {
            let task_id = cur.string()?;
            let epoch = cur.u64()?;
            let action = cur.string()?;
            let attempt_id = cur.string()?;
            let recorded_task = cur.string()?;
            let caller = cur.string()?;
            let sort_key = (task_id.clone(), epoch, action.clone(), attempt_id.clone());
            if last_action.as_ref().is_some_and(|last| *last >= sort_key) {
                return invalid("action index is not in canonical order");
            }
            last_action = Some(sort_key);
            let action = action_kind(&action)?;
            let key = ActionKey::new(&task_id, epoch, action, &attempt_id)
                .map_err(|_| SnapshotError::InvalidValue("action key is invalid"))?;
            let task = tasks.get(&task_id).ok_or(SnapshotError::InvalidValue(
                "action index references an unknown task",
            ))?;
            if recorded_task != task_id {
                return invalid("action index recorded task mismatch");
            }
            if epoch > task.epoch {
                return invalid("action index epoch is ahead of the task");
            }
            check_id(&caller, "action caller id is invalid")?;
            // The caller is historical: it claimed in its epoch,
            // and the current assignee may since have changed.
            // Replay authorization is re-checked against the
            // current record at claim time, so decode only
            // requires a known agent here.
            require_known(&caller, "action caller is not a known agent")?;
            action_index.insert(key, (recorded_task, caller));
        }

        if cur.remaining() < 8 {
            return Err(SnapshotError::Truncated);
        }
        if cur.remaining() > 8 {
            return Err(SnapshotError::TrailingBytes);
        }
        let stored_checksum = cur.u64()?;
        if stored_checksum != fnv1a(&bytes[..bytes.len() - 8]) {
            return Err(SnapshotError::ChecksumMismatch);
        }

        Ok((
            Self {
                tasks,
                order,
                events,
                dispatch_index,
                action_index,
                known_agents,
                has_pack_agent,
                next_seq,
            },
            generation,
        ))
    }
}

fn read_record(cur: &mut Cursor<'_>) -> Result<TaskRecord, SnapshotError> {
    let task_id = cur.string()?;
    let kind = match cur.u8()? {
        0 => Kind::Work,
        1 => Kind::Review,
        2 => Kind::Pack,
        _ => return invalid("unknown task kind code"),
    };
    let parent_id = cur.opt_string()?;
    let project_id = cur.string()?;
    let channel_id = cur.opt_string()?;
    let title = cur.string()?;
    let goal = cur.string()?;
    let state = match cur.u8()? {
        0 => State::Queued,
        1 => State::Claimed,
        2 => State::Reviewing,
        3 => State::Approved,
        4 => State::NeedsDecision,
        5 => State::Done,
        6 => State::Cancelled,
        _ => return invalid("unknown task state code"),
    };
    let round = cur.u32()?;
    let max_rounds = cur.u32()?;
    let epoch = cur.u64()?;
    let version = cur.u64()?;
    let assignee_id = cur.string()?;
    let reviewer_id = cur.opt_string()?;
    let claimed_by_id = cur.opt_string()?;
    let reserved_for_id = cur.opt_string()?;
    let reserved_until = cur.u64()?;
    let lease_until = cur.u64()?;
    let summary = cur.opt_string()?;
    let branch = cur.opt_string()?;
    let commit_sha = cur.opt_string()?;
    let pr_url = cur.opt_string()?;
    let verdict = match cur.u8()? {
        0 => None,
        1 => Some(match cur.u8()? {
            0 => Verdict::Approve,
            1 => Verdict::ChangesRequested,
            _ => return invalid("unknown verdict code"),
        }),
        _ => return invalid("option tag is not 0 or 1"),
    };
    let feedback = cur.opt_string()?;
    let decision_reason = cur.opt_string()?;
    let delivery_total_pages = cur.u32()?;
    let delivery_pages = cur.u32()?;
    let delivery_truncated = cur.boolean()?;
    let delivery_bytes_raw = cur.u64()?;
    let delivery_bytes = usize::try_from(delivery_bytes_raw)
        .map_err(|_| SnapshotError::InvalidValue("delivery byte count is too large"))?;
    let attempt_id = cur.opt_string()?;
    let deleted_at = cur.u64()?;
    let deleted_by = cur.opt_string()?;
    let created_at = cur.u64()?;
    let updated_at = cur.u64()?;
    Ok(TaskRecord {
        task_id,
        kind,
        parent_id,
        project_id,
        channel_id,
        title,
        goal,
        state,
        round,
        max_rounds,
        epoch,
        version,
        assignee_id,
        reviewer_id,
        claimed_by_id,
        reserved_for_id,
        reserved_until,
        lease_until,
        summary,
        branch,
        commit_sha,
        pr_url,
        verdict,
        feedback,
        decision_reason,
        delivery_total_pages,
        delivery_pages,
        delivery_truncated,
        delivery_bytes,
        attempt_id,
        deleted_at,
        deleted_by,
        created_at,
        updated_at,
    })
}

/// Check one decoded record against the invariants the service
/// methods maintain. `earlier` holds the records already decoded
/// (creation order), so a parent must precede its subtasks.
fn validate_record(
    t: &TaskRecord,
    earlier: &HashMap<String, TaskRecord>,
    require_known: &dyn Fn(&str, &'static str) -> Result<(), SnapshotError>,
) -> Result<(), SnapshotError> {
    check_id(&t.project_id, "project id is invalid")?;
    check_opt_id(&t.channel_id, "channel id is invalid")?;
    if t.title.is_empty() {
        return invalid("title is empty");
    }
    check_len(&t.title, MAX_RECORD_TITLE_CHARS, "title is too long")?;
    if t.goal.trim().is_empty() {
        return invalid("goal is empty");
    }
    check_len(&t.goal, MAX_GOAL_CHARS, "goal is too long")?;
    if t.round == 0 || t.round > t.max_rounds {
        return invalid("round is outside 1..=max_rounds");
    }
    if t.epoch == 0 || t.epoch == u64::MAX {
        return invalid("epoch out of range");
    }
    if t.version == 0 || t.version == u64::MAX {
        return invalid("version out of range");
    }
    check_id(&t.assignee_id, "assignee id is invalid")?;
    require_known(&t.assignee_id, "assignee is not a known agent")?;
    check_opt_id(&t.reviewer_id, "reviewer id is invalid")?;
    if let Some(reviewer) = &t.reviewer_id {
        require_known(reviewer, "reviewer is not a known agent")?;
    }
    check_opt_id(&t.claimed_by_id, "claimed-by id is invalid")?;
    if let Some(claimed) = &t.claimed_by_id {
        require_known(claimed, "claimed-by is not a known agent")?;
    }
    check_opt_id(&t.reserved_for_id, "reserved-for id is invalid")?;
    if let Some(reserved) = &t.reserved_for_id {
        require_known(reserved, "reserved-for is not a known agent")?;
    }
    check_opt_id(&t.attempt_id, "attempt id is invalid")?;
    check_opt_id(&t.deleted_by, "deleted-by id is invalid")?;

    match t.kind {
        Kind::Work => {
            if t.parent_id.is_some() {
                return invalid("work task has a parent");
            }
        }
        Kind::Review | Kind::Pack => {
            let parent_id = t
                .parent_id
                .as_deref()
                .ok_or(SnapshotError::InvalidValue("subtask has no parent"))?;
            let parent = earlier.get(parent_id).ok_or(SnapshotError::InvalidValue(
                "subtask parent does not precede it",
            ))?;
            if parent.kind != Kind::Work {
                return invalid("subtask parent is not a work task");
            }
            if t.project_id != parent.project_id || t.channel_id != parent.channel_id {
                return invalid("subtask project or channel differs from parent");
            }
            if matches!(
                t.state,
                State::Reviewing | State::Approved | State::NeedsDecision
            ) {
                return invalid("subtask state is unreachable");
            }
        }
    }

    if t.state == State::Claimed && (t.claimed_by_id.is_none() || t.lease_until == 0) {
        return invalid("claimed task has no holder or lease");
    }
    if t.attempt_id.is_some() && t.claimed_by_id.is_none() {
        return invalid("attempt id without a holder");
    }
    if t.reserved_for_id.is_some() != (t.reserved_until != 0) {
        return invalid("reservation holder and deadline disagree");
    }
    if t.reserved_for_id.is_some() && (t.kind != Kind::Work || t.state != State::Queued) {
        return invalid("reservation on a non-queued work task");
    }

    if let Some(summary) = &t.summary {
        check_len(summary, MAX_SUMMARY_CHARS, "summary is too long")?;
    }
    // Reuse the evidence constructors so branch / commit / URL
    // validity means exactly what submit accepted.
    if let Some(branch) = &t.branch {
        Evidence::new()
            .branch(branch.clone())
            .map_err(|_| SnapshotError::InvalidValue("branch is invalid"))?;
    }
    if let Some(commit) = &t.commit_sha {
        Evidence::new()
            .commit_sha(commit.clone())
            .map_err(|_| SnapshotError::InvalidValue("commit sha is invalid"))?;
    }
    if let Some(url) = &t.pr_url {
        Evidence::new()
            .pr_url(url.clone())
            .map_err(|_| SnapshotError::InvalidValue("pr url is invalid"))?;
    }
    if let Some(feedback) = &t.feedback {
        check_len(feedback, MAX_SUMMARY_CHARS, "feedback is too long")?;
    }
    if let Some(reason) = &t.decision_reason {
        if !DECISION_REASONS.contains(&reason.as_str()) {
            return invalid("unknown decision reason");
        }
        if t.kind != Kind::Work {
            return invalid("decision reason on a subtask");
        }
    }
    match t.kind {
        Kind::Pack => {
            if t.summary.is_some()
                || t.branch.is_some()
                || t.commit_sha.is_some()
                || t.pr_url.is_some()
                || t.verdict.is_some()
                || t.feedback.is_some()
            {
                return invalid("pack task carries work or review fields");
            }
        }
        Kind::Review => {
            if t.summary.is_some()
                || t.branch.is_some()
                || t.commit_sha.is_some()
                || t.pr_url.is_some()
            {
                return invalid("review task carries work fields");
            }
            if t.verdict.is_some() && t.state != State::Done {
                return invalid("review verdict before done");
            }
        }
        Kind::Work => {}
    }

    if t.delivery_total_pages > MAX_DELIVERY_PAGES
        || t.delivery_pages > t.delivery_total_pages
        || t.delivery_bytes > MAX_DELIVERY_BYTES
    {
        return invalid("delivery counters out of bounds");
    }
    if t.delivery_pages == 0
        && (t.delivery_total_pages != 0 || t.delivery_bytes != 0 || t.delivery_truncated)
    {
        return invalid("delivery counters without any page");
    }
    if t.kind != Kind::Pack
        && (t.delivery_total_pages != 0
            || t.delivery_pages != 0
            || t.delivery_bytes != 0
            || t.delivery_truncated)
    {
        return invalid("delivery counters on a non-pack task");
    }

    if (t.deleted_at != 0 || t.deleted_by.is_some())
        && (t.kind != Kind::Work || !is_terminal(t.state))
    {
        return invalid("tombstone on a non-terminal work task");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::SnapshotError;

    #[test]
    fn snapshot_error_is_std_error_with_display() {
        let err: Box<dyn std::error::Error> = Box::new(SnapshotError::ChecksumMismatch);
        assert_eq!(err.to_string(), "task snapshot checksum mismatch");
        assert_eq!(
            SnapshotError::UnsupportedVersion(b'9').to_string(),
            "unsupported task snapshot version 9"
        );
    }
}
