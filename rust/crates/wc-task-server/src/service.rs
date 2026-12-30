//! The in-memory [`TaskService`] ledger: construction, agent registry,
//! audit events, read projections, internal helpers (fencing and
//! action idempotency), dispatch (`start_task`), and the owner
//! operations (`decide_task` / `update_task` / `withdraw_task` /
//! `reopen_task` / `ui_delete_task` / `list_my_tasks`). Claim/lease
//! methods live in `lease`; submit/review methods live in
//! `review`.

use std::collections::HashMap;

use wc_task_core::{transition, Kind, State};

use crate::types::{
    derive_title, validate_id, validate_len, ActionKey, DispatchFingerprint, DispatchKey, Fence,
    Result, StartTask, TaskError, TaskEvent, TaskRecord, UpdateTask, DEFAULT_MAX_ROUNDS,
    LEASE_SECONDS, MAX_PROGRESS_CHARS,
};

/// Parameters for the internal record constructor.
struct NewRecord<'a> {
    task_id: String,
    kind: Kind,
    parent_id: Option<String>,
    project_id: &'a str,
    channel_id: Option<&'a str>,
    title: String,
    goal: &'a str,
    assignee_id: &'a str,
    reviewer_id: Option<&'a str>,
    now: u64,
}

/// In-memory task-dispatch service. The host owns persistence, transport
/// and the registered-agent directory (`known_agents`); this layer owns
/// types, validation, the state machine application, leases and
/// idempotency. Methods take `now` (epoch seconds) explicitly.
#[derive(Debug, Clone)]
pub struct TaskService {
    pub(crate) tasks: HashMap<String, TaskRecord>,
    pub(crate) order: Vec<String>,
    pub(crate) events: Vec<TaskEvent>,
    pub(crate) dispatch_index: HashMap<DispatchKey, (String, DispatchFingerprint)>,
    pub(crate) action_index: HashMap<ActionKey, (String, String)>,
    pub(crate) known_agents: Vec<String>,
    pub(crate) has_pack_agent: bool,
    pub(crate) next_seq: u64,
}

impl Default for TaskService {
    fn default() -> Self {
        Self::new()
    }
}

impl TaskService {
    pub fn new() -> Self {
        Self {
            tasks: HashMap::new(),
            order: Vec::new(),
            events: Vec::new(),
            dispatch_index: HashMap::new(),
            action_index: HashMap::new(),
            known_agents: Vec::new(),
            has_pack_agent: false,
            next_seq: 1,
        }
    }

    /// Register an agent id allowed to be assignee / reviewer.
    pub fn register_agent(&mut self, agent_id: &str) -> Result<()> {
        validate_id("agent_id", agent_id)?;
        if !self.known_agents.iter().any(|a| a == agent_id) {
            self.known_agents.push(agent_id.to_string());
        }
        Ok(())
    }

    /// Whether a pack-role agent exists (drives the pack-subtask branch).
    pub fn set_has_pack_agent(&mut self, has_pack_agent: bool) {
        self.has_pack_agent = has_pack_agent;
    }

    pub fn has_pack_agent(&self) -> bool {
        self.has_pack_agent
    }

    fn require_agent(&self, agent_id: &str) -> Result<()> {
        if self.known_agents.iter().any(|a| a == agent_id) {
            Ok(())
        } else {
            Err(TaskError::platform(format!("Agent 不存在：{agent_id}")))
        }
    }

    fn next_task_id(&mut self) -> String {
        let id = format!("task_{:06}", self.next_seq);
        self.next_seq += 1;
        id
    }

    pub(crate) fn push_event(&mut self, task_id: &str, kind: &'static str, text: &str, now: u64) {
        self.events.push(TaskEvent {
            task_id: task_id.to_string(),
            kind,
            text: text.to_string(),
            at: now,
        });
    }

    /// All audit events in append order.
    pub fn events(&self) -> &[TaskEvent] {
        &self.events
    }

