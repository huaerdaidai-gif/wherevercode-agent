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

mod dedup_key;
mod dedup_ledger;
mod error;
mod id;
mod member;
mod mention;
mod presence;
mod sequence_position;
mod sequence_tracker;
mod wake;

pub use dedup_key::DedupKey;
pub use dedup_ledger::{DedupLedger, DedupVerdict};
pub use error::SignalError;
pub use id::MAX_ID_LEN;
pub use member::MemberSet;
pub use mention::{MentionSignal, MAX_MENTION_TARGETS};
pub use presence::{Presence, PresenceState};
pub use sequence_position::ChannelSequence;
pub use sequence_tracker::{SequenceTracker, MAX_TRACKED_SEQUENCES_PER_CHANNEL};
pub use wake::{WakeEvent, WakeReason};

#[cfg(test)]
mod tests;
