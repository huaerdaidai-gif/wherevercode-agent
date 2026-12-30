use std::fmt;

use crate::entry::AuditEntry;
use crate::log::AuditLog;

impl AuditLog {
    /// Serialize the whole log: magic `WCA1`, entry count (u64 LE),
    /// then per entry `seq`/`at`/`prev_hash`/`hash` (u64 LE each) and
    /// `actor`/`action`/`detail` as u64 LE length + UTF-8 bytes.
    /// [`AuditLog::from_bytes`] is the strict inverse.
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(b"WCA1");
        out.extend_from_slice(&(self.entries.len() as u64).to_le_bytes());
        for e in &self.entries {
            for v in [e.seq, e.at, e.prev_hash, e.hash] {
                out.extend_from_slice(&v.to_le_bytes());
            }
            for f in [&e.actor, &e.action, &e.detail] {
                out.extend_from_slice(&(f.len() as u64).to_le_bytes());
                out.extend_from_slice(f.as_bytes());
            }
        }
        out
    }

    /// Parse bytes produced by [`AuditLog::to_bytes`]. Strict: bad
    /// magic, truncation, trailing bytes, invalid UTF-8 and absurd
    /// lengths are all rejected. The parsed chain is NOT verified;
    /// call [`AuditLog::verify`] (or `verify_checkpoint`) after loading.
    pub fn from_bytes(bytes: &[u8]) -> Result<Self, DecodeError> {
        let mut cur = Cursor { bytes, pos: 0 };
        if cur.take(4)? != b"WCA1" {
            return Err(DecodeError::BadMagic);
        }
        let count = cur.u64()?;
        // Each entry needs at least 4*8 + 3*8 = 56 bytes; reject counts
        // that cannot fit before allocating.
        if count > (bytes.len() as u64) / 56 + 1 {
            return Err(DecodeError::Truncated);
        }
        let mut entries = Vec::with_capacity(count as usize);
        for _ in 0..count {
            let seq = cur.u64()?;
            let at = cur.u64()?;
            let prev_hash = cur.u64()?;
            let hash = cur.u64()?;
            let actor = cur.string()?;
            let action = cur.string()?;
            let detail = cur.string()?;
            entries.push(AuditEntry::from_parts(
                seq, at, actor, action, detail, prev_hash, hash,
            ));
        }
        if cur.pos != bytes.len() {
            return Err(DecodeError::TrailingBytes);
        }
        Ok(Self { entries })
    }
}

/// Why [`AuditLog::from_bytes`] rejected its input.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum DecodeError {
    BadMagic,
    Truncated,
    TrailingBytes,
    InvalidUtf8,
}

impl fmt::Display for DecodeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let message = match self {
            Self::BadMagic => "bad audit log magic",
            Self::Truncated => "truncated audit log",
            Self::TrailingBytes => "trailing bytes after audit log",
            Self::InvalidUtf8 => "invalid UTF-8 in audit log",
        };
        f.write_str(message)
    }
}

impl std::error::Error for DecodeError {}

struct Cursor<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl Cursor<'_> {
    fn take(&mut self, n: usize) -> Result<&[u8], DecodeError> {
        let end = self.pos.checked_add(n).ok_or(DecodeError::Truncated)?;
        let slice = self
            .bytes
            .get(self.pos..end)
            .ok_or(DecodeError::Truncated)?;
        self.pos = end;
        Ok(slice)
    }
    fn u64(&mut self) -> Result<u64, DecodeError> {
        let b = self.take(8)?;
        Ok(u64::from_le_bytes(b.try_into().expect("8 bytes")))
    }
    fn string(&mut self) -> Result<String, DecodeError> {
        let len = self.u64()?;
        let len = usize::try_from(len).map_err(|_| DecodeError::Truncated)?;
        let b = self.take(len)?;
        String::from_utf8(b.to_vec()).map_err(|_| DecodeError::InvalidUtf8)
    }
}

#[cfg(test)]
mod tests {
    use super::DecodeError;

    #[test]
    fn decode_error_is_std_error_with_display() {
        let err: Box<dyn std::error::Error> = Box::new(DecodeError::BadMagic);
        assert_eq!(err.to_string(), "bad audit log magic");
        assert_eq!(
            DecodeError::TrailingBytes.to_string(),
            "trailing bytes after audit log"
        );
    }
}
