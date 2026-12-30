/// One audit record. Fields are private; use the read-only accessors.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AuditEntry {
    pub(crate) seq: u64,
    pub(crate) at: u64,
    pub(crate) actor: String,
    pub(crate) action: String,
    pub(crate) detail: String,
    pub(crate) prev_hash: u64,
    pub(crate) hash: u64,
}

impl AuditEntry {
    /// Rebuild an entry from stored parts, e.g. after loading it from
    /// disk. Nothing is validated here; put the entries into an
    /// [`crate::AuditLog`] with [`crate::AuditLog::from_entries`] and call
    /// [`crate::AuditLog::verify`] to check them.
    pub fn from_parts(
        seq: u64,
        at: u64,
        actor: impl Into<String>,
        action: impl Into<String>,
        detail: impl Into<String>,
        prev_hash: u64,
        hash: u64,
    ) -> Self {
        Self {
            seq,
            at,
            actor: actor.into(),
            action: action.into(),
            detail: detail.into(),
            prev_hash,
            hash,
        }
    }

    /// Position in the chain, starting at 0 and increasing by 1 per entry.
    pub fn seq(&self) -> u64 {
        self.seq
    }

    /// Caller-supplied timestamp (for example Unix milliseconds).
    pub fn at(&self) -> u64 {
        self.at
    }

    /// Who performed the action.
    pub fn actor(&self) -> &str {
        &self.actor
    }

    /// What was done.
    pub fn action(&self) -> &str {
        &self.action
    }

    /// Free-form detail for the action.
    pub fn detail(&self) -> &str {
        &self.detail
    }

    /// Hash of the previous entry, or [`crate::GENESIS_PREV_HASH`] for `seq == 0`.
    pub fn prev_hash(&self) -> u64 {
        self.prev_hash
    }

    /// FNV-1a 64-bit hash of this entry, as described in the crate docs.
    pub fn hash(&self) -> u64 {
        self.hash
    }
}
