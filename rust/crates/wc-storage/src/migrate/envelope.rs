//! Version-1 (`WCS1`) envelope codec: magic, length, FNV-1a
//! checksum and payload. The byte format is pinned; see the parent
//! module docs. Nothing here guesses at corrupt input.

use std::fmt;

/// Envelope magic; the trailing digit is the envelope version.
pub const ENVELOPE_MAGIC: &[u8; 4] = b"WCS1";
/// Bytes of envelope overhead in front of every payload.
pub const ENVELOPE_HEADER_LEN: usize = 20;

const FNV1A64_OFFSET_BASIS: u64 = 0xcbf2_9ce4_8422_2325;
const FNV1A64_PRIME: u64 = 0x0000_0100_0000_01b3;

fn checksum(header_prefix: &[u8], payload: &[u8]) -> u64 {
    let mut hash = FNV1A64_OFFSET_BASIS;
    for byte in header_prefix.iter().chain(payload.iter()) {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(FNV1A64_PRIME);
    }
    hash
}

/// Wrap a raw payload in a version-1 envelope. The payload is stored
/// byte-for-byte; [`decode_envelope`] returns it unchanged.
pub fn encode_envelope(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(ENVELOPE_HEADER_LEN + payload.len());
    out.extend_from_slice(ENVELOPE_MAGIC);
    out.extend_from_slice(&(payload.len() as u64).to_le_bytes());
    let sum = checksum(&out, payload);
    out.extend_from_slice(&sum.to_le_bytes());
    out.extend_from_slice(payload);
    out
}

/// Why [`decode_envelope`] rejected its input.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EnvelopeError {
    /// Not a `WCS<digit>` envelope at all.
    BadMagic,
    /// A `WCS<digit>` envelope of a version this build cannot read.
    /// The payload is left untouched; a newer build must read it.
    UnsupportedVersion(u8),
    /// Header or payload ends before the declared length.
    Truncated,
    /// Extra bytes after the declared payload.
    TrailingBytes,
    /// Payload (or header) does not match the stored checksum.
    ChecksumMismatch,
}

impl fmt::Display for EnvelopeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::BadMagic => f.write_str("bad storage envelope magic"),
            Self::UnsupportedVersion(v) => {
                write!(f, "unsupported storage envelope version: {v}")
            }
            Self::Truncated => f.write_str("truncated storage envelope"),
            Self::TrailingBytes => f.write_str("trailing bytes after storage envelope"),
            Self::ChecksumMismatch => f.write_str("storage envelope checksum mismatch"),
        }
    }
}

impl std::error::Error for EnvelopeError {}

/// Whether a stored value claims to be an envelope (reserved
/// prefix), regardless of whether it then validates.
pub(crate) fn has_reserved_prefix(bytes: &[u8]) -> bool {
    bytes.len() >= 4 && &bytes[..3] == b"WCS" && bytes[3].is_ascii_digit()
}

/// Strictly decode a version-1 envelope, returning the payload.
/// Bad magic, an unsupported version, truncation, trailing bytes
/// and checksum mismatch are all rejected; nothing is guessed.
pub fn decode_envelope(bytes: &[u8]) -> Result<&[u8], EnvelopeError> {
    if !has_reserved_prefix(bytes) {
        return Err(EnvelopeError::BadMagic);
    }
    if bytes[3] != b'1' {
        return Err(EnvelopeError::UnsupportedVersion(bytes[3] - b'0'));
    }
    if bytes.len() < ENVELOPE_HEADER_LEN {
        return Err(EnvelopeError::Truncated);
    }
    let declared = u64::from_le_bytes(
        bytes[4..12]
            .try_into()
            .expect("8-byte length field in a 20-byte header"),
    );
    let declared = usize::try_from(declared).map_err(|_| EnvelopeError::Truncated)?;
    let total = ENVELOPE_HEADER_LEN
        .checked_add(declared)
        .ok_or(EnvelopeError::Truncated)?;
    if bytes.len() < total {
        return Err(EnvelopeError::Truncated);
    }
    if bytes.len() > total {
        return Err(EnvelopeError::TrailingBytes);
    }
    let stored = u64::from_le_bytes(
        bytes[12..20]
            .try_into()
            .expect("8-byte checksum field in a 20-byte header"),
    );
    let payload = &bytes[ENVELOPE_HEADER_LEN..];
    if checksum(&bytes[..12], payload) != stored {
        return Err(EnvelopeError::ChecksumMismatch);
    }
    Ok(payload)
}
