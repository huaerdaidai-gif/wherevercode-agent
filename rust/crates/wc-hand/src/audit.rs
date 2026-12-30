//! Audit-append validation and the audit field limits.

use crate::engine::HandEngine;
use crate::error::HandError;

/// Longest audit text field this crate will append, in bytes.
pub const MAX_AUDIT_FIELD_BYTES: usize = 512;
/// Longest audit detail this crate will append, in bytes.
pub const MAX_AUDIT_DETAIL_BYTES: usize = 2_048;

impl HandEngine {
    pub(crate) fn record(
        &mut self,
        at_ms: i64,
        actor: &str,
        kind: &str,
        subject: &str,
        detail: &str,
    ) -> Result<(), HandError> {
        // Main-branch wc-audit append is infallible/unvalidated, so
        // validate here: any rejection is an audit failure and
        // nothing is appended.
        fn check(name: &str, value: &str, max: usize) -> Result<(), HandError> {
            if value.trim().is_empty() {
                return Err(HandError::AuditFailed(format!("{name} is empty")));
            }
            if value.len() > max {
                return Err(HandError::AuditFailed(format!("{name} too long")));
            }
            if value.chars().any(|c| c.is_control()) {
                return Err(HandError::AuditFailed(format!(
                    "{name} contains a control character"
                )));
            }
            Ok(())
        }
        if at_ms < 0 {
            return Err(HandError::AuditFailed("at_ms is negative".to_string()));
        }
        check("actor", actor, MAX_AUDIT_FIELD_BYTES)?;
        check("kind", kind, MAX_AUDIT_FIELD_BYTES)?;
        check("subject", subject, MAX_AUDIT_FIELD_BYTES)?;
        check("detail", detail, MAX_AUDIT_DETAIL_BYTES)?;
        let detail = format!("{subject}: {detail}");
        check("detail", &detail, MAX_AUDIT_DETAIL_BYTES)?;
        self.audit.append(at_ms as u64, actor, kind, detail);
        self.anchor_len = self.audit.len();
        self.anchor_head = self.audit.head_hash();
        Ok(())
    }
}
