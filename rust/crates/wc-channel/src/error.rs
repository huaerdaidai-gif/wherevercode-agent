use std::fmt;

use crate::{MAX_ID_LEN, MAX_MENTION_TARGETS};

/// Validation failures for signaling types.
///
/// `#[non_exhaustive]`: new validation failures may be added without a
/// breaking change, so downstream matches must carry a wildcard arm.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub enum SignalError {
    /// An identifier field was empty.
    EmptyId(&'static str),
    /// An identifier field exceeded [`MAX_ID_LEN`].
    IdTooLong(&'static str),
    /// An identifier contained whitespace or control characters.
    IdInvalidChars(&'static str),
    /// A mention named no target seats.
    NoTargets,
    /// A mention named more than [`MAX_MENTION_TARGETS`] target seats.
    TooManyTargets,
    /// A mention named the same target seat twice.
    DuplicateTarget,
    /// A timestamp was zero (unset) where a real instant is required.
    ZeroTimestamp(&'static str),
    /// A wake was requested for a seat the mention does not name.
    NotMentionTarget,
    /// A channel sequence number was zero (unset).
    ZeroSequence,
    /// The same sequence number was observed twice in one channel.
    DuplicateSequence { channel_id: String, seq: u64 },
    /// A sequence number went backwards within one channel.
    SequenceOutOfOrder {
        channel_id: String,
        last: u64,
        got: u64,
    },
    /// A member set was constructed naming the same seat twice.
    DuplicateMember(String),
    /// A seat tried to join a member set it already belongs to.
    AlreadyMember(String),
    /// A seat tried to leave a member set it does not belong to.
    NotMember(String),
    /// A mention targets a seat outside the current member set.
    TargetNotMember(String),
}

impl fmt::Display for SignalError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            SignalError::EmptyId(field) => write!(f, "{field} must not be empty"),
            SignalError::IdTooLong(field) => {
                write!(f, "{field} exceeds {MAX_ID_LEN} bytes")
            }
            SignalError::IdInvalidChars(field) => {
                write!(f, "{field} contains whitespace/control characters")
            }
            SignalError::NoTargets => write!(f, "mention must name at least one target"),
            SignalError::TooManyTargets => {
                write!(f, "mention exceeds {MAX_MENTION_TARGETS} targets")
            }
            SignalError::DuplicateTarget => write!(f, "mention repeats a target seat"),
            SignalError::ZeroTimestamp(field) => write!(f, "{field} must not be zero"),
            SignalError::NotMentionTarget => {
                write!(f, "seat is not a target of this mention")
            }
            SignalError::ZeroSequence => write!(f, "sequence must not be zero"),
            SignalError::DuplicateSequence { channel_id, seq } => {
                write!(f, "duplicate sequence {seq} in channel {channel_id}")
            }
            SignalError::SequenceOutOfOrder {
                channel_id,
                last,
                got,
            } => write!(
                f,
                "sequence {got} is out of order in channel {channel_id} (last {last})"
            ),
            SignalError::DuplicateMember(seat) => {
                write!(f, "member set repeats seat {seat}")
            }
            SignalError::AlreadyMember(seat) => {
                write!(f, "seat {seat} is already a member")
            }
            SignalError::NotMember(seat) => {
                write!(f, "seat {seat} is not a member")
            }
            SignalError::TargetNotMember(seat) => {
                write!(f, "mention target {seat} is not a channel member")
            }
        }
    }
}

impl std::error::Error for SignalError {}
