use std::collections::HashSet;

use crate::dedup::DedupKey;
use crate::error::SignalError;
use crate::id::{validate_id, validate_ts};

/// Maximum number of seats a single mention may target.
pub const MAX_MENTION_TARGETS: usize = 64;

/// A mention signal: `from_seat` named `targets` in one channel message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MentionSignal {
    channel_id: String,
    message_id: String,
    from_seat: String,
    targets: Vec<String>,
    sent_at_ms: u64,
}

impl MentionSignal {
    pub fn new(
        channel_id: impl Into<String>,
        message_id: impl Into<String>,
        from_seat: impl Into<String>,
        targets: Vec<String>,
        sent_at_ms: u64,
    ) -> Result<Self, SignalError> {
        let signal = Self {
            channel_id: channel_id.into(),
            message_id: message_id.into(),
            from_seat: from_seat.into(),
            targets,
            sent_at_ms,
        };
        validate_id("channel_id", &signal.channel_id)?;
        validate_id("message_id", &signal.message_id)?;
        validate_id("from_seat", &signal.from_seat)?;
        validate_ts("sent_at_ms", signal.sent_at_ms)?;
        if signal.targets.is_empty() {
            return Err(SignalError::NoTargets);
        }
        if signal.targets.len() > MAX_MENTION_TARGETS {
            return Err(SignalError::TooManyTargets);
        }
        let mut unique = HashSet::new();
        for target in &signal.targets {
            validate_id("target_seat", target)?;
            if !unique.insert(target.as_str()) {
                return Err(SignalError::DuplicateTarget);
            }
        }
        Ok(signal)
    }

    pub fn channel_id(&self) -> &str {
        &self.channel_id
    }
    pub fn message_id(&self) -> &str {
        &self.message_id
    }
    pub fn from_seat(&self) -> &str {
        &self.from_seat
    }
    pub fn targets(&self) -> &[String] {
        &self.targets
    }
    pub fn sent_at_ms(&self) -> u64 {
        self.sent_at_ms
    }

    /// Whether this mention names `seat_id`.
    pub fn mentions(&self, seat_id: &str) -> bool {
        self.targets.iter().any(|t| t == seat_id)
    }

    /// Dedup key for delivering this mention to `seat_id`.
    pub fn dedup_key_for(&self, seat_id: &str) -> Result<DedupKey, SignalError> {
        DedupKey::new(
            self.channel_id.clone(),
            self.message_id.clone(),
            seat_id.to_owned(),
        )
    }
}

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

/// Presence state of a seat.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum PresenceState {
    Online,
    Busy,
    Away,
    Offline,
}

/// A presence heartbeat snapshot for one seat.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Presence {
    seat_id: String,
    state: PresenceState,
    heartbeat_at_ms: u64,
}

impl Presence {
    pub fn new(
        seat_id: impl Into<String>,
        state: PresenceState,
        heartbeat_at_ms: u64,
    ) -> Result<Self, SignalError> {
        let presence = Self {
            seat_id: seat_id.into(),
            state,
            heartbeat_at_ms,
        };
        validate_id("seat_id", &presence.seat_id)?;
        validate_ts("heartbeat_at_ms", presence.heartbeat_at_ms)?;
        Ok(presence)
    }

    pub fn seat_id(&self) -> &str {
        &self.seat_id
    }
    pub fn state(&self) -> PresenceState {
        self.state
    }
    pub fn heartbeat_at_ms(&self) -> u64 {
        self.heartbeat_at_ms
    }

    /// Whether the heartbeat is stale at `now_ms` given `ttl_ms`.
    /// A heartbeat from the future (clock skew) counts as fresh.
    pub fn is_stale(&self, now_ms: u64, ttl_ms: u64) -> bool {
        now_ms.saturating_sub(self.heartbeat_at_ms) > ttl_ms
    }

    /// Effective state at `now_ms`: a stale heartbeat reads as offline
    /// regardless of the last reported state.
    pub fn effective_state(&self, now_ms: u64, ttl_ms: u64) -> PresenceState {
        if self.is_stale(now_ms, ttl_ms) {
            PresenceState::Offline
        } else {
            self.state
        }
    }
}
