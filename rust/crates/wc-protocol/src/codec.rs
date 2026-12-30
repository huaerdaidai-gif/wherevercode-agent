use crate::constants::{CRC_LEN, HEADER_LEN};
use crate::crc32::crc32;
use crate::error::Error;
use crate::header::Header;
use crate::message_type::MessageType;

/// Encode one frame. The caller (`Frame`) guarantees
/// `payload.len() <= MAX_PAYLOAD` via its private fields.
pub(crate) fn encode(message_type: MessageType, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(HEADER_LEN + payload.len() + CRC_LEN);
    Header::write(&mut out, message_type, payload.len());
    out.extend_from_slice(payload);
    let crc = crc32(&out);
    out.extend_from_slice(&crc.to_be_bytes());
    out
}

/// Decode one frame from the front of `buf`, returning its message
/// type, payload and bytes consumed so stream callers can keep any
/// trailing bytes for the next frame.
pub(crate) fn decode(buf: &[u8]) -> Result<(MessageType, Vec<u8>, usize), Error> {
    let header = Header::parse(buf)?;
    let len = header.payload_len;
    let total = header.total_len();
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
        header.message_type,
        buf[HEADER_LEN..HEADER_LEN + len].to_vec(),
        total,
    ))
}
