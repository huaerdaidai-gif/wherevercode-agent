//! Task state/kind wire values and their `wc-task-core` conversions.
//!
//! SPDX-License-Identifier: Apache-2.0

use crate::error::BindingError;

/// Task state values shared by both mobile shells.
///
/// Wire values are append-only and never renumbered. `Pending` through
/// `Cancelled` (0-4) are the original shell vocabulary and keep their
/// numbers; the `wc-task-core` states that had no shell counterpart were
/// appended as 5-10 so every core state round-trips losslessly.
/// `Cancelled` (4) is the one value both vocabularies share.
///
/// The legacy variants `Pending`, `Running`, `Succeeded`, and `Failed`
/// have no `wc-task-core` counterpart: converting them to a core state is
/// an error rather than a guessed mapping, so core-backed calls must use
/// the appended variants (or `Cancelled`).
#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TaskState {
    Pending = 0,
    Running = 1,
    Succeeded = 2,
    Failed = 3,
    Cancelled = 4,
    /// `wc-task-core` `State::Queued`.
    Queued = 5,
    /// `wc-task-core` `State::Claimed`.
    Claimed = 6,
    /// `wc-task-core` `State::Reviewing`.
    Reviewing = 7,
    /// `wc-task-core` `State::Approved`.
    Approved = 8,
    /// `wc-task-core` `State::NeedsDecision`.
    NeedsDecision = 9,
    /// `wc-task-core` `State::Done`.
    Done = 10,
}

impl TaskState {
    /// Every variant, in wire order. Completeness tests iterate this list
    /// so a new variant cannot ship without wire/error coverage; it is a
    /// Rust-side helper and is not itself exported across the FFI boundary.
    pub const ALL: [Self; 11] = [
        Self::Pending,
        Self::Running,
        Self::Succeeded,
        Self::Failed,
        Self::Cancelled,
        Self::Queued,
        Self::Claimed,
        Self::Reviewing,
        Self::Approved,
        Self::NeedsDecision,
        Self::Done,
    ];

    /// Return the stable wire representation used at the FFI boundary.
    pub fn to_i32(self) -> i32 {
        self as i32
    }

    /// Parse a wire value into a validated task state.
    pub fn from_i32(v: i32) -> Result<Self, String> {
        Self::try_from_i32(v).map_err(|error| error.to_string())
    }

    /// Parse a wire value while preserving the structured error code.
    pub fn try_from_i32(v: i32) -> Result<Self, BindingError> {
        match v {
            0 => Ok(Self::Pending),
            1 => Ok(Self::Running),
            2 => Ok(Self::Succeeded),
            3 => Ok(Self::Failed),
            4 => Ok(Self::Cancelled),
            5 => Ok(Self::Queued),
            6 => Ok(Self::Claimed),
            7 => Ok(Self::Reviewing),
            8 => Ok(Self::Approved),
            9 => Ok(Self::NeedsDecision),
            10 => Ok(Self::Done),
            _ => Err(BindingError::InvalidTaskState),
        }
    }

    /// Convert to the `wc-task-core` state, the source of truth for task
    /// semantics. Legacy shell variants without a core counterpart return
    /// [`BindingError::InvalidTaskState`] instead of a guessed mapping.
    pub fn to_core(self) -> Result<wc_task_core::State, BindingError> {
        wc_task_core::State::try_from(self)
    }

    /// Canonical `wc-task-core` wire name (for example `"needs_decision"`).
    ///
    /// Legacy shell variants have no core name and return
    /// [`BindingError::InvalidTaskState`]; shells must not invent names
    /// for them, because persisted names are parsed back by
    /// [`TaskState::parse_name`].
    pub fn name(self) -> Result<String, BindingError> {
        self.to_core().map(|state| state.as_str().to_owned())
    }

    /// Parse a canonical `wc-task-core` wire name back to a state.
    ///
    /// Matching is exact, delegating to `wc-task-core`: case, surrounding
    /// whitespace, embedded NUL and non-ASCII input are rejected with
    /// [`BindingError::InvalidTaskState`], never trimmed or normalised.
    /// The offending input is not echoed in the error, so untrusted
    /// strings cannot leak into shell logs through this path.
    pub fn parse_name(name: &str) -> Result<Self, BindingError> {
        wc_task_core::State::parse(name)
            .map(Self::from)
            .map_err(|_| BindingError::InvalidTaskState)
    }
}