    /// Event kinds recorded for one task, in order.
    pub fn event_kinds(&self, task_id: &str) -> Vec<&'static str> {
        self.events
            .iter()
            .filter(|e| e.task_id == task_id)
            .map(|e| e.kind)
            .collect()
    }

    /// Look up a task by id (owner view; includes soft-deleted rows).
    pub fn get(&self, task_id: &str) -> Option<&TaskRecord> {
        self.tasks.get(task_id)
    }

    /// All tasks in creation order (includes soft-deleted rows).
    pub fn list_all(&self) -> Vec<&TaskRecord> {
        self.order
            .iter()
            .filter_map(|id| self.tasks.get(id))
            .collect()
    }

    /// Non-deleted tasks in creation (FIFO) order.
    pub fn list_visible(&self) -> Vec<&TaskRecord> {
        self.list_all()
            .into_iter()
            .filter(|t| !t.is_deleted())
            .collect()
    }

    // -- internal helpers ---------------------------------------------------

    pub(crate) fn task_mut(&mut self, task_id: &str) -> Result<&mut TaskRecord> {
        self.tasks.get_mut(task_id).ok_or_else(TaskError::not_found)
    }

    /// Fencing, contract order: stale_version first, then stale_attempt.
    /// A missing expected_version is only an error where the caller marks
    /// it mandatory (`update_task`); elsewhere it is simply not checked.
    pub(crate) fn check_fence(
        task: &TaskRecord,
        fence: Fence,
        expected_version_required: bool,
    ) -> Result<()> {
        match fence.expected_version_value() {
            Some(v) => {
                if v != task.version {
                    return Err(TaskError::stale_version());
                }
            }
            None if expected_version_required => {
                return Err(TaskError::platform("expected_version 必填"));
            }
            None => {}
        }
        if let Some(attempt) = fence.attempt_id_value() {
            if task.attempt_id.as_deref() != Some(attempt) {
                return Err(TaskError::stale_attempt());
            }
        }
        Ok(())
    }

    /// Action idempotency: a replay by the caller that first applied the
    /// action returns the recorded task id without re-applying. A replay
    /// under a different caller is treated as invisible (`task_not_found`)
    /// so an idempotency key alone can never leak or claim a task.
    /// A fresh key records (task id, caller id) after a successful apply.
    pub(crate) fn action_replay(&self, key: &ActionKey, caller_id: &str) -> Result<Option<String>> {
        match self.action_index.get(key) {
            None => Ok(None),
            Some((task_id, recorded_caller)) if recorded_caller == caller_id => {
                Ok(Some(task_id.clone()))
            }
            Some(_) => Err(TaskError::not_found()),
        }
    }

    pub(crate) fn action_record(&mut self, key: ActionKey, task_id: &str, caller_id: &str) {
        self.action_index
            .insert(key, (task_id.to_string(), caller_id.to_string()));
    }

    /// Drop every idempotency record for a task (all epochs, all
    /// attempts). Used on reassign so a previous assignee's attempt_id
    /// can never replay a recorded success afterwards.
    fn action_clear_task(&mut self, task_id: &str) {
        self.action_index.retain(|key, _| key.task_id() != task_id);
    }

    fn make_record(&self, p: NewRecord<'_>) -> TaskRecord {
        TaskRecord {
            task_id: p.task_id,
            kind: p.kind,
            parent_id: p.parent_id,
            project_id: p.project_id.to_string(),
            channel_id: p.channel_id.map(str::to_string),
            title: p.title,
            goal: p.goal.to_string(),
            state: State::Queued,
            round: 1,
            max_rounds: DEFAULT_MAX_ROUNDS,
            epoch: 1,
            version: 1,
            assignee_id: p.assignee_id.to_string(),
            reviewer_id: p.reviewer_id.map(str::to_string),
            claimed_by_id: None,
            reserved_for_id: None,
            reserved_until: 0,
            lease_until: 0,
            summary: None,
            branch: None,
            commit_sha: None,
            pr_url: None,
            verdict: None,
            feedback: None,
            decision_reason: None,
            delivery_total_pages: 0,
            delivery_pages: 0,
            delivery_truncated: false,
            delivery_bytes: 0,
            attempt_id: None,
            deleted_at: 0,
            deleted_by: None,
            created_at: p.now,
            updated_at: p.now,
        }
    }

    fn insert(&mut self, record: TaskRecord) {
        self.order.push(record.task_id.clone());
        self.tasks.insert(record.task_id.clone(), record);
    }

    /// Open a subtask (review / pack) under a work parent.
    pub(crate) fn open_subtask(
        &mut self,
        parent_id: &str,
        kind: Kind,
        assignee_id: &str,
        goal: &str,
        now: u64,
    ) -> Result<String> {
        let (project_id, channel_id, reviewer_id, title) = {
            let parent = self.tasks.get(parent_id).ok_or_else(TaskError::not_found)?;
            (
                parent.project_id.clone(),
                parent.channel_id.clone(),
                parent.reviewer_id.clone(),
                format!("{}（{}）", parent.title, kind_label(kind)),
            )
        };
        let id = self.next_task_id();
        let record = self.make_record(NewRecord {
            task_id: id.clone(),
            kind,
            parent_id: Some(parent_id.to_string()),
            project_id: &project_id,
            channel_id: channel_id.as_deref(),
            title,
            goal,
            assignee_id,
            reviewer_id: reviewer_id.as_deref(),
            now,
        });
        self.insert(record);
        Ok(id)
    }

    // -- dispatch -----------------------------------------------------------

    /// `start_task`: create a queued work task. Idempotency scope is
    /// `(channel_id, idempotency_key)`; same scope + same content returns
    /// the existing task, same key + different content conflicts.
    pub fn start_task(&mut self, req: StartTask, now: u64) -> Result<String> {
        self.require_agent(req.agent_id())?;
        if let Some(reviewer) = req.reviewer_id() {
            self.require_agent(reviewer)?;
        }
        let title = derive_title(req.title_value(), req.goal())?;

        let dispatch_key = match req.idempotency_key_value() {
            Some(key) => Some(DispatchKey::new(req.channel_id(), key)?),
            None => None,
        };
        let fingerprint = DispatchFingerprint {
            agent_id: req.agent_id().to_string(),
            goal: req.goal().to_string(),
            project_id: req.project_id().to_string(),
            reviewer_id: req.reviewer_id().map(str::to_string),
            title: title.clone(),
        };
        if let Some(key) = &dispatch_key {
            if let Some((existing_id, existing_fp)) = self.dispatch_index.get(key) {
                if *existing_fp == fingerprint {
                    return Ok(existing_id.clone());
                }
                return Err(TaskError::idempotency_conflict());
            }
        }

        let task_id = self.next_task_id();
        let record = self.make_record(NewRecord {
            task_id: task_id.clone(),
            kind: Kind::Work,
            parent_id: None,
            project_id: req.project_id(),
            channel_id: req.channel_id(),
            title,
            goal: req.goal(),
            assignee_id: req.agent_id(),
            reviewer_id: req.reviewer_id(),
            now,
        });
        self.insert(record);
        if let Some(key) = dispatch_key {
            self.dispatch_index
                .insert(key, (task_id.clone(), fingerprint));
        }
        self.push_event(&task_id, "created", "", now);
        Ok(task_id)
    }
}

