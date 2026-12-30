use std::collections::{BTreeSet, HashMap};

use crate::error::SignalError;
use crate::id::validate_id;

/// Maximum number of accepted sequence numbers retained per channel
/// for duplicate detection in [`SequenceTracker`]. Older accepted
/// numbers are evicted; replaying one is still rejected (as
/// [`SignalError::SequenceOutOfOrder`], since it is below the last
/// accepted sequence), so eviction never lets a replay through.
pub const MAX_TRACKED_SEQUENCES_PER_CHANNEL: usize = 1024;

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

/// Per-channel monotonic sequence tracker. Pure state, no IO.
///
/// Within one channel, accepted sequence numbers must strictly
/// increase (gaps are allowed: a lost message must not wedge the
/// channel). Re-observing the last number is
/// [`SignalError::DuplicateSequence`]; going backwards is
/// [`SignalError::SequenceOutOfOrder`]; re-observing a previously
/// accepted sequence still inside the bounded duplicate-detection
/// window (the most recent
/// [`MAX_TRACKED_SEQUENCES_PER_CHANNEL`] accepted numbers per
/// channel, not just the last) is a duplicate. A replay older than
/// the window has been evicted and is rejected as out of order
/// instead: it is below the last accepted sequence, so no replay is
/// ever accepted, while per-channel memory stays bounded no matter
/// how long the tracker runs. A rejected observation never
/// advances the tracker, so a replayed or reordered frame cannot
/// poison later in-order frames. Channels are fully isolated.
#[derive(Debug, Default)]
pub struct SequenceTracker {
    last_by_channel: HashMap<String, u64>,
    // pub(crate) so the crate-level tests can assert the bounded
    // window size; not part of the public API.
    pub(crate) seen_by_channel: HashMap<String, BTreeSet<u64>>,
}

impl SequenceTracker {
    pub fn new() -> Self {
        Self::default()
    }

    /// Observe one position; on success it becomes the channel's
    /// last accepted sequence.
    pub fn observe(&mut self, position: &ChannelSequence) -> Result<(), SignalError> {
        // A sequence accepted before in this channel and still in
        // the bounded window is a duplicate, even if it is no
        // longer the last one; a never-accepted (or already
        // evicted) sequence below the last accepted one is out of
        // order. Either way the replay is rejected.
        if self
            .seen_by_channel
            .get(position.channel_id())
            .is_some_and(|seen| seen.contains(&position.seq()))
        {
            return Err(SignalError::DuplicateSequence {
                channel_id: position.channel_id().to_owned(),
                seq: position.seq(),
            });
        }
        if let Some(&last) = self.last_by_channel.get(position.channel_id()) {
            if position.seq() < last {
                return Err(SignalError::SequenceOutOfOrder {
                    channel_id: position.channel_id().to_owned(),
                    last,
                    got: position.seq(),
                });
            }
        }
        let seen = self
            .seen_by_channel
            .entry(position.channel_id().to_owned())
            .or_default();
        seen.insert(position.seq());
        // Accepted sequences strictly increase, so the smallest
        // retained number is the oldest; evicting it keeps the
        // window bounded at MAX_TRACKED_SEQUENCES_PER_CHANNEL.
        while seen.len() > MAX_TRACKED_SEQUENCES_PER_CHANNEL {
            seen.pop_first();
        }
        self.last_by_channel
            .insert(position.channel_id().to_owned(), position.seq());
        Ok(())
    }

    /// Last accepted sequence in `channel_id`, if any.
    pub fn last_seq(&self, channel_id: &str) -> Option<u64> {
        self.last_by_channel.get(channel_id).copied()
    }
}
