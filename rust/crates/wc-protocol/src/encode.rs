use crate::constants::{CRC_LEN, HEADER_LEN};
use crate::crc32::crc32;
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
