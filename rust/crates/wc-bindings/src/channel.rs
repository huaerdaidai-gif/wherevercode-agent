//! Channel signaling surface exposed across the FFI boundary.
//!
//! Delegates to `wc-channel`, the single source of truth for mention
//! validation, dedup idempotency and per-channel sequence ordering;
//! this module only maps wire values and errors. Dedup/sequence state
//! lives on the [`CoreHandle`] session: distinct handles are fully
//! independent, and closing a handle ends its channel session. The
//! session state is explicitly bounded (see
//! [`MAX_DEDUP_KEYS_PER_HANDLE`] and
//! [`MAX_SEQUENCE_CHANNELS_PER_HANDLE`]): a long-lived handle can
//! never grow without limit under a stream of fresh message or
//! channel ids, and overflow fails closed instead of evicting
//! recorded state. Validation failures map to
//! [`BindingError::InvalidArgument`] without echoing untrusted input
//! back across the boundary.
//!
//! Additionally, the frozen `WCM1` mention codec from `wc-runtime`
//! crosses via `mention_codec_roundtrip` returning a
//! [`MentionReceipt`], and the signal-frame pair
//! (`encode_signal_frame`/`consume_signal_frame`) carries a mention
//! plus its per-channel sequence position over the `wc-runtime`
//! wire frame, consumed against the same bounded per-handle
//! sequence state and the handle dedup ledger. No
//! `wc-channel`/`wc-runtime` public API is changed; validation and
//! verdicts stay in those crates. The Android shell calls this
//! surface from `CoreHandleSmoke`.
//!
//! SPDX-License-Identifier: Apache-2.0

use std::collections::HashSet;

use wc_channel::{
    ChannelSequence, DedupKey, DedupLedger, DedupVerdict as CoreDedupVerdict, MentionSignal,
    SequenceTracker,
};

use crate::error::BindingError;
use crate::handle::{with_active, CoreHandle};

/// Owned copy of a mention after a `WCM1` encode/decode round-trip
/// through `wc-runtime`, plus the encoded size so shells can log the
/// wire cost without re-encoding.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MentionReceipt {
    pub channel_id: String,
    pub message_id: String,
    pub from_seat: String,
    pub targets: Vec<String>,
    pub sent_at_ms: u64,
    pub encoded_len: u64,
}

/// Validate a mention with `wc-channel`, encode it with the
/// `wc-runtime` `WCM1` codec, decode it back, and return the decoded
/// fields. Any validation or codec failure maps to
/// [`BindingError::InvalidArgument`] without echoing untrusted input.
pub(crate) fn mention_codec_roundtrip(
    channel_id: String,
    message_id: String,
    from_seat: String,
    targets: Vec<String>,
    sent_at_ms: u64,
) -> Result<MentionReceipt, BindingError> {
    let mention =
        wc_channel::MentionSignal::new(channel_id, message_id, from_seat, targets, sent_at_ms)
            .map_err(|_| BindingError::InvalidArgument)?;
    let encoded = wc_runtime::encode_mention(&mention);
    let decoded =
        wc_runtime::decode_mention(&encoded).map_err(|_| BindingError::InvalidArgument)?;
    if decoded != mention {
        return Err(BindingError::InvalidArgument);
    }
    Ok(MentionReceipt {
        channel_id: decoded.channel_id().to_owned(),
        message_id: decoded.message_id().to_owned(),
        from_seat: decoded.from_seat().to_owned(),
        targets: decoded.targets().to_vec(),
        sent_at_ms: decoded.sent_at_ms(),
        encoded_len: encoded.len() as u64,
    })
}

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

/// Maximum dedup keys retained for one [`CoreHandle`] session.
///
/// Each key is three ids of at most 128 bytes (`wc-channel`
/// `MAX_ID_LEN`), so the ledger stays within a few MiB no matter
/// how many fresh message ids arrive. Once the cap is reached,
/// offering a new key fails closed with
/// [`BindingError::InvalidArgument`] and records nothing; keys
/// already recorded still report `Duplicate`, so overflow never
/// re-opens a replay window the way eviction would.
pub(crate) const MAX_DEDUP_KEYS_PER_HANDLE: usize = 8192;

