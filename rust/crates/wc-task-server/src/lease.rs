//! Claim and lease methods on [`TaskService`]: the lease sweep
//! (including pack-subtask timeout), assignee-only claim with
//! action idempotency, holder re-claim, `heartbeat`,
//! `report_progress`, and `release_task`.

use wc_task_core::{transition, Kind, State};

use crate::service::TaskService;
use crate::types::{
    validate_id, validate_len, ActionKey, Fence, Result, TaskError, TaskRecord, LEASE_SECONDS,
    MAX_PROGRESS_CHARS, PACK_TIMEOUT_SECONDS,
};

impl TaskService {
    // -- claim / lease ------------------------------------------------------

    /// Lease sweep: expired claimed tasks return to `queued` (event
    /// `lease_expired`), expired reservations are cleared, and pack tasks
    /// queued past the timeout are cancelled (`pack_skipped`).
    pub fn expire_leases(&mut self, now: u64) {
        let mut expired: Vec<String> = Vec::new();
        let mut pack_timeout: Vec<String> = Vec::new();
        for id in &self.order {
            let task = &self.tasks[id];
            if task.state == State::Claimed && task.lease_until < now {
                expired.push(id.clone());
            } else if task.kind == Kind::Pack
                && task.state == State::Queued
                && now.saturating_sub(task.created_at) > PACK_TIMEOUT_SECONDS
            {
                pack_timeout.push(id.clone());
            }
        }
        for id in expired {
            if let Some(task) = self.tasks.get_mut(&id) {
                task.state = State::Queued;
                task.clear_lease();
                task.bump(now);
            }
            self.push_event(&id, "lease_expired", "", now);
        }
        for id in self.order.clone() {
            if let Some(task) = self.tasks.get_mut(&id) {
                if task.reserved_until != 0 && task.reserved_until < now {
                    task.clear_reservation();
                }
            }
        }
        for id in pack_timeout {
            self.cancel_pack_timed_out(&id, now);
        }
    }

    fn cancel_pack_timed_out(&mut self, pack_id: &str, now: u64) {
        let parent_id = match self.tasks.get_mut(pack_id) {
            Some(task) if task.state == State::Queued => {
                task.state = State::Cancelled;
                task.bump(now);
                task.parent_id.clone()
            }
            _ => return,
        };
        self.push_event(pack_id, "pack_skipped", "", now);
        if let Some(parent_id) = parent_id {
            self.after_pack_missing(&parent_id, "no_pack_agent", now);
        }
    }

    /// Parent work was waiting on a pack delivery that will not arrive:
    /// open review directly when a reviewer is set, else needs_decision.
    fn after_pack_missing(&mut self, work_id: &str, reason: &str, now: u64) {
        let reviewer = match self.tasks.get(work_id) {
            Some(t) if t.state == State::Reviewing => t.reviewer_id.clone(),
            _ => return,
        };
        match reviewer {
            Some(reviewer_id) => {
                let _ =
                    self.open_subtask(work_id, Kind::Review, &reviewer_id, "审查已提交的交付", now);
                self.push_event(work_id, "pack_skipped", "", now);
            }
            None => {
                if let Some(task) = self.tasks.get_mut(work_id) {
                    task.state = State::NeedsDecision;
                    task.decision_reason = Some(reason.to_string());
                    task.bump(now);
                }
                self.push_event(work_id, "pack_skipped", "", now);
            }
        }
    }

