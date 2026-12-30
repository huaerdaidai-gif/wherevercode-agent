//! Task kind.

/// Task kind.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Work,
    Review,
    Pack,
}
