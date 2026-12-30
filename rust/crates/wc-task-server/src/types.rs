//! Service-layer types: contract constants, the error model, validation
//! helpers, idempotency keys, the task record, and the request /
//! evidence parameter types. Fields stay private behind read-only
//! accessors except where a sibling module needs `pub(crate)` access
//! to mutate a record through the service.

use std::fmt;

use wc_task_core::{Kind, State};

// ---------------------------------------------------------------------------
// Constants (contracts/spec.md §4.4)
// ---------------------------------------------------------------------------

/// Lease length in seconds (2 hours). Wall-clock based, persisted as-is.
pub const LEASE_SECONDS: u64 = 7200;
/// Maximum goal length in chars.
pub const MAX_GOAL_CHARS: usize = 20_000;
/// Maximum summary length in chars.
pub const MAX_SUMMARY_CHARS: usize = 8000;
/// Maximum progress text length in chars.
pub const MAX_PROGRESS_CHARS: usize = 2000;
/// Maximum delivery page length in chars.
pub const MAX_PAGE_CHARS: usize = 65_536;
/// Maximum total delivery size in bytes (2 MiB).
pub const MAX_DELIVERY_BYTES: usize = 2 * 1024 * 1024;
/// Maximum number of delivery pages.
pub const MAX_DELIVERY_PAGES: u32 = 200;
/// Default maximum review rounds.
pub const DEFAULT_MAX_ROUNDS: u32 = 3;
/// Pack tasks queued longer than this are skipped by the sweep (30 min).
pub const PACK_TIMEOUT_SECONDS: u64 = 1800;
/// Maximum title length in chars.
pub const MAX_TITLE_CHARS: usize = 100;
/// Maximum accepted length (bytes) for any identifier field.
pub const MAX_ID_LEN: usize = 128;
/// Maximum accepted length (chars) for an idempotency key.
pub const MAX_IDEMPOTENCY_KEY_CHARS: usize = 200;

// ---------------------------------------------------------------------------
// Error model (contracts/spec.md §4.5): {status, code, message}
// ---------------------------------------------------------------------------

/// Service-layer error. `status` follows the contract: 409 by default,
/// 404 for not-found / invisible, 422 for `evidence_required`, 403 for
/// `task_forbidden`. `code` is the stable machine code; `message` is
/// human-readable Chinese matching the baseline wording.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct TaskError {
    status: u16,
    code: String,
    message: String,
}

impl TaskError {
    fn new(status: u16, code: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            status,
            code: code.into(),
            message: message.into(),
        }
    }

    /// HTTP-style status (404 / 409 / 422 / 403).
    pub fn status(&self) -> u16 {
        self.status
    }

    /// Stable machine-readable error code.
    pub fn code(&self) -> &str {
        &self.code
    }

    /// Human-readable message.
    pub fn message(&self) -> &str {
        &self.message
    }

    /// 404 `task_not_found` — also used for tasks invisible to the caller.
    pub fn not_found() -> Self {
        Self::new(404, "task_not_found", "任务不存在")
    }

    /// 409 `platform_error` for plain validation failures.
    pub fn platform(message: impl Into<String>) -> Self {
        Self::new(409, "platform_error", message)
    }

    /// 409 `task_state_<state>` for an illegal source state.
    pub fn state(state: State) -> Self {
        Self::new(
            409,
            format!("task_state_{}", state.as_str()),
            format!("任务当前状态是{}，做不了这一步", state_label(state)),
        )
    }

    /// 409 `stale_version` — expected_version mismatch (checked first).
    pub fn stale_version() -> Self {
        Self::new(409, "stale_version", "任务版本已变化，请刷新后重试")
    }

    /// 409 `stale_attempt` — attempt fence mismatch, or lease expired.
    pub fn stale_attempt() -> Self {
        Self::new(409, "stale_attempt", "本次操作已过期，请重新领取后重试")
    }

    /// 409 `task_reserved` — rework reservation blocks this caller.
    pub fn reserved() -> Self {
        Self::new(409, "task_reserved", "该任务已预留给原执行人，暂不可领取")
    }

    /// 403 `task_forbidden` — e.g. soft-delete by a non-owner.
    pub fn forbidden() -> Self {
        Self::new(403, "task_forbidden", "无权操作该任务")
    }

    /// 409 `task_not_terminal` — soft delete requires a terminal task.
    pub fn not_terminal() -> Self {
        Self::new(409, "task_not_terminal", "任务尚未结束，不能删除")
    }

    /// 422 `evidence_required` — work submit without enough evidence.
    pub fn evidence_required() -> Self {
        Self::new(
            422,
            "evidence_required",
            "提交结果必须填写摘要，且 branch、commit_sha、pr_url 至少提供一个",
        )
    }

    /// 409 `idempotency_conflict` — same key, different payload.
    pub fn idempotency_conflict() -> Self {
        Self::new(
            409,
            "idempotency_conflict",
            "同一幂等键已用于不同的请求内容",
        )
    }

    /// 409 `<code>` with a custom message (misuse guards etc.).
    pub fn coded(code: &str, message: impl Into<String>) -> Self {
        Self::new(409, code, message)
    }
}

