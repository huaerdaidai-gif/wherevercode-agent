//! Wake event: one seat being woken, with its dedup key.

use crate::dedup_key::DedupKey;
use crate::error::SignalError;
use crate::id::{validate_id, validate_ts};
use crate::mention::MentionSignal;

/// Why a seat is being woken.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum WakeReason {
    /// Named in a mention.
    Mention,
    /// A task was assigned to the seat.
    TaskAssigned,
    /// Rework was requested on the seat's task.
    ReworkRequested,
    /// An approval card blocks the seat's task.
    ApprovalBlocked,
}

/// A wake event for one seat. Carries its own dedup key so a re-delivered
/// wake cannot start duplicate work.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WakeEvent {
    seat_id: String,
    reason: WakeReason,
    dedup_key: DedupKey,
    issued_at_ms: u64,
}

impl WakeEvent {
    pub fn new(
        seat_id: impl Into<String>,
        reason: WakeReason,
        dedup_key: DedupKey,
        issued_at_ms: u64,
    ) -> Result<Self, SignalError> {
        let event = Self {
            seat_id: seat_id.into(),
            reason,
            dedup_key,
            issued_at_ms,
        };
        validate_id("seat_id", &event.seat_id)?;
        validate_ts("issued_at_ms", event.issued_at_ms)?;
        // The wake must be addressed to the seat its dedup key names,
        // otherwise idempotency would be tracked against the wrong seat.
        if event.dedup_key.seat_id() != event.seat_id {
            // Restore the original public error variant for this
            // constructor: a dedup key naming another seat is an
            // invalid dedup_key.seat_id, not a mention-target failure
            // (that variant belongs to `from_mention`).
            return Err(SignalError::IdInvalidChars("dedup_key.seat_id"));
        }
        Ok(event)
    }

    /// Build a wake directly from a mention naming this seat.
    ///
    /// Rejected with [`SignalError::NotMentionTarget`] when `seat_id` is
    /// not in the mention's target list, so a mention can never wake a
    /// seat it did not name.
    pub fn from_mention(
        mention: &MentionSignal,
        seat_id: &str,
        issued_at_ms: u64,
    ) -> Result<Self, SignalError> {
        if !mention.mentions(seat_id) {
            return Err(SignalError::NotMentionTarget);
        }
        Self::new(
            seat_id.to_owned(),
            WakeReason::Mention,
            mention.dedup_key_for(seat_id)?,
            issued_at_ms,
        )
    }

    pub fn seat_id(&self) -> &str {
        &self.seat_id
    }
    pub fn reason(&self) -> WakeReason {
        self.reason
    }
    pub fn dedup_key(&self) -> &DedupKey {
        &self.dedup_key
    }
    pub fn issued_at_ms(&self) -> u64 {
        self.issued_at_ms
    }
}
