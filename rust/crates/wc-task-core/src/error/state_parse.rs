//! State parse error: a non-canonical state wire name.

/// Error returned by [`State::parse`] for a non-canonical state name.
/// Carries the original input verbatim for diagnostics; the field is
/// private so only the parser can mint this error.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct StateParseError {
    input: String,
}

impl StateParseError {
    /// Mint the error for a rejected input. Crate-private: only
    /// the state parser can create this error.
    pub(crate) fn new(input: String) -> Self {
        Self { input }
    }

    /// The rejected input, verbatim.
    pub fn input(&self) -> &str {
        &self.input
    }
}

impl std::fmt::Display for StateParseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "unknown task state: {:?}", self.input)
    }
}

impl std::error::Error for StateParseError {}