impl fmt::Display for TaskError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{} ({})", self.message, self.code)
    }
}

impl std::error::Error for TaskError {}

/// Canonical Chinese label per state, mirroring `states[].label`.
pub fn state_label(state: State) -> &'static str {
    match state {
        State::Queued => "等待接手",
        State::Claimed => "进行中",
        State::Reviewing => "待审核",
        State::Approved => "审查通过",
        State::NeedsDecision => "等你决定",
        State::Done => "完成",
        State::Cancelled => "已取消",
    }
}

pub type Result<T> = std::result::Result<T, TaskError>;

// ---------------------------------------------------------------------------
// Small validation helpers
// ---------------------------------------------------------------------------

pub(crate) fn validate_id(field: &'static str, value: &str) -> Result<()> {
    if value.is_empty() {
        return Err(TaskError::platform(format!("{field} 不能为空")));
    }
    if value.len() > MAX_ID_LEN {
        return Err(TaskError::platform(format!("{field} 过长")));
    }
    if value.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err(TaskError::platform(format!("{field} 含非法字符")));
    }
    Ok(())
}

pub(crate) fn validate_len(field: &'static str, value: &str, max_chars: usize) -> Result<()> {
    if value.chars().count() > max_chars {
        return Err(TaskError::platform(format!(
            "{field} 超过 {max_chars} 字上限"
        )));
    }
    Ok(())
}

fn validate_idempotency_key(key: &str) -> Result<()> {
    if key.is_empty() {
        return Err(TaskError::platform("idempotency_key 不能为空"));
    }
    if key.chars().count() > MAX_IDEMPOTENCY_KEY_CHARS {
        return Err(TaskError::platform("idempotency_key 过长"));
    }
    if key.chars().any(|c| c.is_control()) {
        return Err(TaskError::platform("idempotency_key 含非法字符"));
    }
    Ok(())
}

/// Derive the dispatch title: explicit title (trimmed, capped) or the
/// first line of the goal capped at [`MAX_TITLE_CHARS`].
pub(crate) fn derive_title(title: Option<&str>, goal: &str) -> Result<String> {
    let raw = match title {
        Some(t) if !t.trim().is_empty() => t.trim().to_string(),
        _ => goal.lines().next().unwrap_or_default().trim().to_string(),
    };
    if raw.is_empty() {
        return Err(TaskError::platform("title 或 goal 首行不能为空"));
    }
    validate_len("title", &raw, MAX_TITLE_CHARS)?;
    Ok(raw)
}

/// commit_sha must be 7–64 hex chars (contract evidence rule).
fn valid_commit_sha(s: &str) -> bool {
    (7..=64).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_hexdigit())
}

