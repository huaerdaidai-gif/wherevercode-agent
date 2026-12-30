//! Command limits and the own-app package id.

/// Package id of our own app: its controls are directly tappable.
pub const OWN_PACKAGE: &str = "wherevercode.agent";
/// Normalized coordinates are 0..=MAX_COORD on both axes.
pub const MAX_COORD: u32 = 10_000;
/// Longest text one input command may carry, in bytes.
pub const MAX_TEXT_BYTES: usize = 4_096;
/// Longest timeout one command may request, in milliseconds.
pub const MAX_TIMEOUT_MS: u64 = 120_000;
