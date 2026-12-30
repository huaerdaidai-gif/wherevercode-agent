//! Channel sequence position: one message's place in one channel.

use crate::error::SignalError;
use crate::id::validate_id;

/// One message's position in one channel's order. Sequence numbers
/// are scoped per channel: the same `seq` in two channels is two
/// unrelated positions, never a duplicate.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct ChannelSequence {
    channel_id: String,
    seq: u64,
}

impl ChannelSequence {
    pub fn new(channel_id: impl Into<String>, seq: u64) -> Result<Self, SignalError> {
        let position = Self {
            channel_id: channel_id.into(),
            seq,
        };
        validate_id("channel_id", &position.channel_id)?;
        if position.seq == 0 {
            return Err(SignalError::ZeroSequence);
        }
        Ok(position)
    }

    pub fn channel_id(&self) -> &str {
        &self.channel_id
    }
    pub fn seq(&self) -> u64 {
        self.seq
    }
}
