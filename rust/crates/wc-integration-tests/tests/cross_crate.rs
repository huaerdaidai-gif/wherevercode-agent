//! Workspace-level cross-crate integration tests.
//!
//! Four chains, each with positive and negative cases. Illegal
//! input must surface as an explicit typed error (or a denied /
//! duplicate verdict), never a panic, and a rejected input must
//! not poison the state a later valid input relies on:
//!
//! 1. `wc-protocol` frame encode/decode -> `wc-channel` mention,
//!    wake, dedup ledger and per-channel sequence tracker.
//! 2. `wc-task-core` state machine -> `wc-task-server` dispatch,
//!    claim/lease/heartbeat, submit and review verdict.
//! 3. `wc-hand` execution -> `wc-audit` hash-chain verification
//!    -> restore, where an already-executed command stays denied.
//! 4. `wc-storage` file persistence across reopen -> `wc-bindings`
//!    shell surface (handle lifecycle + transition validation).
//!
//! These tests exercise public APIs only and change no production
//! semantics. On-device verification remains NOT_RUN.

use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use wc_audit::{AuditEntry, AuditLog, CheckpointError, DecodeError};
use wc_bindings::{BindingError, CoreHandle, HandleState, TaskKind, TaskState};
use wc_channel::{
    ChannelSequence, DedupLedger, DedupVerdict, MentionSignal, SequenceTracker, SignalError,
    WakeEvent,
};
use wc_hand::{
    Action, Command, DenyReason, Executor, HandEngine, HandError, Outcome, Risk, Target, MAX_COORD,
};
use wc_protocol::{Error as ProtocolError, Frame, MessageType};
use wc_storage::{FileStore, StorageError, Store};
use wc_task_core::{is_terminal, transition, Kind, State, Task};
use wc_task_server::{Evidence, Fence, StartTask, TaskService, Verdict, LEASE_SECONDS};

// ---------------------------------------------------------------------
// Chain 1: protocol codec -> channel dedup / sequence
// ---------------------------------------------------------------------

/// Test payload convention: `channel|message|from|seq|target[,target...]`.
fn mention_payload(channel: &str, message: &str, seq: u64) -> Vec<u8> {
    format!("{channel}|{message}|muse|{seq}|muse2,muse3").into_bytes()
}

fn parse_mention(frame: &Frame) -> Result<(MentionSignal, ChannelSequence), String> {
    if frame.message_type() != MessageType::Task {
        return Err(format!(
            "unexpected message type {:?}",
            frame.message_type()
        ));
    }
    let text = std::str::from_utf8(frame.payload()).map_err(|e| e.to_string())?;
    let parts: Vec<&str> = text.split('|').collect();
    if parts.len() != 5 {
        return Err(format!("expected 5 payload fields, got {}", parts.len()));
    }
    let seq: u64 = parts[3].parse().map_err(|_| "bad seq".to_string())?;
    let targets: Vec<String> = if parts[4].is_empty() {
        Vec::new()
    } else {
        parts[4].split(',').map(str::to_owned).collect()
    };
    let mention = MentionSignal::new(parts[0], parts[1], parts[2], targets, 1_700_000_000_000)
        .map_err(|e| e.to_string())?;
    let position = ChannelSequence::new(parts[0], seq).map_err(|e| e.to_string())?;
    Ok((mention, position))
}

fn encode_task(payload: Vec<u8>) -> Vec<u8> {
    Frame::new(MessageType::Task, payload)
        .expect("payload within limit")
        .encode()
}