impl TaskService {
    /// `decide_task`: owner decision on a needs_decision work task.
    pub fn decide_task(&mut self, task_id: &str, done: bool, fence: Fence, now: u64) -> Result<()> {
        validate_id("task_id", task_id)?;
        let (kind, state) = {
            let task = self.tasks.get(task_id).ok_or_else(TaskError::not_found)?;
            if task.is_deleted() {
                return Err(TaskError::not_found());
            }
            Self::check_fence(task, fence, false)?;
            (task.kind, task.state)
        };
        if kind != Kind::Work {
            return Err(TaskError::platform("只有工作任务可以做决定"));
        }
        let action = if done {
            "decide_task done"
        } else {
            "decide_task cancel"
        };
        let next = transition(kind, Some(state), action).ok_or_else(|| TaskError::state(state))?;
        let task = self.task_mut(task_id)?;
        task.state = next;
        task.clear_lease();
        task.bump(now);
        self.push_event(
            task_id,
            "decided",
            if done { "done" } else { "cancel" },
            now,
        );
        Ok(())
    }

    // -- owner operations -----------------------------------------------------

    /// `update_task`: content edit (state unchanged) or reassign (back to
    /// queued, claimer/lease cleared, reserved for the new assignee,
    /// epoch incremented and the task's action idempotency records
    /// cleared).
    /// `expected_version` is mandatory; channel_id is immutable.
    pub fn update_task(
        &mut self,
        task_id: &str,
        fence: Fence,
        upd: UpdateTask,
        now: u64,
    ) -> Result<()> {
        validate_id("task_id", task_id)?;
        let title = upd.title_value();
        let goal = upd.goal_value();
        let reviewer_id = upd.reviewer_value();
        let new_assignee = upd.new_assignee_value();
        let channel_id = upd.channel_id_value();
        if let Some(Some(r)) = reviewer_id {
            self.require_agent(r)?;
        }
        if let Some(a) = new_assignee {
            self.require_agent(a)?;
        }
        let (kind, state, current_channel) = {
            let task = self.tasks.get(task_id).ok_or_else(TaskError::not_found)?;
            if task.is_deleted() {
                return Err(TaskError::not_found());
            }
            Self::check_fence(task, fence, true)?;
            (task.kind, task.state, task.channel_id.clone())
        };
        if let Some(c) = channel_id {
            if current_channel.as_deref() != Some(c) {
                return Err(TaskError::platform("channel_id 不可更改"));
            }
        }
        let reassign = new_assignee.is_some();
        let action = if reassign {
            "update_task (reassign)"
        } else {
            "update_task (content)"
        };
        let next = transition(kind, Some(state), action).ok_or_else(|| TaskError::state(state))?;

        let task = self.task_mut(task_id)?;
        task.state = next;
        if let Some(t) = title {
            task.title = t.to_string();
        }
        if let Some(g) = goal {
            task.goal = g.to_string();
        }
        if let Some(r) = reviewer_id {
            task.reviewer_id = r.map(str::to_string);
        }
        if let Some(a) = new_assignee {
            task.assignee_id = a.to_string();
            task.clear_lease();
            task.reserved_for_id = Some(a.to_string());
            task.reserved_until = now.saturating_add(LEASE_SECONDS);
            // Reassign starts a fresh idempotency namespace: bump the
            // epoch and drop every recorded action for this task so
            // the previous assignee's attempt_ids cannot replay.
            // Content-only edits keep epoch and index untouched.
            task.epoch += 1;
        }
        task.bump(now);
        if reassign {
            self.action_clear_task(task_id);
        }
        self.push_event(
            task_id,
            if reassign { "reassigned" } else { "updated" },
            "",
            now,
        );
        Ok(())
    }

