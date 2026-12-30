//! Unit tests, one file per responsibility area.

mod dedup;
mod member;
mod sequence;
mod signal;
mod validation;

use super::*;

pub(super) fn mention() -> MentionSignal {
    MentionSignal::new(
        "chan-1",
        "msg-1",
        "muse",
        vec!["muse2".to_owned(), "muse3".to_owned()],
        1_700_000_000_000,
    )
    .unwrap()
}

pub(super) fn seq(channel: &str, n: u64) -> ChannelSequence {
    ChannelSequence::new(channel, n).unwrap()
}