#[test]
fn protocol_frames_drive_channel_dedup_and_sequence() {
    // Two frames back-to-back on one stream decode in order, each
    // consuming exactly its own bytes.
    let mut stream = encode_task(mention_payload("chan-1", "msg-1", 1));
    stream.extend_from_slice(&encode_task(mention_payload("chan-1", "msg-2", 2)));

    let mut ledger = DedupLedger::new();
    let mut tracker = SequenceTracker::new();
    let mut rest = stream.as_slice();
    for expected_seq in [1_u64, 2] {
        let (frame, consumed) = Frame::decode(rest).expect("valid frame");
        assert_eq!(frame.message_type(), MessageType::Task);
        rest = &rest[consumed..];
        let (mention, position) = parse_mention(&frame).expect("valid mention payload");
        assert_eq!(position.seq(), expected_seq);
        tracker.observe(&position).expect("in-order sequence");
        let wake = WakeEvent::from_mention(&mention, "muse2", 1_700_000_000_100)
            .expect("named target wakes");
        assert_eq!(ledger.offer(wake.dedup_key().clone()), DedupVerdict::Fresh);
        // The same message delivered to the other named seat is a
        // distinct delivery, not a duplicate.
        assert_eq!(
            ledger.offer(mention.dedup_key_for("muse3").expect("valid key")),
            DedupVerdict::Fresh
        );
    }
    assert!(rest.is_empty(), "stream fully consumed");
    assert_eq!(tracker.last_seq("chan-1"), Some(2));
    assert_eq!(ledger.len(), 4);
}

#[test]
fn protocol_replay_is_duplicate_and_out_of_order_is_rejected() {
    let wire = encode_task(mention_payload("chan-1", "msg-1", 7));
    let (frame, _) = Frame::decode(&wire).expect("valid frame");
    let (mention, position) = parse_mention(&frame).expect("valid mention");

    let mut ledger = DedupLedger::new();
    let mut tracker = SequenceTracker::new();
    tracker.observe(&position).expect("first sighting");
    assert_eq!(
        ledger.offer(mention.dedup_key_for("muse2").expect("valid key")),
        DedupVerdict::Fresh
    );

    // Byte-identical replay: dedup says Duplicate and the sequence
    // tracker rejects the repeated position explicitly.
    let (replayed, _) = Frame::decode(&wire).expect("replay still decodes");
    let (mention2, position2) = parse_mention(&replayed).expect("valid mention");
    assert_eq!(
        ledger.offer(mention2.dedup_key_for("muse2").expect("valid key")),
        DedupVerdict::Duplicate
    );
    assert_eq!(
        tracker.observe(&position2),
        Err(SignalError::DuplicateSequence {
            channel_id: "chan-1".to_owned(),
            seq: 7,
        })
    );

    // A never-seen older sequence is out of order, and neither
    // rejection advances the tracker: the next in-order frame passes.
    let older = ChannelSequence::new("chan-1", 3).expect("valid position");
    assert_eq!(
        tracker.observe(&older),
        Err(SignalError::SequenceOutOfOrder {
            channel_id: "chan-1".to_owned(),
            last: 7,
            got: 3,
        })
    );
    assert_eq!(tracker.last_seq("chan-1"), Some(7));
    tracker
        .observe(&ChannelSequence::new("chan-1", 8).expect("valid position"))
        .expect("next in-order frame still accepted");
    // The same sequence in another channel is unrelated.
    tracker
        .observe(&ChannelSequence::new("chan-2", 7).expect("valid position"))
        .expect("channels are isolated");
}