/// Maximum distinct channels whose sequence state one
/// [`CoreHandle`] session tracks.
///
/// Per-channel state is itself bounded (`wc-channel` retains at
/// most 1024 accepted sequence numbers per channel), so capping
/// the channel count bounds total sequence memory. Observing a
/// sequence for a new channel beyond the cap fails closed with
/// [`BindingError::InvalidArgument`]; channels already tracked
/// keep working, so one abusive sender minting channel ids
/// cannot wedge established channels.
pub(crate) const MAX_SEQUENCE_CHANNELS_PER_HANDLE: usize = 256;

/// Per-handle channel session state (pure, no IO).
#[derive(Debug, Default)]
pub(crate) struct ChannelState {
    dedup: DedupLedger,
    sequences: SequenceTracker,
    /// Channels with accepted sequence state, mirroring the
    /// tracker's key set so the channel-count cap can be checked
    /// before delegating. Bounded by
    /// [`MAX_SEQUENCE_CHANNELS_PER_HANDLE`].
    sequence_channels: HashSet<String>,
}

impl ChannelState {
    pub(crate) fn new() -> Self {
        Self::default()
    }

    /// Offer one delivery key to this handle's single dedup
    /// ledger, shared by every dedup entry point
    /// (`channel_dedup_offer`, `offer_mention` and
    /// `consume_signal_frame`) so a delivery recorded through
    /// any of them is a duplicate through all of them.
    /// Bounded and fail closed: a recorded key always reports
    /// `false` (even at the cap, so replays stay dropped),
    /// while a new key at the cap is rejected with
    /// [`BindingError::InvalidArgument`] and not recorded
    /// instead of growing the ledger or evicting a recorded
    /// key.
    pub(crate) fn offer_dedup(&mut self, key: DedupKey) -> Result<bool, BindingError> {
        if self.dedup.contains(&key) {
            return Ok(false);
        }
        if self.dedup.len() >= MAX_DEDUP_KEYS_PER_HANDLE {
            return Err(BindingError::InvalidArgument);
        }
        Ok(matches!(self.dedup.offer(key), CoreDedupVerdict::Fresh))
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
            let mention =
                match MentionSignal::new(channel_id, message_id, from_seat, targets, sent_at_ms) {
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
    /// (channel_id, message_id, seat_id) triple is offered. The
    /// ledger retains at most `MAX_DEDUP_KEYS_PER_HANDLE` keys;
    /// a new key beyond the cap fails closed with
    /// [`BindingError::InvalidArgument`] (recorded keys still
    /// report `Duplicate`).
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
            Ok(if state.offer_dedup(key)? {
                ChannelDedupVerdict::Fresh
            } else {
                ChannelDedupVerdict::Duplicate
            })
        })?
    }

    /// Observe one per-channel sequence number. Accepted numbers
    /// must strictly increase within the channel (gaps allowed);
    /// duplicates and out-of-order replays are rejected and never
    /// advance the tracker. Returns the channel's last accepted
    /// sequence after this observation. At most
    /// `MAX_SEQUENCE_CHANNELS_PER_HANDLE` distinct channels are
    /// tracked per handle; a new channel beyond the cap fails
    /// closed with [`BindingError::InvalidArgument`].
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
            // Bounded channel count, fail closed: a new channel
            // beyond the cap is rejected before the tracker can
            // allocate per-channel state for it. Tracked channels
            // are unaffected.
            if !state.sequence_channels.contains(&channel_id)
                && state.sequence_channels.len() >= MAX_SEQUENCE_CHANNELS_PER_HANDLE
            {
                return Err(BindingError::InvalidArgument);
            }
            if let Err(err) = state.sequences.observe(&position) {
                return invalid(err);
            }
            state.sequence_channels.insert(channel_id.clone());
            Ok(state.sequences.last_seq(&channel_id).unwrap_or(seq))
        })?
    }
}

/// Owned copy of one consumed signal frame: the decoded mention
/// fields, its per-channel sequence position, and whether this
/// handle's dedup ledger saw the delivery for the first time.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SignalFrameReceipt {
    pub channel_id: String,
    pub message_id: String,
    pub from_seat: String,
    pub targets: Vec<String>,
    pub sent_at_ms: u64,
    pub seq: u64,
    pub fresh: bool,
}

