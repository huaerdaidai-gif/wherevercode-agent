//! Channel/runtime wiring exposed to the shells.
//!
//! This module is the first shell contract over `wc-channel` and
//! `wc-runtime`: mention dedup state lives in the handle (one
//! [`wc_channel::DedupLedger`] per [`crate::CoreHandle`], so a shell
//! session dedups re-delivered mentions exactly like the Rust side),
//! the mention codec round-trip runs the frozen `WCM1` layout from
//! `wc-runtime` end to end, and the signal-frame pair below carries
//! a mention plus its per-channel sequence position over the
//! `wc-runtime` wire frame. No `wc-channel`/`wc-runtime` public API is
//! changed; validation and verdicts stay in those crates and this
//! module only maps values across the FFI boundary. The Android
//! shell calls this surface from `CoreHandleSmoke`.
//!
//! SPDX-License-Identifier: Apache-2.0

use crate::error::BindingError;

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
    sequences: &mut wc_channel::SequenceTracker,
    dedup: &mut wc_channel::DedupLedger,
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
    sequences
        .observe(&position)
        .map_err(|_| BindingError::InvalidArgument)?;
    let fresh = matches!(dedup.offer(key), wc_channel::DedupVerdict::Fresh);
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
mod tests {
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
        let mut sequences = wc_channel::SequenceTracker::new();
        let mut dedup = wc_channel::DedupLedger::new();
        let first = consume_signal_frame(
            &frame(1, "msg-1"),
            "muse2".to_owned(),
            &mut sequences,
            &mut dedup,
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
                &mut sequences,
                &mut dedup
            ),
            Err(BindingError::InvalidArgument)
        );
        // Gap is allowed; same message at a new position is a dedup
        // re-delivery, not fresh.
        let redelivered = consume_signal_frame(
            &frame(5, "msg-1"),
            "muse2".to_owned(),
            &mut sequences,
            &mut dedup,
        )
        .expect("gap frame");
        assert!(!redelivered.fresh);
        assert_eq!(redelivered.seq, 5);
        // Going backwards is out of order and rejected.
        assert_eq!(
            consume_signal_frame(
                &frame(3, "msg-2"),
                "muse2".to_owned(),
                &mut sequences,
                &mut dedup
            ),
            Err(BindingError::InvalidArgument)
        );
        // The rejected frame did not poison the tracker.
        let next = consume_signal_frame(
            &frame(6, "msg-2"),
            "muse2".to_owned(),
            &mut sequences,
            &mut dedup,
        )
        .expect("in-order frame");
        assert!(next.fresh);
    }

    #[test]
    fn signal_frame_rejects_corrupt_truncated_oversized_and_zero_seq() {
        let mut sequences = wc_channel::SequenceTracker::new();
        let mut dedup = wc_channel::DedupLedger::new();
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
                consume_signal_frame(&bad, "muse2".to_owned(), &mut sequences, &mut dedup),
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
        let first = consume_signal_frame(&good, "muse2".to_owned(), &mut sequences, &mut dedup)
            .expect("good frame after rejects");
        assert!(first.fresh);
    }
}
