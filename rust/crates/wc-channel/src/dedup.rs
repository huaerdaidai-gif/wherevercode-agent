use std::collections::HashSet;

use crate::error::SignalError;
use crate::id::validate_id;

/// Dedup / idempotency key: one signal delivery to one seat for one
/// message in one channel. Re-delivering the same key is a no-op.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct DedupKey {
    channel_id: String,
    message_id: String,
    seat_id: String,
}

impl DedupKey {
    pub fn new(
        channel_id: impl Into<String>,
        message_id: impl Into<String>,
        seat_id: impl Into<String>,
    ) -> Result<Self, SignalError> {
        let key = Self {
            channel_id: channel_id.into(),
            message_id: message_id.into(),
            seat_id: seat_id.into(),
        };
        validate_id("channel_id", &key.channel_id)?;
        validate_id("message_id", &key.message_id)?;
        validate_id("seat_id", &key.seat_id)?;
        Ok(key)
    }

    pub fn channel_id(&self) -> &str {
        &self.channel_id
    }
    pub fn message_id(&self) -> &str {
        &self.message_id
    }
    pub fn seat_id(&self) -> &str {
        &self.seat_id
    }
}

/// Outcome of offering a [`DedupKey`] to a [`DedupLedger`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DedupVerdict {
    /// First sighting: process the signal.
    Fresh,
    /// Already seen: drop it, processing again would double-fire.
    Duplicate,
}

/// In-memory idempotency ledger over [`DedupKey`]s. Pure state, no IO;
/// persistence/transport belong to the caller.
#[derive(Debug, Default)]
pub struct DedupLedger {
    seen: HashSet<DedupKey>,
}

impl DedupLedger {
    pub fn new() -> Self {
        Self::default()
    }

    /// Record `key`; [`DedupVerdict::Fresh`] only the first time.
    pub fn offer(&mut self, key: DedupKey) -> DedupVerdict {
        if self.seen.insert(key) {
            DedupVerdict::Fresh
        } else {
            DedupVerdict::Duplicate
        }
    }

    /// Whether `key` was already offered, without recording it.
    pub fn contains(&self, key: &DedupKey) -> bool {
        self.seen.contains(key)
    }

    pub fn len(&self) -> usize {
        self.seen.len()
    }

    pub fn is_empty(&self) -> bool {
        self.seen.is_empty()
    }
}