/// branch must be a plausible git ref: non-empty, no whitespace/control,
/// no leading `-` or `.`, no `..`, no trailing `.` or `/`.
fn valid_branch(s: &str) -> bool {
    !s.is_empty()
        && !s.starts_with('-')
        && !s.starts_with('.')
        && !s.ends_with('.')
        && !s.ends_with('/')
        && !s.contains("..")
        && !s.chars().any(|c| c.is_whitespace() || c.is_control())
}

/// pr_url must be an http(s) URL with a host part.
fn valid_pr_url(s: &str) -> bool {
    let rest = match s
        .strip_prefix("https://")
        .or_else(|| s.strip_prefix("http://"))
    {
        Some(r) => r,
        None => return false,
    };
    !rest.is_empty()
        && !rest.starts_with('/')
        && !s.chars().any(|c| c.is_whitespace() || c.is_control())
}

// ---------------------------------------------------------------------------
// Idempotency keys
// ---------------------------------------------------------------------------

/// Dispatch idempotency scope: `(channel_id, idempotency_key)`. A `None`
/// channel scopes to `(NULL, key)`, exactly as the contract pins it.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct DispatchKey {
    channel_id: Option<String>,
    key: String,
}

impl DispatchKey {
    pub fn new(channel_id: Option<&str>, key: &str) -> Result<Self> {
        if let Some(c) = channel_id {
            validate_id("channel_id", c)?;
        }
        validate_idempotency_key(key)?;
        Ok(Self {
            channel_id: channel_id.map(str::to_string),
            key: key.to_string(),
        })
    }

    pub fn channel_id(&self) -> Option<&str> {
        self.channel_id.as_deref()
    }

    pub fn key(&self) -> &str {
        &self.key
    }
}

/// Payload fingerprint for dispatch idempotency: same scope + same key +
/// same content replays the existing task; different content conflicts.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct DispatchFingerprint {
    pub(crate) agent_id: String,
    pub(crate) goal: String,
    pub(crate) project_id: String,
    pub(crate) reviewer_id: Option<String>,
    pub(crate) title: String,
}

/// Action idempotency scope: `(task_id, epoch, action, attempt_id)`.
/// The epoch segment isolates idempotency records across `reopen_task`.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct ActionKey {
    task_id: String,
    epoch: u64,
    action: &'static str,
    attempt_id: String,
}

impl ActionKey {
    pub fn new(task_id: &str, epoch: u64, action: &'static str, attempt_id: &str) -> Result<Self> {
        validate_id("task_id", task_id)?;
        validate_id("attempt_id", attempt_id)?;
        if epoch == 0 {
            return Err(TaskError::platform("epoch 不能为 0"));
        }
        Ok(Self {
            task_id: task_id.to_string(),
            epoch,
            action,
            attempt_id: attempt_id.to_string(),
        })
    }

    pub fn task_id(&self) -> &str {
        &self.task_id
    }

    pub fn epoch(&self) -> u64 {
        self.epoch
    }

    pub fn action(&self) -> &'static str {
        self.action
    }

    pub fn attempt_id(&self) -> &str {
        &self.attempt_id
    }
}

// ---------------------------------------------------------------------------
// Review verdict
// ---------------------------------------------------------------------------

/// Review verdict submitted on a review subtask.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Verdict {
    Approve,
    ChangesRequested,
}

impl Verdict {
    pub fn as_str(&self) -> &'static str {
        match self {
            Verdict::Approve => "approve",
            Verdict::ChangesRequested => "changes_requested",
        }
    }

    #[allow(clippy::should_implement_trait)]
    pub fn from_str(s: &str) -> Option<Verdict> {
        match s {
            "approve" => Some(Verdict::Approve),
            "changes_requested" => Some(Verdict::ChangesRequested),
            _ => None,
        }
    }
}

// ---------------------------------------------------------------------------
// Task record (fields private; read-only accessors)
// ---------------------------------------------------------------------------

