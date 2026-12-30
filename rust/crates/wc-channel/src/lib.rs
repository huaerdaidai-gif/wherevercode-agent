//! wc-channel: channel realtime signaling type layer.
//!
//! Pure types + validation for the zero-quota signaling semantics:
//! [`MentionSignal`], [`WakeEvent`], [`Presence`], and the dedup key
//! ([`DedupKey`]: channel_id + message_id + seat_id) with idempotency
//! verdicts via [`DedupLedger`]. Ordering is expressed with
//! [`ChannelSequence`]/[`SequenceTracker`] (per-channel monotonic
//! sequence numbers, isolated across channels) and membership with
//! [`MemberSet`] (join/leave plus mention-target validation). These
//! are additive pure types: existing constructors and verdicts keep
//! their semantics, and no IO, network, model call, or new
//! dependency is introduced.
//!
//! All fields are private with read-only accessors; construction goes
//! through validating constructors so invalid signals cannot exist.

mod dedup;
mod error;
mod id;
mod member;
mod sequence;
mod signal;

pub use dedup::{DedupKey, DedupLedger, DedupVerdict};
pub use error::SignalError;
pub use id::MAX_ID_LEN;
pub use member::MemberSet;
pub use sequence::{ChannelSequence, SequenceTracker, MAX_TRACKED_SEQUENCES_PER_CHANNEL};
pub use signal::{
    MentionSignal, Presence, PresenceState, WakeEvent, WakeReason, MAX_MENTION_TARGETS,
};

#[cfg(test)]
mod tests;