    /// `withdraw_task`: cancel an open work task and its open subtasks.
    /// Repeating on an already-cancelled task is an idempotent success
    /// (no version bump, no event).
    pub fn withdraw_task(&mut self, task_id: &str, reason: Option<&str>, now: u64) -> Result<()> {
        validate_id("task_id", task_id)?;
        if let Some(r) = reason {
            validate_len("reason", r, MAX_PROGRESS_CHARS)?;
        }
        let (kind, state) = {
            let task = self.tasks.get(task_id).ok_or_else(TaskError::not_found)?;
            if task.is_deleted() {
                return Err(TaskError::not_found());
            }
            (task.kind, task.state)
        };
        if kind != Kind::Work {
            return Err(TaskError::platform("只有工作任务可以撤销"));
        }
        if state == State::Cancelled {
            return Ok(());
        }
        let next = transition(kind, Some(state), "withdraw_task")
            .ok_or_else(|| TaskError::state(state))?;

        // Cancel open subtasks first (event withdrawn on each).
        let children: Vec<String> = self
            .order
            .iter()
            .filter(|id| {
                self.tasks[*id].parent_id.as_deref() == Some(task_id)
                    && !wc_task_core::is_terminal(self.tasks[*id].state)
            })
            .cloned()
            .collect();
        for child_id in children {
            if let Some(child) = self.tasks.get_mut(&child_id) {
                child.state = State::Cancelled;
                child.clear_lease();
                child.bump(now);
            }
            self.push_event(&child_id, "withdrawn", reason.unwrap_or_default(), now);
        }

        let task = self.task_mut(task_id)?;
        task.state = next;
        task.clear_lease();
        task.clear_reservation();
        task.bump(now);
        self.push_event(task_id, "withdrawn", reason.unwrap_or_default(), now);
        Ok(())
    }

