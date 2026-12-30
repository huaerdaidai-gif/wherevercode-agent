use crate::log::AuditLog;

impl AuditLog {
    /// Serialize the whole log: magic `WCA1`, entry count (u64 LE),
    /// then per entry `seq`/`at`/`prev_hash`/`hash` (u64 LE each) and
    /// `actor`/`action`/`detail` as u64 LE length + UTF-8 bytes.
    /// [`AuditLog::from_bytes`] is the strict inverse.
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(b"WCA1");
        out.extend_from_slice(&(self.entries.len() as u64).to_le_bytes());
        for e in &self.entries {
            for v in [e.seq, e.at, e.prev_hash, e.hash] {
                out.extend_from_slice(&v.to_le_bytes());
            }
            for f in [&e.actor, &e.action, &e.detail] {
                out.extend_from_slice(&(f.len() as u64).to_le_bytes());
                out.extend_from_slice(f.as_bytes());
            }
        }
        out
    }
}
