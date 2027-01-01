use crate::constants::{CRC_LEN, HEADER_LEN, MAX_PAYLOAD};
use crate::decode;
use crate::encode;
use crate::error::Error;
use crate::message_type::MessageType;

#[derive(Debug, Clone, PartialEq, Eq)]
/// A protocol frame. Fields are private so the only construction paths
/// (`Frame::new` and `Frame::decode`) both enforce `MAX_PAYLOAD`; there is
/// no public way to build a frame whose payload exceeds the limit.
pub struct Frame {
    message_type: MessageType,
    payload: Vec<u8>,
}

impl Frame {
    pub fn new(message_type: MessageType, payload: Vec<u8>) -> Result<Self, Error> {
        if payload.len() > MAX_PAYLOAD {
            return Err(Error::PayloadTooLarge(payload.len()));
        }
        Ok(Self {
            message_type,
            payload,
        })
    }

    pub fn message_type(&self) -> MessageType {
        self.message_type
    }

    pub fn payload(&self) -> &[u8] {
        &self.payload
    }

    pub fn payload_len(&self) -> usize {
        self.payload.len()
    }

    /// Total encoded size: header + payload + CRC.
    pub fn encoded_len(&self) -> usize {
        HEADER_LEN + self.payload.len() + CRC_LEN
    }

    pub fn encode(&self) -> Vec<u8> {
        // Invariant from the private fields: payload.len() <= MAX_PAYLOAD.
        encode::encode(self.message_type, &self.payload)
    }

    /// Decode one frame from the front of `buf`.
    /// Returns the frame and bytes consumed, so stream callers can
    /// keep any trailing bytes for the next frame.
    pub fn decode(buf: &[u8]) -> Result<(Self, usize), Error> {
        let (message_type, payload, consumed) = decode::decode(buf)?;
        Ok((
            Self {
                message_type,
                payload,
            },
            consumed,
        ))
    }

    /// Decode a buffer that must contain exactly one frame and nothing
    /// else. Surplus bytes after a complete frame are rejected as
    /// [`Error::TrailingBytes`] — never `BadMagic`, even when the
    /// surplus happens to start with a valid magic (a second frame):
    /// the first frame was well-formed, the buffer was not exact.
    /// Callers wanting stream behaviour use [`Frame::decode`].
    ///
    /// Validation order is fixed: length, magic, version, type,
    /// payload limit, completeness, CRC, then exactness.
    pub fn decode_exact(buf: &[u8]) -> Result<Self, Error> {
        let (frame, consumed) = Self::decode(buf)?;
        if consumed != buf.len() {
            return Err(Error::TrailingBytes {
                extra: buf.len() - consumed,
            });
        }
        Ok(frame)
    }
}