    /// `reopen_task`: terminal work task back to queued; round resets to
    /// 1, epoch increments (fresh idempotency namespace), delivery and
    /// verdict fields cleared, original assignee/reviewer/channel kept.
    pub fn reopen_task(&mut self, task_id: &str, now: u64) -> Result<()> {
        validate_id("task_id", task_id)?;
        let (kind, state) = {
            let task = self.tasks.get(task_id).ok_or_else(TaskError::not_found)?;
            if task.is_deleted() {
                return Err(TaskError::not_found());
            }
            (task.kind, task.state)
        };
        if kind != Kind::Work {
            return Err(TaskError::platform("只有工作任务可以重开"));
        }
        let next =
            transition(kind, Some(state), "reopen_task").ok_or_else(|| TaskError::state(state))?;
        let task = self.task_mut(task_id)?;
        let snapshot = format!(
            "上一轮：state={} round={} verdict={} summary={}",
            state.as_str(),
            task.round,
            task.verdict.map(|v| v.as_str()).unwrap_or("-"),
            task.summary.as_deref().unwrap_or("-")
        );
        task.state = next;
        task.round = 1;
        task.epoch += 1;
        task.verdict = None;
        task.feedback = None;
        task.summary = None;
        task.branch = None;
        task.commit_sha = None;
        task.pr_url = None;
        task.decision_reason = None;
        task.clear_lease();
        task.clear_reservation();
        task.delivery_total_pages = 0;
        task.delivery_pages = 0;
        task.delivery_truncated = false;
        task.delivery_bytes = 0;
        task.bump(now);
        self.push_event(task_id, "reopened", &snapshot, now);
        Ok(())
    }

    /// `ui_delete_task` (soft delete): terminal work tasks only; sets the
    /// tombstone fields, state unchanged. Lists exclude the task.
    pub fn ui_delete_task(
        &mut self,
        task_id: &str,
        caller_id: &str,
        creator_or_owner: bool,
        now: u64,
    ) -> Result<()> {
        validate_id("task_id", task_id)?;
        validate_id("caller_id", caller_id)?;
        let task = self.tasks.get(task_id).ok_or_else(TaskError::not_found)?;
        if task.is_deleted() {
            return Err(TaskError::not_found());
        }
        if !creator_or_owner {
            return Err(TaskError::forbidden());
        }
        if task.kind != Kind::Work {
            return Err(TaskError::platform("只有工作任务可以删除"));
        }
        if !wc_task_core::is_terminal(task.state) {
            return Err(TaskError::not_terminal());
        }
        let task = self.task_mut(task_id)?;
        task.deleted_at = now;
        task.deleted_by = Some(caller_id.to_string());
        task.bump(now);
        self.push_event(task_id, "deleted", "", now);
        Ok(())
    }

    /// `list_my_tasks` projection: tasks assigned to or claimed by the
    /// caller, in queued/claimed, FIFO. Runs the lease sweep first.
    pub fn list_my_tasks(&mut self, caller_id: &str, now: u64) -> Vec<String> {
        self.expire_leases(now);
        self.order
            .iter()
            .filter(|id| {
                let t = &self.tasks[*id];
                !t.is_deleted()
                    && matches!(t.state, State::Queued | State::Claimed)
                    && (t.assignee_id == caller_id || t.claimed_by_id.as_deref() == Some(caller_id))
            })
            .cloned()
            .collect()
    }
}

