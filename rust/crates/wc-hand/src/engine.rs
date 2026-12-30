//! [`HandEngine`]: gate + executor + audit, emergency-stop latch.

use std::collections::HashSet;
use std::time::Instant;

use wc_audit::AuditLog;

use crate::error::HandError;
use crate::executor::{Executor, Outcome};
use crate::gate::decide;
use crate::timeout::ensure_within_timeout_duration;
use crate::types::{Command, Decision, DenyReason};

/// Persistence callback for the `*_with_audit_sink` engine
/// variants: called with the audit log, its `(len, head_hash)`
/// anchor and the emergency-stop latch after every audit append
/// (and, for `emergency_stop_with_audit_sink`, even when the
/// audit append itself was rejected, so the latch can still be
/// made durable). Returning `Err` aborts the operation at the
/// point documented on each variant — in particular a failing
/// sink on the `hand_allowed` record means the executor is
/// never called, so nothing executes before its intent record
/// is durable. A sink error is ambiguous (the write may have
/// landed despite the error): callers must restore/reopen from
/// the persisted state before retrying, because a landed
/// `hand_allowed` with no outcome is treated as already
/// executed on restore and the command id stays denied.
pub type AuditSink<'a> = &'a mut dyn FnMut(&AuditLog, (usize, u64), bool) -> Result<(), HandError>;

/// Hand engine: gate + executor + audit, with an emergency-stop latch
/// that only an explicit `reset_stop` clears.
#[derive(Debug, Default)]
pub struct HandEngine {
    pub(crate) stopped: bool,
    pub(crate) audit: AuditLog,
    /// Tail-deletion anchor: entry count and head hash after the
    /// last successful append (persist alongside the log).
    pub(crate) anchor_len: usize,
    pub(crate) anchor_head: u64,
    /// Set when execution happened but its audit record failed, or
    /// any audit append failed after a state change. Never silent.
    pub(crate) audit_degraded: bool,
    /// Ids that already executed (successfully, late, with an
    /// executor-reported timeout, or executed but whose audit
    /// record failed): resubmitting one is denied instead of
    /// executing twice. NeedsConfirmation / Denied / plain
    /// executor-failed commands are not recorded, so a confirmed
    /// or retried submission still runs. Rebuilt from the audit
    /// log on [`HandEngine::restore`].
    pub(crate) executed_ids: HashSet<String>,
    /// Set when a restored audit log fails its integrity check
    /// (chain or anchor): submit/reset fail closed until the
    /// operator restores a trustworthy log.
    pub(crate) audit_untrusted: bool,
}

impl HandEngine {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn is_stopped(&self) -> bool {
        self.stopped
    }

    pub fn audit(&self) -> &AuditLog {
        &self.audit
    }

    pub fn audit_degraded(&self) -> bool {
        self.audit_degraded
    }

    /// Anchor to persist with the log: (entry count, head hash).
    pub fn audit_anchor(&self) -> (usize, u64) {
        (self.anchor_len, self.anchor_head)
    }

    /// Full audit check: chain integrity plus tail anchor.
    pub fn verify_audit(&self) -> bool {
        self.audit.len() == self.anchor_len
            && self.audit.head_hash() == self.anchor_head
            && self.audit.verify().is_ok()
    }

    fn persist(&self, sink: &mut Option<AuditSink<'_>>) -> Result<(), HandError> {
        match sink {
            Some(sink) => sink(&self.audit, self.audit_anchor(), self.stopped),
            None => Ok(()),
        }
    }

    fn record_persisted(
        &mut self,
        at_ms: i64,
        actor: &str,
        kind: &str,
        subject: &str,
        detail: &str,
        sink: &mut Option<AuditSink<'_>>,
    ) -> Result<(), HandError> {
        self.record(at_ms, actor, kind, subject, detail)?;
        self.persist(sink)
    }

    pub fn emergency_stop(&mut self, at_ms: i64, actor: &str) -> Result<(), HandError> {
        self.emergency_stop_inner(at_ms, actor, &mut None)
    }

    /// [`Self::emergency_stop`] with a durability sink: the latch
    /// is set in memory first and the sink is called even if the
    /// audit append was rejected, so a host can persist the
    /// stopped state itself. A sink failure is returned (the
    /// stop then holds in this instance only, never silently
    /// claimed durable) and marks the audit degraded.
    pub fn emergency_stop_with_audit_sink(
        &mut self,
        at_ms: i64,
        actor: &str,
        sink: AuditSink<'_>,
    ) -> Result<(), HandError> {
        self.emergency_stop_inner(at_ms, actor, &mut Some(sink))
    }

    fn emergency_stop_inner(
        &mut self,
        at_ms: i64,
        actor: &str,
        sink: &mut Option<AuditSink<'_>>,
    ) -> Result<(), HandError> {
        // Latch first: the stop holds even if auditing it fails.
        self.stopped = true;
        let record_result = self.record(at_ms, actor, "emergency_stop", "hand", "latch set");
        let persist_result = self.persist(sink);
        if record_result.is_err() || persist_result.is_err() {
            self.audit_degraded = true;
        }
        // Durability failure outranks the audit-append failure:
        // it decides whether the stop survives a restart.
        persist_result.and(record_result)
    }

    pub fn reset_stop(&mut self, at_ms: i64, actor: &str) -> Result<(), HandError> {
        self.reset_stop_inner(at_ms, actor, &mut None)
    }