/// One task-dispatch record. Constructed only by [`TaskService`](crate::TaskService); every
/// field is private and exposed through a read-only accessor.
#[derive(Debug, Clone)]
pub struct TaskRecord {
    pub(crate) task_id: String,
    pub(crate) kind: Kind,
    pub(crate) parent_id: Option<String>,
    pub(crate) project_id: String,
    pub(crate) channel_id: Option<String>,
    pub(crate) title: String,
    pub(crate) goal: String,
    pub(crate) state: State,
    pub(crate) round: u32,
    pub(crate) max_rounds: u32,
    pub(crate) epoch: u64,
    pub(crate) version: u64,
    pub(crate) assignee_id: String,
    pub(crate) reviewer_id: Option<String>,
    pub(crate) claimed_by_id: Option<String>,
    pub(crate) reserved_for_id: Option<String>,
    pub(crate) reserved_until: u64,
    pub(crate) lease_until: u64,
    pub(crate) summary: Option<String>,
    pub(crate) branch: Option<String>,
    pub(crate) commit_sha: Option<String>,
    pub(crate) pr_url: Option<String>,
    pub(crate) verdict: Option<Verdict>,
    pub(crate) feedback: Option<String>,
    pub(crate) decision_reason: Option<String>,
    pub(crate) delivery_total_pages: u32,
    pub(crate) delivery_pages: u32,
    pub(crate) delivery_truncated: bool,
    pub(crate) delivery_bytes: usize,
    pub(crate) attempt_id: Option<String>,
    pub(crate) deleted_at: u64,
    pub(crate) deleted_by: Option<String>,
    pub(crate) created_at: u64,
    pub(crate) updated_at: u64,
}

impl TaskRecord {
    pub fn task_id(&self) -> &str {
        &self.task_id
    }
    pub fn kind(&self) -> Kind {
        self.kind
    }
    pub fn parent_id(&self) -> Option<&str> {
        self.parent_id.as_deref()
    }
    pub fn project_id(&self) -> &str {
        &self.project_id
    }
    pub fn channel_id(&self) -> Option<&str> {
        self.channel_id.as_deref()
    }
    pub fn title(&self) -> &str {
        &self.title
    }
    pub fn goal(&self) -> &str {
        &self.goal
    }
    pub fn state(&self) -> State {
        self.state
    }
    pub fn round(&self) -> u32 {
        self.round
    }
    pub fn max_rounds(&self) -> u32 {
        self.max_rounds
    }
    pub fn epoch(&self) -> u64 {
        self.epoch
    }
    pub fn version(&self) -> u64 {
        self.version
    }
    pub fn assignee_id(&self) -> &str {
        &self.assignee_id
    }
    pub fn reviewer_id(&self) -> Option<&str> {
        self.reviewer_id.as_deref()
    }
    pub fn claimed_by_id(&self) -> Option<&str> {
        self.claimed_by_id.as_deref()
    }
    pub fn reserved_for_id(&self) -> Option<&str> {
        self.reserved_for_id.as_deref()
    }
    pub fn reserved_until(&self) -> u64 {
        self.reserved_until
    }
    pub fn lease_until(&self) -> u64 {
        self.lease_until
    }
    /// True while a claimed lease is still valid at `now`.
    pub fn lease_active(&self, now: u64) -> bool {
        self.state == State::Claimed && self.lease_until >= now
    }
    pub fn summary_value(&self) -> Option<&str> {
        self.summary.as_deref()
    }
    pub fn branch(&self) -> Option<&str> {
        self.branch.as_deref()
    }
    pub fn commit_sha_value(&self) -> Option<&str> {
        self.commit_sha.as_deref()
    }
    pub fn pr_url_value(&self) -> Option<&str> {
        self.pr_url.as_deref()
    }
    pub fn verdict(&self) -> Option<Verdict> {
        self.verdict
    }
    pub fn feedback(&self) -> Option<&str> {
        self.feedback.as_deref()
    }
    pub fn decision_reason(&self) -> Option<&str> {
        self.decision_reason.as_deref()
    }
    pub fn delivery_total_pages(&self) -> u32 {
        self.delivery_total_pages
    }
    pub fn delivery_pages(&self) -> u32 {
        self.delivery_pages
    }
    pub fn delivery_truncated(&self) -> bool {
        self.delivery_truncated
    }
    pub fn delivery_bytes(&self) -> usize {
        self.delivery_bytes
    }
    pub fn attempt_id(&self) -> Option<&str> {
        self.attempt_id.as_deref()
    }
    pub fn deleted_at(&self) -> u64 {
        self.deleted_at
    }
    pub fn deleted_by(&self) -> Option<&str> {
        self.deleted_by.as_deref()
    }
    pub fn is_deleted(&self) -> bool {
        self.deleted_at != 0
    }
    pub fn created_at(&self) -> u64 {
        self.created_at
    }
    pub fn updated_at(&self) -> u64 {
        self.updated_at
    }