fn kind_label(kind: Kind) -> &'static str {
    match kind {
        Kind::Work => "工作任务",
        Kind::Review => "审查任务",
        Kind::Pack => "打包任务",
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::test_support::{start, svc};
    use crate::{Evidence, Fence, StartTask, UpdateTask};

    #[test]
    fn dispatch_creates_queued_work_task() {
        let mut s = svc();
        let id = start(&mut s, "做完登录页\n第二行", 100);
        let t = s.get(&id).unwrap();
        assert_eq!(t.kind(), Kind::Work);
        assert_eq!(t.state(), State::Queued);
        assert_eq!(t.title(), "做完登录页");
        assert_eq!(t.version(), 1);
        assert_eq!(t.round(), 1);
        assert_eq!(t.epoch(), 1);
        assert_eq!(s.event_kinds(&id), vec!["created"]);
    }

    #[test]
    fn dispatch_requires_registered_agents() {
        let mut s = svc();
        let err = s
            .start_task(StartTask::new("ghost", "g", "p").unwrap(), 100)
            .unwrap_err();
        assert_eq!(err.code(), "platform_error");
        let err = s
            .start_task(
                StartTask::new("dev1", "g", "p")
                    .unwrap()
                    .reviewer("ghost")
                    .unwrap(),
                100,
            )
            .unwrap_err();
        assert_eq!(err.code(), "platform_error");
    }

    #[test]
    fn dispatch_idempotency_replay_and_conflict() {
        let mut s = svc();
        let req = || {
            StartTask::new("dev1", "目标", "proj1")
                .unwrap()
                .channel("ch1")
                .unwrap()
                .idempotency_key("k1")
                .unwrap()
        };
        let a = s.start_task(req(), 100).unwrap();
        let b = s.start_task(req(), 200).unwrap();
        assert_eq!(a, b);
        assert_eq!(s.list_all().len(), 1);

        let conflict = StartTask::new("dev1", "不同目标", "proj1")
            .unwrap()
            .channel("ch1")
            .unwrap()
            .idempotency_key("k1")
            .unwrap();
        let err = s.start_task(conflict, 300).unwrap_err();
        assert_eq!(err.code(), "idempotency_conflict");
        assert_eq!(err.status(), 409);

        // Same key under a different channel is a different scope.
        let other = StartTask::new("dev1", "目标", "proj1")
            .unwrap()
            .channel("ch2")
            .unwrap()
            .idempotency_key("k1")
            .unwrap();
        let c = s.start_task(other, 400).unwrap();
        assert_ne!(a, c);
    }

    #[test]
    fn decide_done_and_cancel() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", None, 200).unwrap();
        s.release_task(&id, "dev1", None, Fence::new(), 300)
            .unwrap();
        s.decide_task(&id, true, Fence::new(), 400).unwrap();
        assert_eq!(s.get(&id).unwrap().state(), State::Done);
        assert!(s.event_kinds(&id).contains(&"decided"));
    }

    #[test]
    fn update_task_requires_expected_version_and_bumps() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        // Missing expected_version -> platform_error.
        let err = s
            .update_task(
                &id,
                Fence::new(),
                UpdateTask::new().title("新标题").unwrap(),
                200,
            )
            .unwrap_err();
        assert_eq!(err.code(), "platform_error");
        // Stale version -> stale_version (checked before anything else).
        let err = s
            .update_task(
                &id,
                Fence::new().expected_version(99),
                UpdateTask::new().title("新标题").unwrap(),
                200,
            )
            .unwrap_err();
        assert_eq!(err.code(), "stale_version");

        let v = s.get(&id).unwrap().version();
        s.update_task(
            &id,
            Fence::new().expected_version(v),
            UpdateTask::new().title("新标题").unwrap(),
            200,
        )
        .unwrap();
        let t = s.get(&id).unwrap();
        assert_eq!(t.title(), "新标题");
        assert_eq!(t.version(), v + 1);
        assert_eq!(t.state(), State::Queued);
        assert!(s.event_kinds(&id).contains(&"updated"));
    }

    #[test]
    fn update_task_reassign_reserves_for_new_assignee() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.claim_task(&id, "dev1", None, 200).unwrap();
        let v = s.get(&id).unwrap().version();
        s.update_task(
            &id,
            Fence::new().expected_version(v),
            UpdateTask::new().new_assignee("dev2").unwrap(),
            300,
        )
        .unwrap();
        let t = s.get(&id).unwrap();
        assert_eq!(t.state(), State::Queued);
        assert_eq!(t.assignee_id(), "dev2");
        assert_eq!(t.claimed_by_id(), None);
        assert_eq!(t.reserved_for_id(), Some("dev2"));
        assert!(s.event_kinds(&id).contains(&"reassigned"));
        // New assignee can claim; old assignee no longer sees it.
        s.claim_task(&id, "dev2", None, 400).unwrap();
        assert_eq!(s.get(&id).unwrap().state(), State::Claimed);
    }

    #[test]
    fn update_task_channel_immutable() {
        let mut s = svc();
        let id = s
            .start_task(
                StartTask::new("dev1", "g", "proj1")
                    .unwrap()
                    .channel("ch1")
                    .unwrap(),
                100,
            )
            .unwrap();
        let v = s.get(&id).unwrap().version();
        let err = s
            .update_task(
                &id,
                Fence::new().expected_version(v),
                UpdateTask::new().channel_id("ch2").unwrap(),
                200,
            )
            .unwrap_err();
        assert_eq!(err.code(), "platform_error");
    }

    #[test]
    fn withdraw_cancels_open_subtasks_and_is_idempotent() {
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

        s.withdraw_task(&id, Some("先停"), 400).unwrap();
        assert_eq!(s.get(&id).unwrap().state(), State::Cancelled);
        assert_eq!(s.get(&review_id).unwrap().state(), State::Cancelled);
        assert!(s.event_kinds(&id).contains(&"withdrawn"));

        // Repeat withdraw on cancelled: idempotent success, no bump.
        let v = s.get(&id).unwrap().version();
        s.withdraw_task(&id, None, 500).unwrap();
        assert_eq!(s.get(&id).unwrap().version(), v);
    }

    #[test]
    fn reopen_resets_round_and_increments_epoch() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.withdraw_task(&id, None, 200).unwrap();
        assert_eq!(s.get(&id).unwrap().state(), State::Cancelled);
        s.reopen_task(&id, 300).unwrap();
        let t = s.get(&id).unwrap();
        assert_eq!(t.state(), State::Queued);
        assert_eq!(t.round(), 1);
        assert_eq!(t.epoch(), 2);
        assert_eq!(t.assignee_id(), "dev1");
        assert!(s.event_kinds(&id).contains(&"reopened"));

        // Reopen from a non-terminal state is rejected.
        let err = s.reopen_task(&id, 400).unwrap_err();
        assert_eq!(err.code(), "task_state_queued");
    }

    #[test]
    fn reopen_soft_deleted_task_returns_not_found() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        s.withdraw_task(&id, None, 200).unwrap();
        s.ui_delete_task(&id, "owner1", true, 300).unwrap();
        let before = s.get(&id).unwrap();
        assert_eq!(before.state(), State::Cancelled);
        assert!(before.is_deleted());
        let epoch = before.epoch();
        let deleted_at = before.deleted_at();

        let err = s.reopen_task(&id, 400).unwrap_err();
        assert_eq!(err.status(), 404);
        assert_eq!(err.code(), "task_not_found");

        let after = s.get(&id).unwrap();
        assert_eq!(after.state(), State::Cancelled);
        assert!(after.is_deleted());
        assert_eq!(after.epoch(), epoch);
        assert_eq!(after.deleted_at(), deleted_at);
        assert_eq!(after.deleted_by(), Some("owner1"));
        assert!(!s.event_kinds(&id).contains(&"reopened"));
    }

    #[test]
    fn soft_delete_only_terminal_and_owner() {
        let mut s = svc();
        let id = start(&mut s, "g", 100);
        // Non-terminal -> task_not_terminal.
        let err = s.ui_delete_task(&id, "owner1", true, 200).unwrap_err();
        assert_eq!(err.code(), "task_not_terminal");
        s.withdraw_task(&id, None, 200).unwrap();
        // Non-owner -> 403 task_forbidden.
        let err = s.ui_delete_task(&id, "intruder", false, 300).unwrap_err();
        assert_eq!(err.code(), "task_forbidden");
        assert_eq!(err.status(), 403);
        s.ui_delete_task(&id, "owner1", true, 300).unwrap();
        let t = s.get(&id).unwrap();
        assert!(t.is_deleted());
        assert_eq!(t.deleted_by(), Some("owner1"));
        assert_eq!(t.state(), State::Cancelled);
        assert!(s.list_visible().iter().all(|x| x.task_id() != id));
    }

    #[test]
    fn list_my_tasks_fifo_and_sweep() {
        let mut s = svc();
        let a = start(&mut s, "甲", 100);
        let b = start(&mut s, "乙", 200);
        let mine = s.list_my_tasks("dev1", 300);
        assert_eq!(mine, vec![a.clone(), b.clone()]);
        assert!(s.list_my_tasks("dev2", 300).is_empty());
        let _ = (a, b);
    }
}
