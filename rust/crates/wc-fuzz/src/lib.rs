//! wc-fuzz: a std-only mutational fuzz harness for every byte parser
//! in the workspace.
//!
//! The seeded property suites in each crate replay fixed inputs.
//! This crate is the fuzzing layer above them: it keeps a corpus
//! pool, mutates pool entries (bit flips, arithmetic, truncation,
//! extension, slice delete/duplicate, donor splice and dictionary
//! token insertion), runs each mutant against a target parser with
//! its round-trip invariants, and retains mutants that reach a new
//! outcome class, so later mutations build on inputs that got
//! further into the parser. A panic or a broken invariant is a
//! crash: the exact input is returned to the caller, which writes
//! it out as a regression artifact that can be dropped back into
//! the corpus directory and replayed forever.
//!
//! Honest scope: this is not coverage-guided libFuzzer /
//! cargo-fuzz. That needs a nightly toolchain and a new external
//! dependency tree, which the workspace dependency audit gate deliberately
//! forbids for product crates. The feedback signal here is outcome-class
//! novelty (which error variant / success shape a mutant reached),
//! not edge coverage. Runs are deterministic for a given seed, so
//! CI replays exactly the same mutants on Linux, macOS and
//! Windows, and any crash reproduces from the seed plus the
//! artifact bytes. Real-device verification remains NOT_RUN.

use std::collections::HashSet;
use std::io::Cursor;
use std::panic::{catch_unwind, AssertUnwindSafe};

use wc_audit::{AuditLog, DecodeError};
use wc_channel::MentionSignal;
use wc_gateway::subscription::{SelectorStrategy, SubNode, SubscriptionGroup};
use wc_gateway::{Rule, RuleAction, RuleSource};
use wc_protocol::{Frame, MessageType};
use wc_runtime::{
    decode_mention, decode_mention_frame_bytes, encode_mention, encode_mention_frame, FrameReader,
    PersistentGateway, PersistentHand, RuntimeError,
};
use wc_storage::{decode_envelope, encode_envelope, EnvelopeError, MemoryStore, Store};
use wc_task_server::{SnapshotError, StartTask, TaskService};

/// Largest input the harness will feed a parser by default.
/// Mutants are truncated to this bound so a run stays fast and a
/// crash artifact stays small enough to commit as a regression.
pub const DEFAULT_MAX_LEN: usize = 1024;
/// Corpus pool cap: novel-outcome mutants are retained up to this
/// many entries, after which the pool stops growing (existing
/// entries keep being mutated).
pub const MAX_POOL: usize = 512;

/// One fuzzable byte parser, with the invariants its accepted
/// inputs must satisfy.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Target {
    /// `wc-protocol` frame decode (`decode` + `decode_exact`).
    ProtocolFrame,
    /// `wc-audit` `WCA1` log decode.
    AuditLog,
    /// `wc-storage` `WCS1` envelope decode.
    StorageEnvelope,
    /// `wc-runtime` `WCM1` mention decode.
    Mention,
    /// `wc-runtime` frame-stream reader with corrupt-byte resync.
    FrameStream,
    /// `wc-task-server` `WCT1` whole-ledger snapshot decode.
    TaskSnapshot,
    /// `wc-runtime` signal frame decode (protocol frame +
    /// sequence prefix + `WCM1` mention record).
    SignalFrame,
    /// `wc-runtime` `WCH1` persistent-hand record decode, via
    /// `PersistentHand::open` slot arbitration.
    HandRecord,
    /// `wc-runtime` `WCG1` persistent-gateway record decode,
    /// via `PersistentGateway::open` slot arbitration.
    GatewayRecord,
}

impl Target {
    /// Every target, in stable order.
    pub fn all() -> [Target; 9] {
        [
            Target::ProtocolFrame,
            Target::AuditLog,
            Target::StorageEnvelope,
            Target::Mention,
            Target::FrameStream,
            Target::TaskSnapshot,
            Target::SignalFrame,
            Target::HandRecord,
            Target::GatewayRecord,
        ]
    }

