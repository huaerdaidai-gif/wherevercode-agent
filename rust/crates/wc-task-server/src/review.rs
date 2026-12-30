//! Submit and review methods on [`TaskService`]: work submission
//! with its evidence gate, review verdicts (approve / rework /
//! rounds-exceeded escalation), and pack delivery-page attachment.

use wc_task_core::{transition, Kind, State};

use crate::service::TaskService;
use crate::types::{
    validate_id, validate_len, AttachPage, Evidence, Fence, Result, TaskError, Verdict,
    LEASE_SECONDS, MAX_DELIVERY_BYTES, MAX_DELIVERY_PAGES, MAX_SUMMARY_CHARS,
};

impl TaskService {
    // -- submit / review flow -------------------------------------------------

    /// `submit_result` for a work task: evidence gate, then pack subtask
    /// (pack agent + branch), review subtask (reviewer set), or
    /// needs_decision (no reviewer).
    pub fn submit_work(
        &mut self,
        task_id: &str,
        caller_id: &str,
        evidence: Evidence,
        fence: Fence,
        now: u64,
    ) -> Result<String> {
        validate_id("task_id", task_id)?;
        validate_id("caller_id", caller_id)?;
        let (kind, reviewer_id) = {
            let task = self.holder_task(task_id, caller_id)?;
            Self::check_fence(task, fence, false)?;
            (task.kind, task.reviewer_id.clone())
        };
        match kind {
            Kind::Work => {}
            Kind::Review => {
                return Err(TaskError::coded(
                    "use_verdict_for_review_tasks",
                    "审查任务请用提交结论的方式交审，不要按执行任务提交",
                ));
            }
            Kind::Pack => {
                return Err(TaskError::coded(
                    "use_attach_for_pack_tasks",
                    "打包任务请用附带交付的方式提交，不要用提交结果",
                ));
            }
        }
        let summary_ok = evidence
            .summary_value()
            .map(|s| !s.trim().is_empty())
            .unwrap_or(false);
        if !summary_ok || !evidence.has_any_ref() {
            return Err(TaskError::evidence_required());
        }

        let wants_pack = self.has_pack_agent && evidence.branch_value().is_some();
        let (next, action) = if wants_pack {
            (
                transition(
                    Kind::Work,
                    Some(State::Claimed),
                    "submit_result (work, pack agent exists and branch given)",
                ),
                "submit_result (work, pack agent exists and branch given)",
            )
        } else if reviewer_id.is_some() {
            (
                transition(
                    Kind::Work,
                    Some(State::Claimed),
                    "submit_result (work, reviewer set)",
                ),
                "submit_result (work, reviewer set)",
            )
        } else {
            (
                transition(
                    Kind::Work,
                    Some(State::Claimed),
                    "submit_result (work, no reviewer)",
                ),
                "submit_result (work, no reviewer)",
            )
        };
        let next = next.ok_or_else(|| TaskError::state(State::Claimed))?;
        let _ = action;

        {
            let task = self.task_mut(task_id)?;
            task.state = next;
            task.summary = evidence.summary_value().map(str::to_string);
            task.branch = evidence.branch_value().map(str::to_string);
            task.commit_sha = evidence.commit_sha_value().map(str::to_string);
            task.pr_url = evidence.pr_url_value().map(str::to_string);
            task.delivery_total_pages = 0;
            task.delivery_pages = 0;
            task.delivery_truncated = false;
            task.delivery_bytes = 0;
            if next == State::NeedsDecision {
                task.decision_reason = Some("no_reviewer".to_string());
            }
            task.bump(now);
        }
        self.push_event(task_id, "submitted", "", now);

        if wants_pack {
            self.open_subtask(task_id, Kind::Pack, caller_id, "打包交付内容", now)?;
        } else if let Some(reviewer_id) = reviewer_id {
            self.open_subtask(task_id, Kind::Review, &reviewer_id, "审查已提交的交付", now)?;
            self.push_event(task_id, "review_opened", "", now);
        }
        Ok(task_id.to_string())
    }

