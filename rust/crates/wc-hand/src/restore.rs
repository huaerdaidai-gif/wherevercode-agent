//! Restoring a [`HandEngine`] from a persisted audit log.

use std::collections::HashSet;

use wc_audit::AuditLog;

use crate::engine::HandEngine;

impl HandEngine {
    /// Restore from a persisted log plus its anchor. A log whose
    /// tail was deleted still verifies as a chain, but fails
    /// [`HandEngine::verify_audit`] against the anchor; such an
    /// untrusted log makes submit/reset fail closed.
    ///
    /// The executed-id dedup set is rebuilt from the audit
    /// records: `hand_executed` ids, `hand_failed` ids whose
    /// failure was a timeout (side effects uncertain), and ids
    /// with a dangling `hand_allowed` and no outcome record
    /// (executed but unrecorded, or a crash mid-execution) all
    /// stay denied after restore instead of replaying.
    pub fn restore(audit: AuditLog, anchor_len: usize, anchor_head: u64, stopped: bool) -> Self {
        let trusted =
            audit.len() == anchor_len && audit.head_hash() == anchor_head && audit.verify().is_ok();
        let mut executed_ids: HashSet<String> = HashSet::new();
        let mut pending_allowed: HashSet<String> = HashSet::new();
        for entry in audit.entries() {
            let Some((id, rest)) = entry.detail().split_once(": ") else {
                continue;
            };
            match entry.action() {
                "hand_allowed" => {
                    pending_allowed.insert(id.to_string());
                }
                "hand_executed" => {
                    pending_allowed.remove(id);
                    executed_ids.insert(id.to_string());
                }
                "hand_failed" => {
                    pending_allowed.remove(id);
                    if rest.starts_with("execution timed out after ") {
                        executed_ids.insert(id.to_string());
                    }
                }
                _ => {}
            }
        }
        executed_ids.extend(pending_allowed);
        HandEngine {
            stopped,
            audit,
            anchor_len,
            anchor_head,
            audit_degraded: !trusted,
            executed_ids,
            audit_untrusted: !trusted,
        }
    }
}
