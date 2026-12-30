use std::fmt;
use std::io;

use wc_audit::DecodeError;
use wc_channel::SignalError;
use wc_gateway::validation::ValidationError;
use wc_hand::HandError;
use wc_storage::StorageError;
use wc_task_server::SnapshotError;

/// Failures of the real-IO runtime layer.
#[derive(Debug)]
pub enum RuntimeError {
    /// Underlying stream IO failed. Buffered partial frame bytes are
    /// kept, so the caller may retry `next_frame`.
    Io(io::Error),
    /// A protocol error that resync could not recover from within
    /// the buffered bytes (currently only surfaced for a truncated
    /// frame at EOF via [`RuntimeError::TruncatedFrame`]).
    Protocol(wc_protocol::Error),
    /// The durable store failed.
    Storage(StorageError),
    /// Stored audit bytes did not parse.
    AuditDecode(DecodeError),
    /// Stored audit bytes parsed but the hash chain broke at `seq`.
    AuditVerify { seq: u64 },
    /// Both audit slots are present but neither parses and
    /// verifies. Nothing was overwritten.
    CorruptAudit { primary: String, backup: String },
    /// Stored inbox bytes did not parse. Nothing was overwritten.
    CorruptInbox(&'static str),
    /// Both inbox slots are present but neither is usable, or
    /// both hold different ledgers at the same generation
    /// (diverged writers). Nothing was overwritten.
    CorruptInboxSlots { primary: String, backup: String },
    /// The inbox generation counter reached `u64::MAX`; the
    /// offer was not persisted and memory is unchanged.
    InboxGenerationExhausted,
    /// A previous offer's slot write failed ambiguously, so disk
    /// may be ahead of this instance's memory. Fresh offers are
    /// refused until the inbox is reopened, instead of
    /// overwriting the possibly-recovered state.
    InboxPoisoned,
    /// The single stored task-ledger snapshot did not parse.
    /// Nothing was overwritten.
    TaskSnapshot(SnapshotError),
    /// Both task-ledger slots are present but neither is usable,
    /// or both hold different ledgers at the same generation
    /// (diverged writers). Nothing was overwritten.
    CorruptTaskLedger { primary: String, backup: String },
    /// The task-ledger generation counter reached `u64::MAX`;
    /// the mutation was not persisted and memory is unchanged.
    TaskLedgerGenerationExhausted,
    /// A previous mutation's slot write failed ambiguously, so
    /// disk may be ahead of this instance's memory. Further
    /// mutations are refused until the ledger is reopened,
    /// instead of overwriting the possibly-recovered state.
    TaskLedgerPoisoned,
    /// The dedup ledger already holds the maximum number of keys;
    /// a new key was refused before persisting, so memory and
    /// disk are unchanged and the stored ledger still reopens.
    InboxFull { limit: usize },
    /// A decoded mention failed channel validation.
    Signal(SignalError),
    /// EOF arrived in the middle of a frame.
    TruncatedFrame { needed: usize, have: usize },
    /// A frame handed to a typed payload decoder carries a
    /// different message type than that decoder's contract. The
    /// payload is never reinterpreted under another type.
    UnexpectedMessageType { got: wc_protocol::MessageType },
    /// A `Signal` frame payload did not parse (short sequence
    /// prefix, malformed `WCM1` record, trailing bytes).
    CorruptSignal(&'static str),
    /// A hand-engine operation failed (validation, gate audit,
    /// executor, or timeout). Durability failures surface as
    /// [`RuntimeError::Storage`] / generation / poison variants
    /// instead, never disguised as a hand error.
    Hand(HandError),
    /// The single stored hand record did not parse or verify.
    /// Nothing was overwritten; starting fresh over it could
    /// resurrect a stopped hand as running.
    CorruptHand(&'static str),
    /// Both hand slots are present but neither is usable, both
    /// hold different records at the same generation, or the
    /// higher generation's audit does not extend the older
    /// slot's (diverged writers). Nothing was overwritten.
    CorruptHandSlots { primary: String, backup: String },
    /// The hand generation counter reached `u64::MAX`; the
    /// operation was not persisted and, for `submit`, the
    /// executor was never called.
    HandGenerationExhausted,
    /// A previous hand operation's slot write failed
    /// ambiguously, so disk may hold a record this instance did
    /// not confirm. `submit` / `reset_stop` are refused until
    /// the hand is reopened; `emergency_stop` still latches.
    HandPoisoned,
    /// A gateway configuration failed validation (rules, group,
    /// persisted caps). Nothing was written.
    Gateway(ValidationError),
    /// The single stored gateway record did not parse or
    /// validate. Nothing was overwritten; starting fresh over
    /// it could silently drop every user rule.
    CorruptGateway(&'static str),
    /// Both gateway slots are present but neither is usable, or
    /// both hold different records at the same generation
    /// (diverged writers). Nothing was overwritten.
    CorruptGatewaySlots { primary: String, backup: String },
    /// The gateway generation counter reached `u64::MAX`; the
    /// mutation was not persisted and memory is unchanged.
    GatewayGenerationExhausted,
    /// A previous gateway mutation's slot write failed
    /// ambiguously, so disk may hold a record this instance did
    /// not confirm. Deciding and mutating are refused until
    /// the gateway is reopened.
    GatewayPoisoned,
    /// An executor-host job or capacity failed validation
    /// (key/payload bounds, zero capacity). Nothing was written.
    HostInvalid(&'static str),
    /// The executor host already holds the maximum number of
    /// pending jobs (or retained records); the submit was
    /// refused before persisting, so memory and disk are
    /// unchanged. This is the host's backpressure signal.
    HostQueueFull { limit: usize },
    /// An idempotency key was re-delivered with a different
    /// payload than the recorded job. Nothing was written and
    /// the original job stands.
    HostConflict,
    /// The single stored executor-host ledger did not parse.
    /// Nothing was overwritten; starting fresh over it could
    /// re-execute finished jobs.
    CorruptHost(&'static str),
    /// Both executor-host slots are present but neither is
    /// usable, or both hold different ledgers at the same
    /// generation (diverged writers). Nothing was overwritten.
    CorruptHostSlots { primary: String, backup: String },
    /// The executor-host generation counter reached `u64::MAX`;
    /// the mutation was not persisted and memory is unchanged.
    HostGenerationExhausted,
    /// A previous executor-host slot write failed ambiguously,
    /// so disk may hold a ledger this instance did not confirm.
    /// Mutations are refused until the host is reopened.
    HostPoisoned,
}

impl fmt::Display for RuntimeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Io(e) => write!(f, "io error: {e}"),
            Self::Protocol(e) => write!(f, "protocol error: {e}"),
            Self::Storage(e) => write!(f, "storage error: {e}"),
            Self::AuditDecode(e) => write!(f, "audit decode error: {e}"),
            Self::AuditVerify { seq } => write!(f, "audit chain broken at seq {seq}"),
            Self::CorruptAudit { primary, backup } => {
                write!(
                    f,
                    "audit corrupt in both slots (primary: {primary}; backup: {backup})"
                )
            }
            Self::CorruptInbox(why) => write!(f, "corrupt inbox: {why}"),
            Self::CorruptInboxSlots { primary, backup } => {
                write!(
                    f,
                    "inbox corrupt in both slots (primary: {primary}; backup: {backup})"
                )
            }
            Self::InboxGenerationExhausted => f.write_str("inbox generation exhausted"),
            Self::InboxPoisoned => {
                f.write_str("inbox instance is poisoned by a partial write; reopen before offering")
            }
            Self::TaskSnapshot(e) => write!(f, "task ledger snapshot error: {e}"),
            Self::CorruptTaskLedger { primary, backup } => {
                write!(
                    f,
                    "task ledger corrupt in both slots (primary: {primary}; backup: {backup})"
                )
            }
            Self::TaskLedgerGenerationExhausted => f.write_str("task ledger generation exhausted"),
            Self::TaskLedgerPoisoned => f.write_str(
                "task ledger instance is poisoned by a partial write; reopen before mutating",
            ),
            Self::InboxFull { limit } => {
                write!(f, "dedup ledger full at {limit} keys; new key refused")
            }
            Self::Signal(e) => write!(f, "signal error: {e}"),
            Self::TruncatedFrame { needed, have } => {
                write!(
                    f,
                    "truncated frame at EOF: need {needed} bytes, have {have}"
                )
            }
            Self::UnexpectedMessageType { got } => {
                write!(f, "unexpected message type {got:?} for signal frame")
            }
            Self::CorruptSignal(why) => write!(f, "corrupt signal frame: {why}"),
            Self::Hand(e) => write!(f, "hand error: {e}"),
            Self::CorruptHand(why) => write!(f, "corrupt hand record: {why}"),
            Self::CorruptHandSlots { primary, backup } => {
                write!(
                    f,
                    "hand record corrupt in both slots (primary: {primary}; backup: {backup})"
                )
            }
            Self::HandGenerationExhausted => f.write_str("hand generation exhausted"),
            Self::HandPoisoned => f.write_str(
                "hand instance is poisoned by a partial write; reopen before submitting",
            ),
            Self::Gateway(e) => write!(f, "gateway validation error: {e}"),
            Self::CorruptGateway(why) => write!(f, "corrupt gateway record: {why}"),
            Self::CorruptGatewaySlots { primary, backup } => {
                write!(
                    f,
                    "gateway record corrupt in both slots (primary: {primary}; backup: {backup})"
                )
            }
            Self::GatewayGenerationExhausted => f.write_str("gateway generation exhausted"),
            Self::GatewayPoisoned => f.write_str(
                "gateway instance is poisoned by a partial write; reopen before deciding",
            ),
            Self::HostInvalid(why) => write!(f, "invalid executor host input: {why}"),
            Self::HostQueueFull { limit } => {
                write!(f, "executor host queue full at {limit}; submit refused")
            }
            Self::HostConflict => {
                f.write_str("idempotency key re-delivered with a different payload")
            }
            Self::CorruptHost(why) => write!(f, "corrupt executor host ledger: {why}"),
            Self::CorruptHostSlots { primary, backup } => {
                write!(
                    f,
                    "executor host ledger corrupt in both slots (primary: {primary}; backup: {backup})"
                )
            }
            Self::HostGenerationExhausted => f.write_str("executor host generation exhausted"),
            Self::HostPoisoned => f.write_str(
                "executor host instance is poisoned by a partial write; reopen before submitting",
            ),
        }
    }
}

impl std::error::Error for RuntimeError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Io(e) => Some(e),
            Self::Protocol(e) => Some(e),
            Self::Storage(e) => Some(e),
            Self::AuditDecode(e) => Some(e),
            Self::Signal(e) => Some(e),
            Self::TaskSnapshot(e) => Some(e),
            Self::Hand(e) => Some(e),
            Self::Gateway(e) => Some(e),
            _ => None,
        }
    }
}

impl From<io::Error> for RuntimeError {
    fn from(e: io::Error) -> Self {
        Self::Io(e)
    }
}

impl From<StorageError> for RuntimeError {
    fn from(e: StorageError) -> Self {
        Self::Storage(e)
    }
}

impl From<wc_protocol::Error> for RuntimeError {
    fn from(e: wc_protocol::Error) -> Self {
        Self::Protocol(e)
    }
}

impl From<HandError> for RuntimeError {
    fn from(e: HandError) -> Self {
        Self::Hand(e)
    }
}

impl From<SignalError> for RuntimeError {
    fn from(e: SignalError) -> Self {
        Self::Signal(e)
    }
}

impl From<ValidationError> for RuntimeError {
    fn from(e: ValidationError) -> Self {
        Self::Gateway(e)
    }
}
