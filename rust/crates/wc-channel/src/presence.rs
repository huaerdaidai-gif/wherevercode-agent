//! Presence: a seat's heartbeat snapshot and staleness verdict.

use crate::error::SignalError;
use crate::id::{validate_id, validate_ts};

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