#[test]
fn protocol_corruption_and_bad_payloads_error_without_poisoning_state() {
    let mut ledger = DedupLedger::new();
    let mut tracker = SequenceTracker::new();

    // Truncated frame: explicit Incomplete, caller reads more.
    let wire = encode_task(mention_payload("chan-1", "msg-1", 1));
    let err = Frame::decode(&wire[..wire.len() - 1]).expect_err("truncated");
    assert!(err.is_incomplete(), "expected Incomplete, got {err:?}");

    // Corrupted payload byte: CRC mismatch, not a panic and not a
    // silently accepted mention.
    let mut corrupted = wire.clone();
    corrupted[10] ^= 0xFF;
    assert!(matches!(
        Frame::decode(&corrupted),
        Err(ProtocolError::CrcMismatch { .. })
    ));

    // Bad magic / unknown type are typed errors too.
    let mut bad_magic = wire.clone();
    bad_magic[0] = b'X';
    assert_eq!(
        Frame::decode(&bad_magic),
        Err(ProtocolError::BadMagic(*b"XC"))
    );
    assert_eq!(
        MessageType::from_byte(99),
        Err(ProtocolError::UnknownMessageType(99))
    );

    // Well-framed but semantically invalid payloads fail at the
    // channel layer with typed errors: empty channel, zero
    // sequence, no targets, non-UTF8 payload, wrong field count.
    for payload in [
        b"|msg-1|muse|1|muse2".to_vec(),
        b"chan-1|msg-1|muse|0|muse2".to_vec(),
        b"chan-1|msg-1|muse|1|".to_vec(),
        vec![0xFF, 0xFE, 0xFD],
        b"only|three|fields".to_vec(),
    ] {
        let (frame, _) = Frame::decode(&encode_task(payload)).expect("frame itself is valid");
        assert!(parse_mention(&frame).is_err(), "payload must be rejected");
    }
    assert_eq!(
        ChannelSequence::new("chan-1", 0),
        Err(SignalError::ZeroSequence)
    );
    assert_eq!(
        MentionSignal::new("chan-1", "msg-1", "muse", Vec::new(), 1),
        Err(SignalError::NoTargets)
    );

    // None of the failures recorded anything: the original valid
    // frame is still fresh and in order afterwards.
    assert!(ledger.is_empty());
    assert_eq!(tracker.last_seq("chan-1"), None);
    let (frame, _) = Frame::decode(&wire).expect("valid frame");
    let (mention, position) = parse_mention(&frame).expect("valid mention");
    tracker.observe(&position).expect("still in order");
    assert_eq!(
        ledger.offer(mention.dedup_key_for("muse2").expect("valid key")),
        DedupVerdict::Fresh
    );
}

// ---------------------------------------------------------------------
// Chain 2: task-core state machine -> task-server claim/lease/review
// ---------------------------------------------------------------------

fn task_service() -> TaskService {
    let mut svc = TaskService::new();
    for agent in ["dev1", "dev2", "rev1"] {
        svc.register_agent(agent).expect("register agent");
    }
    svc
}

fn start_reviewed(svc: &mut TaskService, now: u64) -> String {
    svc.start_task(
        StartTask::new("dev1", "cross-crate delivery", "proj1")
            .expect("valid start")
            .reviewer("rev1")
            .expect("valid reviewer")
            .channel("chan-1")
            .expect("valid channel"),
        now,
    )
    .expect("dispatch")
}

#[test]
fn task_core_states_match_server_claim_lease_and_review_flow() {
    // The pure state machine walks the same rows the server applies.
    assert_eq!(
        transition(Kind::Work, None, "start_task"),
        Some(State::Queued)
    );
    let mut core = Task::queued(Kind::Work);
    assert_eq!(core.try_transition("claim_task"), Ok(State::Claimed));
    assert_eq!(
        core.try_transition("submit_result (work, reviewer set)"),
        Ok(State::Reviewing)
    );

    let mut svc = task_service();
    let id = start_reviewed(&mut svc, 100);
    assert_eq!(svc.get(&id).expect("task").state(), State::Queued);

    svc.claim_task(&id, "dev1", Some("attempt-1"), 200)
        .expect("assignee claims");
    let claimed = svc.get(&id).expect("task");
    assert_eq!(claimed.state(), State::Claimed);
    assert_eq!(claimed.lease_until(), 200 + LEASE_SECONDS);
    assert_eq!(State::parse(claimed.state().as_str()), Ok(State::Claimed));

    // Heartbeat and progress renew the lease from the caller's now.
    assert_eq!(
        svc.heartbeat(&id, "dev1", 300).expect("heartbeat"),
        300 + LEASE_SECONDS
    );
    assert_eq!(
        svc.report_progress(&id, "dev1", "working", 400)
            .expect("progress"),
        400 + LEASE_SECONDS
    );
    assert_eq!(svc.get(&id).expect("task").state(), State::Claimed);

    let evidence = Evidence::new()
        .summary("done")
        .expect("summary")
        .branch("feat/wc-integration-tests-20261229")
        .expect("branch")
        .commit_sha("0123456789abcdef0123456789abcdef01234567")
        .expect("sha");
    svc.submit_work(
        &id,
        "dev1",
        evidence,
        Fence::new().attempt_id("attempt-1"),
        500,
    )
    .expect("submit");
    assert_eq!(svc.get(&id).expect("task").state(), core.state());

    let review_id = svc
        .list_all()
        .into_iter()
        .find(|t| t.kind() == Kind::Review)
        .expect("review subtask opened")
        .task_id()
        .to_owned();
    svc.claim_task(&review_id, "rev1", None, 600)
        .expect("reviewer claims");
    svc.submit_verdict(
        &review_id,
        "rev1",
        Verdict::Approve,
        None,
        Fence::new(),
        700,
    )
    .expect("approve");

    let parent = svc.get(&id).expect("task");
    assert_eq!(parent.state(), State::Approved);
    assert!(is_terminal(parent.state()));
    assert_eq!(svc.get(&review_id).expect("review").state(), State::Done);
    assert_eq!(
        svc.event_kinds(&id),
        vec![
            "created",
            "claimed",
            "progress",
            "submitted",
            "review_opened",
            "approved"
        ]
    );
}

