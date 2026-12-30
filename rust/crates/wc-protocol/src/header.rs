//! The fixed 8-byte frame header: magic, version, message type and
//! big-endian payload length. Parsing validates in wire order —
//! completeness, magic, version, message type, then the payload
//! limit — so a header alone is enough to reject an oversized
//! declared length before any body bytes are read or allocated.

use crate::constants::{CRC_LEN, HEADER_LEN, MAGIC, MAX_PAYLOAD, VERSION};
use crate::error::Error;
use crate::message_type::MessageType;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Header {
    pub(crate) message_type: MessageType,
    pub(crate) payload_len: usize,
}

impl Header {
    /// Append the header for `message_type`/`payload_len` to `out`.
    /// The caller guarantees `payload_len <= MAX_PAYLOAD` (enforced
    /// by `Frame`'s private fields), so the length always fits `u32`.
    pub(crate) fn write(out: &mut Vec<u8>, message_type: MessageType, payload_len: usize) {
        debug_assert!(payload_len <= MAX_PAYLOAD);
        out.extend_from_slice(&MAGIC);
        out.push(VERSION);
        out.push(message_type.to_byte());
        out.extend_from_slice(&(payload_len as u32).to_be_bytes());
    }

    /// Parse and validate the header at the front of `buf`.
    ///
    /// A declared length above `MAX_PAYLOAD` is rejected as
    /// [`Error::PayloadTooLarge`] from the header alone, even when
    /// no payload bytes have arrived yet; only a declared length
    /// within the limit can yield [`Error::Incomplete`] later, once
    /// the caller compares the buffer against [`Header::total_len`].
    pub(crate) fn parse(buf: &[u8]) -> Result<Self, Error> {
        if buf.len() < HEADER_LEN {
            return Err(Error::Incomplete {
                needed: HEADER_LEN,
                have: buf.len(),
            });
        }
        let magic = [buf[0], buf[1]];
        if magic != MAGIC {
            return Err(Error::BadMagic(magic));
        }
        if buf[2] != VERSION {
            return Err(Error::UnsupportedVersion(buf[2]));
        }
        let message_type = MessageType::from_byte(buf[3])?;
        let payload_len = u32::from_be_bytes([buf[4], buf[5], buf[6], buf[7]]) as usize;
        if payload_len > MAX_PAYLOAD {
            return Err(Error::PayloadTooLarge(payload_len));
        }
        Ok(Self {
            message_type,
            payload_len,
        })
    }

    /// Total encoded frame size for this header: header + payload + CRC.
    /// Cannot overflow: `parse` caps `payload_len` at `MAX_PAYLOAD`.
    pub(crate) fn total_len(&self) -> usize {
        HEADER_LEN + self.payload_len + CRC_LEN
    }
}