    /// Stable command-line / corpus-file name.
    pub fn name(self) -> &'static str {
        match self {
            Target::ProtocolFrame => "protocol-frame",
            Target::AuditLog => "audit-log",
            Target::StorageEnvelope => "storage-envelope",
            Target::Mention => "mention",
            Target::FrameStream => "frame-stream",
            Target::TaskSnapshot => "task-snapshot",
            Target::SignalFrame => "signal-frame",
            Target::HandRecord => "hand-record",
            Target::GatewayRecord => "gateway-record",
        }
    }

    /// Parse a [`Target::name`]; `None` for anything else.
    pub fn from_name(name: &str) -> Option<Target> {
        Target::all().into_iter().find(|t| t.name() == name)
    }
}

/// How one fuzz run is bounded. The same config always replays
/// the same mutants.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FuzzConfig {
    /// PRNG seed; printed by the CLI so a crash reproduces.
    pub seed: u64,
    /// Mutants to generate and run (seed corpus replay is extra).
    pub iterations: usize,
    /// Mutants are truncated to this many bytes.
    pub max_len: usize,
}

impl Default for FuzzConfig {
    fn default() -> Self {
        Self {
            seed: 0x5eed_2026_1230,
            iterations: 20_000,
            max_len: DEFAULT_MAX_LEN,
        }
    }
}

/// What a clean run did. `distinct_classes` is the feedback
/// signal: how many outcome classes the mutants reached.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FuzzReport {
    /// Target that was fuzzed.
    pub target: Target,
    /// Seed the run used.
    pub seed: u64,
    /// Mutants generated and run.
    pub iterations: usize,
    /// Distinct outcome classes observed (seeds included).
    pub distinct_classes: usize,
    /// Corpus pool size at the end of the run.
    pub pool_len: usize,
}

/// A panic or broken invariant, with the exact input that caused
/// it. Write `input` to a file and replay it through the corpus
/// directory to reproduce.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Crash {
    /// Target that crashed.
    pub target: Target,
    /// Exact bytes fed to the parser.
    pub input: Vec<u8>,
    /// Panic payload or invariant description.
    pub reason: String,
}

