//! Channel signaling over the wire protocol: a mention plus its
//! per-channel sequence position, carried in one
//! [`MessageType::Signal`] frame.
//!
//! Payload layout (frozen): `seq` (u64 LE, never zero) followed by
//! the `WCM1` mention record ([`crate::encode_mention`]). The
//! sequence is scoped to the mention's own channel, so the decoded
//! [`ChannelSequence`] is built from the mention's `channel_id` —
//! a payload cannot claim a position in a different channel than
//! the mention it carries. This is the channel↔protocol wiring
//! the pure crates deliberately leave to the runtime: receivers
//! feed [`MentionFrame::position`] to a
//! [`wc_channel::SequenceTracker`] and the mention to a
//! [`crate::ChannelInbox`], so a replayed frame is rejected by
//! sequence and a re-delivered mention is a dedup duplicate even
//! across restarts. No transport is chosen here; frames travel
//! over [`crate::FrameReader`] / [`crate::FrameWriter`] streams
//! the caller already connected.

use wc_channel::{ChannelSequence, MentionSignal};
use wc_protocol::{Frame, MessageType};

use crate::{decode_mention, encode_mention, RuntimeError};

/// One decoded signaling frame: the mention and its position in
/// the mention's channel order. Fields are private; the only
/// construction path is [`decode_mention_frame`], so the position
/// channel always matches the mention channel.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MentionFrame {
    mention: MentionSignal,
    position: ChannelSequence,
}

impl MentionFrame {
    pub fn mention(&self) -> &MentionSignal {
        &self.mention
    }

    pub fn position(&self) -> &ChannelSequence {
        &self.position
    }

    pub fn into_parts(self) -> (MentionSignal, ChannelSequence) {
        (self.mention, self.position)
    }
}

/// Encode a mention and its channel sequence number as one
/// [`MessageType::Signal`] frame. `seq` must be non-zero
/// ([`wc_channel::SignalError::ZeroSequence`] otherwise, wrapped
/// in [`RuntimeError::Signal`]); the mention itself was already
/// validated at construction.
pub fn encode_mention_frame(mention: &MentionSignal, seq: u64) -> Result<Frame, RuntimeError> {
    // Validate the position before encoding so an unusable frame
    // is never produced.
    ChannelSequence::new(mention.channel_id(), seq)?;
    let mut payload = Vec::with_capacity(8 + 64);
    payload.extend_from_slice(&seq.to_le_bytes());
    payload.extend_from_slice(&encode_mention(mention));
    Ok(Frame::new(MessageType::Signal, payload)?)
}

/// Strict inverse of [`encode_mention_frame`]. A frame of any
/// other message type is [`RuntimeError::UnexpectedMessageType`]
/// (never reinterpreted), a payload shorter than the sequence
/// prefix or holding a malformed `WCM1` record is
/// [`RuntimeError::CorruptSignal`], and a zero sequence or a
/// mention the channel layer rejects is [`RuntimeError::Signal`].
/// Nothing is partially built.
pub fn decode_mention_frame(frame: &Frame) -> Result<MentionFrame, RuntimeError> {
    if frame.message_type() != MessageType::Signal {
        return Err(RuntimeError::UnexpectedMessageType {
            got: frame.message_type(),
        });
    }
    let payload = frame.payload();
    let (seq_bytes, record) = payload
        .split_at_checked(8)
        .ok_or(RuntimeError::CorruptSignal(
            "signal payload shorter than sequence prefix",
        ))?;
    let seq = u64::from_le_bytes(seq_bytes.try_into().expect("8 bytes"));
    let mention = decode_mention(record).map_err(|error| match error {
        RuntimeError::CorruptInbox(why) => RuntimeError::CorruptSignal(why),
        other => other,
    })?;
    let position = ChannelSequence::new(mention.channel_id(), seq)?;
    Ok(MentionFrame { mention, position })
}

/// Decode a buffer that must hold exactly one signaling frame:
/// [`Frame::decode_exact`] (trailing bytes, bad CRC, unknown
/// type/version all rejected as [`RuntimeError::Protocol`]) then
/// [`decode_mention_frame`]. Stream callers use
/// [`crate::FrameReader`] plus [`decode_mention_frame`] instead.
pub fn decode_mention_frame_bytes(bytes: &[u8]) -> Result<MentionFrame, RuntimeError> {
    let frame = Frame::decode_exact(bytes)?;
    decode_mention_frame(&frame)
}