/// Largest signal frame this boundary accepts, in bytes. A valid
/// frame is bounded by the mention id/target caps; anything larger
/// is rejected before decoding so untrusted input cannot force
/// unbounded work. (64 targets and 3 ids, each at most
/// `MAX_ID_LEN` bytes plus a length prefix, plus frame overhead,
/// stays well under this cap.)
pub(crate) const MAX_SIGNAL_FRAME_BYTES: usize = 16 * 1024;

/// Encode one mention plus its per-channel sequence position as a
/// `wc-runtime` signal frame (the exact bytes
/// [`consume_signal_frame`] accepts). `seq` must be non-zero and
/// every mention field must validate; failures map to
/// [`BindingError::InvalidArgument`] without echoing input.
pub(crate) fn encode_signal_frame(
    channel_id: String,
    message_id: String,
    from_seat: String,
    targets: Vec<String>,
    sent_at_ms: u64,
    seq: u64,
) -> Result<Vec<u8>, BindingError> {
    let mention =
        wc_channel::MentionSignal::new(channel_id, message_id, from_seat, targets, sent_at_ms)
            .map_err(|_| BindingError::InvalidArgument)?;
    let frame = wc_runtime::encode_mention_frame(&mention, seq)
        .map_err(|_| BindingError::InvalidArgument)?;
    Ok(frame.encode())
}

/// Strictly decode one signal frame and consume it against the
/// handle's sequence tracker and dedup ledger, in that order:
///
/// - Corrupt, truncated, oversized or trailing-byte frames, a
///   wrong message type, a zero sequence, and any mention the
///   channel layer rejects are [`BindingError::InvalidArgument`];
///   nothing is partially consumed.
/// - A duplicate or out-of-order sequence for the channel is
///   rejected the same way (gaps are allowed, per
///   `wc_channel::SequenceTracker`); a rejected frame never
///   advances the tracker.
/// - Only then is the mention offered to the dedup ledger for
///   `consumer_seat`: `fresh` is `true` for the first delivery of
///   this (channel, message, seat) triple and `false` for a
///   re-delivery the shell must drop.
pub(crate) fn consume_signal_frame(
    frame_bytes: &[u8],
    consumer_seat: String,
    state: &mut ChannelState,
) -> Result<SignalFrameReceipt, BindingError> {
    if frame_bytes.len() > MAX_SIGNAL_FRAME_BYTES {
        return Err(BindingError::InvalidArgument);
    }
    let decoded = wc_runtime::decode_mention_frame_bytes(frame_bytes)
        .map_err(|_| BindingError::InvalidArgument)?;
    let (mention, position) = decoded.into_parts();
    // Validate the consumer seat before mutating any state, so a
    // rejected call consumes neither sequence nor dedup slot.
    let key = mention
        .dedup_key_for(&consumer_seat)
        .map_err(|_| BindingError::InvalidArgument)?;
    // Bounded state, fail closed before mutating anything: a new
    // channel beyond the per-handle channel cap, or a new dedup
    // key beyond the per-handle dedup cap, is rejected without
    // consuming the sequence position (recorded keys/channels
    // keep working, so replays stay dropped).
    if !state.sequence_channels.contains(mention.channel_id())
        && state.sequence_channels.len() >= MAX_SEQUENCE_CHANNELS_PER_HANDLE
    {
        return Err(BindingError::InvalidArgument);
    }
    if !state.dedup.contains(&key) && state.dedup.len() >= MAX_DEDUP_KEYS_PER_HANDLE {
        return Err(BindingError::InvalidArgument);
    }
    state
        .sequences
        .observe(&position)
        .map_err(|_| BindingError::InvalidArgument)?;
    state
        .sequence_channels
        .insert(mention.channel_id().to_owned());
    // Same single ledger as `channel_dedup_offer` /
    // `offer_mention`: a delivery already recorded through
    // either API is not fresh here. The cap was checked
    // above before the sequence position was consumed, so
    // this offer cannot fail closed after mutating state.
    let fresh = state.offer_dedup(key)?;
    Ok(SignalFrameReceipt {
        channel_id: mention.channel_id().to_owned(),
        message_id: mention.message_id().to_owned(),
        from_seat: mention.from_seat().to_owned(),
        targets: mention.targets().to_vec(),
        sent_at_ms: mention.sent_at_ms(),
        seq: position.seq(),
        fresh,
    })
}

#[cfg(test)]
mod mention_codec_tests {
    use super::*;