    /// `claim_task`: assignee-only claim from `queued`; rework reservation
    /// blocks everyone except `reserved_for_id`; holder re-claim renews
    /// the lease. Runs the lease sweep first (contract order).
    pub fn claim_task(
        &mut self,
        task_id: &str,
        caller_id: &str,
        attempt_id: Option<&str>,
        now: u64,
    ) -> Result<String> {
        validate_id("task_id", task_id)?;
        validate_id("caller_id", caller_id)?;
        if let Some(a) = attempt_id {
            validate_id("attempt_id", a)?;
        }
        self.expire_leases(now);

        // Action idempotency (epoch-scoped), authorization first: a
        // replay hit is only honoured after re-checking that the task
        // still exists, is not deleted, the caller is still its
        // assignee or holder, and the state is still "claimed by the
        // caller" or "queued for the caller". Otherwise the replay
        // fails (404 invisible / 409 wrong state) and never returns a
        // recorded success — e.g. after a reassign the original
        // caller's old attempt_id is dead.
        let epoch = self.tasks.get(task_id).map(|t| t.epoch).unwrap_or(1);
        let action_key = match attempt_id {
            Some(a) => Some(ActionKey::new(task_id, epoch, "claim_task", a)?),
            None => None,
        };
        if let Some(key) = &action_key {
            if self.action_index.contains_key(key) {
                let task = self.tasks.get(task_id).ok_or_else(TaskError::not_found)?;
                let visible = task.assignee_id == caller_id
                    || task.claimed_by_id.as_deref() == Some(caller_id);
                if !visible || task.is_deleted() {
                    return Err(TaskError::not_found());
                }
                // Only a live claim held by the caller replays as a
                // no-op success. If the lease expired and the task fell
                // back to queued for the same assignee, do NOT return
                // the recorded success (that would leave it queued with
                // no lease); fall through to the normal claim path so
                // the same attempt_id re-claims and restores the lease.
                if task.state == State::Claimed && task.claimed_by_id.as_deref() == Some(caller_id)
                {
                    if let Some(existing) = self.action_replay(key, caller_id)? {
                        return Ok(existing);
                    }
                } else if !(task.state == State::Queued && task.assignee_id == caller_id) {
                    return Err(TaskError::state(task.state));
                }
            }
        }

        let task = self.tasks.get(task_id).ok_or_else(TaskError::not_found)?;
        let visible =
            task.assignee_id == caller_id || task.claimed_by_id.as_deref() == Some(caller_id);
        if !visible || task.is_deleted() {
            return Err(TaskError::not_found());
        }

        // Holder re-claim: renew lease only.
        if task.state == State::Claimed && task.claimed_by_id.as_deref() == Some(caller_id) {
            let task = self.task_mut(task_id)?;
            task.lease_until = now.saturating_add(LEASE_SECONDS);
            if let Some(a) = attempt_id {
                task.attempt_id = Some(a.to_string());
            }
            task.bump(now);
            if let Some(key) = action_key {
                self.action_record(key, task_id, caller_id);
            }
            return Ok(task_id.to_string());
        }

        if task.state != State::Queued {
            return Err(TaskError::state(task.state));
        }
        if task.assignee_id != caller_id {
            return Err(TaskError::not_found());
        }
        let reserved_for_other = task.reserved_for_id.is_some()
            && task.reserved_for_id.as_deref() != Some(caller_id)
            && task.reserved_until >= now;
        if reserved_for_other {
            return Err(TaskError::reserved());
        }

        let next = transition(task.kind, Some(State::Queued), "claim_task")
            .ok_or_else(|| TaskError::state(State::Queued))?;
        let task = self.task_mut(task_id)?;
        task.state = next;
        task.claimed_by_id = Some(caller_id.to_string());
        task.lease_until = now.saturating_add(LEASE_SECONDS);
        if let Some(a) = attempt_id {
            task.attempt_id = Some(a.to_string());
        }
        task.clear_reservation();
        task.bump(now);
        if let Some(key) = action_key {
            self.action_record(key, task_id, caller_id);
        }
        self.push_event(task_id, "claimed", "", now);
        Ok(task_id.to_string())
    }

    /// Shared holder guard for claimed-only operations.
    pub(crate) fn holder_task(&self, task_id: &str, caller_id: &str) -> Result<&TaskRecord> {
        let task = self.tasks.get(task_id).ok_or_else(TaskError::not_found)?;
        let visible =
            task.assignee_id == caller_id || task.claimed_by_id.as_deref() == Some(caller_id);
        if !visible || task.is_deleted() {
            return Err(TaskError::not_found());
        }
        if task.claimed_by_id.as_deref() != Some(caller_id) {
            return Err(TaskError::not_found());
        }
        if task.state != State::Claimed {
            return Err(TaskError::state(task.state));
        }
        Ok(task)
    }

    /// `heartbeat`: renew lease, no event.
    pub fn heartbeat(&mut self, task_id: &str, caller_id: &str, now: u64) -> Result<u64> {
        validate_id("task_id", task_id)?;
        validate_id("caller_id", caller_id)?;
        let lease_until = {
            let task = self.holder_task(task_id, caller_id)?;
            if task.lease_until < now {
                return Err(TaskError::stale_attempt());
            }
            task.lease_until
        };
        let _ = lease_until;
        let task = self.task_mut(task_id)?;
        task.lease_until = now.saturating_add(LEASE_SECONDS);
        task.bump(now);
        Ok(task.lease_until)
    }

    /// `report_progress`: renew lease + progress event.
    pub fn report_progress(
        &mut self,
        task_id: &str,
        caller_id: &str,
        text: &str,
        now: u64,
    ) -> Result<u64> {
        validate_id("task_id", task_id)?;
        validate_id("caller_id", caller_id)?;
        validate_len("text", text, MAX_PROGRESS_CHARS)?;
        {
            let task = self.holder_task(task_id, caller_id)?;
            if task.lease_until < now {
                return Err(TaskError::stale_attempt());
            }
        }
        let lease_until = {
            let task = self.task_mut(task_id)?;
            task.lease_until = now.saturating_add(LEASE_SECONDS);
            task.bump(now);
            task.lease_until
        };
        self.push_event(task_id, "progress", text, now);
        Ok(lease_until)
    }

