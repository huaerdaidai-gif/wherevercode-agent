//! Migration failure type shared by the envelope codec callers and
//! the namespace migration/rollback operations.

use std::fmt;

use crate::StorageError;

use super::envelope::EnvelopeError;

/// Why a migration, rollback or versioned read/write failed.
#[derive(Debug)]
pub enum MigrationError {
    /// The underlying [`crate::Store`] rejected or failed the operation.
    Storage(StorageError),
    /// A value with the reserved envelope prefix did not validate.
    /// Migration and rollback abort on this before writing anything.
    Envelope { key: String, error: EnvelopeError },
    /// A value read back after writing differs from what was
    /// written. The namespace is left mixed but readable; re-running
    /// the same operation resumes it.
    VerifyMismatch { key: String },
}

impl fmt::Display for MigrationError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Storage(e) => write!(f, "storage error during migration: {e}"),
            Self::Envelope { key, error } => {
                write!(f, "invalid envelope at key {key:?}: {error}")
            }
            Self::VerifyMismatch { key } => {
                write!(f, "read-back verification failed at key {key:?}")
            }
        }
    }
}

impl std::error::Error for MigrationError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Storage(e) => Some(e),
            Self::Envelope { error, .. } => Some(error),
            Self::VerifyMismatch { .. } => None,
        }
    }
}

impl From<StorageError> for MigrationError {
    fn from(error: StorageError) -> Self {
        Self::Storage(error)
    }
}