#[test]
fn task_server_rejects_foreign_claim_and_missing_evidence() {
    let mut svc = task_service();
    let id = start_reviewed(&mut svc, 100);

    // A non-assignee cannot claim and cannot even see the task.
    let err = svc
        .claim_task(&id, "dev2", None, 200)
        .expect_err("foreign claim rejected");
    assert_eq!((err.status(), err.code()), (404, "task_not_found"));
    assert_eq!(svc.get(&id).expect("task").state(), State::Queued);

    // Illegal core transitions are explicit errors and keep state.
    let mut core = Task::queued(Kind::Work);
    let err = core
        .try_transition("decide_task done")
        .expect_err("illegal transition");
    assert_eq!(err.from(), State::Queued);
    assert_eq!(core.state(), State::Queued);
    assert_eq!(transition(Kind::Review, None, "start_task"), None);
    assert!(State::parse("Queued").is_err(), "state names are exact");
    assert!(State::parse(" queued").is_err(), "no trimming");

    // Claimed but no evidence: submit is refused, task stays claimed
    // and can still submit properly afterwards.
    svc.claim_task(&id, "dev1", None, 200).expect("claim");
    let err = svc
        .submit_work(&id, "dev1", Evidence::new(), Fence::new(), 300)
        .expect_err("evidence gate");
    assert_eq!((err.status(), err.code()), (422, "evidence_required"));
    assert_eq!(svc.get(&id).expect("task").state(), State::Claimed);

    // A verdict on a work task (wrong kind) is a typed refusal.
    let err = svc
        .submit_verdict(&id, "dev1", Verdict::Approve, None, Fence::new(), 350)
        .expect_err("verdict on work task rejected");
    assert_eq!(err.code(), "use_submit_for_work_tasks");
    assert_eq!(svc.get(&id).expect("task").state(), State::Claimed);
}