    /// Version bump + touch. Every mutating success path calls this once.
    pub(crate) fn bump(&mut self, now: u64) {
        self.version += 1;
        self.updated_at = now;
    }

    pub(crate) fn clear_lease(&mut self) {
        self.claimed_by_id = None;
        self.lease_until = 0;
        self.attempt_id = None;
    }

    pub(crate) fn clear_reservation(&mut self) {
        self.reserved_for_id = None;
        self.reserved_until = 0;
    }
}

// ---------------------------------------------------------------------------
// Request / evidence types (constructors validate; fields private)
// ---------------------------------------------------------------------------

/// `start_task` request (owner scope).
#[derive(Debug, Clone)]
pub struct StartTask {
    agent_id: String,
    goal: String,
    project_id: String,
    title: Option<String>,
    reviewer_id: Option<String>,
    channel_id: Option<String>,
    idempotency_key: Option<String>,
}

impl StartTask {
    pub fn new(
        agent_id: impl Into<String>,
        goal: impl Into<String>,
        project_id: impl Into<String>,
    ) -> Result<Self> {
        let agent_id = agent_id.into();
        let goal = goal.into();
        let project_id = project_id.into();
        validate_id("agent_id", &agent_id)?;
        validate_id("project_id", &project_id)?;
        if goal.trim().is_empty() {
            return Err(TaskError::platform("goal 不能为空"));
        }
        validate_len("goal", &goal, MAX_GOAL_CHARS)?;
        Ok(Self {
            agent_id,
            goal,
            project_id,
            title: None,
            reviewer_id: None,
            channel_id: None,
            idempotency_key: None,
        })
    }

    pub fn title(mut self, title: impl Into<String>) -> Result<Self> {
        let title = title.into();
        validate_len("title", &title, MAX_TITLE_CHARS)?;
        self.title = Some(title);
        Ok(self)
    }

    pub fn reviewer(mut self, reviewer_id: impl Into<String>) -> Result<Self> {
        let reviewer_id = reviewer_id.into();
        validate_id("reviewer_id", &reviewer_id)?;
        self.reviewer_id = Some(reviewer_id);
        Ok(self)
    }

    pub fn channel(mut self, channel_id: impl Into<String>) -> Result<Self> {
        let channel_id = channel_id.into();
        validate_id("channel_id", &channel_id)?;
        self.channel_id = Some(channel_id);
        Ok(self)
    }

    pub fn idempotency_key(mut self, key: impl Into<String>) -> Result<Self> {
        let key = key.into();
        validate_idempotency_key(&key)?;
        self.idempotency_key = Some(key);
        Ok(self)
    }

