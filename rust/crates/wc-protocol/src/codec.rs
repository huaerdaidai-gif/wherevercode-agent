use crate::constants::{CRC_LEN, HEADER_LEN, MAGIC, MAX_PAYLOAD, VERSION};
use crate::crc32::crc32;
use crate::error::Error;
use crate::message_type::MessageType;

/// Encode one frame. The caller (`Frame`) guarantees
/// `payload.len() <= MAX_PAYLOAD` via its private fields.
pub(crate) fn encode(message_type: MessageType, payload: &[u8]) -> Vec<u8> {
    debug_assert!(payload.len() <= MAX_PAYLOAD);
    let mut out = Vec::with_capacity(HEADER_LEN + payload.len() + CRC_LEN);
    out.extend_from_slice(&MAGIC);
    out.push(VERSION);
    out.push(message_type as u8);
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(payload);
    let crc = crc32(&out);
    out.extend_from_slice(&crc.to_be_bytes());
    out
}

/// Decode one frame from the front of `buf`, returning its message
/// type, payload and bytes consumed so stream callers can keep any
/// trailing bytes for the next frame.
pub(crate) fn decode(buf: &[u8]) -> Result<(MessageType, Vec<u8>, usize), Error> {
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
    let len = u32::from_be_bytes([buf[4], buf[5], buf[6], buf[7]]) as usize;
    if len > MAX_PAYLOAD {
        return Err(Error::PayloadTooLarge(len));
    }
    let total = HEADER_LEN + len + CRC_LEN;
    if buf.len() < total {
        return Err(Error::Incomplete {
            needed: total,
            have: buf.len(),
        });
    }
    let expected = u32::from_be_bytes([
        buf[HEADER_LEN + len],
        buf[HEADER_LEN + len + 1],
        buf[HEADER_LEN + len + 2],
        buf[HEADER_LEN + len + 3],
    ]);
    let actual = crc32(&buf[..HEADER_LEN + len]);
    if actual != expected {
        return Err(Error::CrcMismatch { expected, actual });
    }
    Ok((
        message_type,
        buf[HEADER_LEN..HEADER_LEN + len].to_vec(),
        total,
    ))
}
