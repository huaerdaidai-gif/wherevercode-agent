//! Dedup ledger: in-memory idempotency verdicts over dedup keys.

use std::collections::HashSet;

use crate::dedup_key::DedupKey;

/// Outcome of offering a [`DedupKey`] to a [`DedupLedger`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DedupVerdict {
    /// First sighting: process the signal.
    Fresh,
    /// Already seen: drop it, processing again would double-fire.
    Duplicate,
}

/// In-memory idempotency ledger over [`DedupKey`]s. Pure state, no IO;
/// persistence/transport belong to the caller.
#[derive(Debug, Default)]
pub struct DedupLedger {
    seen: HashSet<DedupKey>,
}

impl DedupLedger {
    pub fn new() -> Self {
        Self::default()
    }

    /// Record `key`; [`DedupVerdict::Fresh`] only the first time.
    pub fn offer(&mut self, key: DedupKey) -> DedupVerdict {
        if self.seen.insert(key) {
            DedupVerdict::Fresh
        } else {
            DedupVerdict::Duplicate
        }
    }

    /// Whether `key` was already offered, without recording it.
    pub fn contains(&self, key: &DedupKey) -> bool {
        self.seen.contains(key)
    }

    pub fn len(&self) -> usize {
        self.seen.len()
    }

    pub fn is_empty(&self) -> bool {
        self.seen.is_empty()
    }
}
