use std::fmt;

use crate::log::AuditLog;

/// Why a checkpoint check failed: the chain itself is broken, or it does
/// not end where the caller recorded it should (truncation / extension).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum CheckpointError {
    /// [`AuditLog::verify`] failed at this expected `seq`.
    BrokenChain(u64),
    /// Entry count differs from the recorded checkpoint.
    LengthMismatch { expected: usize, actual: usize },
    /// Head hash differs from the recorded checkpoint.
    HeadMismatch { expected: u64, actual: u64 },
}

impl AuditLog {
    /// Verify the chain and that it ends exactly at a recorded
    /// checkpoint (`expected_len`, `expected_head`). Plain
    /// [`AuditLog::verify`] cannot detect truncation: a prefix of a
    /// valid chain is itself valid. Recording `(len, head_hash)`
    /// out-of-band and checking it here detects dropped tail entries
    /// and appended forgeries alike.
    pub fn verify_checkpoint(
        &self,
        expected_len: usize,
        expected_head: u64,
    ) -> Result<(), CheckpointError> {
        self.verify().map_err(CheckpointError::BrokenChain)?;
        if self.len() != expected_len {
            return Err(CheckpointError::LengthMismatch {
                expected: expected_len,
                actual: self.len(),
            });
        }
        if self.head_hash() != expected_head {
            return Err(CheckpointError::HeadMismatch {
                expected: expected_head,
                actual: self.head_hash(),
            });
        }
        Ok(())
    }
}

impl fmt::Display for CheckpointError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::BrokenChain(seq) => write!(f, "audit chain broken at seq {seq}"),
            Self::LengthMismatch { expected, actual } => {
                write!(
                    f,
                    "audit length mismatch: expected {expected}, got {actual}"
                )
            }
            Self::HeadMismatch { expected, actual } => {
                write!(
                    f,
                    "audit head mismatch: expected {expected:#018x}, got {actual:#018x}"
                )
            }
        }
    }
}

impl std::error::Error for CheckpointError {}

#[cfg(test)]
mod tests {
    use super::CheckpointError;

    #[test]
    fn checkpoint_error_is_std_error_with_display() {
        let err: Box<dyn std::error::Error> = Box::new(CheckpointError::LengthMismatch {
            expected: 3,
            actual: 2,
        });
        assert_eq!(err.to_string(), "audit length mismatch: expected 3, got 2");
        assert_eq!(
            CheckpointError::BrokenChain(7).to_string(),
            "audit chain broken at seq 7"
        );
    }
}
