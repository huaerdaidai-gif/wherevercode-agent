//! Structured error types exported across the FFI boundary.
//!
//! SPDX-License-Identifier: Apache-2.0

use std::fmt;

/// Stable error categories exposed to both mobile clients.
///
/// Numeric values are part of the cross-language contract; append new values
/// rather than renumbering existing ones.
#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum BindingErrorCode {
    Ok = 0,
    InvalidArgument = 1,
    InvalidTaskState = 2,
    InvalidHandle = 3,
    HandleClosed = 4,
    AlreadyClosed = 5,
    HandleIdExhausted = 6,
    InvalidTransition = 7,
    StorageUnavailable = 8,
    RuntimeUnavailable = 9,
}

impl BindingErrorCode {
    /// Every code, in wire order (Rust-side completeness helper, not
    /// exported across the FFI boundary). `Ok` is included: it is a wire
    /// value shells may receive from non-FFI paths, but it deliberately
    /// has no [`BindingError`] counterpart, because a successful FFI call
    /// returns its value instead of an error.
    pub const ALL: [Self; 10] = [
        Self::Ok,
        Self::InvalidArgument,
        Self::InvalidTaskState,
        Self::InvalidHandle,
        Self::HandleClosed,
        Self::AlreadyClosed,
        Self::HandleIdExhausted,
        Self::InvalidTransition,
        Self::StorageUnavailable,
        Self::RuntimeUnavailable,
    ];

    /// Convert a stable wire code back to an enum.
    ///
    /// An unknown code (including negative values and codes appended by a
    /// newer core than the shell was built against) maps to
    /// [`BindingError::InvalidArgument`]. That mapping is lossy by design:
    /// shells must treat it as "unrecognised code", not as proof the
    /// original failure was an argument error.
    pub fn from_i32(value: i32) -> Result<Self, BindingError> {
        match value {
            0 => Ok(Self::Ok),
            1 => Ok(Self::InvalidArgument),
            2 => Ok(Self::InvalidTaskState),
            3 => Ok(Self::InvalidHandle),
            4 => Ok(Self::HandleClosed),
            5 => Ok(Self::AlreadyClosed),
            6 => Ok(Self::HandleIdExhausted),
            7 => Ok(Self::InvalidTransition),
            8 => Ok(Self::StorageUnavailable),
            9 => Ok(Self::RuntimeUnavailable),
            _ => Err(BindingError::InvalidArgument),
        }
    }

    pub fn to_i32(self) -> i32 {
        self as i32
    }
}

/// Structured error enum exported as a UniFFI error.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Error)]
pub enum BindingError {
    InvalidArgument,
    InvalidTaskState,
    InvalidHandle,
    HandleClosed,
    AlreadyClosed,
    HandleIdExhausted,
    /// The (kind, from, action) triple is not a legal `wc-task-core`
    /// transition row.
    InvalidTransition,
    /// wc-storage is not open on this handle, or its file I/O failed.
    /// Shells fall back to their legacy storage path on this error.
    StorageUnavailable,
    /// A wc-runtime block failed (IO, corrupt/diverged persistence,
    /// transport). Shells fall back to their legacy runtime path.
    RuntimeUnavailable,
}

impl BindingError {
    /// Every error variant, in wire-code order (Rust-side completeness
    /// helper, not exported across the FFI boundary).
    pub const ALL: [Self; 9] = [
        Self::InvalidArgument,
        Self::InvalidTaskState,
        Self::InvalidHandle,
        Self::HandleClosed,
        Self::AlreadyClosed,
        Self::HandleIdExhausted,
        Self::InvalidTransition,
        Self::StorageUnavailable,
        Self::RuntimeUnavailable,
    ];

    /// Stable numeric mapping for languages that prefer integer errors.
    pub fn code(self) -> BindingErrorCode {
        match self {
            Self::InvalidArgument => BindingErrorCode::InvalidArgument,
            Self::InvalidTaskState => BindingErrorCode::InvalidTaskState,
            Self::InvalidHandle => BindingErrorCode::InvalidHandle,
            Self::HandleClosed => BindingErrorCode::HandleClosed,
            Self::AlreadyClosed => BindingErrorCode::AlreadyClosed,
            Self::HandleIdExhausted => BindingErrorCode::HandleIdExhausted,
            Self::InvalidTransition => BindingErrorCode::InvalidTransition,
            Self::StorageUnavailable => BindingErrorCode::StorageUnavailable,
            Self::RuntimeUnavailable => BindingErrorCode::RuntimeUnavailable,
        }
    }

    pub fn code_i32(self) -> i32 {
        self.code().to_i32()
    }
}

impl fmt::Display for BindingError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let message = match self {
            Self::InvalidArgument => "invalid argument",
            Self::InvalidTaskState => "invalid task state discriminant",
            Self::InvalidHandle => "invalid handle",
            Self::HandleClosed => "handle is closed",
            Self::AlreadyClosed => "handle was already closed",
            Self::HandleIdExhausted => "handle id space exhausted",
            Self::InvalidTransition => "illegal task state transition",
            Self::StorageUnavailable => "storage unavailable",
            Self::RuntimeUnavailable => "runtime unavailable",
        };
        f.write_str(message)
    }
}

impl std::error::Error for BindingError {}