    /// `release_task`: holder-only; outcome depends on kind (work →
    /// needs_decision, pack → queued, review → cancelled + parent
    /// needs_decision). Event lands on the parent when there is one.
    pub fn release_task(
        &mut self,
        task_id: &str,
        caller_id: &str,
        reason: Option<&str>,
        fence: Fence,
        now: u64,
    ) -> Result<()> {
        validate_id("task_id", task_id)?;
        validate_id("caller_id", caller_id)?;
        if let Some(r) = reason {
            validate_len("reason", r, MAX_PROGRESS_CHARS)?;
        }
        let (kind, parent_id) = {
            let task = self.holder_task(task_id, caller_id)?;
            Self::check_fence(task, fence, false)?;
            (task.kind, task.parent_id.clone())
        };
        let next = transition(kind, Some(State::Claimed), "release_task")
            .ok_or_else(|| TaskError::state(State::Claimed))?;

        {
            let task = self.task_mut(task_id)?;
            task.state = next;
            task.clear_lease();
            if kind == Kind::Work {
                task.decision_reason = Some("released".to_string());
            }
            task.bump(now);
        }
        let event_task = parent_id.as_deref().unwrap_or(task_id);
        self.push_event(event_task, "released", reason.unwrap_or_default(), now);

        if kind == Kind::Review {
            if let Some(parent_id) = parent_id {
                if let Some(parent) = self.tasks.get_mut(&parent_id) {
                    if parent.state == State::Reviewing {
                        parent.state = State::NeedsDecision;
                        parent.decision_reason = Some("review_released".to_string());
                        parent.bump(now);
                    }
                }
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::test_support::{start, svc};
    use crate::Fence;

    #[test]
    fn claim_sets_lease_and_holder_reclaim_renews() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let t = s.get(&id).unwrap();
        assert_eq!(t.state(), State::Claimed);
        assert_eq!(t.lease_until(), 200 + LEASE_SECONDS);
        assert_eq!(t.claimed_by_id(), Some("dev1"));

        s.claim_task(&id, "dev1", None, 300).unwrap();
        assert_eq!(s.get(&id).unwrap().lease_until(), 300 + LEASE_SECONDS);
        assert_eq!(s.event_kinds(&id), vec!["created", "claimed"]);
    }

    #[test]
    fn claim_hides_foreign_tasks_and_rejects_wrong_state() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        // Not the assignee: invisible (404), never leaks existence.
        let err = s.claim_task(&id, "dev2", None, 200).unwrap_err();
        assert_eq!(err.code(), "task_not_found");
        assert_eq!(err.status(), 404);

        s.claim_task(&id, "dev1", None, 200).unwrap();
        let err = s.claim_task(&id, "dev2", None, 300).unwrap_err();
        assert_eq!(err.code(), "task_not_found");
    }

    #[test]
    fn claim_action_idempotency_replays_without_double_apply() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", Some("att-1"), 200).unwrap();
        let v = s.get(&id).unwrap().version();
        // Replay with the same attempt: no state change, no version bump.
        s.claim_task(&id, "dev1", Some("att-1"), 300).unwrap();
        assert_eq!(s.get(&id).unwrap().version(), v);
    }

    #[test]
    fn lease_expiry_sweep_returns_task_to_queue() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", None, 200).unwrap();
        // lease_until = 200 + 7200; sweep after expiry.
        s.expire_leases(200 + LEASE_SECONDS + 1);
        let t = s.get(&id).unwrap();
        assert_eq!(t.state(), State::Queued);
        assert_eq!(t.claimed_by_id(), None);
        assert!(s.event_kinds(&id).contains(&"lease_expired"));

        // Another agent sweep must not touch a still-valid lease.
        let id2 = start(&mut s, "g2", 100);
        s.claim_task(&id2, "dev1", None, 1000).unwrap();
        s.expire_leases(1000 + LEASE_SECONDS - 1);
        assert_eq!(s.get(&id2).unwrap().state(), State::Claimed);
    }

    #[test]
    fn heartbeat_and_progress_renew_lease() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let until = s.heartbeat(&id, "dev1", 500).unwrap();
        assert_eq!(until, 500 + LEASE_SECONDS);
        assert!(!s.event_kinds(&id).contains(&"progress"));

        s.report_progress(&id, "dev1", "做到一半", 600).unwrap();
        assert!(s.event_kinds(&id).contains(&"progress"));

        // Non-holder cannot heartbeat.
        let err = s.heartbeat(&id, "dev2", 700).unwrap_err();
        assert_eq!(err.code(), "task_not_found");
    }

    #[test]
    fn heartbeat_after_lease_expiry_is_stale_attempt() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let err = s
            .heartbeat(&id, "dev1", 200 + LEASE_SECONDS + 5)
            .unwrap_err();
        assert_eq!(err.code(), "stale_attempt");
    }

    #[test]
    fn release_paths_by_kind() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", None, 200).unwrap();
        s.release_task(&id, "dev1", None, Fence::new(), 300)
            .unwrap();
        let t = s.get(&id).unwrap();
        assert_eq!(t.state(), State::NeedsDecision);
        assert_eq!(t.decision_reason(), Some("released"));
        assert!(s.event_kinds(&id).contains(&"released"));
    }

    #[test]
    fn fencing_attempt_mismatch_is_stale_attempt() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", Some("att-1"), 200).unwrap();
        let err = s
            .release_task(&id, "dev1", None, Fence::new().attempt_id("att-2"), 300)
            .unwrap_err();
        assert_eq!(err.code(), "stale_attempt");
        s.release_task(&id, "dev1", None, Fence::new().attempt_id("att-1"), 300)
            .unwrap();
    }
}