    #[test]
    fn mention_roundtrip_returns_decoded_fields() {
        let receipt = mention_codec_roundtrip(
            "chan-1".to_owned(),
            "msg-1".to_owned(),
            "muse".to_owned(),
            vec!["muse2".to_owned()],
            1_700_000_000_000,
        )
        .expect("valid mention");
        assert_eq!(receipt.channel_id, "chan-1");
        assert_eq!(receipt.targets, vec!["muse2".to_owned()]);
        assert!(receipt.encoded_len > 4);
    }

    #[test]
    fn mention_roundtrip_rejects_invalid_input() {
        assert_eq!(
            mention_codec_roundtrip(
                String::new(),
                "msg-1".to_owned(),
                "muse".to_owned(),
                vec!["muse2".to_owned()],
                1,
            ),
            Err(BindingError::InvalidArgument)
        );
        assert_eq!(
            mention_codec_roundtrip(
                "chan-1".to_owned(),
                "msg-1".to_owned(),
                "muse".to_owned(),
                Vec::new(),
                1,
            ),
            Err(BindingError::InvalidArgument)
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_handle() -> CoreHandle {
        CoreHandle::new().expect("handle id available")
    }

    #[test]
    fn mention_verdict_names_target_and_builds_dedup_key() {
        let handle = make_handle();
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
        let handle = make_handle();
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
        let handle = make_handle();
        let offer =
            |h: &CoreHandle| h.channel_dedup_offer("chan-1".into(), "msg-1".into(), "muse4".into());
        assert_eq!(offer(&handle), Ok(ChannelDedupVerdict::Fresh));
        assert_eq!(offer(&handle), Ok(ChannelDedupVerdict::Duplicate));
        // A distinct handle is an independent session.
        assert_eq!(offer(&make_handle()), Ok(ChannelDedupVerdict::Fresh));
    }

    #[test]
    fn sequence_observe_enforces_monotonic_per_channel() {
        let handle = make_handle();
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
    fn dedup_cap_fails_closed_across_channels_without_evicting() {
        let handle = make_handle();
        // Fill the ledger to the cap with fresh keys spread
        // across many channels (cross-channel abuse shape).
        for i in 0..MAX_DEDUP_KEYS_PER_HANDLE {
            assert_eq!(
                handle.channel_dedup_offer(
                    format!("chan-{}", i % 64),
                    format!("msg-{i}"),
                    "muse4".into(),
                ),
                Ok(ChannelDedupVerdict::Fresh),
                "offer {i} below the cap must be fresh"
            );
        }
        // A new key at the cap fails closed and is not recorded:
        // retrying it fails the same way instead of reporting a
        // verdict, and the ledger does not grow.
        for _ in 0..2 {
            assert_eq!(
                handle.channel_dedup_offer(
                    "chan-new".into(),
                    "msg-overflow".into(),
                    "muse4".into(),
                ),
                Err(BindingError::InvalidArgument)
            );
        }
        assert_eq!(
            handle.channel.lock().expect("channel lock").dedup.len(),
            MAX_DEDUP_KEYS_PER_HANDLE
        );
        // Recorded keys were not evicted to make room: replaying
        // the oldest key still reports Duplicate, so overflow
        // never re-opens a replay window.
        assert_eq!(
            handle.channel_dedup_offer("chan-0".into(), "msg-0".into(), "muse4".into()),
            Ok(ChannelDedupVerdict::Duplicate)
        );
        // A distinct handle has its own bounded ledger.
        assert_eq!(
            make_handle().channel_dedup_offer(
                "chan-new".into(),
                "msg-overflow".into(),
                "muse4".into(),
            ),
            Ok(ChannelDedupVerdict::Fresh)
        );
    }

    #[test]
    fn sequence_channel_cap_fails_closed_for_new_channels_only() {
        let handle = make_handle();
        // Track the maximum number of distinct channels.
        for i in 0..MAX_SEQUENCE_CHANNELS_PER_HANDLE {
            assert_eq!(
                handle.channel_sequence_observe(format!("chan-{i}"), 1),
                Ok(1),
                "channel {i} below the cap must be tracked"
            );
        }
        // A new channel beyond the cap fails closed and stays
        // untracked on retry.
        for _ in 0..2 {
            assert_eq!(
                handle.channel_sequence_observe("chan-overflow".into(), 1),
                Err(BindingError::InvalidArgument)
            );
        }
        assert_eq!(
            handle
                .channel
                .lock()
                .expect("channel lock")
                .sequence_channels
                .len(),
            MAX_SEQUENCE_CHANNELS_PER_HANDLE
        );
        // Established channels keep advancing and still reject
        // replays; the cap only blocks minting new channels.
        assert_eq!(handle.channel_sequence_observe("chan-0".into(), 2), Ok(2));
        assert_eq!(
            handle.channel_sequence_observe("chan-0".into(), 2),
            Err(BindingError::InvalidArgument)
        );
        // A distinct handle tracks its own channels.
        assert_eq!(
            make_handle().channel_sequence_observe("chan-overflow".into(), 1),
            Ok(1)
        );
    }

    #[test]
    fn channel_calls_fail_closed_after_close() {
        let handle = make_handle();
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

#[cfg(test)]
mod signal_frame_tests {
    use super::*;

    fn frame(seq: u64, message_id: &str) -> Vec<u8> {
        encode_signal_frame(
            "chan-1".to_owned(),
            message_id.to_owned(),
            "muse".to_owned(),
            vec!["muse2".to_owned()],
            1_700_000_000_000,
            seq,
        )
        .expect("valid frame")
    }

    #[test]
    fn signal_frame_consume_fresh_then_replay_and_reorder_rejected() {
        let mut sequences = ChannelState::new();
        let first = consume_signal_frame(
            &frame(1, "msg-1"),
            "muse2".to_owned(),
            &mut sequences,
        )
        .expect("first frame");
        assert!(first.fresh);
        assert_eq!(first.seq, 1);
        assert_eq!(first.channel_id, "chan-1");
        // Exact replay: duplicate sequence, rejected, no state advance.
        assert_eq!(
            consume_signal_frame(
                &frame(1, "msg-1"),
                "muse2".to_owned(),
                &mut sequences
            ),
            Err(BindingError::InvalidArgument)
        );
        // Gap is allowed; same message at a new position is a dedup
        // re-delivery, not fresh.
        let redelivered = consume_signal_frame(
            &frame(5, "msg-1"),
            "muse2".to_owned(),
            &mut sequences,
        )
        .expect("gap frame");
        assert!(!redelivered.fresh);
        assert_eq!(redelivered.seq, 5);
        // Going backwards is out of order and rejected.
        assert_eq!(
            consume_signal_frame(
                &frame(3, "msg-2"),
                "muse2".to_owned(),
                &mut sequences
            ),
            Err(BindingError::InvalidArgument)
        );
        // The rejected frame did not poison the tracker.
        let next = consume_signal_frame(
            &frame(6, "msg-2"),
            "muse2".to_owned(),
            &mut sequences,
        )
        .expect("in-order frame");
        assert!(next.fresh);
    }

    #[test]
    fn signal_frame_rejects_corrupt_truncated_oversized_and_zero_seq() {
        let mut sequences = ChannelState::new();
        let good = frame(1, "msg-1");
        let mut corrupt = good.clone();
        let last = corrupt.len() - 1;
        corrupt[last] ^= 0xff;
        for bad in [
            corrupt,
            good[..good.len() / 2].to_vec(),
            [good.clone(), vec![0u8]].concat(),
            vec![0u8; MAX_SIGNAL_FRAME_BYTES + 1],
            Vec::new(),
        ] {
            assert_eq!(
                consume_signal_frame(&bad, "muse2".to_owned(), &mut sequences),
                Err(BindingError::InvalidArgument)
            );
        }
        // Zero sequence and invalid ids never encode.
        assert_eq!(
            encode_signal_frame(
                "chan-1".to_owned(),
                "msg-1".to_owned(),
                "muse".to_owned(),
                vec!["muse2".to_owned()],
                1,
                0,
            ),
            Err(BindingError::InvalidArgument)
        );
        assert_eq!(
            encode_signal_frame(
                String::new(),
                "msg-1".to_owned(),
                "muse".to_owned(),
                vec!["muse2".to_owned()],
                1,
                1,
            ),
            Err(BindingError::InvalidArgument)
        );
        // Nothing above consumed state: seq 1 is still fresh.
        let first = consume_signal_frame(&good, "muse2".to_owned(), &mut sequences)
            .expect("good frame after rejects");
        assert!(first.fresh);
    }
}