    /// [`Self::reset_stop`] with a durability sink: the reset is
    /// audited and persisted before the latch is released in
    /// memory; a sink failure keeps the latch set in this
    /// instance (the persisted write may still have landed —
    /// ambiguous acknowledgement — so reopening arbitrates).
    pub fn reset_stop_with_audit_sink(
        &mut self,
        at_ms: i64,
        actor: &str,
        sink: AuditSink<'_>,
    ) -> Result<(), HandError> {
        self.reset_stop_inner(at_ms, actor, &mut Some(sink))
    }

    fn reset_stop_inner(
        &mut self,
        at_ms: i64,
        actor: &str,
        sink: &mut Option<AuditSink<'_>>,
    ) -> Result<(), HandError> {
        if self.audit_untrusted {
            return Err(HandError::AuditFailed(
                "restored audit log failed integrity check".to_string(),
            ));
        }
        // Fail-closed: audit first; an audit failure keeps the
        // emergency stop latched, never releases it unrecorded.
        self.record(
            at_ms,
            actor,
            "emergency_stop_reset",
            "hand",
            "latch cleared",
        )?;
        // The sink must observe the post-reset latch, but a sink
        // failure restores it in this instance.
        self.stopped = false;
        if let Err(err) = self.persist(sink) {
            self.stopped = true;
            self.audit_degraded = true;
            return Err(err);
        }
        Ok(())
    }

    /// Run one command through validation, the gate and (only on
    /// `Allow`) the executor. Every branch is audited; an audit
    /// failure aborts before execution so nothing runs unrecorded.
    pub fn submit<E: Executor>(
        &mut self,
        at_ms: i64,
        cmd: &Command,
        executor: &mut E,
    ) -> Result<Outcome, HandError> {
        self.submit_inner(at_ms, cmd, executor, &mut None)
    }

    /// [`Self::submit`] with a durability sink called after
    /// every audit append. The `hand_allowed` record is
    /// persisted before the executor runs: a sink failure there
    /// aborts with the executor never called, and a crash after
    /// it lands leaves a dangling `hand_allowed` that restore
    /// treats as already executed, so the command cannot replay
    /// after a restart. Outcome records are persisted before
    /// success is reported; their sink failure surfaces as an
    /// error (executed but not durably recorded is not success)
    /// and the id stays denied.
    pub fn submit_with_audit_sink<E: Executor>(
        &mut self,
        at_ms: i64,
        cmd: &Command,
        executor: &mut E,
        sink: AuditSink<'_>,
    ) -> Result<Outcome, HandError> {
        self.submit_inner(at_ms, cmd, executor, &mut Some(sink))
    }

    fn submit_inner<E: Executor>(
        &mut self,
        at_ms: i64,
        cmd: &Command,
        executor: &mut E,
        sink: &mut Option<AuditSink<'_>>,
    ) -> Result<Outcome, HandError> {
        if self.audit_untrusted {
            return Err(HandError::AuditFailed(
                "restored audit log failed integrity check".to_string(),
            ));
        }
        let decision = decide(cmd, self.stopped);
        match decision {
            Decision::Denied(reason) => {
                self.record_persisted(
                    at_ms,
                    &cmd.actor,
                    "hand_denied",
                    &cmd.id,
                    &format!("{reason:?}"),
                    sink,
                )?;
                Ok(Outcome::Denied(reason))
            }
            Decision::NeedsConfirmation => {
                self.record_persisted(
                    at_ms,
                    &cmd.actor,
                    "hand_needs_confirmation",
                    &cmd.id,
                    "dangerous action in other app",
                    sink,
                )?;
                Ok(Outcome::NeedsConfirmation)
            }
            Decision::Allow => {
                if self.executed_ids.contains(&cmd.id) {
                    self.record_persisted(
                        at_ms,
                        &cmd.actor,
                        "hand_denied",
                        &cmd.id,
                        "DuplicateCommand",
                        sink,
                    )?;
                    return Ok(Outcome::Denied(DenyReason::DuplicateCommand));
                }
                self.record_persisted(
                    at_ms,
                    &cmd.actor,
                    "hand_allowed",
                    &cmd.id,
                    "gate allow",
                    sink,
                )?;
                let started = Instant::now();
                match executor.execute(cmd) {
                    Ok(report) => {
                        // It ran: never execute this id again, even
                        // if the report is late or unrecordable.
                        self.executed_ids.insert(cmd.id.clone());
                        if let Err(err) = ensure_within_timeout_duration(cmd, started.elapsed()) {
                            if self
                                .record_persisted(
                                    at_ms,
                                    &cmd.actor,
                                    "hand_failed",
                                    &cmd.id,
                                    &err.to_string(),
                                    sink,
                                )
                                .is_err()
                            {
                                self.audit_degraded = true;
                            }
                            return Err(err);
                        }
                        // Executed but unrecorded is not success:
                        // surface the audit failure and mark state.
                        if let Err(err) = self.record_persisted(
                            at_ms,
                            &cmd.actor,
                            "hand_executed",
                            &cmd.id,
                            &report,
                            sink,
                        ) {
                            self.audit_degraded = true;
                            return Err(err);
                        }
                        Ok(Outcome::Executed(report))
                    }
                    Err(err) => {
                        // A timeout does not prove the side effect
                        // never happened: dedupe it fail-closed.
                        // Plain executor failures stay retryable.
                        if matches!(err, HandError::Timeout { .. }) {
                            self.executed_ids.insert(cmd.id.clone());
                        }
                        // Executor errors surface, never swallowed; the
                        // failure itself is audited best-effort.
                        if self
                            .record_persisted(
                                at_ms,
                                &cmd.actor,
                                "hand_failed",
                                &cmd.id,
                                &err.to_string(),
                                sink,
                            )
                            .is_err()
                        {
                            self.audit_degraded = true;
                        }
                        Err(err)
                    }
                }
            }
        }
    }
}