    /// `submit_result` with a verdict on a review subtask. Approve moves
    /// the parent to `approved`; changes_requested re-queues the parent
    /// with a reservation (round < max) or escalates to needs_decision
    /// (round == max). The review task itself ends `done`.
    pub fn submit_verdict(
        &mut self,
        task_id: &str,
        caller_id: &str,
        verdict: Verdict,
        feedback: Option<&str>,
        fence: Fence,
        now: u64,
    ) -> Result<String> {
        validate_id("task_id", task_id)?;
        validate_id("caller_id", caller_id)?;
        if let Some(f) = feedback {
            validate_len("feedback", f, MAX_SUMMARY_CHARS)?;
        }
        let (kind, parent_id) = {
            let task = self.holder_task(task_id, caller_id)?;
            Self::check_fence(task, fence, false)?;
            (task.kind, task.parent_id.clone())
        };
        match kind {
            Kind::Review => {}
            Kind::Work => {
                return Err(TaskError::coded(
                    "use_submit_for_work_tasks",
                    "执行任务不能交审查结论，请按执行任务方式提交",
                ));
            }
            Kind::Pack => {
                return Err(TaskError::coded(
                    "use_attach_for_pack_tasks",
                    "打包任务请用附带交付的方式提交",
                ));
            }
        }
        if verdict == Verdict::ChangesRequested {
            let fb_ok = feedback.map(|f| !f.trim().is_empty()).unwrap_or(false);
            if !fb_ok {
                return Err(TaskError::evidence_required());
            }
        }
        let parent_id = parent_id.ok_or_else(|| TaskError::platform("审查任务缺少父任务"))?;

        // The review subtask itself is done on either verdict.
        {
            let task = self.task_mut(task_id)?;
            task.state = State::Done;
            task.verdict = Some(verdict);
            task.feedback = feedback.map(str::to_string);
            task.clear_lease();
            task.bump(now);
        }
        self.push_event(task_id, "verdict", verdict.as_str(), now);

        let (parent_round, parent_max, parent_last_claimer) = {
            let parent = self
                .tasks
                .get(&parent_id)
                .ok_or_else(TaskError::not_found)?;
            (
                parent.round,
                parent.max_rounds,
                parent.claimed_by_id.clone(),
            )
        };

        match verdict {
            Verdict::Approve => {
                if let Some(parent) = self.tasks.get_mut(&parent_id) {
                    if parent.state == State::Reviewing {
                        parent.state = State::Approved;
                        parent.verdict = Some(Verdict::Approve);
                        parent.feedback = feedback.map(str::to_string);
                        parent.clear_reservation();
                        parent.clear_lease();
                        parent.bump(now);
                    }
                }
                self.push_event(&parent_id, "approved", "", now);
            }
            Verdict::ChangesRequested => {
                if parent_round < parent_max {
                    if let Some(parent) = self.tasks.get_mut(&parent_id) {
                        if parent.state == State::Reviewing {
                            parent.state = State::Queued;
                            parent.round += 1;
                            parent.verdict = Some(Verdict::ChangesRequested);
                            parent.feedback = feedback.map(str::to_string);
                            parent.decision_reason = None;
                            parent.clear_lease();
                            if let Some(last) = parent_last_claimer {
                                parent.reserved_for_id = Some(last);
                                parent.reserved_until = now.saturating_add(LEASE_SECONDS);
                            }
                            parent.bump(now);
                        }
                    }
                    self.push_event(
                        &parent_id,
                        "changes_requested",
                        feedback.unwrap_or_default(),
                        now,
                    );
                } else {
                    if let Some(parent) = self.tasks.get_mut(&parent_id) {
                        if parent.state == State::Reviewing {
                            parent.state = State::NeedsDecision;
                            parent.decision_reason = Some("rounds_exceeded".to_string());
                            parent.verdict = Some(Verdict::ChangesRequested);
                            parent.feedback = feedback.map(str::to_string);
                            parent.bump(now);
                        }
                    }
                    self.push_event(
                        &parent_id,
                        "rounds_exceeded",
                        feedback.unwrap_or_default(),
                        now,
                    );
                }
            }
        }
        Ok(task_id.to_string())
    }

