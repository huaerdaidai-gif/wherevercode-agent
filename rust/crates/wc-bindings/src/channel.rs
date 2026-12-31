//! Channel signaling surface exposed across the FFI boundary.
//!
//! Delegates to `wc-channel`, the single source of truth for mention
//! validation, dedup idempotency and per-channel sequence ordering;
//! this module only maps wire values and errors. Dedup/sequence state
//! lives on the [`CoreHandle`] session: distinct handles are fully
//! independent, and closing a handle ends its channel session.
//! Validation failures map to [`BindingError::InvalidArgument`]
//! without echoing untrusted input back across the boundary.
//!
//! SPDX-License-Identifier: Apache-2.0

use wc_channel::{
    ChannelSequence, DedupKey, DedupLedger, DedupVerdict as CoreDedupVerdict, MentionSignal,
    SequenceTracker,
};

use crate::error::BindingError;
use crate::handle::{with_active, CoreHandle};

/// Outcome of offering one channel delivery to the dedup ledger.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ChannelDedupVerdict {
    /// First sighting: process the signal.
    Fresh,
    /// Already seen: drop it, processing again would double-fire.
    Duplicate,
}

/// Verdict for one validated mention signal.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ChannelMentionVerdict {
    /// Whether the mention names the queried seat.
    pub mentions_seat: bool,
    /// Stable dedup key for delivering this mention to that seat,
    /// formatted `channel_id:message_id:seat_id` (ids are validated
    /// to contain no whitespace/control characters by `wc-channel`).
    pub dedup_key: String,
}

/// Per-handle channel session state (pure, no IO).
#[derive(Debug, Default)]
pub(crate) struct ChannelState {
    dedup: DedupLedger,
    sequences: SequenceTracker,
}

impl ChannelState {
    pub(crate) fn new() -> Self {
        Self::default()
    }
}

fn invalid<T>(_: impl std::fmt::Debug) -> Result<T, BindingError> {
    Err(BindingError::InvalidArgument)
}

#[uniffi::export]
impl CoreHandle {
    /// Validate one mention signal against the `wc-channel` rules
    /// (id shape, non-empty bounded duplicate-free targets, non-zero
    /// timestamp) and report whether it names `seat_id`, plus the
    /// dedup key for that seat. Stateless: nothing is recorded, so
    /// the shell still offers the key via
    /// [`CoreHandle::channel_dedup_offer`] before acting on it.
    pub fn channel_mention_verdict(
        &self,
        channel_id: String,
        message_id: String,
        from_seat: String,
        targets: Vec<String>,
        sent_at_ms: u64,
        seat_id: String,
    ) -> Result<ChannelMentionVerdict, BindingError> {
        with_active(self, || {
            let mention = match MentionSignal::new(
                channel_id,
                message_id,
                from_seat,
                targets,
                sent_at_ms,
            ) {
                Ok(mention) => mention,
                Err(err) => return invalid(err),
            };
            let key = match mention.dedup_key_for(&seat_id) {
                Ok(key) => key,
                Err(err) => return invalid(err),
            };
            Ok(ChannelMentionVerdict {
                mentions_seat: mention.mentions(&seat_id),
                dedup_key: format!(
                    "{}:{}:{}",
                    key.channel_id(),
                    key.message_id(),
                    key.seat_id()
                ),
            })
        })?
    }

    /// Offer one channel delivery to this handle's dedup ledger:
    /// `Fresh` only the first time the same
    /// (channel_id, message_id, seat_id) triple is offered.
    pub fn channel_dedup_offer(
        &self,
        channel_id: String,
        message_id: String,
        seat_id: String,
    ) -> Result<ChannelDedupVerdict, BindingError> {
        with_active(self, || {
            let key = match DedupKey::new(channel_id, message_id, seat_id) {
                Ok(key) => key,
                Err(err) => return invalid(err),
            };
            let mut state = self
                .channel
                .lock()
                .map_err(|_| BindingError::InvalidHandle)?;
            Ok(match state.dedup.offer(key) {
                CoreDedupVerdict::Fresh => ChannelDedupVerdict::Fresh,
                CoreDedupVerdict::Duplicate => ChannelDedupVerdict::Duplicate,
            })
        })?
    }

