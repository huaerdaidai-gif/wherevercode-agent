//! Error types, one file per error.

mod state_parse;
mod transition_error;

pub use state_parse::StateParseError;
pub use transition_error::TransitionError;
