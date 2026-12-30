use crate::entry::AuditEntry;
use crate::hash::{compute_entry_hash, GENESIS_PREV_HASH};

/// An append-only chain of [`AuditEntry`] values.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct AuditLog {
    pub(crate) entries: Vec<AuditEntry>,
}

impl AuditLog {
    /// An empty log; [`AuditLog::verify`] on it succeeds.
    pub fn new() -> Self {
        Self {
            entries: Vec::new(),
        }
    }

    /// Wrap previously stored entries without validating them. Call
    /// [`AuditLog::verify`] to check the chain.
    pub fn from_entries(entries: Vec<AuditEntry>) -> Self {
        Self { entries }
    }

    /// Number of entries in the chain.
    pub fn len(&self) -> usize {
        self.entries.len()
    }

    /// Whether the chain has no entries yet.
    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    /// All entries in chain order, read-only.
    pub fn entries(&self) -> &[AuditEntry] {
        &self.entries
    }

    /// Hash of the last entry, or [`GENESIS_PREV_HASH`] when empty.
    /// This is the `prev_hash` the next appended entry will carry.
    pub fn head_hash(&self) -> u64 {
        self.entries.last().map_or(GENESIS_PREV_HASH, |e| e.hash)
    }

    /// Append a record, assigning the next `seq`, chaining `prev_hash`
    /// to the current head, and computing `hash`. Returns the stored
    /// entry. `at` is not checked for monotonicity; only `seq` is
    /// guaranteed monotonic.
    pub fn append(
        &mut self,
        at: u64,
        actor: impl Into<String>,
        action: impl Into<String>,
        detail: impl Into<String>,
    ) -> &AuditEntry {
        let seq = self.entries.len() as u64;
        let prev_hash = self.head_hash();
        let actor = actor.into();
        let action = action.into();
        let detail = detail.into();
        let hash = compute_entry_hash(seq, at, &actor, &action, &detail, prev_hash);
        self.entries.push(AuditEntry {
            seq,
            at,
            actor,
            action,
            detail,
            prev_hash,
            hash,
        });
        self.entries.last().expect("entry just pushed")
    }

    /// Verify the whole chain: every `seq` equals its position, every
    /// `prev_hash` equals the previous entry's `hash` (or
    /// [`GENESIS_PREV_HASH`] for the first), and every `hash` recomputes
    /// from the entry's fields.
    ///
    /// On failure returns `Err(seq)` with the expected `seq` of the
    /// first bad entry, so a tampered `seq` field is reported at the
    /// position where the chain first breaks.
    pub fn verify(&self) -> Result<(), u64> {
        let mut prev_hash = GENESIS_PREV_HASH;
        for (index, entry) in self.entries.iter().enumerate() {
            let expected_seq = index as u64;
            if entry.seq != expected_seq || entry.prev_hash != prev_hash {
                return Err(expected_seq);
            }
            let recomputed = compute_entry_hash(
                entry.seq,
                entry.at,
                &entry.actor,
                &entry.action,
                &entry.detail,
                entry.prev_hash,
            );
            if entry.hash != recomputed {
                return Err(expected_seq);
            }
            prev_hash = entry.hash;
        }
        Ok(())
    }
}
