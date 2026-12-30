//! Mention signal: one seat naming target seats in one channel message.

use std::collections::HashSet;

use crate::dedup_key::DedupKey;
use crate::error::SignalError;
use crate::id::{validate_id, validate_ids, validate_ts};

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
        validate_ids(&[
            ("channel_id", &signal.channel_id),
            ("message_id", &signal.message_id),
            ("from_seat", &signal.from_seat),
        ])?;
        validate_ts("sent_at_ms", signal.sent_at_ms)?;
        validate_targets(&signal.targets)?;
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

/// Validate a mention target list: non-empty, within
/// [`MAX_MENTION_TARGETS`], every seat a valid id, no repeats.
/// Count checks run before per-target checks, preserving the
/// constructor's original error precedence.
fn validate_targets(targets: &[String]) -> Result<(), SignalError> {
    if targets.is_empty() {
        return Err(SignalError::NoTargets);
    }
    if targets.len() > MAX_MENTION_TARGETS {
        return Err(SignalError::TooManyTargets);
    }
    let mut unique = HashSet::new();
    for target in targets {
        validate_id("target_seat", target)?;
        if !unique.insert(target.as_str()) {
            return Err(SignalError::DuplicateTarget);
        }
    }
    Ok(())
}