#[test]
fn task_server_lease_expiry_and_changes_requested_round() {
    let mut svc = task_service();
    let id = start_reviewed(&mut svc, 100);
    svc.claim_task(&id, "dev1", Some("attempt-1"), 200)
        .expect("claim");

    // Heartbeat after the lease lapses is stale, not a renewal.
    let after_expiry = 200 + LEASE_SECONDS + 1;
    let err = svc
        .heartbeat(&id, "dev1", after_expiry)
        .expect_err("stale heartbeat");
    assert_eq!(err.code(), "stale_attempt");

    // The sweep returns the task to queued (core lease-sweep row),
    // and the assignee re-claims with a fresh lease.
    assert_eq!(
        transition(Kind::Work, Some(State::Claimed), "system: lease sweep"),
        Some(State::Queued)
    );
    svc.expire_leases(after_expiry);
    assert_eq!(svc.get(&id).expect("task").state(), State::Queued);
    svc.claim_task(&id, "dev1", Some("attempt-2"), after_expiry + 10)
        .expect("re-claim after expiry");
    assert_eq!(
        svc.get(&id).expect("task").lease_until(),
        after_expiry + 10 + LEASE_SECONDS
    );

    // Changes-requested re-queues the parent for round 2, reserved
    // for the original claimer; a verdict without feedback is refused.
    let evidence = Evidence::new()
        .summary("v1")
        .expect("summary")
        .branch("feat/x")
        .expect("branch");
    svc.submit_work(&id, "dev1", evidence, Fence::new(), after_expiry + 20)
        .expect("submit v1");
    let review_id = svc
        .list_all()
        .into_iter()
        .find(|t| t.kind() == Kind::Review)
        .expect("review subtask")
        .task_id()
        .to_owned();
    svc.claim_task(&review_id, "rev1", None, after_expiry + 30)
        .expect("reviewer claims");
    let err = svc
        .submit_verdict(
            &review_id,
            "rev1",
            Verdict::ChangesRequested,
            None,
            Fence::new(),
            after_expiry + 40,
        )
        .expect_err("feedback required");
    assert_eq!(err.code(), "evidence_required");
    svc.submit_verdict(
        &review_id,
        "rev1",
        Verdict::ChangesRequested,
        Some("add negative cases"),
        Fence::new(),
        after_expiry + 50,
    )
    .expect("changes requested");
    let parent = svc.get(&id).expect("task");
    assert_eq!(parent.state(), State::Queued);
    assert_eq!(parent.round(), 2);
    assert_eq!(parent.reserved_for_id(), Some("dev1"));
}

// ---------------------------------------------------------------------
// Chain 3: hand execution -> audit chain -> restore anti-replay
// ---------------------------------------------------------------------

#[derive(Default)]
struct CountingExecutor {
    calls: usize,
    fail_next: bool,
}

impl Executor for CountingExecutor {
    fn execute(&mut self, _cmd: &Command) -> Result<String, HandError> {
        self.calls += 1;
        if self.fail_next {
            self.fail_next = false;
            Err(HandError::ExecutorFailed("device offline".to_owned()))
        } else {
            Ok("tapped".to_owned())
        }
    }
}

fn tap_command(id: &str) -> Command {
    Command {
        id: id.to_owned(),
        actor: "muse".to_owned(),
        action: Action::Tap { x: 500, y: 500 },
        target: Target::own_app(),
        risk: Risk::Normal,
        timeout_ms: 5_000,
        user_confirmed: false,
    }
}