    /// Observe one per-channel sequence number. Accepted numbers
    /// must strictly increase within the channel (gaps allowed);
    /// duplicates and out-of-order replays are rejected and never
    /// advance the tracker. Returns the channel's last accepted
    /// sequence after this observation.
    pub fn channel_sequence_observe(
        &self,
        channel_id: String,
        seq: u64,
    ) -> Result<u64, BindingError> {
        with_active(self, || {
            let position = match ChannelSequence::new(channel_id.clone(), seq) {
                Ok(position) => position,
                Err(err) => return invalid(err),
            };
            let mut state = self
                .channel
                .lock()
                .map_err(|_| BindingError::InvalidHandle)?;
            if let Err(err) = state.sequences.observe(&position) {
                return invalid(err);
            }
            Ok(state.sequences.last_seq(&channel_id).unwrap_or(seq))
        })?
    }
}


#[cfg(test)]
mod tests {
    use super::*;

    fn handle() -> CoreHandle {
        CoreHandle::new().expect("handle id available")
    }

    #[test]
    fn mention_verdict_names_target_and_builds_dedup_key() {
        let handle = handle();
        let verdict = handle
            .channel_mention_verdict(
                "chan-1".into(),
                "msg-1".into(),
                "muse".into(),
                vec!["muse4".into(), "muse1".into()],
                1_700_000_000_000,
                "muse4".into(),
            )
            .expect("valid mention");
        assert!(verdict.mentions_seat);
        assert_eq!(verdict.dedup_key, "chan-1:msg-1:muse4");
        let other = handle
            .channel_mention_verdict(
                "chan-1".into(),
                "msg-1".into(),
                "muse".into(),
                vec!["muse4".into()],
                1_700_000_000_000,
                "muse2".into(),
            )
            .expect("valid mention");
        assert!(!other.mentions_seat);
    }

    #[test]
    fn mention_verdict_rejects_invalid_signals() {
        let handle = handle();
        for targets in [Vec::new(), vec!["muse4".into(), "muse4".into()]] {
            assert_eq!(
                handle.channel_mention_verdict(
                    "chan-1".into(),
                    "msg-1".into(),
                    "muse".into(),
                    targets,
                    1,
                    "muse4".into(),
                ),
                Err(BindingError::InvalidArgument)
            );
        }
        assert_eq!(
            handle.channel_mention_verdict(
                "bad chan".into(),
                "msg-1".into(),
                "muse".into(),
                vec!["muse4".into()],
                1,
                "muse4".into(),
            ),
            Err(BindingError::InvalidArgument)
        );
    }

    #[test]
    fn dedup_offer_is_fresh_once_then_duplicate() {
        let handle = handle();
        let offer = |h: &CoreHandle| {
            h.channel_dedup_offer("chan-1".into(), "msg-1".into(), "muse4".into())
        };
        assert_eq!(offer(&handle), Ok(ChannelDedupVerdict::Fresh));
        assert_eq!(offer(&handle), Ok(ChannelDedupVerdict::Duplicate));
        // A distinct handle is an independent session.
        assert_eq!(offer(&handle()), Ok(ChannelDedupVerdict::Fresh));
    }

    #[test]
    fn sequence_observe_enforces_monotonic_per_channel() {
        let handle = handle();
        assert_eq!(handle.channel_sequence_observe("chan-1".into(), 1), Ok(1));
        assert_eq!(handle.channel_sequence_observe("chan-1".into(), 3), Ok(3));
        // Duplicate and out-of-order replays fail closed.
        assert_eq!(
            handle.channel_sequence_observe("chan-1".into(), 3),
            Err(BindingError::InvalidArgument)
        );
        assert_eq!(
            handle.channel_sequence_observe("chan-1".into(), 2),
            Err(BindingError::InvalidArgument)
        );
        // Rejected observations never advance the tracker; other
        // channels are isolated; zero is invalid.
        assert_eq!(handle.channel_sequence_observe("chan-1".into(), 4), Ok(4));
        assert_eq!(handle.channel_sequence_observe("chan-2".into(), 1), Ok(1));
        assert_eq!(
            handle.channel_sequence_observe("chan-1".into(), 0),
            Err(BindingError::InvalidArgument)
        );
    }

    #[test]
    fn channel_calls_fail_closed_after_close() {
        let handle = handle();
        handle.close().expect("first close");
        assert_eq!(
            handle.channel_dedup_offer("chan-1".into(), "msg-1".into(), "muse4".into()),
            Err(BindingError::HandleClosed)
        );
        assert_eq!(
            handle.channel_sequence_observe("chan-1".into(), 1),
            Err(BindingError::HandleClosed)
        );
    }
}