/// Built-in seed corpus for a target: valid encodings produced by
/// the real encoders, plus hand-shaped corrupt variants (bad
/// magic, truncation, trailing bytes, absurd lengths) so the
/// first mutations start near interesting parser states instead
/// of from noise.
pub fn seeds(target: Target) -> Vec<Vec<u8>> {
    match target {
        Target::ProtocolFrame => {
            let mut out = vec![Vec::new(), b"W".to_vec(), b"WC".to_vec(), vec![0u8; 16]];
            for kind in MessageType::all() {
                for payload in [&b""[..], b"hello", &[0u8, 0xff, b'W', b'C'][..]] {
                    let frame = Frame::new(kind, payload.to_vec()).expect("small payload");
                    out.push(frame.encode());
                }
            }
            let good = Frame::new(MessageType::Task, b"dispatch".to_vec())
                .expect("small payload")
                .encode();
            out.push(good[..good.len() - 1].to_vec());
            let mut trailing = good.clone();
            trailing.extend_from_slice(b"junk");
            out.push(trailing);
            let mut huge = good.clone();
            huge[4..8].copy_from_slice(&u32::MAX.to_be_bytes());
            out.push(huge);
            out
        }
        Target::AuditLog => {
            let mut log = AuditLog::new();
            let empty = log.to_bytes();
            log.append(1_700_000_000_000, "muse", "claim", "task-1");
            log.append(1_700_000_001_000, "chatgpt", "verdict", "approve");
            let full = log.to_bytes();
            let mut bad_magic = full.clone();
            bad_magic[0] = b'X';
            let mut huge_count = full.clone();
            huge_count[4..12].copy_from_slice(&u64::MAX.to_le_bytes());
            vec![
                Vec::new(),
                b"WCA1".to_vec(),
                empty,
                full.clone(),
                full[..full.len() - 3].to_vec(),
                bad_magic,
                huge_count,
            ]
        }
        Target::StorageEnvelope => {
            let mut future = encode_envelope(b"hello");
            future[3] = b'9';
            let mut corrupt = encode_envelope(b"payload");
            let last = corrupt.len() - 1;
            corrupt[last] ^= 0xff;
            vec![
                Vec::new(),
                b"WCS".to_vec(),
                b"WCS1".to_vec(),
                b"plain legacy value".to_vec(),
                encode_envelope(b""),
                encode_envelope(b"hello"),
                encode_envelope(&[0u8, 0xff, b'W', b'C', b'S', b'1']),
                future,
                corrupt,
            ]
        }
        Target::Mention => {
            let signal = MentionSignal::new(
                "chan-1",
                "msg-1",
                "muse",
                vec!["chatgpt".to_owned(), "doubao".to_owned()],
                1_700_000_000_000,
            )
            .expect("valid mention");
            let good = encode_mention(&signal);
            let mut bad_magic = good.clone();
            bad_magic[3] = b'9';
            vec![
                Vec::new(),
                b"WCM1".to_vec(),
                good.clone(),
                good[..good.len() - 2].to_vec(),
                bad_magic,
            ]
        }
        Target::FrameStream => {
            let a = Frame::new(MessageType::Hello, b"hi".to_vec())
                .expect("small payload")
                .encode();
            let b = Frame::new(MessageType::Result, b"done".to_vec())
                .expect("small payload")
                .encode();
            let mut clean = a.clone();
            clean.extend_from_slice(&b);
            let mut garbage_between = a.clone();
            garbage_between.extend_from_slice(b"\x00\xffgarbageWC\x09");
            garbage_between.extend_from_slice(&b);
            let mut truncated_tail = clean.clone();
            truncated_tail.extend_from_slice(&a[..5]);
            vec![
                Vec::new(),
                b"no frames here".to_vec(),
                a,
                clean,
                garbage_between,
                truncated_tail,
            ]
        }
        Target::TaskSnapshot => {
            let empty = TaskService::new().to_snapshot_bytes(0);
            let mut svc = TaskService::new();
            svc.register_agent("dev1").expect("agent");
            svc.register_agent("rev1").expect("agent");
            let id = svc
                .start_task(
                    StartTask::new("dev1", "fuzz ledger", "proj1")
                        .expect("request")
                        .reviewer("rev1")
                        .expect("reviewer")
                        .channel("ch1")
                        .expect("channel")
                        .idempotency_key("key1")
                        .expect("key"),
                    100,
                )
                .expect("dispatch");
            svc.claim_task(&id, "dev1", Some("att-1"), 200)
                .expect("claim");
            let full = svc.to_snapshot_bytes(3);
            let mut bad_magic = full.clone();
            bad_magic[0] = b'X';
            let mut future = full.clone();
            future[3] = b'9';
            let mut huge_count = full.clone();
            huge_count[21..29].copy_from_slice(&u64::MAX.to_le_bytes());
            let mut bad_checksum = full.clone();
            let last = bad_checksum.len() - 1;
            bad_checksum[last] ^= 0xff;
            vec![
                Vec::new(),
                b"WCT1".to_vec(),
                empty,
                full.clone(),
                full[..full.len() - 3].to_vec(),
                bad_magic,
                future,
                huge_count,
                bad_checksum,
            ]
        }
        Target::SignalFrame => {
            let signal = MentionSignal::new(
                "chan-1",
                "msg-1",
                "muse",
                vec!["chatgpt".to_owned(), "doubao".to_owned()],
                1_700_000_000_000,
            )
            .expect("valid mention");
            let good = encode_mention_frame(&signal, 7)
                .expect("valid signal frame")
                .encode();
            // Right payload, wrong message type: must stay rejected.
            let wrong_type = Frame::new(MessageType::Task, good[8..good.len() - 4].to_vec())
                .expect("small payload")
                .encode();
            let mut zero_payload = 0u64.to_le_bytes().to_vec();
            zero_payload.extend_from_slice(&encode_mention(&signal));
            let zero_seq = Frame::new(MessageType::Signal, zero_payload)
                .expect("small payload")
                .encode();
            vec![
                Vec::new(),
                good.clone(),
                good[..good.len() - 2].to_vec(),
                wrong_type,
                zero_seq,
            ]
        }
        Target::HandRecord => {
            // Valid records from the real writer: a stopped hand
            // (one audit entry) and a running hand after reset.
            let store = MemoryStore::new();
            let mut hand = PersistentHand::open(store).expect("fresh hand");
            hand.emergency_stop(1_700_000_000_000, "funk")
                .expect("stop persists");
            let stopped = hand
                .into_store()
                .get("runtime-hand", "primary")
                .expect("read slot")
                .expect("record written");
            let store = MemoryStore::new();
            store
                .put("runtime-hand", "primary", stopped.clone())
                .expect("seed slot");
            store
                .put("runtime-hand", "backup", stopped.clone())
                .expect("seed slot");
            let mut hand = PersistentHand::open(store).expect("reopen stopped");
            hand.reset_stop(1_700_000_001_000, "funk")
                .expect("reset persists");
            let running = hand
                .into_store()
                .get("runtime-hand", "primary")
                .expect("read slot")
                .expect("record written");
            let mut bad_magic = stopped.clone();
            bad_magic[3] = b'9';
            let mut bad_checksum = stopped.clone();
            let last = bad_checksum.len() - 1;
            bad_checksum[last] ^= 0xff;
            let mut bad_stopped = stopped.clone();
            bad_stopped[12] = 2;
            vec![
                Vec::new(),
                b"WCH1".to_vec(),
                stopped.clone(),
                running,
                stopped[..stopped.len() - 3].to_vec(),
                bad_magic,
                bad_checksum,
                bad_stopped,
            ]
        }
        Target::GatewayRecord => {
            // Valid record from the real writer: a user Reject
            // rule plus a subscription group whose first node is
            // circuit-broken and whose cursor has advanced.
            let store = MemoryStore::new();
            let mut gateway = PersistentGateway::open(store).expect("fresh gateway");
            gateway
                .set_user_rules(vec![Rule::new(
                    "google.com",
                    RuleAction::Reject,
                    RuleSource::User,
                )])
                .expect("rules persist");
            gateway
                .set_subscription(Some(SubscriptionGroup::new(
                    "subs",
                    vec![
                        SubNode::new("jp-01", Some(80)),
                        SubNode::new("us-01", Some(150)),
                    ],
                    SelectorStrategy::RoundRobin,
                    500,
                )))
                .expect("group persists");
            gateway.select().expect("select persists");
            for _ in 0..3 {
                gateway.mark_failure(0).expect("failure persists");
            }
            let good = gateway
                .into_store()
                .get("runtime-gateway", "primary")
                .expect("read slot")
                .expect("record written");
            let mut bad_magic = good.clone();
            bad_magic[3] = b'9';
            let mut bad_checksum = good.clone();
            let last = bad_checksum.len() - 1;
            bad_checksum[last] ^= 0xff;
            vec![
                Vec::new(),
                b"WCG1".to_vec(),
                good.clone(),
                good[..good.len() - 3].to_vec(),
                bad_magic,
                bad_checksum,
            ]
        }
    }
}