    pub fn agent_id(&self) -> &str {
        &self.agent_id
    }
    pub fn goal(&self) -> &str {
        &self.goal
    }
    pub fn project_id(&self) -> &str {
        &self.project_id
    }
    pub fn title_value(&self) -> Option<&str> {
        self.title.as_deref()
    }
    pub fn reviewer_id(&self) -> Option<&str> {
        self.reviewer_id.as_deref()
    }
    pub fn channel_id(&self) -> Option<&str> {
        self.channel_id.as_deref()
    }
    pub fn idempotency_key_value(&self) -> Option<&str> {
        self.idempotency_key.as_deref()
    }
}

/// Evidence carried by a work `submit_result`.
#[derive(Debug, Clone, Default)]
pub struct Evidence {
    summary: Option<String>,
    branch: Option<String>,
    commit_sha: Option<String>,
    pr_url: Option<String>,
}

impl Evidence {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn summary(mut self, summary: impl Into<String>) -> Result<Self> {
        let summary = summary.into();
        validate_len("summary", &summary, MAX_SUMMARY_CHARS)?;
        self.summary = Some(summary);
        Ok(self)
    }

    pub fn branch(mut self, branch: impl Into<String>) -> Result<Self> {
        let branch = branch.into();
        if !valid_branch(&branch) {
            return Err(TaskError::platform("branch 不是合法的分支名"));
        }
        self.branch = Some(branch);
        Ok(self)
    }

    pub fn commit_sha(mut self, commit_sha: impl Into<String>) -> Result<Self> {
        let commit_sha = commit_sha.into();
        if !valid_commit_sha(&commit_sha) {
            return Err(TaskError::platform("commit_sha 须为 7–64 位十六进制"));
        }
        self.commit_sha = Some(commit_sha);
        Ok(self)
    }

    pub fn pr_url(mut self, pr_url: impl Into<String>) -> Result<Self> {
        let pr_url = pr_url.into();
        if !valid_pr_url(&pr_url) {
            return Err(TaskError::platform("pr_url 须为 http(s) 链接"));
        }
        self.pr_url = Some(pr_url);
        Ok(self)
    }

    pub fn summary_value(&self) -> Option<&str> {
        self.summary.as_deref()
    }
    pub fn branch_value(&self) -> Option<&str> {
        self.branch.as_deref()
    }
    pub fn commit_sha_value(&self) -> Option<&str> {
        self.commit_sha.as_deref()
    }
    pub fn pr_url_value(&self) -> Option<&str> {
        self.pr_url.as_deref()
    }

    pub(crate) fn has_any_ref(&self) -> bool {
        self.branch.is_some() || self.commit_sha.is_some() || self.pr_url.is_some()
    }
}

/// Optional fencing inputs carried by mutating calls.
#[derive(Debug, Clone, Copy, Default)]
pub struct Fence {
    expected_version: Option<u64>,
    attempt_id: Option<&'static str>,
}

impl Fence {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn expected_version(mut self, version: u64) -> Self {
        self.expected_version = Some(version);
        self
    }

    pub fn attempt_id(mut self, attempt_id: &'static str) -> Self {
        self.attempt_id = Some(attempt_id);
        self
    }

    pub fn expected_version_value(&self) -> Option<u64> {
        self.expected_version
    }

    pub fn attempt_id_value(&self) -> Option<&'static str> {
        self.attempt_id
    }
}

// ---------------------------------------------------------------------------
// Events (audit trail, in-memory)
// ---------------------------------------------------------------------------

/// One audit event appended by a successful mutation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TaskEvent {
    pub(crate) task_id: String,
    pub(crate) kind: &'static str,
    pub(crate) text: String,
    pub(crate) at: u64,
}

impl TaskEvent {
    pub fn task_id(&self) -> &str {
        &self.task_id
    }
    pub fn kind(&self) -> &'static str {
        self.kind
    }
    pub fn text(&self) -> &str {
        &self.text
    }
    pub fn at(&self) -> u64 {
        self.at
    }
}

// ---------------------------------------------------------------------------
// Service request parameters
// ---------------------------------------------------------------------------