#[test]
fn hand_execution_audits_and_restore_blocks_replay() {
    let mut engine = HandEngine::new();
    let mut exec = CountingExecutor::default();
    let cmd = tap_command("cmd-1");

    assert_eq!(
        engine.submit(1_000, &cmd, &mut exec),
        Ok(Outcome::Executed("tapped".to_owned()))
    );
    assert_eq!(exec.calls, 1);
    assert!(engine.verify_audit());
    assert_eq!(engine.audit().verify(), Ok(()));
    let actions: Vec<&str> = engine
        .audit()
        .entries()
        .iter()
        .map(AuditEntry::action)
        .collect();
    assert_eq!(actions, vec!["hand_allowed", "hand_executed"]);

    // Same engine: resubmitting the executed id is denied, not re-run.
    assert_eq!(
        engine.submit(1_100, &cmd, &mut exec),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(exec.calls, 1);

    // Persist + restore through the audit codec: chain and anchor
    // verify, and the rebuilt dedup set still blocks the replay.
    let (anchor_len, anchor_head) = engine.audit_anchor();
    let restored_log = AuditLog::from_bytes(&engine.audit().to_bytes()).expect("codec round-trip");
    assert_eq!(
        restored_log.verify_checkpoint(anchor_len, anchor_head),
        Ok(())
    );
    let mut restored = HandEngine::restore(restored_log, anchor_len, anchor_head, false);
    assert!(restored.verify_audit());
    assert_eq!(
        restored.submit(1_200, &cmd, &mut exec),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(exec.calls, 1, "replay never reaches the executor");

    // A fresh command id still executes after restore.
    assert_eq!(
        restored.submit(1_300, &tap_command("cmd-2"), &mut exec),
        Ok(Outcome::Executed("tapped".to_owned()))
    );
    assert_eq!(exec.calls, 2);
    assert!(restored.verify_audit());
}

#[test]
fn hand_rejects_invalid_and_unconfirmed_without_executing() {
    let mut engine = HandEngine::new();
    let mut exec = CountingExecutor::default();

    // Out-of-range coordinates: denied as invalid, never executed.
    let mut bad = tap_command("cmd-bad-coord");
    bad.action = Action::Tap {
        x: MAX_COORD + 1,
        y: 0,
    };
    assert_eq!(
        engine.submit(1_000, &bad, &mut exec),
        Ok(Outcome::Denied(DenyReason::InvalidCommand))
    );

    // Password fields are denied even when confirmed.
    let mut password = tap_command("cmd-password");
    password.target.password_field = true;
    password.user_confirmed = true;
    assert_eq!(
        engine.submit(1_100, &password, &mut exec),
        Ok(Outcome::Denied(DenyReason::PasswordField))
    );

    // Cross-app launch without confirmation needs confirmation;
    // the same id, once confirmed, executes (denials do not dedupe).
    let mut open = tap_command("cmd-open");
    open.action = Action::OpenApp {
        package: "com.example.other".to_owned(),
    };
    assert_eq!(
        engine.submit(1_200, &open, &mut exec),
        Ok(Outcome::NeedsConfirmation)
    );
    assert_eq!(exec.calls, 0);
    open.user_confirmed = true;
    assert_eq!(
        engine.submit(1_300, &open, &mut exec),
        Ok(Outcome::Executed("tapped".to_owned()))
    );
    assert_eq!(exec.calls, 1);
    assert!(engine.verify_audit());

    // Plain executor failure surfaces as an error, is audited, and
    // stays retryable under the same id.
    let mut flaky = CountingExecutor {
        calls: 0,
        fail_next: true,
    };
    let retry = tap_command("cmd-retry");
    assert_eq!(
        engine.submit(1_400, &retry, &mut flaky),
        Err(HandError::ExecutorFailed("device offline".to_owned()))
    );
    assert_eq!(
        engine.submit(1_500, &retry, &mut flaky),
        Ok(Outcome::Executed("tapped".to_owned()))
    );
    assert_eq!(flaky.calls, 2);
    assert!(engine.verify_audit());
}

#[test]
fn tampered_or_truncated_audit_restore_fails_closed() {
    let mut engine = HandEngine::new();
    let mut exec = CountingExecutor::default();
    engine
        .submit(1_000, &tap_command("cmd-1"), &mut exec)
        .expect("execute");
    let (anchor_len, anchor_head) = engine.audit_anchor();
    let entries = engine.audit().entries().to_vec();

    // Tamper with a detail while keeping the recorded hash: the
    // chain check names the first bad seq.
    let mut tampered = entries.clone();
    let first = &entries[0];
    tampered[0] = AuditEntry::from_parts(
        first.seq(),
        first.at(),
        first.actor(),
        first.action(),
        "cmd-1: forged",
        first.prev_hash(),
        first.hash(),
    );
    let tampered_log = AuditLog::from_entries(tampered);
    assert_eq!(tampered_log.verify(), Err(0));
    assert_eq!(
        tampered_log.verify_checkpoint(anchor_len, anchor_head),
        Err(CheckpointError::BrokenChain(0))
    );
    let mut untrusted = HandEngine::restore(tampered_log, anchor_len, anchor_head, false);
    assert!(!untrusted.verify_audit());
    assert!(matches!(
        untrusted.submit(1_100, &tap_command("cmd-2"), &mut exec),
        Err(HandError::AuditFailed(_))
    ));
    assert_eq!(exec.calls, 1, "untrusted restore executes nothing");

    // Tail truncation still chains but fails the anchor checkpoint,
    // and restore from it also fails closed.
    let truncated_log = AuditLog::from_entries(entries[..entries.len() - 1].to_vec());
    assert_eq!(truncated_log.verify(), Ok(()));
    assert_eq!(
        truncated_log.verify_checkpoint(anchor_len, anchor_head),
        Err(CheckpointError::LengthMismatch {
            expected: anchor_len,
            actual: anchor_len - 1,
        })
    );
    let mut truncated = HandEngine::restore(truncated_log, anchor_len, anchor_head, false);
    assert!(!truncated.verify_audit());
    assert!(matches!(
        truncated.submit(1_200, &tap_command("cmd-3"), &mut exec),
        Err(HandError::AuditFailed(_))
    ));
    assert_eq!(exec.calls, 1);

    // Codec negatives are typed errors, never panics.
    assert_eq!(AuditLog::from_bytes(b"XXXX"), Err(DecodeError::BadMagic));
    let bytes = engine.audit().to_bytes();
    assert_eq!(
        AuditLog::from_bytes(&bytes[..bytes.len() - 1]),
        Err(DecodeError::Truncated)
    );
    let mut trailing = bytes.clone();
    trailing.push(0);
    assert_eq!(
        AuditLog::from_bytes(&trailing),
        Err(DecodeError::TrailingBytes)
    );
}

// ---------------------------------------------------------------------
// Chain 4: storage reopen -> bindings surface
// ---------------------------------------------------------------------

struct TempDir(PathBuf);

impl TempDir {
    fn new(tag: &str) -> Self {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let dir = std::env::temp_dir().join(format!(
            "wc-integration-{tag}-{}-{nanos}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).expect("create temp dir");
        Self(dir)
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

#[test]
fn storage_reopen_feeds_bindings_transition_surface() {
    let dir = TempDir::new("bindings");
    {
        let store = FileStore::new(&dir.0).expect("open store");
        store
            .put(
                "tasks",
                "task-1.state",
                State::Claimed.as_str().as_bytes().to_vec(),
            )
            .expect("persist claimed");
        store
            .put(
                "tasks",
                "task-2.state",
                State::Queued.as_str().as_bytes().to_vec(),
            )
            .expect("persist queued");
        // Namespace isolation: same key elsewhere is a different value.
        store
            .put(
                "archive",
                "task-1.state",
                State::Done.as_str().as_bytes().to_vec(),
            )
            .expect("persist archived");
    }

    // Reopen from disk: values survive, keys list sorted.
    let store = FileStore::new(&dir.0).expect("reopen store");
    assert_eq!(
        store.list_keys("tasks").expect("list keys"),
        vec!["task-1.state".to_owned(), "task-2.state".to_owned()]
    );
    let raw = store
        .get("tasks", "task-1.state")
        .expect("read")
        .expect("value present");
    let state =
        State::parse(std::str::from_utf8(&raw).expect("utf8 state")).expect("canonical state name");
    assert_eq!(state, State::Claimed);
    assert_eq!(
        store.get("archive", "task-1.state").expect("read"),
        Some(State::Done.as_str().as_bytes().to_vec())
    );
    assert_eq!(store.get("tasks", "missing.state").expect("read"), None);

    // The reopened state drives the bindings shell surface exactly
    // as a Kotlin/Swift shell would call it.
    let handle = CoreHandle::new().expect("handle");
    assert_eq!(handle.state(), Ok(HandleState::Active));
    assert!(handle
        .health_check()
        .expect("health")
        .contains("wc-bindings"));
    let wire = TaskState::from(state);
    assert_eq!(
        handle.echo_task_state_checked(wire.to_i32()),
        Ok(wire.to_i32())
    );
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Work,
            Some(wire),
            "submit_result (work, reviewer set)".to_owned(),
        ),
        Ok(TaskState::Reviewing)
    );
    assert_eq!(handle.is_terminal_task_state(wire), Ok(false));

    // Overwrite + reopen again: the terminal value is what persists.
    store
        .put(
            "tasks",
            "task-1.state",
            State::Done.as_str().as_bytes().to_vec(),
        )
        .expect("persist done");
    drop(store);
    let store = FileStore::new(&dir.0).expect("reopen again");
    let raw = store
        .get("tasks", "task-1.state")
        .expect("read")
        .expect("value present");
    let state = State::parse(std::str::from_utf8(&raw).expect("utf8 state")).expect("state");
    assert_eq!(
        handle.is_terminal_task_state(TaskState::from(state)),
        Ok(true)
    );

    // Delete is durable across reopen too.
    store.delete("tasks", "task-1.state").expect("delete");
    drop(store);
    let store = FileStore::new(&dir.0).expect("final reopen");
    assert_eq!(store.get("tasks", "task-1.state").expect("read"), None);
    assert_eq!(handle.close(), Ok(()));
}

#[test]
fn storage_and_bindings_reject_illegal_input_explicitly() {
    let dir = TempDir::new("negative");
    let store = FileStore::new(&dir.0).expect("open store");

    // Path traversal and other illegal names are typed errors on
    // every operation, and nothing is written for them.
    for bad_key in ["", "../escape", "a/b", "a\\b", ".", "..", "bad\u{7}key"] {
        assert!(
            matches!(
                store.put("tasks", bad_key, b"x".to_vec()),
                Err(StorageError::KeyInvalid(_))
            ),
            "key {bad_key:?} must be rejected"
        );
        assert!(matches!(
            store.get("tasks", bad_key),
            Err(StorageError::KeyInvalid(_))
        ));
    }
    assert!(matches!(
        store.put("", "k", b"x".to_vec()),
        Err(StorageError::KeyInvalid(_))
    ));
    assert_eq!(
        store.list_keys("tasks").expect("list"),
        Vec::<String>::new()
    );

    // Corrupt persisted bytes fail parsing with the input preserved,
    // instead of being guessed into a state.
    store
        .put("tasks", "task-9.state", b"bogus-state".to_vec())
        .expect("persist corrupt value");
    let raw = store
        .get("tasks", "task-9.state")
        .expect("read")
        .expect("present");
    let err =
        State::parse(std::str::from_utf8(&raw).expect("utf8")).expect_err("unknown state rejected");
    assert_eq!(err.input(), "bogus-state");

    // Bindings negatives: unknown wire values, legacy shell states
    // with no core counterpart, illegal transitions, closed handle.
    let handle = CoreHandle::new().expect("handle");
    assert_eq!(
        handle.echo_task_state_checked(999),
        Err(BindingError::InvalidTaskState)
    );
    assert_eq!(
        TaskState::try_from_i32(-1),
        Err(BindingError::InvalidTaskState)
    );
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Work,
            Some(TaskState::Running),
            "claim_task".to_owned(),
        ),
        Err(BindingError::InvalidTaskState)
    );
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Work,
            Some(TaskState::Queued),
            "decide_task done".to_owned(),
        ),
        Err(BindingError::InvalidTransition)
    );
    assert_eq!(handle.close(), Ok(()));
    assert_eq!(handle.close(), Err(BindingError::AlreadyClosed));
    assert_eq!(handle.health_check(), Err(BindingError::HandleClosed));
    assert_eq!(
        handle.validate_task_transition(TaskKind::Work, None, "start_task".to_owned()),
        Err(BindingError::HandleClosed)
    );
}

#[test]
fn audit_bytes_survive_storage_reopen_and_restore() {
    // Cross-chain: hand audit -> storage file -> reopen -> codec ->
    // restore, with replay still denied after the round trip.
    let dir = TempDir::new("audit-storage");
    let mut engine = HandEngine::new();
    let mut exec = CountingExecutor::default();
    engine
        .submit(1_000, &tap_command("cmd-1"), &mut exec)
        .expect("execute");
    let (anchor_len, anchor_head) = engine.audit_anchor();

    {
        let store = FileStore::new(&dir.0).expect("open store");
        store
            .put("audit", "hand.log", engine.audit().to_bytes())
            .expect("persist audit");
    }
    let store = FileStore::new(&dir.0).expect("reopen store");
    let bytes = store
        .get("audit", "hand.log")
        .expect("read")
        .expect("audit present");
    let log = AuditLog::from_bytes(&bytes).expect("decode audit");
    assert_eq!(log.verify_checkpoint(anchor_len, anchor_head), Ok(()));

    let mut restored = HandEngine::restore(log, anchor_len, anchor_head, false);
    assert!(restored.verify_audit());
    assert_eq!(
        restored.submit(1_100, &tap_command("cmd-1"), &mut exec),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(exec.calls, 1);
}