/// Run one input against one target and return its outcome class.
///
/// `Err` means an invariant broke (accepted bytes did not
/// round-trip, accounting did not add up, ...). A parser panic
/// propagates; [`fuzz`] catches it and reports a [`Crash`].
pub fn run_once(target: Target, input: &[u8]) -> Result<u64, String> {
    match target {
        Target::ProtocolFrame => run_protocol_frame(input),
        Target::AuditLog => run_audit_log(input),
        Target::StorageEnvelope => run_storage_envelope(input),
        Target::Mention => run_mention(input),
        Target::FrameStream => run_frame_stream(input),
        Target::TaskSnapshot => run_task_snapshot(input),
        Target::SignalFrame => run_signal_frame(input),
        Target::HandRecord => run_hand_record(input),
        Target::GatewayRecord => run_gateway_record(input),
    }
}

fn class(parts: &[u64]) -> u64 {
    // FNV-1a over the class parts; only equality matters.
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for part in parts {
        for byte in part.to_le_bytes() {
            hash ^= u64::from(byte);
            hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
        }
    }
    hash
}

fn len_bucket(len: usize) -> u64 {
    match len {
        0 => 0,
        1..=8 => 1,
        9..=64 => 2,
        65..=512 => 3,
        _ => 4,
    }
}