/// Parameters for `attach_delivery_page`.
#[derive(Debug, Clone)]
pub struct AttachPage {
    page: u32,
    total_pages: u32,
    text: String,
    truncated: bool,
}

impl AttachPage {
    pub fn new(page: u32, total_pages: u32, text: impl Into<String>) -> Result<Self> {
        let text = text.into();
        validate_len("text", &text, MAX_PAGE_CHARS)?;
        Ok(Self {
            page,
            total_pages,
            text,
            truncated: false,
        })
    }

    pub fn truncated(mut self, truncated: bool) -> Self {
        self.truncated = truncated;
        self
    }

    pub fn page(&self) -> u32 {
        self.page
    }
    pub fn total_pages(&self) -> u32 {
        self.total_pages
    }
    pub fn text(&self) -> &str {
        &self.text
    }
    pub fn truncated_value(&self) -> bool {
        self.truncated
    }
}

/// Parameters for `update_task`. `reviewer: None` leaves the reviewer
/// untouched; `Some(None)` clears it.
#[derive(Debug, Clone, Default)]
pub struct UpdateTask {
    title: Option<String>,
    goal: Option<String>,
    reviewer: Option<Option<String>>,
    new_assignee: Option<String>,
    channel_id: Option<String>,
}

impl UpdateTask {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn title(mut self, title: impl Into<String>) -> Result<Self> {
        let title = title.into();
        validate_len("title", &title, MAX_TITLE_CHARS)?;
        self.title = Some(title);
        Ok(self)
    }

    pub fn goal(mut self, goal: impl Into<String>) -> Result<Self> {
        let goal = goal.into();
        if goal.trim().is_empty() {
            return Err(TaskError::platform("goal 不能为空"));
        }
        validate_len("goal", &goal, MAX_GOAL_CHARS)?;
        self.goal = Some(goal);
        Ok(self)
    }

    pub fn reviewer(mut self, reviewer_id: impl Into<String>) -> Result<Self> {
        let reviewer_id = reviewer_id.into();
        validate_id("reviewer_id", &reviewer_id)?;
        self.reviewer = Some(Some(reviewer_id));
        Ok(self)
    }

    pub fn clear_reviewer(mut self) -> Self {
        self.reviewer = Some(None);
        self
    }

    pub fn new_assignee(mut self, agent_id: impl Into<String>) -> Result<Self> {
        let agent_id = agent_id.into();
        validate_id("agent_id", &agent_id)?;
        self.new_assignee = Some(agent_id);
        Ok(self)
    }

    pub fn channel_id(mut self, channel_id: impl Into<String>) -> Result<Self> {
        let channel_id = channel_id.into();
        validate_id("channel_id", &channel_id)?;
        self.channel_id = Some(channel_id);
        Ok(self)
    }

    pub fn title_value(&self) -> Option<&str> {
        self.title.as_deref()
    }
    pub fn goal_value(&self) -> Option<&str> {
        self.goal.as_deref()
    }
    pub fn reviewer_value(&self) -> Option<Option<&str>> {
        self.reviewer.as_ref().map(|o| o.as_deref())
    }
    pub fn new_assignee_value(&self) -> Option<&str> {
        self.new_assignee.as_deref()
    }
    pub fn channel_id_value(&self) -> Option<&str> {
        self.channel_id.as_deref()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::test_support::svc;

    #[test]
    fn validation_rejects_bad_inputs() {
        let s = svc();
        assert!(StartTask::new("", "g", "p").is_err());
        assert!(StartTask::new("dev1", "", "p").is_err());
        assert!(StartTask::new("dev1", "g", "").is_err());
        assert!(DispatchKey::new(None, "").is_err());
        assert!(ActionKey::new("t", 0, "claim_task", "a").is_err());
        assert!(Verdict::from_str("approve").is_some());
        assert!(Verdict::from_str("nope").is_none());
        let _ = s.get("missing");
    }
}
