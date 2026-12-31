//! Channel/runtime wiring exposed to the shells.
//!
//! This module is the first shell contract over `wc-channel` and
//! `wc-runtime`: mention dedup state lives in the handle (one
//! [`wc_channel::DedupLedger`] per [`crate::CoreHandle`], so a shell
//! session dedups re-delivered mentions exactly like the Rust side),
//! and the mention codec round-trip runs the frozen `WCM1` layout from
//! `wc-runtime` end to end. No `wc-channel`/`wc-runtime` public API is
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
}