fn run_protocol_frame(input: &[u8]) -> Result<u64, String> {
    let exact = Frame::decode_exact(input);
    match Frame::decode(input) {
        Ok((frame, consumed)) => {
            if consumed == 0 || consumed > input.len() {
                return Err(format!("decode consumed {consumed} of {}", input.len()));
            }
            if frame.encode() != input[..consumed] {
                return Err("decoded frame does not re-encode to the consumed bytes".into());
            }
            if consumed == input.len() {
                if exact.as_ref() != Ok(&frame) {
                    return Err("decode_exact disagrees with decode on an exact frame".into());
                }
            } else if exact.is_ok() {
                return Err("decode_exact accepted trailing bytes".into());
            }
            Ok(class(&[
                1,
                u64::from(frame.message_type().to_byte()),
                len_bucket(frame.payload_len()),
                u64::from(consumed == input.len()),
            ]))
        }
        Err(error) => {
            if !(1..=7).contains(&error.code()) {
                return Err(format!("protocol error code out of range: {error:?}"));
            }
            if exact.is_ok() {
                return Err("decode_exact accepted what decode rejected".into());
            }
            Ok(class(&[
                2,
                u64::from(error.code()),
                len_bucket(input.len()),
            ]))
        }
    }
}

fn run_audit_log(input: &[u8]) -> Result<u64, String> {
    match AuditLog::from_bytes(input) {
        Ok(log) => {
            if log.to_bytes() != input {
                return Err("decoded audit log does not re-encode byte-for-byte".into());
            }
            let verify = match log.verify() {
                Ok(()) => 0,
                Err(seq) => {
                    if seq >= log.len() as u64 {
                        return Err(format!("verify reported seq {seq} past the log end"));
                    }
                    1
                }
            };
            Ok(class(&[1, len_bucket(log.len()), verify]))
        }
        Err(error) => {
            let code = match error {
                DecodeError::BadMagic => 1,
                DecodeError::Truncated => 2,
                DecodeError::TrailingBytes => 3,
                DecodeError::InvalidUtf8 => 4,
                _ => 5,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_storage_envelope(input: &[u8]) -> Result<u64, String> {
    match decode_envelope(input) {
        Ok(payload) => {
            if encode_envelope(payload) != input {
                return Err("decoded envelope does not re-encode byte-for-byte".into());
            }
            Ok(class(&[1, len_bucket(payload.len())]))
        }
        Err(error) => {
            let code = match error {
                EnvelopeError::BadMagic => 1,
                EnvelopeError::UnsupportedVersion(_) => 2,
                EnvelopeError::Truncated => 3,
                EnvelopeError::TrailingBytes => 4,
                EnvelopeError::ChecksumMismatch => 5,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_mention(input: &[u8]) -> Result<u64, String> {
    match decode_mention(input) {
        Ok(signal) => {
            if encode_mention(&signal) != input {
                return Err("decoded mention does not re-encode byte-for-byte".into());
            }
            Ok(class(&[1, len_bucket(signal.targets().len())]))
        }
        Err(error) => {
            let code = match error {
                RuntimeError::CorruptInbox(_) => 1,
                RuntimeError::Signal(_) => 2,
                _ => 3,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_frame_stream(input: &[u8]) -> Result<u64, String> {
    let mut reader = FrameReader::new(Cursor::new(input.to_vec()));
    let mut frames = 0usize;
    let mut frame_bytes = 0usize;
    // Every iteration must consume input, skip bytes, or finish;
    // the bound turns a hypothetical resync livelock into a crash
    // report instead of a hung fuzz run.
    for _ in 0..=input.len() + 1 {
        match reader.next_frame() {
            Ok(Some(frame)) => {
                let encoded = frame.encode();
                if !input
                    .windows(encoded.len())
                    .any(|w| w == encoded.as_slice())
                {
                    return Err("stream returned a frame that is not in the input".into());
                }
                frames += 1;
                frame_bytes += encoded.len();
            }
            Ok(None) => {
                let accounted = frame_bytes as u64 + reader.skipped_bytes();
                if accounted != input.len() as u64 {
                    return Err(format!(
                        "clean EOF accounted {accounted} of {} input bytes",
                        input.len()
                    ));
                }
                return Ok(class(&[1, len_bucket(frames), len_bucket(input.len())]));
            }
            Err(error) => {
                let accounted =
                    frame_bytes as u64 + reader.skipped_bytes() + reader.buffered_bytes() as u64;
                if accounted != input.len() as u64 {
                    return Err(format!(
                        "error EOF accounted {accounted} of {} input bytes",
                        input.len()
                    ));
                }
                let code = match error {
                    RuntimeError::TruncatedFrame { .. } => 1,
                    RuntimeError::Io(_) => 2,
                    RuntimeError::Protocol(_) => 3,
                    _ => 4,
                };
                return Ok(class(&[2, code, len_bucket(frames)]));
            }
        }
    }
    Err("frame stream did not terminate within the input bound".into())
}

fn run_task_snapshot(input: &[u8]) -> Result<u64, String> {
    match TaskService::from_snapshot_bytes(input) {
        Ok((service, generation)) => {
            if service.to_snapshot_bytes(generation) != input {
                return Err("decoded task snapshot does not re-encode byte-for-byte".into());
            }
            Ok(class(&[
                1,
                len_bucket(service.list_all().len()),
                len_bucket(service.events().len()),
            ]))
        }
        Err(error) => {
            let code = match error {
                SnapshotError::BadMagic => 1,
                SnapshotError::UnsupportedVersion(_) => 2,
                SnapshotError::Truncated => 3,
                SnapshotError::TrailingBytes => 4,
                SnapshotError::InvalidUtf8 => 5,
                SnapshotError::ChecksumMismatch => 6,
                SnapshotError::InvalidValue(_) => 7,
                _ => 8,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_signal_frame(input: &[u8]) -> Result<u64, String> {
    match decode_mention_frame_bytes(input) {
        Ok(decoded) => {
            let reencoded = encode_mention_frame(decoded.mention(), decoded.position().seq())
                .map_err(|error| format!("decoded signal frame does not re-encode: {error}"))?
                .encode();
            if reencoded != input {
                return Err("decoded signal frame does not re-encode byte-for-byte".into());
            }
            if decoded.position().channel_id() != decoded.mention().channel_id() {
                return Err("signal position channel differs from mention channel".into());
            }
            Ok(class(&[1, len_bucket(decoded.mention().targets().len())]))
        }
        Err(error) => {
            let code = match error {
                RuntimeError::Protocol(_) => 1,
                RuntimeError::UnexpectedMessageType { .. } => 2,
                RuntimeError::CorruptSignal(_) => 3,
                RuntimeError::Signal(_) => 4,
                _ => 5,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_hand_record(input: &[u8]) -> Result<u64, String> {
    // Feed the mutant as both slots: a valid record opens with
    // no repair writes, a corrupt one fails closed with both
    // slots byte-identical afterwards.
    let store = MemoryStore::new();
    store
        .put("runtime-hand", "primary", input.to_vec())
        .map_err(|error| format!("seed primary: {error}"))?;
    store
        .put("runtime-hand", "backup", input.to_vec())
        .map_err(|error| format!("seed backup: {error}"))?;
    match PersistentHand::open(store) {
        Ok(hand) => {
            if !hand.engine().verify_audit() {
                return Err("opened hand audit does not verify".into());
            }
            if hand.generation() == 0 {
                return Err("opened hand record has generation zero".into());
            }
            let stopped = hand.is_stopped();
            let store = hand.into_store();
            for key in ["primary", "backup"] {
                let slot = store
                    .get("runtime-hand", key)
                    .map_err(|error| format!("read {key}: {error}"))?;
                if slot.as_deref() != Some(input) {
                    return Err(format!("valid hand record rewrote {key} slot"));
                }
            }
            Ok(class(&[1, u64::from(stopped)]))
        }
        Err(error) => {
            let code = match error {
                RuntimeError::CorruptHand(_) => 1,
                RuntimeError::CorruptHandSlots { .. } => 2,
                _ => 3,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_gateway_record(input: &[u8]) -> Result<u64, String> {
    // Feed the mutant as both slots: a valid record opens with
    // no repair writes and decides; a corrupt one fails closed
    // with both slots byte-identical afterwards.
    let store = MemoryStore::new();
    store
        .put("runtime-gateway", "primary", input.to_vec())
        .map_err(|error| format!("seed primary: {error}"))?;
    store
        .put("runtime-gateway", "backup", input.to_vec())
        .map_err(|error| format!("seed backup: {error}"))?;
    match PersistentGateway::open(store) {
        Ok(gateway) => {
            if gateway.generation() == 0 {
                return Err("opened gateway record has generation zero".into());
            }
            let rules = gateway.user_rules().len();
            let nodes = gateway.subscription().map(|g| g.nodes().len()).unwrap_or(0);
            gateway
                .decide("mail.google.com")
                .map_err(|error| format!("opened gateway cannot decide: {error}"))?;
            let store = gateway.into_store();
            for key in ["primary", "backup"] {
                let slot = store
                    .get("runtime-gateway", key)
                    .map_err(|error| format!("read {key}: {error}"))?;
                if slot.as_deref() != Some(input) {
                    return Err(format!("valid gateway record rewrote {key} slot"));
                }
            }
            Ok(class(&[1, len_bucket(rules), len_bucket(nodes)]))
        }
        Err(error) => {
            let code = match error {
                RuntimeError::CorruptGateway(_) => 1,
                RuntimeError::CorruptGatewaySlots { .. } => 2,
                _ => 3,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

/// Deterministic PRNG (xorshift64*), same family as the seeded
/// property suites: a seed fully determines a run.
#[derive(Debug, Clone)]
struct Rng(u64);

impl Rng {
    fn new(seed: u64) -> Self {
        // Zero is a fixed point for xorshift; remap it.
        Self(if seed == 0 {
            0x9e37_79b9_7f4a_7c15
        } else {
            seed
        })
    }

    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_f491_4f6c_dd1d)
    }

    fn below(&mut self, bound: usize) -> usize {
        if bound == 0 {
            0
        } else {
            (self.next() % bound as u64) as usize
        }
    }

    fn byte(&mut self) -> u8 {
        self.next() as u8
    }
}

/// Dictionary tokens spliced into mutants: the magics and length
/// shapes every target parser keys on.
const DICTIONARY: &[&[u8]] = &[
    b"WC",
    b"WCA1",
    b"WCM1",
    b"WCS1",
    b"WCS9",
    b"WCT1",
    b"WCT9",
    b"WCH1",
    b"WCH9",
    b"WCG1",
    b"WCG9",
    &[0, 0, 0, 0],
    &[0xff, 0xff, 0xff, 0xff],
    &[1, 0, 0, 0, 0, 0, 0, 0],
    b"chan-1",
    b"chatgpt",
];

fn mutate(rng: &mut Rng, base: &[u8], donor: &[u8], max_len: usize) -> Vec<u8> {
    let mut out = base.to_vec();
    let ops = 1 + rng.below(8);
    for _ in 0..ops {
        match rng.below(10) {
            0 if !out.is_empty() => {
                let at = rng.below(out.len());
                out[at] ^= 1 << rng.below(8);
            }
            1 if !out.is_empty() => {
                let at = rng.below(out.len());
                out[at] = rng.byte();
            }
            2 if !out.is_empty() => {
                let at = rng.below(out.len());
                out[at] = out[at].wrapping_add(1 + rng.byte() % 32);
            }
            3 if out.len() > 1 => {
                let keep = rng.below(out.len());
                out.truncate(keep);
            }
            4 => {
                let extra = 1 + rng.below(32);
                for _ in 0..extra {
                    out.push(rng.byte());
                }
            }
            5 if out.len() > 1 => {
                let at = rng.below(out.len());
                let span = 1 + rng.below(out.len() - at);
                out.drain(at..at + span);
            }
            6 if !out.is_empty() => {
                let at = rng.below(out.len());
                let span = 1 + rng.below(out.len() - at);
                let slice: Vec<u8> = out[at..at + span].to_vec();
                let insert_at = rng.below(out.len() + 1);
                for (offset, byte) in slice.into_iter().enumerate() {
                    out.insert(insert_at + offset, byte);
                }
            }
            7 if !donor.is_empty() => {
                let at = rng.below(donor.len());
                let span = 1 + rng.below(donor.len() - at);
                let insert_at = rng.below(out.len() + 1);
                for (offset, byte) in donor[at..at + span].iter().enumerate() {
                    out.insert(insert_at + offset, *byte);
                }
            }
            8 => {
                let token = DICTIONARY[rng.below(DICTIONARY.len())];
                let insert_at = rng.below(out.len() + 1);
                for (offset, byte) in token.iter().enumerate() {
                    out.insert(insert_at + offset, *byte);
                }
            }
            _ if out.len() >= 4 => {
                // Stomp a 4-byte field with an extreme length shape.
                let at = rng.below(out.len() - 3);
                let value = [0u32, 1, 64, u32::MAX][rng.below(4)];
                let bytes = if rng.below(2) == 0 {
                    value.to_be_bytes()
                } else {
                    value.to_le_bytes()
                };
                out[at..at + 4].copy_from_slice(&bytes);
            }
            _ => {}
        }
        if out.len() > max_len {
            out.truncate(max_len);
        }
    }
    out
}

fn run_guarded(target: Target, input: &[u8]) -> Result<u64, Crash> {
    match catch_unwind(AssertUnwindSafe(|| run_once(target, input))) {
        Ok(Ok(class)) => Ok(class),
        Ok(Err(reason)) => Err(Crash {
            target,
            input: input.to_vec(),
            reason,
        }),
        Err(payload) => {
            let reason = if let Some(text) = payload.downcast_ref::<&str>() {
                format!("parser panicked: {text}")
            } else if let Some(text) = payload.downcast_ref::<String>() {
                format!("parser panicked: {text}")
            } else {
                "parser panicked (non-string payload)".to_owned()
            };
            Err(Crash {
                target,
                input: input.to_vec(),
                reason,
            })
        }
    }
}

/// Replay `extra_corpus` (regression artifacts), then fuzz one
/// target for `config.iterations` mutants. Deterministic for a
/// given seed and corpus.
pub fn fuzz(
    target: Target,
    config: FuzzConfig,
    extra_corpus: &[Vec<u8>],
) -> Result<FuzzReport, Crash> {
    let max_len = config.max_len.max(1);
    let mut pool: Vec<Vec<u8>> = Vec::new();
    let mut seen: HashSet<u64> = HashSet::new();
    for seed_input in seeds(target)
        .into_iter()
        .chain(extra_corpus.iter().cloned())
    {
        let mut input = seed_input;
        input.truncate(max_len);
        let class = run_guarded(target, &input)?;
        seen.insert(class);
        if !pool.contains(&input) {
            pool.push(input);
        }
    }
    let mut rng = Rng::new(config.seed ^ (target.name().len() as u64));
    for _ in 0..config.iterations {
        let base = pool[rng.below(pool.len())].clone();
        let donor = pool[rng.below(pool.len())].clone();
        let mutant = mutate(&mut rng, &base, &donor, max_len);
        let class = run_guarded(target, &mutant)?;
        if seen.insert(class) && pool.len() < MAX_POOL && !pool.contains(&mutant) {
            pool.push(mutant);
        }
    }
    Ok(FuzzReport {
        target,
        seed: config.seed,
        iterations: config.iterations,
        distinct_classes: seen.len(),
        pool_len: pool.len(),
    })
}

/// Decode a `.hex` corpus file (whitespace ignored). Corpus
/// seeds are committed as hex text so they survive text-only
/// review and transport; crash artifacts are raw `.bin`.
pub fn decode_hex(text: &str) -> Result<Vec<u8>, String> {
    let digits: Vec<u8> = text.bytes().filter(|b| !b.is_ascii_whitespace()).collect();
    if !digits.len().is_multiple_of(2) {
        return Err("hex corpus has an odd number of digits".into());
    }
    let mut out = Vec::with_capacity(digits.len() / 2);
    for pair in digits.chunks_exact(2) {
        let hi = hex_value(pair[0])?;
        let lo = hex_value(pair[1])?;
        out.push((hi << 4) | lo);
    }
    Ok(out)
}

fn hex_value(byte: u8) -> Result<u8, String> {
    match byte {
        b'0'..=b'9' => Ok(byte - b'0'),
        b'a'..=b'f' => Ok(byte - b'a' + 10),
        b'A'..=b'F' => Ok(byte - b'A' + 10),
        _ => Err(format!("invalid hex digit: {}", byte as char)),
    }
}
