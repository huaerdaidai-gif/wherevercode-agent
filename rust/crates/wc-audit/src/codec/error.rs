//! Decode error type for the audit log binary format.
//!
//! Kept separate from the wire-format code in the parent module so the
//! public error surface is small and easy to review.

use std::fmt;

/// Why [`crate::AuditLog::from_bytes`] rejected its input.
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
