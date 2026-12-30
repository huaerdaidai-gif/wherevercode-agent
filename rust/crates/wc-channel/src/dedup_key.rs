//! Dedup key: the idempotency identity of one signal delivery.

use crate::error::SignalError;
use crate::id::validate_ids;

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
        validate_ids(&[
            ("channel_id", &key.channel_id),
            ("message_id", &key.message_id),
            ("seat_id", &key.seat_id),
        ])?;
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
