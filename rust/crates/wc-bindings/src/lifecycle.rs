//! Lifecycle primitives shared by [`crate::handle::CoreHandle`]: the
//! FFI-visible [`HandleState`] wire enum, the internal lifecycle record,
//! and the atomic handle-ID allocator.
//!
//! SPDX-License-Identifier: Apache-2.0

use std::sync::atomic::{AtomicU64, Ordering};

use crate::error::BindingError;

/// The next unallocated handle ID. Zero is a permanent exhausted sentinel.
static NEXT_HANDLE_ID: AtomicU64 = AtomicU64::new(1);

/// State of a [`crate::handle::CoreHandle`] at the FFI boundary.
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

/// Internal per-handle lifecycle record guarded by the handle mutex.
#[derive(Debug)]
pub(crate) struct Lifecycle {
    pub(crate) handle_id: u64,
    pub(crate) closed: bool,
}

/// Allocate the next handle ID from `next_id`. Zero is reserved as a
/// permanent exhausted sentinel and is never issued; wrapping from
/// `u64::MAX` moves the counter to the sentinel instead of reissuing an
/// already-allocated ID.
pub(crate) fn allocate_id_from(next_id: &AtomicU64) -> Result<u64, BindingError> {
    loop {
        let current = next_id.load(Ordering::Acquire);
        if current == 0 {
            return Err(BindingError::HandleIdExhausted);
        }
        let next = if current == u64::MAX { 0 } else { current + 1 };
        match next_id.compare_exchange(current, next, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return Ok(current),
            Err(_) => continue,
        }
    }
}

/// Allocate the next global handle ID.
pub(crate) fn allocate_id() -> Result<u64, BindingError> {
    allocate_id_from(&NEXT_HANDLE_ID)
}
