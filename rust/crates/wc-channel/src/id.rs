use crate::error::SignalError;

/// Maximum accepted length (bytes) for any identifier field.
pub const MAX_ID_LEN: usize = 128;

pub(crate) fn validate_id(field: &'static str, value: &str) -> Result<(), SignalError> {
    if value.is_empty() {
        return Err(SignalError::EmptyId(field));
    }
    if value.len() > MAX_ID_LEN {
        return Err(SignalError::IdTooLong(field));
    }
    if value.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err(SignalError::IdInvalidChars(field));
    }
    Ok(())
}

/// Validate several id fields in order, returning the first
/// failure. Field order is the caller's error precedence.
pub(crate) fn validate_ids(fields: &[(&'static str, &str)]) -> Result<(), SignalError> {
    for (field, value) in fields {
        validate_id(field, value)?;
    }
    Ok(())
}

pub(crate) fn validate_ts(field: &'static str, value: u64) -> Result<(), SignalError> {
    if value == 0 {
        return Err(SignalError::ZeroTimestamp(field));
    }
    Ok(())
}