    /// `attach_delivery_diff` (final page semantics): the pack subtask
    /// completes; the parent opens review or goes to needs_decision.
    /// Page bookkeeping validates bounds, total immutability and the
    /// 2 MiB / 200-page caps.
    pub fn attach_delivery_page(
        &mut self,
        task_id: &str,
        caller_id: &str,
        attach: AttachPage,
        now: u64,
    ) -> Result<()> {
        validate_id("task_id", task_id)?;
        validate_id("caller_id", caller_id)?;
        let (page, total_pages, text, truncated) = (
            attach.page(),
            attach.total_pages(),
            attach.text().to_string(),
            attach.truncated_value(),
        );
        let text = text.as_str();
        if page == 0 || total_pages == 0 || page > total_pages || total_pages > MAX_DELIVERY_PAGES {
            return Err(TaskError::platform(
                "页码须满足 1 ≤ page ≤ total_pages ≤ 200",
            ));
        }
        let (kind, parent_id, declared_total, received_pages) = {
            let task = self.holder_task(task_id, caller_id)?;
            (
                task.kind,
                task.parent_id.clone(),
                task.delivery_total_pages,
                task.delivery_pages,
            )
        };
        if kind != Kind::Pack {
            return Err(TaskError::coded(
                "use_submit_for_work_tasks",
                "只有打包任务可以附带交付页",
            ));
        }
        if declared_total != 0 && declared_total != total_pages {
            return Err(TaskError::platform("total_pages 中途不许变化"));
        }
        // Strictly increasing pages: page must be exactly the next one
        // (received + 1, starting at 1). Out-of-order, skipped and
        // duplicate pages are rejected with 409 and change nothing —
        // no page count, no byte accumulation, no state change. After
        // completion the holder guard above rejects a repeated final
        // page, so completion can never run twice.
        if page != received_pages + 1 {
            return Err(TaskError::platform(
                "交付页须严格递增到达：乱序/跳页/重复页一律拒绝",
            ));
        }
        let current_bytes = self
            .tasks
            .get(task_id)
            .map(|t| t.delivery_bytes)
            .unwrap_or(0);
        if current_bytes + text.len() > MAX_DELIVERY_BYTES {
            return Err(TaskError::platform("整份交付超过 2MiB 上限"));
        }

        let complete = page == total_pages;
        {
            let task = self.task_mut(task_id)?;
            task.delivery_total_pages = total_pages;
            task.delivery_pages = page;
            task.delivery_bytes += text.len();
            task.delivery_truncated = task.delivery_truncated || truncated;
            if complete {
                // Final page folds done + lease cleanup into the same
                // single version bump (contract: one call, version +1).
                task.state = State::Done;
                task.clear_lease();
            }
            task.bump(now);
        }
        if !complete {
            return Ok(());
        }

        // Final page: parent opens review or decides.
        if let Some(parent_id) = parent_id {
            let reviewer_id = self
                .tasks
                .get(&parent_id)
                .and_then(|p| p.reviewer_id.clone());
            match reviewer_id {
                Some(reviewer_id) => {
                    self.open_subtask(
                        &parent_id,
                        Kind::Review,
                        &reviewer_id,
                        "审查已提交的交付",
                        now,
                    )?;
                    self.push_event(&parent_id, "review_opened", "", now);
                }
                None => {
                    if let Some(parent) = self.tasks.get_mut(&parent_id) {
                        if parent.state == State::Reviewing {
                            parent.state = State::NeedsDecision;
                            parent.decision_reason = Some("no_reviewer".to_string());
                            parent.bump(now);
                        }
                    }
                    self.push_event(&parent_id, "pack_done", "", now);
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
    use crate::{AttachPage, Evidence, Fence, StartTask, Verdict, PACK_TIMEOUT_SECONDS};

    #[test]
    fn work_submit_no_reviewer_goes_needs_decision() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let ev = Evidence::new()
            .summary("完成")
            .unwrap()
            .branch("feat/x")
            .unwrap();
        s.submit_work(&id, "dev1", ev, Fence::new(), 300).unwrap();
        let t = s.get(&id).unwrap();
        assert_eq!(t.state(), State::NeedsDecision);
        assert_eq!(t.decision_reason(), Some("no_reviewer"));
        assert_eq!(t.branch(), Some("feat/x"));
    }

    #[test]
    fn work_submit_evidence_gate() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", None, 200).unwrap();
        // No summary, no refs -> 422.
        let err = s
            .submit_work(&id, "dev1", Evidence::new(), Fence::new(), 300)
            .unwrap_err();
        assert_eq!(err.code(), "evidence_required");
        assert_eq!(err.status(), 422);
        // Summary but no branch/commit/pr -> 422.
        let ev = Evidence::new().summary("做完了").unwrap();
        let err = s
            .submit_work(&id, "dev1", ev, Fence::new(), 300)
            .unwrap_err();
        assert_eq!(err.code(), "evidence_required");
        // Bad commit format rejected at construction.
        assert!(Evidence::new().commit_sha("xyz!").is_err());
        assert!(Evidence::new().pr_url("ftp://x").is_err());
        assert!(Evidence::new().branch("-bad").is_err());
    }

    #[test]
    fn work_submit_with_reviewer_opens_review_subtask() {
        let mut s = svc();
        let id = s
            .start_task(
                StartTask::new("dev1", "g", "proj1")
                    .unwrap()
                    .reviewer("rev1")
                    .unwrap(),
                100,
            )
            .unwrap();
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let ev = Evidence::new()
            .summary("完成")
            .unwrap()
            .commit_sha("abc1234")
            .unwrap();
        s.submit_work(&id, "dev1", ev, Fence::new(), 300).unwrap();
        assert_eq!(s.get(&id).unwrap().state(), State::Reviewing);
        let review = s
            .list_all()
            .into_iter()
            .find(|t| t.kind() == Kind::Review)
            .unwrap()
            .clone();
        assert_eq!(review.parent_id(), Some(id.as_str()));
        assert_eq!(review.assignee_id(), "rev1");
        assert!(s.event_kinds(&id).contains(&"review_opened"));
    }

    #[test]
    fn verdict_approve_marks_parent_approved() {
        let mut s = svc();
        let id = s
            .start_task(
                StartTask::new("dev1", "g", "proj1")
                    .unwrap()
                    .reviewer("rev1")
                    .unwrap(),
                100,
            )
            .unwrap();
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let ev = Evidence::new()
            .summary("完成")
            .unwrap()
            .branch("feat/x")
            .unwrap();
        s.submit_work(&id, "dev1", ev, Fence::new(), 300).unwrap();
        let review_id = s
            .list_all()
            .into_iter()
            .find(|t| t.kind() == Kind::Review)
            .unwrap()
            .task_id()
            .to_string();
        s.claim_task(&review_id, "rev1", None, 400).unwrap();
        s.submit_verdict(
            &review_id,
            "rev1",
            Verdict::Approve,
            None,
            Fence::new(),
            500,
        )
        .unwrap();
        assert_eq!(s.get(&review_id).unwrap().state(), State::Done);
        assert_eq!(s.get(&id).unwrap().state(), State::Approved);
        assert!(s.event_kinds(&id).contains(&"approved"));
    }

    #[test]
    fn verdict_changes_requested_requeues_with_reservation() {
        let mut s = svc();
        let id = s
            .start_task(
                StartTask::new("dev1", "g", "proj1")
                    .unwrap()
                    .reviewer("rev1")
                    .unwrap(),
                100,
            )
            .unwrap();
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let ev = Evidence::new()
            .summary("完成")
            .unwrap()
            .branch("feat/x")
            .unwrap();
        s.submit_work(&id, "dev1", ev, Fence::new(), 300).unwrap();
        let review_id = s
            .list_all()
            .into_iter()
            .find(|t| t.kind() == Kind::Review)
            .unwrap()
            .task_id()
            .to_string();
        s.claim_task(&review_id, "rev1", None, 400).unwrap();
        // changes_requested requires feedback.
        let err = s
            .submit_verdict(
                &review_id,
                "rev1",
                Verdict::ChangesRequested,
                None,
                Fence::new(),
                500,
            )
            .unwrap_err();
        assert_eq!(err.code(), "evidence_required");

        s.submit_verdict(
            &review_id,
            "rev1",
            Verdict::ChangesRequested,
            Some("还差异常处理"),
            Fence::new(),
            500,
        )
        .unwrap();
        let parent = s.get(&id).unwrap();
        assert_eq!(parent.state(), State::Queued);
        assert_eq!(parent.round(), 2);
        assert_eq!(parent.reserved_for_id(), Some("dev1"));
        assert_eq!(parent.reserved_until(), 500 + LEASE_SECONDS);
        assert!(s.event_kinds(&id).contains(&"changes_requested"));

        // Reservation blocks dev2-style claimants; dev1 can claim.
        s.claim_task(&id, "dev1", None, 600).unwrap();
        assert_eq!(s.get(&id).unwrap().state(), State::Claimed);
    }

    #[test]
    fn verdict_changes_requested_at_max_rounds_escalates() {
        let mut s = svc();
        let id = s
            .start_task(
                StartTask::new("dev1", "g", "proj1")
                    .unwrap()
                    .reviewer("rev1")
                    .unwrap(),
                100,
            )
            .unwrap();
        // Force max_rounds = round by claiming through two rework cycles is
        // long; instead drive round up via direct requeue loop below.
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let mut now = 300u64;
        for round in 1..=3u32 {
            let ev = Evidence::new()
                .summary(format!("第{round}轮完成"))
                .unwrap()
                .branch("feat/x")
                .unwrap();
            s.submit_work(&id, "dev1", ev, Fence::new(), now).unwrap();
            now += 100;
            let review_id = s
                .list_all()
                .into_iter()
                .rfind(|t| t.kind() == Kind::Review && t.state() == State::Queued)
                .unwrap()
                .task_id()
                .to_string();
            s.claim_task(&review_id, "rev1", None, now).unwrap();
            now += 100;
            s.submit_verdict(
                &review_id,
                "rev1",
                Verdict::ChangesRequested,
                Some("不行"),
                Fence::new(),
                now,
            )
            .unwrap();
            now += 100;
            if s.get(&id).unwrap().state() == State::Queued {
                s.claim_task(&id, "dev1", None, now).unwrap();
                now += 100;
            }
        }
        let parent = s.get(&id).unwrap();
        assert_eq!(parent.state(), State::NeedsDecision);
        assert_eq!(parent.decision_reason(), Some("rounds_exceeded"));
    }

    #[test]
    fn misuse_guards_reject_cross_kind_submit() {
        let mut s = svc();
        let id = s
            .start_task(
                StartTask::new("dev1", "g", "proj1")
                    .unwrap()
                    .reviewer("rev1")
                    .unwrap(),
                100,
            )
            .unwrap();
        s.claim_task(&id, "dev1", None, 200).unwrap();
        // Work task with a verdict -> use_submit_for_work_tasks.
        let err = s
            .submit_verdict(&id, "dev1", Verdict::Approve, None, Fence::new(), 300)
            .unwrap_err();
        assert_eq!(err.code(), "use_submit_for_work_tasks");

        let ev = Evidence::new()
            .summary("完成")
            .unwrap()
            .branch("feat/x")
            .unwrap();
        s.submit_work(&id, "dev1", ev, Fence::new(), 300).unwrap();
        let review_id = s
            .list_all()
            .into_iter()
            .find(|t| t.kind() == Kind::Review)
            .unwrap()
            .task_id()
            .to_string();
        s.claim_task(&review_id, "rev1", None, 400).unwrap();
        // Review task submitted as work evidence -> use_verdict_for_review_tasks.
        let ev = Evidence::new()
            .summary("x")
            .unwrap()
            .branch("feat/y")
            .unwrap();
        let err = s
            .submit_work(&review_id, "rev1", ev, Fence::new(), 500)
            .unwrap_err();
        assert_eq!(err.code(), "use_verdict_for_review_tasks");
    }

    #[test]
    fn pack_flow_opens_review_on_final_page() {
        let mut s = svc();
        s.set_has_pack_agent(true);
        let id = s
            .start_task(
                StartTask::new("dev1", "g", "proj1")
                    .unwrap()
                    .reviewer("rev1")
                    .unwrap(),
                100,
            )
            .unwrap();
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let ev = Evidence::new()
            .summary("完成")
            .unwrap()
            .branch("feat/x")
            .unwrap();
        s.submit_work(&id, "dev1", ev, Fence::new(), 300).unwrap();
        assert_eq!(s.get(&id).unwrap().state(), State::Reviewing);
        let pack_id = s
            .list_all()
            .into_iter()
            .find(|t| t.kind() == Kind::Pack)
            .unwrap()
            .task_id()
            .to_string();
        // Pack assignee is the submitter in this layer (host may reassign).
        s.claim_task(&pack_id, "dev1", None, 400).unwrap();
        s.attach_delivery_page(
            &pack_id,
            "dev1",
            AttachPage::new(1, 2, "第一页").unwrap(),
            500,
        )
        .unwrap();
        assert_eq!(s.get(&pack_id).unwrap().state(), State::Claimed);
        s.attach_delivery_page(
            &pack_id,
            "dev1",
            AttachPage::new(2, 2, "第二页").unwrap(),
            600,
        )
        .unwrap();
        assert_eq!(s.get(&pack_id).unwrap().state(), State::Done);
        assert!(s.list_all().iter().any(|t| t.kind() == Kind::Review));
        assert!(s.event_kinds(&id).contains(&"review_opened"));
    }

    #[test]
    fn pack_timeout_sweep_opens_review_directly() {
        let mut s = svc();
        s.set_has_pack_agent(true);
        let id = s
            .start_task(
                StartTask::new("dev1", "g", "proj1")
                    .unwrap()
                    .reviewer("rev1")
                    .unwrap(),
                100,
            )
            .unwrap();
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let ev = Evidence::new()
            .summary("完成")
            .unwrap()
            .branch("feat/x")
            .unwrap();
        s.submit_work(&id, "dev1", ev, Fence::new(), 300).unwrap();
        // Pack subtask created at t=300; sweep past the 30-min timeout.
        s.expire_leases(300 + PACK_TIMEOUT_SECONDS + 1);
        assert!(s
            .list_all()
            .iter()
            .any(|t| t.kind() == Kind::Pack && t.state() == State::Cancelled));
        assert!(s.list_all().iter().any(|t| t.kind() == Kind::Review));
        assert!(s.event_kinds(&id).contains(&"pack_skipped"));
    }

    #[test]
    fn attach_page_bounds_and_total_immutability() {
        let mut s = svc();
        s.set_has_pack_agent(true);
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let ev = Evidence::new()
            .summary("完成")
            .unwrap()
            .branch("feat/x")
            .unwrap();
        s.submit_work(&id, "dev1", ev, Fence::new(), 300).unwrap();
        let pack_id = s
            .list_all()
            .into_iter()
            .find(|t| t.kind() == Kind::Pack)
            .unwrap()
            .task_id()
            .to_string();
        s.claim_task(&pack_id, "dev1", None, 400).unwrap();
        let err = s
            .attach_delivery_page(&pack_id, "dev1", AttachPage::new(3, 2, "x").unwrap(), 500)
            .unwrap_err();
        assert_eq!(err.code(), "platform_error");
        s.attach_delivery_page(&pack_id, "dev1", AttachPage::new(1, 3, "x").unwrap(), 500)
            .unwrap();
        let err = s
            .attach_delivery_page(&pack_id, "dev1", AttachPage::new(2, 4, "x").unwrap(), 600)
            .unwrap_err();
        assert_eq!(err.code(), "platform_error");
    }
}