impl From<wc_task_core::State> for TaskState {
    fn from(state: wc_task_core::State) -> Self {
        match state {
            wc_task_core::State::Queued => Self::Queued,
            wc_task_core::State::Claimed => Self::Claimed,
            wc_task_core::State::Reviewing => Self::Reviewing,
            wc_task_core::State::Approved => Self::Approved,
            wc_task_core::State::NeedsDecision => Self::NeedsDecision,
            wc_task_core::State::Done => Self::Done,
            wc_task_core::State::Cancelled => Self::Cancelled,
        }
    }
}

impl TryFrom<TaskState> for wc_task_core::State {
    type Error = BindingError;

    fn try_from(state: TaskState) -> Result<Self, BindingError> {
        match state {
            TaskState::Queued => Ok(Self::Queued),
            TaskState::Claimed => Ok(Self::Claimed),
            TaskState::Reviewing => Ok(Self::Reviewing),
            TaskState::Approved => Ok(Self::Approved),
            TaskState::NeedsDecision => Ok(Self::NeedsDecision),
            TaskState::Done => Ok(Self::Done),
            TaskState::Cancelled => Ok(Self::Cancelled),
            TaskState::Pending | TaskState::Running | TaskState::Succeeded | TaskState::Failed => {
                Err(BindingError::InvalidTaskState)
            }
        }
    }
}

/// Task kind values shared by both mobile shells, mirroring
/// `wc-task-core` `Kind` one-to-one. Wire values are append-only.
#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TaskKind {
    Work = 0,
    Review = 1,
    Pack = 2,
}

impl TaskKind {
    /// Every variant, in wire order (Rust-side completeness helper, not
    /// exported across the FFI boundary).
    pub const ALL: [Self; 3] = [Self::Work, Self::Review, Self::Pack];

    /// Return the stable wire representation used at the FFI boundary.
    pub fn to_i32(self) -> i32 {
        self as i32
    }

    /// Parse a wire value while preserving the structured error code.
    pub fn try_from_i32(v: i32) -> Result<Self, BindingError> {
        match v {
            0 => Ok(Self::Work),
            1 => Ok(Self::Review),
            2 => Ok(Self::Pack),
            _ => Err(BindingError::InvalidArgument),
        }
    }
}

impl From<wc_task_core::Kind> for TaskKind {
    fn from(kind: wc_task_core::Kind) -> Self {
        match kind {
            wc_task_core::Kind::Work => Self::Work,
            wc_task_core::Kind::Review => Self::Review,
            wc_task_core::Kind::Pack => Self::Pack,
        }
    }
}

impl From<TaskKind> for wc_task_core::Kind {
    fn from(kind: TaskKind) -> Self {
        match kind {
            TaskKind::Work => Self::Work,
            TaskKind::Review => Self::Review,
            TaskKind::Pack => Self::Pack,
        }
    }
}

/// Value snapshot of a task's kind and state, copied across the FFI
/// boundary by value (UniFFI record).
///
/// Ownership: a snapshot is plain data. The shell owns its copy, may
/// persist `kind`/`state` wire values, and passes the whole snapshot back
/// to `CoreHandle::apply_task_transition` to advance it; no Rust memory
/// is borrowed, retained, or freed by the shell, and mutating a shell-side
/// copy never mutates Rust state. This mirrors `wc-task-core`'s
/// encapsulated `Task` value without exposing a second stateful object:
/// the core offers no rehydration constructor for arbitrary states, so
/// applying a snapshot validates through the same core transition table
/// instead of reconstructing a `Task`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct TaskSnapshot {
    pub kind: TaskKind,
    pub state: TaskState,
}

impl TaskSnapshot {
    /// Snapshot of a freshly queued task, mirroring
    /// `wc-task-core`'s `Task::queued`.
    pub fn queued(kind: TaskKind) -> Self {
        Self {
            kind,
            state: TaskState::from(wc_task_core::Task::queued(kind.into()).state()),
        }
    }

    /// Advance this snapshot by one contract action, returning the next
    /// snapshot and leaving `self` unchanged (value semantics: the caller
    /// decides whether to keep the result).
    ///
    /// A legacy shell state with no core counterpart returns
    /// [`BindingError::InvalidTaskState`]; an illegal action for this
    /// kind/state returns [`BindingError::InvalidTransition`]. The
    /// rejection detail carried by the core `TransitionError`
    /// (kind/from/action) is intentionally not exported: the shell
    /// already holds all three inputs, and echoing the untrusted action
    /// string back would add a log-injection path for no new information.
    pub fn apply(self, action: &str) -> Result<Self, BindingError> {
        let from = self.state.to_core()?;
        let next = wc_task_core::transition(self.kind.into(), Some(from), action)
            .ok_or(BindingError::InvalidTransition)?;
        Ok(Self {
            kind: self.kind,
            state: TaskState::from(next),
        })
    }
}
