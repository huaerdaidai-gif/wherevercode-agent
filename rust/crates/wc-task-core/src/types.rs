//! Task kind (moved verbatim from `lib.rs`).

/// Task kind.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Work,
    Review,
    Pack,
}
