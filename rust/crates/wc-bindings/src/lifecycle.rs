//! Lifecycle state enum for the FFI handle.
//!
//! SPDX-License-Identifier: Apache-2.0

use crate::error::BindingError;

/// State of a [`crate::CoreHandle`] at the FFI boundary.
#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum HandleState {
    Active = 0,
    Closed = 1,
}

impl HandleState {
    /// Every variant, in wire order (Rust-side completeness helper, not
    /// exported across the FFI boundary).
    pub const ALL: [Self; 2] = [Self::Active, Self::Closed];

    /// Return the stable wire representation used at the FFI boundary.
    pub fn to_i32(self) -> i32 {
        self as i32
    }

    /// Parse a wire value while preserving the structured error code.
    /// Unknown values map to [`BindingError::InvalidArgument`], the same
    /// category as an unknown `TaskKind` wire value.
    pub fn try_from_i32(v: i32) -> Result<Self, BindingError> {
        match v {
            0 => Ok(Self::Active),
            1 => Ok(Self::Closed),
            _ => Err(BindingError::InvalidArgument),
        }
    }
}
